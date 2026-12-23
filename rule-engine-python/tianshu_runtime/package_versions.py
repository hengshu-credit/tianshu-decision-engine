"""从当前项目可使用的私有 Wheel 或受管索引查询版本，不下载或执行安装包。"""

from html.parser import HTMLParser
import json
import os
import re
import time
from urllib.error import HTTPError, URLError
from urllib.parse import unquote, urlsplit
from urllib.request import build_opener, HTTPRedirectHandler, Request

from packaging.specifiers import SpecifierSet
from packaging.utils import canonicalize_name, parse_wheel_filename
from packaging.version import Version

from .devices import CUDA_INDEX, TORCH_SUFFIX
from .wheelhouse import scope


class _Links(HTMLParser):
    """读取仅提供 HTML 的受管索引，提取发行文件名和解释器限制，忽略撤回的版本。"""

    def __init__(self):
        super().__init__()
        self.files = []

    def handle_starttag(self, tag, attrs):
        """处理索引中的下载链接，仅读取文件名，不访问链接。"""
        fields = dict(attrs)
        if tag == "a" and fields.get("href") and "data-yanked" not in fields:
            path = urlsplit(fields["href"]).path
            self.files.append({"filename": unquote(path.rsplit("/", 1)[-1]),
                               "requires-python": fields.get("data-requires-python")})


class _NoRedirect(HTTPRedirectHandler):
    """版本查询只访问配置的索引地址，禁止将凭据转交重定向目标。"""

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def _files(store, name, *, building=False):
    """读取受管索引中一个规范包名的发行文件清单，响应上限为 8 MiB。"""
    route = store.routes.get(name)
    index = store.indexes[route]["url"] if route else store.default_index
    request = Request(index.rstrip("/") + "/" + name + "/", headers={
        "Accept": "application/vnd.pypi.simple.v1+json, text/html;q=0.8", "Accept-Encoding": "identity"})
    deadline = time.monotonic() + (90 if building else 8)
    for attempt in range(3):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        try:
            with build_opener(_NoRedirect(), *store.tls_handlers()).open(
                    store.authorize(request), timeout=min(30 if building else 3, remaining)) as response:
                limit = 8 << 20
                data = response.read(limit + 1)
                if len(data) > limit:
                    raise ValueError("软件源版本列表过大，请手动填写版本")
                if "json" in response.headers.get_content_type():
                    return json.loads(data)["files"]
                parser = _Links()
                parser.feed(data.decode("utf-8"))
                return parser.files
        except HTTPError as error:
            if error.code == 404:
                return []
            raise ValueError("受管软件源暂不可用，请手动填写版本") from error
        except (URLError, TimeoutError, ConnectionError) as error:
            if attempt == 2:
                raise ValueError("软件源连接失败，请重试或手动填写版本") from error
        except (OSError, KeyError, ValueError) as error:
            raise ValueError("无法读取软件源版本列表，请手动填写版本") from error
    raise ValueError("软件源查询超时，请重试或手动填写版本")


def package_versions(envs, project, package, newer_than="", *, building=False):
    """按项目和目标平台选择可安装的版本，按 Python 版本号从高到低返回。

    输入参数
        envs (Environments) 管理当前解释器和受管软件源的环境仓库。
        project (str) 环境所属项目，0 为全局。
        package (str) 单个包名，不含版本约束。
        newer_than (str) 升级时传原版本，新增时为空。
        building (bool) 后台构建允许较长的索引响应时间，交互查询仍使用原超时。

    返回值
        list[str] 去重后的兼容 Wheel 版本。

    使用示例
        versions = package_versions(envs, "11", "packaging", "24.2")
    """
    if len(package) > 200 or not re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?", package):
        raise ValueError("请填写有效的 Python 包名")
    name = canonicalize_name(package)
    minimum = Version(newer_than) if newer_than else None
    private = [w for w in envs.store.private(scope(project)) if w["name"] == name]
    if name == "tianshu-model":
        versions = {Version(envs.sdk["version"])}
    elif private:
        versions = {Version(w["version"]) for w in private if any(t in envs.tags for t in w["tags"])}
    elif name == "torch-scatter":
        versions = set() if envs.store.routes.get("torch") == CUDA_INDEX else {Version("2.1.2+pt25cpu")}
    elif os.getenv("UV_OFFLINE", "").lower() in ("true", "1"):
        versions = set()
    else:
        versions = set()
        files = _files(envs.store, name, building=True) if building else _files(envs.store, name)
        for item in files:
            filename = item.get("filename", "")
            if (item.get("yanked") is not None and item["yanked"] is not False) or not filename.endswith(".whl"):
                continue
            try:
                label, version, _, tags = parse_wheel_filename(filename)
                if label != name or not any(str(tag) in envs.tags for tag in tags):
                    continue
                if item.get("requires-python") and not SpecifierSet(item["requires-python"]).contains(envs.version):
                    continue
                versions.add(version)
            except ValueError:
                continue
    if name == "torch":
        device = "gpu" if envs.store.routes.get("torch") == CUDA_INDEX else "cpu"
        versions = {v for v in versions if str(v).endswith(TORCH_SUFFIX[device])}
    return [str(v) for v in sorted(versions, reverse=True) if minimum is None or v > minimum]
