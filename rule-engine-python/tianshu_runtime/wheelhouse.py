"""按运维批准的软件源和项目归属管理二进制 Wheel，下载与离线安装共用按摘要定位的文件。"""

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
from urllib.request import HTTPRedirectHandler, HTTPSHandler, Request, build_opener

from filelock import FileLock
from packaging.requirements import Requirement
from packaging.utils import canonicalize_name, parse_wheel_filename
from packaging.version import Version

from .artifacts import hash_file, safe_digest
from .devices import CUDA_INDEX, PROFILES, TORCH_PACKAGES, TORCH_SUFFIX

MAX_WHEEL = 2 << 30
SCATTER = {"linux_x86_64": "66d556de874e0e3d217a126ed6a3771e1c076311040fafa1a0347081983c15f4",
           "win_amd64": "25d081cae29b4425fdd55806d66b6b0de3576890d38e9d7a0ee805a49dd7d3d4"}


def offline():
    """软件源查询、下载和启动任务沿用传给 uv 的离线开关。"""
    return os.getenv("UV_OFFLINE", "").lower() in ("true", "1")


def scope(value):
    """把项目归属校验为规范的非负整数，拒绝带前导零、非十进制或超过有符号 64 位上限的标识。非法输入抛出 ValueError。

    输入参数
        value (int | str) 项目主键，0 表示可供所有项目使用的全局登记。

    返回值
        str 用于定位项目登记子目录的十进制主键文本。

    使用示例
        from tianshu_runtime.wheelhouse import scope
        assert scope(11) == "11"
        assert scope("0") == "0"
    """
    if not re.fullmatch(r"0|[1-9]\d{0,18}", str(value)) or int(value) > 2**63 - 1:
        raise ValueError("环境所属项目 ID 无效")
    return str(int(value))


def wheel_name(filename):
    """校验 Wheel 文件名，拒绝目录、路径分隔符及非法包名，随后按 Wheel 命名约定解析版本与兼容性信息。

    输入参数
        filename (str) 仅含文件名的 .whl 名称，不含本地路径或下载 URL。

    返回值
        tuple[str, Version, tuple, frozenset[Tag]] 依次为规范包名、版本对象、构建标记和兼容标签。无构建标记时第三项为空元组。

    使用示例
        from tianshu_runtime.wheelhouse import wheel_name
        name, version, build, tags = wheel_name("example_weights-1.0-py3-none-any.whl")
        assert (name, str(version), build) == ("example-weights", "1.0", ())
        assert "py3-none-any" in {str(tag) for tag in tags}
    """
    if not isinstance(filename, str) or Path(filename).name != filename or any(ch in filename for ch in "/\\:"):
        raise ValueError("Wheel 文件名无效")
    return parse_wheel_filename(filename)


class Wheelhouse:
    """管理受管索引与项目批准的私有 Wheel。构建环境时先从可见的本地包中选择候选，再按锁文件获取其余依赖。
    下载文件按 SHA-256 寻址，项目可用范围另由登记记录决定。

    输入参数
        root (pathlib.Path) 共享仓库的根目录，wheels 按内容摘要存储文件，private 按项目存储批准记录。
        atomic_json (Callable[[pathlib.Path, dict], None]) 登记时将元数据原子写入目标路径的回调，参数顺序为路径、记录。

    返回值
        Wheelhouse 带批准来源、主机认证策略和项目登记能力的仓库实例。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.environments import atomic_json
        from tianshu_runtime.wheelhouse import Wheelhouse
        with TemporaryDirectory() as temp:
            store = Wheelhouse(Path(temp), atomic_json)
            assert store.private(11) == []
    """
    def __init__(self, root, atomic_json):
        """读取部署配置 TIANSHU_PYTHON_SOURCES 或默认索引，建立包名路由、下载主机清单及可接收认证头的主机清单。
        拒绝带内嵌凭据的索引、超出下载范围的认证主机和重复包名路由。

        输入参数
            root (pathlib.Path) 共享仓库的根目录，wheels 按内容摘要存储文件，private 按项目存储批准记录。
            atomic_json (Callable[[pathlib.Path, dict], None]) 登记时将元数据原子写入目标路径的回调，参数顺序为路径、记录。

        返回值
            None 初始化索引、路由和凭据环境变量标识，实例化本身不会向软件源发出请求。

        使用示例
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                assert store.default_index.startswith("https://")
        """
        self.root = root
        self.write_json = atomic_json
        self.trusted_host = ''
        config = {}
        config_path = os.getenv("TIANSHU_PYTHON_SOURCES")
        if config_path:
            config = json.loads(Path(config_path).read_bytes())
        self.default_index = config.get("defaultIndex", os.getenv("TIANSHU_WHEEL_INDEX", "https://pypi.org/simple"))
        self.hosts = {"pypi.org", "files.pythonhosted.org", "download.pytorch.org", "download-r2.pytorch.org", "data.pyg.org"}
        self.indexes = {"pytorch-cpu": {"url": "https://download.pytorch.org/whl/cpu", "packages": TORCH_PACKAGES},
                        CUDA_INDEX: {"url": "https://download.pytorch.org/whl/cu128", "packages": []}}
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
        """在初始下载或跟随重定向之前核对 HTTPS 协议、目标主机和 URL 内的凭据。任何不受信目标都会触发 ValueError。

        输入参数
            link (str) 锁文件中的完整下载地址或下一次重定向地址。

        返回值
            urllib.parse.SplitResult 已通过检查的地址组件，可读取 netloc 与 path。

        使用示例
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                url = store._url("https://files.pythonhosted.org/example-1-py3-none-any.whl")
                assert url.hostname == "files.pythonhosted.org"
        """
        url = urlsplit(link)
        trusted_http = (url.scheme == "http" and self.default_index.startswith("http://")
                        and url.netloc.lower() == self.trusted_host)
        if (url.scheme != "https" and not trusted_http) or url.netloc.lower() not in self.hosts or url.username or url.password:
            raise ValueError("Wheel 下载目标不在受管 HTTPS 地址清单内")
        return url

    def tls_handlers(self):
        """仅对当前索引明确指定的主机放宽证书校验，跳转至其他主机仍执行完整 TLS 验证。"""
        trusted = self.trusted_host
        if not trusted:
            return []

        class SelectedHostTLS(HTTPSHandler):
            def https_open(self, req):
                if urlsplit(req.full_url).netloc.lower() != trusted:
                    return super().https_open(req)
                context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                context.check_hostname = False
                context.verify_mode = ssl.CERT_NONE
                return HTTPSHandler(context=context).https_open(req)

        return [SelectedHostTLS()]

    def authorize(self, request):
        """先验证目标地址，再为明确获准的主机选择对应索引。仅在用户名与密码同时存在时设置不随重定向转发的认证头。

        输入参数
            request (urllib.request.Request) 尚未发出的请求，认证信息以该请求的目标主机为准。

        返回值
            urllib.request.Request 原请求实例，可能已原地增加 Authorization 头。此方法不发送请求。

        使用示例
            # 仅检查请求对象，不打印头部或实际发起连接。
            from urllib.request import Request
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                request = Request("https://files.pythonhosted.org/example-1-py3-none-any.whl")
                assert store.authorize(request) is request
        """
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
        """校验文件名和摘要格式并拼出制品位置。该步骤不创建目录、读取文件或校验磁盘内容。

        输入参数
            entry (dict[str, str]) 包含 file 和 sha256 的文件记录，分别为合法 Wheel 文件名和 64 位十六进制内容摘要。

        返回值
            pathlib.Path 仓库根目录下按摘要分层的 Wheel 路径，目标可能尚不存在。

        使用示例
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                entry = {"file": "example-1-py3-none-any.whl", "sha256": "a" * 64}
                path = store.path(entry)
                assert path.parent.name == entry["sha256"] and path.name == entry["file"]
        """
        wheel_name(entry["file"])
        return self.root / "wheels" / safe_digest(entry["sha256"]) / entry["file"]

    def fetch(self, entry, link, expected_size=None):
        """在摘要目录加锁，直接复用内容哈希正确的缓存。缓存缺失时向批准的 HTTPS 来源下载并原子发布，核对长度与 SHA-256。
        离线模式禁止补下载。只有接收响应体前遇到指定的断连异常才重试，最多尝试三次，共用 180 秒连接预算。

        输入参数
            entry (dict[str, str]) 包含 file 和 sha256 的文件记录，分别为合法 Wheel 文件名和 64 位十六进制内容摘要。
            link (str) 经运维允许的 HTTPS 下载地址，每次重定向都要重新校验。
            expected_size (int | None) 锁文件中的字节数。通常上限为 2 GiB，官方 CUDA Torch 包为 4 GiB。

        返回值
            pathlib.Path 缓存中已核验的文件路径。长度、摘要不符或离线缓存不可用时抛出 ValueError。

        使用示例
            # 只演示下载校验。模拟响应写入临时缓存，不连接外部主机，不安装文件。
            import hashlib
            import io
            import os
            from unittest.mock import patch
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                payload = b"wheel"
                entry = {"file": "example-1-py3-none-any.whl", "sha256": hashlib.sha256(payload).hexdigest()}
                url = "https://files.pythonhosted.org/" + entry["file"]
                response = io.BytesIO(payload)
                response.headers = {"Content-Length": str(len(payload))}
                with patch.dict(os.environ, UV_OFFLINE="0"), patch("tianshu_runtime.wheelhouse.build_opener") as opener:
                    opener.return_value.open.return_value = response
                    path = store.fetch(entry, url, expected_size=len(payload))
                assert path.read_bytes() == payload
        """
        url = self._url(link)
        target = self.path(entry)
        # Windows CUDA 版 Torch 含原生库，单个官方 Wheel 已超过 2 GiB。
        cuda_torch = (url.hostname in {"download.pytorch.org", "download-r2.pytorch.org"}
                      and url.path.startswith("/whl/cu128/torch-") and entry["file"].startswith("torch-")
                      and "+cu128-" in entry["file"])
        return self._fetch_verified(target, link, entry["sha256"], expected_size, limit=4 << 30 if cuda_torch else MAX_WHEEL)

    def _fetch_verified(self, target, link, digest, expected_size, *, limit=MAX_WHEEL):
        """在受管主机白名单中下载到已确定的缓存路径，只有长度与摘要均通过才原子落盘。"""
        self._url(link)
        target.parent.mkdir(parents=True, exist_ok=True)
        validate = self._url
        authorize = self.authorize

        class SafeRedirect(HTTPRedirectHandler):
            """由 fetch 在每次取件时创建的 urllib 重定向处理器。通过外层绑定的校验器和授权函数，对每次跳转按新目标复核来源与凭据。

            输入参数
                无

            返回值
                SafeRedirect 当前下载使用的处理器实例，由 build_opener 注册，随本次 fetch 使用。

            使用示例
                # 用模拟响应调用 fetch，取得实际注册的局部处理器，不发出网络请求。
                import hashlib
                import io
                import os
                from unittest.mock import patch
                from urllib.request import HTTPRedirectHandler
                from pathlib import Path
                from tempfile import TemporaryDirectory
                from tianshu_runtime.environments import atomic_json
                from tianshu_runtime.wheelhouse import Wheelhouse
                with TemporaryDirectory() as temp:
                    store = Wheelhouse(Path(temp), atomic_json)
                    payload = b"wheel"
                    entry = {"file": "example-1-py3-none-any.whl", "sha256": hashlib.sha256(payload).hexdigest()}
                    url = "https://files.pythonhosted.org/" + entry["file"]
                    response = io.BytesIO(payload)
                    response.headers = {"Content-Length": str(len(payload))}
                    with patch.dict(os.environ, UV_OFFLINE="0"), patch("tianshu_runtime.wheelhouse.build_opener") as opener:
                        opener.return_value.open.return_value = response
                        path = store.fetch(entry, url, expected_size=len(payload))
                    handler = opener.call_args.args[0]
                    assert isinstance(handler, HTTPRedirectHandler)
            """
            def redirect_request(self, request, fp, code, msg, headers, newurl):
                """重定向时先验证新地址，再由标准库判断是否允许跳转。若可继续，则按新主机重新附加允许的认证信息，避免沿用原站凭据。

                输入参数
                    request (urllib.request.Request) 引发跳转的原始请求。
                    fp (BinaryIO) urllib 提供的原响应流，供父类处理跳转或报告协议错误。
                    code (int) 重定向 HTTP 状态码，例如 302。
                    msg (str) 响应状态说明。
                    headers (http.client.HTTPMessage) 原响应头。
                    newurl (str) 即将访问的完整目标地址，须满足仓库下载策略。

                返回值
                    urllib.request.Request | None 父类允许跳转时返回按目标授权的新请求，否则沿用父类结果。未批准的目标会抛出 ValueError。

                使用示例
                    # 用模拟响应取得嵌套处理器，再构造一次跳转。不会连接网络或发送凭据。
                    import hashlib
                    import io
                    import os
                    from unittest.mock import patch
                    from http.client import HTTPMessage
                    from urllib.request import Request
                    from pathlib import Path
                    from tempfile import TemporaryDirectory
                    from tianshu_runtime.environments import atomic_json
                    from tianshu_runtime.wheelhouse import Wheelhouse
                    with TemporaryDirectory() as temp:
                        store = Wheelhouse(Path(temp), atomic_json)
                        payload = b"wheel"
                        entry = {"file": "example-1-py3-none-any.whl", "sha256": hashlib.sha256(payload).hexdigest()}
                        url = "https://files.pythonhosted.org/" + entry["file"]
                        response = io.BytesIO(payload)
                        response.headers = {"Content-Length": str(len(payload))}
                        with patch.dict(os.environ, UV_OFFLINE="0"), patch("tianshu_runtime.wheelhouse.build_opener") as opener:
                            opener.return_value.open.return_value = response
                            path = store.fetch(entry, url, expected_size=len(payload))
                        handler = opener.call_args.args[0]
                        target = "https://pypi.org/" + entry["file"]
                        next_request = handler.redirect_request(Request(url), io.BytesIO(), 302, "Found", HTTPMessage(), target)
                        assert next_request.full_url == target
                """
                validate(newurl)
                redirected = super().redirect_request(request, fp, code, msg, headers, newurl)
                return authorize(redirected) if redirected is not None else None

        with FileLock(str(target.parent / "fetch.lock")):
            if target.is_file() and hash_file(target) == digest:
                return target
            if offline():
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
                        response = build_opener(SafeRedirect(), *self.tls_handlers()).open(authorize(request), timeout=remaining)
                        break
                    except URLError as error:
                        if attempt == 2 or not isinstance(error.reason, (ssl.SSLEOFError, ConnectionResetError, ConnectionAbortedError)):
                            raise
                        time.sleep(0.25 * (attempt + 1))
                with response as remote, part.open("wb") as out:
                    header_length = remote.headers.get("Content-Length")
                    declared = int(header_length) if header_length is not None else None
                    if declared is not None and not 0 < declared <= limit:
                        raise ValueError("Wheel 下载体积超限")
                    done = 0
                    while chunk := remote.read(1 << 20):
                        done += len(chunk)
                        if done > limit or expected_size and done > expected_size:
                            raise ValueError("Wheel 体积或锁定长度不符")
                        out.write(chunk)
                if ((expected_size is not None and done != expected_size) or
                        (declared is not None and done != declared) or hash_file(part) != digest):
                    raise ValueError("下载的 Wheel 长度或摘要不符")
                part.replace(target)
        return target

    def store(self, path, expected=None):
        """检查文件、批准摘要、ZIP 条目、包名版本和依赖来源，再按内容摘要写入缓存。存在路径越界、链接、元数据矛盾或直接 URL 依赖时拒绝入库。

        输入参数
            path (str | pathlib.Path) 本地的普通 Wheel 文件，不能是符号链接，文件大小上限为 2 GiB。
            expected (str | None) 可信渠道批准的 SHA-256 十六进制摘要，省略时仅记录内容实际摘要。

        返回值
            dict[str, object] 含 name、version、file、sha256、tags 和可选 requiresDist 的文件记录。此处尚未授予项目使用权限。

        使用示例
            # APPROVED_WHEEL 指向已审核的非 SDK 文件，APPROVED_SHA256 为独立批准的摘要，仅写入临时仓库。
            import os
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                row = store.store(os.environ["APPROVED_WHEEL"], os.environ["APPROVED_SHA256"])
                assert store.path(row).is_file() and store.private(11) == []
        """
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
        """先核验并存储 Wheel，再按归属范围写入批准记录。拒绝把平台 SDK 当成私有依赖，已登记的同名文件不能改绑其他内容。

        输入参数
            project (int | str) 项目数字主键或十进制文本，0 表示全局。
            path (str | pathlib.Path) 本地的普通 Wheel 文件，不能是符号链接，文件大小上限为 2 GiB。
            expected (str | None) 可信渠道批准的 SHA-256 十六进制摘要，省略时仅记录内容实际摘要。

        返回值
            dict[str, object] 已登记的文件元数据。同一项目用相同文件及摘要重复登记时可复用原内容。

        使用示例
            # APPROVED_WHEEL 指向已审核的非 SDK 文件，APPROVED_SHA256 为独立批准的摘要，仅写入临时仓库。
            import os
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                row = store.register(11, os.environ["APPROVED_WHEEL"], os.environ["APPROVED_SHA256"])
                assert store.private(11)[0]["sha256"] == row["sha256"]
                assert not store.private(12)
        """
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
        """按项目范围读取全局和本项目的私有 Wheel 记录，同一范围内按文件名称排序，不发起下载或安装。

        输入参数
            project (int | str) 项目数字主键或十进制文本，0 表示全局。

        返回值
            list[dict[str, object]] 先全局、后本项目的元数据记录。全局记录的 projectId 为 None，项目记录保留对应的整数主键。

        使用示例
            # APPROVED_WHEEL 指向已审核的非 SDK 文件，APPROVED_SHA256 为独立批准的摘要，仅写入临时仓库。
            import os
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                store.register(0, os.environ["APPROVED_WHEEL"], os.environ["APPROVED_SHA256"])
                assert store.private(11)[0]["projectId"] is None
        """
        records = []
        for owner in dict.fromkeys(["0", scope(project)]):
            for path in sorted((self.root / "private" / owner).glob("*.whl.json")):
                records.append({**json.loads(path.read_bytes()), "projectId": None if owner == "0" else int(owner)})
        return records

    def select_private(self, project, requirements, tags, *, profile="custom", locked=None):
        """在已批准的包中按版本约束和平台优先级选取候选，并递归处理适用的依赖。无本地候选时交给索引继续解析。
        内置模板固定的包只考虑匹配模板和平台的候选。其他私有包若版本或 ABI 不符仍拒绝解析。

        输入参数
            project (int | str) 项目数字主键或十进制文本，0 表示全局。
            requirements (Iterable[packaging.requirements.Requirement]) 解析完成的依赖要求，包含版本、可选扩展和条件标记。
            tags (dict[str, int]) 目标解释器的兼容标签与优先序号，数值越小越优先。
            profile (str) 构建模板，自定义环境没有平台预设依赖。
            locked (dict[str, str] | None) 迁移时已核验的包名到精确版本映射。

        返回值
            dict[str, dict[str, object]] 按规范包名索引的获选文件记录，同一版本优先选择标签排名靠前的文件。

        使用示例
            # APPROVED_WHEEL 指向已审核的非 SDK 文件，APPROVED_SHA256 为独立批准的摘要，仅写入临时仓库。
            import os
            from packaging.requirements import Requirement
            from packaging.tags import sys_tags
            # 选用与当前解释器兼容且无其他私有依赖的已审核文件。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import atomic_json
            from tianshu_runtime.wheelhouse import Wheelhouse
            with TemporaryDirectory() as temp:
                store = Wheelhouse(Path(temp), atomic_json)
                row = store.register(11, os.environ["APPROVED_WHEEL"], os.environ["APPROVED_SHA256"])
                requirements = [Requirement(row["name"] + "==" + row["version"])]
                tags = {str(tag): i for i, tag in enumerate(sys_tags())}
                selected = store.select_private(11, requirements, tags)
                assert selected[row["name"]]["sha256"] == row["sha256"]
        """
        records = self.private(project)
        # 先排除与模板冲突的本地包，避免按声明顺序误选旧版本并引入其传递依赖。
        pins = {canonicalize_name(req.name): req.specifier for req in map(Requirement, PROFILES[profile])}
        records = [w for w in records if w["name"] not in pins or
                   (pins[w["name"]].contains(w["version"], prereleases=True) and any(t in tags for t in w["tags"]))]
        constraints = {}
        result = {}
        # 先锁定可见的私有 Wheel 再递归，避免先选新版并把它的依赖带入旧版。=== 也排除不同的本地后缀。
        fixed = []
        if locked is not None:
            names = sorted(locked.keys() & {w["name"] for w in records})
            fixed = [Requirement(f"{name}==={locked[name]}") for name in names]
        queue = fixed + list(requirements)
        seen = set()
        while queue:
            req = queue.pop(0)
            if str(req) in seen:
                continue
            seen.add(str(req))
            if len(seen) > 2000 + len(fixed):
                raise ValueError("私有 Wheel 依赖超过编译上限")
            name = canonicalize_name(req.name)
            candidates = [w for w in records if w["name"] == name]
            if not candidates:
                continue
            if name == "torch" and profile in TORCH_SUFFIX:
                suffix = TORCH_SUFFIX[profile]
                candidates = [w for w in candidates if w["version"].endswith(suffix)]
                if not candidates:
                    raise ValueError(f"当前基座要求 PyTorch {suffix}，请登记匹配的私有 Wheel")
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
