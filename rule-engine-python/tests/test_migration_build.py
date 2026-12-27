"""配置迁移只传声明及完整版本清单，由目标节点使用本地受管依赖构建。"""
import asyncio
import json
from pathlib import Path
import subprocess

import grpc
import pytest

from test_environments import private_wheel
from tianshu_runtime.environments import Environments
from tianshu_runtime.protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc
from tianshu_runtime.server import Service
from tianshu_runtime.supervisor import Supervisor


@pytest.fixture
def target(tmp_path, monkeypatch):
    monkeypatch.setenv("UV_OFFLINE", "1")
    monkeypatch.setenv("UV_CACHE_DIR", str(tmp_path / "empty-cache"))
    monkeypatch.setattr("tianshu_runtime.wheelhouse.build_opener", lambda *_: pytest.fail("不应访问下载源"))
    return Environments(tmp_path / "target", "3.12.12")


def test_rpc_locked_build(target, tmp_path):
    for version in ("1.0", "2.0"):
        target.register_wheel(11, private_wheel(tmp_path, version, version))
        target.register_wheel(11, private_wheel(tmp_path, version, version, "bundle", ["example-weights>=1"]))
    direct = ["bundle>=1"]
    locked = ["bundle==1.0", "example-weights==1.0", "tianshu-model==" + target.sdk["version"]]
    request = pb.BuildRequest(project_id="11", name="评分", requirements=direct, profile="cpu",
                              locked_dependencies=locked, python_version=target.version)

    async def exercise():
        svc = Service(tmp_path, tmp_path / "node", tmp_path / "exchange", target, Supervisor(), "m" * 32, "x" * 32)
        server = grpc.aio.server()
        rpc.add_PythonRuntimeServicer_to_server(svc, server)
        port = server.add_insecure_port("127.0.0.1:0")
        await server.start()
        try:
            async with grpc.aio.insecure_channel(f"127.0.0.1:{port}") as channel:
                stub = rpc.PythonRuntimeStub(channel)
                admin = (("authorization", "Bearer " + "m" * 32),)
                with pytest.raises(grpc.aio.AioRpcError) as denied:
                    await stub.BuildEnvironment(request, metadata=(("authorization", "Bearer " + "x" * 32),))
                assert denied.value.code() == grpc.StatusCode.PERMISSION_DENIED
                for invalid in (pb.BuildRequest(project_id="11", name="错误", python_version=target.version),
                                pb.BuildRequest(project_id="11", name="错误", locked_dependencies=locked),
                                pb.BuildRequest(project_id="11", name="错误", requirements=["bundle>=2"],
                                                locked_dependencies=locked, python_version=target.version)):
                    with pytest.raises(grpc.aio.AioRpcError) as failed:
                        await stub.BuildEnvironment(invalid, metadata=admin)
                    assert failed.value.code() == grpc.StatusCode.FAILED_PRECONDITION
                assert not list(svc.jobs.glob("*.json"))
                job = json.loads((await stub.BuildEnvironment(request, metadata=admin)).json)
                assert job["state"] == "PENDING" and job["lockedDependencies"] == locked
                assert job["pythonVersion"] == target.version
                await svc.run_job()
                op = pb.OperationRequest(project_id="11", job_id=job["jobId"])
                result = json.loads((await stub.GetOperation(op, metadata=admin)).json)
                assert result["state"] == "READY", result.get("detail")
                return result["environment"]
        finally:
            await server.stop(0)
            await svc.close()

    desc = asyncio.run(exercise())
    assert desc["requirements"] == direct and desc["dependencies"] == locked
    _, python = target.resolve(11, desc["id"])
    script = "import bundle,example_weights;print(bundle.VALUE,example_weights.VALUE)"
    assert subprocess.check_output([python, "-I", "-c", script]).strip() == b"1.0 1.0"
    ordinary = target.build(11, "普通构建", direct)
    assert ordinary["dependencies"] == ["bundle==2.0", "example-weights==2.0", locked[-1]]
    with pytest.raises(ValueError, match="间接依赖"):
        target.dependency_change(11, desc["id"], "REMOVE", "example-weights")

    # 复用本地安装目录也不能只相信就绪标记：模拟目录内多装了一个包。
    site = Path(subprocess.check_output([python, "-I", "-c", "import sysconfig;print(sysconfig.get_path('purelib'))"],
                                        text=True).strip())
    assert site.is_relative_to(target.installs)
    extra = site / "unexpected-1.0.dist-info"
    extra.mkdir()
    (extra / "METADATA").write_text("Metadata-Version: 2.1\nName: unexpected\nVersion: 1.0\n", encoding="utf-8")
    (extra / "WHEEL").write_text("Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n", encoding="utf-8")
    with pytest.raises(ValueError, match="完整依赖清单"):
        target.build(11, "新环境", direct, locked_dependencies=locked, python_version=target.version)
    assert {row["id"] for row in target.catalog(11)} == {desc["id"], ordinary["id"]}


def test_reject_bad_lock(target, tmp_path):
    sdk = "tianshu-model==" + target.sdk["version"]
    full = [sdk, *[f"p{i}==1" for i in range(4095)]]
    assert len(target.migration_lock(full, target.version, [])) == 4096
    for version, locked in [("3.12.1", [sdk]), (target.version, []), (target.version, ["tianshu-model==999"]),
                            (target.version, ["demo==1"]), (target.version, [sdk, "TIANSHU_Model==1"]),
                            (target.version, [*full, "extra==1"])]:
        with pytest.raises(ValueError):
            target.build(11, "无效", [], locked_dependencies=locked, python_version=version)
    for invalid in ("demo~=1.0", "demo==1.*", "demo[extra]==1", "demo==1; os_name=='nt'", "a==1\n-b",
                    "demo == 1", "demo @ https://invalid.example/pkg.whl", "demo===1", "../pkg==1"):
        with pytest.raises(ValueError):
            target.build(11, "无效", [], locked_dependencies=[sdk, invalid], python_version=target.version)
    target.register_wheel(11, private_wheel(tmp_path, "1.0", 1, "bundle", ["example-weights>=1"]))
    target.register_wheel(11, private_wheel(tmp_path, "2.0", 2))
    target.register_wheel(12, private_wheel(tmp_path, "1.0", 1))
    with pytest.raises(ValueError, match="直接声明"):
        target.build(11, "缺直接依赖", ["bundle"], locked_dependencies=[sdk], python_version=target.version)
    with pytest.raises(ValueError, match="迁移锁定清单"):
        target.build(11, "缺间接依赖", ["bundle"], locked_dependencies=[sdk, "bundle==1.0"], python_version=target.version)
    with pytest.raises(ValueError, match="私有 Wheel"):
        target.build(11, "其他项目私有包不可见", ["bundle"], locked_dependencies=[sdk, "bundle==1.0", "example-weights==1.0"],
                     python_version=target.version)
    with pytest.raises(ValueError):
        target.build(11, "离线缺包", ["missing"], locked_dependencies=[sdk, "missing==1"], python_version=target.version)
    assert target.catalog(11) == []
