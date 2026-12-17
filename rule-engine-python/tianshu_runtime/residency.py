"""保存同一部署各副本共享的在线版本清单，以 Java 端从 MySQL 取得的采集时间决定更新顺序。"""
from dataclasses import asdict
import json

from filelock import FileLock

from .environments import atomic_json
from .supervisor import ModelKey


def read_online(root):
    """服务启动或写入前，从共享目录 root 读取采集时间（微秒）和不可变的模型标识集合。无文件时返回零和空集合。"""
    path = root / "residency" / "online.json"
    if not path.is_file():
        return 0, frozenset()
    data = json.loads(path.read_bytes())
    return data["asOfMicros"], frozenset(ModelKey(**row) for row in data["models"])


def write_online(root, revision, keys):
    """按 root 下的文件锁串行更新清单。revision 为采集时间（微秒），keys 为该时刻应在线的完整模型集合。
    仅原子写入较新的清单，返回最终生效的时间和集合。同一时刻出现不同内容时抛出 ValueError。
    """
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
