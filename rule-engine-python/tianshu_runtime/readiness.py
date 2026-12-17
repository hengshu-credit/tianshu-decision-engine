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
    """从共享目录 root 读取必须在线的模型标识。全新实例无清单时返回空列表，已有版本却没有清单或采集时间无效则报错。"""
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
    """切换镜像前，在节点临时目录中复制冻结记录，逐个恢复共享清单里的模型，并检查它们能否同时就绪。
    目录、凭据和资源预算取自部署环境。成功时直接返回，失败抛出异常，两种情况都关闭临时服务。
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
    """副本启动后按部署配置连接探测端点，用管理凭据轮询容量。清单已加载且缺失数为零时返回。
    seconds 为轮询时间预算，单次 RPC 最多等待 3 秒。预算用尽仍未就绪时抛出 RuntimeError。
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
