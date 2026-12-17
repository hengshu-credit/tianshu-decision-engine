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
    """由单调时钟起点 start（秒）计算到当前的耗时，返回非负整数毫秒，供事件与阶段摘要共用。"""
    return max(0, int((time.monotonic() - start) * 1000))


def correlation(value):
    """记录跟踪、任务或尝试标识前校验字符串 value。仅原样保留长度为 1 至 128 且字符合法的标识，其他值返回空串。"""
    return value if re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", value) else ""


class CallStages:
    """随单次推理在服务和主管之间传递，按实际经过的阶段记录用时。调用完成后可把摘要编码到 RPC 响应。"""
    def __init__(self, trace, task, attempt, *, enabled):
        """绑定并校验跟踪标识 trace、任务标识 task 和尝试标识 attempt。enabled 控制是否采集阶段，关闭时仍保留关联标识供失败事件使用。"""
        self.ids = {"traceId": correlation(trace), "taskId": correlation(task), "attemptId": correlation(attempt)}
        self.stages = []
        self.enabled = enabled

    def add(self, stage, outcome, since, **sizes):
        """记录 stage 的结果 outcome、从单调时钟起点 since（秒）算起的毫秒数和 sizes 中的载荷字节数或进程代次。
        未启用或已有 16 段时直接返回，避免诊断数据无限增长。
        """
        if self.enabled and len(self.stages) < 16:
            self.stages.append(dict(stage=stage, outcome=outcome, elapsedMs=elapsed(since), **sizes))

    def encode(self):
        """服务组装推理响应时调用，返回包含三个关联标识和有序阶段列表的紧凑 JSON 字节串。"""
        return json.dumps({**self.ids, "stages": self.stages}, separators=(",", ":")).encode("ascii")


class LifecycleJournal:
    """管理同一部署下有容量限制的生命周期事件。生产方调用 emit 异步入库，消费方按来源读取，持久化成功后再按事件 ID 确认。
    活动节点独占自己的事件流，节点退出后未确认的事件可由其他副本接管。
    """

    def __init__(self, root, local, *, capacity=4096):
        """root 保存部署共享的事件库，local 保存该节点在此部署中的身份。capacity 限制单个来源的条数，部署总量为其四倍。
        先建最多容纳 512 条的内存队列，首次读写时才取得节点租约。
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
        """在事件循环中提交模式 mode、阶段 stage、结果 outcome 和选定的统计字段 fields。入队异常只累计丢弃数，关闭期间忽略新事件。"""
        if self.closing:
            return
        try:
            self._enqueue(mode, stage, outcome, **fields)
        except Exception:
            self.dropped += 1

    def _enqueue(self, mode, stage, outcome, *, key=None, since=None, **fields):
        """为 mode、stage、outcome 生成带唯一 ID 和发生时间的事件。可从 key 补齐模型身份，按单调时钟起点 since（秒）计算用时。
        调用方只传必要计数与标识 fields。过滤异常标识后入队，队列满时淘汰最早的事件，按需启动后台写入。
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
        """按来源 node_id 返回尚未获取的文件锁。允许在不同线程获取与释放，供节点存活检查及关闭时使用。"""
        return FileLock(self.path.parent / (node_id + ".lease"), thread_local=False)

    def _registry(self):
        """返回部署范围的登记锁。打开或移除节点租约文件前持有此锁，避免不同进程锁住同名文件的不同实例。"""
        # Serializing opens and removals prevents two processes locking different inodes for the same origin.
        return FileLock(self.path.parent / "ownership.lock", timeout=1)

    @staticmethod
    def _abandoned(lease):
        """在登记锁内尝试立即获取 lease。仍被其他进程持有时返回 False，取得后释放并清理锁文件，返回 True 表示来源已可接管。"""
        try:
            lease.acquire(timeout=0)
        except LockTimeout:
            return False
        lease.release()
        # Windows filelock removes its lock on release; POSIX keeps it.
        Path(lease.lock_file).unlink(missing_ok=True)
        return True

    def _ensure_identity(self):
        """首次打开事件库时恢复或生成节点 ID 并持有租约。多个进程共用节点目录时，为后来的进程另分配 ID，避免交叉确认。"""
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
        """读写线程按需取得节点身份并打开共享 SQLite 事件库，初始化表与索引后返回连接。调用方负责关闭，初始化失败会先释放连接。"""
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
        """将 batch 中的事件按唯一 ID 去重写入一个事务，再按节点和部署上限依次清理旧事件，返回实际淘汰条数供丢弃统计使用。"""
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
        """后台任务每批取出至多 100 条，在线程中写入数据库。写入失败时将该批放回队首，统计溢出并延迟重试，关闭中遇错则结束。"""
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
        """读取和确认前检查来源 node_id。仅本节点或经租约检查已退出的节点返回 True，防止消费其他活动节点的事件。"""
        if node_id == self.node_id:
            return True
        # OS ownership releases on process death; no wall-clock lease or unsafe remote acknowledgment.
        with self._registry():
            return self._abandoned(self._lease(node_id))

    def read(self, limit):
        """按最早未确认事件选择一个可读来源，按入库顺序返回最多 limit 条事件、来源节点和本进程累计丢弃数。
        limit 限 1 至 100。读取不删除记录，消费方写入成功后调用 ack。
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
        """消费方传回读取批次的 node_id 与已落库的事件标识 ids，至多 100 项。仅删除该来源仍可接管的匹配行，
        返回 acknowledged 实际删除数，重复确认或来源正被其他节点占用时为零。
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
        """服务停止时禁止新事件入队，等待已有写入任务结束，再释放节点租约，允许其他副本继续投递已落盘的未确认事件。"""
        self.closing = True
        if self.writer:
            await self.writer
        if self.lease:
            # A later startup reaps the empty lease file under the registry lock.
            await asyncio.to_thread(self.lease.release)
