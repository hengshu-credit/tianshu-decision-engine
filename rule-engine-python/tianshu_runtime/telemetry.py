"""Size-only runtime diagnostics. Model payloads, hooks, exception text and paths never enter the journal."""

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
    return max(0, int((time.monotonic() - start) * 1000))


def correlation(value):
    return value if re.fullmatch(r"[A-Za-z0-9._:-]{1,128}", value) else ""


class CallStages:
    def __init__(self, trace, task, attempt, *, enabled):
        self.ids = {"traceId": correlation(trace), "taskId": correlation(task), "attemptId": correlation(attempt)}
        self.stages = []
        self.enabled = enabled

    def add(self, stage, outcome, since, **sizes):
        if self.enabled and len(self.stages) < 16:
            self.stages.append(dict(stage=stage, outcome=outcome, elapsedMs=elapsed(since), **sizes))

    def encode(self):
        return json.dumps({**self.ids, "stages": self.stages}, separators=(",", ":")).encode("ascii")


class LifecycleJournal:
    """A bounded deployment journal. Live nodes read their own stream and may redeliver abandoned streams."""

    def __init__(self, root, local, *, capacity=4096):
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
        if self.closing:
            return
        try:
            self._enqueue(mode, stage, outcome, **fields)
        except Exception:
            self.dropped += 1

    def _enqueue(self, mode, stage, outcome, *, key=None, since=None, **fields):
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
        return FileLock(self.path.parent / (node_id + ".lease"), thread_local=False)

    def _registry(self):
        # Serializing opens and removals prevents two processes locking different inodes for the same origin.
        return FileLock(self.path.parent / "ownership.lock", timeout=1)

    @staticmethod
    def _abandoned(lease):
        try:
            lease.acquire(timeout=0)
        except LockTimeout:
            return False
        lease.release()
        # Windows filelock removes its lock on release; POSIX keeps it.
        Path(lease.lock_file).unlink(missing_ok=True)
        return True

    def _ensure_identity(self):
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
        if node_id == self.node_id:
            return True
        # OS ownership releases on process death; no wall-clock lease or unsafe remote acknowledgment.
        with self._registry():
            return self._abandoned(self._lease(node_id))

    def read(self, limit):
        if not 1 <= limit <= 100:
            raise ValueError("单批读取数量必须在 1 到 100 之间")
        with closing(self._connect()) as db:
            origins = db.execute("SELECT node FROM events GROUP BY node ORDER BY min(seq)")
            node_id = next((node for node, in origins if self._readable(node)), self.node_id)
            rows = db.execute("SELECT body FROM events WHERE node=? ORDER BY seq LIMIT ?", (node_id, limit))
            return {"nodeId": node_id, "events": [{**json.loads(body), "nodeId": node_id} for body, in rows],
                    "droppedSinceStart": self.dropped}

    def ack(self, node_id, ids):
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
        self.closing = True
        if self.writer:
            await self.writer
        if self.lease:
            # A later startup reaps the empty lease file under the registry lock.
            await asyncio.to_thread(self.lease.release)
