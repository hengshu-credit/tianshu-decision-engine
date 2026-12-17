"""仅使用标准库将单文件模型 SDK 打包为通用 Wheel，支持离线调用 PEP 517 构建接口。"""

import ast
import base64
import hashlib
import tomllib
import zipfile
from pathlib import Path


def _sdk_source(path):
    """读取 SDK 单文件源码，统一换行，生成参与 Wheel 构建的字节。
    冻结环境以安装包摘要标识基座。仅对已核验的纯说明修订还原历史文档字符串并复核原始摘要。
    其他修订使用修改后的完整内容，不能沿用原执行身份。

    输入参数
        path (pathlib.Path) 模型 SDK 的 __init__.py 路径，调用进程需要有读取权限。

    返回值
        bytes 以 LF 换行的待打包源码。兼容处理无法还原已确认的原始内容时抛出 ValueError。

    使用示例
        from pathlib import Path
        from tianshu import build_backend

        source = Path(build_backend.__file__).with_name("__init__.py")
        payload = build_backend._sdk_source(source)
        assert b"def model(" in payload
    """
    source = path.read_bytes().replace(b"\r\n", b"\n")
    if hashlib.sha256(source).hexdigest() not in (
        "95de77c9992dde2d9abbbaebc94002bd16f038d369a023bb6b76eaf3899b09d3",
        "d67a86c855b961ff2852b63d6fd3b26e28419f7daea03c0368858d4b6fc6ca37",
    ):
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
    """执行 PEP 517 的单文件 SDK 构建。读取同目录的 pyproject.toml 和 SDK 源码，
    按固定顺序打包并计算 RECORD。相同版本的同名 Wheel 会被覆盖，建议使用独立输出目录。

    输入参数
        wheel_directory (str | pathlib.Path) 已存在且可写的产物目录。
        config_settings (dict | None) 构建前端传入的可选配置，此后端不读取，默认 None。
        metadata_directory (str | pathlib.Path | None) 可选的预生成元数据目录。此后端直接生成元数据，默认 None。

    返回值
        str 生成的 Wheel 文件名。需要完整路径时与 wheel_directory 拼接。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from zipfile import ZipFile
        from tianshu.build_backend import build_wheel

        with TemporaryDirectory() as output:
            filename = build_wheel(output)
            with ZipFile(Path(output) / filename) as package:
                assert "tianshu/__init__.py" in package.namelist()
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
