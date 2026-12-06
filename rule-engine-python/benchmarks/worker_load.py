"""Reproduce direct, closed-loop concurrency and fixed-arrival-rate worker measurements."""

import argparse
import asyncio
import json
import math
import os
import platform
import subprocess
import sys
import time
from collections import Counter
from pathlib import Path

from tianshu_runtime.supervisor import ModelKey, RuntimeFailure, Supervisor

ROOT = Path(__file__).resolve().parent / "models"
PAYLOAD = {"values": list(range(64)), "label": "synthetic", "identity": 9007199254740993}
EXPECTED = {"sum": 2016, "maximum": 63, "minimum": 0, "count": 64, "features": {"first": 0, "last": 63},
            "metadata": {"label": "synthetic", "identity": 9007199254740993}}
RAW = json.dumps(PAYLOAD, separators=(",", ":")).encode()


def percentiles(seconds):
    ordered = sorted(seconds)
    return {f"p{p}Ms": round(1000 * ordered[math.ceil(len(ordered) * p / 100) - 1], 3)
            for p in (50, 95, 99)} if ordered else {}


def baseline(count):
    # This mode runs in a separate interpreter. The benchmark supervisor never imports the model.
    sys.path.insert(0, str(ROOT))
    from arithmetic import evaluate
    result = {}
    for mode in ("direct", "directWithJson"):
        elapsed = []
        for _ in range(count):
            start = time.perf_counter()
            if mode == "direct":
                value = evaluate(PAYLOAD)
            else:
                value = json.loads(json.dumps(evaluate(json.loads(RAW))))
            elapsed.append(time.perf_counter() - start)
            if value != EXPECTED:
                raise AssertionError("unexpected direct result")
        result[mode] = {**percentiles(elapsed), "requests": count}
    return result


async def series(sup, key, count, workers, rate, prefix):
    counts, latencies, successes = Counter(), [], []
    clock = time.perf_counter
    cpu0 = time.process_time()
    before = sup.resource_usage()
    start = clock()

    async def request(index, due):
        try:
            raw = await sup.infer(key, f"{prefix}-{index}", "1", RAW, 2000)
            if json.loads(raw) != EXPECTED:
                raise AssertionError("incorrect worker result")
            outcome = "SUCCESS"
        except RuntimeFailure as exc:
            outcome = exc.kind
        latency = clock() - due
        counts[outcome] += 1
        latencies.append(latency)
        if outcome == "SUCCESS":
            successes.append(latency)

    if rate:
        dispatched = []
        for i in range(count):
            due = start + i / rate
            await asyncio.sleep(max(0, due - clock()))
            # Keep the intended arrival time so event-loop lag is included in open-loop latency.
            dispatched.append(asyncio.create_task(request(i, due)))
        await asyncio.gather(*dispatched)
    else:
        indices = iter(range(count))

        async def client():
            for i in indices:
                await request(i, clock())
                await asyncio.sleep(0)

        await asyncio.gather(*(client() for _ in range(workers)))
    wall = clock() - start
    after = sup.resource_usage()
    if sum(counts.values()) != count:
        raise AssertionError("unaccounted request")
    return {"concurrency": workers if not rate else None, "targetRatePerSec": rate or None,
            "offered": count, "outcomes": dict(counts), "offeredPerSec": round(count / wall, 2),
            "successPerSec": round(len(successes) / wall, 2), "allLatency": percentiles(latencies),
            "successLatency": percentiles(successes), "supervisorCpuSeconds": round(time.process_time() - cpu0, 4),
            "workerCpuSeconds": round(after["cpuSeconds"] - before["cpuSeconds"], 4),
            "workerMemory": {k: v for k, v in after.items() if k != "cpuSeconds"}}


async def run(args):
    key = ModelKey("bench", "arithmetic", "1", "synthetic-arithmetic-v1", "stdlib", "stdlib-v1", "cpu")
    direct = subprocess.check_output([sys.executable, "-m", "benchmarks.worker_load", "--baseline",
                                      "--requests", str(args.requests)], text=True)
    sup = Supervisor(max_workers=args.workers, max_project_workers=args.workers)
    try:
        await sup.prepare(key, Path(sys.executable), ROOT, {
            "entrypoint": {"kind": "FUNCTION", "target": "arithmetic:evaluate", "inputMode": "PAYLOAD"},
            "workers": args.workers, "warmupCases": [{"input": PAYLOAD, "expected": EXPECTED}]})
        series_rows = []
        for concurrency in (1, 4, 8, 16, 32):
            series_rows.append(await series(sup, key, args.requests, concurrency, None, f"c{concurrency}"))
        series_rows.append(await series(sup, key, args.requests, None, args.rate, "fixed"))
        return {"platform": platform.platform(), "python": platform.python_version(), "logicalCpus": os.cpu_count(),
                "workers": args.workers, "inputBytes": len(RAW), **json.loads(direct), "runtime": series_rows}
    finally:
        await sup.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--requests", type=int, default=500)
    parser.add_argument("--workers", type=int, default=2)
    parser.add_argument("--rate", type=int, default=250)
    parser.add_argument("--baseline", action="store_true")
    args = parser.parse_args()
    if min(args.requests, args.workers, args.rate) < 1 or args.requests > 100_000:
        parser.error("positive parameters and at most 100000 requests per series are required")
    print(json.dumps(baseline(args.requests) if args.baseline else asyncio.run(run(args)), indent=2))
