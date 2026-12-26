"""按环境版本存储下载偏好。配置独立于冻结环境，每个构建任务使用入队时的快照。"""

from copy import copy
from ipaddress import ip_address
import json
import re
import socket
from urllib.parse import urlsplit

from filelock import FileLock

from .artifacts import safe_digest
from .wheelhouse import offline, scope


PRESETS = [
    {"name": "PyPI", "url": "https://pypi.org/simple"},
    {"name": "清华源", "url": "https://pypi.tuna.tsinghua.edu.cn/simple"},
    {"name": "阿里源", "url": "https://mirrors.aliyun.com/pypi/simple"},
    {"name": "豆瓣源", "url": "https://pypi.doubanio.com/simple"},
]
PUBLIC_SOURCES = {item["url"] for item in PRESETS}


def _url(value, store):
    """规范化索引根地址。内网索引须先由部署方登记，不能通过 Trusted Host 扩大访问范围。"""
    if not isinstance(value, str) or not value or len(value) > 512 or re.search(r"[\s\\?#@%]", value):
        raise ValueError("请填写不含凭据、查询参数和片段的下载源地址")
    parts = urlsplit(value)
    host = parts.hostname or ""
    if (parts.scheme not in ("http", "https") or not re.fullmatch(r"[a-z0-9.-]+", host)
            or parts.netloc.endswith(":") or parts.port == 0 or ".." in parts.path.split("/")):
        raise ValueError("请填写有效的 Python Simple 索引地址")
    url = parts.scheme + "://" + parts.netloc.lower() + parts.path.rstrip("/")
    if url not in store.urls:
        try:
            public = ip_address(host).is_global
        except ValueError:
            public = "." in host and not host.endswith((".local", ".localhost", ".internal", "."))
        if not public or parts.netloc.lower() in store.credentials:
            raise ValueError("内网或带凭据的索引须先由部署管理员登记完整地址")
    return url


def normalize(store, value):
    """校验自定义源、选中项和可选信任主机，空地址保持部署默认设置。"""
    if not isinstance(value, dict):
        raise ValueError("下载源设置无效")
    custom = value.get("custom", [])
    if not isinstance(custom, list) or len(custom) > 20:
        raise ValueError("每个环境最多保存 20 个自定义源")
    choices = []
    names = {p["name"].casefold() for p in PRESETS}
    urls = set(PUBLIC_SOURCES)
    for item in custom:
        if not isinstance(item, dict) or not isinstance(item.get("name"), str):
            raise ValueError("请填写自定义源名称")
        name = item["name"].strip()
        url = _url(item.get("url"), store)
        if not name or len(name) > 64 or name.casefold() in names or url in urls:
            raise ValueError("下载源名称或地址重复，名称须为 1 到 64 个字符")
        names.add(name.casefold())
        urls.add(url)
        choices.append({"name": name, "url": url})
    selected = _url(value["url"], store) if value.get("url") else ""
    trusted = value.get("trustedHost") or ""
    if not isinstance(trusted, str):
        raise ValueError("Trusted Host 必须是主机名")
    trusted = trusted.strip().lower()
    if selected and selected not in urls:
        raise ValueError("请选择已有的下载源")
    if trusted and (trusted != urlsplit(selected).netloc or trusted in store.credentials):
        raise ValueError("Trusted Host 仅允许当前源的主机名及端口，且不能用于带凭据的源")
    if selected.startswith("http://") and not trusted:
        raise ValueError("HTTP 源须显式填写匹配的 Trusted Host，建议使用 HTTPS")
    return {"url": selected, "trustedHost": trusted, "custom": choices}


def settings(envs, project, source_id, update=None):
    """按实际归属读取或保存环境下载源，不向调用方返回凭据。"""
    desc = envs._manifest(scope(project), source_id)
    if (desc["projectId"] or 0) != int(project):
        raise ValueError("请在环境所属项目内管理下载源")
    path = envs.root / "download-sources" / (safe_digest(source_id) + ".json")
    if update is not None:
        value = normalize(envs.store, update)
        save(envs, source_id, value)
        return value
    if path.exists():
        return normalize(envs.store, json.loads(path.read_bytes()))
    return normalize(envs.store, {})


def save(envs, version_id, value, *, inherit=False):
    """原子保存设置。重复得到同一候选版本时，保留该版本已经保存的选择。"""
    path = envs.root / "download-sources" / (safe_digest(version_id) + ".json")
    path.parent.mkdir(exist_ok=True, parents=True)
    with FileLock(str(path) + ".lock"):
        if not inherit or not path.exists():
            envs.store.write_json(path, value)


def scoped(envs, value):
    """为当前查询或构建创建独立的软件源配置，避免并发环境互相覆盖。"""
    value = normalize(envs.store, value)
    result = copy(envs)
    result.source_settings = value
    url = value["url"]
    if not url:
        return result
    parts = urlsplit(url)
    if url not in PUBLIC_SOURCES and url not in envs.store.urls:
        # 断网恢复旧作业时保留源设置，但不解析或启用未登记的主机。
        if offline():
            return result
        try:
            addresses = socket.getaddrinfo(parts.hostname, parts.port or 443, type=socket.SOCK_STREAM)
        except OSError as exc:
            raise ValueError("自定义下载源域名解析失败") from exc
        if not addresses or any(not ip_address(addr[4][0]).is_global for addr in addresses):
            raise ValueError("内网索引须先由部署管理员登记完整地址")
    store = result.store = copy(envs.store)
    store.default_index = url
    store.trusted_host = value["trustedHost"]
    store.urls = {url, *(entry["url"].rstrip("/") for entry in store.indexes.values())}
    store.hosts = store.hosts | {parts.netloc}
    return result
