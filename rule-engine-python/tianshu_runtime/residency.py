"""保存同一部署各副本共享的在线版本清单，以 Java 端从 MySQL 取得的采集时间决定更新顺序。"""
from dataclasses import asdict
import json

from filelock import FileLock

from .environments import atomic_json
from .supervisor import ModelKey


def read_online(root):
    """服务启动或更新清单前，从共享目录读取采集时间和完整版本集合。文件缺失时使用初始状态，JSON 损坏或版本字段不完整时将异常交给调用方。

    输入参数
        root (pathlib.Path) 当前部署的共享状态根目录，在线清单位于其下的 residency/online.json。

    返回值
        tuple[int, frozenset[ModelKey]] 第一项是采集时间戳，单位微秒，第二项是去重后的模型版本键集合。尚无文件时返回零和空集合。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.residency import read_online

        with TemporaryDirectory() as state:
            revision, models = read_online(Path(state))
            assert revision == 0 and not models
    """
    path = root / "residency" / "online.json"
    if not path.is_file():
        return 0, frozenset()
    data = json.loads(path.read_bytes())
    return data["asOfMicros"], frozenset(ModelKey(**row) for row in data["models"])


def write_online(root, revision, keys):
    """用文件锁串行处理多副本提交的清单。仅原子写入采集时间更晚的完整集合，旧清单不会覆盖新状态。
    采集时间非正或相同时间对应不同内容时抛出 ValueError，获取共享锁最多等待 5 秒。

    输入参数
        root (pathlib.Path) 当前部署的共享状态根目录，在线清单位于其下的 residency/online.json。
        revision (int) MySQL 采集完整清单时记录的正整数时间戳，单位微秒，用于决定跨副本更新顺序。
        keys (frozenset[ModelKey]) 该时刻应常驻的全部版本键，空集合表示无常驻要求，不能只传增量。

    返回值
        tuple[int, frozenset[ModelKey]] 最终生效的采集时间与模型集合。请求较旧或内容重复时返回已经保存的版本。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.residency import write_online

        # 在临时目录模拟两次采集，验证迟到的旧清单不会覆盖较新的记录。
        with TemporaryDirectory() as state:
            root = Path(state)
            write_online(root, 1_700_000_000_000_002, frozenset())
            revision, models = write_online(root, 1_700_000_000_000_001, frozenset())
            assert revision == 1_700_000_000_000_002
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
