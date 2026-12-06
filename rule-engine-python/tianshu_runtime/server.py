"""认证控制面、不可变版本注册，以及到有界进程池的数据面。"""
import asyncio
from contextlib import contextmanager
from dataclasses import asdict
from functools import wraps
import hmac
import json
import logging
import os
from pathlib import Path
import re
import signal
import sqlite3
import sys
import uuid
import tarfile
import time
import zipfile

from filelock import FileLock, Timeout as LockTimeout
import grpc

from .artifacts import ArtifactStore, encoded, hashed, safe_digest
from .environments import Environments, atomic_json
from .protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc
from .residency import read_online, write_online
from .supervisor import ModelKey, RuntimeFailure, Supervisor
from .telemetry import CallStages, LifecycleJournal
from .wheelhouse import CPU_PROFILES


RPC_MESSAGE_LIMIT = 8 << 20


def document(value):
    return pb.Document(json=encoded(value))


def model_key(message):
    return ModelKey(**{field.name: getattr(message, field.name) for field in message.DESCRIPTOR.fields})


def checked_scope(project, model=None):
    if not re.fullmatch(r"0|[1-9]\d{0,18}", project) or (model is not None and not re.fullmatch(r"[1-9]\d{0,18}", model)):
        raise ValueError("模型或项目身份无效")


class ControlBusy(ValueError):
    pass


def secure(management=True):
    def decorate(fn):
        @wraps(fn)
        async def call(self, request, context):
            ticket = dict(context.invocation_metadata()).get("authorization", "")
            expected = self.admin if management else self.execute
            if not hmac.compare_digest(ticket.encode(), ("Bearer " + expected).encode()):
                await context.abort(grpc.StatusCode.PERMISSION_DENIED, "Runtime 调用凭据不匹配")
            try:
                return await fn(self, request, context)
            except RuntimeFailure as exc:
                detail = (str(exc.kind) + " " + exc.detail) if management else str(exc.kind)
                await context.abort(grpc.StatusCode.FAILED_PRECONDITION, detail)
            except (zipfile.BadZipFile, tarfile.TarError):
                await context.abort(grpc.StatusCode.INVALID_ARGUMENT, "模型归档格式错误或文件不完整")
            except sqlite3.Error:
                await context.abort(grpc.StatusCode.UNAVAILABLE, "Runtime 生命周期事件暂不可读写")
            except (ValueError, KeyError, TypeError, OSError) as exc:
                # Control RPCs return bounded diagnostic text to trusted operators, without model inputs.
                detail = str(exc)[:750] if management and isinstance(exc, ValueError) else "模型或制品不可用"
                await context.abort(grpc.StatusCode.FAILED_PRECONDITION, detail)
        return call
    return decorate


class Service(rpc.PythonRuntimeServicer):
    def __init__(self, root, local, exchange, envs, supervisor, admin, execute, store=None, *, journal=None):
        if min(len(admin), len(execute)) < 32 or hmac.compare_digest(admin, execute):
            raise ValueError("请配置两个不同的、至少 32 字符的管理与执行凭据")
        self.admin, self.execute = admin, execute
        self.root, self.local = root, local
        self.envs, self.supervisor = envs, supervisor
        self.preview = preview_supervisor(supervisor)
        self.journal = journal if journal is not None else LifecycleJournal(root, local)
        self.journal_reads = asyncio.Semaphore(2)
        self.supervisor.journal = self.preview.journal = self.journal
        self.preview.mode = "PREVIEW"
        self.preview_control = asyncio.Semaphore(1)
        self.store = store or ArtifactStore(local / "artifacts", exchange)
        self.jobs = root / "jobs"
        self.records = root / "versions"
        self.jobs.mkdir(parents=True, exist_ok=True)
        self.records.mkdir(parents=True, exist_ok=True)
        self.control = asyncio.Semaphore(2)
        self.revision, required = read_online(root)
        self.supervisor.set_required(required)
        self.recovery = None
        self.building = None
        sources = Path(__file__).parent
        self.worker_revision = hashed(encoded([(p.name, hashed(p.read_bytes().replace(b"\r\n", b"\n")))
                                               for p in sorted(sources.glob("*.py"))
                                               if p.stem in {"worker", "wire", "schema", "contract"}]))

    def record_path(self, key):
        checked_scope(key.project_id, key.model_id)
        return self.records / key.project_id / key.model_id / (safe_digest(key.execution_digest) + ".json")

    def record(self, key):
        path = self.record_path(key)
        if not path.is_file():
            raise ValueError("未找到冻结执行版本")
        row = json.loads(path.read_bytes())
        if row["key"] != asdict(key):
            raise ValueError("模型执行身份不匹配")
        return row

    def cold_marker(self, key):
        # Per-node residency. Frozen records and shared artifacts survive eviction.
        return self.local / "cold-drafts" / self.record_path(key).relative_to(self.records)

    async def close(self):
        started = time.monotonic()
        await asyncio.gather(self.supervisor.close(), self.preview.close())
        if self.building is not None:
            # Cancelling an asyncio scheduler cannot stop its uv build thread. Persist the actual terminal result.
            await asyncio.gather(self.building, return_exceptions=True)
        self.journal.emit("RUNTIME", "RUNTIME_STOP", since=started)
        await self.journal.close()

    @secure()
    async def ReadLifecycleEvents(self, request, context):
        return await self.journal_rpc(context, self.journal.read, request.limit or 100)

    @secure()
    async def AckLifecycleEvents(self, request, context):
        return await self.journal_rpc(context, self.journal.ack, request.node_id, request.event_ids)

    async def journal_rpc(self, context, operation, *args):
        if self.journal_reads.locked():
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "Runtime 生命周期事件通道正忙")
        async with self.journal_reads:
            return document(await asyncio.to_thread(operation, *args))

    @contextmanager
    def management_event(self, stage, **fields):
        started = time.monotonic()
        outcome = "SUCCESS"
        try:
            yield fields
        except (Exception, asyncio.CancelledError) as exc:
            if isinstance(exc, RuntimeFailure):
                outcome = exc.kind
            elif isinstance(exc, ControlBusy):
                outcome = "NOT_ACCEPTED"
            elif isinstance(exc, asyncio.CancelledError):
                outcome = "CANCELLED"
            elif isinstance(exc, TimeoutError):
                outcome = "TIMEOUT"
            elif isinstance(exc, (ValueError, KeyError, TypeError, zipfile.BadZipFile, tarfile.TarError)):
                outcome = "INVALID_INPUT"
            else:
                outcome = "UNAVAILABLE"
            raise
        finally:
            self.journal.emit("RUNTIME", stage, outcome, since=started, **fields)

    @secure()
    async def Catalog(self, request, context):
        checked_scope(request.project_id)
        return document(await asyncio.to_thread(self.envs.catalog, request.project_id))

    @secure()
    async def GetProfiles(self, request, context):
        names = {"custom": "自定义 CPU", "general-cpu": "通用 CPU", "torch-pyg-cpu": "Torch / PyG CPU"}
        return document([{"id": key, "name": names.get(key, key)} for key in CPU_PROFILES])

    @secure()
    async def Inspect(self, request, context):
        with self.management_event("MODEL_INSPECT", projectId=request.project_id) as summary:
            checked_scope(request.project_id)
            if self.control.locked():
                raise ControlBusy("模型检查通道正忙")
            async with self.control:
                tree = await asyncio.to_thread(self.store.materialize, request.filename, request.package_digest)
                process = await asyncio.create_subprocess_exec(sys.executable, "-I", "-S", "-B",
                    str(Path(__file__).with_name("inspect_source.py")), str(self.store.trees / tree["treeDigest"]),
                    stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
                try:
                    async with asyncio.timeout(10):
                        output, _ = await process.communicate()
                    if process.returncode:
                        raise ValueError("入口静态解析失败")
                    candidates = json.loads(output)
                    response = document({**tree, "candidates": candidates})
                    summary.update(candidateCount=len(candidates), outputBytes=response.ByteSize())
                    return response
                finally:
                    if process.returncode is None:
                        process.kill()
                        await process.wait()

    @secure()
    async def BuildEnvironment(self, request, context):
        checked_scope(request.project_id)
        requirements = self.envs.requirements(list(request.requirements))
        profile = request.profile or "custom"
        if profile not in CPU_PROFILES:
            raise ValueError("此基座未提供选定的环境模板")
        if not request.name.strip() or len(request.name) > 100:
            raise ValueError("请填写环境名称")
        # The queue and claim are shared across replicas. A node crash releases the lease.
        def submit():
            with self.job_state_lock():
                if sum(1 for p in self.jobs.glob("*.json") if json.loads(p.read_bytes())["state"] in {"PENDING", "RUNNING"}) >= 16:
                    raise ValueError("环境构建队列已满")
                job = dict(jobId=uuid.uuid4().hex, project=request.project_id, name=request.name,
                           requirements=requirements, profile=profile, state="PENDING")
                atomic_json(self.jobs / (job["jobId"] + ".json"), job)
                return job
        return document(await asyncio.to_thread(submit))

    def job_state_lock(self):
        # A Windows reader can deny atomic replacement. Bind every job snapshot and replacement to this lock.
        return FileLock(str(self.jobs / "submit.lock"), timeout=5)

    def claim_job(self):
        with self.job_state_lock():
            for path in sorted(self.jobs.glob("*.json")):
                job = json.loads(path.read_bytes())
                if job["state"] in {"PENDING", "RUNNING"}:
                    job["state"] = "RUNNING"
                    atomic_json(path, job)
                    return path, job

    def build_next_job(self):
        try:
            with FileLock(str(self.jobs / "build.lock"), timeout=0):
                claimed = self.claim_job()
                if claimed is None:
                    return
                path, job = claimed
                started = time.monotonic()
                try:
                    job["environment"] = self.envs.build(job["project"], job["name"], job["requirements"],
                                                        profile=job.get("profile", "custom"))
                    job["state"] = "READY"
                except Exception as exc:
                    job.update(state="FAILED", detail=str(exc)[:1500])
                with self.job_state_lock():
                    atomic_json(path, job)
                return started, job
        except LockTimeout:
            pass

    async def run_job(self):
        completed = await asyncio.to_thread(self.build_next_job)
        if completed is not None:
            started, job = completed
            success = job["state"] == "READY"
            requirements = job.get("requirements")
            environment = job.get("environment")
            self.journal.emit("RUNTIME", "ENVIRONMENT_BUILD", "SUCCESS" if success else "FAILED", since=started,
                              projectId=job.get("project"), taskId=job.get("jobId", ""),
                              requirementCount=len(requirements) if isinstance(requirements, list) else 0,
                              environmentVersionId=environment.get("id") if success and isinstance(environment, dict) else "")

    async def run_jobs(self):
        while True:
            self.building = asyncio.create_task(self.run_job())
            await asyncio.shield(self.building)
            self.building = None
            await asyncio.sleep(1)

    @secure()
    async def GetOperation(self, request, context):
        checked_scope(request.project_id)
        if not re.fullmatch(r"[0-9a-f]{32}", request.job_id):
            raise ValueError("作业 ID 无效")
        def snapshot():
            with self.job_state_lock():
                return json.loads((self.jobs / (request.job_id + ".json")).read_bytes())
        job = await asyncio.to_thread(snapshot)
        if job["project"] != request.project_id:
            raise ValueError("未找到此项目的作业")
        return document(job)

    async def load(self, project, model, env_id, filename, digest, config, *, frozen=None, preview=False):
        checked_scope(project, model)
        control = self.preview_control if preview else self.control
        if control.locked():
            raise ControlBusy("预热通道正忙，请稍后再试")
        async with control:
            env, executable = await asyncio.to_thread(self.envs.resolve, project, env_id)
            tree = await asyncio.to_thread(self.store.materialize, filename, digest)
            source = {"entrypoint": config["entrypoint"], "warmupCases": config.get("warmupCases", []),
                      "workers": config.get("workers", 1)}
            for k in ("inputSchema", "outputSchema", "resources", "outputName", "initialize", "warmup", "shutdown",
                      "resourceModules", "nativeThreads", "memoryLimitBytes", "startupTimeoutMs"):
                if k in config:
                    source[k] = config[k]
            # Include the exact archive and the tree; never reuse another tenant's pool or a mutable environment alias.
            execution = hashed(encoded([project, model, env_id, env["envDigest"], env["baseProfileDigest"],
                                        digest, tree["treeDigest"], source, self.worker_revision]))
            key = ModelKey(project, model, execution, execution, env_id, env["envDigest"], env["baseProfileDigest"])
            if frozen is not None and frozen["key"] != asdict(key):
                raise ValueError("冻结执行身份与当前环境、制品或 Worker 修订不兼容")
            checked = {**source, "contractDigest": frozen["contractDigest"]} if frozen is not None else source
            pool = self.preview if preview else self.supervisor
            options = {**checked, "workers": 1} if preview else checked
            report = await pool.prepare(key, executable, self.store.trees / tree["treeDigest"], options, disposable=True)
            result = {**source, **report, **tree, "sourceControls": {**source, "environmentVersionId": env_id},
                      "packageDigest": digest, "environmentVersionId": env_id, "workerRevision": self.worker_revision,
                      "envDigest": key.env_digest, "baseProfileDigest": key.base_profile_digest,
                      "executionDigest": execution, "executionVersion": key.execution_version}
            if not preview:
                record = {"key": asdict(key), "filename": filename, "digest": digest, "source": source,
                          "tree": tree, "workerRevision": self.worker_revision, "contractDigest": report["contractDigest"]}
                await asyncio.to_thread(atomic_json, self.record_path(key), record)
                self.cold_marker(key).unlink(missing_ok=True)
            return key, result

    @secure()
    async def Prepare(self, request, context):
        raw = request.config_json
        with self.management_event("MODEL_PREPARE", projectId=request.project_id, modelId=request.model_id,
                                   environmentVersionId=request.environment_version_id, inputBytes=len(raw)) as summary:
            key, config = await self.load(request.project_id, request.model_id, request.environment_version_id,
                                          request.filename, request.package_digest, json.loads(raw))
            config_json = encoded(config)
            summary.update(outputBytes=len(config_json), executionVersion=key.execution_version,
                           executionDigest=key.execution_digest)
            return pb.Prepared(model=pb.ModelKey(**asdict(key)), config_json=config_json)

    async def restore(self, key, *, preview=False):
        row = await asyncio.to_thread(self.record, key)
        if row.get("workerRevision") != self.worker_revision or not row.get("contractDigest"):
            raise ValueError("冻结记录的 Worker 或契约修订不兼容，需要原执行器或重新验分发布")
        other, _ = await self.load(key.project_id, key.model_id, key.environment_version_id,
                                   row["filename"], row["digest"], row["source"], frozen=row, preview=preview)
        if other != key:
            raise ValueError("恢复的模型执行身份不匹配")

    @secure()
    async def GetCapacity(self, request, context):
        if not request.execution_digest:
            return document({**self.supervisor.capacity(), "preview": self.preview.capacity()})
        key = model_key(request)
        return document({"ready": self.supervisor.is_ready(key), "previewReady": self.preview.is_ready(key)})

    @secure()
    async def EnsureReady(self, request, context):
        key = model_key(request)
        self.record(key)
        # Keep the observed generation admissible while the approval or rule publication transaction commits.
        # The next authoritative snapshot takes permanent ownership of any online binding.
        self.supervisor.reserve(key, 120)
        return await self.ensure(key)

    @secure()
    async def EnsurePreview(self, request, context):
        key = model_key(request)
        if not self.preview.is_ready(key):
            await self.restore(key, preview=True)
        return document({"ready": self.preview.is_ready(key)})

    async def ensure(self, key):
        if not self.supervisor.is_ready(key):
            await self.restore(key)
        return document({"ready": self.supervisor.is_ready(key)})

    @secure()
    async def SyncResidency(self, request, context):
        keys = frozenset(model_key(message) for message in request.models)
        for key in keys:
            checked_scope(key.project_id, key.model_id)
            safe_digest(key.execution_digest)
        revision, desired = await asyncio.to_thread(write_online, self.root, request.as_of_micros, keys)
        if revision >= self.revision:
            self.revision = revision
            self.supervisor.set_required(desired)
        self.start_recovery()
        return document({"required": len(self.supervisor.required)})

    def start_recovery(self):
        if (self.recovery is None or self.recovery.done()) and any(
                not self.supervisor.is_ready(key) for key in self.supervisor.required):
            self.recovery = asyncio.create_task(self.recover_required())

    async def recover_required(self):
        for key in sorted(self.supervisor.required, key=lambda k: (k.project_id, k.model_id, k.execution_digest)):
            if key not in self.supervisor.required or self.supervisor.is_ready(key):
                continue
            try:
                await self.restore(key)
            except Exception as exc:
                logging.warning("在线冻结版本恢复未就绪 %s (%s)", key.execution_digest[:12], type(exc).__name__)

    @secure(False)
    async def Infer(self, request, context):
        return await self.infer(self.supervisor, request, context)

    @secure()
    async def InferPreview(self, request, context):
        return await self.infer(self.preview, request, context)

    async def infer(self, pool, request, context):
        start = time.monotonic()
        input_bytes = request.input_json
        stages = CallStages(request.trace_id, request.task_id, request.attempt_id, enabled=request.include_stage_summary)
        stages.add("INFER_RECEIVE", "SUCCESS", start, inputBytes=len(input_bytes))
        key = model_key(request.model)
        observed_key = key if key in pool.pools else None
        ms = request.remaining_ms
        if context.time_remaining() is not None:
            ms = min(ms, int(context.time_remaining() * 1000))
        try:
            if ms <= 0:
                outcome, result = "TIMEOUT", b""
            else:
                result = await pool.infer(key, request.task_id, request.attempt_id, input_bytes, ms, stages=stages)
                outcome = "SUCCESS"
        except RuntimeFailure as exc:
            outcome, result = exc.kind, b""
        except asyncio.CancelledError:
            await pool.cancel(key, request.task_id, request.attempt_id)
            pool.event("INFER_COMPLETE", "CANCELLED", key=observed_key, since=start, inputBytes=len(input_bytes), **stages.ids)
            raise
        stages.add("INFER_COMPLETE", outcome, start, inputBytes=len(input_bytes), outputBytes=len(result))
        if stages.enabled or outcome != "SUCCESS":
            pool.event("INFER_COMPLETE", outcome, key=observed_key, since=start, inputBytes=len(input_bytes),
                       outputBytes=len(result), **stages.ids)
        response = pb.InferResponse(model=request.model, task_id=request.task_id, attempt_id=request.attempt_id,
                                    outcome=outcome, output_json=result)
        if stages.enabled:
            summary = stages.encode()
            response.stage_summary_json = summary
            # Avoid a second protobuf serialization on normal responses. Strings can use up to four UTF-8 bytes.
            upper_bound = (len(result) + len(summary) + request.model.ByteSize()
                           + 4 * (len(request.task_id) + len(request.attempt_id)) + 128)
            if upper_bound > RPC_MESSAGE_LIMIT and response.ByteSize() > RPC_MESSAGE_LIMIT:
                response.ClearField("stage_summary_json")
        return response

    @secure(False)
    async def Cancel(self, request, context):
        return document({"cancelled": await self.supervisor.cancel(model_key(request.model), request.task_id, request.attempt_id)})

    @secure()
    async def CancelPreview(self, request, context):
        return document({"cancelled": await self.preview.cancel(model_key(request.model), request.task_id, request.attempt_id)})

    @secure()
    async def Drain(self, request, context):
        await self.supervisor.drain(model_key(request))
        return document({"drained": True})

    @secure()
    async def RetireDrafts(self, request, context):
        checked_scope(request.project_id)
        if not 1 <= len(request.withdrawn) <= 64 or request.min_idle_ms > 86_400_000:
            raise ValueError("草稿退池数量或空闲时间无效")
        keys = {model_key(item) for item in request.withdrawn}
        for key in keys:
            if key.project_id != request.project_id:
                raise ValueError("不能跨项目回收草稿池")
            self.record(key)
        online, previews = await asyncio.gather(self.supervisor.drain_idle_drafts(keys, set(), idle_ms=request.min_idle_ms),
                                               self.preview.drain_idle_drafts(keys, set(), idle_ms=request.min_idle_ms))
        retired = set(online) | set(previews)
        result = {}
        for key in keys:
            if key in self.supervisor.pools or key in self.preview.pools:
                state = "IN_USE"
            else:
                atomic_json(self.cold_marker(key), {"key": asdict(key)})
                state = "RETIRED" if key in retired else "COLD"
            result[key.execution_digest] = state
        return document({"versions": result})

    @secure()
    async def ReadFile(self, request, context):
        key = model_key(request.model)
        row = self.record(key)
        if not (self.store.trees / row["tree"]["treeDigest"]).is_dir():
            await asyncio.to_thread(self.store.materialize, row["filename"], row["digest"])
        action = self.store.export if request.download else self.store.read
        return document(await asyncio.to_thread(action, row["tree"], request.path))

    @secure()
    async def ChangeFiles(self, request, context):
        row = self.record(model_key(request.model))
        if self.control.locked():
            raise ValueError("文件处理通道正忙")
        async with self.control:
            await asyncio.to_thread(self.store.materialize, row["filename"], row["digest"])
            return document(await asyncio.to_thread(self.store.change, row["tree"], json.loads(request.changes_json)))


def configured_supervisor():
    options = {"MAX_WORKERS": "max_workers", "MAX_PROJECT_WORKERS": "max_project_workers",
               "QUEUE_CAPACITY": "max_queued", "POOL_QUEUE_CAPACITY": "max_pool_queue",
               "QUEUE_WAIT_MS": "max_queue_wait_ms", "QUEUE_BYTES": "max_queued_bytes",
               "INFLIGHT_BYTES": "max_inflight_bytes", "CPU_BUDGET": "cpu_budget",
               "MEMORY_BUDGET_BYTES": "memory_budget_bytes", "WORKER_MEMORY_BYTES": "worker_memory_bytes"}
    return Supervisor(**{argument: int(os.environ["PYTHON_RUNTIME_" + key])
                         for key, argument in options.items() if os.getenv("PYTHON_RUNTIME_" + key)})


def preview_supervisor(online):
    workers = int(os.getenv("PYTHON_RUNTIME_PREVIEW_WORKERS") or 1)
    cpu = int(os.getenv("PYTHON_RUNTIME_PREVIEW_CPU_BUDGET") or online.cpu_budget)
    memory = int(os.getenv("PYTHON_RUNTIME_PREVIEW_MEMORY_BUDGET_BYTES") or online.memory_budget)
    per_worker = online.default_memory or (memory // workers if workers > 0 else 0)
    return Supervisor(max_workers=workers, max_project_workers=1, max_pool_queue=0, max_queued=0,
                      max_input_bytes=online.max_input, max_output_bytes=online.max_output,
                      max_inflight_bytes=online.max_inflight, cpu_budget=cpu,
                      memory_budget_bytes=memory, worker_memory_bytes=per_worker)


async def start_server(root, node, journal):
    envs = Environments(root / "environments", os.getenv("PYTHON_MANAGED_VERSION", "3.12.12"), node / "installed")
    admin, execute = os.getenv("PYTHON_MANAGEMENT_TOKEN", ""), os.getenv("PYTHON_EXECUTION_TOKEN", "")
    svc = Service(root, node, Path(os.environ["PYTHON_EXCHANGE_DIR"]), envs, configured_supervisor(), admin, execute,
                  journal=journal)
    if not envs.catalog("0"):
        await asyncio.to_thread(envs.build, "0", "标准库 CPU", [])
    server = grpc.aio.server(maximum_concurrent_rpcs=256, options=[
        ("grpc.max_receive_message_length", RPC_MESSAGE_LIMIT), ("grpc.max_send_message_length", RPC_MESSAGE_LIMIT),
        ("grpc.max_concurrent_streams", 128)])
    rpc.add_PythonRuntimeServicer_to_server(svc, server)
    address = os.getenv("PYTHON_LISTEN", "127.0.0.1:50051")
    tls = os.getenv("PYTHON_TLS_DIR")
    if tls:
        directory = Path(tls)
        credentials = grpc.ssl_server_credentials([((directory / "server.key").read_bytes(), (directory / "server.crt").read_bytes())],
                                                  (directory / "ca.crt").read_bytes(), require_client_auth=True)
        server.add_secure_port(address, credentials)
    elif address.startswith(("127.0.0.1:", "[::1]:")) or os.getenv("PYTHON_TRUSTED_NETWORK") == "true":
        server.add_insecure_port(address)
    else:
        raise ValueError("跨主机部署需要 mTLS，专用内部网络可显式允许明文")
    await server.start()
    return svc, server


async def serve():
    started = time.monotonic()
    root = Path(os.environ["PYTHON_STATE_DIR"]).resolve()
    node = Path(os.getenv("PYTHON_NODE_DIR", root / "node")).resolve()
    journal = LifecycleJournal(root, node)
    try:
        svc, server = await start_server(root, node, journal)
    except Exception:
        journal.emit("RUNTIME", "RUNTIME_START", "UNAVAILABLE", since=started)
        await journal.close()
        raise
    journal.emit("RUNTIME", "RUNTIME_START", since=started)
    logging.info("Python Runtime 已启动")
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in [signal.SIGINT, signal.SIGTERM]:
        try:
            loop.add_signal_handler(sig, stop.set)
        except NotImplementedError:
            signal.signal(sig, lambda *_: loop.call_soon_threadsafe(stop.set))
    jobs = asyncio.create_task(svc.run_jobs())

    svc.start_recovery()
    try:
        await stop.wait()
    finally:
        await server.stop(5)
        jobs.cancel()
        tasks = [jobs]
        if svc.recovery is not None:
            svc.recovery.cancel()
            tasks.append(svc.recovery)
        await asyncio.gather(*tasks, return_exceptions=True)
        await svc.close()


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO)
    asyncio.run(serve())
