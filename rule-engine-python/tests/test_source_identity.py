"""核对补充中文说明前后的冻结执行身份，以及修改可执行代码后的版本隔离。"""

from pathlib import Path
import shutil
import zipfile

import pytest

from tianshu import build_backend
from tianshu_runtime import server
from tianshu_runtime.artifacts import encoded, hash_file, hashed


def test_frozen_sdk_wheel_preserves_the_original_bytes_and_detects_code_changes(tmp_path, monkeypatch):
    """在临时目录构建 SDK，核对原始 Wheel 和包内源码摘要，再修改 SDK 可执行语句验证构建不会沿用旧内容。"""
    sdk = Path(build_backend.__file__).parent
    for filename in ("__init__.py", "pyproject.toml"):
        shutil.copyfile(sdk / filename, tmp_path / filename)
    monkeypatch.setattr(build_backend, "__file__", str(tmp_path / "build_backend.py"))
    source = tmp_path / "__init__.py"
    original = source.read_bytes().replace(b"\r\n", b"\n")
    source.write_bytes(original.replace(b"\n", b"\r\n"))
    wheel = tmp_path / build_backend.build_wheel(tmp_path)
    before = hash_file(wheel)
    assert before == "8d23c637c4afb360582b03fb0d3c46afe2e0697a4d23f5cc6efa026221c21e96"
    with zipfile.ZipFile(wheel) as archive:
        assert hashed(archive.read("tianshu/__init__.py")) == "f0d989e21477545ed91396f80aa1ee290530a4d2a8eb0c94a980cb6683e234b0"

    edited = original + b'\nEXTRA_FEATURE = """a new value"""\n'
    source.write_bytes(edited)
    updated = tmp_path / build_backend.build_wheel(tmp_path)
    assert hash_file(updated) != before
    with zipfile.ZipFile(updated) as archive:
        assert archive.read("tianshu/__init__.py") == edited


@pytest.mark.parametrize("module", ["worker", "wire", "schema", "contract"])
def test_frozen_worker_uses_the_original_revision_only_for_the_documented_sources(tmp_path, module):
    """逐一修改 module 对应的 Worker 文件，验证仅经核对的文档修订可复用旧版本，其他内容仍按四文件计算完整摘要。"""
    sources = Path(server.__file__).parent
    files = {}
    for name in ("contract.py", "schema.py", "wire.py", "worker.py"):
        raw = (sources / name).read_bytes().replace(b"\r\n", b"\n")
        (tmp_path / name).write_bytes(raw.replace(b"\n", b"\r\n"))
        files[name] = raw
    assert server.worker_revision(tmp_path) == "7dee3bc29ce50ec0df043f51f4b493dabd1db464029a6ecdcf007d235be686f6"
    name = module + ".py"
    files[name] += b'\nMODEL_MODE = """new\nvalue"""\n'
    (tmp_path / name).write_bytes(files[name])
    expected = hashed(encoded([(name, hashed(raw)) for name, raw in files.items()]))
    assert server.worker_revision(tmp_path) == expected
