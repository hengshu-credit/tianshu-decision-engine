"""Durable, deployment-scoped online bindings. MySQL orders snapshots across Java replicas."""
from dataclasses import asdict
import json

from filelock import FileLock

from .environments import atomic_json
from .supervisor import ModelKey


def read_online(root):
    path = root / "residency" / "online.json"
    if not path.is_file():
        return 0, frozenset()
    data = json.loads(path.read_bytes())
    return data["asOfMicros"], frozenset(ModelKey(**row) for row in data["models"])


def write_online(root, revision, keys):
    if revision <= 0:
        raise ValueError("缺少权威在线版本清单的采集时间")
    path = root / "residency" / "online.json"
    path.parent.mkdir(parents=True, exist_ok=True)
    with FileLock(str(path) + ".lock", timeout=5):
        previous, stored = read_online(root)
        if revision < previous:
            return previous, stored
        if revision == previous:
            if stored != keys:
                raise ValueError("相同时间的在线模型清单存在冲突")
            return previous, stored
        rows = [asdict(key) for key in sorted(keys, key=lambda k: (k.project_id, k.model_id, k.execution_digest))]
        atomic_json(path, {"asOfMicros": revision, "models": rows})
    return revision, keys
