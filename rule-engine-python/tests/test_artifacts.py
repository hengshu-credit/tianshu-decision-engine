import hashlib
import io
import tarfile
import zipfile

import py7zr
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


def seven_archive(entries, **options):
    data = io.BytesIO()
    with py7zr.SevenZipFile(data, "w", **options) as bundle:
        for name, body in entries:
            bundle.writestr(body, name)
    return data.getvalue()


@pytest.mark.parametrize("suffix,mode", [
    ("7Z", None), ("tar", "w"), ("tar.gz", "w:gz"), ("tgz", "w:gz"),
    ("tar.bz2", "w:bz2"), ("tbz2", "w:bz2"), ("tar.xz", "w:xz"), ("txz", "w:xz"),
])
def test_all_archive_formats_produce_identical_verified_tree(tmp_path, suffix, mode):
    checked = []
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda path: checked.append(path.read_bytes()))
    entries = [("root/main.py", b"value = 1"), ("root/assets/weights.bin", b"weights"), ("root/empty", b"")]
    if mode:
        data = io.BytesIO()
        with tarfile.open(fileobj=data, mode=mode) as tar:
            for name, body in entries:
                file = tarfile.TarInfo(name)
                file.size = len(body)
                tar.addfile(file, io.BytesIO(body))
        payload = data.getvalue()
    else:
        payload = seven_archive(entries)
    actual = put(store, "model." + suffix, payload)
    assert sorted(checked) == sorted(body for _, body in entries)
    assert actual == put(store, "model.zip", archive(entries))


@pytest.mark.parametrize("header", [True, False])
def test_encrypted_seven_zip_is_rejected_before_publication(tmp_path, header):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: pytest.fail("不应扫描加密内容"))
    package = seven_archive([("main.py", b"pass")], password="test", header_encryption=header)
    with pytest.raises(ValueError, match="加密"):
        put(store, "model.7z", package)
    assert not list(store.trees.iterdir())


@pytest.mark.parametrize("limit,value", [("max_files", 1), ("max_file", 4), ("max_total", 8)])
def test_seven_zip_rejects_excess_without_publishing(tmp_path, limit, value):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: None)
    assert store.max_archive == store.max_file == 1 << 30
    setattr(store, limit, value)
    with pytest.raises(ValueError, match="超限"):
        put(store, "model.7z", seven_archive([("main.py", b"pass"), ("data.bin", b"12345")]))
    assert not list(store.trees.iterdir())
    assert not list(store.blobs.iterdir())


def test_seven_zip_rejects_duplicate_paths_corrupt_data_and_unsafe_paths(tmp_path):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: None)
    for body in (seven_archive([("main.py", b"pass"), ("main.py", b"other")]),
                 seven_archive([("a.py", b"pass"), ("A.py", b"other")]), b"not an archive"):
        with pytest.raises(ValueError):
            put(store, "model.7z", body)
    assert not list(store.trees.iterdir())


def test_preview_reuses_only_the_exact_local_tree(tmp_path, monkeypatch):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: None)
    data = archive([("main.py", "pass"), ("assets/weights", "before")])
    digest = hashlib.sha256(data).hexdigest()
    tree = put(store, "sample.zip", data)
    monkeypatch.setattr(store, "materialize", lambda *_: pytest.fail("已有完整文件树，不应重新解包"))
    assert store.preview_tree("sample.zip", digest, tree) == tree
    root = store.trees / tree["treeDigest"]
    extra = root / "unknown.py"
    extra.write_bytes(b"pass")
    with pytest.raises(ValueError, match="不一致"):
        store.preview_tree("sample.zip", digest, tree)
    extra.unlink()
    weight = root / "assets/weights"
    weight.chmod(0o644)
    weight.write_bytes(b"wrong!")
    with pytest.raises(ValueError, match="不一致"):
        store.preview_tree("sample.zip", digest, tree)
    weight.unlink()
    with pytest.raises(ValueError, match="缺少"):
        store.preview_tree("sample.zip", digest, tree)
    with pytest.raises(ValueError, match="清单"):
        store.preview_tree("sample.zip", digest, dict(tree, treeDigest="0" * 64))


def test_preview_restores_missing_tree_from_bound_archive_only(tmp_path):
    store = ArtifactStore(tmp_path / "objects", tmp_path / "exchange", lambda _: None)
    other = ArtifactStore(tmp_path / "replica", tmp_path / "exchange", lambda _: None)
    src = b"pass"
    tree = put(store, "main.py", src)
    with pytest.raises(ValueError, match="原件"):
        other.preview_tree("main.py", "0" * 64, tree)
    assert other.preview_tree("main.py", hashlib.sha256(src).hexdigest(), tree) == tree
