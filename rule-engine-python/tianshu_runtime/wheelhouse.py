"""Operator-approved registries and project-scoped, content-addressed binary wheels."""

import email
import base64
import json
import os
import re
import shutil
import ssl
import stat
import tempfile
import time
import zipfile
from pathlib import Path, PurePosixPath
from urllib.error import URLError
from urllib.parse import unquote, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

from filelock import FileLock
from packaging.requirements import Requirement
from packaging.utils import canonicalize_name, parse_wheel_filename
from packaging.version import Version

from .artifacts import hash_file, safe_digest

MAX_WHEEL = 2 << 30
CPU_PROFILES = {
    "custom": [],
    "general-cpu": ["numpy==2.2.6", "pandas==2.3.3"],
    "torch-pyg-cpu": ["numpy==2.2.6", "pandas==2.3.3", "pydantic==2.11.7", "torch==2.5.1+cpu",
                      "torch-geometric==2.6.1", "torch-scatter==2.1.2+pt25cpu"],
}
SCATTER = {"linux_x86_64": "66d556de874e0e3d217a126ed6a3771e1c076311040fafa1a0347081983c15f4",
           "win_amd64": "25d081cae29b4425fdd55806d66b6b0de3576890d38e9d7a0ee805a49dd7d3d4"}


def scope(value):
    if not re.fullmatch(r"0|[1-9]\d{0,18}", str(value)) or int(value) > 2**63 - 1:
        raise ValueError("环境所属项目 ID 无效")
    return str(int(value))


def wheel_name(filename):
    if not isinstance(filename, str) or Path(filename).name != filename or any(ch in filename for ch in "/\\:"):
        raise ValueError("Wheel 文件名无效")
    return parse_wheel_filename(filename)


class Wheelhouse:
    def __init__(self, root, atomic_json):
        self.root = root
        self.write_json = atomic_json
        config = {}
        config_path = os.getenv("TIANSHU_PYTHON_SOURCES")
        if config_path:
            config = json.loads(Path(config_path).read_bytes())
        self.default_index = config.get("defaultIndex", os.getenv("TIANSHU_WHEEL_INDEX", "https://pypi.org/simple"))
        self.hosts = {"pypi.org", "files.pythonhosted.org", "download.pytorch.org", "download-r2.pytorch.org", "data.pyg.org"}
        self.indexes = {"pytorch-cpu": {"url": "https://download.pytorch.org/whl/cpu",
                                        "packages": ["torch", "torchvision", "torchaudio"]}}
        self.indexes.update(config.get("indexes", {}))
        self.routes = {}
        self.urls = set()
        self.credentials = {}
        for name, entry in [("default", {"url": self.default_index}), *self.indexes.items()]:
            if not re.fullmatch(r"[a-z][a-z0-9-]{0,47}", name):
                raise ValueError("受管索引名称无效")
            url = urlsplit(entry["url"])
            if (url.scheme != "https" or not url.hostname or url.username or url.password or url.query or url.fragment):
                raise ValueError("受管索引需使用不含凭据的 HTTPS 地址")
            self.urls.add(entry["url"].rstrip("/"))
            self.hosts.add(url.netloc.lower())
            entry_hosts = {url.netloc.lower(), *(host.lower() for host in entry.get("wheelHosts", []))}
            self.hosts.update(entry_hosts)
            auth_hosts = {url.netloc.lower(), *(h.lower() for h in entry.get("authHosts", []))}
            if not auth_hosts <= entry_hosts:
                raise ValueError("私有索引凭据只能发送至显式批准的 Wheel 主机")
            for host in auth_hosts:
                self.credentials[host] = name.upper().replace("-", "_")
            for package in entry.get("packages", []):
                package = canonicalize_name(package, validate=True)
                if package in self.routes:
                    raise ValueError("依赖有多个受管索引")
                self.routes[package] = name
        self.hosts.update(host.lower() for host in config.get("wheelHosts", []))

    def _url(self, link):
        url = urlsplit(link)
        if url.scheme != "https" or url.netloc.lower() not in self.hosts or url.username or url.password:
            raise ValueError("Wheel 下载目标不在受管 HTTPS 地址清单内")
        return url

    def authorize(self, request):
        host = self._url(request.full_url).netloc.lower()
        index = self.credentials.get(host)
        if index is not None:
            user = os.getenv(f"UV_INDEX_{index}_USERNAME")
            password = os.getenv(f"UV_INDEX_{index}_PASSWORD")
            if user and password:
                auth = base64.b64encode(f"{user}:{password}".encode()).decode("ascii")
                request.add_unredirected_header("Authorization", "Basic " + auth)
        return request

    def path(self, entry):
        wheel_name(entry["file"])
        return self.root / "wheels" / safe_digest(entry["sha256"]) / entry["file"]

    def fetch(self, entry, link, expected_size=None):
        self._url(link)
        target = self.path(entry)
        target.parent.mkdir(parents=True, exist_ok=True)
        validate = self._url
        authorize = self.authorize

        class SafeRedirect(HTTPRedirectHandler):
            def redirect_request(self, request, fp, code, msg, headers, newurl):
                validate(newurl)
                redirected = super().redirect_request(request, fp, code, msg, headers, newurl)
                return authorize(redirected) if redirected is not None else None

        with FileLock(str(target.parent / "fetch.lock")):
            if target.is_file() and hash_file(target) == entry["sha256"]:
                return target
            if os.environ.get("UV_OFFLINE", "").lower() in ("true", "1"):
                raise ValueError("离线 Wheel 缺失或摘要不符")
            with tempfile.TemporaryDirectory(dir=target.parent) as work:
                part = Path(work) / "wheel.part"
                # Only retry interrupted connections before receiving a body. Preserve the
                # connection budget and recheck each redirect and credential destination.
                deadline = time.monotonic() + 180
                for attempt in range(3):
                    request = Request(link, headers={"Accept-Encoding": "identity", "User-Agent": "tianshu-wheelhouse/1"})
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise TimeoutError("Wheel 下载连接超时")
                    try:
                        response = build_opener(SafeRedirect()).open(authorize(request), timeout=remaining)
                        break
                    except URLError as error:
                        if attempt == 2 or not isinstance(error.reason, (ssl.SSLEOFError, ConnectionResetError, ConnectionAbortedError)):
                            raise
                        time.sleep(0.25 * (attempt + 1))
                with response as remote, part.open("wb") as out:
                    header_length = remote.headers.get("Content-Length")
                    declared = int(header_length) if header_length is not None else None
                    if declared is not None and not 0 < declared <= MAX_WHEEL:
                        raise ValueError("Wheel 下载体积超限")
                    done = 0
                    while chunk := remote.read(1 << 20):
                        done += len(chunk)
                        if done > MAX_WHEEL or expected_size and done > expected_size:
                            raise ValueError("Wheel 体积或锁定长度不符")
                        out.write(chunk)
                if ((expected_size is not None and done != expected_size) or
                        (declared is not None and done != declared) or hash_file(part) != entry["sha256"]):
                    raise ValueError("下载的 Wheel 长度或摘要不符")
                part.replace(target)
        return target

    def store(self, path, expected=None):
        path = Path(path)
        name, version, _, tags = wheel_name(path.name)
        if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= MAX_WHEEL:
            raise ValueError("本地 Wheel 文件无效")
        digest = hash_file(path)
        if expected is not None and safe_digest(expected) != digest:
            raise ValueError("私有 Wheel 与批准摘要不符")
        with zipfile.ZipFile(path) as archive:
            files = archive.infolist()
            if len(files) > 100000 or sum(f.file_size for f in files) > 8 << 30:
                raise ValueError("Wheel 展开体积或文件数超限")
            for item in files:
                inside = PurePosixPath(item.filename)
                if ("\\" in item.filename or ":" in item.filename or inside.is_absolute() or ".." in inside.parts or
                        stat.S_ISLNK(item.external_attr >> 16)):
                    raise ValueError("Wheel 包含非法路径或链接")
            metas = [f for f in files if f.filename.count("/") == 1 and f.filename.endswith(".dist-info/METADATA")]
            if len(metas) != 1 or metas[0].file_size > 1 << 20:
                raise ValueError("Wheel 包元数据缺失或重复")
            meta = email.message_from_bytes(archive.read(metas[0]))
            if canonicalize_name(meta["Name"]) != name or Version(meta["Version"]) != version:
                raise ValueError("Wheel 文件名与包元数据不匹配")
            # Local-wheel metadata is executable supply-chain input only after operator approval.
            dependencies = meta.get_all("Requires-Dist", [])
            if any(Requirement(raw).url for raw in dependencies):
                raise ValueError("私有 Wheel 不可依赖未经批准的 URL")
        entry = {"name": name, "version": str(version), "file": path.name, "sha256": digest,
                 "tags": sorted(str(tag) for tag in tags)}
        if dependencies:
            entry["requiresDist"] = dependencies
        target = self.path(entry)
        target.parent.mkdir(parents=True, exist_ok=True)
        with FileLock(str(target.parent / "fetch.lock")):
            if not target.is_file() or hash_file(target) != digest:
                with tempfile.TemporaryDirectory(dir=target.parent) as work:
                    tmp = Path(work) / "copy"
                    shutil.copyfile(path, tmp)
                    if hash_file(tmp) != digest:
                        raise ValueError("Wheel 在登记时发生变更")
                    tmp.replace(target)
        return entry

    def register(self, project, path, expected=None):
        project = scope(project)
        entry = self.store(path, expected)
        if entry["name"] == "tianshu-model":
            raise ValueError("平台 SDK 由部署基座管理")
        record = self.root / "private" / project / (entry["file"] + ".json")
        record.parent.mkdir(parents=True, exist_ok=True)
        with FileLock(str(record) + ".lock"):
            if record.exists() and json.loads(record.read_bytes())["sha256"] != entry["sha256"]:
                raise ValueError("同名私有 Wheel 已绑定其他摘要，请提升版本")
            self.write_json(record, entry)
        return entry

    def private(self, project):
        records = []
        for owner in dict.fromkeys(["0", scope(project)]):
            for path in sorted((self.root / "private" / owner).glob("*.whl.json")):
                records.append({**json.loads(path.read_bytes()), "projectId": None if owner == "0" else int(owner)})
        return records

    def select_private(self, project, requirements, tags):
        records = self.private(project)
        constraints = {}
        result = {}
        queue = list(requirements)
        seen = set()
        while queue:
            req = queue.pop(0)
            if str(req) in seen:
                continue
            seen.add(str(req))
            if len(seen) > 2000:
                raise ValueError("私有 Wheel 依赖超过编译上限")
            name = canonicalize_name(req.name)
            candidates = [w for w in records if w["name"] == name]
            if not candidates:
                continue
            constraints.setdefault(name, []).append(req.specifier)
            choices = []
            for w in candidates:
                matched = [tags[t] for t in w["tags"] if t in tags]
                if matched and all(spec.contains(w["version"], prereleases=True) for spec in constraints[name]):
                    choices.append((Version(w["version"]), -min(matched), w))
            if not choices:
                raise ValueError(f"私有 Wheel 的版本或 ABI 不匹配 {name}")
            rank = max(c[:2] for c in choices)
            best = {c[2]["sha256"]: c[2] for c in choices if c[:2] == rank}
            if len(best) != 1:
                raise ValueError(f"私有 Wheel 二进制候选不唯一 {name}")
            result[name] = next(iter(best.values()))
            for raw in result[name].get("requiresDist", []):
                dep = Requirement(raw)
                if dep.marker is None or any(dep.marker.evaluate({"extra": extra}) for extra in req.extras | {""}):
                    queue.append(dep)
        return result
