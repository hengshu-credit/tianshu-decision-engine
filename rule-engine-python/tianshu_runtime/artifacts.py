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
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import unicodedata
import zipfile

from filelock import FileLock


# 每个运行时进程只占用一个扫描连接，第二个请求可等待，额外请求立即拒绝。
_SCAN_ADMITTED = threading.BoundedSemaphore(2)
_SCAN_SENDER = threading.Lock()
_SCAN_TIMEOUT = 600


def encoded(value):
    """生成清单摘要和 RPC 所需的稳定 JSON 表示。按键排序并省略多余空白，保留 Unicode 字符。
    传入非有限浮点数会抛出 ValueError，不支持的对象会导致 TypeError。

    输入参数
        value (JSON兼容值) 支持字典、列表、字符串、数字、布尔值或 None。对象键应为字符串。

    返回值
        bytes 紧凑的 UTF-8 JSON 字节串，可直接传给 hashed。

    使用示例
        from tianshu_runtime.artifacts import encoded

        payload = encoded({"size": 1, "path": "score.py"})
        assert payload == b'{"path":"score.py","size":1}'
    """
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False).encode()


def hashed(data):
    """为内存中的一段内容计算 SHA-256，供文件去重和清单寻址使用。

    输入参数
        data (bytes | bytearray | memoryview) 要计算摘要的完整二进制内容。文本应先明确编码。

    返回值
        str 64 位小写十六进制摘要，内容相同则结果相同。

    使用示例
        from tianshu_runtime.artifacts import hashed

        digest = hashed(b"abc")
        assert digest == "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    """
    return hashlib.sha256(data).hexdigest()


def hash_file(path):
    """流式计算磁盘文件的 SHA-256，供原件入库和恢复时核对完整性，无需一次性读取整个文件。

    输入参数
        path (pathlib.Path) 本地可读文件的路径。文件不存在或不可读时向调用方传递 OSError。

    返回值
        str 与对同一文件原始字节调用 hashed 一致的 64 位小写十六进制摘要。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.artifacts import hash_file, hashed

        with TemporaryDirectory() as folder:
            source = Path(folder) / "score.py"
            source.write_bytes(b"score = 42")
            assert hash_file(source) == hashed(b"score = 42")
    """
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def safe_path(value):
    """在拼接模型包内的相对路径前检查目录边界与跨平台文件名限制。
    绝对路径、空段、点段、反斜杠、冒号及保留设备名等会触发 ValueError。此函数不检查磁盘文件是否存在。

    输入参数
        value (str) 用 / 分隔的非空包内相对路径，最多 512 个字符和 32 段，每段最多 160 个字符。

    返回值
        str 校验通过的原始路径，保留大小写和目录层次。

    使用示例
        from tianshu_runtime.artifacts import safe_path

        assert safe_path("RiskModel/v1/score.py") == "RiskModel/v1/score.py"
    """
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
    """校验文件或版本标识能否用作摘要路径。格式错误时抛出 ValueError，文件内容仍需另行核验。

    输入参数
        value (str) 恰好由 64 个小写十六进制字符组成的 SHA-256 文本。

    返回值
        str 格式通过检查的原串，不会自动转小写或补齐长度。

    使用示例
        from tianshu_runtime.artifacts import hashed, safe_digest

        digest = hashed(b"weights")
        assert safe_digest(digest) == digest
    """
    if not isinstance(value, str) or not re.fullmatch("[0-9a-f]{64}", value):
        raise ValueError("制品摘要无效")
    return value


def scan_file(path):
    """把待入库文件以最多 64 KiB 的分块送往 ClamAV 扫描服务。
    排队、发送及读取应答共用 600 秒预算。队列满、未配置服务或未收到明确的通过应答时
    抛出 ValueError，超时、网络及文件读写问题会传递 OSError。调用方应在异常时停止入库。

    输入参数
        path (pathlib.Path) 待扫描的可读临时文件。按原始字节读取，不修改文件。
            部署时以 UPLOAD_ANTIVIRUS_HOST 指定扫描主机，UPLOAD_ANTIVIRUS_PORT 默认 3310。

    返回值
        None 表示扫描服务确认通过。拒绝或连接失败均通过异常报告。

    使用示例
        # 运行前先在环境中配置可访问的扫描服务。
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.artifacts import scan_file

        with TemporaryDirectory() as folder:
            path = Path(folder) / "score.py"
            path.write_text("def predict(data): return data", encoding="utf-8")
            scan_file(path)  # 正常返回后才继续保存该文件。
    """
    host = os.environ.get("UPLOAD_ANTIVIRUS_HOST", "")
    if not host:
        raise ValueError("未配置模型文件安全扫描服务")
    deadline = time.monotonic() + _SCAN_TIMEOUT

    def remaining():
        """返回本次扫描剩余秒数，避免每个分块重新获得完整超时。"""
        seconds = deadline - time.monotonic()
        if seconds <= 0:
            raise TimeoutError("模型文件安全扫描超时")
        return seconds

    if not _SCAN_ADMITTED.acquire(blocking=False):
        raise ValueError("模型文件安全扫描队列已满，请稍后重试")
    try:
        if not _SCAN_SENDER.acquire(timeout=remaining()):
            raise TimeoutError("模型文件安全扫描等待超时")
        try:
            address = (host, int(os.getenv("UPLOAD_ANTIVIRUS_PORT", "3310")))
            with socket.create_connection(address, timeout=min(20, remaining())) as sock:
                sock.settimeout(remaining())
                sock.sendall(b"zINSTREAM\0")
                with path.open("rb") as file:
                    while chunk := file.read(64 * 1024):
                        sock.settimeout(remaining())
                        sock.sendall(struct.pack("!I", len(chunk)) + chunk)
                sock.settimeout(remaining())
                sock.sendall(b"\0" * 4)
                expected = b"stream: OK\0"
                reply = bytearray()
                while len(reply) < len(expected):
                    sock.settimeout(remaining())
                    data = sock.recv(len(expected) - len(reply))
                    if not data:
                        break
                    reply.extend(data)
                if reply != expected:
                    raise ValueError("模型文件未通过安全扫描")
        finally:
            _SCAN_SENDER.release()
    finally:
        _SCAN_ADMITTED.release()


class ArtifactStore:
    """管理单个节点的不可变模型目录与按摘要去重的文件。先 materialize 取得清单，
    再用清单预览、导出或提交变更。编辑结果单独写入交换目录，已发布版本继续使用原目录。

    输入参数
        data (pathlib.Path) 当前节点的可写数据目录，存放按摘要命名的 blobs 和只读 trees。
        exchange (pathlib.Path) 共享交换目录。上游把原件按摘要放入 incoming，本类把下载文件写入 exports。
        scan (Callable[[Path], None]) 首次存入新内容前调用的扫描函数。默认 scan_file，扫描不通过必须抛出异常。

    返回值
        ArtifactStore 可处理同一节点上多份模型包的存储实例。构造时创建本地内容目录、文件树目录与共享导出目录。

    使用示例
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.artifacts import ArtifactStore

        with TemporaryDirectory() as folder:
            root = Path(folder)
            store = ArtifactStore(root / "node", root / "exchange")
            assert store.blobs.is_dir() and store.trees.is_dir()
            assert store.exports == root / "exchange" / "exports"
    """
    max_files = 4096
    max_archive = 1024**3
    max_file = 1024**3
    max_total = 4 * 1024**3
    max_text = 1024 * 1024

    def __init__(self, data, exchange, scan=scan_file):
        """初始化本地存储和交换目录。可重复使用已有目录，收件目录 incoming 由上传方准备。

        输入参数
            data (pathlib.Path) 当前节点的可写数据目录，存放按摘要命名的 blobs 和只读 trees。
            exchange (pathlib.Path) 共享交换目录。上游把原件按摘要放入 incoming，本类把下载文件写入 exports。
            scan (Callable[[Path], None]) 首次存入新内容前调用的扫描函数。默认 scan_file，扫描不通过必须抛出异常。

        返回值
            None 设置当前实例的目录路径和扫描回调。仅构造实例不会发出扫描请求。

        使用示例
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.artifacts import ArtifactStore, scan_file

            with TemporaryDirectory() as folder:
                root = Path(folder)
                store = ArtifactStore(root / "data", root / "shared", scan=scan_file)
                assert store.inbox == root / "shared" / "incoming"
        """
        self.trees = data / "trees"
        self.blobs = data / "blobs"
        self.inbox = exchange / "incoming"
        self.exports = exchange / "exports"
        self.scan = scan
        for folder in (self.trees, self.blobs, self.exports):
            folder.mkdir(parents=True, exist_ok=True)

    def materialize(self, filename, digest):
        """核验收件区原件，逐项检查并扫描新文件，然后生成可复用的只读文件树。
        只含一层公共外目录时可去掉该目录，带 __init__.py 的包保留包名。
        原件缺失、摘要不符、越界路径、特殊文件或解包超限时拒绝发布。

        输入参数
            filename (str) 上传时的原文件名，后缀决定按 Python 源码、ZIP、7z 或 TAR 系列格式解析。
            digest (str) 原件字节的 SHA-256 小写十六进制串，也是 incoming 目录中的文件名。

        返回值
            dict 包含 treeDigest 和按路径排序的 files。每项含 path、size（字节）和 sha256。
                treeDigest 按展开后的清单计算，和上传原件的 digest 含义不同。

        使用示例
            # 扫描服务已配置。这里用一个临时收件区模拟上传方按摘要放置原件。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.artifacts import ArtifactStore, hashed

            with TemporaryDirectory() as folder:
                root = Path(folder)
                store = ArtifactStore(root / "node", root / "exchange")
                store.inbox.mkdir()
                content = b"def predict(data): return data"
                digest = hashed(content)
                (store.inbox / digest).write_bytes(content)
                manifest = store.materialize("score.py", digest)
                assert manifest["files"][0]["sha256"] == digest
        """
        archive = self.inbox / safe_digest(digest)
        if archive.is_symlink() or not archive.is_file() or archive.stat().st_size > self.max_archive or hash_file(archive) != digest:
            raise ValueError("模型包原件缺失、超限或与摘要不匹配")
        entries = []
        total = 0

        def store(path, size, stream):
            """读取并核对一个文件条目。它会把字节数计入当前包的展开总量，校验 Python 源码并扫描未入库内容。
            实际长度不符或超过限制时中止处理，通过 finally 清理临时文件。

            输入参数
                path (str) 条目在包内的相对路径，写入前按 safe_path 的规则检查。
                size (int) 声明的解压后字节数，单文件最多 1 GiB，展开总量最多 4 GiB。
                stream (BinaryIO) 位于条目起始位置的二进制流，读完声明长度后须到达结尾。

            返回值
                None 成功时把 path、size 和 sha256 追加到外层 entries，并按内容摘要保存文件。

            使用示例
                # 在 materialize 的条目读取循环中使用局部函数 store。
                from io import BytesIO
                from tianshu_runtime.artifacts import hashed

                source = b"value = 42"
                store("logic.py", len(source), BytesIO(source))
                assert entries[-1]["sha256"] == hashed(source)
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
        elif suffix.endswith(".7z"):
            with tempfile.TemporaryDirectory(dir=self.blobs) as folder:
                dest = Path(folder)
                try:
                    result = subprocess.run(
                        [sys.executable, "-I", "-B", str(Path(__file__).with_name("seven_zip.py")),
                         str(archive.resolve()), str(dest.resolve()), str(self.max_files), str(self.max_file), str(self.max_total)],
                        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=240,
                    )
                except subprocess.TimeoutExpired as error:
                    raise ValueError("7z 模型包解压超时") from error
                if result.returncode == 2:
                    raise ValueError("不支持加密的 7z 模型包，请移除密码后重试")
                if result.returncode:
                    raise ValueError("7z 模型包损坏、超限或含不支持的条目")
                for index, (name, size) in enumerate(json.loads((dest / "manifest.json").read_bytes())):
                    with (dest / str(index)).open("rb") as data:
                        store(name, size, data)
        elif suffix.endswith((".tar", ".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz")):
            mode = "r|" if suffix.endswith(".tar") else "r|gz"
            if suffix.endswith((".tar.bz2", ".tbz2")):
                mode = "r|bz2"
            elif suffix.endswith((".tar.xz", ".txz")):
                mode = "r|xz"
            with tarfile.open(archive, mode=mode) as tar:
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
        """将已校验的文件条目按路径排序，计算目录摘要，然后加锁复用或发布只读文件树。
        缺少 .py 脚本、覆盖平台模块、大小写或 Unicode 归一化后路径冲突时抛出 ValueError。

        输入参数
            entries (list[dict]) 由 materialize 生成的条目。每项包含 path、size 和 sha256，内容须已在本地 blobs 中。

        返回值
            dict 包含 treeDigest 和排序后的 files。最终目录位于 self.trees / treeDigest。

        使用示例
            # store 是当前 ArtifactStore，manifest 来自该实例的 materialize 调用。
            reused = store._tree(list(reversed(manifest["files"])))
            assert reused["treeDigest"] == manifest["treeDigest"]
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

    def preview_tree(self, filename, digest, frozen):
        """复核本节点已扫描的冻结文件树，避免每次切换预览模型都从共享目录重读和解压大包。
        文件树缺失时只允许从同一份已校验原件恢复。文件、路径或清单漂移时拒绝使用。
        """
        entries = frozen["files"]
        identity = safe_digest(frozen["treeDigest"])
        if len(entries) > self.max_files or hashed(encoded(entries)) != identity:
            raise ValueError("冻结模型文件清单不匹配")
        root = self.trees / identity
        if root.is_symlink():
            raise ValueError("冻结模型目录不能为链接")
        if not root.exists():
            restored = self.materialize(filename, digest)
            if restored != frozen:
                raise ValueError("恢复的文件树与冻结模型不一致")
            return restored
        expected = {safe_path(item["path"]): item for item in entries}
        directories = {parent.as_posix() for path in expected for parent in PurePosixPath(path).parents}
        pending = [root]
        total = 0
        while pending:
            folder = pending.pop()
            for child in folder.iterdir():
                name = child.relative_to(root).as_posix()
                attrs = child.lstat()
                if stat.S_ISDIR(attrs.st_mode) and name in directories:
                    pending.append(child)
                    continue
                item = expected.pop(name, None)
                total += attrs.st_size
                if (not item or not stat.S_ISREG(attrs.st_mode) or attrs.st_size != item["size"]
                        or attrs.st_size > self.max_file or total > self.max_total or hash_file(child) != item["sha256"]):
                    raise ValueError("预览文件与冻结模型不一致")
        if expected:
            raise ValueError("冻结模型缺少文件")
        return frozen

    def read(self, tree, path):
        """按清单读取 UTF-8 文本预览。文件不存在、超过 1 MiB、包含空字符或无法按 UTF-8 解码时失败。

        输入参数
            tree (dict) materialize 返回的受信清单，含 treeDigest 和 files，必须来自当前存储。
            path (str) 清单内的相对路径，大小写须与 files 中的 path 一致。

        返回值
            dict 保留原条目的 path、sha256、size，增加解码后的 text 字段。原清单不会被修改。

        使用示例
            # store 是当前 ArtifactStore，manifest 是含 score.py 的文件清单。
            entry = store.read(manifest, "score.py")
            assert entry["path"] == "score.py"
            assert len(entry["text"].encode("utf-8")) == entry["size"]
        """
        entry = next((e for e in tree["files"] if e["path"] == safe_path(path)), None)
        if not entry or entry["size"] > self.max_text:
            raise ValueError("文件不存在或超过文本预览限制")
        content = (self.blobs / entry["sha256"]).read_bytes()
        if b"\0" in content:
            raise ValueError("二进制文件不支持文本预览")
        return {**entry, "text": content.decode("utf-8")}

    def export(self, tree, path):
        """将清单选中的原始文件按内容摘要发布到共享导出目录。相同摘要的文件可直接复用。
        未找到指定条目时抛出 ValueError。

        输入参数
            tree (dict) materialize 返回的受信清单，含 treeDigest 和 files，必须来自当前存储。
            path (str) 待导出的单个文件在清单内的相对路径，可指向文本或二进制文件。

        返回值
            dict 含 path、sha256 和 size。用 sha256 从 exports 目录定位文件，文件正文不包含在返回值中。

        使用示例
            # store 是当前 ArtifactStore，manifest 是含 score.py 的文件清单。
            from tianshu_runtime.artifacts import hash_file

            entry = store.export(manifest, "score.py")
            download = store.exports / entry["sha256"]
            assert hash_file(download) == entry["sha256"]
        """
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
        """按顺序把编辑操作应用到清单副本，发生变化时生成新的 ZIP。原文件树和正在使用的版本保持不变。
        旧摘要不匹配、路径非法或目标已存在时抛出 ValueError，调用方应重新核对清单。

        输入参数
            tree (dict) materialize 返回的受信清单，含 treeDigest 和 files，必须来自当前存储。
            changes (list[dict]) 1 至 128 项操作，均含 op 和 path。修改已有项还要传 expectedOldSha256。
                ADD_TEXT、REPLACE_TEXT 传 text，ADD_FILE、REPLACE_FILE 传收件区文件的 sourceDigest。
                MOVE 另传目标路径 target，REMOVE 只删除指定项。

        返回值
            dict 无变化时仅含 noChange=True，否则含 packageDigest 和 size（字节）。新包存入 exports，尚未发布为模型。

        使用示例
            # store 是当前 ArtifactStore，manifest 是含 score.py 的文件清单。
            entry = store.read(manifest, "score.py")
            edit = {"op": "REPLACE_TEXT", "path": entry["path"],
                    "expectedOldSha256": entry["sha256"], "text": entry["text"] + "\\n# v2"}
            changed = store.change(manifest, [edit])
            assert (store.exports / changed["packageDigest"]).stat().st_size == changed["size"]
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
