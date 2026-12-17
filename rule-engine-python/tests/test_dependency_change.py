"""从已冻结的真实环境变更依赖，验证离线重装和项目隔离。"""

import asyncio
import json
from pathlib import Path
import subprocess

import grpc
import pytest

from test_environments import private_wheel
from tianshu_runtime.artifacts import ArtifactStore, hashed
from tianshu_runtime.environments import Environments
from tianshu_runtime.protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc
from tianshu_runtime.server import Service
from tianshu_runtime.supervisor import RuntimeFailure, Supervisor


def test_change_uses_source_lock_and_fresh_install_without_touching_original(tmp_path, monkeypatch):
    envs = Environments(tmp_path / "env", "3.12.12")
    for version in ("1.0", "2.0"):
        envs.register_wheel("11", private_wheel(tmp_path, version, version))
    envs.register_wheel("11", private_wheel(tmp_path, "1.0", 1, "bundle", ["example-weights>=1"]))
    monkeypatch.setenv("UV_OFFLINE", "1")
    base = envs.build("11", "评分", [])
    batch = envs.dependency_change("11", base["id"], "ADD", "", requirements=[
        "# 示例", "", "example_weights==1.0  # 精确版本", "bundle>=1,<2"])
    bundled = envs.apply_dependency_change("11", batch, "batch")
    assert set(bundled["dependencies"]) == {*base["dependencies"], "bundle==1.0", "example-weights==1.0"}
    with pytest.raises(ValueError, match="第 3 行"):
        envs.dependency_change("11", base["id"], "ADD", "", requirements=["bundle", "", "pkg @ https://invalid"])
    conflict = envs.dependency_change("11", base["id"], "ADD", "", requirements=["bundle", "example-weights>3"])
    with pytest.raises(ValueError):
        envs.apply_dependency_change("11", conflict, "conflict")
    assert len(envs.catalog("11")) == 2

    def change(source, action, target="Example_Weights", version=""):
        plan = envs.dependency_change("11", source["id"], action, target, version)
        return envs.apply_dependency_change("11", plan, "job1")

    first = change(base, "ADD", version="1.0")
    assert first["requirements"] == ["example-weights==1.0"]
    _, original = envs.resolve("11", first["id"])
    script = [original, "-I", "-c", "import example_weights as m;print(m.VALUE)"]
    package = Path(subprocess.check_output([original, "-I", "-c",
                   "import example_weights as m;print(m.__file__)"], text=True).strip())
    package.write_text("VALUE = 'damaged'", encoding="utf-8")
    restored = change(first, "REINSTALL")
    _, fresh = envs.resolve("11", restored["id"])
    assert fresh != original and restored["id"] != first["id"]
    assert restored["lockDigest"] == first["lockDigest"] and restored["wheels"] == first["wheels"]
    assert subprocess.check_output(script, text=True).strip() == "damaged"
    assert subprocess.check_output([fresh, *script[1:]], text=True).strip() == "1.0"
    assert change(first, "REINSTALL")["id"] == restored["id"]
    upgraded = change(restored, "UPGRADE")
    assert "example-weights==2.0" in upgraded["dependencies"]
    assert change(upgraded, "REMOVE")["dependencies"] == base["dependencies"]
    assert change(restored, "UPGRADE", version="2.0")["requirements"] == ["example-weights==2.0"]
    assert change(base, "REINSTALL", "tianshu-model")["dependencies"] == base["dependencies"]
    indirect = change(base, "ADD", "bundle")
    assert "example-weights==2.0" in indirect["dependencies"]
    assert change(indirect, "REINSTALL")["dependencies"] == indirect["dependencies"]
    before = envs.catalog("11")
    for args in [(indirect, "REMOVE"), (upgraded, "UPGRADE"), (upgraded, "UPGRADE", "example-weights", "1"),
                 (first, "ADD"), (base, "ADD", "pkg @ https://invalid"), (base, "ADD", "pkg", ">=2"),
                 (base, "REMOVE", "tianshu-model"), (base, "UPGRADE", "tianshu.model"), (base, "REINSTALL")]:
        with pytest.raises(ValueError):
            change(*args)
    assert envs.catalog("11") == before
    with pytest.raises(ValueError):
        envs.dependency_change("12", first["id"], "REMOVE", "example_weights")
    global_env = envs.build("0", "全局", [])
    with pytest.raises(ValueError, match="所属项目"):
        envs.dependency_change("11", global_env["id"], "REINSTALL", "tianshu-model")


def test_dependency_rpc_uses_authenticated_shared_build_queue(tmp_path):
    envs = Environments(tmp_path / "env", "3.12.12")
    first = envs.build("0", "标准库", [])

    async def exercise():
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", envs, Supervisor(), "m"*32, "x"*32)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc, server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        try:
            async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
                stub = rpc.PythonRuntimeStub(channel)
                admin = (("authorization", "Bearer " + "m"*32),)
                req = pb.DependencyRequest(project_id="0", source_id=first["id"], operation="REINSTALL",
                                           package_name="tianshu-model")
                with pytest.raises(grpc.aio.AioRpcError) as denied:
                    await stub.ChangeDependency(req, metadata=(("authorization", "Bearer " + "x"*32),))
                assert denied.value.code() == grpc.StatusCode.PERMISSION_DENIED
                job = json.loads((await stub.ChangeDependency(req, metadata=admin)).json)
                assert job["state"] == "PENDING"
                await svc.run_job()
                task = pb.OperationRequest(project_id="0", job_id=job["jobId"])
                result = json.loads((await stub.GetOperation(task, metadata=admin)).json)
                assert result["state"] == "READY" and result["environment"]["id"] != first["id"]
                assert result["environment"]["projectId"] is None
                assert result["dependencyChange"]["sourceId"] == first["id"]
        finally:
            await server.stop(0)
            await svc.close()

    asyncio.run(exercise())


def test_loaded_model_switch_preserves_inflight_call_and_rejects_failed_candidate(tmp_path, monkeypatch):
    envs = Environments(tmp_path / "env", "3.12.12")
    for version, score in [("1.0", 10), ("2.0", 20)]:
        envs.register_wheel("11", private_wheel(tmp_path, version, score))
    monkeypatch.setenv("UV_OFFLINE", "1")
    source = envs.build("11", "评分", ["example-weights==1.0"])
    upgrade = envs.dependency_change("11", source["id"], "UPGRADE", "example-weights")
    target = envs.apply_dependency_change("11", upgrade, "upgrade")
    store = ArtifactStore(tmp_path / "node", tmp_path / "exchange", lambda _: None)
    store.inbox.mkdir()
    code = b"""from example_weights import VALUE
import time
from pathlib import Path
def predict(row):
    if row.get("wait"):
        while not Path(row["wait"]).exists():
            time.sleep(.01)
    return {"score": VALUE}
"""

    async def exercise():
        sup = Supervisor(max_workers=4, max_project_workers=2)
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", envs, sup, "m"*32, "x"*32, store)

        async def load(env, data, score):
            digest = hashed(data)
            (store.inbox / digest).write_bytes(data)
            config = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"},
                      "warmupCases": [{"input": {}, "expected": {"score": score}}]}
            return (await svc.load("11", "5", env["id"], "algorithm.py", digest, config))[0]

        async def predict(key, task, row=None):
            data = await sup.infer(key, task, "1", json.dumps(row or {}).encode(), 15000)
            return json.loads(data)["score"]

        release = tmp_path / "release"
        try:
            old = await load(source, code, 10)
            sup.set_required({old})
            with pytest.raises(RuntimeFailure, match="warmup"):
                await load(target, code, 99)
            assert await predict(old, "still-live") == 10
            running = asyncio.create_task(predict(old, "before", {"wait": str(release)}))
            async with asyncio.timeout(3):
                while sup.pools[old].slots[0].state != "BUSY":
                    await asyncio.sleep(.005)
            new = await load(target, code, 20)
            assert old.execution_digest != new.execution_digest
            assert json.loads((await svc.ensure(new)).json)["ready"]
            sup.set_required({new})
            assert await predict(new, "after") == 20 and not running.done()
            release.touch()
            assert await running == 10
            edited = await load(target, code.replace(b": VALUE}", b": VALUE + 1}"), 21)
            assert edited.execution_digest != new.execution_digest
            assert await predict(new, "unchanged") == 20
            sup.set_required({edited})
            assert await predict(edited, "edited") == 21
        finally:
            release.touch()
            await svc.close()

    asyncio.run(exercise())
