"""验证真实进程的队首释放、跨版本配额及大报文通信。"""

import asyncio
import json
import unittest
import weakref

from test_worker_pool import WorkerFixture, key
from tianshu_runtime import wire
from tianshu_runtime.supervisor import Supervisor


class WorkerDispatchTest(WorkerFixture, unittest.IsolatedAsyncioTestCase):
    async def test_shared_capacity_rotates_projects_and_versions_and_keeps_version_fifo(self):
        self.write("algorithm.py", """
            from pathlib import Path
            import time

            def predict(row):
                with open("order", "a") as log:
                    log.write(str(row["id"]))
                if row["id"] == 0:
                    while not Path("release").exists():
                        time.sleep(.01)
                return row
        """)
        # 全节点只能同时执行一笔。同项目两个版本合计最多排三笔。
        size = len(wire.encode({"id": 0}))
        self.sup.max_inflight = size
        self.sup.project_queue_bytes = 3 * size
        gate, a1, a2, b = key(project="gate"), key(), key("next"), key(project="other")
        await asyncio.gather(*(self.prepare(k) for k in (gate, a1, a2, b)))
        tasks = []
        try:
            for n, identity in enumerate((gate, a1, a1, a2, b, b)):
                tasks.append(asyncio.create_task(self.infer(wire.encode({"id": n}), identity=identity)))
                await self.until(lambda: self.sup.inflight_bytes == size and self.sup.total_queued == n)
            await self.expect_failure("NOT_ACCEPTED", self.infer(wire.encode({"id": 6}), identity=a2))
        finally:
            (self.root / "release").touch()
            results = await asyncio.gather(*tasks)
        self.assertEqual(results, [{"id": i} for i in range(6)])
        self.assertEqual((self.root / "order").read_text(), "014352")
        self.assertEqual(self.sup.inflight_bytes, 0)
        self.assertEqual(self.sup.queued_bytes, 0)
        self.assertFalse(self.sup.waiting)
        await self.sup.drain(a1)
        self.assertEqual(await self.infer(b'{"id":7}', identity=a2), {"id": 7})
        await self.sup.drain(a2)
        self.assertNotIn(a2.project_id, self.sup.projects)

    async def test_blocked_head_release_dispatches_next_without_waiting_for_busy_worker(self):
        self.write("algorithm.py", """
            from pathlib import Path
            import time

            def predict(row):
                if row.get("hold"):
                    while not Path("release").exists():
                        time.sleep(.01)
                return {"id": row["id"]}
        """)
        self.sup.project_inflight = 160
        other = key("second")
        await asyncio.gather(self.prepare(), self.prepare(other))
        holder = asyncio.create_task(self.infer({"id": 1, "hold": True, "pad": "a" * 70}))
        try:
            await self.until(lambda: self.sup.capacity()["busy"] == 1)
            for action in ("cancel", "expire"):
                head = asyncio.create_task(self.infer({"id": 2, "pad": "b" * 80}, identity=other,
                                                      timeout=120 if action == "expire" else 2000, task=action))
                tail = asyncio.create_task(self.infer({"id": 3}, identity=other, timeout=900))
                await self.until(lambda: self.sup.total_queued == 2)
                if action == "cancel":
                    self.assertTrue(await self.sup.cancel(other, action, "1"))
                await self.expect_failure("CANCELLED" if action == "cancel" else "TIMEOUT", head)
                queued_after_release = self.sup.total_queued
                self.assertEqual(await tail, {"id": 3})
                self.assertEqual(queued_after_release, 0, "不应依赖空闲 Worker 的定时轮询")
                self.assertFalse(holder.done())
                self.assertEqual(self.sup.queued_bytes, 0)
        finally:
            (self.root / "release").touch()
            self.assertEqual(await holder, {"id": 1})
        self.assertEqual(self.sup.inflight_bytes, 0)

    async def test_large_and_small_replies_keep_exact_boundaries_on_reused_workers(self):
        self.write("algorithm.py", "def predict(row): return row")
        self.sup.max_input = self.sup.max_output = 1 << 20
        self.sup.max_queued_bytes = self.sup.pool_queue_bytes = self.sup.project_queue_bytes = 2 << 20
        await self.prepare(workers=2)
        cases = [{"data": "信" * n, "id": 2**60 + i} for i, n in enumerate((270000, 0, 190000, 1))]
        bodies = [wire.encode(case) for case in cases]
        for order in (bodies, bodies[::-1]):
            results = await asyncio.gather(*(self.infer(body) for body in order))
            self.assertEqual(results, [json.loads(body) for body in order])
        self.assertEqual(self.sup.capacity()["pools"][0]["replacements"], 0)
        self.assertEqual(self.sup.queued_bytes, 0)
        self.assertEqual(self.sup.inflight_bytes, 0)

    async def test_idle_worker_releases_completed_attempt_with_large_result(self):
        self.write("algorithm.py", "def predict(row): return {'text': 'x' * 500000}")
        self.sup.max_output = 1 << 20
        await self.prepare()
        request = asyncio.create_task(self.infer({}, task="large"))
        await asyncio.sleep(0)
        attempt = weakref.ref(self.sup.active[key(), "large"])
        self.assertEqual(len((await request)["text"]), 500000)
        await asyncio.sleep(0)
        self.assertIsNone(attempt(), "空闲槽位不能通过已完成的 Future 持有上次返回的大报文")


class ReplyValidationTest(unittest.TestCase):
    def test_large_object_preserves_wire_limits_and_number_and_unicode_checks(self):
        prefix = b'{"padding":"' + b'x' * 40000 + b'", "data":'
        for value in (b'{"a":1,"a":2}', b'{"x":NaN}', b'[Infinity]', b'[-1e999]',
                      b'"\\ud800"', b'{"\\udc00":1}', b'"\xff"', b'[' * wire.MAX_DEPTH + b'0' + b']' * wire.MAX_DEPTH,
                      b'[0' + b',0' * (wire.MAX_ITEMS - 3) + b']', b'{} trailing'):
            with self.subTest(value=value[:20]), self.assertRaises(wire.InputError):
                Supervisor._object_frame(prefix + value + b'}')
        for value in (b'"\\ud83d\\ude00"', b'{"id":9007199254740993,"ratio":1.2e-20}',
                      b'[' * (wire.MAX_DEPTH - 1) + b'0' + b']' * (wire.MAX_DEPTH - 1),
                      b'[0' + b',0' * (wire.MAX_ITEMS - 4) + b']'):
            self.assertTrue(Supervisor._object_frame(prefix + value + b'}'))
        self.assertFalse(Supervisor._object_frame(b'["' + b'x' * 40000 + b'"]'))
