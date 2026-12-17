"""将 uv 管理的可迁移 CPython 冻结为共享归档，在新节点离线还原并复核解释器和 ABI。"""

import json
import os
import platform
import shutil
import tarfile
import tempfile
from contextlib import nullcontext
from pathlib import Path, PurePosixPath

from filelock import FileLock

from .artifacts import encoded, hash_file, hashed, safe_digest


PROBE = """import json,platform,sys,sysconfig
print(json.dumps(dict(version=platform.python_version(), implementation=sys.implementation.name,
    cacheTag=sys.implementation.cache_tag, soabi=sysconfig.get_config_var('SOABI'),
    platform=sysconfig.get_platform(), prefix=sys.base_prefix, executable=sys.executable)))"""


def _archive(prefix, path):
    """首次冻结时将安装前缀 prefix 下的文件按稳定顺序写入 path 指定的 TAR。
    跳过字节码缓存，仅保留指向安装目录内部的相对链接，遇到外部链接或特殊文件时终止归档。
    """
    with tarfile.open(path, "w") as tar:
        for source in sorted(prefix.rglob("*")):
            relative = source.relative_to(prefix)
            if "__pycache__" in relative.parts or source.suffix == ".pyc":
                continue
            info = tarfile.TarInfo(relative.as_posix())
            if source.is_symlink():
                dest = source.resolve(strict=True)
                if not dest.is_relative_to(prefix):
                    raise ValueError("解释器包含包外符号链接")
                info.type, info.mode = tarfile.SYMTYPE, 0o777
                info.linkname = os.path.relpath(dest, source.parent).replace(os.sep, "/")
                tar.addfile(info)
            elif source.is_dir():
                info.type, info.mode = tarfile.DIRTYPE, 0o755
                tar.addfile(info)
            elif source.is_file():
                st = source.stat()
                info.mode = 0o755 if st.st_mode & 0o111 else 0o644
                info.size = st.st_size
                with source.open("rb") as stream:
                    tar.addfile(info, stream)
            else:
                raise ValueError("解释器包含不支持的特殊文件")


def managed_interpreter(root, installs, version, uv, run, atomic_json, host):
    """初始化环境管理器时，按 CPython 精确版本 version 与主机特征 host 在共享目录 root 查找或创建解释器快照。
    首次通过 run 调用受管 uv 和探测脚本，用 atomic_json 发布记录。按 installs 的同级目录加锁恢复，
    核对摘要、安装前缀和 ABI 后返回节点可执行文件路径与冻结记录。校验失败时拒绝使用该解释器。
    """
    pool = root / "interpreters"
    pool.mkdir(parents=True, exist_ok=True)
    selector = hashed(encoded([version, host]))
    record = pool / (selector + ".json")
    with (nullcontext() if record.is_file() else FileLock(str(record) + ".lock")):
        if not record.is_file():
            managed = Path(run([uv, "--no-config", "python", "find", "--no-project", "--system", "--managed-python", version]))
            info = json.loads(run([managed, "-I", "-B", "-S", "-c", PROBE]))
            if info["implementation"] != "cpython" or info["version"] != version:
                raise ValueError("受管解释器与指定精确版本不一致")
            prefix = Path(info.pop("prefix")).resolve(strict=True)
            executable = Path(info.pop("executable")).resolve(strict=True)
            info["file"] = executable.relative_to(prefix).as_posix()
            info["executableSha256"] = hash_file(executable)
            with tempfile.TemporaryDirectory(dir=pool) as staging:
                tmp = Path(staging) / "python.tar"
                _archive(prefix, tmp)
                info["sha256"] = hash_file(tmp)
                info["bytes"] = tmp.stat().st_size
                archive = pool / (info["sha256"] + ".tar")
                if not archive.exists():
                    tmp.replace(archive)
            atomic_json(record, info)
        info = json.loads(record.read_bytes())
    digest = safe_digest(info["sha256"])
    rel = PurePosixPath(info["file"])
    if (rel.is_absolute() or not rel.parts or ".." in rel.parts or ":" in info["file"] or "\\" in info["file"]
            or info.get("implementation") != "cpython" or info.get("version") != version):
        raise ValueError("冻结解释器记录无效")
    safe_digest(info["executableSha256"])
    archive = pool / (digest + ".tar")
    dest = installs.parent / (installs.name + "-interpreters") / digest
    dest.parent.mkdir(parents=True, exist_ok=True)
    with FileLock(str(dest) + ".lock"):
        ready = dest / ".tianshu-interpreter"
        executable = dest / info["file"]
        if not ready.is_file():
            if not archive.is_file() or archive.stat().st_size != info["bytes"] or hash_file(archive) != digest:
                raise ValueError("离线解释器制品缺失或摘要不符")
            with tempfile.TemporaryDirectory(dir=dest.parent) as staging:
                tmp = Path(staging) / "interpreter"
                tmp.mkdir()
                with tarfile.open(archive, "r:") as tar:
                    tar.extractall(tmp, filter="data")
                staged_executable = (tmp / info["file"]).resolve(strict=True)
                if not staged_executable.is_relative_to(tmp.resolve()) or hash_file(staged_executable) != info["executableSha256"]:
                    raise ValueError("归档解释器可执行文件摘要不符")
                probe = json.loads(run([tmp / info["file"], "-I", "-B", "-S", "-c", PROBE]))
                if (probe["version"] != version or probe["implementation"] != "cpython" or
                        Path(probe["prefix"]).resolve() != tmp or probe["soabi"] != info["soabi"]):
                    raise ValueError("恢复的解释器 ABI 或安装前缀不一致")
                (tmp / ready.name).write_text(digest, encoding="ascii")
                tmp.rename(dest)
        if (ready.read_text(encoding="ascii") != digest or not executable.resolve().is_relative_to(dest.resolve())
                or hash_file(executable) != info["executableSha256"]):
            raise ValueError("节点解释器摘要不一致")
    return executable, info


def base_host():
    """构建与恢复共用当前主机的基座信息。返回部署配置、可选镜像摘要、系统与架构、运行库及 Java 启动器等指纹，供选择解释器快照。"""
    archive_digest = os.getenv("PYTHON_BASE_IMAGE_DIGEST", "").removeprefix("sha256:")
    if archive_digest:
        safe_digest(archive_digest)
    java = shutil.which("java")
    return {"profile": os.getenv("PYTHON_BASE_PROFILE", "local-cpu"),
            "imageDigest": archive_digest or None, "system": platform.system(), "arch": platform.machine(),
            "libc": list(platform.libc_ver()), "javaLauncherSha256": hash_file(Path(java).resolve()) if java else None,
            "osRelease": hash_file(Path("/etc/os-release")) if Path("/etc/os-release").is_file() else platform.win32_ver()[1]}
