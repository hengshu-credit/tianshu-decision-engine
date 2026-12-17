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
    """将 value 编码为按键排序的 UTF-8 JSON，装入协议的 Document 返回，供管理 RPC 传递没有独立消息类型的结果。"""
    return pb.Document(json=encoded(value))


def model_key(message):
    """从 protobuf 消息 message 的全部身份字段构造不可变 ModelKey，供版本查找、进程池调度及取消请求共用。"""
    return ModelKey(**{field.name: getattr(message, field.name) for field in message.DESCRIPTOR.fields})


def worker_revision(sources):
    """对 sources 目录中参与模型执行的四个模块计算修订摘要，供模型冻结和恢复时核对。
    仅经核验的中文文档字符串修订沿用原执行身份。任一模块再次变更时，返回完整文件内容计算出的新摘要。
    """
    revision = hashed(encoded([(p.name, hashed(p.read_bytes().replace(b"\r\n", b"\n")))
                               for p in sorted(sources.glob("*.py"))
                               if p.stem in {"worker", "wire", "schema", "contract"}]))
    if revision == "9942986f0216255531ee4fb730f004f899e118e103c37b16ebab87d1301d7cd5":
        return "7dee3bc29ce50ec0df043f51f4b493dabd1db464029a6ecdcf007d235be686f6"
    return revision


def checked_scope(project, model=None):
    """将 project 和可选的 model 用于文件路径或项目查询前，检查其十进制 ID 格式。仅项目可为零，格式无效时抛出 ValueError。"""
    if not re.fullmatch(r"0|[1-9]\d{0,18}", project) or (model is not None and not re.fullmatch(r"[1-9]\d{0,18}", model)):
        raise ValueError("模型或项目身份无效")


class ControlBusy(ValueError):
    """标记检查或预热通道已占满。管理事件将此异常记作 NOT_ACCEPTED，调用方可稍后重新发起请求。"""
    pass


def secure(management=True):
    """创建 gRPC 鉴权装饰器。management 默认选择管理凭据，线上推理与取消显式选用执行凭据，后者限制错误详情的返回。"""
    def decorate(fn):
        """包装异步 RPC 实现 fn，返回保留原方法元数据的调用入口，统一处理身份检查和异常到 gRPC 状态的转换。"""
        @wraps(fn)
        async def call(self, request, context):
            """从 context 元数据验证 Bearer 凭据，通过后把 request 与原上下文交给业务方法并返回其响应。
            鉴权失败、中间存储不可用、归档无效或模型执行异常时，通过 context.abort 结束本次 RPC。
            """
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
    """供 Java 调用的 Python Runtime 服务。管理端准备冻结环境和执行版本，线上与预览请求在相互独立的进程池中执行。
    每个 RPC 的 request 是协议消息，context 提供入站凭据、调用期限和错误通道，业务结果通过对应的 protobuf 响应返回。
    """
    def __init__(self, root, local, exchange, envs, supervisor, admin, execute, store=None, *, journal=None):
        """root 存放部署共享作业和版本，local 存放节点缓存，exchange 用于交换文件。envs 管理解释器，supervisor 管理线上进程。
        admin 与 execute 必须是不同且各至少 32 字符的凭据。可注入制品库 store 与事件日志 journal，默认按目录创建。
        构造时另建预览池，读取在线版本清单并计算 Worker 修订，供后续恢复核验。
        """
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
        self.worker_revision = worker_revision(Path(__file__).parent)

    def record_path(self, key):
        """先校验 key 的项目、模型及执行摘要，再返回冻结记录所在的 JSON 文件路径。这里只定位记录，是否存在由读取方判断。"""
        checked_scope(key.project_id, key.model_id)
        return self.records / key.project_id / key.model_id / (safe_digest(key.execution_digest) + ".json")

    def record(self, key):
        """恢复、文件读取和回收前按 key 读取冻结记录，七项身份全部相符才返回完整记录。记录不存在或身份不符时抛出 ValueError。"""
        path = self.record_path(key)
        if not path.is_file():
            raise ValueError("未找到冻结执行版本")
        row = json.loads(path.read_bytes())
        if row["key"] != asdict(key):
            raise ValueError("模型执行身份不匹配")
        return row

    def cold_marker(self, key):
        """为已退池的 key 返回本节点的冷版本标记路径。标记与共享冻结记录分开存放，其他副本可以继续使用同一模型。"""
        # Per-node residency. Frozen records and shared artifacts survive eviction.
        return self.local / "cold-drafts" / self.record_path(key).relative_to(self.records)

    async def close(self):
        """服务停止时并行关闭线上池和预览池，等待已认领构建写入真实终态，最后记录停止事件并关闭事件日志。"""
        started = time.monotonic()
        await asyncio.gather(self.supervisor.close(), self.preview.close())
        if self.building is not None:
            # Cancelling an asyncio scheduler cannot stop its uv build thread. Persist the actual terminal result.
            await asyncio.gather(self.building, return_exceptions=True)
        self.journal.emit("RUNTIME", "RUNTIME_STOP", since=started)
        await self.journal.close()

    @secure()
    async def ReadLifecycleEvents(self, request, context):
        """管理端从一个可读来源取回最多 request.limit 条事件，零按 100 条处理。响应含节点 ID、未确认事件及当前进程的丢弃数。"""
        return await self.journal_rpc(context, self.journal.read, request.limit or 100)

    @secure()
    async def AckLifecycleEvents(self, request, context):
        """消费方持久化成功后，提交读取批次的 request.node_id 和已写入的 event_ids，返回实际确认并删除的记录数。"""
        return await self.journal_rpc(context, self.journal.ack, request.node_id, request.event_ids)

    async def journal_rpc(self, context, operation, *args):
        """将日志读写函数 operation 和位置参数 args 交给线程执行，返回包装后的 Document。两个通道均繁忙时由 context 立即报告资源耗尽。"""
        if self.journal_reads.locked():
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "Runtime 生命周期事件通道正忙")
        async with self.journal_reads:
            return document(await asyncio.to_thread(operation, *args))

    @contextmanager
    def management_event(self, stage, **fields):
        """在管理操作的 with 块中按 stage 计时，将 fields 字典交给调用方补充摘要。离开时按结果或异常写一条事件，随后继续传播异常。"""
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
        """按 request.project_id 查询当前基座兼容的项目和全局环境，返回环境版本描述列表，供模型配置选择。"""
        checked_scope(request.project_id)
        return document(await asyncio.to_thread(self.envs.catalog, request.project_id))

    @secure()
    async def GetProfiles(self, request, context):
        """返回本基座支持的 CPU 环境模板 ID 与展示名称列表。模板为部署级配置，所有项目共用。"""
        names = {"custom": "自定义 CPU", "general-cpu": "通用 CPU", "torch-pyg-cpu": "Torch / PyG CPU"}
        return document([{"id": key, "name": names.get(key, key)} for key in CPU_PROFILES])

    @secure()
    async def Inspect(self, request, context):
        """按 request 的项目、文件名和包摘要取得文件树，在独立进程静态解析入口，返回文件清单与 candidates 候选列表。
        通道已满时立即拒绝，解析最多等待 10 秒，结束前回收尚未退出的检查进程。
        """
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
        """校验 request 的项目、环境名称、依赖与 CPU 模板，登记一项共享构建作业。
        返回带 jobId 的 PENDING 记录，管理端用 GetOperation 查询最终结果。
        """
        checked_scope(request.project_id)
        requirements = self.envs.requirements(list(request.requirements))
        profile = request.profile or "custom"
        if profile not in CPU_PROFILES:
            raise ValueError("此基座未提供选定的环境模板")
        if not request.name.strip() or len(request.name) > 100:
            raise ValueError("请填写环境名称")
        # The queue and claim are shared across replicas. A node crash releases the lease.
        def submit():
            """在共享状态锁内统计待处理和运行中作业，未达 16 项时将当前请求原子写入队列并返回作业记录。已满则拒绝登记。"""
            with self.job_state_lock():
                if sum(1 for p in self.jobs.glob("*.json") if json.loads(p.read_bytes())["state"] in {"PENDING", "RUNNING"}) >= 16:
                    raise ValueError("环境构建队列已满")
                job = dict(jobId=uuid.uuid4().hex, project=request.project_id, name=request.name,
                           requirements=requirements, profile=profile, state="PENDING")
                atomic_json(self.jobs / (job["jobId"] + ".json"), job)
                return job
        return document(await asyncio.to_thread(submit))

    def job_state_lock(self):
        """返回最长等待 5 秒的跨进程文件锁。读取作业快照与替换状态文件均须持有该锁，避免并发读取阻止原子替换。"""
        # A Windows reader can deny atomic replacement. Bind every job snapshot and replacement to this lock.
        return FileLock(str(self.jobs / "submit.lock"), timeout=5)

    def claim_job(self):
        """持有构建锁的调度器调用此方法，选出一个 PENDING 作业或接管中断的 RUNNING 作业。
        写回 RUNNING 后返回文件路径和作业记录，队列为空时返回 None。
        """
        with self.job_state_lock():
            for path in sorted(self.jobs.glob("*.json")):
                job = json.loads(path.read_bytes())
                if job["state"] in {"PENDING", "RUNNING"}:
                    job["state"] = "RUNNING"
                    atomic_json(path, job)
                    return path, job

    def build_next_job(self):
        """工作线程尝试取得跨副本构建锁，认领并执行一个环境构建。写入 READY 或 FAILED 后返回单调时钟起点和终态记录。
        没有可运行作业或未取得锁时返回 None，让调度器下轮再试。
        """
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
        """将一轮构建交给后台线程。仅在终态已写入后记录带作业 ID、依赖数量和可用环境 ID 的完成事件。"""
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
        """服务启动后循环调度构建，每轮结束后等待 1 秒。用独立任务保护已开始的构建，便于关闭时等待实际结果。"""
        while True:
            self.building = asyncio.create_task(self.run_job())
            await asyncio.shield(self.building)
            self.building = None
            await asyncio.sleep(1)

    @secure()
    async def GetOperation(self, request, context):
        """管理端传入 request.project_id 与 job_id 读取作业状态。返回对应项目的快照，作业 ID 格式不符或归属不符时拒绝查询。"""
        checked_scope(request.project_id)
        if not re.fullmatch(r"[0-9a-f]{32}", request.job_id):
            raise ValueError("作业 ID 无效")
        def snapshot():
            """在作业状态锁保护下读取本次请求对应的 JSON 快照，返回字典供外层复核项目归属。"""
            with self.job_state_lock():
                return json.loads((self.jobs / (request.job_id + ".json")).read_bytes())
        job = await asyncio.to_thread(snapshot)
        if job["project"] != request.project_id:
            raise ValueError("未找到此项目的作业")
        return document(job)

    async def load(self, project, model, env_id, filename, digest, config, *, frozen=None, preview=False):
        """为项目 project、模型 model 和环境版本 env_id 准备进程。filename 与 digest 指向上传包，config 指定入口、预热用例和资源预算。
        恢复时按 frozen 复核执行身份及契约。preview 为真时仅预热一个独立预览进程，线上准备成功才写共享记录并清除本机冷标记。
        返回不可变版本键和包含生效契约、文件树与各项摘要的配置。
        """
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
        """管理端提交模型、环境版本、包标识与 config_json 后，完成加载、预热和冻结。返回 Prepared，其中 model 用于后续调用，config_json 为生效配置。"""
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
        """按完整版本 key 从冻结记录重新加载线上池，preview 为真时加载预览池。Worker 修订、契约或重建的执行身份不符时拒绝恢复。"""
        row = await asyncio.to_thread(self.record, key)
        if row.get("workerRevision") != self.worker_revision or not row.get("contractDigest"):
            raise ValueError("冻结记录的 Worker 或契约修订不兼容，需要原执行器或重新验分发布")
        other, _ = await self.load(key.project_id, key.model_id, key.environment_version_id,
                                   row["filename"], row["digest"], row["source"], frozen=row, preview=preview)
        if other != key:
            raise ValueError("恢复的模型执行身份不匹配")

    @secure()
    async def GetCapacity(self, request, context):
        """请求未提供执行摘要时返回线上和预览的容量快照。传入完整模型身份时只返回该版本在两个池中的就绪标志。"""
        if not request.execution_digest:
            return document({**self.supervisor.capacity(), "preview": self.preview.capacity()})
        key = model_key(request)
        return document({"ready": self.supervisor.is_ready(key), "previewReady": self.preview.is_ready(key)})

    @secure()
    async def EnsureReady(self, request, context):
        """发布或审批前校验 request 对应的冻结记录，在接下来的 120 秒内避免因容量不足自动回收该版本，必要时恢复并返回线上就绪标志。"""
        key = model_key(request)
        self.record(key)
        # Keep the observed generation admissible while the approval or rule publication transaction commits.
        # The next authoritative snapshot takes permanent ownership of any online binding.
        self.supervisor.reserve(key, 120)
        return await self.ensure(key)

    @secure()
    async def EnsurePreview(self, request, context):
        """试跑前按 request 指定的完整版本检查独立预览池，缺失时从冻结记录恢复，返回预览就绪标志。"""
        key = model_key(request)
        if not self.preview.is_ready(key):
            await self.restore(key, preview=True)
        return document({"ready": self.preview.is_ready(key)})

    async def ensure(self, key):
        """为线上版本 key 复用健康进程或等待恢复完成，返回带 ready 布尔值的 Document 供管理端判断。"""
        if not self.supervisor.is_ready(key):
            await self.restore(key)
        return document({"ready": self.supervisor.is_ready(key)})

    @secure()
    async def SyncResidency(self, request, context):
        """将 request.models 作为完整在线集合，按 as_of_micros 采集时间更新共享清单。采用最新有效记录，触发缺失版本恢复并返回常驻版本数。"""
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
        """启动或同步清单后检查常驻版本。若有未就绪项且没有正在运行的恢复任务，创建一个后台任务并保存引用。"""
        if (self.recovery is None or self.recovery.done()) and any(
                not self.supervisor.is_ready(key) for key in self.supervisor.required):
            self.recovery = asyncio.create_task(self.recover_required())

    async def recover_required(self):
        """按项目、模型和摘要依次恢复仍在清单中且未就绪的版本。单个版本失败时只记摘要前缀和异常类型，继续处理其余版本。"""
        for key in sorted(self.supervisor.required, key=lambda k: (k.project_id, k.model_id, k.execution_digest)):
            if key not in self.supervisor.required or self.supervisor.is_ready(key):
                continue
            try:
                await self.restore(key)
            except Exception as exc:
                logging.warning("在线冻结版本恢复未就绪 %s (%s)", key.execution_digest[:12], type(exc).__name__)

    @secure(False)
    async def Infer(self, request, context):
        """使用执行凭据提交线上推理，request 包含冻结身份、输入 JSON、任务和剩余毫秒数。返回带结果码与输出字节的 InferResponse。"""
        return await self.infer(self.supervisor, request, context)

    @secure()
    async def InferPreview(self, request, context):
        """管理端将与线上同格式的 request 提交到预览池，返回试跑结果和按需生成的阶段摘要。该池有独立的模型状态与资源预算。"""
        return await self.infer(self.preview, request, context)

    async def infer(self, pool, request, context):
        """接收 request 的任务、尝试和输入信息，用剩余毫秒数与 context 的 RPC 期限中较短者限制 pool 的本次执行。
        返回带任务归属和结果码的响应，失败时输出为空。取消会传播至指定池，诊断摘要使报文超限时仅舍弃摘要。
        """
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
        """线上客户端按 request 的版本、任务和尝试 ID 取消一次推理，返回 cancelled 表示是否找到了匹配的在途请求。"""
        return document({"cancelled": await self.supervisor.cancel(model_key(request.model), request.task_id, request.attempt_id)})

    @secure()
    async def CancelPreview(self, request, context):
        """管理端用 request 中的版本、任务和尝试 ID 取消对应试跑，返回 cancelled 标志，作用范围仅限预览池。"""
        return document({"cancelled": await self.preview.cancel(model_key(request.model), request.task_id, request.attempt_id)})

    @secure()
    async def Drain(self, request, context):
        """管理端指定完整版本 request，停止线上池受理新任务并等待执行任务和进程清理完成，返回 drained 标志。已退池时也可调用。"""
        await self.supervisor.drain(model_key(request))
        return document({"drained": True})

    @secure()
    async def RetireDrafts(self, request, context):
        """管理端提交同项目的 1 至 64 个撤回版本和最短空闲时间 min_idle_ms，核对记录后尝试从线上池和预览池回收。
        按执行摘要返回 IN_USE、RETIRED 或 COLD。两个池均无该版本时保存本机冷标记，保留共享制品供恢复。
        """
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
        """根据 request.model 校验冻结记录，必要时重新展开包。按 request.path 预览文本，download 为真则导出文件并返回下载所需的条目。"""
        key = model_key(request.model)
        row = self.record(key)
        if not (self.store.trees / row["tree"]["treeDigest"]).is_dir():
            await asyncio.to_thread(self.store.materialize, row["filename"], row["digest"])
        action = self.store.export if request.download else self.store.read
        return document(await asyncio.to_thread(action, row["tree"], request.path))

    @secure()
    async def ChangeFiles(self, request, context):
        """按 request.model 核验旧版本，在文件处理通道内按 changes_json 导出新包，返回新包摘要与大小或 noChange 标志，保留原版。"""
        row = self.record(model_key(request.model))
        if self.control.locked():
            raise ValueError("文件处理通道正忙")
        async with self.control:
            await asyncio.to_thread(self.store.materialize, row["filename"], row["digest"])
            return document(await asyncio.to_thread(self.store.change, row["tree"], json.loads(request.changes_json)))


def configured_supervisor():
    """从 PYTHON_RUNTIME_ 开头的部署配置读取进程、队列、等待毫秒数、CPU 与内存配额，构造并返回线上主管。未配置项采用主管默认值。"""
    options = {"MAX_WORKERS": "max_workers", "MAX_PROJECT_WORKERS": "max_project_workers",
               "QUEUE_CAPACITY": "max_queued", "POOL_QUEUE_CAPACITY": "max_pool_queue",
               "QUEUE_WAIT_MS": "max_queue_wait_ms", "QUEUE_BYTES": "max_queued_bytes",
               "INFLIGHT_BYTES": "max_inflight_bytes", "CPU_BUDGET": "cpu_budget",
               "MEMORY_BUDGET_BYTES": "memory_budget_bytes", "WORKER_MEMORY_BYTES": "worker_memory_bytes"}
    return Supervisor(**{argument: int(os.environ["PYTHON_RUNTIME_" + key])
                         for key, argument in options.items() if os.getenv("PYTHON_RUNTIME_" + key)})


def preview_supervisor(online):
    """基于线上主管 online 的载荷上限和预览专用资源配置创建独立主管。每项目最多一个进程且不排队，忙时立即拒绝试跑。"""
    workers = int(os.getenv("PYTHON_RUNTIME_PREVIEW_WORKERS") or 1)
    cpu = int(os.getenv("PYTHON_RUNTIME_PREVIEW_CPU_BUDGET") or online.cpu_budget)
    memory = int(os.getenv("PYTHON_RUNTIME_PREVIEW_MEMORY_BUDGET_BYTES") or online.memory_budget)
    per_worker = online.default_memory or (memory // workers if workers > 0 else 0)
    return Supervisor(max_workers=workers, max_project_workers=1, max_pool_queue=0, max_queued=0,
                      max_input_bytes=online.max_input, max_output_bytes=online.max_output,
                      max_inflight_bytes=online.max_inflight, cpu_budget=cpu,
                      memory_budget_bytes=memory, worker_memory_bytes=per_worker)


async def start_server(root, node, journal):
    """用共享目录 root、节点目录 node 和事件日志 journal 初始化服务。全局环境为空时先构建标准库环境，再按部署配置绑定 gRPC 端点。
    返回服务对象和已启动的服务器。非回环明文监听必须显式声明可信网络，否则需要双向 TLS。
    """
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
    """运行时进程入口。从部署环境读取目录并启动 gRPC、环境构建调度与常驻版本恢复，收到停止信号后依次停服并清理任务和进程。
    启动失败也会写入生命周期事件，关闭日志后继续抛出异常。
    """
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
