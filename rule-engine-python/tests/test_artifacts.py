import hashlib
import io
import tarfile
import zipfile

import pytest

from tianshu_runtime.artifacts import ArtifactStore


def archive(entries):
    buffer = io.BytesIO()
    with zipfile.ZipFile(buffer, "w") as zipped:
        for path, content in entries:
            zipped.writestr(path, content)
    return buffer.getvalue()


def put(store, name, body):
    digest = hashlib.sha256(body).hexdigest()
    store.inbox.mkdir(exist_ok=True, parents=True)
    (store.inbox / digest).write_bytes(body)
    return store.materialize(name, digest)


def test_archive_identity_asset_sharing_and_atomic_edit(tmp_path):
    checked = []
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda path: checked.append(path.stat().st_size))
    files = [("outer/main.py", "value = 1"), ("outer/weights.bin", b"binary")]
    first = put(store, "model.zip", archive(files))
    second = put(store, "other.zip", archive(list(reversed(files))))
    assert first == second
    assert [f["path"] for f in first["files"]] == ["main.py", "weights.bin"]
    edit = dict(op="REPLACE_TEXT", path="main.py", text="value = 2", expectedOldSha256=first["files"][0]["sha256"])
    with pytest.raises(ValueError):
        store.change(first, [edit, {"op": "REMOVE", "path": "missing.py"}])
    assert store.read(first, "main.py")["text"] == "value = 1"
    changed = store.change(first, [edit])
    digest = changed["packageDigest"]
    assert hashlib.sha256((store.exports / digest).read_bytes()).hexdigest() == digest
    new = put(store, "model.zip", (store.exports / digest).read_bytes())
    assert store.read(new, "main.py")["text"] == "value = 2"
    assert new["files"][1] == first["files"][1]
    assert store.change(first, [{**edit, "text": "value = 1"}])["noChange"]
    assert checked


@pytest.mark.parametrize("paths", [["../invalid.py"], ["pkg/X.py", "pkg/x.py"], ["/main.py"], ["a\\b.py"], ["x.py", "x.py/child"]])
def test_unsafe_tree_stays_unpublished(tmp_path, paths):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: None)
    with pytest.raises(ValueError):
        data = archive([(path, "pass") for path in paths])
        # Windows normalizes path separators when ZipInfo writes; exercise the bytes a client actually sent.
        if paths == ["a\\b.py"]:
            data = data.replace(b"a/b.py", b"a\\b.py")
        put(store, "model.zip", data)
    assert not list(store.trees.glob("*"))


def test_tar_links_rejected(tmp_path):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: None)
    payload = io.BytesIO()
    with tarfile.open(fileobj=payload, mode="w") as tar:
        link = tarfile.TarInfo("link")
        link.type = tarfile.SYMTYPE
        link.linkname = "outside"
        tar.addfile(link)
    with pytest.raises(ValueError):
        put(store, "model.tar", payload.getvalue())


def test_edit_uses_the_exact_staged_binary_retaining_previous_file(tmp_path):
    store = ArtifactStore(tmp_path / "data", tmp_path / "exchange", lambda _: None)
    version = put(store, "input.zip", archive([("main.py", "pass"), ("weights.bin", b"\x00old")]))
    content = b"\x00new"
    sha = hashlib.sha256(content).hexdigest()
    (store.inbox / sha).write_bytes(content)
    prior = version["files"][1]
    changed = store.change(version, [dict(op="REPLACE_FILE", path=prior["path"],
                            expectedOldSha256=prior["sha256"], sourceDigest=sha)])
    latest = put(store, "different-name.zip", (store.exports / changed["packageDigest"]).read_bytes())
    assert latest["files"][0] == version["files"][0]
    assert latest["files"][1]["sha256"] == sha
    assert (store.trees / version["treeDigest"] / "weights.bin").read_bytes() == b"\x00old"
