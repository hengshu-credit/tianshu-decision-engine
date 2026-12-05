import unittest

from test_worker_pool import WorkerFixture, key


class WorkerResourceTest(WorkerFixture, unittest.IsolatedAsyncioTestCase):
    async def test_multithreaded_lazy_first_access_loads_exactly_once(self):
        self.write("algorithm.py", """
            from concurrent.futures import ThreadPoolExecutor
            import time
            from tianshu import resource
            @resource(preload=False)
            def table():
                with open("loads", "a") as log:
                    log.write("x")
                time.sleep(.05)
                return {"weight": 7}
            def predict(data):
                with ThreadPoolExecutor(max_workers=4) as clients:
                    values = [clients.submit(table) for _ in range(8)]
                    actual = [v.result() for v in values]
                return {"allSame": all(v is actual[0] for v in actual), "weight": actual[0]["weight"]}
        """)
        await self.prepare()
        for _ in range(2):
            self.assertEqual(await self.infer({}), {"allSame": True, "weight": 7})
        self.assertEqual((self.root / "loads").read_text(), "x")

    async def test_resource_cycle_blocks_preparation_and_lazy_failure_retires_worker(self):
        self.write("algorithm.py", """
            from tianshu import resource
            @resource
            def first(): return second()
            @resource
            def second(): return first()
            def predict(data): return {}
        """)
        await self.expect_failure("MODEL_ERROR", self.prepare())
        self.assertFalse(self.sup.is_ready(key()))
        self.write("algorithm.py", """
            import os
            from tianshu import resource
            @resource(preload=False)
            def broken(): raise ValueError("bad model resource")
            def predict(data):
                if data.get("load"): broken()
                return {"pid": os.getpid()}
        """)
        await self.prepare()
        old = await self.infer({})
        await self.expect_failure("MODEL_ERROR", self.infer({"load": True}))
        await self.until(lambda: self.sup.is_ready(key()))
        self.assertNotEqual(await self.infer({}), old)
