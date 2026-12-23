import asyncio
import json
import os
from pathlib import Path
import signal
import tempfile
import threading
import unittest
from unittest.mock import patch

from tianshu_runtime.telemetry import CallStages, LifecycleJournal
from tianshu_runtime.server import HSCREDIT_NAME, LIGHT_NAME, Service, serve
from tianshu_runtime.supervisor import Supervisor
from test_worker_pool import WorkerFixture, key


class LifecycleJournalTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)

    def journal(self, root, local, capacity=4096):
        journal = LifecycleJournal(self.base / root, self.base / local, capacity=capacity)
        self.addAsyncCleanup(journal.close)
        return journal

    async def test_grpc_server_start_and_orderly_stop_are_redelivered_with_original_node_identity(self):
        settings = dict(PYTHON_STATE_DIR=str(self.base / "state"), PYTHON_NODE_DIR=str(self.base / "node"),
                        PYTHON_EXCHANGE_DIR=str(self.base / "exchange"), PYTHON_MANAGEMENT_TOKEN="m" * 32,
                        PYTHON_EXECUTION_TOKEN="x" * 32, PYTHON_LISTEN="127.0.0.1:0", PYTHON_TLS_DIR="")
        loop = asyncio.get_running_loop()
        on_stop = loop.create_future()

        def watch_signal(sig, callback):
            if sig == signal.SIGTERM:
                on_stop.set_result(callback)

        with patch.dict(os.environ, settings), patch("tianshu_runtime.server.Environments") as environments, \
                patch.object(loop, "add_signal_handler", side_effect=watch_signal):
            # 已完成首次初始化的节点本次只产生启动和停机事件。
            environments.return_value.catalog.return_value = [
                {"name": LIGHT_NAME, "profile": "cpu", "requirements": []},
                {"name": HSCREDIT_NAME, "profile": "cpu", "requirements": ["hscredit[all]==1.0"]},
            ]
            running = asyncio.create_task(serve())
            try:
                stop = await asyncio.wait_for(on_stop, 5)
                stop()
            finally:
                await asyncio.wait_for(running, 5)
            environments.return_value.build.assert_not_called()
        reopened = self.journal("state", "recreated-node")
        batch = reopened.read(100)
        self.assertEqual([(r["stage"], r["mode"]) for r in batch["events"]],
                         [("RUNTIME_START", "RUNTIME"), ("RUNTIME_STOP", "RUNTIME")])
        self.assertTrue(all(r["nodeId"] == batch["nodeId"] and "projectId" not in r for r in batch["events"]))

    async def test_startup_error_is_persisted_without_error_message(self):
        settings = dict(PYTHON_STATE_DIR=str(self.base / "state"), PYTHON_NODE_DIR=str(self.base / "node"))
        with patch.dict(os.environ, settings), patch("tianshu_runtime.server.Environments",
                                                      side_effect=ValueError("sensitive startup message")):
            with self.assertRaisesRegex(ValueError, "sensitive startup message"):
                await serve()
        batch = self.journal("state", "next-node").read(1)
        row, = batch["events"]
        self.assertEqual((row["stage"], row["outcome"]), ("RUNTIME_START", "UNAVAILABLE"))
        self.assertNotIn("sensitive startup message", str(batch))

    async def test_shutdown_flushes_actual_outcome_of_already_claimed_build(self):
        entered, finish = threading.Event(), threading.Event()

        class Environment:
            def build(self, *_, **kwargs):
                entered.set()
                if not finish.wait(5):
                    raise TimeoutError
                return {"id": "a" * 64}

        state = self.base / "state"
        service = Service(state, self.base / "node", self.base / "exchange", Environment(), Supervisor(),
                          "m"*32, "x"*32)
        task_id = "f"*32
        record = service.jobs / (task_id + ".json")
        record.write_text(json.dumps(dict(jobId=task_id, state="PENDING", project="12", name="private",
                                          requirements=[], profile="custom")), "utf8")
        scheduler = asyncio.create_task(service.run_jobs())
        try:
            self.assertTrue(await asyncio.to_thread(entered.wait, 3))
            scheduler.cancel()
            await asyncio.gather(scheduler, return_exceptions=True)
            closing = asyncio.create_task(service.close())
            finish.set()
            await asyncio.wait_for(closing, 5)
        finally:
            finish.set()
            scheduler.cancel()
            await asyncio.gather(scheduler, return_exceptions=True)
        self.assertEqual(json.loads(record.read_text("utf8"))["state"], "READY")
        rows = self.journal("state", "next-node").read(100)["events"]
        self.assertEqual([e["stage"] for e in rows], ["ENVIRONMENT_BUILD", "RUNTIME_STOP"])
        self.assertEqual((rows[0]["outcome"], rows[0]["taskId"]), ("SUCCESS", task_id))

    async def test_active_nodes_are_isolated_and_new_anonymous_volume_can_redeliver_stopped_node(self):
        first = self.journal("deployment", "node1")
        second = self.journal("deployment", "node2")
        other = self.journal("other-deployment", "node1")
        for journal in (first, second, other):
            journal.emit("RUNTIME", "RUNTIME_START")
        await asyncio.gather(first.writer, second.writer, other.writer)
        a, b, c = [j.read(10) for j in (first, second, other)]
        self.assertEqual(len({batch["nodeId"] for batch in (a, b, c)}), 3)
        self.assertEqual([len(batch["events"]) for batch in (a, b, c)], [1, 1, 1])
        old_id = a["events"][0]["eventId"]
        self.assertEqual(second.ack(a["nodeId"], [old_id]), {"acknowledged": 0})
        self.assertEqual(other.ack(a["nodeId"], [old_id]), {"acknowledged": 0})
        self.assertEqual(first.ack(a["nodeId"], [b["events"][0]["eventId"]]), {"acknowledged": 0})
        await first.close()
        new = self.journal("deployment", "fresh-anonymous-volume")
        self.assertEqual(new.read(1), a)
        self.assertEqual(new.ack(a["nodeId"], [old_id]), {"acknowledged": 1})
        self.assertEqual(new.ack(a["nodeId"], [old_id]), {"acknowledged": 0})
        self.assertEqual(new.read(10)["events"], [])
        self.assertEqual(second.read(10), b)
        restarted = self.journal("deployment", "node1")
        self.assertEqual(restarted.read(10)["nodeId"], a["nodeId"])

    async def test_unacknowledged_spool_and_read_and_ack_batches_have_bounds(self):
        journal = self.journal("deployment", "node", capacity=3)
        for n in range(6):
            journal.emit("RUNTIME", "RUNTIME_START", inputBytes=n)
        await journal.writer
        batch = journal.read(2)
        self.assertEqual([e["inputBytes"] for e in batch["events"]], [3, 4])
        self.assertEqual(batch["droppedSinceStart"], 3)
        self.assertEqual(len(journal.read(3)["events"]), 3)
        for invalid in (0, 101):
            with self.assertRaises(ValueError):
                journal.read(invalid)
        with self.assertRaises(ValueError):
            journal.ack(batch["nodeId"], ["f" * 32] * 101)

    async def test_stalled_disk_writer_cannot_block_admission_and_memory_backlog_stays_bounded(self):
        journal = self.journal("deployment", "node")
        entered, resume = threading.Event(), threading.Event()
        persist = journal._persist

        def stalled(batch):
            entered.set()
            if not resume.wait(5):
                raise TimeoutError
            return persist(batch)

        journal._persist = stalled
        journal.emit("RUNTIME", "RUNTIME_START")
        try:
            self.assertTrue(await asyncio.to_thread(entered.wait, 2))
            for _ in range(520):
                journal.emit("RUNTIME", "RUNTIME_START")
            self.assertEqual(journal.dropped, 8)
            self.assertEqual(len(journal.pending), 512)
        finally:
            resume.set()
        await journal.writer
        self.assertEqual(len(journal.read(100)["events"]), 100)
        self.assertEqual(journal.dropped, 8)


class WorkerTelemetryTest(WorkerFixture, unittest.IsolatedAsyncioTestCase):
    async def test_failed_warmup_timeout_replacement_and_retry_after_storage_failure(self):
        journal = LifecycleJournal(self.root / "state", self.root / "node")
        self.addAsyncCleanup(journal.close)
        self.sup.journal = journal
        self.write("algorithm.py", """
            import time
            def predict(data):
                if data.get("slow"):
                    time.sleep(3)
                return {"score": 17}
        """)
        with patch.object(journal, "_persist", side_effect=OSError("unavailable")):
            await self.expect_failure("MODEL_ERROR", self.prepare(
                warmupCases=[{"input": {}, "expected": {"secret-field": "hidden-value"}}]))
            await self.prepare()
            self.assertEqual(await self.infer({}), {"score": 17})
            stages = CallStages("trace1", "task1", "attempt1", enabled=True)
            await self.expect_failure("TIMEOUT", self.sup.infer(
                key(), "task1", "attempt1", b'{"slow":true}', 100, stages=stages))
            await self.until(lambda: self.sup.is_ready(key()))
            self.assertEqual(await self.infer({}), {"score": 17})
        await asyncio.wait_for(journal.writer, 5)
        rows = journal.read(100)["events"]
        self.assertNotIn("hidden-value", str(rows))
        self.assertNotIn("secret-field", str(rows))
        self.assertTrue(any(e["stage"] == "MODEL_LOAD_WARMUP" and e["outcome"] == "MODEL_ERROR"
                            and e["warmupCases"] == 1 for e in rows))
        replaced, = [e for e in rows if e["stage"] == "WORKER_REPLACE"]
        self.assertEqual((replaced["outcome"], replaced["traceId"], replaced["taskId"], replaced["attemptId"]),
                         ("TIMEOUT", "trace1", "task1", "attempt1"))
        self.assertEqual([(s["stage"], s["outcome"]) for s in stages.stages],
                         [("WORKER_QUEUE", "SUCCESS"), ("WORKER_EXECUTE", "TIMEOUT")])
