from concurrent.futures import ThreadPoolExecutor
import socket
import struct
import threading

import pytest

from tianshu_runtime.artifacts import ArtifactStore, hashed, scan_file


@pytest.fixture
def clamd(monkeypatch):
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen()
        server.settimeout(3)
        monkeypatch.setenv("UPLOAD_ANTIVIRUS_HOST", "127.0.0.1")
        monkeypatch.setenv("UPLOAD_ANTIVIRUS_PORT", str(server.getsockname()[1]))
        yield server


def check_request(sock, expected):
    sock.settimeout(2)
    with sock.makefile("rb") as stream:
        assert stream.read(10) == b"zINSTREAM\0"
        received = bytearray()
        while size := struct.unpack("!I", stream.read(4))[0]:
            assert 0 < size <= 65536
            received.extend(stream.read(size))
        assert received == expected


def test_one_active_sender_one_waiter_and_failure_releases_slot(clamd, tmp_path, monkeypatch):
    monkeypatch.setattr("tianshu_runtime.artifacts._SCAN_TIMEOUT", 5)
    first, second = tmp_path / "weights", tmp_path / "next"
    first.write_bytes(b"a" * 65537)
    second.write_bytes(b"b")
    started = threading.Event()

    def queued():
        started.set()
        scan_file(second)

    with ThreadPoolExecutor(2) as pool:
        pending = pool.submit(scan_file, first)
        with clamd.accept()[0] as active:
            check_request(active, first.read_bytes())
            waiting = pool.submit(queued)
            assert started.wait(2)
            clamd.settimeout(.4)
            with pytest.raises(TimeoutError):
                with clamd.accept()[0]:
                    pytest.fail("第一份文件扫描未完成，不应发送下一份文件")
            assert not waiting.done()
            with pytest.raises(ValueError, match="队列"):
                scan_file(second)
            active.sendall(b"stream: Test FOUND\0")
            with pytest.raises(ValueError, match="未通过"):
                pending.result(timeout=2)
        clamd.settimeout(3)
        with clamd.accept()[0] as next_scan:
            check_request(next_scan, b"b")
            next_scan.sendall(b"stream: OK\0")
        waiting.result(timeout=2)


def test_partial_reply_times_out_and_next_scan_can_run(clamd, tmp_path, monkeypatch):
    path = tmp_path / "model"
    path.write_bytes(b"data")
    monkeypatch.setattr("tianshu_runtime.artifacts._SCAN_TIMEOUT", .5)
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(scan_file, path)
        with clamd.accept()[0] as active:
            check_request(active, b"data")
            active.sendall(b"stream: OK")
            with pytest.raises(TimeoutError):
                pending.result(timeout=2)
            assert pending.done()
        monkeypatch.setattr("tianshu_runtime.artifacts._SCAN_TIMEOUT", 5)
        retry = pool.submit(scan_file, path)
        with clamd.accept()[0] as active:
            check_request(active, b"data")
            active.sendall(b"stream: OK\0")
        retry.result(timeout=2)


@pytest.mark.parametrize("reply", [b"", b"stream: OK", b"stream: Test FOUND\0", b"INSTREAM size limit exceeded. ERROR\0"])
def test_no_unverified_blob_is_published_on_scan_failure(clamd, tmp_path, reply):
    store = ArtifactStore(tmp_path / "state", tmp_path / "exchange")
    store.inbox.mkdir()
    body = b"pass"
    digest = hashed(body)
    (store.inbox / digest).write_bytes(body)
    with ThreadPoolExecutor(1) as pool:
        pending = pool.submit(store.materialize, "main.py", digest)
        with clamd.accept()[0] as active:
            check_request(active, body)
            active.sendall(reply)
        with pytest.raises(ValueError, match="未通过"):
            pending.result(timeout=2)
    assert not list(store.blobs.iterdir())
    assert not list(store.trees.iterdir())
