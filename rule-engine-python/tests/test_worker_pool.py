"""Exercise the actual worker interpreter, IPC, scheduler and process cleanup."""

import asyncio
import json
import os
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from pathlib import Path

from tianshu_runtime.supervisor import ModelKey, RuntimeFailure, Supervisor


def key(version="one", project="loan", env="env-1"):
    return ModelKey(project, "score", version, "code-" + version, env, "lock-" + env, "cpu")


class WorkerFixture:
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.sup = Supervisor(max_workers=4, max_pool_queue=2, max_queue_wait_ms=1500,
                              max_queued_bytes=8192, max_input_bytes=4096,
                              max_output_bytes=8192)
        self.addCleanup(self.temp.cleanup)
        self.addAsyncCleanup(self.sup.close)
        self.sequence = 0

    def write(self, name, source):
        path = self.root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(textwrap.dedent(source), encoding="utf8")

    async def prepare(self, identity=None, root=None, **config):
        config.setdefault("entrypoint", {"kind": "FUNCTION", "target": "algorithm:predict",
                                         "inputMode": "PAYLOAD"})
        return await self.sup.prepare(identity or key(), Path(sys.executable), root or self.root, config)

    async def infer(self, payload, *, identity=None, timeout=3000, task=None, attempt="1"):
        self.sequence += 1
        raw = payload if isinstance(payload, bytes) else json.dumps(payload).encode()
        response = await self.sup.infer(identity or key(), task or str(self.sequence), attempt, raw, timeout)
        return json.loads(response)

    async def until(self, condition, seconds=5):
        async with asyncio.timeout(seconds):
            while not condition():
                await asyncio.sleep(.01)

    async def expect_failure(self, kind, awaitable):
        with self.assertRaises(RuntimeFailure) as result:
            await awaitable
        self.assertEqual(result.exception.kind, kind, str(result.exception))


class WorkerPoolTest(WorkerFixture, unittest.IsolatedAsyncioTestCase):
    async def test_default_project_capacity_reclaims_superseded_candidates_and_preserves_inflight(self):
        self.write("algorithm.py", """
            import os, time
            def predict(data):
                time.sleep(data.get("delay", 0))
                return {"pid": os.getpid(), "value": data.get("value")}
        """)
        config = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"}}
        async def candidate(version):
            await self.sup.prepare(version, sys.executable, self.root, config, disposable=True)
        live = key("published")
        self.sup.set_required({live})
        await candidate(live)
        serving = asyncio.create_task(self.infer({"delay": .3, "value": 17}, identity=live))
        await self.until(lambda: self.sup.capacity()["busy"] == 1)
        stale = key("cas-loser")
        await candidate(stale)
        previous = stale
        for revision in range(4):
            current = key(f"draft-{revision}")
            await candidate(current)
            self.assertFalse(self.sup.is_ready(previous))
            self.assertTrue(self.sup.is_ready(live))
            self.assertLessEqual(self.sup.capacity()["workers"], 2)
            previous = current
        scored = await serving
        self.assertEqual(scored["value"], 17)
        self.assertEqual((await self.infer({}, identity=live))["pid"], scored["pid"])
        field_test = asyncio.create_task(self.infer({"delay": .25, "value": 22}, identity=previous))
        await self.until(lambda: self.sup.capacity()["busy"] == 1)
        await self.expect_failure("NOT_ACCEPTED", candidate(key("concurrent")))
        self.assertEqual((await field_test)["value"], 22)
        self.sup.set_required({live, previous})
        await self.expect_failure("NOT_ACCEPTED", candidate(key("fixed-protected")))
        self.sup.set_required({previous})
        await candidate(key("next-edit"))
        self.assertFalse(self.sup.is_ready(live))
        self.assertTrue(self.sup.is_ready(previous))

    async def test_child_interpreter_inherits_site_and_early_site_output_is_private(self):
        env = self.root / "test-venv"
        subprocess.run([sys.executable, "-m", "venv", "--without-pip", env], check=True)
        python = env / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
        site_dir = Path(subprocess.check_output([python, "-I", "-c",
                        "import sysconfig;print(sysconfig.get_path('purelib'))"], text=True).strip())
        (site_dir / "resident_dependency.py").write_text("VALUE = 13", encoding="utf-8")
        (site_dir / "boot-output.pth").write_text(
            "import sys; print('x' * 150000) if sys.argv[0].endswith('worker.py') else None\n", encoding="utf-8")
        self.write("algorithm.py", """
            import subprocess, sys
            from resident_dependency import VALUE
            def predict(data):
                cmd = [sys.executable, *subprocess._args_from_interpreter_flags(), "-c",
                       "from resident_dependency import VALUE; print(VALUE)"]
                return {"parent": VALUE, "child": int(subprocess.check_output(cmd)), "noSite": sys.flags.no_site}
        """)
        await self.sup.prepare(key(), python, self.root, {"entrypoint": {
            "kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"}})
        self.assertEqual(await self.infer({}), {"parent": 13, "child": 13, "noSite": 0})

    @unittest.skipUnless(os.name == "nt", "Windows path namespace regression")
    async def test_windows_long_environment_can_import_a_deep_dependency(self):
        env = self.root / ("environment-" + "e" * 82)
        await asyncio.to_thread(subprocess.run, [sys.executable, "-m", "venv", "--without-pip", env], check=True)
        python = env / "Scripts/python.exe"
        site = Path("\\\\?\\" + str(env / "Lib/site-packages"))
        package = site / ("native_extension_package_" + "a" * 42)
        package.mkdir()
        self.addCleanup(shutil.rmtree, package)
        (package / "__init__.py").write_text("", encoding="utf-8")
        dep = "extension_component_" + "b" * 51
        (package / (dep + ".py")).write_text("def compute(): return 19", encoding="utf-8")
        self.write("algorithm.py", f"from {package.name}.{dep} import compute\ndef predict(data): return {{'n': compute()}}")
        await self.sup.prepare(key(), python, self.root, {"entrypoint": {
            "kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"}})
        self.assertEqual(await self.infer({}), {"n": 19})

    async def test_factory_once_stdout_is_private_and_versions_have_independent_state(self):
        self.write("pkg/__init__.py", "")
        self.write("pkg/constants.py", "WEIGHT = 3")
        self.write("pkg/score.py", """
            import os
            from .constants import WEIGHT
            def create():
                with open("initializations", "a") as log:
                    log.write("x")
                class Model:
                    calls = 0
                    def apply(self, data):
                        os.write(1, b"user stdout including binary: " + bytes([0, 255]) * 100000)
                        self.calls += 1
                        return {"score": data["n"] * WEIGHT, "calls": self.calls}
                return Model()
        """)
        entry = {"kind": "FACTORY", "target": "pkg.score:create", "method": "apply", "inputMode": "PAYLOAD"}
        prepared, same = await asyncio.gather(self.prepare(entrypoint=entry), self.prepare(entrypoint=entry))
        self.assertEqual(prepared["contractDigest"], same["contractDigest"])
        self.assertEqual(await self.infer({"n": 10}), {"score": 30, "calls": 1})
        self.assertEqual(await self.infer({"n": 5}), {"score": 15, "calls": 2})
        v2 = key("two", env="env-2")
        await self.prepare(v2, entrypoint=entry)
        self.assertEqual(await self.infer({"n": 1}, identity=v2), {"score": 3, "calls": 1})
        self.assertEqual((self.root / "initializations").read_text(), "xx")
        self.assertNotIn("pkg.score", sys.modules)

    async def test_queue_cancel_timeout_crash_and_replacement(self):
        self.write("algorithm.py", """
            import os, time
            def predict(data):
                if data.get("crash"):
                    os._exit(17)
                if "block" in data:
                    with open("started", "w") as mark:
                        mark.write(str(os.getpid()))
                    time.sleep(data["block"])
                if "mark" in data:
                    with open(data["mark"], "w") as side_effect:
                        side_effect.write("executed")
                return {"pid": os.getpid()}
        """)
        await self.prepare()
        first = asyncio.create_task(self.infer({"block": 5, "mark": "late"}, task="first"))
        await self.until(lambda: (self.root / "started").is_file())
        original_pid = int((self.root / "started").read_text())
        queued = asyncio.create_task(self.infer({"mark": "expired"}, timeout=80, task="queued"))
        cancelled = asyncio.create_task(self.infer({"mark": "cancelled"}, task="cancelled"))
        await self.until(lambda: self.sup.capacity()["queued"] == 2)
        await self.expect_failure("NOT_ACCEPTED", self.infer({"mark": "overflow"}))
        self.assertTrue(await self.sup.cancel(key(), "cancelled", "1"))
        await self.expect_failure("CANCELLED", cancelled)
        await self.expect_failure("TIMEOUT", queued)
        self.assertFalse(await self.sup.cancel(key(), "first", "wrong-attempt"))
        self.assertTrue(await self.sup.cancel(key(), "first", "1"))
        await self.expect_failure("CANCELLED", first)
        await self.until(lambda: self.sup.capacity()["ready"] == 1)
        self.assertNotEqual((await self.infer({}))["pid"], original_pid)
        await self.expect_failure("UNAVAILABLE", self.infer({"crash": True}))
        await self.until(lambda: self.sup.capacity()["ready"] == 1)
        await self.expect_failure("TIMEOUT", self.infer({"block": 5, "mark": "timeout"}, timeout=75))
        await self.until(lambda: self.sup.capacity()["ready"] == 1)
        self.assertEqual(self.sup.capacity()["inflightBytes"], 0)
        self.assertEqual(self.sup.capacity()["queuedBytes"], 0)
        for name in ["late", "expired", "cancelled", "overflow", "timeout"]:
            self.assertFalse((self.root / name).exists(), name)

    async def test_accepted_attempt_is_never_dispatched_twice(self):
        self.write("algorithm.py", """
            def predict(data):
                with open("calls", "a") as log:
                    log.write("1")
                raise TypeError("customer information must not escape")
        """)
        await self.prepare()
        await self.expect_failure("MODEL_ERROR", self.infer({}, task="same"))
        await self.expect_failure("UNKNOWN_OUTCOME", self.infer({}, task="same"))
        self.assertEqual((self.root / "calls").read_text(), "1")

    async def test_drain_finishes_inflight_without_admitting_queued_or_new_work(self):
        self.write("algorithm.py", """
            import time
            def predict(data):
                with open("started", "w") as mark:
                    mark.write("1")
                time.sleep(.25)
                return {"done": True}
        """)
        await self.prepare()
        active = asyncio.create_task(self.infer({}))
        await self.until(lambda: (self.root / "started").is_file())
        queued = asyncio.create_task(self.infer({}))
        await self.until(lambda: self.sup.capacity()["queued"] == 1)
        draining = asyncio.create_task(self.sup.drain(key()))
        await self.expect_failure("NOT_ACCEPTED", queued)
        await self.expect_failure("UNAVAILABLE", self.infer({}))
        self.assertEqual(await active, {"done": True})
        await draining
        self.assertEqual(self.sup.capacity()["workers"], 0)

    async def test_warmup_compares_type_and_value_on_every_worker_before_ready(self):
        self.write("algorithm.py", """
            import os
            def predict(data):
                with open("warm-" + str(os.getpid()), "w") as log:
                    log.write("1")
                return {"score": 1}
        """)
        await self.expect_failure("MODEL_ERROR", self.prepare(warmupCases=[{"input": {}, "expected": {"score": True}}]))
        self.assertEqual(self.sup.capacity()["ready"], 0)
        await self.sup.drain(key())
        await self.prepare(workers=2, warmupCases=[{"input": {}, "expected": {"score": 1}}])
        self.assertEqual(len(list(self.root.glob("warm-*"))), 3)
        self.assertEqual(self.sup.capacity()["ready"], 2)

    async def test_warmup_accepts_equivalent_json_numbers_but_preserves_large_integers(self):
        self.write("algorithm.py", """
            def predict(data):
                return {"continuous": [0.0, 1.0], "identifier": 9007199254740993}
        """)
        await self.prepare(warmupCases=[{"input": {}, "expected": {"continuous": [0, 1], "identifier": 9007199254740993}}])
        self.assertTrue(self.sup.is_ready(key()))
        await self.sup.drain(key())
        await self.expect_failure("MODEL_ERROR", self.prepare(warmupCases=[{
            "input": {}, "expected": {"continuous": [0, 1], "identifier": 9007199254740992.0}}]))

    async def test_real_concurrent_requests_stay_on_reserved_workers(self):
        self.write("algorithm.py", """
            import os, time
            def predict(data):
                time.sleep(.08)
                return {"pid": os.getpid(), "n": data["n"]}
        """)
        await self.prepare(workers=2)
        jobs = [asyncio.create_task(self.infer({"n": n})) for n in range(4)]
        await self.until(lambda: self.sup.capacity()["busy"] == 2 and self.sup.capacity()["queued"] == 2)
        results = await asyncio.gather(*jobs)
        self.assertEqual({r["n"] for r in results}, {0, 1, 2, 3})
        self.assertEqual(len({r["pid"] for r in results}), 2)

    async def test_timed_out_worker_cannot_leave_child_running(self):
        self.write("algorithm.py", """
            import subprocess, sys, time
            def predict(data):
                if data:
                    subprocess.Popen([sys.executable, "-c",
                        "import time; time.sleep(.55); open('orphan', 'w').close()"])
                    open("spawned", "w").close()
                    time.sleep(5)
                return {"ok": True}
        """)
        await self.prepare()
        await self.expect_failure("TIMEOUT", self.infer({"hang": True}, timeout=200))
        self.assertTrue((self.root / "spawned").is_file())
        await self.until(lambda: self.sup.capacity()["ready"] == 1)
        await asyncio.sleep(.6)
        self.assertFalse((self.root / "orphan").exists())

    async def test_global_inflight_byte_budget_and_short_queue_backpressure(self):
        await self.sup.close()
        self.sup = Supervisor(max_workers=2, max_project_workers=1, max_inflight_bytes=160,
                              max_queued_bytes=140, max_pool_queued_bytes=140, max_queue_wait_ms=65)
        self.addAsyncCleanup(self.sup.close)
        self.write("algorithm.py", """
            import time
            def predict(data):
                time.sleep(data.get("pause", 0))
                return {"ok": True}
        """)
        other = key(project="other")
        await asyncio.gather(self.prepare(), self.prepare(other))
        first = asyncio.create_task(self.infer({"pad": "a" * 96, "pause": .25}))
        await self.until(lambda: self.sup.capacity()["busy"] == 1)
        waiting = asyncio.create_task(self.infer({"pad": "b" * 100}, identity=other))
        await self.until(lambda: self.sup.capacity()["queued"] == 1)
        await self.expect_failure("NOT_ACCEPTED", self.infer({"pad": "c" * 99}, identity=other))
        await self.expect_failure("NOT_ACCEPTED", waiting)
        self.assertEqual(await first, {"ok": True})
        self.assertEqual(await self.infer({}, identity=other), {"ok": True})
        await self.expect_failure("NOT_ACCEPTED", self.prepare(key("next")))

    async def test_startup_timeout_and_bounded_grace_for_hung_shutdown(self):
        self.write("algorithm.py", """
            import time
            from tianshu import shutdown
            def initialize():
                time.sleep(8)
            @shutdown
            def on_shutdown():
                time.sleep(8)
            def predict(data):
                return {"ok": True}
        """)
        await self.expect_failure("TIMEOUT", self.prepare(initialize="algorithm:initialize", startupTimeoutMs=200))
        self.assertFalse(self.sup.is_ready(key()))
        await self.prepare()
        async with asyncio.timeout(3):
            await self.sup.drain(key())
        self.assertEqual(self.sup.capacity()["workers"], 0)

    async def test_idle_draft_cleanup_preserves_declared_live_versions_and_active_work(self):
        self.write("algorithm.py", """
            import time
            def predict(data):
                time.sleep(data.get("delay", 0))
                return {"ok": True}
        """)
        live, unused, busy = key("active"), key("draft"), key("busy", project="other")
        await asyncio.gather(self.prepare(live), self.prepare(unused), self.prepare(busy))
        request = asyncio.create_task(self.infer({"delay": .15}, identity=busy))
        await self.until(lambda: self.sup.capacity()["busy"] == 1)
        dropped = await self.sup.drain_idle_drafts({live, unused, busy}, {live}, idle_ms=0)
        self.assertEqual(dropped, [unused])
        self.assertTrue(self.sup.is_ready(live))
        self.assertFalse(self.sup.is_ready(unused))
        self.assertEqual(await request, {"ok": True})
        self.assertEqual(await self.sup.drain_idle_drafts({busy}, set(), idle_ms=60000), [])
