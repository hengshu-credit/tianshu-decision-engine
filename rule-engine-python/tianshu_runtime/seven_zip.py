"""7z 只解码到进程指定的编号文件。成员路径不参与磁盘定位，父进程统一核对并扫描。"""
import json
import os
from pathlib import Path
import stat
import sys


def unpack(archive, dest, count, single, total):
    import py7zr
    from py7zr.io import Py7zIO, WriterFactory

    class Sink(Py7zIO):
        def __init__(self, target, size):
            self.file = target.open("xb")
            self.limit = size
            self.written = 0

        def write(self, data):
            if self.written + len(data) > self.limit:
                raise ValueError("7z 条目超限")
            n = self.file.write(data)
            self.written += n
            return n

        def read(self, size=None):
            raise OSError("write-only")

        def seek(self, offset, whence=0):
            return self.file.seek(offset, whence)

        def flush(self):
            self.file.flush()

        def size(self):
            return self.written

        def close(self):
            self.file.close()
            if self.written != self.limit:
                raise ValueError("7z 条目长度不符")

    class Files(WriterFactory):
        def create(self, filename):
            index, size = pending.pop(filename)
            return Sink(dest / str(index), size)

    entries, pending, names = [], {}, set()
    # 打开文件流，按顺序处理固实包，避免按压缩块并发申请解码内存。
    with archive.open("rb") as data, py7zr.SevenZipFile(data, "r", max_extract_size=total) as bundle:
        if bundle.needs_password():
            raise py7zr.exceptions.PasswordRequired("encrypted")
        if len(bundle.files) > count:
            raise ValueError("条目数量超限")
        for item in bundle.files:
            name = item.filename.rstrip("/") if item.is_directory else item.filename
            if not name or len(name) > 512 or name in names or "\\" in name or ":" in name or "\0" in name:
                raise ValueError("条目名称重复或无效")
            if any(part in ("", ".", "..") for part in name.split("/")):
                raise ValueError("条目路径无效")
            names.add(name)
            if item.is_symlink or item.is_junction or item.is_socket:
                raise ValueError("模型包不能包含链接")
            if item.is_directory:
                if item.st_fmt not in (None, 0, stat.S_IFDIR):
                    raise ValueError("目录类型不正确")
                continue
            if not item.is_file or item.st_fmt not in (None, 0, stat.S_IFREG):
                raise ValueError("模型包不能包含特殊文件")
            size = item.uncompressed
            if not isinstance(size, int) or not 0 <= size <= min(single, total):
                raise ValueError("展开体积超限")
            total -= size
            pending[name] = (len(entries), size)
            entries.append((name, size))
        bundle.extractall(factory=Files())
        if pending:
            raise ValueError("7z 缺少文件")
    (dest / "manifest.json").write_text(json.dumps(entries, ensure_ascii=False), encoding="utf-8")


if __name__ == "__main__":
    if os.name == "posix":
        import resource

        resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
        resource.setrlimit(resource.RLIMIT_AS, (1536 << 20, 1536 << 20))
        resource.setrlimit(resource.RLIMIT_CPU, (180, 180))
    from py7zr.exceptions import PasswordRequired

    try:
        unpack(Path(sys.argv[1]), Path(sys.argv[2]), *map(int, sys.argv[3:]))
    except PasswordRequired:
        sys.exit(2)
    except Exception:
        sys.exit(1)
