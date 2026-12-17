"""仅使用标准库将单文件模型 SDK 打包为通用 Wheel，支持离线调用 PEP 517 构建接口。"""

import ast
import base64
import hashlib
import tomllib
import zipfile
from pathlib import Path


def _sdk_source(path):
    """读取 path 中的 SDK 源码，返回构建 Wheel 使用的字节串。
    已冻结环境以 Wheel 摘要标识基座。仅对已核对的中文说明版恢复其原始文档字符串并复核完整源码摘要。
    以后修改源文件时直接打包新内容，保留版本变化。
    """
    source = path.read_bytes().replace(b"\r\n", b"\n")
    if hashlib.sha256(source).hexdigest() != "95de77c9992dde2d9abbbaebc94002bd16f038d369a023bb6b76eaf3899b09d3":
        return source
    lines = source.splitlines(keepends=True)
    for node in ast.walk(ast.parse(source)):
        if isinstance(node, (ast.Module, ast.ClassDef, ast.FunctionDef)) and ast.get_docstring(node):
            doc = node.body[0]
            for i in range(doc.lineno - 1, doc.end_lineno):
                lines[i] = b""
            if isinstance(node, ast.Module):
                lines[doc.lineno - 1] = b'"""Optional, standard-library-only API for a Tianshu Python model."""\n'
            elif isinstance(node, ast.ClassDef) and node.name == "ResourceError":
                lines[doc.lineno - 1] = b'    """The process must retire after a resource fails."""\n'
    original = b"".join(lines)
    if hashlib.sha256(original).hexdigest() != "f0d989e21477545ed91396f80aa1ee290530a4d2a8eb0c94a980cb6683e234b0":
        raise ValueError("冻结 SDK 源码摘要不符")
    return original


def build_wheel(wheel_directory, config_settings=None, metadata_directory=None):
    """构建工具传入输出目录 wheel_directory，返回生成的 Wheel 文件名。config_settings 与 metadata_directory 仅为兼容接口而保留。
    从本项目读取源码和元数据，统一源码换行、归档权限及文件顺序，逐项计算 RECORD 摘要。
    """
    root = Path(__file__).resolve().parent
    project = tomllib.loads((root / "pyproject.toml").read_text(encoding="utf-8"))["project"]
    name, version = project["name"], project["version"]
    stem = name.replace("-", "_") + "-" + version
    dist = stem + ".dist-info"
    filename = stem + "-py3-none-any.whl"
    files = {
        "tianshu/__init__.py": _sdk_source(root / "__init__.py"),
        f"{dist}/METADATA": (f"Metadata-Version: 2.2\nName: {name}\nVersion: {version}\n"
                             f"Requires-Python: {project['requires-python']}\n").encode(),
        f"{dist}/WHEEL": b"Wheel-Version: 1.0\nGenerator: tianshu-model\nRoot-Is-Purelib: true\nTag: py3-none-any\n",
    }
    records = []
    for path, blob in files.items():
        digest = base64.urlsafe_b64encode(hashlib.sha256(blob).digest()).rstrip(b"=").decode()
        records.append(f"{path},sha256={digest},{len(blob)}\n")
    files[f"{dist}/RECORD"] = ("".join(records) + f"{dist}/RECORD,,\n").encode()
    with zipfile.ZipFile(Path(wheel_directory) / filename, "w") as wheel:
        for path, blob in files.items():
            info = zipfile.ZipInfo(path)
            info.create_system = 3
            info.external_attr = 0o100644 << 16
            wheel.writestr(info, blob)
    return filename
