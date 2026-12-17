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
    """把 CPython 安装前缀按稳定顺序打成未压缩 TAR，跳过缓存和 .pyc 文件，链接仅允许指向前缀内的目标。
    遇到外部链接或不支持的特殊文件时抛出 ValueError，调用方应使用临时文件，完成后再发布。

    输入参数
        prefix (pathlib.Path) 已解析为绝对路径的解释器根目录，归档成员使用相对路径。
        path (pathlib.Path) 位于源目录外的 TAR 输出位置，父目录应已存在，同名文件会被覆盖。

    返回值
        None 在 path 写出包含文件、目录及安全相对链接的解释器归档。

    使用示例
        # 在独立临时目录演示归档，避免覆盖正式解释器文件。
        import tarfile
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.interpreter_store import _archive
        with TemporaryDirectory() as temp:
            folder = Path(temp).resolve()
            prefix = folder / "python"
            prefix.mkdir()
            (prefix / "version.txt").write_text("3.12.12", encoding="utf-8")
            _archive(prefix, folder / "python.tar")
            with tarfile.open(folder / "python.tar") as archive:
                assert archive.getnames() == ["version.txt"]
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
    """按精确版本和主机特征查找冻结的 CPython。首次通过 uv 定位已受管的解释器并归档，节点缺失安装时加锁离线恢复。
    校验归档、安装前缀、可执行文件摘要和 ABI。记录异常或校验失败时拒绝使用该解释器。

    输入参数
        root (pathlib.Path) 可读写的共享环境根目录，快照和归档存入其 interpreters 子目录。
        installs (pathlib.Path) 节点安装根路径，在其同级的同名加 -interpreters 后缀目录恢复解释器。
        version (str) 精确到补丁号的受管 CPython 版本，例如 3.12.12。
        uv (str | pathlib.Path) 受管 uv 可执行文件路径，在没有共享快照时用于查找解释器。
        run (Callable[..., str]) 接收命令参数列表并返回标准输出的执行函数，供查找和探测解释器使用。
        atomic_json (Callable[[pathlib.Path, dict], None]) 把快照记录原子写入指定路径的函数。
        host (dict[str, object]) base_host 返回的主机及基座特征，与版本共同决定快照索引。

    返回值
        tuple[pathlib.Path, dict[str, object]] 已核验的节点解释器路径及冻结记录，包含版本、soabi、归档摘要和可执行文件摘要。

    使用示例
        # 需已安装 uv 及其管理的 CPython 3.12.12。会在临时目录归档并还原整套解释器。
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.environments import atomic_json, run
        from tianshu_runtime.interpreter_store import base_host, managed_interpreter
        with TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            exe, info = managed_interpreter(root, root / "installed", "3.12.12",
                                            "uv", run, atomic_json, base_host())
            assert exe.is_file() and info["version"] == "3.12.12"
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
    """采集环境构建和离线恢复共用的基座特征。读取部署环境变量及当前系统信息，若配置镜像摘要则先检查其格式。

    输入参数
        无

    返回值
        dict[str, object] 包含 profile、imageDigest、system、arch、libc、javaLauncherSha256 和 osRelease 的主机描述。

    使用示例
        from tianshu_runtime.interpreter_store import base_host
        host = base_host()
        print(host["profile"], host["system"], host["arch"])
    """
    archive_digest = os.getenv("PYTHON_BASE_IMAGE_DIGEST", "").removeprefix("sha256:")
    if archive_digest:
        safe_digest(archive_digest)
    java = shutil.which("java")
    return {"profile": os.getenv("PYTHON_BASE_PROFILE", "local-cpu"),
            "imageDigest": archive_digest or None, "system": platform.system(), "arch": platform.machine(),
            "libc": list(platform.libc_ver()), "javaLauncherSha256": hash_file(Path(java).resolve()) if java else None,
            "osRelease": hash_file(Path("/etc/os-release")) if Path("/etc/os-release").is_file() else platform.win32_ver()[1]}
