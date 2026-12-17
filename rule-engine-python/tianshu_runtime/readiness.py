"""在停用旧副本前实测候选镜像，启动后确认该副本的在线版本已全部恢复。"""
import argparse
import asyncio
import json
import os
from pathlib import Path
import shutil
import tempfile
import time

import grpc

from .environments import Environments
from .protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc
from .residency import read_online
from .server import Service, configured_supervisor


def required(root):
    """读取部署要求常驻的完整模型身份。已有冻结记录但没有权威清单，或清单的采集时间无效时抛出 ValueError，避免在切换副本前漏检模型。

    输入参数
        root (pathlib.Path) 当前部署的共享状态根目录，在线清单位于其下的 residency/online.json。

    返回值
        frozenset[ModelKey] | list 已有清单时返回去重的不可变版本集合。全新实例尚无清单且无历史版本时返回空列表。

    使用示例
        import os
        from pathlib import Path
        from tianshu_runtime.readiness import required

        # 部署启动时已设置共享状态目录。
        versions = required(Path(os.environ["PYTHON_STATE_DIR"]))
        print(len(versions))
    """
    path = root / "residency" / "online.json"
    if not path.is_file():
        # 全新实例尚未收到第一次权威清单。旧实例有版本记录时先保留正在服务的副本。
        if next((root / "versions").glob("*/*/*.json"), None) is not None:
            raise ValueError("已有执行版本但未收到在线版本清单，请先完成控制面对账")
        return []
    revision, keys = read_online(root)
    if not isinstance(revision, int) or revision <= 0:
        raise ValueError("在线版本清单损坏")
    return keys


async def preflight():
    """切换镜像前在节点临时目录模拟空缓存，复制已冻结记录，逐个恢复并检查所有在线版本能否同时就绪。目录、凭据及资源预算取自部署环境。
    没有常驻要求时直接返回。已创建的临时服务在成功或失败后均会关闭，恢复失败或版本未能同时就绪时抛出异常。

    输入参数
        无

    返回值
        None 成功仅说明候选实例完成本次检查，不会切换线上流量或替换正在服务的版本记录。

    使用示例
        from tianshu_runtime.readiness import preflight

        # 在候选镜像的异步部署检查中调用，状态目录、节点目录、交换区及管理和执行令牌均已配置。
        await preflight()
    """
    root = Path(os.environ["PYTHON_STATE_DIR"])
    keys = required(root)
    if not keys:
        return
    # 模拟新副本的空节点缓存。预热成功前不改运行中实例的执行记录或流量。
    with tempfile.TemporaryDirectory(dir=os.environ["PYTHON_NODE_DIR"]) as temporary:
        local = Path(temporary)
        envs = Environments(root / "environments", os.getenv("PYTHON_MANAGED_VERSION", "3.12.12"), local / "installed")
        supervisor = configured_supervisor()
        service = Service(local / "registry", local, Path(os.environ["PYTHON_EXCHANGE_DIR"]), envs, supervisor,
                          os.environ["PYTHON_MANAGEMENT_TOKEN"], os.environ["PYTHON_EXECUTION_TOKEN"])
        try:
            supervisor.set_required(frozenset(keys))
            for key in keys:
                target = service.record_path(key)
                target.parent.mkdir(exist_ok=True, parents=True)
                shutil.copyfile(root / "versions" / target.relative_to(service.records), target)
                await service.restore(key)
            if not all(supervisor.is_ready(key) for key in keys):
                raise ValueError("候选镜像未能同时恢复全部在线版本")
        finally:
            await service.close()


async def wait_online(seconds):
    """按部署配置连接本节点的探测端点，携带管理凭据轮询 GetCapacity。响应包含 required 且 missing 为零时结束。
    单次 RPC 最多等待 3 秒，未就绪或调用失败时等待 1 秒再试。轮询预算用尽后仍未通过检查则抛出 RuntimeError。

    输入参数
        seconds (int | float) 轮询预算，单位秒。每轮开始前检查截止时刻，最后一次 RPC 与等待可能使实际耗时略长。

    返回值
        None 成功返回表示当前节点已经报告全部所需版本就绪，探测连接随之关闭。

    使用示例
        from tianshu_runtime.readiness import wait_online

        # 目标节点已启动，部署提供管理令牌及探测地址，启用双向 TLS 时也已配置客户端证书。
        await wait_online(seconds=300)
    """
    port = os.getenv("PYTHON_LISTEN", "127.0.0.1:50051").rsplit(":", 1)[-1]
    endpoint = os.getenv("PYTHON_PROBE_ENDPOINT", "127.0.0.1:" + port)
    if os.getenv("PYTHON_TLS_DIR"):
        tls = Path(os.getenv("PYTHON_PROBE_TLS_DIR") or os.environ["PYTHON_TLS_DIR"])
        auth = grpc.ssl_channel_credentials((tls / "ca.crt").read_bytes(), (tls / "client.key").read_bytes(),
                                           (tls / "client.crt").read_bytes())
        channel = grpc.aio.secure_channel(endpoint, auth)
    else:
        channel = grpc.aio.insecure_channel(endpoint)
    token = (("authorization", "Bearer " + os.environ["PYTHON_MANAGEMENT_TOKEN"]),)
    deadline = time.monotonic() + seconds
    async with channel:
        stub = rpc.PythonRuntimeStub(channel)
        while time.monotonic() < deadline:
            try:
                snapshot = json.loads((await stub.GetCapacity(pb.ModelKey(), metadata=token, timeout=3)).json)
                if "required" in snapshot and snapshot.get("missing") == 0:
                    return
            except grpc.aio.AioRpcError:
                pass
            await asyncio.sleep(1)
    raise RuntimeError("当前副本尚有在线版本未就绪")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("preflight", "wait"))
    parser.add_argument("--seconds", type=int, default=300)
    args = parser.parse_args()
    asyncio.run(preflight() if args.mode == "preflight" else wait_online(args.seconds))
