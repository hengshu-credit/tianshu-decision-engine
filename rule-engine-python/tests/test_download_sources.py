"""验证环境边界、下载源快照、版本查询和构建使用的主机范围。"""
import json
from types import SimpleNamespace
from unittest.mock import patch

import pytest

from tianshu_runtime import devices, download_sources, environments
from tianshu_runtime.package_versions import package_versions
from tianshu_runtime.wheelhouse import Wheelhouse
from test_environments import private_wheel


@pytest.fixture
def store(tmp_path, monkeypatch):
    monkeypatch.delenv("TIANSHU_PYTHON_SOURCES", raising=False)
    monkeypatch.delenv("TIANSHU_WHEEL_INDEX", raising=False)
    return Wheelhouse(tmp_path, environments.atomic_json)


def test_preset_custom_and_default_are_isolated(store, monkeypatch):
    envs = SimpleNamespace(store=store, tags={"py3-none-any": 1}, version="3.12.12")
    assert [row["name"] for row in download_sources.PRESETS] == ["PyPI", "清华源", "阿里源", "豆瓣源"]
    url = "https://pypi.tuna.tsinghua.edu.cn/simple"
    mirror = download_sources.scoped(envs, {"url": url, "trustedHost": "pypi.tuna.tsinghua.edu.cn"})
    assert mirror.store.default_index == url and mirror.store.trusted_host == "pypi.tuna.tsinghua.edu.cn"
    assert len(mirror.store.tls_handlers()) == 1 and store.tls_handlers() == []
    assert mirror.store._url(url + "/demo.whl").hostname == "pypi.tuna.tsinghua.edu.cn"
    with pytest.raises(ValueError):
        store._url(url)
    assert download_sources.scoped(envs, {}).store is store
    assert envs.store.default_index == "https://pypi.org/simple"
    monkeypatch.delenv("UV_OFFLINE", raising=False)
    with patch("tianshu_runtime.package_versions._files", return_value=[]) as files:
        assert package_versions(mirror, "3", "example") == []
        files.assert_called_once_with(mirror.store, "example")
    custom = "https://packages.example.org:9443/simple"
    value = {"url": custom, "custom": [{"name": "内部镜像", "url": custom + "/"}]}
    with patch("socket.getaddrinfo", return_value=[(2, 1, 6, "", ("127.0.0.1", 9443))]):
        with pytest.raises(ValueError, match="内网"):
            download_sources.scoped(envs, value)


def test_offline_pending_job_does_not_resolve_saved_custom_source(store, monkeypatch):
    monkeypatch.setenv("UV_OFFLINE", "true")
    envs = SimpleNamespace(store=store, tags={"py3-none-any": 1}, version="3.12.12")
    url = "https://packages.example.org/simple"
    value = {"url": url, "custom": [{"name": "自定义源", "url": url}]}
    with patch("socket.getaddrinfo", side_effect=AssertionError("断网作业不应解析软件源")):
        scoped = download_sources.scoped(envs, value)
        assert package_versions(scoped, "0", "example") == []
        assert scoped.source_settings["url"] == url
        assert scoped.store is store and url not in store.urls


def test_offline_scatter_versions_require_a_visible_private_wheel(store, tmp_path, monkeypatch):
    envs = SimpleNamespace(store=store, tags={"py3-none-any": 1}, version="3.12.12")
    monkeypatch.setenv("UV_OFFLINE", "1")
    with patch("tianshu_runtime.package_versions._files", side_effect=AssertionError("固定版本不应查询软件源")):
        assert package_versions(envs, "11", "torch-scatter") == []
        store.register("11", private_wheel(tmp_path, "2.1.2+local", 1, "torch_scatter"))
        assert package_versions(envs, "11", "torch_scatter") == ["2.1.2+local"]
        assert package_versions(envs, "12", "torch-scatter") == []
        monkeypatch.delenv("UV_OFFLINE")
        assert package_versions(envs, "12", "torch-scatter") == ["2.1.2+pt25cpu"]
        assert package_versions(devices.device_sources(envs, "gpu"), "12", "torch-scatter") == []


@pytest.mark.parametrize("url,host", [
    ("https://user:secret@host.example/simple", ""),
    ("https://host.example/simple?token=abc", ""),
    ("http://host.example/simple", ""),
    ("https://host.example/simple", "other.example"),
    ("https://127.0.0.1/simple", "127.0.0.1"),
    ("https://localhost/simple", ""),
    ("file:///tmp/simple", ""),
])
def test_unsafe_or_unrelated_hosts_rejected(store, url, host):
    with pytest.raises(ValueError):
        download_sources.normalize(store, {"url": url, "trustedHost": host, "custom": [{"name": "test", "url": url}]})


def test_source_scoped_to_version_and_frozen_at_submission(tmp_path, monkeypatch):
    envs = environments.Environments(tmp_path / "env", "3.12.12")
    envs.register_wheel("11", private_wheel(tmp_path, "1.0", 3))
    monkeypatch.setenv("UV_OFFLINE", "1")
    base = envs.build("11", "评分", [])
    source = base["id"]
    assert not download_sources.settings(envs, "11", source)["url"]
    url = "https://mirrors.aliyun.com/pypi/simple"
    value = {"url": url, "trustedHost": "mirrors.aliyun.com", "custom": []}
    snapshot = download_sources.settings(envs, "11", source, value)
    with pytest.raises(ValueError):
        download_sources.settings(envs, "12", source, {})
    assert download_sources.settings(envs, "11", source) == value
    change = envs.dependency_change("11", source, "ADD", "", requirements=["example-weights==1.0"])
    download_sources.settings(envs, "11", source, {})
    with patch.object(environments, "run", wraps=environments.run) as run:
        built = envs.apply_dependency_change("11", change, "one", snapshot)
    actions = [c.args[0] for c in run.call_args_list if "--default-index" in c.args[0]]
    assert len(actions) == 2
    for args in actions:
        assert args[args.index("--default-index") + 1] == url
        assert args[args.index("--allow-insecure-host") + 1] == "mirrors.aliyun.com"
    assert not download_sources.settings(envs, "11", source)["url"]
    assert download_sources.settings(envs, "11", built["id"]) == snapshot
    assert envs.resolve("11", source)[0] == base
    assert json.loads((envs.catalog_dir / (source + ".json")).read_bytes()) == base
