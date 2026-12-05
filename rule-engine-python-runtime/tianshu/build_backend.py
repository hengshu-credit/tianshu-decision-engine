"""PEP 517 backend for the single-file, dependency-free SDK, including offline builds."""

import base64
import hashlib
import tomllib
import zipfile
from pathlib import Path


def build_wheel(wheel_directory, config_settings=None, metadata_directory=None):
    root = Path(__file__).resolve().parent
    project = tomllib.loads((root / "pyproject.toml").read_text(encoding="utf-8"))["project"]
    name, version = project["name"], project["version"]
    stem = name.replace("-", "_") + "-" + version
    dist = stem + ".dist-info"
    filename = stem + "-py3-none-any.whl"
    files = {
        "tianshu/__init__.py": (root / "__init__.py").read_bytes().replace(b"\r\n", b"\n"),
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
