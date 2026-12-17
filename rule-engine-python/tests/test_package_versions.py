from types import SimpleNamespace

import pytest

from tianshu_runtime import package_versions as catalog


def test_compatible_wheels_sorted_by_numeric_version_including_html_fallback(monkeypatch):
    store = SimpleNamespace(private=lambda _: [])
    envs = SimpleNamespace(store=store, tags={"py3-none-any": 1}, version="3.12.12")
    links = catalog._Links()
    links.feed("""
        <a href="Some_Pkg-1.9-py3-none-any.whl">1</a>
        <a href="Some_Pkg-1.10-py3-none-any.whl#sha256=a">2</a>
        <a href="Some_Pkg-1.11-py3-none-any.whl" data-yanked>3</a>
        <a href="Some_Pkg-2.0-py3-none-any.whl" data-requires-python="&gt;=3.13">4</a>
        <a href="Some_Pkg-2.1-cp313-cp313-win_amd64.whl">5</a>
        <a href="other-3.0-py3-none-any.whl">6</a>
    """)
    monkeypatch.delenv("UV_OFFLINE", raising=False)
    monkeypatch.setattr(catalog, "_files", lambda _, name: links.files + [
        {"filename": "some_pkg-1.10-py3-none-any.whl", "yanked": False},
        {"filename": "some_pkg-1.12-py3-none-any.whl", "yanked": "bad"},
    ])
    assert catalog.package_versions(envs, "7", "some.pkg") == ["1.10", "1.9"]
    assert catalog.package_versions(envs, "7", "some_pkg", "1.9") == ["1.10"]


def test_private_package_never_falls_back_to_public_source(monkeypatch):
    def private(project):
        assert project == "12"
        return [{"name": "private", "version": "1.0", "tags": ["py3-none-any"]},
                {"name": "private", "version": "2.0", "tags": ["cp311-cp311-win_amd64"]}]
    envs = SimpleNamespace(store=SimpleNamespace(private=private), tags={"py3-none-any": 1})
    monkeypatch.setattr(catalog, "_files", lambda *_: pytest.fail("private package queried externally"))
    assert catalog.package_versions(envs, "12", "Private") == ["1.0"]
    with pytest.raises(ValueError):
        catalog.package_versions(envs, "12", "../outside")
