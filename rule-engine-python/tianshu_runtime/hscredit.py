"""HSCredit 全量环境的版本选择与经过核对的纯 Python 依赖。"""

import base64
import hashlib
from pathlib import Path
import tarfile
import tempfile
import zipfile

from packaging.requirements import Requirement
from packaging.utils import canonicalize_name
from packaging.version import Version

from .package_versions import package_versions


# PyPI 的 pure-sasl 只有 py2 Wheel，autograd-gamma 未发布 Wheel。
# 仅从这两份固定摘要的发行归档读取指定模块和许可证，禁止执行 setup.py、解压目录或执行构建钩子。
_SOURCES = {
    "pure-sasl": ("0.6.2", "83/b7/a0d688f86c869073cc28c0640899394a1cf68a6d87ee78a09565e9037da6",
                  "53c1355f5da95e2b85b2cc9a6af435518edc20c81193faa0eea65fdc835138f4", 11617,
                  ("puresasl/__init__.py", "puresasl/client.py", "puresasl/mechanisms.py"),
                  "Provides-Extra: gssapi\nRequires-Dist: kerberos>=1.3.0; extra == 'gssapi' and sys_platform != 'win32'\n"
                  "Requires-Dist: winkerberos==0.7.0; extra == 'gssapi' and sys_platform == 'win32'\n"),
    "autograd-gamma": ("0.5.0", "85/ae/7f2031ea76140444b2453fa139041e5afd4a09fc5300cfefeb1103291f80",
                       "f27abb7b8bb9cffc8badcbf59f3fe44a9db39e124ecacf1992b6d952934ac9c4", 3952,
                       ("autograd_gamma/__init__.py",), "Requires-Dist: autograd>=1.2.0\nRequires-Dist: scipy>=1.2.0\n"),
}


def pin_latest(envs, project, requirements):
    """在首次构建时固定最高稳定版本，解析失败也不退回功能较少的旧版。"""
    if not any(line.lower() == "hscredit[all]" for line in requirements):
        return requirements
    versions = package_versions(envs, project, "hscredit", building=True)
    latest = next((v for v in versions if not Version(v).is_prerelease), None)
    if not latest:
        raise ValueError("受管源中没有适配当前 Python 的 hscredit 稳定版 Wheel")
    return sorted({f"hscredit[all]=={latest}" if line.lower() == "hscredit[all]" else line for line in requirements})


def _pure_wheel(store, name):
    """生成可重复的 py3 Wheel，与登记的私有包共用元数据、路径和内容验证。"""
    version, prefix, digest, size, modules, metadata = _SOURCES[name]
    stem = f"{name}-{version}"
    filename = stem + ".tar.gz"
    path = store.root / "sources" / digest / filename
    store._fetch_verified(path, f"https://files.pythonhosted.org/packages/{prefix}/{filename}", digest, size)
    wheel = name.replace("-", "_") + "-" + version
    dist = wheel + ".dist-info"
    with tarfile.open(path, "r:gz") as archive:
        files = {module: archive.extractfile(f"{stem}/{module}").read() for module in modules}
        files[dist + "/LICENSE"] = archive.extractfile(stem + "/LICENSE").read()
    files[dist + "/METADATA"] = (f"Metadata-Version: 2.2\nName: {name}\nVersion: {version}\nLicense: MIT\n" + metadata).encode()
    files[dist + "/WHEEL"] = b"Wheel-Version: 1.0\nRoot-Is-Purelib: true\nTag: py3-none-any\n"
    records = []
    for filename, blob in files.items():
        value = base64.urlsafe_b64encode(hashlib.sha256(blob).digest()).rstrip(b"=").decode()
        records.append(f"{filename},sha256={value},{len(blob)}\n")
    files[dist + "/RECORD"] = ("".join(records) + f"{dist}/RECORD,,\n").encode()
    with tempfile.TemporaryDirectory(dir=store.root) as work:
        output = Path(work) / (wheel + "-py3-none-any.whl")
        with zipfile.ZipFile(output, "w") as target:
            for filename, blob in files.items():
                item = zipfile.ZipInfo(filename)
                item.create_system = 3
                item.external_attr = 0o100644 << 16
                target.writestr(item, blob)
        return store.store(output)


def add_compatibility_wheels(envs, project, parsed, selected, *, locked=None):
    """仅对全量环境补齐缺失的 Wheel，优先使用项目批准的包，企业源不回退到公网。"""
    if not any(canonicalize_name(req.name) == "hscredit" and "all" in req.extras
               and (req.marker is None or req.marker.evaluate()) for req in parsed):
        return
    store = envs.store
    for name in _SOURCES:
        if name in selected:
            continue
        private = store.select_private(project, [Requirement(name)], envs.tags)
        if name in private:
            selected[name] = private[name]
        elif store.default_index.rstrip("/") == "https://pypi.org/simple" and name not in store.routes:
            if locked is not None and locked.get(name) != _SOURCES[name][0]:
                raise ValueError(f"迁移锁定版本与受管兼容 Wheel {name} 不一致")
            selected[name] = _pure_wheel(store, name)
