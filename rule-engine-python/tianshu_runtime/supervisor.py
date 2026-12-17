"""在同一个事件循环内管理模型进程池。请求从受理、排队到执行和取消共用一套时间与资源预算。"""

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
    """进程池和去重记录使用的不可变键。项目、模型、执行版本及摘要、环境版本及摘要、基座摘要七项共同确定一次执行的归属。"""
    project_id: str
    model_id: str
    execution_version: str
    execution_digest: str
    environment_version_id: str
    env_digest: str
    base_profile_digest: str

    def __post_init__(self):
        """构造后自动检查七项身份字段，必须都是不超过 256 字符的非空字符串。字段不完整时抛出 ValueError，避免错误复用进程池。"""
        if any(not isinstance(v, str) or not v or len(v) > 256 for v in asdict(self).values()):
            raise ValueError("all seven immutable model identity fields are required")


class RuntimeFailure(Exception):
    """主管向 RPC 层传递可识别的失败结果。调用方按 kind 判断未受理、超时、取消、模型错误等情况。"""
    def __init__(self, kind, detail):
        """kind 为平台结果码，detail 为内部诊断。异常消息最多保留 400 个字符，管理和执行接口分别决定能否回传详情。"""
        self.kind = kind
        self.detail = str(detail)[:400]
        super().__init__(self.detail)


@dataclass(eq=False)
class Attempt:
    """保存单次任务尝试的标识、输入字节及其大小、事件循环截止时刻（秒）和结果 Future。
    受理时创建，排队期间持有定时器，分配到进程后还会绑定槽位，最终由主管完成 done。
    """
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
    """一个可反复更换 Worker 进程的并发位置。manager 负责该位置的整个生命周期，io 指向可取消的当前通信，wake 用于唤醒等待中的调度。"""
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
    """聚合同一 ModelKey 的解释器、模型目录、配置指纹及准备参数。每个槽位有独立进程，线程和内存预算按进程计算。
    预热通过后共享冻结契约，排队请求按顺序等待，输入字节分别计入排队与执行配额。
    """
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
    """检查名为 name 的配置 value 是 minimum 到 maximum 之间的整数，含两端。合法时返回原值，布尔值或越界值触发 ValueError。"""
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError(f"{name} must be an integer in [{minimum}, {maximum}]")
    return value


class Supervisor:
    """在一个事件循环内调度同类进程池。先 prepare 绑定冻结版本，infer 提交单次请求，最后用 drain 释放版本或用 close 关闭全部进程。
    线上与预览各有独立实例，进程、任务去重和字节预算互不占用。
    """
    def __init__(self, *, max_workers=None, max_pool_queue=2, max_queue_wait_ms=25,
                 max_queued=None, max_queued_bytes=16 << 20, max_inflight_bytes=32 << 20,
                 max_input_bytes=1 << 20, max_output_bytes=4 << 20,
                 max_project_workers=None, max_project_queued=None, max_pool_queued_bytes=None,
                 max_project_queued_bytes=None, max_project_inflight_bytes=None, max_pool_inflight_bytes=None,
                 cpu_budget=None, memory_budget_bytes=0, worker_memory_bytes=0,
                 startup_timeout_ms=60_000, shutdown_grace_ms=300, dedup_seconds=60, dedup_capacity=8192):
        """max_workers、max_project_workers 限制进程数。全局、项目、单池的排队条数及排队和执行中字节上限分别生效。
        max_input_bytes、max_output_bytes 限制单次载荷。cpu_budget 按原生线程数分配，内存预算与单进程默认上限以字节计。
        排队等待、启动超时和关闭宽限均用毫秒。dedup_seconds 和 dedup_capacity 限制已分派任务的去重时间与记录数。
        """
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
        """将阶段 stage、结果码 outcome 和经筛选的 fields 按当前线上或预览模式送入生命周期日志，未绑定日志时直接返回。"""
        if self.journal is not None:
            self.journal.emit(self.mode, stage, outcome, **fields)

    def set_required(self, keys):
        """按最新在线清单 keys 整体替换必须常驻的版本集合，并清除已转为常驻或已到期的临时保留记录。"""
        self.required = frozenset(keys)
        now = time.monotonic()
        self.reservations = {key: until for key, until in self.reservations.items()
                             if key not in self.required and until > now}

    def reserve(self, key, seconds):
        """发布事务完成前将版本 key 临时保留 seconds 秒。仅延长已有期限，已在在线清单中的版本由清单保护。"""
        if key not in self.required:
            self.reservations[key] = max(self.reservations.get(key, 0), time.monotonic() + seconds)

    def _protected(self, key):
        """容量不足时按 key 查询在线清单与临时保留期限，返回该版本是否应排除在自动回收候选之外。"""
        return key in self.required or self.reservations.get(key, 0) > time.monotonic()

    def _fits(self, key, workers, threads, memory, pools):
        """在现有 pools 基础上，判断为 key 新增 workers 个进程能否满足节点、项目和 CPU、内存配额。
        threads 和 memory 分别为每进程线程数及内存字节数。启用总内存预算时，未指定单进程额度也视为放不下。
        """
        return (workers + sum(len(p.slots) for p in pools) <= self.max_workers
                and workers + sum(len(p.slots) for p in pools if p.key.project_id == key.project_id) <= self.max_project_workers
                and workers * threads + sum(len(p.slots) * p.threads for p in pools) <= self.cpu_budget
                and (not self.memory_budget or memory and workers * memory + sum(len(p.slots) * p.memory for p in pools) <= self.memory_budget))

    async def _make_room(self, key, workers, threads, memory):
        """准备 key 前按 workers 数量、单进程 threads 和 memory 字节数检查资源。确认能腾出足够空间后，优先回收本项目空闲最久的可丢弃版本。
        等待退池后重新检查容量。全部合格候选都不足时抛出 NOT_ACCEPTED，避免无效回收。
        """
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
        """为 key 指定虚拟环境解释器 python、模型根目录 root 和入口及资源配置 config。disposable 允许空闲且无保护时自动回收。
        相同绑定的并发调用共享预热结果。首轮全部进程就绪并通过契约核验后返回契约副本，绑定冲突或准备失败抛出 RuntimeFailure。
        """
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
        """按 project_id 返回当前主管中属于该项目的进程池列表，供跨版本统计字节配额和轮转调度。"""
        return [p for p in self.pools.values() if p.key.project_id == project_id]

    def is_ready(self, key):
        """查询 key 对应的池是否在线且至少有一个存活的就绪或忙碌进程。返回 True 时仍须检查空闲槽位和排队额度。"""
        pool = self.pools.get(key)
        return bool(pool and pool.state == "ONLINE" and any(
            s.state in ("READY", "BUSY") and s.process is not None and s.process.process.returncode is None
            for s in pool.slots))

    def capacity(self):
        """为容量 RPC 生成当前快照，返回常驻与缺失数、进程和排队计数、输入字节占用及各池的空闲毫秒数、代次和日志字节数。"""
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
        """在推理路径之外按需采样存活且就绪或忙碌的进程，按指标累加并返回 CPU 秒数和当前平台可提供的内存字节统计。"""
        total = {"cpuSeconds": 0.0}
        for pool in self.pools.values():
            for slot in pool.slots:
                if slot.process and slot.state in ("READY", "BUSY"):
                    for name, value in slot.process.usage().items():
                        total[name] = total.get(name, 0) + value
        return total

    async def infer(self, key, task_id, attempt_id, input_bytes, timeout_ms, *, stages=None):
        """给已就绪的 key 提交 JSON 字节串 input_bytes。按版本和 task_id 去重，用 attempt_id 精确取消，timeout_ms 包含排队与执行时间。
        若传入 stages 则记录实际经过的阶段。成功返回输出 JSON 字节串，配额不足、重复任务或执行失败等通过 RuntimeFailure 区分。
        """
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
        """为大小为 size 字节的输入检查节点、项目、pool 三层执行中配额，返回首个存活且空闲的槽位。池未上线或资源不足时返回 None。"""
        if (pool.state != "ONLINE" or self.inflight_bytes + size > self.max_inflight or
                pool.inflight_bytes + size > self.pool_inflight or
                sum(p.inflight_bytes for p in self._project(pool.key.project_id)) + size > self.project_inflight):
            return None
        return next((s for s in pool.slots if s.state == "READY" and s.process.process.returncode is None), None)

    def _dequeue(self, pool, job):
        """从 pool 的等待队列移除 job。只有实际移除时才扣减池与主管的排队字节及总条数，因此直接分派和重复清理也可调用。"""
        if pool.queue.pop(job.task, None) is not None:
            pool.queued_bytes -= job.size
            self.queued_bytes -= job.size
            self.total_queued -= 1

    def _assign(self, pool, slot, job):
        """将 pool 中的 job 交给空闲 slot，结清排队配额，按原截止时刻重设定时器，登记执行中字节并唤醒处理进程。"""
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
        """槽位可用或字节配额释放时触发。轮转项目并按版本从队首处理过期或可执行的请求，当前没有可分派任务时停止。"""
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
        """仅首次完成 pool 中的 job，清理计时和输入引用，并用 data 字节或 error 异常完成等待中的 Future。
        只有已分派任务进入去重记录。执行中的字节配额仍由槽位持有，直到 _release 才扣除。
        """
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
        """用 error 结束 pool 中的 job，若已分派则标记槽位正在取消并停止当前通信，由维护任务回收进程。"""
        self._finish(pool, job, error=error)
        if job.slot:
            job.slot.state = "CANCELLING"
            if job.slot.io:
                job.slot.io.cancel()
            job.slot.wake.set()

    def _expired(self, key, task, attempt):
        """定时器按版本 key、任务 task 和尝试 attempt 定位仍有效的请求。提前唤醒时重新计时，
        达到总期限或执行超时返回 TIMEOUT，仅排队等待额度用尽则返回 NOT_ACCEPTED。
        """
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
        """按 key、task、attempt 查找同一次有效尝试，匹配时立即中断并返回 True，已结束或尝试不符时返回 False。"""
        job = self.active.get((key, task))
        if job is None or job.attempt != attempt:
            return False
        self._interrupt(self.pools[key], job, RuntimeFailure("CANCELLED", "model attempt cancelled"))
        return True

    async def cancel(self, key, task_id, attempt_id):
        """取消 RPC 传入版本 key、任务 task_id 和尝试 attempt_id。返回是否命中并发起取消，槽位的进程回收由维护任务继续处理。"""
        return self._cancel(key, task_id, attempt_id)

    def _release(self, pool, slot):
        """请求正常结束或进程树清理完毕后调用，解除 pool 中 slot 与任务的双向关联，归还输入字节配额并更新最后使用时间。"""
        if slot.job:
            pool.last_use = time.monotonic()
            pool.inflight_bytes -= slot.job.size
            self.inflight_bytes -= slot.job.size
            slot.job.slot = None
            slot.job = None

    async def _exchange(self, slot, op, task, attempt, content, limit):
        """将 slot 的单次通信登记为可取消任务。传入操作 op、任务 task、尝试 attempt、请求字节 content 和响应体字节上限 limit。
        返回响应头和响应体，完成或异常后都清除当前通信引用。
        """
        slot.io = asyncio.create_task(slot.process.exchange(op, task, attempt, content, limit))
        try:
            return await slot.io
        finally:
            slot.io = None

    async def _serve(self, pool, slot):
        """为 pool 的 slot 启动一代进程并完成加载、契约一致性检查和预热，然后依次处理分配的任务。
        返回 True 表示正常退池，可运行关闭钩子。超时或需淘汰进程时返回 False 或抛出异常，交给维护任务收尾。
        """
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
        """交付结果前解析响应体字节 body，返回最外层是否为 JSON 对象。编码或结构超限会抛出异常，较大响应由线程执行此检查。"""
        return isinstance(wire.decode(body), dict)

    async def _maintain(self, pool, slot):
        """每个 pool 的 slot 各有一个常驻维护任务。负责启动、处理故障、回收进程树及配额，必要时延迟启动下一代。
        首次预热失败触发整个池退出。在线进程反复失败时延长退避时间，已分派的请求不会自动重发。
        """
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
        """立即关闭 pool 的新请求入口并拒绝排队任务。problem 传给仍在等待预热的调用方，force 为真时还中断正在执行的任务。
        此步骤与空闲检查在同一轮事件循环完成，等待进程退出由 drain 负责。
        """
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
        """按版本 key 停止受理，等待执行中的请求结束和所有维护任务回收进程，再移除该池。版本已不存在时直接返回。"""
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
        """在管理端给出的 draft_keys 中排除 referenced_keys 和在线必需版本，只回收无排队、所有槽位空闲且已闲置至少 idle_ms 毫秒的池。
        先关闭受理再等待进程退出，返回本次实际退池的版本标识列表。
        """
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
        """关闭服务时调用。阻止新版本准备，强制取消各池正在执行的任务，等待所有进程树清理和进程池移除后返回。"""
        self.closed = True
        for pool in self.pools.values():
            self._begin_drain(pool, force=True)
        await asyncio.gather(*(self.drain(key) for key in list(self.pools)))
