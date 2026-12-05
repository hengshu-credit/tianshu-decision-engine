"""真实 loopback gRPC、uv 环境和 CPython 进程。包扫描另由部署联调覆盖。"""
import asyncio
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
import uuid

import grpc

from tianshu_runtime.artifacts import ArtifactStore, encoded, hashed
from tianshu_runtime.environments import Environments
from tianshu_runtime.protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc
from tianshu_runtime.server import Service
from tianshu_runtime.supervisor import Supervisor


class RuntimeRpcTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.source = b"""from packaging import __version__
from typing import TypedDict
class Output(TypedDict):
    count: int
    dependency: str
def compute(value: int) -> Output:
    return {"count": value + 1, "dependency": __version__}
"""

    async def deployment(self, name, version):
        state = self.root / name
        envs = Environments(state / "environments", "3.12.12")
        env = await asyncio.to_thread(envs.build, "41", "risk", ["packaging==" + version])
        sup = Supervisor(max_workers=4)
        self.addAsyncCleanup(sup.close)
        store = ArtifactStore(state / "node", state / "exchange", lambda _: None)
        store.inbox.mkdir()
        sha = hashed(self.source)
        (store.inbox / sha).write_bytes(self.source)
        admin, data = uuid.uuid4().hex, uuid.uuid4().hex
        service = Service(state, state / "node", state / "exchange", envs, sup, admin, data, store)
        self.addAsyncCleanup(service.preview.close)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(service, server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        self.addAsyncCleanup(server.stop, 0)
        channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.addAsyncCleanup(channel.close)
        stub = rpc.PythonRuntimeStub(channel)
        metadata = (("authorization", "Bearer " + admin),)
        config = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:compute", "inputMode": "PARAMETERS"},
                  "warmupCases": [{"input": {"value": 0}, "expected": {"count": 1, "dependency": version}}]}
        prepare = pb.PrepareRequest(project_id="41", model_id="5", environment_version_id=env["id"],
            filename="algorithm.py", package_digest=sha, config_json=encoded(config))
        key = (await stub.Prepare(prepare, metadata=metadata, timeout=20)).model
        return stub, key, metadata, (("authorization", "Bearer " + data),)

    async def test_concurrent_deployments_identical_ids_keep_dependencies_credentials_and_results_isolated(self):
        a, b = await asyncio.gather(self.deployment("a", "24.2"), self.deployment("b", "25.0"))
        self.assertEqual((a[1].project_id, a[1].model_id), (b[1].project_id, b[1].model_id))
        self.assertNotEqual(a[1].execution_digest, b[1].execution_digest)

        async def infer(stub, key, token, value):
            req = pb.InferRequest(model=key, task_id=uuid.uuid4().hex, attempt_id="1", remaining_ms=2000,
                                  input_json=encoded({"value": value}))
            result = await stub.Infer(req, metadata=token, timeout=2)
            self.assertEqual((result.task_id, result.attempt_id, result.model), (req.task_id, "1", key))
            return result

        for n in range(25):
            results = await asyncio.gather(infer(a[0], a[1], a[3], n), infer(b[0], b[1], b[3], n))
            for response, version in zip(results, ("24.2", "25.0")):
                self.assertEqual(response.outcome, "SUCCESS")
                self.assertEqual(json.loads(response.output_json), {"count": n + 1, "dependency": version})
        with self.assertRaises(grpc.aio.AioRpcError) as denied:
            await infer(b[0], a[1], a[3], 1)
        self.assertEqual(denied.exception.code(), grpc.StatusCode.PERMISSION_DENIED)
        wrong = await infer(b[0], a[1], b[3], 1)
        self.assertNotEqual(wrong.outcome, "SUCCESS")
        self.assertFalse(wrong.output_json)
        with self.assertRaises(grpc.aio.AioRpcError):
            await a[0].Drain(a[1], metadata=a[3])
        await a[0].Drain(a[1], metadata=a[2])
        self.assertNotEqual((await infer(a[0], a[1], a[3], 1)).outcome, "SUCCESS")
        self.assertFalse(json.loads((await a[0].GetCapacity(a[1], metadata=a[2])).json)["ready"])
        ready = await a[0].EnsureReady(a[1], metadata=a[2], timeout=20)
        self.assertTrue(json.loads(ready.json)["ready"])
        self.assertEqual(json.loads((await infer(a[0], a[1], a[3], 1)).output_json)["dependency"], "24.2")
        retire = pb.RetireDraftRequest(project_id="41", withdrawn=[a[1]], min_idle_ms=0)
        with self.assertRaises(grpc.aio.AioRpcError):
            await a[0].RetireDrafts(retire, metadata=a[3])
        with self.assertRaises(grpc.aio.AioRpcError):
            await a[0].RetireDrafts(pb.RetireDraftRequest(project_id="42", withdrawn=[a[1]]), metadata=a[2])
        first = json.loads((await a[0].RetireDrafts(retire, metadata=a[2])).json)
        self.assertEqual(first["versions"][a[1].execution_digest], "RETIRED")
        again = json.loads((await a[0].RetireDrafts(retire, metadata=a[2])).json)
        self.assertEqual(again["versions"][a[1].execution_digest], "COLD")
        self.assertNotEqual((await infer(a[0], a[1], a[3], 1)).outcome, "SUCCESS")
        self.assertFalse(json.loads((await a[0].GetCapacity(a[1], metadata=a[2])).json)["ready"])
        restored = await a[0].EnsureReady(a[1], metadata=a[2])
        self.assertTrue(json.loads(restored.json)["ready"])
        self.assertEqual(json.loads((await infer(a[0], a[1], a[3], 4)).output_json), {"count": 5, "dependency": "24.2"})

    async def test_draft_cas_loser_remains_reclaimable_and_restart_loads_only_online_bindings(self):
        # Only the package environment and antivirus are fixtures. gRPC, worker processes, CAS and disk recovery are real.
        class LocalEnvironment:
            def resolve(self, project, version):
                assert (project, version) == ("7", "4" * 64)
                return {"envDigest": "5" * 64, "baseProfileDigest": "6" * 64}, Path(sys.executable)

        admin, data = uuid.uuid4().hex, uuid.uuid4().hex
        control = (("authorization", "Bearer " + admin),)
        execute = (("authorization", "Bearer " + data),)
        def service(local):
            store = ArtifactStore(self.root / local / "artifacts", self.root / "exchange", lambda _: None)
            store.inbox.mkdir(exist_ok=True)
            sup = Supervisor(max_workers=4)
            self.addAsyncCleanup(sup.close)
            result = Service(self.root, self.root / local, self.root / "exchange", LocalEnvironment(), sup, admin, data, store)
            self.addAsyncCleanup(result.preview.close)
            return result

        svc = service("first")
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc, server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        self.addAsyncCleanup(server.stop, 0)
        channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.addAsyncCleanup(channel.close)
        stub = rpc.PythonRuntimeStub(channel)
        async def prepare(n):
            content = f"def run(payload): return {{'value': {n}}}".encode()
            sha = hashed(content)
            (svc.store.inbox / sha).write_bytes(content)
            config = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:run", "inputMode": "PAYLOAD"},
                      "warmupCases": [{"input": {}, "expected": {"value": n}}]}
            req = pb.PrepareRequest(project_id="7", model_id="8", environment_version_id="4"*64,
                                    filename="algorithm.py", package_digest=sha, config_json=encoded(config))
            return (await stub.Prepare(req, metadata=control, timeout=10)).model

        online = await prepare(1)
        await stub.SyncResidency(pb.Residency(as_of_micros=100, models=[online]), metadata=control)
        db = sqlite3.connect(":memory:")
        self.addCleanup(db.close)
        db.execute("CREATE TABLE draft(revision TEXT NOT NULL)")
        db.execute("INSERT INTO draft VALUES ('base')")
        winner = await prepare(2)
        self.assertEqual(db.execute("UPDATE draft SET revision=? WHERE revision='base'", (winner.execution_digest,)).rowcount, 1)
        loser = await prepare(3)
        self.assertEqual(db.execute("UPDATE draft SET revision=? WHERE revision='base'", (loser.execution_digest,)).rowcount, 0)
        self.assertEqual(db.execute("SELECT revision FROM draft").fetchone(), (winner.execution_digest,))
        await stub.EnsurePreview(winner, metadata=control)
        self.assertTrue(json.loads((await stub.GetCapacity(winner, metadata=control)).json)["previewReady"])
        self.assertFalse(json.loads((await stub.GetCapacity(loser, metadata=control)).json)["previewReady"])
        for n in range(4, 7):
            await prepare(n)
            self.assertFalse(json.loads((await stub.GetCapacity(loser, metadata=control)).json)["ready"])
            result = await stub.Infer(pb.InferRequest(model=online, task_id=uuid.uuid4().hex, attempt_id="1",
                                     remaining_ms=1000, input_json=b"{}"), metadata=execute)
            self.assertEqual((result.outcome, json.loads(result.output_json)), ("SUCCESS", {"value": 1}))
        # An older Java replica cannot overwrite a newer desired set on the shared volume.
        await stub.SyncResidency(pb.Residency(as_of_micros=99), metadata=control)
        second = service("restarted")
        self.assertEqual(second.supervisor.capacity()["missing"], 1)
        await second.recover_required()
        state = second.supervisor.capacity()
        self.assertEqual((state["required"], state["missing"], state["workers"]), (1, 0, 1))
        self.assertEqual(state["pools"][0]["model"]["execution_digest"], online.execution_digest)

    async def test_preview_owns_separate_worker_state_queue_and_residency_for_the_same_key(self):
        class TestEnv:
            def resolve(self, project, env):
                return {"envDigest": "e"*64, "baseProfileDigest": "b"*64}, Path(sys.executable)
        state = self.root / "isolation"
        store = ArtifactStore(state / "node", state / "exchange", lambda _: None)
        store.inbox.mkdir()
        svc = Service(state, state/"node", state/"exchange", TestEnv(), Supervisor(max_workers=4),
                      "m"*32, "x"*32, store)
        self.addAsyncCleanup(svc.supervisor.close)
        self.addAsyncCleanup(svc.preview.close)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc,server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        self.addAsyncCleanup(server.stop, 0)
        channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.addAsyncCleanup(channel.close)
        stub = rpc.PythonRuntimeStub(channel)
        admin, data = (("authorization","Bearer "+"m"*32),), (("authorization","Bearer "+"x"*32),)
        code = b"import os, time\nn=0\ndef run(p):\n global n\n if not p: return {'warm':True}\n time.sleep(p.get('delay',0))\n n+=1\n return {'n':n,'pid':os.getpid()}\n"
        async def prepare(source):
            sha = hashed(source)
            (store.inbox/sha).write_bytes(source)
            return (await stub.Prepare(pb.PrepareRequest(project_id="1",model_id="2",environment_version_id="c"*64,
                    filename="algo.py",package_digest=sha,config_json=encoded({"entrypoint":{"kind":"FUNCTION","target":"algo:run",
                    "inputMode":"PAYLOAD"},"warmupCases":[{"input":{},"expected":{"warm":True}}]})),metadata=admin)).model
        def task(key, delay=0):
            return pb.InferRequest(model=key,task_id=uuid.uuid4().hex,attempt_id="a",remaining_ms=5000,
                                   input_json=encoded({"business":True,"delay":delay}))
        key = await prepare(code)
        await stub.EnsureReady(key,metadata=admin)
        await stub.SyncResidency(pb.Residency(as_of_micros=1,models=[key]),metadata=admin)
        first = json.loads((await stub.Infer(task(key),metadata=data)).output_json)
        await stub.EnsurePreview(key,metadata=admin)
        long_preview = stub.InferPreview(task(key,2),metadata=admin)
        async with asyncio.timeout(3):
            while not json.loads((await stub.GetCapacity(pb.ModelKey(),metadata=admin)).json)["preview"]["busy"]:
                await asyncio.sleep(.01)
        self.assertEqual((await stub.InferPreview(task(key),metadata=admin)).outcome,"NOT_ACCEPTED")
        live = json.loads((await stub.Infer(task(key),metadata=data)).output_json)
        self.assertEqual((live["n"],live["pid"]),(2,first["pid"]))
        next_key = await prepare(code+b"# next release")
        await stub.EnsureReady(next_key,metadata=admin)
        result = json.loads((await long_preview).output_json)
        self.assertEqual(result["n"],1)
        self.assertNotEqual(result["pid"],live["pid"])
        self.assertEqual(svc.supervisor.capacity()["workers"],2)
        await stub.EnsurePreview(next_key,metadata=admin)
        self.assertFalse(json.loads((await stub.GetCapacity(key,metadata=admin)).json)["previewReady"])
        await stub.EnsurePreview(key,metadata=admin)
        after_rewarm = json.loads((await stub.InferPreview(task(key),metadata=admin)).output_json)
        self.assertEqual(after_rewarm["n"],1)
        last = json.loads((await stub.Infer(task(key),metadata=data)).output_json)
        self.assertEqual((last["n"],last["pid"]),(3,first["pid"]))
        cancelled_request = task(key, 3)
        cancelled = stub.InferPreview(cancelled_request, metadata=admin)
        async with asyncio.timeout(3):
            while not json.loads((await stub.GetCapacity(pb.ModelKey(), metadata=admin)).json)["preview"]["busy"]:
                await asyncio.sleep(.01)
        await stub.CancelPreview(pb.Task(model=key, task_id=cancelled_request.task_id, attempt_id="a"), metadata=admin)
        self.assertEqual((await cancelled).outcome, "CANCELLED")
        after_cancel = json.loads((await stub.Infer(task(key), metadata=data)).output_json)
        self.assertEqual((after_cancel["n"],after_cancel["pid"]),(4,first["pid"]))
        with self.assertRaises(grpc.aio.AioRpcError) as denied:
            await stub.InferPreview(task(key),metadata=data)
        self.assertEqual(denied.exception.code(),grpc.StatusCode.PERMISSION_DENIED)
