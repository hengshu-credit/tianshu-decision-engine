"""对已部署、已预热的 gRPC 版本施加有界流量。输出仅含汇总值。"""
import argparse
import asyncio
from collections import Counter, defaultdict
import json
import math
import os
from pathlib import Path
import time
import uuid

import grpc

from tianshu_runtime.protocol import runtime_pb2 as pb, runtime_pb2_grpc as rpc


def equivalent(actual, expected, tolerance):
    if type(expected) is float:
        return type(actual) in (int, float) and math.isclose(actual, expected, rel_tol=tolerance, abs_tol=tolerance)
    if type(expected) is not type(actual):
        return False
    if isinstance(expected, dict):
        return expected.keys() == actual.keys() and all(equivalent(actual[k], v, tolerance) for k, v in expected.items())
    if isinstance(expected, list):
        return len(actual) == len(expected) and all(equivalent(a, b, tolerance) for a, b in zip(actual, expected))
    return actual == expected


def percentiles(samples):
    if not samples:
        return {}
    ordered = sorted(samples)
    return {f"p{p}Ms": round(ordered[math.ceil(p * len(ordered) / 100) - 1] * 1000, 2) for p in (50, 95, 99)}


async def load(manifest, clients, requests, rate, timeout):
    channels, targets = [], []
    try:
        for item in json.loads(manifest.read_bytes()):
            if item.get("tlsDir"):
                tls = Path(item["tlsDir"])
                credentials = grpc.ssl_channel_credentials((tls / "ca.crt").read_bytes(), (tls / "client.key").read_bytes(),
                                                           (tls / "client.crt").read_bytes())
                channel = grpc.aio.secure_channel(item["endpoint"], credentials)
            else:
                channel = grpc.aio.insecure_channel(item["endpoint"])
            channels.append(channel)
            cases = json.loads((manifest.parent / item["casesFile"]).read_bytes())
            if not cases:
                raise ValueError("每个版本至少需一个有预期输出的验分用例")
            cases = [(json.dumps(c["input"], ensure_ascii=False, allow_nan=False).encode(), c["expected"],
                      c.get("tolerance", 1e-10)) for c in cases]
            key = pb.ModelKey(**item["key"])
            token = os.environ[item["tokenEnv"]]
            targets.append((rpc.PythonRuntimeStub(channel), key, (("authorization", "Bearer " + token),), cases))
        if not targets:
            raise ValueError("请选择至少一个冻结版本")
        await asyncio.wait_for(asyncio.gather(*(ch.channel_ready() for ch in channels)), 10)
        started = time.monotonic()
        rows = [[] for _ in targets]
        pending = set()

        async def one(index, scheduled):
            target = index % len(targets)
            stub, key, auth, cases = targets[target]
            body, expected, tolerance = cases[(index // len(targets)) % len(cases)]
            task = uuid.uuid4().hex
            req = pb.InferRequest(model=key, task_id=task, attempt_id="1", remaining_ms=timeout, input_json=body)
            try:
                result = await stub.Infer(req, metadata=auth, timeout=timeout / 1000)
                outcome = result.outcome
                if result.model != key or result.task_id != task or result.attempt_id != "1":
                    outcome = "WRONG_IDENTITY"
                elif outcome == "SUCCESS" and not equivalent(json.loads(result.output_json), expected, tolerance):
                    outcome = "WRONG_OUTPUT"
                elif outcome != "SUCCESS" and result.output_json:
                    outcome = "OUTPUT_ON_FAILURE"
            except grpc.aio.AioRpcError as exc:
                outcome = "RPC_" + exc.code().name
            rows[target].append((outcome, time.monotonic() - scheduled))

        for i in range(requests):
            scheduled = started + i / rate if rate else time.monotonic()
            if rate:
                await asyncio.sleep(max(0.0, scheduled - time.monotonic()))
            while len(pending) >= clients:
                done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
                for task in done:
                    task.result()
            pending.add(asyncio.create_task(one(i, scheduled if rate else time.monotonic())))
        await asyncio.gather(*pending)
        duration = time.monotonic() - started
        result = []
        for target_rows in rows:
            counts = Counter(o for o, _ in target_rows)
            distributions = defaultdict(list)
            for outcome, latency in target_rows:
                distributions[outcome].append(latency)
            result.append({"attempted": len(target_rows), "counts": dict(counts),
                           "successQps": round(counts["SUCCESS"] / duration, 3),
                           "latency": {k: percentiles(v) for k, v in distributions.items()}})
        return {"clients": clients, "offeredQps": rate, "seconds": round(duration, 3), "targets": result}
    finally:
        await asyncio.gather(*(ch.close() for ch in channels))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--clients", type=int, default=8)
    parser.add_argument("--requests", type=int, default=500)
    parser.add_argument("--rate", type=float, default=0)
    parser.add_argument("--timeout-ms", type=int, default=10000)
    args = parser.parse_args()
    if not (1 <= args.clients <= 256 and 1 <= args.requests <= 1_000_000 and
            0 <= args.rate <= 10_000 and 1 <= args.timeout_ms <= 300_000):
        parser.error("并发、请求数、到达率或超时超出压测工具范围")
    report = asyncio.run(load(args.manifest, args.clients, args.requests, args.rate, args.timeout_ms))
    print(json.dumps(report))
    if any(not r["counts"].get("SUCCESS") or set(r["counts"]) - {"SUCCESS", "NOT_ACCEPTED", "TIMEOUT"}
           for r in report["targets"]):
        raise SystemExit(1)
