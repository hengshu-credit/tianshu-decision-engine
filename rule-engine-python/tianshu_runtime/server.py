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

from . import download_sources
from .artifacts import ArtifactStore, encoded, hashed, safe_digest
from .devices import check_device, device_sources, profiles
from .environments import Environments, atomic_json
from .package_versions import package_versions
from .protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc
from .residency import read_online, write_online
from .supervisor import ModelKey, RuntimeFailure, Supervisor
from .telemetry import CallStages, LifecycleJournal
from .wheelhouse import offline


RPC_MESSAGE_LIMIT = 8 << 20
LIGHT_NAME = "轻量环境 · CPU"
HSCREDIT_NAME = "HSCredit 全量环境 · CPU"


def document(value):
    """将管理接口的结构化结果按键排序，编码为紧凑的 UTF-8 JSON 并装入通用响应。非有限数或不可序列化的对象会导致编码失败。

    输入参数
        value (dict | list | str | int | float | bool | None) 要传给客户端的 JSON 数据，嵌套对象的键应为字符串。

    返回值
        pb.Document 其 json 字段为序列化后的字节串，客户端可直接用 json.loads 解码。

    使用示例
        import json
        from tianshu_runtime.server import document

        response = document({"required": 2, "missing": 0})
        assert json.loads(response.json)["missing"] == 0
    """
    return pb.Document(json=encoded(value))


def model_key(message):
    """把协议中的七项版本身份转换为进程池和任务表使用的不可变键。缺少任一字段或任一字段长度超过 256 个字符时抛出 ValueError。

    输入参数
        message (pb.ModelKey) Prepare 返回的完整模型身份，包含项目、模型、执行版本与摘要、环境版本与摘要和基座摘要。

    返回值
        ModelKey 保留全部原始字段，可用于查询当前版本的进程池或核对冻结记录。

    使用示例
        from tianshu_runtime.server import model_key

        # prepared 是管理端成功调用 Prepare 得到的 pb.Prepared。
        key = model_key(prepared.model)
        assert key.execution_digest == prepared.model.execution_digest
    """
    return ModelKey(**{field.name: getattr(message, field.name) for field in message.DESCRIPTOR.fields})


def worker_revision(sources):
    """按文件名排序后计算 worker、wire、schema 和 contract 模块的联合修订摘要。计算前统一换行符。
    仅经核验的中文文档字符串修订沿用原执行身份，其他修订使用完整文件内容计算出的摘要。

    输入参数
        sources (pathlib.Path) 存放这四个 Python 源文件的运行时包目录，只扫描该目录的直接子文件。

    返回值
        str 64 位小写十六进制修订标识，模型准备时纳入执行摘要，恢复时与冻结记录核对。

    使用示例
        from pathlib import Path
        from tianshu_runtime import server

        revision = server.worker_revision(Path(server.__file__).parent)
        assert len(revision) == 64
    """
    revision = hashed(encoded([(p.name, hashed(p.read_bytes().replace(b"\r\n", b"\n")))
                               for p in sorted(sources.glob("*.py"))
                               if p.stem in {"worker", "wire", "schema", "contract"}]))
    if revision in (
        "9942986f0216255531ee4fb730f004f899e118e103c37b16ebab87d1301d7cd5",
        "998717b6ed348cfa071ecc029788a786b965f805aa158d2905d4acda8a64e2ad",
    ):
        return "7dee3bc29ce50ec0df043f51f4b493dabd1db464029a6ecdcf007d235be686f6"
    return revision


def checked_scope(project, model=None):
    """在拼接版本文件路径或查询项目资源前检查标识格式。拒绝前导零、负数和过长的标识，格式不符时抛出 ValueError。

    输入参数
        project (str) 项目主键的十进制文本，最多 19 位，单独的 0 表示全局范围。
        model (str | None) 可选的正整数模型主键文本，最多 19 位。默认 None 表示仅检查项目。

    返回值
        None 校验通过后调用方可继续处理原标识，函数不会修改标识或检查访问权限。

    使用示例
        from tianshu_runtime.server import checked_scope

        checked_scope("0")
        checked_scope("17", model="5")
    """
    if not re.fullmatch(r"0|[1-9]\d{0,18}", project) or (model is not None and not re.fullmatch(r"[1-9]\d{0,18}", model)):
        raise ValueError("模型或项目身份无效")


class ControlBusy(ValueError):
    """模型检查或预热通道没有空位时抛出此异常。管理事件将本次操作记为 NOT_ACCEPTED，调用方可在资源释放后重试。

    输入参数
        *args (object) 沿用 ValueError 的异常参数，通常传入一条指明繁忙通道的简短说明，避免包含模型输入或凭据。

    返回值
        ControlBusy 待抛出的异常实例，str(error) 可取得这次拒绝的原因。

    使用示例
        from tianshu_runtime.server import ControlBusy

        # svc 是正在处理管理请求的 Service 实例。
        if svc.control.locked():
            raise ControlBusy("模型检查通道正忙")
    """
    pass


def secure(management=True):
    """为异步 gRPC 方法选择凭据并统一转换异常。线上推理和取消使用执行凭据，仅向调用方返回受限的失败信息。

    输入参数
        management (bool) 默认为 True，使用服务的管理凭据。设为 False 时使用独立的线上执行凭据。

    返回值
        Callable 接收异步服务方法的装饰器，包装后的方法保留原始名称和参数签名。

    使用示例
        from tianshu_runtime.server import document, secure

        # 在服务类中定义管理方法，gRPC 调用时由装饰器检查管理凭据。
        @secure()
        async def GetCapacity(self, request, context):
            return document(self.supervisor.capacity())
    """
    def decorate(fn):
        """绑定本次 secure 选择的鉴权模式，保留业务方法元数据，并把鉴权和异常处理放到异步调用入口。

        输入参数
            fn (Callable) 未绑定的异步服务方法，依次接收服务实例、请求消息及 gRPC 上下文。

        返回值
            Callable 包装后的异步方法，等待完成后得到原方法的协议响应。

        使用示例
            from tianshu_runtime.server import Service, secure

            # 取未装饰的实现，展示类定义阶段如何生成执行凭据包装器。
            decorate = secure(management=False)
            guarded_infer = decorate(Service.Infer.__wrapped__)
        """
        @wraps(fn)
        async def call(self, request, context):
            """从调用元数据核验 Bearer 凭据，通过后调用原方法。鉴权失败、归档损坏、日志库不可用或模型调用失败时通过 context.abort 结束请求。

            输入参数
                request (google.protobuf.message.Message) 与被装饰方法匹配的请求，原样传入业务处理逻辑。
                context (grpc.aio.ServicerContext) 当前调用上下文，提供 authorization 元数据和中止调用所需的状态通道。

            返回值
                google.protobuf.message.Message 等待原异步方法完成后得到的响应。调用中止时不会返回业务消息。

            使用示例
                from tianshu_runtime.protocol import runtime_pb2 as pb
                from tianshu_runtime.server import Service, secure

                # svc 是服务实例，context 是本次携带有效管理元数据的服务端上下文。
                call = secure()(Service.GetProfiles.__wrapped__)
                response = await call(svc, pb.Scope(project_id="17"), context)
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


def worker_memory(setting):
    """读取部署方给特定环境设置的单进程额度，空值或零沿用进程池默认值。"""
    key = f"PYTHON_RUNTIME_{setting}_WORKER_MEMORY_BYTES"
    value = int(os.getenv(key) or 0)
    if not 0 <= value <= 1 << 50:
        raise ValueError(f"{key} 单进程内存配置超出范围")
    return value


class Service(rpc.PythonRuntimeServicer):
    """向 Java 管理端和执行端提供异步 Python Runtime 服务。环境构建和版本记录由部署共享，线上与预览进程池独立调度。
    每个 RPC 从上下文读取凭据，按请求期限处理调用。服务停止时应等待 close 完成资源回收。

    输入参数
        root (pathlib.Path) 部署共享状态根目录，保存作业、冻结版本、在线清单和生命周期事件。
        local (pathlib.Path) 当前节点的工作目录，用于缓存文件树、冷版本标记及节点身份。
        exchange (pathlib.Path) 与管理端共享的文件交换根目录，包含 incoming 收件区和 exports 导出区。
        envs (Environments) 负责构建环境、检查项目归属并解析指定版本解释器的环境管理器。
        supervisor (Supervisor) 本节点的线上进程主管，负责预热、调度和回收，服务另建预览主管。
        admin (str) 管理 RPC 使用的 ASCII 令牌，至少 32 个字符，不含 Bearer 前缀。
        execute (str) 线上预测和取消使用的 ASCII 令牌，至少 32 个字符，必须与 admin 不同。
        store (ArtifactStore | None) 可注入的制品仓库，默认 None 时使用节点缓存和共享交换目录。
        journal (LifecycleJournal | None) 仅限关键字传入的事件日志，默认 None 时根据 root 和 local 创建。

    返回值
        Service 已关联制品、日志和版本目录的服务实例，可用 rpc.add_PythonRuntimeServicer_to_server 注册到异步服务器。

    使用示例
        import grpc
        from tianshu_runtime.protocol import runtime_pb2_grpc as rpc
        from tianshu_runtime.server import Service, configured_supervisor

        # root、local、exchange 为部署目录，envs 已就绪，admin 与 execute 是从密钥服务取得的独立令牌。
        svc = Service(root, local, exchange, envs, configured_supervisor(), admin, execute)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc, server)
    """
    def __init__(self, root, local, exchange, envs, supervisor, admin, execute, store=None, *, journal=None):
        """检查两类凭据并建立作业和版本目录，加载已有的在线版本清单和 Worker 修订，为两类进程池绑定同一事件日志。
        凭据过短或相同会抛出 ValueError。构造阶段只登记必需版本，启动服务后再调用 start_recovery 恢复进程。

        输入参数
            root (pathlib.Path) 部署共享状态根目录，保存作业、冻结版本、在线清单和生命周期事件。
            local (pathlib.Path) 当前节点的工作目录，用于缓存文件树、冷版本标记及节点身份。
            exchange (pathlib.Path) 与管理端共享的文件交换根目录，包含 incoming 收件区和 exports 导出区。
            envs (Environments) 负责构建环境、检查项目归属并解析指定版本解释器的环境管理器。
            supervisor (Supervisor) 本节点的线上进程主管，负责预热、调度和回收，服务另建预览主管。
            admin (str) 管理 RPC 使用的 ASCII 令牌，至少 32 个字符，不含 Bearer 前缀。
            execute (str) 线上预测和取消使用的 ASCII 令牌，至少 32 个字符，必须与 admin 不同。
            store (ArtifactStore | None) 可注入的制品仓库，默认 None 时使用节点缓存和共享交换目录。
            journal (LifecycleJournal | None) 仅限关键字传入的事件日志，默认 None 时根据 root 和 local 创建。

        返回值
            None 初始化实例并设置主管、预览池和共享清单状态，实例由 Service 构造调用返回。

        使用示例
            from tianshu_runtime.server import Service, configured_supervisor

            # 在异步启动流程内，envs 与 journal 已按当前部署初始化，两个令牌从部署环境读取。
            # root、local 是共享与节点目录，exchange 指向管理端交换区。
            svc = Service(root, local, exchange, envs, configured_supervisor(),
                          admin, execute, journal=journal)
            print(svc.supervisor.capacity()["required"])
        """
        if min(len(admin), len(execute)) < 32 or hmac.compare_digest(admin, execute):
            raise ValueError("请配置两个不同的、至少 32 字符的管理与执行凭据")
        self.admin, self.execute = admin, execute
        self.root, self.local = root, local
        self.envs, self.supervisor = envs, supervisor
        self.preview = preview_supervisor(supervisor)
        self.torch_pyg_worker_memory = worker_memory("TORCH_PYG_CPU")
        self.hscredit_cpu_worker_memory = worker_memory("HSCREDIT_CPU")
        self.gpu_worker_memory = worker_memory("GPU")
        self.journal = journal if journal is not None else LifecycleJournal(root, local)
        self.journal_reads = asyncio.Semaphore(2)
        self.supervisor.journal = self.preview.journal = self.journal
        self.preview.mode = "PREVIEW"
        self.preview_control = asyncio.Semaphore(self.preview.max_workers)
        self.version_queries = asyncio.Semaphore(4)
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

    def environment_memory(self, env):
        """依据冻结的运行设备和依赖选择额度，环境改名或克隆不影响调度。"""
        if env.get("profile") == "gpu":
            return self.gpu_worker_memory
        if env.get("profile") == "torch-pyg-cpu":
            return self.torch_pyg_worker_memory
        if any(req.lower().startswith("hscredit[all]") for req in env.get("requirements", [])):
            return self.hscredit_cpu_worker_memory
        return 0

    def record_path(self, key):
        """校验项目、模型和执行摘要后定位冻结记录。路径无效时抛出 ValueError，此步骤不检查记录是否存在。

        输入参数
            key (ModelKey) 由 model_key(prepared.model) 得到的内部版本键，保留完整项目、模型、执行及环境身份。

        返回值
            pathlib.Path 共享版本目录下按项目主键、模型主键和执行摘要组织的 JSON 文件路径。

        使用示例
            from tianshu_runtime.server import model_key

            # svc 是 Service 实例，prepared 是当前部署成功准备版本后返回的 pb.Prepared。
            key = model_key(prepared.model)
            path = svc.record_path(key)
            exists = path.is_file()
        """
        checked_scope(key.project_id, key.model_id)
        return self.records / key.project_id / key.model_id / (safe_digest(key.execution_digest) + ".json")

    def record(self, key):
        """读取冻结记录并逐项核对七个身份字段。记录缺失或身份不匹配时抛出 ValueError，防止错误版本进入恢复、文件读取或退池流程。

        输入参数
            key (ModelKey) 由 model_key(prepared.model) 得到的内部版本键，保留完整项目、模型、执行及环境身份。

        返回值
            dict[str, object] 包含 key、filename、digest、source、tree、workerRevision 和 contractDigest 的完整记录。

        使用示例
            from tianshu_runtime.server import model_key

            # svc 是 Service 实例，prepared 是当前部署成功准备版本后返回的 pb.Prepared。
            key = model_key(prepared.model)
            frozen = svc.record(key)
            assert frozen["key"]["execution_digest"] == key.execution_digest
        """
        path = self.record_path(key)
        if not path.is_file():
            raise ValueError("未找到冻结执行版本")
        row = json.loads(path.read_bytes())
        if row["key"] != asdict(key):
            raise ValueError("模型执行身份不匹配")
        return row

    def cold_marker(self, key):
        """定位当前节点的冷版本标记。该标记独立于共享制品和冻结记录，单个节点退池不影响其他副本使用同一版本。

        输入参数
            key (ModelKey) 由 model_key(prepared.model) 得到的内部版本键，保留完整项目、模型、执行及环境身份。

        返回值
            pathlib.Path 节点 cold-drafts 下与共享版本记录具有相同相对路径的标记位置。此方法不创建或删除文件。

        使用示例
            from tianshu_runtime.server import model_key

            # svc 是 Service 实例，prepared 是当前部署成功准备版本后返回的 pb.Prepared。
            key = model_key(prepared.model)
            marked_cold = svc.cold_marker(key).is_file()
        """
        # Per-node residency. Frozen records and shared artifacts survive eviction.
        return self.local / "cold-drafts" / self.record_path(key).relative_to(self.records)

    async def close(self):
        """并行关闭线上池与预览池，等待已认领的环境构建写入真实终态，然后记录停止事件并关闭日志。调用前应先停止接收 RPC 和调度新作业。

        输入参数
            无

        返回值
            None 等待结束时两个主管已关闭，日志已执行最后一次写入和租约释放。

        使用示例
            # server 是已启动的异步 gRPC 服务器，svc 是其 Service，后台调度与恢复任务已停止。
            await server.stop(5)
            await svc.close()
        """
        started = time.monotonic()
        await asyncio.gather(self.supervisor.close(), self.preview.close())
        if self.building is not None:
            # Cancelling an asyncio scheduler cannot stop its uv build thread. Persist the actual terminal result.
            await asyncio.gather(self.building, return_exceptions=True)
        self.journal.emit("RUNTIME", "RUNTIME_STOP", since=started)
        await self.journal.close()

    @secure()
    async def ReadLifecycleEvents(self, request, context):
        """管理端从一个可读来源获取一批未确认事件。读取保留原事件 ID，消费方持久化后再通过 AckLifecycleEvents 确认。

        输入参数
            request (pb.LifecycleReadRequest) limit 指定本批事件数上限，1 至 100 有效，传 0 或不填按 100 处理。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 nodeId 标识事件来源，events 为按入库顺序排列的事件，droppedSinceStart 为本进程累计丢弃数。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            request = pb.LifecycleReadRequest(limit=25)
            reply = await stub.ReadLifecycleEvents(request, metadata=admin, timeout=3)
            batch = json.loads(reply.json)
            print(batch["nodeId"], len(batch["events"]))
        """
        return await self.journal_rpc(context, self.journal.read, request.limit or 100)

    @secure()
    async def AckLifecycleEvents(self, request, context):
        """确认已持久化的事件。把确认发回读取该批次的节点，使用原批次提供的来源标识。重复确认只计入这次实际删除的记录。

        输入参数
            request (pb.LifecycleAckRequest) node_id 沿用读取结果的 nodeId，event_ids 仅填写已成功消费的事件 ID，单次最多 100 个。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 acknowledged 为实际删除条数。没有匹配记录或来源由其他活动节点持有时为零。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # batch 来自该 stub 的 ReadLifecycleEvents，saved_ids 仅含本批已持久化的事件 ID。
            ids = [event["eventId"] for event in batch["events"] if event["eventId"] in saved_ids]
            request = pb.LifecycleAckRequest(node_id=batch["nodeId"], event_ids=ids)
            reply = await stub.AckLifecycleEvents(request, metadata=admin, timeout=3)
            removed = json.loads(reply.json)["acknowledged"]
        """
        return await self.journal_rpc(context, self.journal.ack, request.node_id, request.event_ids)

    async def journal_rpc(self, context, operation, *args):
        """将同步日志操作交给工作线程执行。两个读写通道均被占用时立即通过 context.abort 报告 RESOURCE_EXHAUSTED。

        输入参数
            context (grpc.aio.ServicerContext) 当前管理 RPC 的服务端上下文，忙碌时用于返回错误状态。
            operation (Callable) 日志实例的同步 read 或 ack 方法，返回可编码为 JSON 的结果映射。
            *args (object) 传给 operation 的位置实参。读取传批大小，确认依次传来源节点 ID 与事件 ID 序列。

        返回值
            pb.Document json 字段保存日志批次或确认数量，具体结构由 operation 决定。

        使用示例
            import json

            # 在已通过管理鉴权的服务方法内，svc 是当前 Service，context 属于正在处理的 RPC。
            page = await svc.journal_rpc(context, svc.journal.read, 25)
            node_id = json.loads(page.json)["nodeId"]
        """
        if self.journal_reads.locked():
            await context.abort(grpc.StatusCode.RESOURCE_EXHAUSTED, "Runtime 生命周期事件通道正忙")
        async with self.journal_reads:
            return document(await asyncio.to_thread(operation, *args))

    @contextmanager
    def management_event(self, stage, **fields):
        """用 with 记录一次管理操作的耗时和结果。进入时交出可补充的摘要字典，退出时无论成功、失败或取消都发送事件，异常继续向外传播。

        输入参数
            stage (str) 管理阶段名称，例如 MODEL_INSPECT 或 MODEL_PREPARE，用于区分事件来源。
            **fields (str | int) 供事件使用的项目或模型标识、字节数等安全摘要字段，不应传入明文载荷和异常文本。

        返回值
            contextlib.AbstractContextManager[dict] 进入时返回本次事件的字段字典，离开时将已补充的内容写入日志队列。

        使用示例
            # 在异步管理流程中，svc 是已创建的 Service，inspect_package 是已授权的异步检查操作。
            with svc.management_event("MODEL_INSPECT", projectId="17") as fields:
                candidates = await inspect_package()
                fields["candidateCount"] = len(candidates)
        """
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
        """按项目读取当前基座兼容的环境目录，包含该项目和全局环境。标识格式无效时拒绝查询。

        输入参数
            request (pb.Scope) project_id 填项目主键的十进制文本，0 仅查询全局环境。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 为环境描述数组。每项的 id 是后续准备使用的环境版本标识，envDigest 和 baseProfileDigest 分别标识环境内容与运行基座。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            reply = await stub.Catalog(pb.Scope(project_id="17"), metadata=admin, timeout=5)
            versions = [entry["id"] for entry in json.loads(reply.json)]
        """
        checked_scope(request.project_id)
        return document(await asyncio.to_thread(self.envs.catalog, request.project_id))

    @secure()
    async def GetProfiles(self, request, context):
        """获取当前节点可用的运行设备与内置环境初始化状态。

        输入参数
            request (pb.Scope) 保留统一的作用域消息，不按 project_id 筛选，可传空消息。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 为模板数组。id 用于 BuildEnvironment 的 profile 字段，name 是供选择时展示的名称。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            reply = await stub.GetProfiles(pb.Scope(), metadata=admin, timeout=3)
            names = {item["id"]: item["name"] for item in json.loads(reply.json)}
        """
        return document(await asyncio.to_thread(self.device_profiles))

    def device_profiles(self):
        """控制台只展示全局内置任务的状态，避免泄露其他构建任务的内容。"""
        result = profiles()
        with self.job_state_lock():
            path = self.jobs / (self.builtin_id() + ".json")
            state = json.loads(path.read_bytes())["state"] if path.exists() else None
        # 人工补建使用独立任务号。保留原失败回执，避免继续提示已补齐的环境初始化失败。
        if state in ("PENDING", "RUNNING") or (state == "FAILED" and not self.has_hscredit(self.envs.catalog("0"))):
            result[0]["hscreditState"] = state
        return result

    @staticmethod
    def has_hscredit(catalog):
        """识别与全局内置构建相同的 CPU 环境，项目环境和带额外依赖的副本不算。"""
        return any(row.get("projectId") is None and row["name"] == HSCREDIT_NAME and row["profile"] == "cpu"
                   and len(row["requirements"]) == 1 and row["requirements"][0].startswith("hscredit[all]==")
                   for row in catalog)

    def builtin_id(self):
        """同一共享目录和基座只登记一次初始构建，重启不升级、不同副本不重复下载。"""
        return hashed(encoded(["hscredit[all]", self.envs.base_digest]))[:32]

    def init_environments(self):
        """同步准备轻量环境，全量依赖由现有后台队列安装，均交给管理端按原有规则审批。"""
        with FileLock(str(self.jobs / "bootstrap.lock")):
            catalog = self.envs.catalog("0")
            if not any(row["name"] in (LIGHT_NAME, "标准库 CPU") and not row["requirements"]
                       and row["profile"] in ("cpu", "custom") for row in catalog):
                self.envs.build("0", LIGHT_NAME, [], profile="cpu")
            if self.has_hscredit(catalog):
                return
            if offline() and not any(w["name"] == "hscredit" for w in self.envs.private_wheels("0")):
                logging.info("断网模式未登记全局 hscredit Wheel，跳过全量环境初始化，可在补齐依赖后手动构建")
                return
            self._enqueue_build("0", builtin=True, name=HSCREDIT_NAME, requirements=["hscredit[all]"], profile="cpu")

    @secure()
    async def Inspect(self, request, context):
        """先核对收件区原件并展开文件树，再通过独立进程静态分析入口，不导入模型。通道已满时立即拒绝，静态解析最多等待 10 秒，退出时清理检查进程。

        输入参数
            request (pb.InspectRequest) project_id 标识项目，filename 指明包格式，package_digest 为已暂存原件的 SHA-256 小写十六进制摘要。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 treeDigest 和 files 描述展开的文件树，candidates 列出可选入口和静态推测的输入方式。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # algorithm.py 已经管理端暂存，digest 是该文件的实际 SHA-256 摘要。
            request = pb.InspectRequest(project_id="17", filename="algorithm.py", package_digest=digest)
            reply = await stub.Inspect(request, metadata=admin, timeout=20)
            candidates = json.loads(reply.json)["candidates"]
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
        """校验名称、依赖来源和模板后在共享队列登记构建，所有副本合计最多保留 16 项待处理或运行中的作业。成功登记后用 GetOperation 查询实际构建结果。

        输入参数
            request (pb.BuildRequest) project_id 确定环境归属，name 为不超过 100 个字符的非空名称，requirements 是依赖声明序列，profile 为空时取 cpu。
                仅配置迁移同时提供 locked_dependencies 完整版本清单和 python_version 精确解释器版本。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 为新作业记录，state 初始为 PENDING，jobId 为 32 位小写十六进制作业标识。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            request = pb.BuildRequest(project_id="17", name="评分环境", profile="custom",
                                      requirements=["packaging==25.0"])
            reply = await stub.BuildEnvironment(request, metadata=admin, timeout=10)
            job_id = json.loads(reply.json)["jobId"]
        """
        checked_scope(request.project_id)
        requirements = self.envs.requirements(list(request.requirements))
        profile = request.profile or "cpu"
        await asyncio.to_thread(check_device, profile)
        if not request.name.strip() or len(request.name) > 100:
            raise ValueError("请填写环境名称")
        migration = {}
        if request.locked_dependencies or request.python_version:
            locked = list(request.locked_dependencies)
            await asyncio.to_thread(self.envs.migration_lock, locked, request.python_version, requirements)
            migration = {"lockedDependencies": locked, "pythonVersion": request.python_version}
        return document(await asyncio.to_thread(self._enqueue_build, request.project_id, name=request.name,
                                                requirements=requirements, profile=profile, **migration))

    @secure()
    async def EnvironmentSources(self, request, context):
        """通过管理凭据读取环境下载源。携带设置时，按环境和项目核验后保存。"""
        checked_scope(request.project_id)
        if len(request.settings_json) > 64 * 1024:
            raise ValueError("下载源配置过大")
        update = json.loads(request.settings_json) if request.settings_json else None
        value = await asyncio.to_thread(download_sources.settings, self.envs, request.project_id, request.source_id, update)
        return document({**value, "presets": download_sources.PRESETS, "defaultUrl": self.envs.store.default_index})

    @secure()
    async def PackageVersions(self, request, context):
        """按所属项目列出可匹配当前解释器的受管包版本。查询与模型准备使用独立并发额度。"""
        checked_scope(request.project_id)
        if self.version_queries.locked():
            raise ControlBusy("版本查询繁忙，请稍后重试或手动填写版本")
        async with self.version_queries:
            envs = self.envs
            if request.source_id:
                value = await asyncio.to_thread(download_sources.settings, envs, request.project_id, request.source_id)
                envs = await asyncio.to_thread(download_sources.scoped, envs, value)
                source = await asyncio.to_thread(envs._manifest, request.project_id, request.source_id)
                envs = device_sources(envs, source["profile"])
            return document(await asyncio.to_thread(package_versions, envs, request.project_id,
                                                     request.package_name, request.newer_than))

    @secure()
    async def ChangeDependency(self, request, context):
        """按精确环境版本提交单包变更，沿用构建队列和管理鉴权。

        输入参数
            request (pb.DependencyRequest) 原版本、实际所属项目、操作、包名与可选目标版本。
            context (grpc.aio.ServicerContext) 持有管理凭据的调用上下文。

        返回值
            pb.Document 包含可用于 GetOperation 的 jobId。

        使用示例
            req = pb.DependencyRequest(project_id="0", source_id=env_id, operation="ADD", package_name="packaging")
            reply = await stub.ChangeDependency(req, metadata=admin)
        """
        checked_scope(request.project_id)
        change = await asyncio.to_thread(self.envs.dependency_change, request.project_id, request.source_id,
                                         request.operation, request.package_name, request.version, list(request.requirements))
        sources = await asyncio.to_thread(download_sources.settings, self.envs, request.project_id, request.source_id)
        return document(await asyncio.to_thread(self._enqueue_build, request.project_id, dependencyChange=change,
                                                 sourceSettings=sources))

    def _enqueue_build(self, project, *, builtin=False, **settings):
        """在副本共享的状态锁内校验队列容量并原子登记任务。

        输入参数
            project (str) 经校验的项目主键。
            builtin (bool) 初始化时使用固定任务号，重复启动复用已登记任务。
            settings (dict) 构建参数或单包变更记录。

        返回值
            dict | None 新建或复用的作业；启动时队列已满则暂缓初始化。

        使用示例
            job = svc._enqueue_build("11", name="评分", requirements=[], profile="custom")
        """
        with self.job_state_lock():
            job_id = self.builtin_id() if builtin else uuid.uuid4().hex
            path = self.jobs / (job_id + ".json")
            if builtin and path.exists():
                return json.loads(path.read_bytes())
            if sum(1 for p in self.jobs.glob("*.json") if json.loads(p.read_bytes())["state"] in {"PENDING", "RUNNING"}) >= 16:
                if builtin:
                    logging.warning("环境构建队列已满，暂缓创建 HSCredit 全量环境，可稍后手动构建")
                    return None
                raise ValueError("环境构建队列已满")
            job = dict(jobId=job_id, project=project, state="PENDING", **settings)
            atomic_json(path, job)
            return job

    def job_state_lock(self):
        """为共享队列的记录读取和原子替换提供同一把跨进程锁，避免并发读取阻止 Windows 上的文件替换。获取时最多等待 5 秒，超时抛出 filelock.Timeout。

        输入参数
            无

        返回值
            filelock.FileLock 尚未获取的状态锁，进入 with 时加锁，离开时释放。

        使用示例
            # 在同步工作线程内，svc 是已初始化的 Service。
            with svc.job_state_lock():
                job_count = sum(1 for _ in svc.jobs.glob("*.json"))
        """
        # A Windows reader can deny atomic replacement. Bind every job snapshot and replacement to this lock.
        return FileLock(str(self.jobs / "submit.lock"), timeout=5)

    def claim_job(self):
        """在调用方已持有构建锁的前提下，选取一个待处理任务或接管上次中断的运行中任务。按文件名排序，持有状态锁写回 RUNNING。

        输入参数
            无

        返回值
            tuple[pathlib.Path, dict[str, object]] | None 返回作业文件路径与更新后的记录。队列没有可认领任务时返回 None。

        使用示例
            # 仅在 build_next_job 持有 build.lock 的工作线程内执行，svc 为当前 Service。
            claimed = svc.claim_job()
            if claimed is not None:
                path, job = claimed
                assert job["state"] == "RUNNING"
        """
        with self.job_state_lock():
            for path in sorted(self.jobs.glob("*.json")):
                job = json.loads(path.read_bytes())
                if job["state"] in {"PENDING", "RUNNING"}:
                    job["state"] = "RUNNING"
                    atomic_json(path, job)
                    return path, job

    def build_next_job(self):
        """在同步工作线程中尝试取得跨副本构建锁并执行一项作业。构建成功后保存 READY 与环境描述，失败时保存 FAILED 和最多 1500 字符的诊断。

        输入参数
            无

        返回值
            tuple[float, dict[str, object]] | None 返回单调时钟记录的构建起点（秒）及已落盘的终态记录。无作业或锁等待超时时返回 None。

        使用示例
            import asyncio

            # 在 svc 的作业调度协程内执行，阻塞的构建工作交给线程。
            completed = await asyncio.to_thread(svc.build_next_job)
            if completed is not None:
                started, job = completed
                print(job["jobId"], job["state"])
        """
        try:
            with FileLock(str(self.jobs / "build.lock"), timeout=0):
                claimed = self.claim_job()
                if claimed is None:
                    return
                path, job = claimed
                started = time.monotonic()
                try:
                    if "dependencyChange" in job:
                        job["environment"] = self.envs.apply_dependency_change(
                            job["project"], job["dependencyChange"], job["jobId"], job.get("sourceSettings"))
                        job["requirements"] = job["environment"]["requirements"]
                    else:
                        job["environment"] = self.envs.build(job["project"], job["name"], job["requirements"],
                                                            profile=job.get("profile", "custom"),
                                                            locked_dependencies=job.get("lockedDependencies"),
                                                            python_version=job.get("pythonVersion"))
                    job["state"] = "READY"
                except Exception as exc:
                    job.update(state="FAILED", detail=str(exc)[:1500])
                with self.job_state_lock():
                    atomic_json(path, job)
                return started, job
        except LockTimeout:
            pass

    async def run_job(self):
        """将单轮构建交给后台线程，终态保存后记录一次 ENVIRONMENT_BUILD 事件。成功事件包含环境版本 ID，未取得作业时不写完成事件。

        输入参数
            无

        返回值
            None 作业结果保存在共享队列文件中，生命周期日志保留作业标识、依赖数量和最终状态。

        使用示例
            # svc 为尚未运行持续调度器的 Service，准备处理一项已提交的构建。
            await svc.run_job()
        """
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
        """持续执行共享队列的构建任务，每轮结束后等待一秒。取消调度器时已开始的构建受保护，服务关闭阶段仍会等待其完成。

        输入参数
            无

        返回值
            None 调度循环正常运行时不会自行返回。停服时应取消并等待该协程，再调用 close 收尾。

        使用示例
            import asyncio

            # svc 是当前服务，stop 是收到停服信号时置位的 asyncio.Event。
            jobs = asyncio.create_task(svc.run_jobs())
            try:
                await stop.wait()
            finally:
                jobs.cancel()
                await asyncio.gather(jobs, return_exceptions=True)
                await svc.close()
        """
        while True:
            self.building = asyncio.create_task(self.run_job())
            await asyncio.shield(self.building)
            self.building = None
            await asyncio.sleep(1)

    @secure()
    async def GetOperation(self, request, context):
        """在共享状态锁下读取指定构建作业并核对项目归属。作业 ID 格式不符、记录缺失或项目不匹配时拒绝查询。

        输入参数
            request (pb.OperationRequest) project_id 应与提交作业时一致，job_id 为 BuildEnvironment 返回的 32 位小写十六进制 jobId。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 为当前作业记录。state 可为 PENDING、RUNNING、READY 或 FAILED，成功时 environment 包含版本，失败时 detail 提供诊断。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # job_id 是本项目调用 BuildEnvironment 后取得的作业标识。
            request = pb.OperationRequest(project_id="17", job_id=job_id)
            reply = await stub.GetOperation(request, metadata=admin, timeout=5)
            job = json.loads(reply.json)
            if job["state"] == "READY":
                env_id = job["environment"]["id"]
        """
        checked_scope(request.project_id)
        if not re.fullmatch(r"[0-9a-f]{32}", request.job_id):
            raise ValueError("作业 ID 无效")
        def snapshot():
            """在线程内持有状态锁读取作业 JSON。作业 ID 已由外层验证，读取完毕仍须核对记录的项目主键。文件缺失或格式损坏时抛出异常。

            输入参数
                无

            返回值
                dict[str, object] 当前作业的状态快照，包含 project 和 state 等字段。

            使用示例
                import asyncio

                # 仅在 GetOperation 中，snapshot 已捕获服务和当前的 request。
                job = await asyncio.to_thread(snapshot)
                if job["project"] != request.project_id:
                    raise ValueError("未找到此项目的作业")
            """
            with self.job_state_lock():
                return json.loads((self.jobs / (request.job_id + ".json")).read_bytes())
        job = await asyncio.to_thread(snapshot)
        if job["project"] != request.project_id:
            raise ValueError("未找到此项目的作业")
        return document(job)

    async def load(self, project, model, env_id, filename, digest, config, *, frozen=None, preview=False):
        """为指定环境和模型包解析解释器、展开文件树并预热进程。恢复时核对七项冻结身份与契约摘要，二者不符或通道繁忙时拒绝继续。
        线上准备成功后保存共享记录并清除节点冷标记，预览仅在独立进程池加载一个实例。

        输入参数
            project (str) 模型所属项目的十进制主键，0 表示全局范围。
            model (str) 模型的正整数主键文本，与项目共同限定版本归属。
            env_id (str) 已登记的环境版本 ID，取自环境清单的 id 字段。
            filename (str) 暂存包的原始文件名，扩展名决定文件读取方式。
            digest (str) 暂存原件的 SHA-256 小写十六进制摘要，收件区按该值查找文件。
            config (dict[str, object]) 必须提供 entrypoint，可配置 warmupCases、workers、启动超时毫秒数及内存字节上限等。
            frozen (dict[str, object] | None) 仅限关键字传入，恢复时传 record 返回的旧记录，新建版本默认为 None。
            preview (bool) 仅限关键字传入，默认 False 准备线上池，True 仅准备预览池。

        返回值
            tuple[ModelKey, dict[str, object]] 依次为不可变执行键和生效配置。配置包含字段契约、源配置、文件清单和各项摘要。

        使用示例
            # 在管理协程内，svc 为当前服务，env_id 为项目可用环境，digest 指向已暂存的 algorithm.py。
            # 文件中 compute 函数按参数名接收 value 并返回对象。
            config = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:compute",
                                     "inputMode": "PARAMETERS"}}
            key, active = await svc.load("17", "5", env_id, "algorithm.py", digest, config)
            assert key.execution_digest == active["executionDigest"]
        """
        checked_scope(project, model)
        control = self.preview_control if preview else self.control
        if not preview and control.locked():
            raise ControlBusy("预热通道正忙，请稍后再试")
        async with control:
            env, executable = await asyncio.to_thread(self.envs.resolve, project, env_id)
            if preview and frozen is not None and frozen.get("tree"):
                tree = await asyncio.to_thread(self.store.preview_tree, filename, digest, frozen["tree"])
            else:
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
            # Linux 地址空间还包含 libtorch 和 CUDA 映射。部署默认值不改写模型明示的限额或冻结身份。
            memory = self.environment_memory(env)
            if "memoryLimitBytes" not in options and memory > pool.default_memory:
                options = {**options, "memoryLimitBytes": memory}
            report = await pool.prepare(key, executable, self.store.trees / tree["treeDigest"], options,
                                        disposable=True, gpu=env.get("profile") == "gpu")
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
        """在管理端完成环境和制品校验、模型预热与执行版本冻结。成功后持久化版本记录，并为本次准备操作写入生命周期事件。

        输入参数
            request (pb.PrepareRequest) project_id 和 model_id 确定归属，environment_version_id 指向环境版本，filename 和 package_digest 指向原件，config_json 是含入口声明的 UTF-8 JSON 字节串。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Prepared model 携带后续调用所需的完整身份，config_json 是包含 contractDigest 和 executionDigest 的生效配置字节串。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # env_id 来自可用环境，digest 指向已暂存的 algorithm.py，其中 compute(value) 返回 count 为 value 加一的对象。
            entry = {"kind": "FUNCTION", "target": "algorithm:compute", "inputMode": "PARAMETERS"}
            config = {"entrypoint": entry, "warmupCases": [{"input": {"value": 2}, "expected": {"count": 3}}]}
            request = pb.PrepareRequest(
                project_id="17", model_id="5", environment_version_id=env_id,
                filename="algorithm.py", package_digest=digest, config_json=json.dumps(config).encode("utf-8"),
            )
            prepared = await stub.Prepare(request, metadata=admin, timeout=90)
            contract = json.loads(prepared.config_json)
        """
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
        """从共享记录按精确执行身份恢复模型。Worker 修订不兼容、契约摘要缺失或重建后的身份发生变化时抛出 ValueError，避免把请求交给错误的版本。

        输入参数
            key (ModelKey) 由 model_key(prepared.model) 得到的内部版本键，保留完整项目、模型、执行及环境身份。
            preview (bool) 仅可按关键字指定，默认 False 恢复线上版本，True 只恢复预览实例。

        返回值
            None 恢复后模型已在所选进程池完成加载和预热，仍使用传入的版本身份。

        使用示例
            from tianshu_runtime.server import model_key

            # svc 是 Service 实例，prepared 是当前部署成功准备版本后返回的 pb.Prepared。
            key = model_key(prepared.model)
            await svc.restore(key, preview=True)
            assert svc.preview.is_ready(key)
        """
        row = await asyncio.to_thread(self.record, key)
        if row.get("workerRevision") != self.worker_revision or not row.get("contractDigest"):
            raise ValueError("冻结记录的 Worker 或契约修订不兼容，需要原执行器或重新验分发布")
        other, _ = await self.load(key.project_id, key.model_id, key.environment_version_id,
                                   row["filename"], row["digest"], row["source"], frozen=row, preview=preview)
        if other != key:
            raise ValueError("恢复的模型执行身份不匹配")

    @secure()
    async def GetCapacity(self, request, context):
        """查询当前节点的线上与预览进程容量，或按完整身份检查某个模型版本的就绪状态。此查询不会主动加载模型。

        输入参数
            request (pb.ModelKey) 执行摘要为空时查询节点整体容量，指定执行摘要时必须同时提交其余六项身份字段。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document 整体查询的 json 包含 required、missing、workers、pools 及 preview 子对象。单个版本只返回 ready 和 previewReady 两个布尔值。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            reply = await stub.GetCapacity(pb.ModelKey(), metadata=admin, timeout=3)
            capacity = json.loads(reply.json)
            print(capacity["missing"], capacity["preview"]["workers"])
        """
        if not request.execution_digest:
            return document({**self.supervisor.capacity(), "preview": self.preview.capacity()})
        key = model_key(request)
        return document({"ready": self.supervisor.is_ready(key), "previewReady": self.preview.is_ready(key)})

    @secure()
    async def EnsureReady(self, request, context):
        """发布或审批前核对冻结记录，必要时恢复线上版本。给尚未列入常驻清单的版本保留 120 秒，减少事务提交期间被容量回收的风险。

        输入参数
            request (pb.ModelKey) Prepare 返回的完整模型身份，包括执行摘要和环境摘要。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 ready 表示本节点当前是否至少有一个可用的线上进程。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # prepared 是当前部署成功调用 Prepare 得到的版本。
            request = pb.ModelKey()
            request.CopyFrom(prepared.model)
            reply = await stub.EnsureReady(request, metadata=admin, timeout=90)
            ready = json.loads(reply.json)["ready"]
        """
        key = model_key(request)
        self.record(key)
        # Keep the observed generation admissible while the approval or rule publication transaction commits.
        # The next authoritative snapshot takes permanent ownership of any online binding.
        self.supervisor.reserve(key, 120)
        reply = await self.ensure(key)
        # 离线恢复或大模型预热可能耗尽首次保护期，审批窗口从验分完成时重新计算。
        self.supervisor.reserve(key, 120)
        return reply

    @secure()
    async def EnsurePreview(self, request, context):
        """试跑前检查预览池，目标版本尚未就绪时从共享记录恢复独立实例。预览池容量不足时可能拒绝准备。

        输入参数
            request (pb.ModelKey) 要试跑的已冻结模型版本，须完整保留 Prepare 返回的七项身份。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 ready 仅表示该节点的预览版本就绪状态。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # prepared 来自该版本的 Prepare 响应，后续试跑也使用同一节点。
            request = pb.ModelKey()
            request.CopyFrom(prepared.model)
            reply = await stub.EnsurePreview(request, metadata=admin, timeout=90)
            preview_ready = json.loads(reply.json)["ready"]
        """
        key = model_key(request)
        if not self.preview.is_ready(key):
            await self.restore(key, preview=True)
        return document({"ready": self.preview.is_ready(key)})

    async def ensure(self, key):
        """线上池已有健康进程时直接复用，否则等待 restore 按冻结记录恢复。该内部方法不分配临时保护期，发布前应由 EnsureReady 建立保护。

        输入参数
            key (ModelKey) 由 model_key(prepared.model) 得到的内部版本键，保留完整项目、模型、执行及环境身份。

        返回值
            pb.Document json 中的 ready 表示版本在线且全部进程已预热、存活并处于就绪或忙碌状态。

        使用示例
            from tianshu_runtime.server import model_key

            # svc 是 Service 实例，prepared 是当前部署成功准备版本后返回的 pb.Prepared。
            key = model_key(prepared.model)
            reply = await svc.ensure(key)
            print(reply.json)
        """
        if not self.supervisor.is_ready(key):
            await self.restore(key)
        # 日常推理可使用其余健康进程。发布时整池必须已完成预热，不能以部分容量接管流量。
        pool = self.supervisor.pools.get(key)
        ready = bool(pool and pool.state == "ONLINE" and pool.slots and all(
            slot.state in ("READY", "BUSY") and slot.process is not None
            and slot.process.process.returncode is None for slot in pool.slots))
        return document({"ready": ready})

    @secure()
    async def SyncResidency(self, request, context):
        """按权威采集时间更新部署共享的完整在线清单，应用最新有效集合并触发缺失版本的后台恢复。同一时刻的清单内容冲突时拒绝更新。

        输入参数
            request (pb.Residency) as_of_micros 是 MySQL 采集时刻的正整数微秒值，models 必须覆盖所有应在线的完整版本键。空集合表示明确取消全部常驻要求。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 required 是本节点当前需常驻的去重版本数。实际恢复进度须再查 GetCapacity 的 missing。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # 仅限负责对账的管理任务。collected_us 和完整的 pb.ModelKey 列表 online_models 来自同一数据库快照。
            request = pb.Residency(as_of_micros=collected_us, models=online_models)
            reply = await stub.SyncResidency(request, metadata=admin, timeout=5)
            required_count = json.loads(reply.json)["required"]
        """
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
        """在服务启动或收到在线清单后触发缺失版本的后台恢复。有任务正在运行或所有必需版本已就绪时不会再创建任务。

        输入参数
            无

        返回值
            None 若需恢复，将新建的 asyncio.Task 保存在 self.recovery 中。调用方在运行中的事件循环内触发即可。

        使用示例
            # 在异步启动流程中，svc 是已载入在线清单的 Service。
            svc.start_recovery()
            if svc.recovery is not None:
                await svc.recovery
        """
        if (self.recovery is None or self.recovery.done()) and any(
                not self.supervisor.is_ready(key) for key in self.supervisor.required):
            self.recovery = asyncio.create_task(self.recover_required())

    async def recover_required(self):
        """按项目、模型和执行摘要的稳定顺序依次恢复常驻版本。跳过已就绪或已从清单移除的项。单项异常只记录摘要前缀和异常类型，继续尝试其他版本。

        输入参数
            无

        返回值
            None 完成一轮恢复尝试。处理结束仍可能存在未就绪项，可从主管容量快照中的 missing 读取数量。

        使用示例
            # 在没有其他恢复任务的启动阶段，svc 已加载该部署的常驻清单。
            await svc.recover_required()
            missing = svc.supervisor.capacity()["missing"]
        """
        for key in sorted(self.supervisor.required, key=lambda k: (k.project_id, k.model_id, k.execution_digest)):
            if key not in self.supervisor.required or self.supervisor.is_ready(key):
                continue
            try:
                await self.restore(key)
            except Exception as exc:
                logging.warning("在线冻结版本恢复未就绪 %s (%s)", key.execution_digest[:12], type(exc).__name__)

    @secure(False)
    async def Infer(self, request, context):
        """使用执行凭据向线上进程池提交一次预测。模型须已就绪，任务标识用于本节点去重。请求超时或结果不明确时不会自动重发。

        输入参数
            request (pb.InferRequest) model 取完整冻结身份，task_id 和 attempt_id 标识本次任务与尝试，remaining_ms 为剩余毫秒数，input_json 为 UTF-8 JSON 字节，可选 trace_id 和阶段摘要开关。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取执行凭据并在拒绝请求时中止调用。

        返回值
            pb.InferResponse model、task_id 和 attempt_id 回显本次归属。outcome 为 SUCCESS 才读取 output_json，其他结果的输出字节为空。

        使用示例
            import json
            import uuid
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，execute 是携带执行令牌的 gRPC 调用元数据。
            # prepared.model 对应已在线的版本，该版本的输入契约要求整数 value。
            request = pb.InferRequest(
                model=prepared.model, task_id=uuid.uuid4().hex, attempt_id=uuid.uuid4().hex,
                remaining_ms=1500, input_json=json.dumps({"value": 2}).encode("utf-8"),
            )
            reply = await stub.Infer(request, metadata=execute, timeout=2)
            if reply.outcome == "SUCCESS":
                prediction = json.loads(reply.output_json)
        """
        return await self.infer(self.supervisor, request, context)

    @secure()
    async def InferPreview(self, request, context):
        """管理端在独立预览进程池试跑已准备的版本。预览不占用线上进程，资源繁忙时不排队，返回 NOT_ACCEPTED。

        输入参数
            request (pb.InferRequest) model 为已准备的预览版本，task_id 和 attempt_id 用于精确取消，input_json 为请求字节，remaining_ms 限制剩余毫秒数。include_stage_summary 为真时请求阶段摘要。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.InferResponse outcome 表示执行结论，成功结果在 output_json。stage_summary_json 可包含阶段状态与用时，未请求或响应超限时为空。

        使用示例
            import json
            import uuid
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # prepared.model 在本节点已通过 EnsurePreview 准备，输入契约包含整数 value。
            request = pb.InferRequest(
                model=prepared.model, task_id=uuid.uuid4().hex, attempt_id=uuid.uuid4().hex,
                trace_id=uuid.uuid4().hex, remaining_ms=3000, input_json=b'{"value":2}',
                include_stage_summary=True,
            )
            reply = await stub.InferPreview(request, metadata=admin, timeout=4)
            stages = json.loads(reply.stage_summary_json)["stages"] if reply.stage_summary_json else []
        """
        return await self.infer(self.preview, request, context)

    async def infer(self, pool, request, context):
        """线上与预览共用的单次推理流程。取剩余毫秒数和 RPC 期限中的较小值，预算耗尽时直接报告超时。取消会传播至所选池，再向上抛出取消异常。
        失败或请求阶段摘要时写入完成事件。摘要使报文超过限制时仅舍弃摘要，保留原业务输出。

        输入参数
            pool (Supervisor) 接收本次请求的进程主管，线上使用 self.supervisor，预览使用 self.preview。
            request (pb.InferRequest) 包含冻结身份、任务与尝试标识、跟踪号、输入字节、剩余毫秒数和可选摘要开关。
            context (grpc.aio.ServicerContext) 已完成鉴权的 RPC 上下文，time_remaining 返回剩余秒数，无期限时为 None。

        返回值
            pb.InferResponse 回显版本、任务与尝试身份，outcome 给出实际结果码。失败时 output_json 为空，可选的 stage_summary_json 保存阶段诊断。

        使用示例
            # 在已通过执行鉴权的 Infer 方法内，self 是 Service，request 和 context 由 gRPC 传入。
            reply = await self.infer(self.supervisor, request, context)
            assert reply.task_id == request.task_id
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
        """用原请求的版本、任务和尝试标识在本节点线上池发起取消。身份不匹配或任务已结束时不影响其他请求。

        输入参数
            request (pb.Task) model、task_id、attempt_id 必须与正在排队或执行的线上 Infer 请求一致。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取执行凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 cancelled 表示是否命中了有效尝试并发起取消，进程树清理由主管继续完成。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，execute 是携带执行令牌的 gRPC 调用元数据。
            # running 是本节点尚未完成且确需取消的 pb.InferRequest，保留原有三项标识。
            request = pb.Task(model=running.model, task_id=running.task_id, attempt_id=running.attempt_id)
            reply = await stub.Cancel(request, metadata=execute, timeout=3)
            cancelled = json.loads(reply.json)["cancelled"]
        """
        return document({"cancelled": await self.supervisor.cancel(model_key(request.model), request.task_id, request.attempt_id)})

    @secure()
    async def CancelPreview(self, request, context):
        """取消独立预览池中的一次试跑。必须回到发起试跑的节点，调用不会中断同一模型的线上任务。

        输入参数
            request (pb.Task) model、task_id 和 attempt_id 从待取消的 InferPreview 请求原样复制。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 cancelled 为真表示已对匹配的预览尝试发起取消，任务不存在或尝试不符时为假。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # trial 是本节点已发起、尚未结束且确需取消的预览请求。
            request = pb.Task(model=trial.model, task_id=trial.task_id, attempt_id=trial.attempt_id)
            reply = await stub.CancelPreview(request, metadata=admin, timeout=3)
            cancelled = json.loads(reply.json)["cancelled"]
        """
        return document({"cancelled": await self.preview.cancel(model_key(request.model), request.task_id, request.attempt_id)})

    @secure()
    async def Drain(self, request, context):
        """停止指定线上版本接收新任务，拒绝等待队列中的请求，等待执行中的任务结束和进程清理完成。已退池时可重复调用，冻结记录仍可恢复。

        输入参数
            request (pb.ModelKey) 由管理端确认可以退出线上池的完整模型身份，使用准备阶段返回的原始字段。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 drained 为真表示本次退池完成或该版本原本就不在池内。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # retired_model 是已完成流量切换、经管理端确认允许退池的 pb.ModelKey。
            request = pb.ModelKey()
            request.CopyFrom(retired_model)
            reply = await stub.Drain(request, metadata=admin, timeout=60)
            drained = json.loads(reply.json)["drained"]
        """
        await self.supervisor.drain(model_key(request))
        return document({"drained": True})

    @secure()
    async def RetireDrafts(self, request, context):
        """对已经撤回且允许回收的草稿，同时检查本节点的线上池和预览池。跨项目、冻结记录不匹配或参数超限时拒绝回收。
        两池中均无该版本时保存本机冷标记，保留共享制品以便恢复。

        输入参数
            request (pb.RetireDraftRequest) project_id 是目标项目，withdrawn 包含同一项目的 1 至 64 个版本键。min_idle_ms 是最短空闲时间，单位毫秒，最大为 86400000。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 中的 versions 按执行摘要返回状态。IN_USE 表示仍在池中，RETIRED 表示本次回收，COLD 表示此前已不在池中。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # withdrawn_model 是管理端已核实名下草稿撤回且无保留引用的 pb.ModelKey。
            request = pb.RetireDraftRequest(
                project_id=withdrawn_model.project_id, withdrawn=[withdrawn_model], min_idle_ms=60_000,
            )
            reply = await stub.RetireDrafts(request, metadata=admin, timeout=5)
            status = json.loads(reply.json)["versions"][withdrawn_model.execution_digest]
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
        """核对冻结版本后读取包内文件，本节点缺少文件树时先恢复原件。预览要求 UTF-8 文本且不超过 1 MiB，下载则将文件按摘要发布到共享导出区。

        输入参数
            request (pb.FileRequest) model 指定已冻结版本，path 是文件清单中的相对路径。download 默认 False 预览文本，True 导出原件。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 含 path、size 和 sha256。预览时另有 text 字段，下载时使用摘要定位共享目录中的文件。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # prepared 为可访问的 pb.Prepared，其文件清单列出了可预览的 algorithm.py。
            request = pb.FileRequest(model=prepared.model, path="algorithm.py", download=False)
            reply = await stub.ReadFile(request, metadata=admin, timeout=10)
            text = json.loads(reply.json)["text"]
        """
        key = model_key(request.model)
        row = self.record(key)
        if not (self.store.trees / row["tree"]["treeDigest"]).is_dir():
            await asyncio.to_thread(self.store.materialize, row["filename"], row["digest"])
        action = self.store.export if request.download else self.store.read
        return document(await asyncio.to_thread(action, row["tree"], request.path))

    @secure()
    async def ChangeFiles(self, request, context):
        """复核原版本后顺序执行一组编辑，导出新 ZIP 并保留原件。通道已满、目标冲突或旧摘要不符时拒绝变更。

        输入参数
            request (pb.ChangeRequest) model 指定冻结来源，changes_json 是 1 至 128 个操作组成的 UTF-8 JSON 数组。改动已有文件时应提供 expectedOldSha256。
            context (grpc.aio.ServicerContext) gRPC 提供的服务端上下文，读取管理凭据并在拒绝请求时中止调用。

        返回值
            pb.Document json 含导出包摘要 packageDigest 与字节数 size。若文件清单未改变，则只返回 noChange 为真。

        使用示例
            import json
            from tianshu_runtime.protocol import runtime_pb2 as pb

            # stub 是已连接的异步 PythonRuntimeStub，admin 是携带管理令牌的 gRPC 调用元数据。
            # prepared 指向有权编辑的测试草稿原件，其清单中尚无 notes.txt。
            edits = [{"op": "ADD_TEXT", "path": "notes.txt", "text": "记录本次试跑"}]
            request = pb.ChangeRequest(
                model=prepared.model, changes_json=json.dumps(edits, ensure_ascii=False).encode("utf-8"),
            )
            reply = await stub.ChangeFiles(request, metadata=admin, timeout=20)
            package = json.loads(reply.json)
        """
        row = self.record(model_key(request.model))
        if self.control.locked():
            raise ValueError("文件处理通道正忙")
        async with self.control:
            await asyncio.to_thread(self.store.materialize, row["filename"], row["digest"])
            return document(await asyncio.to_thread(self.store.change, row["tree"], json.loads(request.changes_json)))


def configured_supervisor():
    """读取以 PYTHON_RUNTIME_ 开头的部署选项，设置进程数、排队等待毫秒数、CPU 线程数和内存字节限额。
    未提供的参数沿用 Supervisor 默认值，非整数或不合范围的配置会抛出 ValueError。

    输入参数
        无

    返回值
        Supervisor 新建的线上主管实例，准备模型时按其资源上限分配进程。

    使用示例
        from tianshu_runtime.server import configured_supervisor

        online = configured_supervisor()
        capacity = online.capacity()
        print(capacity["maxWorkers"])
    """
    options = {"MAX_WORKERS": "max_workers", "MAX_PROJECT_WORKERS": "max_project_workers",
               "QUEUE_CAPACITY": "max_queued", "POOL_QUEUE_CAPACITY": "max_pool_queue",
               "QUEUE_WAIT_MS": "max_queue_wait_ms", "QUEUE_BYTES": "max_queued_bytes",
               "INFLIGHT_BYTES": "max_inflight_bytes", "CPU_BUDGET": "cpu_budget",
               "MEMORY_BUDGET_BYTES": "memory_budget_bytes", "WORKER_MEMORY_BYTES": "worker_memory_bytes"}
    return Supervisor(**{argument: int(os.environ["PYTHON_RUNTIME_" + key])
                         for key, argument in options.items() if os.getenv("PYTHON_RUNTIME_" + key)})


def preview_supervisor(online):
    """按预览专用配置创建独立主管。默认只有一个预览进程，每项目最多使用一个，不保留排队额度，繁忙时立即拒绝试跑。

    输入参数
        online (Supervisor) 已配置的线上主管，提供输入、输出和执行中字节上限，以及未单独配置时使用的 CPU 和内存预算。

    返回值
        Supervisor 具有独立的进程池、去重记录和资源计数的预览主管，Service 初始化时另为它设置预览事件模式。

    使用示例
        from tianshu_runtime.server import configured_supervisor, preview_supervisor

        online = configured_supervisor()
        preview = preview_supervisor(online)
        assert preview.max_pool_queue == 0
    """
    workers = int(os.getenv("PYTHON_RUNTIME_PREVIEW_WORKERS") or 2)
    cpu = int(os.getenv("PYTHON_RUNTIME_PREVIEW_CPU_BUDGET") or online.cpu_budget)
    memory = int(os.getenv("PYTHON_RUNTIME_PREVIEW_MEMORY_BUDGET_BYTES") or online.memory_budget)
    per_worker = online.default_memory or (memory // workers if workers > 0 else 0)
    return Supervisor(max_workers=workers, max_project_workers=workers, max_pool_queue=0, max_queued=0,
                      max_input_bytes=online.max_input, max_output_bytes=online.max_output,
                      max_inflight_bytes=online.max_inflight, cpu_budget=cpu,
                      memory_budget_bytes=memory, worker_memory_bytes=per_worker)


async def start_server(root, node, journal):
    """加载共享环境与节点缓存，准备内置环境，再按 PYTHON_LISTEN 配置启动 gRPC 监听。
    配置 PYTHON_TLS_DIR 时要求双向 TLS，非回环明文监听须显式声明可信网络。调用方负责后续调度、恢复及关闭。

    输入参数
        root (pathlib.Path) 部署共享目录，包含环境、作业和冻结执行记录。
        node (pathlib.Path) 节点工作目录，用于本机解释器安装、缓存和节点状态。
        journal (LifecycleJournal) 当前部署和节点共用的生命周期日志实例，成功启动后交由 Service 管理。

    返回值
        tuple[Service, grpc.aio.Server] 依次为服务实现与已经开始监听的异步服务器，调用方停止服务器后应等待服务清理完成。

    使用示例
        from tianshu_runtime.server import start_server

        # root、node 和 journal 已按部署初始化，交换目录、令牌和监听参数已配置。
        # 在独立测试节点检查启动后的容量，结束时主动释放资源。
        svc, server = await start_server(root, node, journal)
        try:
            print(svc.supervisor.capacity()["required"])
        finally:
            await server.stop(5)
            await svc.close()
    """
    envs = Environments(root / "environments", os.getenv("PYTHON_MANAGED_VERSION", "3.12.12"), node / "installed")
    admin, execute = os.getenv("PYTHON_MANAGEMENT_TOKEN", ""), os.getenv("PYTHON_EXECUTION_TOKEN", "")
    svc = Service(root, node, Path(os.environ["PYTHON_EXCHANGE_DIR"]), envs, configured_supervisor(), admin, execute,
                  journal=journal)
    await asyncio.to_thread(svc.init_environments)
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
    """运行时进程入口。根据部署环境创建事件日志并启动 gRPC、构建调度和在线版本恢复。收到停止信号后依次停止接收请求并清理后台任务和进程。
    服务器启动失败时先登记失败事件并关闭日志，再将异常交给启动方。

    输入参数
        无

    返回值
        None 服务正常运行时持续等待停止信号，完成停服与资源回收后返回。

    使用示例
        from tianshu_runtime.server import serve

        # 在独立进程主线程的事件循环中调用，已配置共享与节点目录、交换目录和两类令牌。
        # 服务在收到 SIGINT 或 SIGTERM 后退出。
        await serve()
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
