"""Run with python -m benchmarks.validate_cpu_profile <locked-scientific-venv-python>."""

import argparse
import asyncio
import json
from pathlib import Path

from tianshu_runtime.supervisor import ModelKey, RuntimeFailure, Supervisor


async def verify(python):
    key = ModelKey("profile-check", "cpu-graph", "1", "synthetic-graph-v1", "cpu", "cpu-locked", "cpu-base")
    sample = {"graphNodes": [1.0, 2.0, 3.0], "rows": [{"amount": 5}, {"amount": 0}]}
    expected = {"propagated": [0.0, 4.0, 3.0], "groupMax": [0.0, 4.0],
                "records": [{"amount": 5}, {"amount": 0}], "vector": [5, 0],
                "largeId": 9007199254740993, "torchCpu": True}
    config = {"entrypoint": {"kind": "FUNCTION", "target": "cpu_graph:predict", "inputMode": "PAYLOAD"},
              "warmupCases": [{"input": sample, "expected": expected}]}
    sup = Supervisor(max_workers=1)
    try:
        contract = await sup.prepare(key, python, Path(__file__).parent / "models", config)
        graph_fields = [f for f in contract["fieldCatalog"] if f["direction"] == "INPUT" and f["publicPath"] == "/graphNodes"]
        if (len(graph_fields) != 1 or graph_fields[0]["nativePath"] != "/nodes" or
                graph_fields[0]["aliases"] != ["oldGraphNodes"] or
                "nodes" not in contract["nativeInputSchema"]["properties"]):
            raise AssertionError("Pydantic public/native field identity or validation aliases are missing")
        for n, spelling in enumerate(("graphNodes", "oldGraphNodes")):
            payload = {spelling: sample["graphNodes"], "rows": sample["rows"]}
            raw = await sup.infer(key, str(n), "1", json.dumps(payload).encode(), 2000)
            if json.loads(raw) != expected:
                raise AssertionError("CPU graph result differs from hand-calculated values")
        invalid = {**sample, "oldGraphNodes": sample["graphNodes"]}
        try:
            await sup.infer(key, "duplicate", "1", json.dumps(invalid).encode(), 2000)
        except RuntimeFailure as error:
            if error.kind != "INVALID_INPUT":
                raise
        else:
            raise AssertionError("duplicate input alias was admitted")
        print(json.dumps({"contractDigest": contract["contractDigest"], "output": expected}, ensure_ascii=False))
    finally:
        await sup.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("python", type=Path)
    asyncio.run(verify(parser.parse_args().python))
