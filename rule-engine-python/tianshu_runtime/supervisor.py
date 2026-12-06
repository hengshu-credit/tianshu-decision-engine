"""Single-event-loop admission and lifecycle ownership for immutable worker pools."""

import asyncio
import hashlib
import json
import os
import random
import time
from collections import OrderedDict, deque
from dataclasses import asdict, dataclass, field
from pathlib import Path

from tianshu_runtime import wire
from tianshu_runtime.transport import WorkerProcess


@dataclass(frozen=True)
class ModelKey:
    project_id: str
    model_id: str
    execution_version: str
    execution_digest: str
    environment_version_id: str
    env_digest: str
    base_profile_digest: str

    def __post_init__(self):
        if any(not isinstance(v, str) or not v or len(v) > 256 for v in asdict(self).values()):
            raise ValueError("all seven immutable model identity fields are required")


class RuntimeFailure(Exception):
    def __init__(self, kind, detail):
        self.kind = kind
        self.detail = str(detail)[:400]
        super().__init__(self.detail)


@dataclass(eq=False)
class Attempt:
    task: str
    attempt: str
    body: bytes
    deadline: float
    done: asyncio.Future
    size: int
    timer: object = None
    slot: object = None
    stages: object = None
    admitted: float = field(default_factory=time.monotonic)
    execution_start: float | None = None


@dataclass(eq=False)
class Slot:
    state: str = "STARTING"
    process: WorkerProcess | None = None
    job: Attempt | None = None
    io: asyncio.Task | None = None
    manager: asyncio.Task | None = None
    wake: asyncio.Event = field(default_factory=asyncio.Event)
    failures: deque = field(default_factory=deque)
    prepare_started: float | None = None


@dataclass(eq=False)
class Pool:
    key: ModelKey
    python: Path
    root: Path
    fingerprint: str
    options: bytes
    threads: int
    memory: int
    startup_seconds: float
    slots: list
    prepared: asyncio.Future
    disposable: bool = False
    warmup_cases: int = 0
    resource_modules: int = 0
    state: str = "WARMING"
    contract: dict | None = None
    queue: OrderedDict = field(default_factory=OrderedDict)
    queued_bytes: int = 0
    inflight_bytes: int = 0
    last_failure: str = ""
    replacements: int = 0
    last_use: float = field(default_factory=time.monotonic)


def _bound(value, name, maximum, minimum=1):
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError(f"{name} must be an integer in [{minimum}, {maximum}]")
    return value


class Supervisor:
    def __init__(self, *, max_workers=None, max_pool_queue=2, max_queue_wait_ms=25,
                 max_queued=None, max_queued_bytes=16 << 20, max_inflight_bytes=32 << 20,
                 max_input_bytes=1 << 20, max_output_bytes=4 << 20,
                 max_project_workers=None, max_project_queued=None, max_pool_queued_bytes=None,
                 max_project_queued_bytes=None, max_project_inflight_bytes=None, max_pool_inflight_bytes=None,
                 cpu_budget=None, memory_budget_bytes=0, worker_memory_bytes=0,
                 startup_timeout_ms=60_000, shutdown_grace_ms=300, dedup_seconds=60, dedup_capacity=8192):
        workers = int(os.environ.get("PYTHON_RUNTIME_MAX_WORKERS", "4")) if max_workers is None else max_workers
        self.max_workers = _bound(workers, "max_workers", 1024)
        self.max_project_workers = _bound(max_project_workers if max_project_workers is not None else max(1, (workers + 1) // 2),
                                          "max_project_workers", workers)
        self.max_queue = _bound(max_queued if max_queued is not None else 2 * workers, "max_queued", 100_000, 0)
        self.max_pool_queue = _bound(max_pool_queue, "max_pool_queue", 100_000, 0)
        self.project_queue = _bound(max_project_queued if max_project_queued is not None else max(1, (self.max_queue + 1) // 2),
                                    "max_project_queued", 100_000, 0)
        self.queue_wait = _bound(max_queue_wait_ms, "max_queue_wait_ms", 120_000, 0) / 1000
        self.max_input = _bound(max_input_bytes, "max_input_bytes", 64 << 20)
        self.max_output = _bound(max_output_bytes, "max_output_bytes", 64 << 20)
        self.max_queued_bytes = _bound(max_queued_bytes, "max_queued_bytes", 4 << 30, 0)
        self.max_inflight = _bound(max_inflight_bytes, "max_inflight_bytes", 4 << 30)
        self.pool_queue_bytes = self.max_queued_bytes if max_pool_queued_bytes is None else max_pool_queued_bytes
        self.project_queue_bytes = self.max_queued_bytes if max_project_queued_bytes is None else max_project_queued_bytes
        self.project_inflight = self.max_inflight if max_project_inflight_bytes is None else max_project_inflight_bytes
        self.pool_inflight = self.max_inflight if max_pool_inflight_bytes is None else max_pool_inflight_bytes
        self.cpu_budget = _bound(cpu_budget if cpu_budget is not None else workers, "cpu_budget", 65536)
        self.memory_budget = _bound(memory_budget_bytes, "memory_budget_bytes", 1 << 50, 0)
        self.default_memory = _bound(worker_memory_bytes, "worker_memory_bytes", 1 << 50, 0)
        self.startup_timeout = _bound(startup_timeout_ms, "startup_timeout_ms", 1_800_000)
        self.grace = _bound(shutdown_grace_ms, "shutdown_grace_ms", 30_000) / 1000
        self.dedup_seconds = _bound(dedup_seconds, "dedup_seconds", 86_400)
        self.dedup_capacity = _bound(dedup_capacity, "dedup_capacity", 1_000_000)
        self.pools = {}
        self.projects = deque()
        self.active = {}
        self.recent = OrderedDict()
        self.closed = False
        self.total_queued = 0
        self.queued_bytes = 0
        self.inflight_bytes = 0
        self.required = frozenset()
        self.reservations = {}
        self.journal = None
        self.mode = "ONLINE"

    def event(self, stage, outcome="SUCCESS", **fields):
        if self.journal is not None:
            self.journal.emit(self.mode, stage, outcome, **fields)

    def set_required(self, keys):
        self.required = frozenset(keys)
        now = time.monotonic()
        self.reservations = {key: until for key, until in self.reservations.items()
                             if key not in self.required and until > now}

    def reserve(self, key, seconds):
        if key not in self.required:
            self.reservations[key] = max(self.reservations.get(key, 0), time.monotonic() + seconds)

    def _protected(self, key):
        return key in self.required or self.reservations.get(key, 0) > time.monotonic()

    def _fits(self, key, workers, threads, memory, pools):
        return (workers + sum(len(p.slots) for p in pools) <= self.max_workers
                and workers + sum(len(p.slots) for p in pools if p.key.project_id == key.project_id) <= self.max_project_workers
                and workers * threads + sum(len(p.slots) * p.threads for p in pools) <= self.cpu_budget
                and (not self.memory_budget or memory and workers * memory + sum(len(p.slots) * p.memory for p in pools) <= self.memory_budget))

    async def _make_room(self, key, workers, threads, memory):
        while key not in self.pools:
            if self.closed:
                raise RuntimeFailure("UNAVAILABLE", "runtime is closing")
            remaining = list(self.pools.values())
            if self._fits(key, workers, threads, memory, remaining):
                return
            available = [p for p in remaining if p.disposable and not self._protected(p.key)
                         and p.state == "ONLINE" and not p.queue
                         and all(s.state == "READY" and s.job is None for s in p.slots)]
            # Prove the requested allocation is possible before stopping any worker.
            if not self._fits(key, workers, threads, memory, [p for p in remaining if p not in available]):
                raise RuntimeFailure("NOT_ACCEPTED", "insufficient worker, CPU or memory budget")
            available.sort(key=lambda p: (p.key.project_id != key.project_id, p.last_use))
            victims = []
            for pool in available:
                remaining.remove(pool)
                victims.append(pool)
                if self._fits(key, workers, threads, memory, remaining):
                    break
            # Close admission before the first await. Never evict an accepted attempt or queued bytes.
            for pool in victims:
                self._begin_drain(pool)
            await asyncio.gather(*(self.drain(pool.key) for pool in victims))

    async def prepare(self, key, python, root, config, *, disposable=False):
        if self.closed:
            raise RuntimeFailure("UNAVAILABLE", "runtime is closing")
        try:
            # Preserve a venv's executable symlink; resolving it selects the base environment.
            python, root = Path(python).absolute(), Path(root).resolve(strict=True)
            if not python.is_file() or not root.is_dir():
                raise ValueError("model root or exact environment interpreter is missing")
            workers = _bound(config.get("workers", 1), "workers", 1024)
            threads = _bound(config.get("nativeThreads", 1), "nativeThreads", 256)
            memory = _bound(config.get("memoryLimitBytes", self.default_memory), "memoryLimitBytes", 1 << 50, self.default_memory)
            startup = _bound(config.get("startupTimeoutMs", self.startup_timeout), "startupTimeoutMs", self.startup_timeout)
            options = wire.encode({"config": config, "memoryLimitBytes": memory,
                                   "maxInputBytes": self.max_input, "maxOutputBytes": self.max_output})
            identity_config = {k: v for k, v in config.items() if k != "contractDigest"}
            fingerprint = hashlib.sha256(json.dumps(identity_config, allow_nan=False, sort_keys=True, ensure_ascii=False,
                                                    separators=(",", ":")).encode()).hexdigest()
        except (KeyError, TypeError, ValueError, OSError) as exc:
            raise RuntimeFailure("INVALID_INPUT", str(exc)) from exc
        await self._make_room(key, workers, threads, memory)
        pool = self.pools.get(key)
        if pool is not None:
            if (python, root, fingerprint) != (pool.python, pool.root, pool.fingerprint):
                raise RuntimeFailure("INVALID_INPUT", "immutable model key already has a different binding")
            if pool.state not in ("WARMING", "ONLINE"):
                raise RuntimeFailure("UNAVAILABLE", "pool is draining")
        else:
            future = asyncio.get_running_loop().create_future()
            # The management RPC may disconnect while a shared prepare operation completes.
            future.add_done_callback(lambda f: f.exception() if not f.cancelled() else None)
            pool = Pool(key, python, root, fingerprint, options, threads, memory, startup / 1000,
                        [Slot() for _ in range(workers)], future, disposable=disposable)
            warmups = config.get("warmupCases")
            resources = config.get("resourceModules", config.get("resources"))
            pool.warmup_cases = len(warmups) if isinstance(warmups, list) else 0
            pool.resource_modules = len(resources) if isinstance(resources, list) else 0
            self.pools[key] = pool
            if key.project_id not in self.projects:
                self.projects.append(key.project_id)
            for slot in pool.slots:
                slot.manager = asyncio.create_task(self._maintain(pool, slot))
        try:
            await asyncio.shield(pool.prepared)
        except RuntimeFailure:
            await self.drain(key)
            raise
        if not self.is_ready(key):
            raise RuntimeFailure("UNAVAILABLE", "no healthy prepared worker")
        if config.get("contractDigest") and pool.contract["contractDigest"] != config["contractDigest"]:
            raise RuntimeFailure("MODEL_ERROR", "frozen contract digest differs from prepared pool")
        pool.last_use = time.monotonic()
        # A client cannot mutate the supervisor's frozen copy.
        return wire.decode(wire.encode(pool.contract))

    def _project(self, project_id):
        return [p for p in self.pools.values() if p.key.project_id == project_id]

    def is_ready(self, key):
        pool = self.pools.get(key)
        return bool(pool and pool.state == "ONLINE" and any(
            s.state in ("READY", "BUSY") and s.process is not None and s.process.process.returncode is None
            for s in pool.slots))

    def capacity(self):
        pools = []
        for pool in self.pools.values():
            states = [s.state for s in pool.slots]
            snapshot = {"model": asdict(pool.key), **asdict(pool.key), "state": pool.state,
                        "workers": len(states), "ready": sum(s.state == "READY" and s.process is not None and
                            s.process.process.returncode is None for s in pool.slots) if pool.state == "ONLINE" else 0,
                        "busy": states.count("BUSY"), "queued": len(pool.queue), "queuedBytes": pool.queued_bytes,
                        "inflightBytes": pool.inflight_bytes, "replacements": pool.replacements,
                        "lastFailure": pool.last_failure, "idleMs": int((time.monotonic() - pool.last_use) * 1000),
                        "generations": [
                            {"generation": s.process.generation if s.process else "", "state": s.state,
                             "logBytes": s.process.log_bytes if s.process else 0} for s in pool.slots]}
            pools.append(snapshot)
        return {"required": len(self.required), "missing": sum(not self.is_ready(k) for k in self.required),
                "workers": sum(p["workers"] for p in pools), "maxWorkers": self.max_workers,
                "ready": sum(p["ready"] for p in pools), "busy": sum(p["busy"] for p in pools),
                "queued": self.total_queued, "queuedBytes": self.queued_bytes,
                "inflightBytes": self.inflight_bytes, "pools": pools}

    def resource_usage(self):
        """OS accounting for live worker generations, sampled outside the request hot path."""
        total = {"cpuSeconds": 0.0}
        for pool in self.pools.values():
            for slot in pool.slots:
                if slot.process and slot.state in ("READY", "BUSY"):
                    for name, value in slot.process.usage().items():
                        total[name] = total.get(name, 0) + value
        return total

    async def infer(self, key, task_id, attempt_id, input_bytes, timeout_ms, *, stages=None):
        loop = asyncio.get_running_loop()
        now = loop.time()
        if type(timeout_ms) is not int or not 0 < timeout_ms <= 86_400_000:
            raise RuntimeFailure("TIMEOUT" if timeout_ms == 0 else "INVALID_INPUT", "invalid remaining budget")
        deadline = now + timeout_ms / 1000
        if not all(isinstance(v, str) and 0 < len(v.encode("utf-8")) <= 160 for v in (task_id, attempt_id)):
            raise RuntimeFailure("INVALID_INPUT", "invalid task or attempt identity")
        if not isinstance(input_bytes, bytes) or len(input_bytes) > self.max_input:
            raise RuntimeFailure("INVALID_INPUT", "invalid or oversized input")
        identity = (key, task_id)
        while self.recent and next(iter(self.recent.values())) <= now:
            self.recent.popitem(last=False)
        if identity in self.active or identity in self.recent:
            raise RuntimeFailure("UNKNOWN_OUTCOME", "task was already admitted on this runtime")
        pool = self.pools.get(key)
        if not self.is_ready(key):
            raise RuntimeFailure("UNAVAILABLE", "model has no healthy prepared worker")
        size = len(input_bytes)
        if size > min(self.max_inflight, self.project_inflight, self.pool_inflight):
            raise RuntimeFailure("NOT_ACCEPTED", "input exceeds in-flight byte quota")
        slot = self._available(pool, size) if not pool.queue else None
        if slot is None:
            project = self._project(key.project_id)
            if (not self.queue_wait or len(pool.queue) >= self.max_pool_queue or self.total_queued >= self.max_queue
                    or sum(len(p.queue) for p in project) >= self.project_queue
                    or pool.queued_bytes + size > self.pool_queue_bytes or self.queued_bytes + size > self.max_queued_bytes
                    or sum(p.queued_bytes for p in project) + size > self.project_queue_bytes):
                if stages:
                    stages.add("WORKER_QUEUE", "NOT_ACCEPTED", now, inputBytes=size)
                raise RuntimeFailure("NOT_ACCEPTED", "worker queue is full")
        job = Attempt(task_id, attempt_id, input_bytes, deadline, loop.create_future(), size)
        job.stages = stages
        self.active[identity] = job
        pool.last_use = time.monotonic()
        if slot:
            self._assign(pool, slot, job)
        else:
            pool.queue[task_id] = job
            pool.queued_bytes += size
            self.queued_bytes += size
            self.total_queued += 1
            job.timer = loop.call_at(min(deadline, now + self.queue_wait), self._expired, key, task_id, attempt_id)
        try:
            return await asyncio.shield(job.done)
        except asyncio.CancelledError:
            self._cancel(key, task_id, attempt_id)
            if job.done.done() and not job.done.cancelled():
                job.done.exception()
            raise

    def _available(self, pool, size):
        if (pool.state != "ONLINE" or self.inflight_bytes + size > self.max_inflight or
                pool.inflight_bytes + size > self.pool_inflight or
                sum(p.inflight_bytes for p in self._project(pool.key.project_id)) + size > self.project_inflight):
            return None
        return next((s for s in pool.slots if s.state == "READY" and s.process.process.returncode is None), None)

    def _dequeue(self, pool, job):
        if pool.queue.pop(job.task, None) is not None:
            pool.queued_bytes -= job.size
            self.queued_bytes -= job.size
            self.total_queued -= 1

    def _assign(self, pool, slot, job):
        self._dequeue(pool, job)
        if job.stages:
            job.stages.add("WORKER_QUEUE", "SUCCESS", job.admitted, inputBytes=job.size,
                           generation=slot.process.generation)
        if job.timer:
            job.timer.cancel()
        job.timer = asyncio.get_running_loop().call_at(job.deadline, self._expired, pool.key, job.task, job.attempt)
        slot.state, slot.job, job.slot = "BUSY", job, slot
        pool.inflight_bytes += job.size
        self.inflight_bytes += job.size
        slot.wake.set()

    def _dispatch(self):
        # One FIFO per version. Rotate projects after each grant of globally shared byte capacity.
        for _ in range(self.total_queued):
            granted = False
            for _ in range(len(self.projects)):
                project = self.projects[0]
                self.projects.rotate(-1)
                for pool in self._project(project):
                    if not pool.queue:
                        continue
                    job = next(iter(pool.queue.values()))
                    if asyncio.get_running_loop().time() >= job.timer.when():
                        self._expired(pool.key, job.task, job.attempt)
                        granted = True
                        break
                    slot = self._available(pool, job.size)
                    if slot:
                        self._assign(pool, slot, job)
                        granted = True
                        break
                if granted:
                    break
            if not granted:
                break

    def _finish(self, pool, job, *, data=None, error=None):
        if job.done.done():
            return
        if job.stages:
            outcome = error.kind if error else "SUCCESS"
            if job.execution_start is not None:
                job.stages.add("WORKER_EXECUTE", outcome, job.execution_start, inputBytes=job.size,
                               outputBytes=len(data) if data else 0, generation=job.slot.process.generation)
            elif not job.slot:
                job.stages.add("WORKER_QUEUE", outcome, job.admitted, inputBytes=job.size)
        self._dequeue(pool, job)
        self.active.pop((pool.key, job.task), None)
        job.timer.cancel()
        job.body = b""
        if job.slot is not None:
            self.recent[pool.key, job.task] = asyncio.get_running_loop().time() + self.dedup_seconds
            if len(self.recent) > self.dedup_capacity:
                self.recent.popitem(last=False)
        if error is None:
            job.done.set_result(data)
        else:
            job.done.set_exception(error)

    def _interrupt(self, pool, job, error):
        self._finish(pool, job, error=error)
        if job.slot:
            job.slot.state = "CANCELLING"
            if job.slot.io:
                job.slot.io.cancel()
            job.slot.wake.set()

    def _expired(self, key, task, attempt):
        job = self.active.get((key, task))
        if job is not None and job.attempt == attempt:
            loop = asyncio.get_running_loop()
            when = job.timer.when()
            if loop.time() < when:
                # Event loops may wake a timer one clock tick early, particularly on Windows.
                job.timer = loop.call_at(when, self._expired, key, task, attempt)
                return
            kind = "TIMEOUT" if job.slot or loop.time() >= job.deadline else "NOT_ACCEPTED"
            self._interrupt(self.pools[key], job, RuntimeFailure(kind, "model execution or queue budget expired"))

    def _cancel(self, key, task, attempt):
        job = self.active.get((key, task))
        if job is None or job.attempt != attempt:
            return False
        self._interrupt(self.pools[key], job, RuntimeFailure("CANCELLED", "model attempt cancelled"))
        return True

    async def cancel(self, key, task_id, attempt_id):
        return self._cancel(key, task_id, attempt_id)

    def _release(self, pool, slot):
        if slot.job:
            pool.last_use = time.monotonic()
            pool.inflight_bytes -= slot.job.size
            self.inflight_bytes -= slot.job.size
            slot.job.slot = None
            slot.job = None

    async def _exchange(self, slot, op, task, attempt, content, limit):
        slot.io = asyncio.create_task(slot.process.exchange(op, task, attempt, content, limit))
        try:
            return await slot.io
        finally:
            slot.io = None

    async def _serve(self, pool, slot):
        started = time.monotonic()
        slot.process = await WorkerProcess.start(pool.python, pool.root, pool.threads, pool.memory)
        self.event("WORKER_START", key=pool.key, since=started, generation=slot.process.generation)
        if pool.state not in ("WARMING", "ONLINE"):
            return False
        slot.prepare_started = time.monotonic()
        async with asyncio.timeout(pool.startup_seconds):
            head, body = await self._exchange(slot, "prepare", "", "", pool.options, wire.MAX_CONTROL)
        if head["kind"] != "SUCCESS":
            raise RuntimeFailure("MODEL_ERROR", head["detail"])
        contract = wire.decode(body)
        if not isinstance(contract, dict) or not isinstance(contract.get("contractDigest"), str):
            raise wire.ProtocolError("missing worker contract")
        if pool.contract is not None and pool.contract != contract:
            raise RuntimeFailure("MODEL_ERROR", "workers disagree on frozen contract")
        pool.contract = contract
        self.event("MODEL_LOAD_WARMUP", key=pool.key, since=slot.prepare_started,
                   generation=slot.process.generation, inputBytes=len(pool.options), outputBytes=len(body),
                   warmupCases=pool.warmup_cases, resourceModules=pool.resource_modules)
        slot.prepare_started = None
        slot.state = "READY"
        if pool.state == "WARMING" and all(s.state == "READY" and s.process.process.returncode is None for s in pool.slots):
            pool.state = "ONLINE"
            pool.prepared.set_result(None)
        while pool.state in ("ONLINE", "WARMING") or slot.job is not None:
            if slot.job is None:
                slot.state = "READY"
                slot.wake.clear()
                self._dispatch()
                if slot.job is None:
                    # Poll returncode as well: a model-created child may hold stderr across a worker crash.
                    try:
                        await asyncio.wait_for(slot.wake.wait(), .25)
                    except TimeoutError:
                        pass
                    if slot.process.process.returncode is not None:
                        raise EOFError("worker exited")
                    continue
            job = slot.job
            if job.done.done() or asyncio.get_running_loop().time() >= job.deadline:
                if not job.done.done():
                    self._expired(pool.key, job.task, job.attempt)
                return False
            job.execution_start = time.monotonic()
            head, body = await self._exchange(slot, "infer", job.task, job.attempt, job.body, self.max_output)
            if head["kind"] == "SUCCESS" and not job.done.done():
                # Large frames are checked off-loop with at most one validation per reserved worker.
                valid = (await asyncio.to_thread(self._object_frame, body) if len(body) > 32 * 1024
                         else self._object_frame(body))
                if not valid:
                    raise wire.ProtocolError("worker result is not an encoded object")
            if job.done.done() or asyncio.get_running_loop().time() >= job.deadline:
                if not job.done.done():
                    self._expired(pool.key, job.task, job.attempt)
                return False
            if head["kind"] == "SUCCESS":
                self._finish(pool, job, data=body)
            else:
                self._finish(pool, job, error=RuntimeFailure(head["kind"], head["detail"]))
            if head["retire"]:
                pool.last_failure = head["detail"]
                return False
            self._release(pool, slot)
            self._dispatch()
        return True

    @staticmethod
    def _object_frame(body):
        return isinstance(wire.decode(body), dict)

    async def _maintain(self, pool, slot):
        while pool.state in ("WARMING", "ONLINE"):
            graceful = False
            problem = None
            started = time.monotonic()
            slot.state = "STARTING"
            try:
                graceful = await self._serve(pool, slot)
            except asyncio.CancelledError:
                pass  # The private I/O was cancelled. This owner must still reap the process.
            except RuntimeFailure as exc:
                problem = exc
            except TimeoutError:
                problem = RuntimeFailure("TIMEOUT", "worker startup deadline expired")
            except (OSError, EOFError, ValueError, KeyError) as exc:
                problem = RuntimeFailure("UNAVAILABLE", "worker exited or IPC failed: " + type(exc).__name__)
            finally:
                generation = {"generation": slot.process.generation} if slot.process else {}
                ids = slot.job.stages.ids if slot.job and slot.job.stages else {}
                reason = problem.kind if problem else "CANCELLED"
                if slot.job and slot.job.done.done() and not slot.job.done.cancelled():
                    failure = slot.job.done.exception()
                    if isinstance(failure, RuntimeFailure):
                        reason = failure.kind
                if slot.prepare_started is not None:
                    self.event("MODEL_LOAD_WARMUP", reason, key=pool.key, since=slot.prepare_started,
                               warmupCases=pool.warmup_cases, resourceModules=pool.resource_modules,
                               inputBytes=len(pool.options), **generation)
                    slot.prepare_started = None
                elif not slot.process:
                    self.event("WORKER_START", reason, key=pool.key, since=started)
                if problem:
                    pool.last_failure = problem.detail
                    if pool.state == "WARMING":
                        self._begin_drain(pool, problem)
                slot.state = "RETIRING"
                if slot.job is not None and not slot.job.done.done():
                    self._finish(pool, slot.job, error=problem or RuntimeFailure("UNAVAILABLE", "worker retired"))
                if slot.process:
                    # Keep the physical slot and input-byte reservation through process-tree cleanup.
                    releasing = time.monotonic()
                    await slot.process.stop(graceful, self.grace)
                    self.event("WORKER_RELEASE", key=pool.key, since=releasing, **generation, **ids)
                slot.process = None
                self._release(pool, slot)
                self._dispatch()
            if pool.state not in ("WARMING", "ONLINE"):
                break
            pool.replacements += 1
            self.event("WORKER_REPLACE", reason, key=pool.key, **generation, **ids)
            now = time.monotonic()
            while slot.failures and slot.failures[0] < now - 30:
                slot.failures.popleft()
            slot.failures.append(now)
            delay = min(2, .05 * 2 ** min(len(slot.failures) - 1, 6))
            if len(slot.failures) >= 5:
                slot.state, delay = "CIRCUIT_OPEN", 15
            slot.wake.clear()
            try:
                await asyncio.wait_for(slot.wake.wait(), delay * random.uniform(.8, 1.2))
            except TimeoutError:
                pass
        slot.state = "EXITED"

    def _begin_drain(self, pool, problem=None, force=False):
        if pool.state != "DRAINING":
            self.event("POOL_DRAIN", problem.kind if problem else "SUCCESS", key=pool.key)
        pool.state = "DRAINING"
        if not pool.prepared.done():
            pool.prepared.set_exception(problem or RuntimeFailure("UNAVAILABLE", "preparation cancelled"))
        for job in list(pool.queue.values()):
            self._finish(pool, job, error=RuntimeFailure("NOT_ACCEPTED", "pool is draining"))
        for slot in pool.slots:
            if slot.job is not None and force and not slot.job.done.done():
                self._interrupt(pool, slot.job, RuntimeFailure("CANCELLED", "runtime is closing"))
            elif slot.job is None and slot.io:
                slot.io.cancel()
            slot.wake.set()

    async def drain(self, key):
        pool = self.pools.get(key)
        if pool is None:
            return
        self._begin_drain(pool)
        await asyncio.shield(asyncio.gather(*(s.manager for s in pool.slots)))
        if self.pools.get(key) is pool:
            self.pools.pop(key)
            if not self._project(key.project_id):
                self.projects.remove(key.project_id)

    async def drain_idle_drafts(self, draft_keys, referenced_keys, *, idle_ms=60_000):
        """Management supplies exact eligible draft keys and currently protected version references."""
        _bound(idle_ms, "idle_ms", 86_400_000, 0)
        drafts = set(draft_keys) - set(referenced_keys)
        before = time.monotonic() - idle_ms / 1000
        retiring = []
        for key, pool in self.pools.items():
            if (key in drafts and key not in self.required and pool.state == "ONLINE" and pool.last_use <= before and not pool.queue
                    and all(s.state == "READY" and s.job is None for s in pool.slots)):
                # Close admission in the same event-loop turn as the idle and reference checks.
                self._begin_drain(pool)
                retiring.append(key)
        await asyncio.gather(*(self.drain(key) for key in retiring))
        return retiring

    async def close(self):
        self.closed = True
        for pool in self.pools.values():
            self._begin_drain(pool, force=True)
        await asyncio.gather(*(self.drain(key) for key in list(self.pools)))
