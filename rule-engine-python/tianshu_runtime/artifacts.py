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
    """冻结清单和生成 RPC 文档时，将 value 按键排序后编码为紧凑的 UTF-8 JSON 字节串。非有限数会使编码失败。"""
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def hashed(data):
    """计算内存中 data 字节串的 SHA-256，返回用作制品标识的 64 位小写十六进制串。"""
    return hashlib.sha256(data).hexdigest()


def hash_file(path):
    """归档入库或离线核验时，按二进制读取 path 指向的文件，返回 SHA-256 十六进制串，避免整包驻留内存。"""
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def safe_path(value):
    """在拼接文件树路径前检查包内相对路径 value。合法路径原样返回，越界片段、保留设备名等触发 ValueError。"""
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
    """在按摘要寻址前确认 value 恰为 64 位小写十六进制串。返回原串，格式错误抛出 ValueError。"""
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{64}", value):
        raise ValueError("制品摘要无效")
    return value


def scan_file(path):
    """将 path 指向的临时文件按块发送给部署配置的扫描服务。仅收到明确的 OK 应答才正常返回。
    扫描未配置、拒绝文件或连接失败都会抛出异常，使调用方停止入库。
    """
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
    """管理单个节点的模型文件树和按内容去重的文件。先用 materialize 得到清单，再凭清单预览、导出或编辑。
    编辑结果单独写入交换目录，已冻结的文件树仍可供在用版本读取。
    """
    max_files = 4096
    max_file = 256 * 1024**2
    max_total = 1024 * 1024**2
    max_text = 1024 * 1024

    def __init__(self, data, exchange, scan=scan_file):
        """data 存放节点文件树和内容，exchange 对接共享收件与导出目录。scan 接收新文件的临时路径，拒绝时应抛出异常。"""
        self.trees = data / "trees"
        self.blobs = data / "blobs"
        self.inbox = exchange / "incoming"
        self.exports = exchange / "exports"
        self.scan = scan
        for folder in (self.trees, self.blobs, self.exports):
            folder.mkdir(parents=True, exist_ok=True)

    def materialize(self, filename, digest):
        """入口检查、预热和恢复共用此步骤。digest 指向收件区原件，filename 决定按单个脚本、ZIP 或 TAR 读取。
        核验原件、展开大小和文件路径后返回含 treeDigest 和 files 的清单。普通外层目录可去除，Python 包名保留。
        """
        archive = self.inbox / safe_digest(digest)
        if archive.is_symlink() or not archive.is_file() or archive.stat().st_size > self.max_total or hash_file(archive) != digest:
            raise ValueError("模型包原件缺失、超限或与摘要不匹配")
        entries = []
        total = 0

        def store(path, size, stream):
            """读取条目 stream 时按声明的 size 字节核对长度，累计展开体积并检查 path。
            对新内容执行扫描和原子入库，再将路径、字节数及摘要追加到 entries。异常时清理临时文件。
            """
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
        """由 entries 中的路径、长度和文件摘要生成稳定清单。拒绝缺少脚本、覆盖平台模块或跨平台文件名冲突的包。
        按清单摘要加锁，复用已有目录或原子发布只读文件，返回目录摘要及按路径排序的条目。
        """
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
        """文本预览按 tree 清单中的 path 读取内容，返回带 text 的文件条目。缺失、超过 1 MiB、含空字符或非 UTF-8 时失败。"""
        entry = next((e for e in tree["files"] if e["path"] == safe_path(path)), None)
        if not entry or entry["size"] > self.max_text:
            raise ValueError("文件不存在或超过文本预览限制")
        content = (self.blobs / entry["sha256"]).read_bytes()
        if b"\0" in content:
            raise ValueError("二进制文件不支持文本预览")
        return {**entry, "text": content.decode("utf-8")}

    def export(self, tree, path):
        """下载时把 tree 中 path 对应的文件按摘要发布到共享导出区，返回含摘要和大小的条目，供调用方定位下载内容。"""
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
        """在 tree 清单副本上依次应用 changes 的 1 至 128 项增删、移动或替换，修改既有文件前核对旧摘要。
        内容相同返回 noChange 标志，否则导出新 ZIP 并返回 packageDigest 和字节数 size。失败不会改写原树。
        """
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
