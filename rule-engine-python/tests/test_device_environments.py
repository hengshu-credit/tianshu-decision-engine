"""设备选择、内置环境、冻结恢复和实际子进程的回归测试。"""
import asyncio
import json

import pytest

from test_environments import private_wheel
from tianshu_runtime import devices
from tianshu_runtime.artifacts import ArtifactStore, hashed
from tianshu_runtime.environments import Environments
from tianshu_runtime.package_versions import package_versions
from tianshu_runtime.server import HSCREDIT_NAME, LIGHT_NAME, Service
from tianshu_runtime.supervisor import RuntimeFailure, Supervisor


def test_offline_bootstrap_keeps_light_environment_without_scheduling_public_download(tmp_path, monkeypatch):
    monkeypatch.setenv("UV_OFFLINE", "1")
    monkeypatch.setenv("UV_CACHE_DIR", str(tmp_path / "empty-cache"))
    monkeypatch.setattr("tianshu_runtime.package_versions._files", lambda *a, **kw: pytest.fail("访问了软件源"))
    envs = Environments(tmp_path / "env", "3.12.12")

    async def exercise():
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", envs, Supervisor(), "m"*32, "x"*32)
        try:
            svc.init_environments()
            light, = envs.catalog(0)
            assert light["name"] == LIGHT_NAME and envs.verify(0, light["id"])["inventoryVerified"]
            envs.register_wheel(17, private_wheel(tmp_path, "1.0", "project only", "hscredit"))
            svc.init_environments()
            assert not list(svc.jobs.glob("*.json"))
            assert "hscreditState" not in svc.device_profiles()[0]
            assert package_versions(envs, "0", "hscredit") == []
            # 切回联网部署后仍能首次登记全量任务，复用现有轻量环境。
            monkeypatch.delenv("UV_OFFLINE")
            svc.init_environments()
            assert svc.device_profiles()[0]["hscreditState"] == "PENDING"
            assert envs.catalog(0) == [light]
        finally:
            await svc.close()

    asyncio.run(exercise())


def test_initial_environments_are_idempotent_and_freeze_latest_stable(tmp_path, monkeypatch):
    monkeypatch.setenv("PYTHON_RUNTIME_HSCREDIT_CPU_WORKER_MEMORY_BYTES", str(2 << 30))
    monkeypatch.setenv("PYTHON_RUNTIME_GPU_WORKER_MEMORY_BYTES", str(8 << 30))
    envs = Environments(tmp_path / "env", "3.12.12")
    old = envs.build(0, "已有环境", [], profile="custom")
    for name, version in (("torch", "2.8.0+cpu"), ("pure_sasl", "0.6.2"), ("autograd_gamma", "0.5.0"),
                          ("hscredit", "1.9"), ("hscredit", "1.10"), ("hscredit", "2.0rc1")):
        envs.register_wheel(0, private_wheel(tmp_path, version, name, name))
    monkeypatch.setenv("UV_OFFLINE", "1")

    async def exercise():
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", envs, Supervisor(), "m"*32, "x"*32)
        try:
            svc.init_environments()
            svc.init_environments()
            assert len(list(svc.jobs.glob("*.json"))) == 1
            assert svc.device_profiles()[0]["hscreditState"] == "PENDING"
            await svc.run_job()
            job = json.loads((svc.jobs / (svc.builtin_id() + ".json")).read_bytes())
            assert job["state"] == "READY", job.get("detail")
            assert "hscreditState" not in svc.device_profiles()[0]
            catalog = {e["name"]: e for e in envs.catalog(0)}
            assert set(catalog) == {LIGHT_NAME, HSCREDIT_NAME, "已有环境"}
            assert catalog[LIGHT_NAME]["dependencies"] == ["tianshu-model==" + envs.sdk["version"]]
            full = catalog[HSCREDIT_NAME]
            assert svc.environment_memory(full) == 2 << 30
            assert svc.environment_memory({**full, "profile": "gpu"}) == 8 << 30
            assert svc.environment_memory(catalog[LIGHT_NAME]) == 0
            assert full["requirements"] == ["hscredit[all]==1.10"]
            assert {"hscredit==1.10", "torch==2.8.0+cpu"}.issubset(full["dependencies"])
            assert envs.verify(0, full["id"])["inventoryVerified"]
            envs.register_wheel(0, private_wheel(tmp_path, "2.0", "new", "hscredit"))
            svc.init_environments()
            assert {e["name"]: e for e in envs.catalog(0)} == catalog
            assert envs.resolve(0, old["id"])[0] == old
            fresh = envs.build(0, HSCREDIT_NAME, ["hscredit[all]"])
            assert fresh["requirements"] == ["hscredit[all]==2.0"]
            assert fresh["id"] != full["id"]
        finally:
            await svc.close()

    asyncio.run(exercise())


def test_gpu_rechecked_on_build_and_restore_and_never_silently_downgraded(tmp_path, monkeypatch):
    envs = Environments(tmp_path / "env", "3.12.12")
    monkeypatch.setenv("CUDA_VISIBLE_DEVICES", "-1")
    cpu, gpu = devices.profiles()
    assert [cpu["id"], gpu["id"]] == ["cpu", "gpu"]
    assert cpu["available"] and not gpu["available"] and "CUDA" in gpu["reason"]
    with pytest.raises(ValueError, match="CUDA"):
        envs.build(0, "测试", [], profile="gpu")
    with pytest.raises(ValueError, match="未知"):
        envs.build(0, "测试", [], profile="unknown")
    with monkeypatch.context() as ready:
        ready.setattr(devices, "gpu_error", lambda: "")
        gpu = envs.build(0, "测试", [], profile="gpu")
        assert gpu["requirements"] == []
        assert devices.device_sources(envs, "gpu").store.routes["torch"] == "pytorch-cu128"
        assert envs.store.routes["torch"] == "pytorch-cpu"
        with pytest.raises(ValueError, match="torch-scatter"):
            envs.build(0, "不可混用", ["torch-scatter"], profile="gpu")
        envs.register_wheel(0, private_wheel(tmp_path, "2.5.1+cpu", 1, "torch"))
        with pytest.raises(ValueError, match="cu128"):
            envs.build(0, "不可混用", ["torch"], profile="gpu")
        envs.register_wheel(0, private_wheel(tmp_path, "2.8.0+cu128", 2, "torch"))
        assert package_versions(envs, 0, "torch") == ["2.5.1+cpu"]
        assert package_versions(devices.device_sources(envs, "gpu"), 0, "torch") == ["2.8.0+cu128"]
        for device, version in (("cpu", "2.5.1+cpu"), ("gpu", "2.8.0+cu128")):
            built = envs.build(0, "混合源", ["torch"], profile=device)
            assert "torch==" + version in built["dependencies"]
    cpu = envs.build(0, "测试", [], profile="cpu")
    assert cpu["envDigest"] != gpu["envDigest"]
    with pytest.raises(ValueError, match="CUDA"):
        envs.resolve(0, gpu["id"])


def test_manual_global_rebuild_clears_only_the_failure_hint(tmp_path, monkeypatch):
    envs = Environments(tmp_path / "env", "3.12.12")
    monkeypatch.delenv("UV_OFFLINE", raising=False)

    async def exercise():
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", envs, Supervisor(), "m"*32, "x"*32)
        try:
            svc.init_environments()
            # 联网时已入队，切到断网部署后接管该任务，不得向上游查询或删除历史回执。
            monkeypatch.setenv("UV_OFFLINE", "true")
            monkeypatch.setattr("tianshu_runtime.package_versions._files", lambda *a, **kw: pytest.fail("访问了软件源"))
            await svc.run_job()
            path = svc.jobs / (svc.builtin_id() + ".json")
            original = path.read_bytes()
            assert json.loads(original)["state"] == "FAILED"
            assert svc.device_profiles()[0]["hscreditState"] == "FAILED"
            for name, version in (("torch", "2.8.0+cpu"), ("pure_sasl", "0.6.2"),
                                  ("autograd_gamma", "0.5.0"), ("hscredit", "1.0")):
                envs.register_wheel(0, private_wheel(tmp_path, version, name, name))
            envs.build(17, HSCREDIT_NAME, ["hscredit[all]"])
            assert svc.device_profiles()[0]["hscreditState"] == "FAILED"
            envs.build(0, HSCREDIT_NAME, ["hscredit[all]"])
            assert "hscreditState" not in svc.device_profiles()[0]
            assert path.read_bytes() == original
        finally:
            await svc.close()

    asyncio.run(exercise())


def test_worker_device_comes_from_frozen_environment_for_preview_and_online(tmp_path, monkeypatch):
    monkeypatch.setenv("CUDA_VISIBLE_DEVICES", "3")
    monkeypatch.setenv("PYTHON_RUNTIME_GPU_WORKER_MEMORY_BYTES", str(8 << 30))
    monkeypatch.setenv("PYTHON_RUNTIME_PREVIEW_MEMORY_BUDGET_BYTES", str(8 << 30))
    monkeypatch.setattr(devices, "gpu_error", lambda: "")
    envs = Environments(tmp_path / "env", "3.12.12")
    store = ArtifactStore(tmp_path / "node", tmp_path / "exchange", lambda _: None)
    store.inbox.mkdir()
    source = b"""import os
def predict(data):
    return {"device": os.environ["TIANSHU_DEVICE"], "visible": os.environ["CUDA_VISIBLE_DEVICES"]}
"""
    digest = hashed(source)
    (store.inbox / digest).write_bytes(source)

    async def exercise():
        sup = Supervisor(worker_memory_bytes=512 << 20, memory_budget_bytes=9 << 30, max_project_workers=4)
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", envs, sup, "m"*32, "x"*32, store)
        try:
            for profile, visible, device in [("cpu", "-1", "cpu"), ("gpu", "3", "cuda")]:
                env = envs.build(0, "测试", [], profile=profile)
                config = {"entrypoint": {"kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"},
                          "gpu": profile != "gpu"}
                key, report = await svc.load("1", "11", env["id"], "algorithm.py", digest, config)
                assert "memoryLimitBytes" not in report["sourceControls"]
                await svc.restore(key, preview=True)
                for pool in (svc.supervisor, svc.preview):
                    assert pool.pools[key].memory == (8 << 30 if profile == "gpu" else 512 << 20)
                    result = await pool.infer(key, "device-" + profile, "1", b"{}", 3000)
                    assert json.loads(result) == {"device": device, "visible": visible}
            sup.set_required({key})
            with pytest.raises(RuntimeFailure, match="budget"):
                await svc.load("1", "12", env["id"], "algorithm.py", digest, config)
            explicit, _ = await svc.load("1", "12", env["id"], "algorithm.py", digest,
                                         {**config, "memoryLimitBytes": 512 << 20})
            assert sup.pools[explicit].memory == 512 << 20
        finally:
            await svc.close()

    asyncio.run(exercise())
