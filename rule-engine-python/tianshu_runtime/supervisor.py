"""在同一个事件循环内管理模型进程池。请求从受理、排队到执行和取消共用一套时间与资源预算。"""

import asyncio
import hashlib
import json
import math
import os
import random
import time
from collections import OrderedDict, deque
from dataclasses import asdict, dataclass, field
from pathlib import Path

from tianshu_runtime import wire
from tianshu_runtime.transport import WorkerProcess

INLINE_REPLY_LIMIT = 32 * 1024


@dataclass(frozen=True)
class ModelKey:
    """用不可变的七项身份区分进程池和任务去重范围。部署时使用已冻结的模型与环境信息，
    只要执行版本或运行环境不同，就不能复用原进程池。任一字段为空、超过 256 个字符或不是字符串时抛出 ValueError。

    输入参数
        project_id (str) 模型所属项目的稳定主键文本。
        model_id (str) 项目下模型的稳定主键文本。
        execution_version (str) 已冻结的模型执行版本标识。
        execution_digest (str) 该版本实际执行内容的摘要。
        environment_version_id (str) 解释器和依赖所在的环境版本标识。
        env_digest (str) 环境依赖清单摘要，用于区分不同依赖组合。
        base_profile_digest (str) 环境基座配置摘要，用于区分不同的运行基础。

    返回值
        ModelKey 可作为字典键或集合成员的完整执行身份。

    使用示例
        from tianshu_runtime.supervisor import ModelKey

        key = ModelKey("41", "5", "a" * 64, "b" * 64, "c" * 64, "d" * 64, "e" * 64)
        assert key.project_id == "41" and key.model_id == "5"
    """
    project_id: str
    model_id: str
    execution_version: str
    execution_digest: str
    environment_version_id: str
    env_digest: str
    base_profile_digest: str

    def __post_init__(self):
        """数据类生成的构造器会自动校验全部七项身份字段。字段不是非空字符串或超过 256 个字符时抛出 ValueError，防止错误复用进程池。

        输入参数
            无

        返回值
            None 只校验已赋值的字段，不修改对象或访问进程池。

        使用示例
            from tianshu_runtime.supervisor import ModelKey

            # 实例化会自动调用 __post_init__，空项目标识会被拒绝。
            try:
                ModelKey("", "5", "v1", "digest", "env1", "lock1", "cpu")
            except ValueError as error:
                print(str(error))
        """
        if any(not isinstance(v, str) or not v or len(v) > 256 for v in asdict(self).values()):
            raise ValueError("all seven immutable model identity fields are required")


class RuntimeFailure(Exception):
    """主管向 RPC 层报告任务未受理、重复、超时和模型错误等情况的异常。调用方应检查 kind，再按接口权限决定是否展示 detail。

    输入参数
        kind (str) 交给 RPC 层判断的运行结果码，如 NOT_ACCEPTED、TIMEOUT 或 MODEL_ERROR。
        detail (object) 内部诊断信息，按字符串转换后最多保留 400 个字符，避免传入敏感数据。

    返回值
        RuntimeFailure 包含分类 kind 和截断后的诊断 detail 的异常实例。

    使用示例
        from tianshu_runtime.supervisor import RuntimeFailure

        try:
            raise RuntimeFailure("NOT_ACCEPTED", "worker queue is full")
        except RuntimeFailure as error:
            assert error.kind == "NOT_ACCEPTED"
    """
    def __init__(self, kind, detail):
        """初始化运行失败异常，使 str(error) 与保存的诊断文本一致。创建实例本身不会中断调用。

        输入参数
            kind (str) 交给 RPC 层判断的运行结果码，如 NOT_ACCEPTED、TIMEOUT 或 MODEL_ERROR。
            detail (object) 内部诊断信息，按字符串转换后最多保留 400 个字符，避免传入敏感数据。

        返回值
            None 将分类和截断后的诊断写入异常实例。

        使用示例
            from tianshu_runtime.supervisor import RuntimeFailure

            failure = RuntimeFailure("TIMEOUT", "queue budget expired")
            assert str(failure) == failure.detail
        """
        self.kind = kind
        self.detail = str(detail)[:400]
        super().__init__(self.detail)


@dataclass(eq=False)
class Attempt:
    """主管为一次已受理的推理尝试保存输入、期限和结果。排队、执行与取消共用同一个完成通知，
    即使输入正文已清除，仍需保留最初的字节数，直至执行槽位释放。

    输入参数
        task (str) 本模型版本内用于去重的任务标识。
        attempt (str) 当前尝试标识，取消和超时回调据此拒绝过期操作。
        body (bytes) 提交给模型的 UTF-8 JSON 字节，任务完成后清空。
        deadline (float) 事件循环时钟上的绝对截止时刻，单位为秒。
        done (asyncio.Future[bytes]) 在当前事件循环创建的完成通知，成功携带输出字节，失败携带 RuntimeFailure。
        size (int) 原始输入字节数，用于排队和执行配额结算。
        timer (asyncio.TimerHandle | None) 当前排队或执行期限的定时器，初始为 None。
        slot (Slot | None) 已分派的槽位，等待分派时为 None。
        stages (CallStages | None) 本次请求可选的阶段跟踪器，默认 None。
        admitted (float) 受理时的单调时钟秒数，默认在构造时采样。
        execution_start (float | None) 实际开始与 Worker 交换推理数据的单调时钟秒数，尚未开始时为 None。

    返回值
        Attempt 由主管更新的单次尝试状态，调用方通过 done 等待结果。

    使用示例
        import asyncio
        from tianshu_runtime.supervisor import Attempt

        # 在异步调度器中创建一次尚未分派的尝试。
        loop = asyncio.get_running_loop()
        payload = b'{"n": 3}'
        job = Attempt("t-1", "a-1", payload, loop.time() + 2, loop.create_future(), len(payload))
        assert job.slot is None and not job.done.done()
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
    """表示进程池中的一个并发位置。维护任务在故障后可为同一槽位更换进程，
    回收前仍由该槽位持有执行请求和字节配额。

    输入参数
        state (str) 当前阶段，默认为 STARTING，后续由维护任务切换到就绪、忙碌、回收等状态。
        process (WorkerProcess | None) 当前代次的进程包装对象，尚未启动时为 None。
        job (Attempt | None) 占用该槽位的推理尝试，空闲时为 None。
        io (asyncio.Task | None) 当前可取消的进程通信任务，默认 None。
        manager (asyncio.Task | None) 跨进程代次运行的维护任务，默认 None。
        wake (asyncio.Event) 调度或退池时使用的唤醒信号，每个槽位默认单独创建。
        failures (deque[float]) 近期进程替换的单调时钟秒数，默认为空队列，用于退避与熔断。
        prepare_started (float | None) 本代预热开始时的单调时钟秒数，未预热或已就绪时为 None。

    返回值
        Slot 独立的调度状态，实例化时尚未创建操作系统进程。

    使用示例
        from tianshu_runtime.supervisor import Slot

        slots = [Slot() for _ in range(2)]
        assert slots[0].wake is not slots[1].wake
    """
    state: str = "STARTING"
    process: WorkerProcess | None = None
    job: Attempt | None = None
    io: asyncio.Task | None = None
    manager: asyncio.Task | None = None
    wake: asyncio.Event = field(default_factory=asyncio.Event)
    failures: deque = field(default_factory=deque)
    prepare_started: float | None = None


@dataclass
class ProjectLoad:
    """同项目所有版本共享的即时用量。排队与执行分别记账，进程清理完成后才释放在途额度。

    输入参数
        queued (int) 等待中的请求数，初始为零。
        queued_bytes (int) 排队输入总字节数，初始为零。
        inflight_bytes (int) 占用执行槽位的输入字节数，初始为零。

    返回值
        ProjectLoad 由主管事件循环独占的项目用量记录。

    使用示例
        from tianshu_runtime.supervisor import ProjectLoad

        usage = ProjectLoad()
        assert usage.queued == usage.queued_bytes == usage.inflight_bytes == 0
    """
    queued: int = 0
    queued_bytes: int = 0
    inflight_bytes: int = 0


@dataclass(eq=False)
class Pool:
    """按同一模型身份组织解释器、冻结配置和多个进程槽位。首轮所有进程都就绪且契约一致后才开放推理，
    池内按入队顺序分派，排队和执行中的输入分别占用字节配额。生产代码通过 Supervisor.prepare 建立该对象。

    输入参数
        key (ModelKey) 当前池承载的唯一模型和环境身份。
        python (Path) 实际使用的解释器绝对路径，保留虚拟环境的可执行文件入口。
        root (Path) 存放模型代码和资源的已解析目录。
        fingerprint (str) 除 contractDigest 外的模型配置按确定顺序编码后计算的 SHA-256 摘要。
        options (bytes) 发给每代进程的准备消息，含模型配置、内存和输入输出字节限制。
        threads (int) 每个进程分配的原生计算线程数。
        memory (int) 单进程内存额度，单位为字节，零表示不追加内存限制。
        startup_seconds (float) 每代 Worker 执行准备消息允许的最长秒数。
        slots (list[Slot]) 预先分配的并发槽位，每个槽位最多承载一笔推理。
        prepared (asyncio.Future[None]) 并发准备请求共享的完成通知，全部就绪后成功，初次失败时记录异常。
        disposable (bool) 是否允许容量不足时回收无保护的空闲池，默认 False。
        warmup_cases (int) 预热用例数，默认零，用于生命周期统计。
        resource_modules (int) 资源模块数，默认零，用于生命周期统计。
        state (str) 池所处阶段，初始为 WARMING，随后可转为 ONLINE 或 DRAINING。
        contract (dict | None) 由多进程核对一致的模型契约，首次预热完成前可能为 None。
        queue (OrderedDict[str, Attempt]) 按任务标识索引的等待队列，默认按插入次序处理。
        queued_bytes (int) 当前排队输入的总字节数，初始为零。
        inflight_bytes (int) 已分派但尚未释放的输入总字节数，初始为零。
        last_failure (str) 最近一次进程故障的内部说明，默认空串。
        replacements (int) 已启动的进程替换次数，初始为零。
        last_use (float) 以单调时钟秒数表示的最近使用时刻，默认取构造时间。

    返回值
        Pool 当前事件循环独享的可变进程池状态，契约由主管保存并向调用方返回副本。

    使用示例
        from tianshu_runtime.supervisor import Pool

        # 在异步管理流程中，sup 为 Supervisor，key 为已通过 prepare 的 ModelKey。
        pool = sup.pools[key]
        assert isinstance(pool, Pool)
        idle = sum(slot.state == "READY" for slot in pool.slots)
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
    gpu: bool = False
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
    """校验整数配置是否位于闭区间内。布尔值即使与零或一相等，也与越界值一样触发 ValueError。

    输入参数
        value (object) 待检查的配置原值，只接受内置 int。
        name (str) 失败提示中展示的参数名。
        maximum (int) 允许的最大值，包含该端点。
        minimum (int) 允许的最小值，默认 1，包含该端点。

    返回值
        int 通过校验的原始整数，不做截断或自动转换。

    使用示例
        from tianshu_runtime.supervisor import _bound

        limit = _bound(0, "max_queued", 100_000, minimum=0)
        assert limit == 0
    """
    if type(value) is not int or not minimum <= value <= maximum:
        raise ValueError(f"{name} must be an integer in [{minimum}, {maximum}]")
    return value


class Supervisor:
    """在单个事件循环内管理模型进程池，协调预热、项目轮转、分层配额、超时与精确取消。
    线上和预览通常分别创建实例。准备完成后通过 infer 预测，版本退出调用 drain，服务结束调用 close。

    输入参数
        max_workers (int | None) 此主管最多容纳的进程数，默认先读 PYTHON_RUNTIME_MAX_WORKERS，未设置时为 4。
        max_pool_queue (int) 单个版本最多排队的请求数，默认 2，零表示不允许排队。
        max_queue_wait_ms (int) 最大排队毫秒数，默认 25，零表示必须立即获得槽位。
        max_queued (int | None) 所有池合计的排队条数上限，默认是进程数上限的两倍。
        max_queued_bytes (int) 所有池排队输入的总字节上限，默认 16 MiB。
        max_inflight_bytes (int) 所有池执行中输入的总字节上限，默认 32 MiB。
        max_input_bytes (int) 单次推理输入的字节上限，默认 1 MiB。
        max_output_bytes (int) 单次推理输出的字节上限，默认 4 MiB。
        max_project_workers (int | None) 单个项目的进程上限，默认取总进程数上限的一半向上取整。
        max_project_queued (int | None) 单个项目的排队条数上限，默认取总排队条数上限的一半向上取整且至少为 1。
        max_pool_queued_bytes (int | None) 单池排队输入的字节上限，默认沿用 max_queued_bytes。
        max_project_queued_bytes (int | None) 单项目排队输入的字节上限，默认沿用 max_queued_bytes。
        max_project_inflight_bytes (int | None) 单项目执行中输入的字节上限，默认沿用 max_inflight_bytes。
        max_pool_inflight_bytes (int | None) 单池执行中输入的字节上限，默认沿用 max_inflight_bytes。
        cpu_budget (int | None) 允许分配的原生线程总数，默认与进程数上限相同。
        memory_budget_bytes (int) 所有进程预留内存的总字节上限，默认 0 表示不限制总额。
        worker_memory_bytes (int) 单进程默认内存字节数，也是模型可声明的最低额度，默认 0。
        startup_timeout_ms (int) 模型准备交换的默认及最大等待毫秒数，默认 60000。
        shutdown_grace_ms (int) 优雅关闭时发送关闭请求和等待退出各自的宽限毫秒数，默认 300。
        dedup_seconds (int) 已分派任务完成后保留去重记录的秒数，默认 60。
        dedup_capacity (int) 已结束任务去重记录的最大条数，默认 8192，超限时先移除最早记录。

    返回值
        Supervisor 拥有独立容量预算、常驻清单和去重记录的调度实例，构造时尚不启动进程。

    使用示例
        from tianshu_runtime.supervisor import Supervisor

        # 在服务的异步入口中分别设置线上和预览并发。
        online = Supervisor(max_workers=4)
        preview = Supervisor(max_workers=1, max_pool_queue=0)
        try:
            assert online.capacity()["maxWorkers"] == 4
        finally:
            await preview.close()
            await online.close()
    """
    def __init__(self, *, max_workers=None, max_pool_queue=2, max_queue_wait_ms=25,
                 max_queued=None, max_queued_bytes=16 << 20, max_inflight_bytes=32 << 20,
                 max_input_bytes=1 << 20, max_output_bytes=4 << 20,
                 max_project_workers=None, max_project_queued=None, max_pool_queued_bytes=None,
                 max_project_queued_bytes=None, max_project_inflight_bytes=None, max_pool_inflight_bytes=None,
                 cpu_budget=None, memory_budget_bytes=0, worker_memory_bytes=0,
                 startup_timeout_ms=60_000, shutdown_grace_ms=300, dedup_seconds=60, dedup_capacity=8192):
        """配置本实例的进程、队列、执行预算和任务去重窗口，所有参数均通过关键字传入。
        受范围检查的整数不接受布尔值或越界值，否则抛出 ValueError。启用总内存预算时还需给每进程指定非零额度。

        输入参数
            max_workers (int | None) 此主管最多容纳的进程数，默认先读 PYTHON_RUNTIME_MAX_WORKERS，未设置时为 4。
            max_pool_queue (int) 单个版本最多排队的请求数，默认 2，零表示不允许排队。
            max_queue_wait_ms (int) 最大排队毫秒数，默认 25，零表示必须立即获得槽位。
            max_queued (int | None) 所有池合计的排队条数上限，默认是进程数上限的两倍。
            max_queued_bytes (int) 所有池排队输入的总字节上限，默认 16 MiB。
            max_inflight_bytes (int) 所有池执行中输入的总字节上限，默认 32 MiB。
            max_input_bytes (int) 单次推理输入的字节上限，默认 1 MiB。
            max_output_bytes (int) 单次推理输出的字节上限，默认 4 MiB。
            max_project_workers (int | None) 单个项目的进程上限，默认取总进程数上限的一半向上取整。
            max_project_queued (int | None) 单个项目的排队条数上限，默认取总排队条数上限的一半向上取整且至少为 1。
            max_pool_queued_bytes (int | None) 单池排队输入的字节上限，默认沿用 max_queued_bytes。
            max_project_queued_bytes (int | None) 单项目排队输入的字节上限，默认沿用 max_queued_bytes。
            max_project_inflight_bytes (int | None) 单项目执行中输入的字节上限，默认沿用 max_inflight_bytes。
            max_pool_inflight_bytes (int | None) 单池执行中输入的字节上限，默认沿用 max_inflight_bytes。
            cpu_budget (int | None) 允许分配的原生线程总数，默认与进程数上限相同。
            memory_budget_bytes (int) 所有进程预留内存的总字节上限，默认 0 表示不限制总额。
            worker_memory_bytes (int) 单进程默认内存字节数，也是模型可声明的最低额度，默认 0。
            startup_timeout_ms (int) 模型准备交换的默认及最大等待毫秒数，默认 60000。
            shutdown_grace_ms (int) 优雅关闭时发送关闭请求和等待退出各自的宽限毫秒数，默认 300。
            dedup_seconds (int) 已分派任务完成后保留去重记录的秒数，默认 60。
            dedup_capacity (int) 已结束任务去重记录的最大条数，默认 8192，超限时先移除最早记录。

        返回值
            None 初始化空的进程池索引、任务队列和计数器，等待 prepare 创建实际 Worker。

        使用示例
            from tianshu_runtime.supervisor import Supervisor

            # 在异步入口初始化两个进程名额，每个名额预留 512 MiB。
            sup = Supervisor(max_workers=2, memory_budget_bytes=1 << 30, worker_memory_bytes=512 << 20)
            try:
                assert sup.capacity()["workers"] == 0
            finally:
                await sup.close()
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
        self.projects: dict[str, ProjectLoad] = {}
        # 只将有等待任务的项目及版本加入轮转，空闲池不参与调度扫描。
        self.waiting: OrderedDict[str, OrderedDict[Pool, None]] = OrderedDict()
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
        """以当前运行模式把生命周期事件交给已绑定的日志。调用方只应传入标识、计数和状态，
        不得把模型原始输入输出或异常文本当作附加字段。

        输入参数
            stage (str) 生命周期阶段名，例如 WORKER_START、POOL_DRAIN。
            outcome (str) 本阶段结果，默认 SUCCESS。
            **fields (ModelKey | float | str | int) 可选的 key、单调时钟起点 since、进程代次、任务标识或字节数等具名字段。

        返回值
            None 已配置日志时提交事件，未绑定时直接返回。

        使用示例
            # 在异步处理入口内，sup 已绑定 LifecycleJournal，key 是本次加载的 ModelKey。
            sup.event("MODEL_LOAD_WARMUP", key=key, warmupCases=2, resourceModules=1)
        """
        if self.journal is not None:
            self.journal.emit(self.mode, stage, outcome, **fields)

    def set_required(self, keys):
        """用完整的线上清单替换常驻版本集合，移除已转为常驻或已过期的临时保留。
        该操作只更新保护范围，加载缺失版本由上层就绪检查负责。

        输入参数
            keys (Iterable[ModelKey]) 当前需要持续保留的所有版本，传空集合表示清除常驻要求。

        返回值
            None 更新 required 和 reservations，不启动或终止进程。

        使用示例
            from tianshu_runtime.supervisor import ModelKey

            key = ModelKey("41", "5", "a" * 64, "b" * 64, "c" * 64, "d" * 64, "e" * 64)
            from tianshu_runtime.supervisor import Supervisor

            sup = Supervisor(max_workers=2)
            sup.set_required({key})
            assert sup.capacity()["missing"] == 1
        """
        self.required = frozenset(keys)
        now = time.monotonic()
        self.reservations = {key: until for key, until in self.reservations.items()
                             if key not in self.required and until > now}

    def reserve(self, key, seconds):
        """在发布事务完成前暂时保护候选版本，只有新的到期时刻更晚时才延长。已常驻的版本由线上清单保护。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            seconds (int | float) 本次请求保护的秒数，以当前单调时钟为起点。

        返回值
            None 更新临时保留期限，防止主管为新版本腾出容量时过早回收该池。

        使用示例
            # sup 为当前 Supervisor，key 为刚刚预热成功、等待发布的模型版本。
            sup.reserve(key, 120)
            assert sup._protected(key)
        """
        if key not in self.required:
            self.reservations[key] = max(self.reservations.get(key, 0), time.monotonic() + seconds)

    def _protected(self, key):
        """在按容量选择回收目标时，同时核对常驻清单和临时保留期限。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。

        返回值
            bool 版本已列为常驻或临时保留尚未到期时为 True。

        使用示例
            # sup 为当前的 Supervisor，key 为候选 ModelKey。
            can_consider_eviction = not sup._protected(key)
        """
        return key in self.required or self.reservations.get(key, 0) > time.monotonic()

    def _fits(self, key, workers, threads, memory, pools):
        """按当前保留的池核算剩余进程、项目、原生线程及内存额度。仅做容量判断，调用本身不占用资源。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            workers (int) 准备新增的 Worker 数量。
            threads (int) 每个 Worker 分配的原生计算线程数。
            memory (int) 每个进程预留的内存字节数，启用总内存预算时必须为正数。
            pools (Sequence[Pool]) 假定继续保留的进程池，需要能重复遍历。

        返回值
            bool | Literal[0] 所有额度均满足时为 True。超过上限返回 False，启用总内存预算但未预留内存时也可能返回整数 0。

        使用示例
            # sup 为当前 Supervisor，key 为计划新增的模型身份。
            remaining = list(sup.pools.values())
            fits = bool(sup._fits(key, 1, 2, 512 << 20, remaining))
        """
        return (workers + sum(len(p.slots) for p in pools) <= self.max_workers
                and workers + sum(len(p.slots) for p in pools if p.key.project_id == key.project_id) <= self.max_project_workers
                and workers * threads + sum(len(p.slots) * p.threads for p in pools) <= self.cpu_budget
                and (not self.memory_budget or memory and workers * memory + sum(len(p.slots) * p.memory for p in pools) <= self.memory_budget))

    async def _make_room(self, key, workers, threads, memory):
        """新增版本前先确认回收空闲池足以满足申请，再优先释放同项目中最久未使用且未受保护的可丢弃池。
        若全部候选都不足则抛出 NOT_ACCEPTED，主管已关闭时抛出 UNAVAILABLE。退池期间有并发变化时重新核算。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            workers (int) 准备新增的 Worker 数量。
            threads (int) 每个 Worker 分配的原生计算线程数。
            memory (int) 每个进程预留的内存字节数，启用总内存预算时必须为正数。

        返回值
            None 满足预算或目标池已经存在时返回，实际分配由 prepare 负责。

        使用示例
            # 在异步 prepare 流程内，sup 是待启动实例，key 为待创建版本。
            # 在已有实例上调用可能回收符合条件的空闲进程池。
            await sup._make_room(key, workers=1, threads=1, memory=512 << 20)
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

    async def prepare(self, key, python, root, config, *, disposable=False, gpu=False):
        """首次调用时为冻结版本启动进程并执行模型初始化和预热。同一身份、路径和配置的并发请求共享准备任务。
        每个进程须返回相同契约。绑定冲突、预算不足、准备超时或契约不符会抛出 RuntimeFailure。
        仅对已审核的模型目录调用，预热会在子进程内执行其中的代码。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            python (str | Path) 模型环境中的 Python 可执行文件，保留虚拟环境入口的符号链接。
            root (str | Path) 已存在且包含模型模块的根目录，也是 Worker 的工作目录。
            config (dict[str, object]) 含 entrypoint 的配置，可指定 workers、nativeThreads、memoryLimitBytes、startupTimeoutMs、warmupCases 和 contractDigest。
            disposable (bool) 仅限关键字，默认 False。为 True 时新建池在无任务且未受保护时可被自动回收。
            gpu (bool) 仅由已校验的冻结环境决定，替换 Worker 时沿用。

        返回值
            dict[str, object] 已通过各进程一致性检查的模型契约副本，contractDigest 可用于后续比对。

        使用示例
            import sys
            import tempfile
            from pathlib import Path
            from tianshu_runtime.supervisor import ModelKey, Supervisor

            # 在异步函数中创建隔离的临时模型，退出时回收子进程和文件。
            key = ModelKey("41", "5", "a" * 64, "b" * 64, "c" * 64, "d" * 64, "e" * 64)
            entry = {"kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"}
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                (root / "algorithm.py").write_text('def predict(data): return {"score": data["n"] * 2}', encoding="utf-8")
                sup = Supervisor(max_workers=1)
                try:
                    contract = await sup.prepare(key, sys.executable, root, {"entrypoint": entry})
                    assert contract["contractDigest"]
                    result = await sup.infer(key, "order-1", "try-1", b'{"n": 3}', 3000)
                    print(result.decode("utf-8"))
                finally:
                    await sup.close()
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
            if (python, root, fingerprint, gpu) != (pool.python, pool.root, pool.fingerprint, pool.gpu):
                raise RuntimeFailure("INVALID_INPUT", "immutable model key already has a different binding")
            if pool.state not in ("WARMING", "ONLINE"):
                raise RuntimeFailure("UNAVAILABLE", "pool is draining")
        else:
            future = asyncio.get_running_loop().create_future()
            # The management RPC may disconnect while a shared prepare operation completes.
            future.add_done_callback(lambda f: f.exception() if not f.cancelled() else None)
            pool = Pool(key, python, root, fingerprint, options, threads, memory, startup / 1000,
                        [Slot() for _ in range(workers)], future, disposable=disposable, gpu=gpu)
            warmups = config.get("warmupCases")
            resources = config.get("resourceModules", config.get("resources"))
            pool.warmup_cases = len(warmups) if isinstance(warmups, list) else 0
            pool.resource_modules = len(resources) if isinstance(resources, list) else 0
            self.pools[key] = pool
            self.projects.setdefault(key.project_id, ProjectLoad())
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
        """按项目身份取得当前登记的所有版本池，供退池时确认是否可释放项目计数。

        输入参数
            project_id (str) 需要统计的项目主键文本，与 ModelKey.project_id 完全匹配。

        返回值
            list[Pool] 当前项目的池对象列表，未登记时为空，列表中的池仍由主管持有。

        使用示例
            from tianshu_runtime.supervisor import Supervisor

            sup = Supervisor(max_workers=2)
            worker_count = sum(len(pool.slots) for pool in sup._project("41"))
        """
        return [p for p in self.pools.values() if p.key.project_id == project_id]

    def is_ready(self, key):
        """检查池是否已上线，且至少有一个处于就绪或忙碌状态的存活进程。
        即使返回 True，也要在受理时另行判断空闲槽位和队列预算。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。

        返回值
            bool 当前具备已预热且存活的进程时为 True。

        使用示例
            # sup 为正在提供服务的 Supervisor，key 为调用方已核验的模型身份。
            if not sup.is_ready(key):
                print("模型尚未完成预热")
        """
        pool = self.pools.get(key)
        return bool(pool and pool.state == "ONLINE" and any(
            s.state in ("READY", "BUSY") and s.process is not None and s.process.process.returncode is None
            for s in pool.slots))

    def capacity(self):
        """汇总当前主管的容量和池状态。ready 仅统计空闲就绪进程，missing 使用版本可用性判断，忙碌进程仍可使版本保持可用。

        输入参数
            无

        返回值
            dict[str, object] 含 required、missing、workers、ready、busy、queued 和字节计数，pools 还列出空闲毫秒、进程代次及日志字节数。

        使用示例
            from tianshu_runtime.supervisor import Supervisor

            sup = Supervisor(max_workers=2)
            stats = sup.capacity()
            assert stats["workers"] == 0 and stats["maxWorkers"] == 2
        """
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
        """在推理路径之外采样就绪或忙碌进程的资源统计，同一指标逐进程相加，各进程峰值可能发生在不同时刻。

        输入参数
            无

        返回值
            dict[str, int | float] cpuSeconds 是累计 CPU 秒数，Linux 可含 rssBytes 和 sumPeakRssBytes，Windows 可含 sumPeakJobCommitBytes。

        使用示例
            from tianshu_runtime.supervisor import Supervisor

            usage = Supervisor(max_workers=1).resource_usage()
            assert usage["cpuSeconds"] == 0.0
        """
        total = {"cpuSeconds": 0.0}
        for pool in self.pools.values():
            for slot in pool.slots:
                if slot.process and slot.state in ("READY", "BUSY"):
                    for name, value in slot.process.usage().items():
                        total[name] = total.get(name, 0) + value
        return total

    async def infer(self, key, task_id, attempt_id, input_bytes, timeout_ms, *, stages=None):
        """将一份输入交给已准备的模型。排队和执行共用总期限，任务按版本与任务号去重，取消时再核对尝试号。
        RuntimeFailure.kind 区分未受理、重复任务、超时和模型失败等结果。已分派任务即使出错也不会自动重发。
        取消调用协程会触发内部中断并继续传播 CancelledError。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            task_id (str) 业务任务标识，UTF-8 长度为 1 至 160 字节，同一任务重试时保留原标识。
            attempt_id (str) 本次尝试标识，UTF-8 长度为 1 至 160 字节，供精确取消和拒绝迟到结果。
            input_bytes (bytes) 按模型输入契约编码的 UTF-8 JSON 字节，长度不得超过单次输入上限。
            timeout_ms (int) 剩余总预算，单位毫秒，允许 1 至 86400000，传 0 立即报告超时。
            stages (CallStages | None) 仅限关键字，默认 None。传入后在实际经过的排队和执行阶段记录诊断。

        返回值
            bytes 已检查外层为对象的 UTF-8 JSON 预测结果，字段由模型输出契约决定。

        使用示例
            import json
            from tianshu_runtime.telemetry import CallStages

            # 在异步请求内，sup 已用 key 预热接收 n 并返回 score 的模型。
            tracking = CallStages("trace-17", "order-17", "try-1", enabled=True)
            raw = await sup.infer(key, "order-17", "try-1", b'{"n": 3}', 3000, stages=tracking)
            score = json.loads(raw)["score"]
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
            project = self.projects[key.project_id]
            if (not self.queue_wait or len(pool.queue) >= self.max_pool_queue or self.total_queued >= self.max_queue
                    or project.queued >= self.project_queue
                    or pool.queued_bytes + size > self.pool_queue_bytes or self.queued_bytes + size > self.max_queued_bytes
                    or project.queued_bytes + size > self.project_queue_bytes):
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
            if not pool.queue:
                self.waiting.setdefault(key.project_id, OrderedDict())[pool] = None
            pool.queue[task_id] = job
            pool.queued_bytes += size
            project.queued += 1
            project.queued_bytes += size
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
        """核对节点、项目、版本三层执行中字节配额，再从在线池中查找可立即分派的存活进程。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            size (int) 将要执行的输入字节数。

        返回值
            Slot | None 首个可用槽位，池未上线、进程忙或字节额度不足时为 None。

        使用示例
            # sup 持有 key 对应的池。在调度器内检查队首请求是否可以立即执行。
            pool = sup.pools[key]
            if pool.queue:
                next_job = next(iter(pool.queue.values()))
                slot = sup._available(pool, next_job.size)
        """
        if (pool.state != "ONLINE" or self.inflight_bytes + size > self.max_inflight or
                pool.inflight_bytes + size > self.pool_inflight or
                self.projects[pool.key.project_id].inflight_bytes + size > self.project_inflight):
            return None
        return next((s for s in pool.slots if s.state == "READY" and s.process.process.returncode is None), None)

    def _dequeue(self, pool, job):
        """按任务号从等待队列移除尝试，只有成功移除时才扣减配额。
        调用者应在同一调度步骤内完成分派或结束处理，避免留下未完成的活动请求。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            job (Attempt) 当前版本内已受理的请求尝试。

        返回值
            None 更新池及主管的排队字节和总请求数，不取消定时器或完成 Future。

        使用示例
            # 在主管内部的取消处理中，pool 属于 sup，job 是已定位的排队尝试。
            from tianshu_runtime.supervisor import RuntimeFailure

            sup._dequeue(pool, job)
            sup._finish(pool, job, error=RuntimeFailure("CANCELLED", "queue cancelled"))
        """
        if pool.queue.pop(job.task, None) is not None:
            project_id = pool.key.project_id
            if not pool.queue:
                versions = self.waiting[project_id]
                del versions[pool]
                if not versions:
                    del self.waiting[project_id]
            project = self.projects[project_id]
            project.queued -= 1
            project.queued_bytes -= job.size
            pool.queued_bytes -= job.size
            self.queued_bytes -= job.size
            self.total_queued -= 1

    def _assign(self, pool, slot, job):
        """将已受理的尝试交给空闲进程，结清排队配额并按原总期限重设计时。
        仅在当前事件循环内完成配额检查后调用，分派过程中不要让出控制权。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            slot (Slot) 由该池维护的单个进程位置。
            job (Attempt) 当前版本内已受理的请求尝试。

        返回值
            None 双向关联槽位和请求、计入执行中字节并唤醒维护任务。

        使用示例
            # 在 sup 的调度循环内，pool 队首的 job 已确认未过期，且已轮到本项目。
            slot = sup._available(pool, job.size)
            if slot is not None:
                sup._assign(pool, slot, job)
        """
        self._dequeue(pool, job)
        if job.stages:
            job.stages.add("WORKER_QUEUE", "SUCCESS", job.admitted, inputBytes=job.size,
                           generation=slot.process.generation)
        if job.timer:
            job.timer.cancel()
        job.timer = asyncio.get_running_loop().call_at(job.deadline, self._expired, pool.key, job.task, job.attempt)
        slot.state, slot.job, job.slot = "BUSY", job, slot
        pool.inflight_bytes += job.size
        self.projects[pool.key.project_id].inflight_bytes += job.size
        self.inflight_bytes += job.size
        slot.wake.set()

    def _dispatch(self):
        """同一版本按入队顺序处理，主管在项目间轮转。达到等待期限时先结算超时，
        一整轮都没有进展时返回，等待容量释放或新进程就绪。

        输入参数
            无

        返回值
            None 可能分派队首尝试、触发过期处理并更新队列计数。

        使用示例
            # 在当前事件循环中，sup 为负责这些请求的 Supervisor，已有槽位恢复就绪。
            if sup.total_queued:
                sup._dispatch()
        """
        if not self.waiting:
            return
        loop = asyncio.get_running_loop()
        while self.waiting:
            for project, versions in self.waiting.items():
                for pool in versions:
                    job = next(iter(pool.queue.values()))
                    if loop.time() >= job.timer.when():
                        self._expired(pool.key, job.task, job.attempt, dispatch=False)
                        break
                    slot = self._available(pool, job.size)
                    if slot:
                        self._assign(pool, slot, job)
                        if pool.queue:
                            versions.move_to_end(pool)
                        if versions:
                            self.waiting.move_to_end(project)
                        break
                else:
                    continue
                # 分派和过期均可能移除轮转项，重新从首个项目开始。
                break
            else:
                return

    def _finish(self, pool, job, *, data=None, error=None):
        """结算一次尝试并清理计时器、活动记录和输入正文，重复完成时直接返回。只有已分派任务进入近期去重表。
        执行中的字节仍归槽位持有，待完成实际通信或进程清理后由 _release 归还。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            job (Attempt) 当前版本内已受理的请求尝试。
            data (bytes | None) 仅限关键字，成功时传入输出 JSON 字节，默认 None。
            error (RuntimeFailure | None) 仅限关键字，失败时传入要交给等待方的异常，默认 None。传入异常时忽略 data。

        返回值
            None 用输出字节或异常完成 job.done，并按需记录阶段耗时。

        使用示例
            # 在 sup 的 _serve 中，pool 和 slot 是当前池和槽位，body 是已验证成功的响应字节。
            job = slot.job
            if job is not None and not job.done.done():
                sup._finish(pool, job, data=body)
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
        """中断尚在排队或已分派的尝试。已绑定进程时只取消私有通信并唤醒槽位，保留维护任务负责回收进程树。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            job (Attempt) 当前版本内已受理的请求尝试。
            error (RuntimeFailure) 要交给等待方的中断原因，如 CANCELLED 或 TIMEOUT。

        返回值
            None 结束等待结果，已分派的槽位进入 CANCELLING 并等待回收。

        使用示例
            from tianshu_runtime.supervisor import RuntimeFailure

            # 在 sup 的退池逻辑内，pool 和 job 是同一版本下仍在执行的请求。
            if not job.done.done():
                sup._interrupt(pool, job, RuntimeFailure("CANCELLED", "runtime is closing"))
        """
        self._finish(pool, job, error=error)
        if job.slot:
            job.slot.state = "CANCELLING"
            if job.slot.io:
                job.slot.io.cancel()
            job.slot.wake.set()

    def _expired(self, key, task, attempt, *, dispatch=True):
        """排队或执行定时器到期时按任务与尝试标识核对当前记录，提前唤醒会重新计时。
        耗尽总预算或执行超时报告 TIMEOUT，只有排队时限耗尽时报告 NOT_ACCEPTED。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            task (str) 该模型版本内的任务标识。
            attempt (str) 此次执行的尝试标识，必须与受理时记录的值一致。
            dispatch (bool) 排队过期后检查下一笔，已在调度循环内时传 False 避免递归。

        返回值
            None 忽略旧回调，或通过当前尝试的 Future 报告失败并发起中断。

        使用示例
            import asyncio

            # 在 sup 的调度器内，job 是 pool.queue 的队首，已持有排队定时器。
            if asyncio.get_running_loop().time() >= job.timer.when():
                sup._expired(pool.key, job.task, job.attempt)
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
            pool = self.pools[key]
            self._interrupt(pool, job, RuntimeFailure(kind, "model execution or queue budget expired"))
            if dispatch and job.slot is None and pool.queue:
                self._dispatch()

    def _cancel(self, key, task, attempt):
        """在当前事件循环中同步检查并取消对应尝试。调用协程收到取消信号时也使用此入口。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            task (str) 该模型版本内的任务标识。
            attempt (str) 此次执行的尝试标识，必须与受理时记录的值一致。

        返回值
            bool 尝试匹配且已触发取消时为 True，已完成或尝试编号不同则为 False。

        使用示例
            # sup 为当前主管，key、task 和 attempt 来自同一个要撤销的活动请求。
            interrupted = sup._cancel(key, task, attempt)
        """
        job = self.active.get((key, task))
        if job is None or job.attempt != attempt:
            return False
        pool = self.pools[key]
        self._interrupt(pool, job, RuntimeFailure("CANCELLED", "model attempt cancelled"))
        if job.slot is None and pool.queue:
            self._dispatch()
        return True

    async def cancel(self, key, task_id, attempt_id):
        """按模型、任务和尝试三项身份取消推理。命中时通知等待方，已经分派的进程由维护任务随后回收。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。
            task_id (str) 该模型版本内的任务标识。
            attempt_id (str) 此次执行的尝试标识，必须与受理时记录的值一致。

        返回值
            bool 是否匹配到活动尝试并发起取消，返回 True 时进程树仍可能在清理中。

        使用示例
            # 在取消 RPC 中，sup 和 key 必须对应原受理请求，使用同一 task_id 和 attempt_id。
            cancelled = await sup.cancel(key, "order-17", "try-1")
        """
        return self._cancel(key, task_id, attempt_id)

    def _release(self, pool, slot):
        """在本次通信正常结束或相关进程树已经回收后归还执行配额，避免超时任务在实际退出前让出字节预算。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            slot (Slot) 由该池维护的单个进程位置。

        返回值
            None 清理槽位与尝试的双向关联，扣减执行中字节并更新池的最近使用时间。

        使用示例
            # 在维护任务内，sup 管理 pool，slot 中的尝试已结束，相关进程已完成回收。
            sup._release(pool, slot)
            sup._dispatch()
        """
        if slot.job:
            pool.last_use = time.monotonic()
            pool.inflight_bytes -= slot.job.size
            self.projects[pool.key.project_id].inflight_bytes -= slot.job.size
            self.inflight_bytes -= slot.job.size
            slot.job.slot = None
            slot.job = None

    async def _exchange(self, slot, op, task, attempt, content, limit):
        """将一次进程通信登记到槽位，使超时或取消处理能够单独中断它。结束时清除通信引用，
        协议错误、连接故障及取消信号由上层处理。

        输入参数
            slot (Slot) 由该池维护的单个进程位置。
            op (str) 操作名，主管发送 prepare 或 infer。
            task (str) 推理任务标识，准备时传空串。
            attempt (str) 本次尝试标识，准备时传空串。
            content (bytes) 编码后的模型准备选项或推理输入。
            limit (int) 可接受的响应正文字节上限。

        返回值
            tuple[dict[str, object], bytes] 通过代次和任务身份检查的控制头与响应原始字节。

        使用示例
            from tianshu_runtime import wire

            # 在 sup 的 _serve 内，slot 已启动且尚未接收任何消息，pool 持有冻结准备选项。
            head, body = await sup._exchange(slot, "prepare", "", "", pool.options, wire.MAX_CONTROL)
            if head["kind"] == "SUCCESS":
                contract = wire.decode(body)
        """
        slot.io = asyncio.create_task(slot.process.exchange(op, task, attempt, content, limit))
        try:
            return await slot.io
        finally:
            slot.io = None

    async def _serve(self, pool, slot):
        """维护任务调用此方法启动一代 Worker，加载模型、核对各进程契约并串行处理分派的请求。
        若预热超时、契约不同或通信失败，异常继续传给 _maintain，由其完成清理。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            slot (Slot) 由该池维护的单个进程位置。

        返回值
            bool 正常退池时返回 True，允许执行关闭钩子。任务已过期或 Worker 要求退役时返回 False。

        使用示例
            # 仅在 sup 的 _maintain 内调用。pool 已登记，slot 由当前维护任务独占，外层 finally 负责回收。
            graceful = await sup._serve(pool, slot)
        """
        started = time.monotonic()
        slot.process = await WorkerProcess.start(pool.python, pool.root, pool.threads, pool.memory, gpu=pool.gpu)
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
        self._dispatch()
        while pool.state in ("ONLINE", "WARMING") or slot.job is not None:
            if slot.job is None:
                slot.wake.clear()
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
                valid = (await asyncio.to_thread(self._object_frame, body) if len(body) > INLINE_REPLY_LIMIT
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
            # 空闲时协程会一直挂起，及时放开正文以及 job.done 对同一大结果的引用。
            del body, job
            slot.state = "READY"
            self._dispatch()
        return True

    @staticmethod
    def _object_frame(body):
        """在交付成功结果前检查 JSON 最外层是否为对象。编码错误、深度或数量超限等情况会抛出 wire.InputError。
        大于 32 KiB 的结果由调用方转移到线程中检查。

        输入参数
            body (bytes) Worker 返回的 UTF-8 JSON 正文。

        返回值
            bool 外层为 JSON 对象时为 True，合法的数组或标量返回 False。

        使用示例
            from tianshu_runtime.supervisor import Supervisor

            assert Supervisor._object_frame(b'{"score": 6}')
            assert not Supervisor._object_frame(b'[6]')
        """
        # 严格 UTF-8 不会解码出孤立代理码。只有 JSON 的 \u 转义能引入代理码，
        # 此时沿用通用解码器；其余大帧无需再对每个键和值做正则扫描。
        if len(body) <= INLINE_REPLY_LIMIT or b"\\u" in body:
            return isinstance(wire.decode(body), dict)
        try:
            root = json.loads(body.decode("utf-8"), object_pairs_hook=wire._pairs)
        except wire.InputError:
            raise
        except (ValueError, RecursionError) as exc:
            raise wire.InputError("invalid JSON encoding") from exc
        pending = [(root, 0)]
        remaining = wire.MAX_ITEMS - 1
        while pending:
            item, depth = pending.pop()
            if isinstance(item, (list, dict)):
                if depth == wire.MAX_DEPTH and item:
                    raise wire.InputError("JSON nesting limit exceeded")
                remaining -= len(item)
                if remaining < 0:
                    raise wire.InputError("JSON element limit exceeded")
                # 仅容器和浮点数需要继续检查，避免为大数组内每个标量分配元组。
                children = item.values() if isinstance(item, dict) else item
                pending.extend((v, depth + 1) for v in children if type(v) in (list, dict, float))
            elif isinstance(item, float) and not math.isfinite(item):
                raise wire.InputError("non-finite JSON number")
        return isinstance(root, dict)

    async def _maintain(self, pool, slot):
        """持续维护一个槽位，串联进程启动、通信、故障回收和替换。首轮预热失败时整池退出，
        在线故障则按近期替换频率退避，三十秒内五次以上进入短暂熔断。已分派的请求不会自动重发。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            slot (Slot) 由该池维护的单个进程位置。

        返回值
            None 等待池退出后结束维护，清理进程树并将槽位标为 EXITED。

        使用示例
            import asyncio

            # 在 sup.prepare 分配槽位时启动一次，pool 已登记，slot 尚无维护任务。
            # 由主管在 drain 时等待该任务，不能为同一个 slot 重复启动。
            slot.manager = asyncio.create_task(sup._maintain(pool, slot))
            # 到管理端决定退池时，在独立的管理协程中执行。
            await sup.drain(pool.key)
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
        """在第一次等待前同步关闭受理并拒绝排队请求，避免空闲检查后又接入新任务。
        尚未完成的预热会收到错误。是否中断正在执行的请求由 force 决定。

        输入参数
            pool (Pool) 属于当前主管的目标版本进程池。
            problem (RuntimeFailure | None) 预热失败的原始原因，默认 None 时向仍在等待准备的调用方报告 UNAVAILABLE。
            force (bool) 是否中断已分派但尚未完成的尝试，默认 False。

        返回值
            None 将池置为 DRAINING，唤醒所有槽位。等待实际退出由 drain 完成。

        使用示例
            # 在主管回收逻辑内，sup 已确认 pool 应退出，允许已分派请求完成。
            sup._begin_drain(pool)
            await sup.drain(pool.key)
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
        """停止指定版本的新请求，拒绝尚未分派的任务，等已分派请求和维护任务结束后再移除池。
        如果该版本已经退出，重复调用直接返回。

        输入参数
            key (ModelKey) 目标版本的完整模型和环境身份。

        返回值
            None 回收指定版本的进程树，并在项目已无其他池时移除其调度位置。

        使用示例
            # 在管理协程中，sup 是主管，old_key 是已确认无需继续提供服务的旧版本。
            await sup.drain(old_key)
        """
        pool = self.pools.get(key)
        if pool is None:
            return
        self._begin_drain(pool)
        await asyncio.shield(asyncio.gather(*(s.manager for s in pool.slots)))
        if self.pools.get(key) is pool:
            self.pools.pop(key)
            if not self._project(key.project_id):
                del self.projects[key.project_id]

    async def drain_idle_drafts(self, draft_keys, referenced_keys, *, idle_ms=60_000):
        """从候选草稿中排除仍被引用或要求常驻的版本，只回收在线、无排队且全部槽位都空闲的池。
        检查通过后立即关闭受理，再一起等待退池。idle_ms 不是范围内整数时抛出 ValueError。

        输入参数
            draft_keys (Iterable[ModelKey]) 管理端确认可参与空闲清理的草稿版本。
            referenced_keys (Iterable[ModelKey]) 当前仍被引用、应保留的版本。
            idle_ms (int) 仅限关键字，最短空闲毫秒数，默认 60000，允许 0 至 86400000。

        返回值
            list[ModelKey] 本次选中并等候退出的版本标识，没有符合条件的池时为空列表。

        使用示例
            # 在清理协程内，sup 管理 draft 和 active 两个 ModelKey，active 仍被引用。
            removed = await sup.drain_idle_drafts({draft, active}, {active}, idle_ms=60_000)
            assert active not in removed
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
        """关闭当前主管，停止接受新的版本准备并强制取消未完成的执行。调用后不再用此实例创建进程池。

        输入参数
            无

        返回值
            None 等待各池的进程树与维护任务清理完毕，独立的事件日志由其所有者另行关闭。

        使用示例
            from tianshu_runtime.supervisor import Supervisor

            # 在异步服务的退出阶段调用。
            sup = Supervisor(max_workers=1)
            await sup.close()
            assert sup.closed and not sup.pools
        """
        self.closed = True
        for pool in self.pools.values():
            self._begin_drain(pool, force=True)
        await asyncio.gather(*(self.drain(key) for key in list(self.pools)))
