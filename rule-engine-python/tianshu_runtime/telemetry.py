"""汇总预测阶段和生命周期事件。仅记录关联标识、状态、耗时和计数，模型输入输出、异常原文及路径留在日志之外。"""

import asyncio
from collections import deque
from contextlib import closing
import hashlib
import json
import logging
from pathlib import Path
import re
import sqlite3
import threading
import time
import uuid

from filelock import FileLock, Timeout as LockTimeout


def elapsed(start):
    """由单调时钟计算本次阶段耗时，截去不足一毫秒的部分并避免返回负数。

    输入参数
        start (float) 同一进程中调用 time.monotonic() 得到的开始时刻，单位为秒。

    返回值
        int 从开始时刻到当前的非负整数毫秒数。

    使用示例
        import time
        from tianshu_runtime.telemetry import elapsed

        start = time.monotonic()
        assert elapsed(start) >= 0
    """
    return max(0, int((time.monotonic() - start) * 1000))


def correlation(value):
    """校验用于串联追踪、任务和尝试的短标识，仅保留 ASCII 字母、数字、点、下划线、冒号和连字符。
    本函数接收字符串，传入其他类型可能引发 TypeError。

    输入参数
        value (str) 原始关联标识，允许 1 至 128 个字符。

    返回值
        str 合法时原样返回，空串、超长或含其他字符时返回空串。

    使用示例
        from tianshu_runtime.telemetry import correlation

        assert correlation("order:12-a_1") == "order:12-a_1"
        assert correlation("order number") == ""
    """
    return value if re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", value) else ""


class CallStages:
    """收集单次推理从接收、排队、执行到完成的阶段摘要。服务和主管共享同一实例，
    最多保留十六段，调用结束后可编码为 RPC 响应字段。

    输入参数
        trace (str) 本次请求的追踪号，格式无效时归为空串。
        task (str) 推理任务标识，格式无效时归为空串。
        attempt (str) 本次尝试的标识，格式无效时归为空串。
        enabled (bool) 仅限关键字，是否记录阶段明细，关闭时仍保留三个关联标识。

    返回值
        CallStages 含已检查的 ids 映射和按实际发生顺序追加的 stages 列表的实例。

    使用示例
        import json
        import time
        from tianshu_runtime.telemetry import CallStages

        stages = CallStages("trace-5", "order-5", "try-1", enabled=True)
        start = time.monotonic()
        stages.add("INFER_RECEIVE", "SUCCESS", start, inputBytes=128)
        assert json.loads(stages.encode())["stages"][0]["inputBytes"] == 128
    """
    def __init__(self, trace, task, attempt, *, enabled):
        """初始化一笔请求的诊断信息，先检查关联标识再创建空的阶段列表。每次推理应单独构造。

        输入参数
            trace (str) 本次请求的追踪号，格式无效时归为空串。
            task (str) 推理任务标识，格式无效时归为空串。
            attempt (str) 本次尝试的标识，格式无效时归为空串。
            enabled (bool) 仅限关键字，是否记录阶段明细，关闭时仍保留三个关联标识。

        返回值
            None 将校验后的关联标识、采集开关和空列表写入实例。

        使用示例
            from tianshu_runtime.telemetry import CallStages

            stages = CallStages("trace-5", "order-5", "try-1", enabled=False)
            assert stages.ids["attemptId"] == "try-1" and not stages.stages
        """
        self.ids = {"traceId": correlation(trace), "taskId": correlation(task), "attemptId": correlation(attempt)}
        self.stages = []
        self.enabled = enabled

    def add(self, stage, outcome, since, **sizes):
        """按调用顺序登记阶段、执行结果和毫秒耗时，未开启追踪或已有十六条时跳过。
        额外字段只应包含可公开的计数与标识，避免传入原始请求及结果。

        输入参数
            stage (str) 当前经历的阶段，例如 WORKER_EXECUTE。
            outcome (str) 该阶段的执行结果，例如 SUCCESS 或 TIMEOUT。
            since (float) 以 time.monotonic() 记录的阶段开始时刻，单位为秒。
            **sizes (int | str) 可选的 inputBytes、outputBytes 字节数及 generation 进程代次等具名字段。

        返回值
            None 仅在允许采集时向本次请求的 stages 列表追加一条记录。

        使用示例
            import time
            from tianshu_runtime.telemetry import CallStages

            stages = CallStages("trace-2", "t-2", "a-1", enabled=True)
            began = time.monotonic()
            stages.add("WORKER_QUEUE", "NOT_ACCEPTED", began, inputBytes=256)
            assert stages.stages[0]["outcome"] == "NOT_ACCEPTED"
        """
        if self.enabled and len(self.stages) < 16:
            self.stages.append(dict(stage=stage, outcome=outcome, elapsedMs=elapsed(since), **sizes))

    def encode(self):
        """组装推理响应时将当前关联信息和阶段明细编码为紧凑 JSON，不清空已收集的记录。

        输入参数
            无

        返回值
            bytes ASCII 编码的 JSON，包含 traceId、taskId、attemptId 和有序的 stages 数组。

        使用示例
            import json
            from tianshu_runtime.telemetry import CallStages

            stages = CallStages("trace-9", "t-9", "a-1", enabled=False)
            data = json.loads(stages.encode())
            assert data["taskId"] == "t-9" and data["stages"] == []
        """
        return json.dumps({**self.ids, "stages": self.stages}, separators=(",", ":")).encode("ascii")


class LifecycleJournal:
    """管理有界的运行时生命周期日志。生产者在事件循环中调用 emit，后台分批写入 SQLite。
    每个活动节点独占自己的事件流，其他副本可在该节点退出后接管未确认的事件。
    消费方应先将事件可靠保存，再调用 ack 删除对应记录。

    输入参数
        root (Path) 部署共享状态根目录，事件库位于其 lifecycle 子目录。
        local (Path) 当前节点的本地状态根目录，按部署路径摘要隔离节点身份。
        capacity (int) 仅限关键字，每个来源最多保留的事件条数，默认 4096，整个部署上限为该值的四倍。

    返回值
        LifecycleJournal 持有待写队列和节点租约的日志实例，首次访问存储时才打开事件库。

    使用示例
        import asyncio
        import tempfile
        from pathlib import Path
        from tianshu_runtime.telemetry import LifecycleJournal

        # 在异步函数中使用隔离的临时目录，演示一条事件入库与读取。
        with tempfile.TemporaryDirectory() as directory:
            base = Path(directory)
            journal = LifecycleJournal(base / "shared", base / "node", capacity=10)
            try:
                journal.emit("RUNTIME", "RUNTIME_START")
                await journal.writer
                batch = await asyncio.to_thread(journal.read, 10)
                assert batch["events"][0]["stage"] == "RUNTIME_START"
            finally:
                await journal.close()
    """

    def __init__(self, root, local, *, capacity=4096):
        """根据共享状态目录定位部署，并为当前节点建立身份文件路径。初始化只分配最多 512 项的内存队列及计数，
        首次读写时才取得文件租约。

        输入参数
            root (Path) 部署共享状态根目录，事件库位于其 lifecycle 子目录。
            local (Path) 当前节点的本地状态根目录，按部署路径摘要隔离节点身份。
            capacity (int) 仅限关键字，每个来源最多保留的事件条数，默认 4096，整个部署上限为该值的四倍。

        返回值
            None 设置事件库路径、节点身份路径、队列容量与丢弃计数，尚未启动磁盘写入。

        使用示例
            import tempfile
            from pathlib import Path
            from tianshu_runtime.telemetry import LifecycleJournal

            with tempfile.TemporaryDirectory() as directory:
                base = Path(directory)
                journal = LifecycleJournal(base / "shared", base / "node")
                assert journal.node_id is None and journal.pending.maxlen == 512
        """
        namespace = hashlib.sha256(str(root.resolve()).encode()).hexdigest()
        self.path = root / "lifecycle" / "events.sqlite3"
        self.identity = local / "lifecycle" / namespace / "identity"
        self.node_id = None
        self.lease = None
        self.init_lock = threading.Lock()
        self.capacity = capacity
        self.pending = deque(maxlen=512)
        self.writer = None
        self.closing = False
        self.dropped = 0
        self.last_warning = float("-inf")

    def emit(self, mode, stage, outcome="SUCCESS", **fields):
        """在事件循环中提交一条诊断事件，自动启动后台持久化。关闭期间忽略新事件，入队异常累计到 dropped。
        字段由调用方选择，禁止写入模型载荷、路径、令牌或异常正文。

        输入参数
            mode (str) 记录来源模式，例如 RUNTIME、ONLINE 或 PREVIEW。
            stage (str) 生命周期阶段名，例如 RUNTIME_START 或 WORKER_REPLACE。
            outcome (str) 此阶段的结果标识，默认 SUCCESS。
            **fields (ModelKey | float | str | int) 可选的模型身份 key、单调时钟起点 since 及安全的计数或关联标识。

        返回值
            None 仅将事件加入内存队列，返回时数据可能尚未写入 SQLite。

        使用示例
            import time

            # 在异步运行时中，journal 为当前节点已初始化且尚未关闭的 LifecycleJournal。
            started = time.monotonic()
            journal.emit("RUNTIME", "ENVIRONMENT_BUILD", "SUCCESS", since=started, requirementCount=3)
        """
        if self.closing:
            return
        try:
            self._enqueue(mode, stage, outcome, **fields)
        except Exception:
            self.dropped += 1

    def _enqueue(self, mode, stage, outcome, *, key=None, since=None, **fields):
        """生成事件 ID 和发生时间，检查模型与任务标识并追加到待写队列。队列已满时淘汰最早项并累计丢弃数。
        本方法会按需创建写入任务，应从运行中的事件循环调用，普通生产者使用 emit。

        输入参数
            mode (str) 记录来源模式，例如 RUNTIME、ONLINE 或 PREVIEW。
            stage (str) 生命周期阶段名，例如 RUNTIME_START 或 WORKER_REPLACE。
            outcome (str) 当前处理结果，例如 SUCCESS 或 UNAVAILABLE。
            key (ModelKey | None) 仅限关键字，按需补充项目、模型与冻结环境身份，默认 None。
            since (float | None) 仅限关键字，阶段开始时的单调时钟秒数，默认 None 表示耗时记零。
            **fields (str | int) 选定的任务标识、进程代次或统计计数，空串被过滤，调用方须排除业务数据。

        返回值
            None 添加一条待写事件，必要时启动唯一的后台写入任务。

        使用示例
            # 在异步日志采集器内部，journal 为本进程仍可接收事件的日志实例。
            journal._enqueue("RUNTIME", "RUNTIME_START", "SUCCESS")
        """
        # Only callers' explicitly selected counters, generated IDs and status codes are passed here.
        row = dict(eventId=uuid.uuid4().hex, occurredAtMs=time.time_ns() // 1_000_000, mode=mode,
                   stage=stage, outcome=outcome, elapsedMs=elapsed(since) if since is not None else 0)
        row.update((name, value) for name, value in fields.items() if value != "")
        if key is not None:
            row.update(projectId=key.project_id, modelId=key.model_id, executionVersion=key.execution_version,
                       executionDigest=key.execution_digest, environmentVersionId=key.environment_version_id)
        # A rejected control RPC can carry invalid identity fields. Retain its result without copying free text.
        for name in ("projectId", "modelId"):
            if name in row and not (isinstance(row[name], str) and re.fullmatch(r"0|[1-9][0-9]{0,18}", row[name])
                                    and int(row[name]) <= 2**63 - 1):
                del row[name]
        for name in ("executionVersion", "executionDigest", "environmentVersionId"):
            if name in row and not (isinstance(row[name], str) and re.fullmatch("[0-9a-f]{64}", row[name])):
                del row[name]
        for name in ("traceId", "taskId", "attemptId"):
            if name in row and not (isinstance(row[name], str) and correlation(row[name])):
                del row[name]
        if len(self.pending) == self.pending.maxlen:
            self.dropped += 1
        self.pending.append(row)
        if self.writer is None or self.writer.done():
            self.writer = asyncio.create_task(self._write())

    def _lease(self, node_id):
        """为指定来源创建尚未获取的文件锁。节点身份可能由一个线程初始化，再由另一个线程释放，
        因此该租约不使用线程局部的持锁状态。

        输入参数
            node_id (str) 受信的来源节点标识，由 32 个小写十六进制字符构成。

        返回值
            filelock.FileLock 对应该节点的租约对象，构造时不会抢占该租约。

        使用示例
            # journal 已持有本节点的有效身份，只构造锁对象以核对路径。
            lease = journal._lease(journal.node_id)
            assert not lease.is_locked
        """
        return FileLock(self.path.parent / (node_id + ".lease"), thread_local=False)

    def _registry(self):
        """创建部署级的租约登记锁。在打开或移除节点租约文件前持有它，避免同名文件重建后不同进程锁住不同对象。
        进入锁上下文时最多等待一秒，超时抛出 filelock.Timeout。

        输入参数
            无

        返回值
            filelock.FileLock 供同步工作线程通过 with 获取和释放的登记锁。

        使用示例
            # 在存储线程中，journal 的生命周期目录已经创建。
            with journal._registry():
                has_identity = journal.identity.is_file()
        """
        # Serializing opens and removals prevents two processes locking different inodes for the same origin.
        return FileLock(self.path.parent / "ownership.lock", timeout=1)

    @staticmethod
    def _abandoned(lease):
        """持有部署登记锁时尝试立即获取一个独立租约对象。取得后释放并清理锁文件，
        不应将当前实例正在持有的租约本身传入。操作系统文件错误向调用方传播。

        输入参数
            lease (filelock.FileLock) 用 _lease 为待检查来源另外创建的文件锁对象。

        返回值
            bool 锁空闲且完成清理时为 True，存在活动持有者时为 False。

        使用示例
            # 在测试专用的 journal 目录检查一个已退出节点，空闲租约文件会被删除。
            import uuid

            candidate = uuid.uuid4().hex
            with journal._registry():
                free = journal._abandoned(journal._lease(candidate))
        """
        try:
            lease.acquire(timeout=0)
        except LockTimeout:
            return False
        lease.release()
        # Windows filelock removes its lock on release; POSIX keeps it.
        Path(lease.lock_file).unlink(missing_ok=True)
        return True

    def _ensure_identity(self):
        """首次访问存储时从本地身份文件恢复或生成节点 ID，并为当前进程取得独占租约。
        同目录的其他活动进程会促使本次申请改用独立身份。身份文件损坏时抛出 ValueError。

        输入参数
            无

        返回值
            None 在实例上设置 node_id 和 lease，重复调用沿用已取得的身份。

        使用示例
            import asyncio

            # 在异步入口中，journal 是新创建的测试实例，使用的两个目录均可写。
            journal.path.parent.mkdir(parents=True, exist_ok=True)
            await asyncio.to_thread(journal._ensure_identity)
            assert journal.lease.is_locked
            await journal.close()
        """
        with self.init_lock:
            if self.node_id:
                return
            self.identity.parent.mkdir(parents=True, exist_ok=True)
            with self._registry():
                if self.identity.exists():
                    node_id = self.identity.read_text("ascii")
                    if not re.fullmatch("[0-9a-f]{32}", node_id):
                        raise ValueError("invalid journal identity")
                else:
                    node_id = uuid.uuid4().hex
                    pending = self.identity.with_suffix(".tmp")
                    pending.write_text(node_id, "ascii")
                    pending.replace(self.identity)
                for previous in self.path.parent.glob("*.lease"):
                    self._abandoned(self._lease(previous.stem))
                lease = self._lease(node_id)
                try:
                    lease.acquire(timeout=0)
                except LockTimeout:
                    # Concurrent processes given the same node directory still own separate event streams.
                    node_id = uuid.uuid4().hex
                    lease = self._lease(node_id)
                    lease.acquire(timeout=0)
                self.lease, self.node_id = lease, node_id

    def _connect(self):
        """取得节点租约并打开共享 SQLite 日志库，首次使用时创建事件表和按节点顺序查询的索引。
        应在同步工作线程调用，连接初始化失败时自动关闭并传播异常。

        输入参数
            无

        返回值
            sqlite3.Connection 归当前线程使用的数据库连接，调用方须关闭，节点租约由 journal.close 释放。

        使用示例
            from contextlib import closing

            # 在同步存储线程中，journal 由服务持有，停服时由服务负责关闭。
            with closing(journal._connect()) as db:
                count = db.execute("SELECT COUNT(*) FROM events").fetchone()[0]
        """
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self._ensure_identity()
        db = sqlite3.connect(self.path, timeout=1)
        try:
            db.execute("CREATE TABLE IF NOT EXISTS events "
                       "(seq INTEGER PRIMARY KEY, node TEXT NOT NULL, event_id TEXT UNIQUE NOT NULL, body TEXT NOT NULL)")
            db.execute("CREATE INDEX IF NOT EXISTS idx_events_node_seq ON events(node,seq)")
            return db
        except Exception:
            db.close()
            raise

    def _persist(self, batch):
        """在同一数据库事务中按 eventId 幂等插入记录，再按来源和整个部署的容量上限清理最早事件。
        写入异常会向后台任务传播，由它决定如何重试。

        输入参数
            batch (Sequence[dict[str, object]]) 当前节点的一批可序列化事件，每项须含全局唯一的 eventId。

        返回值
            int 因超过容量而实际删除的历史事件数，不包含重复提交而忽略的记录。

        使用示例
            import asyncio
            import time
            import uuid

            # 在临时测试日志实例 journal 中单独验证存储，不与正在运行的写入任务并发调用。
            row = dict(eventId=uuid.uuid4().hex, occurredAtMs=time.time_ns() // 1_000_000,
                       mode="RUNTIME", stage="RUNTIME_START", outcome="SUCCESS", elapsedMs=0)
            evicted = await asyncio.to_thread(journal._persist, [row])
            await journal.close()
        """
        with closing(self._connect()) as db, db:
            db.executemany("INSERT OR IGNORE INTO events(node,event_id,body) VALUES (?,?,?)",
                           [(self.node_id, row["eventId"], json.dumps(row, separators=(",", ":"))) for row in batch])
            removed = db.execute("DELETE FROM events WHERE node=? AND seq <= "
                                 "(SELECT seq FROM events WHERE node=? ORDER BY seq DESC LIMIT 1 OFFSET ?)",
                                 (self.node_id, self.node_id, self.capacity)).rowcount
            removed += db.execute("DELETE FROM events WHERE seq <= "
                                  "(SELECT seq FROM events ORDER BY seq DESC LIMIT 1 OFFSET ?)",
                                  (4 * self.capacity,)).rowcount
            return removed

    async def _write(self):
        """作为单一后台任务逐批处理队列，每批最多一百条，SQLite 操作交给线程执行。
        失败时把旧批次放回队首，统计溢出并在一秒后重试，关闭中遇到存储错误则结束本次写入。

        输入参数
            无

        返回值
            None 成功时排空内存队列，增加容量淘汰或失败重排造成的 dropped 数量。

        使用示例
            # 异步测试中，journal 尚未启用 emit，且没有其他写入任务。
            import time
            import uuid

            journal.pending.append(dict(eventId=uuid.uuid4().hex, occurredAtMs=time.time_ns() // 1_000_000,
                                        mode="RUNTIME", stage="RUNTIME_START", outcome="SUCCESS", elapsedMs=0))
            await journal._write()
            await journal.close()
        """
        while self.pending:
            batch = [self.pending.popleft() for _ in range(min(100, len(self.pending)))]
            try:
                evicted = await asyncio.to_thread(self._persist, batch)
                self.dropped += evicted
            except Exception as exc:
                # Diagnostics storage can be offline while inference continues. Prefer the oldest buffered batch.
                self.dropped += max(0, len(self.pending) + len(batch) - self.pending.maxlen)
                self.pending.extendleft(reversed(batch))
                if time.monotonic() - self.last_warning > 60:
                    await asyncio.to_thread(logging.warning, "Python Runtime 生命周期事件暂未写入 (%s)", type(exc).__name__)
                    self.last_warning = time.monotonic()
                if self.closing:
                    return
                await asyncio.sleep(1)

    def _readable(self, node_id):
        """消费或确认前核实事件流归属。当前节点可直接读取，其他来源需在登记锁内确认其已释放租约。
        仅用于来自数据库或已验证的节点标识。

        输入参数
            node_id (str) 来源节点的 32 位小写十六进制 ID。

        返回值
            bool 当前节点或可以接管的已退出来源返回 True，另一个活动节点返回 False。

        使用示例
            # 在同步读取流程中，journal 已取得节点身份。
            assert journal._readable(journal.node_id)
        """
        if node_id == self.node_id:
            return True
        # OS ownership releases on process death; no wall-clock lease or unsafe remote acknowledgment.
        with self._registry():
            return self._abandoned(self._lease(node_id))

    def read(self, limit):
        """从最早有未确认事件的可读来源选择一个节点，按写入顺序取一批记录。读取不会删除事件，
        越界的 limit 会触发 ValueError。异步服务应通过工作线程执行本次数据库读取。

        输入参数
            limit (int) 本次最多读取的事件条数，范围 1 至 100，含两端。

        返回值
            dict[str, object] nodeId 为来源节点，events 为附带 nodeId 的事件列表，droppedSinceStart 为当前进程累计丢弃数。

        使用示例
            import asyncio

            # 在消费协程中，journal 为已初始化的生命周期日志。
            batch = await asyncio.to_thread(journal.read, 25)
            for event in batch["events"]:
                assert event["nodeId"] == batch["nodeId"]
        """
        if not 1 <= limit <= 100:
            raise ValueError("单批读取数量必须在 1 到 100 之间")
        with closing(self._connect()) as db:
            origins = db.execute("SELECT node FROM events GROUP BY node ORDER BY min(seq)")
            node_id = next((node for node, in origins if self._readable(node)), self.node_id)
            rows = db.execute("SELECT body FROM events WHERE node=? ORDER BY seq LIMIT ?", (node_id, limit))
            return {"nodeId": node_id, "events": [{**json.loads(body), "nodeId": node_id} for body, in rows],
                    "droppedSinceStart": self.dropped}

    def ack(self, node_id, ids):
        """只在下游已持久化后确认本批对应事件。按来源和事件 ID 精确删除，重复确认或来源仍被其他进程独占时不会删除。
        节点、事件标识格式不合法或一次超过一百条时抛出 ValueError。

        输入参数
            node_id (str) read 返回的 nodeId，必须为 32 位小写十六进制文本。
            ids (Sequence[str]) 下游已确认的 32 位小写十六进制事件标识，最多一百个。

        返回值
            dict[str, int] acknowledged 给出本次实际删除的条数，可为零。

        使用示例
            import asyncio

            # journal 为当前日志，batch 是 read 返回的单一来源批次。
            # stored_ids 仅包含下游已持久化的事件 ID，未成功的事件保留待重投。
            ids = [event["eventId"] for event in batch["events"] if event["eventId"] in stored_ids]
            receipt = await asyncio.to_thread(journal.ack, batch["nodeId"], ids)
            assert receipt["acknowledged"] <= len(ids)
        """
        if not re.fullmatch("[0-9a-f]{32}", node_id) or len(ids) > 100 or any(
                not re.fullmatch("[0-9a-f]{32}", event_id) for event_id in ids):
            raise ValueError("无效的节点或事件 ID")
        with closing(self._connect()) as db, db:
            if not db.execute("SELECT 1 FROM events WHERE node=? LIMIT 1", (node_id,)).fetchone() or not self._readable(node_id):
                return {"acknowledged": 0}
            removed = db.executemany("DELETE FROM events WHERE event_id=? AND node=?",
                                     [(event_id, node_id) for event_id in ids])
            return {"acknowledged": removed.rowcount}

    async def close(self):
        """服务停机时先阻止新事件入队，等待已有后台写入任务结束后释放节点租约。
        未被确认的已落盘事件可交给其他副本继续投递，存储故障时关闭不会无限重试。

        输入参数
            无

        返回值
            None 设置关闭标志并按需释放租约，保留尚未确认的数据库记录。

        使用示例
            import tempfile
            from pathlib import Path
            from tianshu_runtime.telemetry import LifecycleJournal

            # 在异步函数中，临时目录只用于本例。
            with tempfile.TemporaryDirectory() as directory:
                root = Path(directory)
                journal = LifecycleJournal(root / "state", root / "node")
                try:
                    journal.emit("RUNTIME", "RUNTIME_STOP")
                finally:
                    await journal.close()
        """
        self.closing = True
        if self.writer:
            await self.writer
        if self.lease:
            # A later startup reaps the empty lease file under the registry lock.
            await asyncio.to_thread(self.lease.release)
