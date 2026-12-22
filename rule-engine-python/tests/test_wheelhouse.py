import hashlib
import io
import ssl
from unittest.mock import Mock
from urllib.error import HTTPError, URLError

import pytest
from packaging.requirements import Requirement

from tianshu_runtime import wheelhouse

URL = "https://files.pythonhosted.org/example-1-py3-none-any.whl"
ENTRY = {"file": URL.rsplit("/", 1)[1], "sha256": hashlib.sha256(b"wheel").hexdigest()}


@pytest.fixture
def download(tmp_path, monkeypatch):
    monkeypatch.delenv("UV_OFFLINE", raising=False)
    opener = Mock()
    monkeypatch.setattr(wheelhouse, "build_opener", lambda *args: opener)
    return wheelhouse.Wheelhouse(tmp_path, None), opener.open


def response(body):
    stream = io.BytesIO(body)
    stream.headers = {"Content-Length": str(len(body))}
    return stream


def test_general_cpu_pins_ignore_only_incompatible_template_wheels(download, monkeypatch):
    store, _ = download
    tags = {"py3-none-any": 0}
    records = [{"name": name, "version": version, "tags": [tag], "sha256": name + version}
               for name, version, tag in [("numpy", "1.26.4", "py3-none-any"), ("pandas", "2.1.4", "py3-none-any"),
                                          ("numpy", "2.2.6", "cp311-cp311-win_amd64"),
                                          ("internal", "1", "py3-none-any")]]
    monkeypatch.setattr(store, "private", lambda project: records)
    pins = [Requirement("numpy==2.2.6"), Requirement("pandas==2.3.3")]
    with pytest.raises(ValueError, match="numpy"):
        store.select_private("0", pins, tags)
    assert store.select_private("0", pins, tags, profile="general-cpu") == {}
    with pytest.raises(ValueError, match="internal"):
        store.select_private("0", [*pins, Requirement("internal==2")], tags, profile="general-cpu")
    records.append({"name": "numpy", "version": "2.2.6", "tags": list(tags), "sha256": "approved"})
    selected = store.select_private("0", [Requirement("numpy>=1"), *pins], tags, profile="general-cpu")
    assert selected == {"numpy": records[-1]}


def test_transient_tls_disconnect_reopens_and_validates_wheel(download):
    store, start = download
    start.side_effect = [URLError(ssl.SSLEOFError()), response(b"wheel")]
    assert store.fetch(ENTRY, URL, 5).read_bytes() == b"wheel"
    assert store.fetch(ENTRY, URL, 5).read_bytes() == b"wheel"
    assert start.call_count == 2
    first, second = start.call_args_list
    assert first.args[0] is not second.args[0]
    assert first.args[0].full_url == second.args[0].full_url == URL


@pytest.mark.parametrize(("failure", "attempts"), [
    (URLError(ssl.SSLEOFError()), 3),
    (URLError(ssl.SSLCertVerificationError()), 1),
    (HTTPError(URL, 403, "denied", None, None), 1),
])
def test_open_attempt_limit_and_permanent_failures(download, failure, attempts):
    store, start = download
    start.side_effect = failure
    with pytest.raises(URLError):
        store.fetch(ENTRY, URL)
    assert start.call_count == attempts
    assert not store.path(ENTRY).exists()


def test_reconnected_download_must_match_lock_and_offline_never_connects(download, monkeypatch):
    store, start = download
    start.side_effect = [URLError(ConnectionResetError()), response(b"wrong")]
    with pytest.raises(ValueError, match="摘要不符"):
        store.fetch(ENTRY, URL, 5)
    assert start.call_count == 2
    assert not store.path(ENTRY).exists()
    monkeypatch.setenv("UV_OFFLINE", "1")
    with pytest.raises(ValueError, match="离线"):
        store.fetch(ENTRY, URL)
    assert start.call_count == 2
