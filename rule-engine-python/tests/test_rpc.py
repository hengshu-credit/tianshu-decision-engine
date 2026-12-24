"""真实 loopback gRPC、uv 环境和 CPython 进程。包扫描另由部署联调覆盖。"""
import asyncio
import json
from pathlib import Path
import sqlite3
import sys
import tempfile
import unittest
from unittest.mock import patch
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
        store = ArtifactStore(state / "node", state / "exchange", lambda _: None)
        store.inbox.mkdir()
        sha = hashed(self.source)
        (store.inbox / sha).write_bytes(self.source)
        admin, data = uuid.uuid4().hex, uuid.uuid4().hex
        service = Service(state, state / "node", state / "exchange", envs, sup, admin, data, store)
        self.addAsyncCleanup(service.close)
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

    async def test_management_events_follow_terminal_build_inspect_and_prepare_results(self):
        state = self.root / "admin"
        envs = Environments(state / "env", "3.12.12")
        store = ArtifactStore(state / "node", state / "exchange", lambda _: None)
        store.inbox.mkdir()
        svc = Service(state, state / "node", state / "exchange", envs, Supervisor(), "m"*32, "x"*32, store)
        self.addAsyncCleanup(svc.close)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc, server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        self.addAsyncCleanup(server.stop, 0)
        channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.addAsyncCleanup(channel.close)
        stub = rpc.PythonRuntimeStub(channel)
        admin = (("authorization", "Bearer " + "m"*32),)

        async def events():
            if svc.journal.writer:
                await svc.journal.writer
            response = await stub.ReadLifecycleEvents(pb.LifecycleReadRequest(limit=100), metadata=admin)
            return json.loads(response.json)["events"]

        async def build():
            req = pb.BuildRequest(project_id="8", name="private-build-name")
            job = json.loads((await stub.BuildEnvironment(req, metadata=admin)).json)
            self.assertEqual(job["state"], "PENDING")
            self.assertFalse(any(e.get("taskId") == job["jobId"] for e in await events()))
            operation = pb.OperationRequest(project_id="8", job_id=job["jobId"])
            running = asyncio.create_task(svc.run_job())
            try:
                while not running.done():
                    snapshot = json.loads((await stub.GetOperation(operation, metadata=admin, timeout=5)).json)
                    self.assertIn(snapshot["state"], {"PENDING", "RUNNING", "READY", "FAILED"})
                    await asyncio.wait({running}, timeout=.025)
            finally:
                await running
            terminal = json.loads((await stub.GetOperation(operation, metadata=admin)).json)
            matching = [e for e in await events() if e.get("taskId") == job["jobId"]]
            self.assertEqual(len(matching), 1)
            return terminal, matching[0]

        ready, ok = await build()
        self.assertEqual(ready["state"], "READY")
        self.assertEqual((ok["stage"], ok["outcome"], ok["projectId"], ok["environmentVersionId"], ok["requirementCount"]),
                         ("ENVIRONMENT_BUILD", "SUCCESS", "8", ready["environment"]["id"], 0))
        with patch.object(envs, "build", side_effect=ValueError("private-build-exception")):
            failed, bad = await build()
        self.assertEqual((failed["state"], bad["stage"], bad["outcome"]), ("FAILED", "ENVIRONMENT_BUILD", "FAILED"))
        self.assertNotIn("environmentVersionId", bad)

        source = b"def private_candidate(payload): return payload"
        digest = hashed(source)
        (store.inbox / digest).write_bytes(source)
        inspect = pb.InspectRequest(project_id="8", filename="private_file.py", package_digest=digest)
        response = await stub.Inspect(inspect, metadata=admin)
        self.assertEqual(len(json.loads(response.json)["candidates"]), 1)
        inspect.package_digest = "invalid-private-digest"
        with self.assertRaises(grpc.aio.AioRpcError) as inspect_failure:
            await stub.Inspect(inspect, metadata=admin)
        self.assertEqual(inspect_failure.exception.code(), grpc.StatusCode.FAILED_PRECONDITION)
        req = pb.PrepareRequest(project_id="8", model_id="9", environment_version_id="private-environment",
                                config_json=b"private-invalid-config")
        with self.assertRaises(grpc.aio.AioRpcError) as prep_failure:
            await stub.Prepare(req, metadata=admin)
        self.assertEqual(prep_failure.exception.code(), grpc.StatusCode.FAILED_PRECONDITION)
        with self.assertRaises(grpc.aio.AioRpcError) as denied:
            await stub.Prepare(req, metadata=(("authorization", "Bearer " + "x"*32),))
        self.assertEqual(denied.exception.code(), grpc.StatusCode.PERMISSION_DENIED)
        rows = await events()
        self.assertEqual([(r["stage"], r["outcome"]) for r in rows[2:]], [
            ("MODEL_INSPECT", "SUCCESS"), ("MODEL_INSPECT", "INVALID_INPUT"), ("MODEL_PREPARE", "INVALID_INPUT")])
        self.assertEqual((rows[2]["candidateCount"], rows[2]["outputBytes"]), (1, response.ByteSize()))
        self.assertEqual((rows[-1]["projectId"], rows[-1]["modelId"], rows[-1]["inputBytes"]), ("8", "9", len(req.config_json)))
        self.assertNotIn("private", json.dumps(rows))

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
            result = Service(self.root, self.root / local, self.root / "exchange", LocalEnvironment(), sup, admin, data, store)
            self.addAsyncCleanup(result.close)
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

    async def test_two_versions_in_one_project_can_preview_at_the_same_time(self):
        class TestEnv:
            def resolve(self, project, env):
                return {"envDigest": "e"*64, "baseProfileDigest": "b"*64}, Path(sys.executable)
        state = self.root / "two-pages"
        store = ArtifactStore(state / "node", state / "exchange", lambda _: None)
        store.inbox.mkdir()
        with patch.dict("os.environ", {"PYTHON_RUNTIME_PREVIEW_WORKERS": "2"}):
            svc = Service(state, state/"node", state/"exchange", TestEnv(), Supervisor(max_workers=4),
                          "m"*32, "x"*32, store)
        self.addAsyncCleanup(svc.close)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc, server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        self.addAsyncCleanup(server.stop, 0)
        channel = grpc.aio.insecure_channel(f"127.0.0.1:{port}")
        self.addAsyncCleanup(channel.close)
        stub = rpc.PythonRuntimeStub(channel)
        admin = (("authorization", "Bearer " + "m"*32),)
        keys = []
        for value in [31, 42]:
            source = f"import time\ndef run(p):\n if p: time.sleep(1)\n return {{'result':{value}}}\n".encode()
            sha = hashed(source)
            (store.inbox / sha).write_bytes(source)
            reply = await stub.Prepare(pb.PrepareRequest(
                project_id="1", model_id="2", environment_version_id="c"*64, filename="algo.py", package_digest=sha,
                config_json=encoded({"entrypoint":{"kind":"FUNCTION","target":"algo:run","inputMode":"PAYLOAD"},
                                     "warmupCases":[{"input":{},"expected":{"result":value}}]})), metadata=admin)
            keys.append(reply.model)
        self.assertNotEqual(keys[0].execution_digest, keys[1].execution_digest)
        await asyncio.gather(*(stub.EnsurePreview(key, metadata=admin) for key in keys))
        calls = [stub.InferPreview(pb.InferRequest(model=key, task_id=uuid.uuid4().hex, attempt_id="1",
                  remaining_ms=5000, input_json=encoded({"active":True})), metadata=admin) for key in keys]
        async with asyncio.timeout(4):
            while svc.preview.capacity()["busy"] != 2:
                await asyncio.sleep(.01)
        responses = await asyncio.gather(*calls)
        self.assertEqual([r.outcome for r in responses], ["SUCCESS", "SUCCESS"])
        self.assertEqual([json.loads(r.output_json)["result"] for r in responses], [31, 42])

    async def test_preview_owns_separate_worker_state_queue_and_residency_for_the_same_key(self):
        class TestEnv:
            def resolve(self, project, env):
                return {"envDigest": "e"*64, "baseProfileDigest": "b"*64}, Path(sys.executable)
        state = self.root / "isolation"
        store = ArtifactStore(state / "node", state / "exchange", lambda _: None)
        store.inbox.mkdir()
        # 明确验证单槽部署的淘汰和恢复行为，多槽并发在独立用例中覆盖。
        with patch.dict("os.environ", {"PYTHON_RUNTIME_PREVIEW_WORKERS": "1"}):
            svc = Service(state, state/"node", state/"exchange", TestEnv(), Supervisor(max_workers=4),
                          "m"*32, "x"*32, store)
        self.addAsyncCleanup(svc.close)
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
                                   trace_id=uuid.uuid4().hex, include_stage_summary=True,
                                   input_json=encoded({"business":True,"delay":delay,"private":"never-log-271"}))
        key = await prepare(code)
        await stub.EnsureReady(key,metadata=admin)
        await stub.SyncResidency(pb.Residency(as_of_micros=1,models=[key]),metadata=admin)
        req = task(key)
        first_reply = await stub.Infer(req,metadata=data)
        summary = json.loads(first_reply.stage_summary_json)
        self.assertEqual((summary["traceId"], summary["taskId"], summary["attemptId"]), (req.trace_id, req.task_id, "a"))
        self.assertEqual([s["stage"] for s in summary["stages"]],
                         ["INFER_RECEIVE", "WORKER_QUEUE", "WORKER_EXECUTE", "INFER_COMPLETE"])
        self.assertEqual(summary["stages"][2]["inputBytes"], len(req.input_json))
        self.assertEqual(summary["stages"][2]["outputBytes"], len(first_reply.output_json))
        self.assertNotIn(b"never-log-271", first_reply.stage_summary_json)
        first = json.loads(first_reply.output_json)
        await stub.EnsurePreview(key,metadata=admin)
        long_preview = stub.InferPreview(task(key,2),metadata=admin)
        async with asyncio.timeout(3):
            while not json.loads((await stub.GetCapacity(pb.ModelKey(),metadata=admin)).json)["preview"]["busy"]:
                await asyncio.sleep(.01)
        overflow = await stub.InferPreview(task(key),metadata=admin)
        self.assertEqual(overflow.outcome,"NOT_ACCEPTED")
        self.assertIn(("WORKER_QUEUE", "NOT_ACCEPTED"),
                      [(s["stage"], s["outcome"]) for s in json.loads(overflow.stage_summary_json)["stages"]])
        self.assertNotIn("WORKER_EXECUTE", [s["stage"] for s in json.loads(overflow.stage_summary_json)["stages"]])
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
        cancelled_reply = await cancelled
        self.assertEqual(cancelled_reply.outcome, "CANCELLED")
        self.assertIn(("WORKER_EXECUTE", "CANCELLED"),
                      [(s["stage"], s["outcome"]) for s in json.loads(cancelled_reply.stage_summary_json)["stages"]])
        after_cancel = json.loads((await stub.Infer(task(key), metadata=data)).output_json)
        self.assertEqual((after_cancel["n"],after_cancel["pid"]),(4,first["pid"]))
        with self.assertRaises(grpc.aio.AioRpcError) as denied:
            await stub.InferPreview(task(key),metadata=data)
        self.assertEqual(denied.exception.code(),grpc.StatusCode.PERMISSION_DENIED)

        async with asyncio.timeout(5):
            while svc.preview.capacity()["ready"] != 1:
                await asyncio.sleep(.01)
        await svc.journal.writer
        read = pb.LifecycleReadRequest(limit=100)
        with self.assertRaises(grpc.aio.AioRpcError) as denied:
            await stub.ReadLifecycleEvents(read, metadata=data)
        self.assertEqual(denied.exception.code(), grpc.StatusCode.PERMISSION_DENIED)
        batch = json.loads((await stub.ReadLifecycleEvents(read, metadata=admin)).json)
        stages = {e["stage"] for e in batch["events"]}
        self.assertTrue({"WORKER_START", "MODEL_LOAD_WARMUP", "POOL_DRAIN", "WORKER_RELEASE", "WORKER_REPLACE"} <= stages)
        for row in batch["events"]:
            self.assertEqual((row["projectId"], row["modelId"]), ("1", "2"))
        completed, = [e for e in batch["events"] if e["stage"] == "INFER_COMPLETE" and e["traceId"] == req.trace_id]
        self.assertEqual((completed["outcome"], completed["mode"], completed["taskId"], completed["attemptId"],
                          completed["inputBytes"], completed["outputBytes"]),
                         ("SUCCESS", "ONLINE", req.task_id, req.attempt_id, len(req.input_json), len(first_reply.output_json)))
        replaced, = [e for e in batch["events"] if e["stage"] == "WORKER_REPLACE" and e["traceId"] == cancelled_request.trace_id]
        self.assertEqual((replaced["outcome"], replaced["mode"], replaced["taskId"]),
                         ("CANCELLED", "PREVIEW", cancelled_request.task_id))
        self.assertNotIn("never-log-271", json.dumps(batch))
        ack = pb.LifecycleAckRequest(event_ids=[replaced["eventId"]], node_id=batch["nodeId"])
        with self.assertRaises(grpc.aio.AioRpcError) as denied:
            await stub.AckLifecycleEvents(ack, metadata=data)
        self.assertEqual(denied.exception.code(), grpc.StatusCode.PERMISSION_DENIED)
        for count in (1, 0):
            self.assertEqual(json.loads((await stub.AckLifecycleEvents(ack, metadata=admin)).json)["acknowledged"], count)
        old_client = task(key)
        old_client.ClearField("include_stage_summary")
        original = await stub.Infer(old_client, metadata=data)
        self.assertFalse(original.stage_summary_json)
        with patch("tianshu_runtime.server.RPC_MESSAGE_LIMIT", original.ByteSize()):
            bounded = await stub.Infer(task(key), metadata=data)
        self.assertEqual((bounded.outcome, bounded.ByteSize()), ("SUCCESS", original.ByteSize()))
        self.assertEqual(json.loads(bounded.output_json)["n"], json.loads(original.output_json)["n"] + 1)
        self.assertFalse(bounded.stage_summary_json)
