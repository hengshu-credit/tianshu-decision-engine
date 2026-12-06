"""将已扫描的上传包展开为不可变文件树，单文件读取与变更复用相同的路径规则。"""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import socket
import stat
import struct
import tarfile
import tempfile
import unicodedata
import zipfile

from filelock import FileLock


def encoded(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def hashed(data):
    return hashlib.sha256(data).hexdigest()


def hash_file(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def safe_path(value):
    if not isinstance(value, str) or not value or len(value) > 512 or "\\" in value or ":" in value:
        raise ValueError("模型包路径无效")
    parts = value.split("/")
    if len(parts) > 32 or any(p in {"", ".", ".."} or p.endswith((" ", ".")) or len(p) > 160
                              or any(ord(c) < 32 for c in p) or PurePosixPath(p).stem.upper() in
                              {"CON", "PRN", "AUX", "NUL", *(f"{s}{i}" for i in range(1, 10) for s in ("COM", "LPT"))}
                              for p in parts):
        raise ValueError("模型包路径无效")
    return value


def safe_digest(value):
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{64}", value):
        raise ValueError("制品摘要无效")
    return value


def scan_file(path):
    host = os.environ.get("UPLOAD_ANTIVIRUS_HOST", "")
    if not host:
        raise ValueError("未配置模型文件安全扫描服务")
    with socket.create_connection((host, int(os.getenv("UPLOAD_ANTIVIRUS_PORT", "3310"))), timeout=20) as sock:
        sock.sendall(b"zINSTREAM\0")
        with path.open("rb") as file:
            while chunk := file.read(64 * 1024):
                sock.sendall(struct.pack("!I", len(chunk)) + chunk)
        sock.sendall(b"\0" * 4)
        with sock.makefile("rb") as reply:
            if reply.read(len(b"stream: OK\0")) != b"stream: OK\0":
                raise ValueError("模型文件未通过安全扫描")


class ArtifactStore:
    max_files = 4096
    max_file = 256 * 1024**2
    max_total = 1024 * 1024**2
    max_text = 1024 * 1024

    def __init__(self, data, exchange, scan=scan_file):
        self.trees = data / "trees"
        self.blobs = data / "blobs"
        self.inbox = exchange / "incoming"
        self.exports = exchange / "exports"
        self.scan = scan
        for folder in (self.trees, self.blobs, self.exports):
            folder.mkdir(parents=True, exist_ok=True)

    def materialize(self, filename, digest):
        archive = self.inbox / safe_digest(digest)
        if archive.is_symlink() or not archive.is_file() or archive.stat().st_size > self.max_total or hash_file(archive) != digest:
            raise ValueError("模型包原件缺失、超限或与摘要不匹配")
        entries = []
        total = 0

        def store(path, size, stream):
            nonlocal total
            total += size
            if size < 0 or size > self.max_file or total > self.max_total or len(entries) >= self.max_files:
                raise ValueError("模型包文件数量或展开体积超限")
            name = safe_path(path)
            with tempfile.NamedTemporaryFile(dir=self.blobs, delete=False) as dest:
                tmp = Path(dest.name)
                try:
                    remaining = size
                    while remaining:
                        chunk = stream.read(min(remaining, 65536))
                        if not chunk:
                            raise ValueError("模型包文件不完整")
                        dest.write(chunk)
                        remaining -= len(chunk)
                    if stream.read(1):
                        raise ValueError("模型包长度不符")
                    dest.flush()
                    dest.close()
                    sha = hash_file(tmp)
                    blob = self.blobs / sha
                    if name.lower().endswith(".py"):
                        with tmp.open(encoding="utf-8-sig") as source:
                            while piece := source.read(65536):
                                if "\0" in piece:
                                    raise ValueError("Python 源文件包含无效字符")
                    if not blob.exists():
                        self.scan(tmp)
                        os.replace(tmp, blob)
                    entries.append(dict(path=name, size=size, sha256=sha))
                finally:
                    tmp.unlink(missing_ok=True)

        suffix = filename.lower()
        if suffix.endswith(".py"):
            with archive.open("rb") as stream:
                store(filename, archive.stat().st_size, stream)
        elif suffix.endswith(".zip"):
            with zipfile.ZipFile(archive) as zipped:
                if len(zipped.infolist()) > self.max_files:
                    raise ValueError("模型包目录条目超限")
                for item in zipped.infolist():
                    kind = stat.S_IFMT(item.external_attr >> 16)
                    if kind not in (0, stat.S_IFREG, stat.S_IFDIR) or item.flag_bits & 1:
                        raise ValueError("模型包包含链接、特殊文件或加密文件")
                    safe_path(item.orig_filename.rstrip("/"))
                    if not item.is_dir():
                        with zipped.open(item) as data:
                            store(item.filename, item.file_size, data)
        elif suffix.endswith((".tar", ".tar.gz", ".tgz")):
            with tarfile.open(archive, mode="r|*") as tar:
                for index, item in enumerate(tar):
                    if index >= self.max_files:
                        raise ValueError("模型包目录条目超限")
                    path = item.name.removeprefix("./")
                    if item.isdir() and path in ("", "."):
                        continue
                    safe_path(path)
                    if item.isdir():
                        continue
                    if not item.isreg() or item.issparse():
                        raise ValueError("模型包不允许链接、稀疏文件或设备")
                    with tar.extractfile(item) as data:
                        store(path, item.size, data)
        else:
            raise ValueError("不支持此 Python 模型包格式")
        # Only unwrap a directory enclosing an ordinary project. A real Python package keeps its name.
        roots = {e["path"].split("/")[0] for e in entries}
        if len(roots) == 1 and all("/" in e["path"] for e in entries):
            prefix = roots.pop() + "/"
            if all(e["path"] != prefix + "__init__.py" for e in entries):
                entries = [{**e, "path": e["path"][len(prefix):]} for e in entries]
        return self._tree(entries)

    def _tree(self, entries):
        entries = sorted(entries, key=lambda entry: entry["path"])
        if not any(e["path"].endswith(".py") for e in entries):
            raise ValueError("模型包缺少 Python 源文件")
        seen = {}
        for entry in entries:
            parts = safe_path(entry["path"]).split("/")
            if parts[0].casefold() in {"tianshu", "tianshu.py", "tianshu_runtime", "sitecustomize.py", "usercustomize.py"}:
                raise ValueError("模型不能覆盖平台模块")
            for i in range(1, len(parts) + 1):
                name = "/".join(parts[:i])
                key = unicodedata.normalize("NFC", name).casefold()
                file = i == len(parts)
                if key in seen and (file or seen[key] != (name, False)):
                    raise ValueError("模型包文件名或目录冲突")
                seen[key] = (name, file)
        digest = hashed(encoded(entries))
        root = self.trees / digest
        with FileLock(str(self.trees.parent / (digest + ".lock"))):
            if not root.exists():
                tmp = Path(tempfile.mkdtemp(dir=self.trees.parent))
                try:
                    for entry in entries:
                        target = tmp / entry["path"]
                        target.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copyfile(self.blobs / entry["sha256"], target)
                        target.chmod(0o444)
                    os.replace(tmp, root)
                finally:
                    if tmp.is_dir():
                        shutil.rmtree(tmp)
        return {"treeDigest": digest, "files": entries}

    def read(self, tree, path):
        entry = next((e for e in tree["files"] if e["path"] == safe_path(path)), None)
        if not entry or entry["size"] > self.max_text:
            raise ValueError("文件不存在或超过文本预览限制")
        content = (self.blobs / entry["sha256"]).read_bytes()
        if b"\0" in content:
            raise ValueError("二进制文件不支持文本预览")
        return {**entry, "text": content.decode("utf-8")}

    def export(self, tree, path):
        path = safe_path(path)
        entry = next((e for e in tree["files"] if e["path"] == path), None)
        if not entry:
            raise ValueError("未找到选定文件")
        target = self.exports / entry["sha256"]
        if not target.is_file():
            with tempfile.NamedTemporaryFile(dir=self.exports, delete=False) as tmp:
                staging = Path(tmp.name)
                try:
                    with (self.blobs / entry["sha256"]).open("rb") as src:
                        shutil.copyfileobj(src, tmp)
                    tmp.close()
                    staging.chmod(0o644)
                    os.replace(staging, target)
                finally:
                    staging.unlink(missing_ok=True)
        return entry

    def change(self, tree, changes):
        import io
        if not isinstance(changes, list) or not 0 < len(changes) <= 128:
            raise ValueError("请选择一至 128 项文件变更")
        entries = {e["path"]: e for e in tree["files"]}
        edits = {}
        for change in changes:
            op, path = change["op"], safe_path(change["path"])
            old = entries.get(path)
            if op in ("ADD_TEXT", "ADD_FILE"):
                if old is not None:
                    raise ValueError("文件已存在")
            elif old is None or old["sha256"] != change.get("expectedOldSha256"):
                raise ValueError("文件摘要已变更，请重新加载草稿")
            if op in ("ADD_TEXT", "REPLACE_TEXT"):
                if op == "REPLACE_TEXT":
                    self.read(tree, path)
                content = change["text"].encode("utf-8")
                if len(content) > self.max_text or b"\0" in content:
                    raise ValueError("文本文件无效或超限")
                sha = hashed(content)
                edits[sha] = content
                entries[path] = dict(path=path, size=len(content), sha256=sha)
            elif op in ("ADD_FILE", "REPLACE_FILE"):
                sha = safe_digest(change.get("sourceDigest"))
                src = self.inbox / sha
                if not src.is_file() or src.is_symlink() or src.stat().st_size > self.max_file or hash_file(src) != sha:
                    raise ValueError("暂存文件缺失或摘要不符")
                entries[path] = dict(path=path, size=src.stat().st_size, sha256=sha)
            elif op == "REMOVE":
                del entries[path]
            elif op == "MOVE":
                target = safe_path(change["target"])
                if target in entries:
                    raise ValueError("目标文件已存在")
                entries[target] = {**entries.pop(path), "path": target}
            else:
                raise ValueError("未知的文件操作")
        files = sorted(entries.values(), key=lambda row: row["path"])
        if files == tree["files"]:
            return {"noChange": True}
        if len(files) > self.max_files or sum(e["size"] for e in files) > self.max_total:
            raise ValueError("变更后模型包超限")
        with tempfile.NamedTemporaryFile(dir=self.exports, delete=False) as temp:
            path = Path(temp.name)
        try:
            with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zipped:
                for e in files:
                    sha = e["sha256"]
                    blob = self.blobs / sha
                    if not blob.is_file():
                        blob = self.inbox / sha
                    with io.BytesIO(edits[sha]) if sha in edits else blob.open("rb") as src:
                        info = zipfile.ZipInfo(e["path"])
                        info.compress_type = zipfile.ZIP_DEFLATED
                        with zipped.open(info, "w") as dst:
                            shutil.copyfileobj(src, dst)
            digest = hash_file(path)
            size = path.stat().st_size
            path.chmod(0o644)
            os.replace(path, self.exports / digest)
            return {"packageDigest": digest, "size": size}
        finally:
            path.unlink(missing_ok=True)
