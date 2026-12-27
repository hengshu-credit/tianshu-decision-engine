"""用受管 CPython 和 uv 构建环境；保留锁文件和实际平台的完整 Wheel 以供离线恢复。"""
import json
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import tomllib
from urllib.parse import unquote

from filelock import FileLock
import packaging
from packaging.requirements import Requirement
from packaging.specifiers import SpecifierSet
from packaging.utils import canonicalize_name
from packaging.version import InvalidVersion, Version

from . import download_sources, hscredit
from .artifacts import encoded, hash_file, hashed, safe_digest
from .devices import PROFILES, TORCH_SUFFIX, check_device, device_sources
from .interpreter_store import base_host, managed_interpreter
from .wheelhouse import SCATTER, Wheelhouse, scope, wheel_name

# 目录登记信息不参与环境内容摘要，也不继承到派生环境。
CATALOG_FIELDS = {"envDigest", "projectId", "id", "name", "catalogRevision"}


def atomic_json(path, value):
    """将配置或作业状态编码为 JSON，在目标目录创建临时文件，刷新并同步到磁盘后原子替换目标。
    写入失败时清理临时文件并传播异常，避免其他副本读到尚未写完的记录。

    输入参数
        path (pathlib.Path) 目标 JSON 文件路径，缺失的父目录自动创建，同名旧文件会被替换。
        value (object) 可由平台 JSON 编码器序列化的记录，例如版本描述或构建状态。

    返回值
        None 成功后 path 指向新内容。

    使用示例
        import json
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.environments import atomic_json
        with TemporaryDirectory() as temp:
            path = Path(temp) / "jobs" / "state.json"
            atomic_json(path, {"status": "ready"})
            assert json.loads(path.read_bytes()) == {"status": "ready"}
    """
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as out:
        tmp = Path(out.name)
        try:
            out.write(encoded(value))
            out.flush()
            os.fsync(out.fileno())
            out.close()
            os.replace(tmp, path)
        finally:
            tmp.unlink(missing_ok=True)


def run(args, cwd=None, **settings):
    """以环境构建器限定的环境变量执行受信命令，只有 uv 自动继承受管索引凭据。运行上限 900 秒。
    非零退出时过滤诊断尾部的 URL 和已继承的索引密码后抛出 ValueError，超时则传播 TimeoutExpired。

    输入参数
        args (list[str | pathlib.Path]) 命令参数列表，首项为可执行文件，不经过 shell 解析。
        cwd (str | pathlib.Path | None) 子进程的工作目录，默认 None 表示沿用当前目录。
        settings (dict[str, str]) 以额外关键字传入的环境变量，覆盖同名默认值，仅可来自可信部署配置。

    返回值
        str 按 UTF-8 解码并去除首尾空白的标准输出。

    使用示例
        import sys
        from tianshu_runtime.environments import run
        version = run([sys.executable, "-I", "-c", "import platform; print(platform.python_version())"])
        assert version.startswith("3.12.")
    """
    # Jobs receive deployer-supplied uv networking settings, never model-supplied options.
    env = {k: v for k, v in os.environ.items() if k in {
        "PATH", "SYSTEMROOT", "TEMP", "TMP", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA",
        "HTTPS_PROXY", "HTTP_PROXY", "NO_PROXY", "SSL_CERT_FILE", "UV_CACHE_DIR", "UV_PYTHON_INSTALL_DIR", "UV_OFFLINE"}}
    if Path(args[0]).stem == "uv":
        env.update({k: v for k, v in os.environ.items() if re.fullmatch(r"UV_INDEX_[A-Z0-9_]+_(USERNAME|PASSWORD)", k)})
    env.update(UV_NO_PROGRESS="1", UV_LINK_MODE="copy", PYTHONUTF8="1", UV_PYTHON_DOWNLOADS="never")
    proc = subprocess.run(args, cwd=cwd, env={**env, **settings}, stdin=subprocess.DEVNULL,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=900, text=True,
                          encoding="utf-8", errors="replace")
    if proc.returncode:
        detail = re.sub(r"https?://\S+", "[受管来源]", proc.stderr[-1600:])
        for k, val in env.items():
            if k.endswith("_PASSWORD") and val:
                detail = detail.replace(val, "[凭据]")
        raise ValueError("环境构建失败 " + Path(args[0]).name + " " + detail)
    return proc.stdout.strip()


def interpreter(prefix):
    """按当前操作系统拼接虚拟环境中的 Python 启动路径，供安装依赖和启动 Worker 使用。此处不创建环境或检查文件是否存在。

    输入参数
        prefix (pathlib.Path) 虚拟环境根目录。

    返回值
        pathlib.Path Windows 使用 Scripts/python.exe，其他平台使用 bin/python。

    使用示例
        from pathlib import Path
        from tianshu_runtime.environments import interpreter
        assert interpreter(Path("env")).name in {"python", "python.exe"}
    """
    return prefix / ("Scripts/python.exe" if os.name == "nt" else "bin/python")


class Environments:
    """管理共享冻结制品及节点本地安装。初始化时准备精确版本的解释器和平台 SDK，build 发布版本，resolve 按项目恢复。
    同一内容可复用安装目录，版本主键还绑定项目与环境名称。初始化可能建立目录、归档解释器并离线构建 SDK。

    输入参数
        root (str | pathlib.Path) 可读写的共享根目录，保存解释器、SDK、Wheel、锁文件和版本目录。
        version (str) 受管 CPython 的完整 3.12 补丁版本，须与解释器实际版本一致。
        installs (str | pathlib.Path | None) 节点本地的虚拟环境安装根目录，默认使用 root 下的 installed。

    返回值
        Environments 绑定当前平台指纹、解释器和 Wheel 兼容标签顺序的环境管理器实例。

    使用示例
        # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime.environments import Environments
        with TemporaryDirectory() as temp:
            root = Path(temp)
            envs = Environments(root / "state", "3.12.12")
            assert envs.catalog(11) == []
    """
    def __init__(self, root, version, installs=None):
        """建立版本目录和节点安装目录，定位 uv 与受管 CPython，准备 SDK 后计算基座摘要和目标解释器的 Wheel 标签顺序。
        版本格式不合法、缺少受管工具或冻结制品校验失败时中止初始化。

        输入参数
            root (str | pathlib.Path) 可读写的共享根目录，保存解释器、SDK、Wheel、锁文件和版本目录。
            version (str) 受管 CPython 的完整 3.12 补丁版本，须与解释器实际版本一致。
            installs (str | pathlib.Path | None) 节点本地的虚拟环境安装根目录，默认使用 root 下的 installed。

        返回值
            None 在实例中登记 python、runtime、sdk、base_digest、tags 及仓库路径。初始化会写入本地或共享缓存。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12", installs=root / "node")
                assert envs.python.is_file() and envs.runtime["version"] == "3.12.12"
        """
        self.root = Path(root).resolve()
        self.installs = Path(installs or self.root / "installed").resolve()
        self.installs.mkdir(exist_ok=True, parents=True)
        self.catalog_dir = self.root / "catalog"
        self.catalog_dir.mkdir(exist_ok=True, parents=True)
        if not re.fullmatch(r"3\.12\.\d+", version):
            raise ValueError("需要经基座验证的 CPython 精确版本")
        self.version = version
        self.uv = shutil.which("uv")
        if not self.uv:
            raise ValueError("缺少受管 uv")
        self.store = Wheelhouse(self.root, atomic_json)
        host = base_host()
        self.python, self.runtime = managed_interpreter(self.root, self.installs, version, self.uv, run, atomic_json, host)
        self.sdk = self._sdk()
        self.base = {**host, "interpreter": self.runtime, "sdkSha256": self.sdk["sha256"], "protocol": 1}
        self.base_digest = hashed(encoded(self.base))
        tag_script = ("import json,sys;sys.path.insert(0,sys.argv[1]);from packaging.tags import sys_tags;"
                      "print(json.dumps([str(t) for t in sys_tags()]))")
        taglist = json.loads(run([self.python, "-I", "-S", "-B", "-c", tag_script,
                                  Path(packaging.__file__).resolve().parent.parent]))
        self.tags = {tag: i for i, tag in enumerate(taglist)}

    def _sdk(self):
        """按 SDK 源文件与构建配置的内容摘要定位已核验的 Wheel。缓存缺失或内容不符时持锁离线构建，写入制品仓库并原子发布记录。
        Wheel 摘要参与基座校验，已有环境可能因 SDK 变化而不再兼容。

        输入参数
            无

        返回值
            dict[str, object] 平台 SDK 的文件记录，包含 name、version、file、sha256 和兼容标签。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                sdk = envs._sdk()
                assert sdk["name"] == "tianshu-model" and sdk["sha256"] == envs.sdk["sha256"]
        """
        source = Path(__file__).resolve().parent.parent / "tianshu"
        identity = hashed(b"".join((source / f).read_bytes().replace(b"\r\n", b"\n") for f in
                                   ("__init__.py", "pyproject.toml", "build_backend.py")))
        folder = self.root / "sdk" / identity
        folder.mkdir(parents=True, exist_ok=True)
        record = folder / "wheel.json"
        if record.is_file():
            row = json.loads(record.read_bytes())
            if self.store.path(row).is_file() and hash_file(self.store.path(row)) == row["sha256"]:
                return row
        with FileLock(str(folder / "build.lock")):
            if record.is_file():
                row = json.loads(record.read_bytes())
                if self.store.path(row).is_file() and hash_file(self.store.path(row)) == row["sha256"]:
                    return row
            with tempfile.TemporaryDirectory(dir=folder) as work:
                run([self.uv, "--offline", "--no-config", "build", "--wheel", "--python", self.python,
                     "--out-dir", work, source])
                wheel, = Path(work).glob("*.whl")
                row = self.store.store(wheel)
            atomic_json(record, row)
            return row

    def register_wheel(self, project, path, expected=None):
        """把已审核的依赖交给仓库核验并登记为项目可用的私有 Wheel。禁止替换平台 SDK 或将同一项目下的同名文件重新指向不同内容。

        输入参数
            project (int | str) 所属项目的数字主键或十进制文本，0 表示全局。
            path (str | pathlib.Path) 已审核的本地 Wheel 文件，须为普通文件且名称与包元数据一致。
            expected (str | None) 通过独立渠道取得的批准 SHA-256 十六进制摘要，默认 None 表示不额外核对指定摘要。

        返回值
            dict[str, object] 通过校验并登记的 Wheel 元数据，包含文件名、包版本、摘要、兼容标签和可选的依赖声明。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            # APPROVED_WHEEL 指向已审核的非 SDK 包，APPROVED_SHA256 是独立批准的摘要。
            import os
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                row = envs.register_wheel(11, os.environ["APPROVED_WHEEL"], os.environ["APPROVED_SHA256"])
                assert row["sha256"] == os.environ["APPROVED_SHA256"]
        """
        return self.store.register(project, path, expected)

    def private_wheels(self, project):
        """查询项目可选择的私有 Wheel，包含全局批准的包。仅列出登记记录，不执行依赖解析、下载或安装。

        输入参数
            project (int | str) 查询项目的数字主键或十进制文本，同时允许读取全局版本。

        返回值
            list[dict] 先全局、后项目的登记清单，projectId 为 None 时表示全局批准。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                rows = envs.private_wheels(11)
                assert all(row["projectId"] in (None, 11) for row in rows)
        """
        return self.store.private(project)

    @staticmethod
    def requirements(values):
        """使用 packaging 解析每条依赖并规范化、去重和排序。拒绝直接 URL、多行输入、非列表或超过大小限制的声明。

        输入参数
            values (list[str]) 至多 200 条包版本要求，每条不超过 512 个字符，允许附带版本区间或环境标记。

        返回值
            list[str] 排序后的唯一依赖声明，非法要求将触发 ValueError 或其子类。

        使用示例
            from tianshu_runtime.environments import Environments
            specs = Environments.requirements(["packaging==25.0", "packaging==25.0"])
            assert specs == ["packaging==25.0"]
        """
        if not isinstance(values, list) or len(values) > 200:
            raise ValueError("环境依赖最多 200 项")
        normalized = set()
        for raw in values:
            if not isinstance(raw, str) or len(raw) > 512 or "\n" in raw:
                raise ValueError("依赖格式无效")
            item = Requirement(raw)
            if item.url is not None:
                raise ValueError("依赖必须来自受管 Wheel 索引")
            normalized.add(str(item))
        return sorted(normalized)

    def dependency_change(self, project, source, operation, package, version="", requirements=None):
        """按源版本验证依赖操作，不接受客户端提交的锁文件、路径、索引或安装命令。

        输入参数
            project (str) 必须与版本所属项目相同，全局为 0。
            source (str) 环境版本 ID。
            operation (str) ADD、REMOVE、UPGRADE 或 REINSTALL。
            package (str) 包名，按 Python 包名规则比较。
            version (str) 新增或升级的精确版本，空串由受管源解析。
            requirements (list[str] | None) 批量新增时每行一条声明，支持空行和注释。

        返回值
            dict 可写入构建作业的规范变更记录。

        使用示例
            change = envs.dependency_change("11", env_id, "UPGRADE", "packaging", "25.0")
        """
        if operation not in {"ADD", "REMOVE", "UPGRADE", "REINSTALL"}:
            raise ValueError("未知的依赖操作")
        desc = self._manifest(scope(project), source)
        if int(project) != (desc["projectId"] or 0):
            raise ValueError("请在环境所属项目内管理依赖")
        direct = {canonicalize_name(Requirement(item).name) for item in desc["requirements"]}
        if requirements:
            if operation != "ADD" or package or version or len(requirements) > 400:
                raise ValueError("请单独提交新增依赖清单，最多 400 行（含注释）")
            additions = []
            for number, line in enumerate(requirements, 1):
                raw = re.sub(r"(^|\s+)#.*$", "", line).strip()
                if not raw:
                    continue
                try:
                    spec, = self.requirements([raw])
                except ValueError as error:
                    raise ValueError(f"第 {number} 行不是有效的受管依赖声明，请检查包名和版本约束") from error
                label = canonicalize_name(Requirement(spec).name)
                if label in direct or label == "tianshu-model":
                    raise ValueError(f"第 {number} 行的 {label} 已存在，请从依赖列表管理")
                additions.append(spec)
            if not additions:
                raise ValueError("请至少填写一项新增依赖")
            additions = sorted(set(additions))
            self.requirements([*desc["requirements"], *additions])
            return {"sourceId": source, "operation": operation, "requirements": additions}
        if len(package) > 200 or not re.fullmatch(r"[A-Za-z0-9](?:[A-Za-z0-9._-]*[A-Za-z0-9])?", package):
            raise ValueError("请填写有效的 Python 包名")
        package = canonicalize_name(package)
        if len(version) > 128 or (version and operation not in {"ADD", "UPGRADE"}):
            raise ValueError("目标版本无效")
        try:
            version = str(Version(version)) if version else ""
        except InvalidVersion as error:
            raise ValueError("请填写有效的目标版本号，例如 2.2.6") from error
        installed = dict(item.split("==", 1) for item in desc["dependencies"])
        if package == "tianshu-model" and operation != "REINSTALL":
            raise ValueError("平台 SDK 随运行时升级，不能单独增删或替换")
        if operation == "ADD" and package in direct:
            raise ValueError("已存在同名直接依赖，请选择升级或重装")
        if operation == "REMOVE" and package not in direct:
            raise ValueError("只能移除直接依赖，间接依赖由引用它的软件包决定")
        if operation in {"UPGRADE", "REINSTALL"} and package not in installed:
            raise ValueError("此环境未安装该依赖")
        if operation == "UPGRADE" and version and Version(version) <= Version(installed[package]):
            raise ValueError("升级目标必须高于当前版本 " + installed[package])
        return {"sourceId": source, "operation": operation, "packageName": package, "version": version}

    def apply_dependency_change(self, project, change, job_id, source_settings=None):
        """从原版本生成隔离的候选环境。重装只使用原锁及已验摘要的 Wheel，其他操作沿用原锁作为解析起点。

        输入参数
            project (str) 作业所属项目。
            change (dict) dependency_change 校验后的单包操作。
            job_id (str) 作业号，确保重装使用新安装目录，同一作业恢复时可复用。
            source_settings (dict | None) 入队时保存的下载源设置，未指定时从原环境读取。

        返回值
            dict 已完整安装和核验的环境版本清单。

        使用示例
            desc = envs.apply_dependency_change("11", change, job["jobId"])
        """
        project = scope(project)
        source = self._manifest(project, change["sourceId"])
        if int(project) != (source["projectId"] or 0):
            raise ValueError("环境与作业所属项目不一致")
        operation, target, version = change["operation"], change.get("packageName"), change.get("version")
        if source_settings is None:
            source_settings = download_sources.settings(self, project, source["id"])
        folder = self.root / "locks" / source["envDigest"]
        lock = (folder / "uv.lock").read_bytes()
        if hashed(lock) != source["lockDigest"]:
            raise ValueError("源环境锁文件摘要不匹配")
        if operation == "REINSTALL":
            check_device(source["profile"])
            config = (folder / "pyproject.toml").read_bytes()
            if hashed(config) != source["pyprojectDigest"]:
                raise ValueError("源环境项目文件摘要不匹配")
            env = {k: v for k, v in source.items() if k not in CATALOG_FIELDS}
            env["dependencyChange"] = {**change, "installationId": job_id}
            return self._save(project, source["name"], env, lock, config, source_settings)

        # 清单已经展开了模板的所有声明，修改模板包后切到自定义，防止模板把旧版本加回来。
        requirements = []
        replaced = False
        for raw in source["requirements"]:
            req = Requirement(raw)
            if canonicalize_name(req.name) == target:
                if operation == "REMOVE":
                    continue
                if operation == "UPGRADE" and (req.marker is None or req.marker.evaluate()):
                    req.specifier = SpecifierSet("==" + version if version else "")
                    replaced = True
            requirements.append(str(req))
        if change.get("requirements"):
            requirements.extend(change["requirements"])
        elif operation == "ADD" or (operation == "UPGRADE" and not replaced):
            requirements.append(target + ("==" + version if version else ""))
        profile = source["profile"]
        if not set(PROFILES[profile]).issubset(requirements):
            profile = "custom"
        builder = download_sources.scoped(self, source_settings)
        if source_settings["url"]:
            change = {**change, "downloadSource": {k: source_settings[k] for k in ("url", "trustedHost")}}
        return builder.build(project, source["name"], requirements, profile=profile, previous=(source, lock, change))

    def migration_lock(self, dependencies, python_version, requirements):
        """只接受源环境的精确版本清单；不接收锁文件、下载地址、安装选项或解释器。"""
        if python_version != self.version:
            raise ValueError(f"迁移环境的 Python 精确版本必须与目标 {self.version} 一致")
        if not isinstance(dependencies, list) or not 1 <= len(dependencies) <= 4096:
            raise ValueError("迁移锁定依赖清单须包含 1 到 4096 项")
        locked = {}
        for raw in dependencies:
            if not isinstance(raw, str) or len(raw) > 512 or not re.fullmatch(r"[A-Za-z0-9._-]+==[^\s=]+", raw):
                raise ValueError("迁移锁定依赖必须是精确的 name==version")
            label, version = raw.split("==")
            label = canonicalize_name(label, validate=True)
            if str(Version(version)) != version:
                raise ValueError("迁移锁定依赖必须使用规范的精确版本号")
            if label in locked:
                raise ValueError(f"迁移锁定依赖中存在重复包名 {label}")
            locked[label] = version
        if locked.get("tianshu-model") != self.sdk["version"]:
            raise ValueError("迁移锁定依赖缺少平台 SDK 或 SDK 版本与目标不一致")
        for req in map(Requirement, requirements):
            if req.marker is not None and not req.marker.evaluate({"python_full_version": self.version}):
                continue
            label = canonicalize_name(req.name)
            if label not in locked or not req.specifier.contains(locked[label], prereleases=True):
                raise ValueError(f"迁移锁定依赖缺少 {label} 或与直接声明不相容")
        return locked

    def build(self, project, name, requirements, *, profile="cpu", previous=None,
              locked_dependencies=None, python_version=None):
        """按运行设备、受管软件源和目标平台选择二进制包，使用 uv 生成并复核锁文件。
        缺失制品可能触发下载。锁定并离线安装成功后才发布目录记录，未批准来源、版本冲突或缺少兼容 Wheel 时失败。

        输入参数
            project (int | str) 所属项目的数字主键或十进制文本，0 表示全局。
            name (str) 非空的环境展示名，最多 100 个字符，参与生成版本标识。
            requirements (list[str]) 直接依赖声明。空列表只安装平台 SDK，hscredit[all] 选择最新稳定版。
            profile (str) 运行基座 cpu 或 gpu。旧模板标识仍可用于迁移和重建。
            previous (tuple | None) 单包变更时由主管传入原环境、已核验锁文件字节及变更记录。
            locked_dependencies (list[str] | None) 迁移时含 SDK 和所有间接依赖的精确清单，不替换直接声明。
            python_version (str | None) 迁移时源环境的完整 CPython 版本。

        返回值
            dict[str, object] 含 id、projectId、envDigest、dependencies、wheels 和锁文件摘要的版本描述。id 用于授权查询，envDigest 用于按内容复用安装。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            # 实际构建一次只含 SDK 的测试环境，不额外请求第三方包。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                desc = envs.build(11, "标准库评分", [], profile="custom")
                assert desc["projectId"] == 11 and len(desc["id"]) == 64
        """
        project = scope(project)
        check_device(profile)
        requirements = self.requirements(sorted(set(self.requirements(requirements)) | set(PROFILES[profile])))
        if not isinstance(name, str) or not name.strip() or len(name) > 100:
            raise ValueError("环境名称无效")
        builder = device_sources(self, profile)
        locked = None
        if locked_dependencies is not None or python_version is not None:
            # 任务可能由其他副本接管，按实际执行节点的解释器、SDK 和展开后的模板重新核验。
            locked = self.migration_lock(locked_dependencies, python_version, requirements)
        else:
            requirements = hscredit.pin_latest(builder, project, requirements)
        return builder._build(project, name, requirements, profile, previous, locked)

    def _build(self, project, name, requirements, profile, previous, locked=None):
        """在本次作业的设备和软件源范围内解析、冻结并安装依赖。"""
        parsed = [Requirement(r) for r in requirements]
        lock_options = []
        if previous:
            original, old_lock, change = previous
            target = change.get("packageName")
            installed = dict(item.split("==", 1) for item in original["dependencies"])
            if change["operation"] == "UPGRADE":
                lock_options = ["--upgrade-package", target]
            # 私有包在 uv 解析前就选择具体 Wheel，优先保持其他直接私有包的原版本。
            original_names = {canonicalize_name(Requirement(raw).name) for raw in original["requirements"]}
            for label in sorted({canonicalize_name(req.name) for req in parsed} & original_names):
                if label != target and label in installed:
                    parsed.append(Requirement(label + "==" + installed[label]))
        # uv 仅为项目声明的包绑定显式索引。全量环境的 torch 是间接依赖，也必须走对应设备的源。
        markers = {"python_full_version": self.version} if locked is not None else None
        active = [r for r in parsed if r.marker is None or r.marker.evaluate(markers)]
        if locked is not None:
            parsed = active
        names = {canonicalize_name(r.name) for r in active}
        bind_torch = "torch" not in names and (
            bool(names & {"torchvision", "torchaudio", "torch-geometric"}) or
            any(canonicalize_name(r.name) == "hscredit" and r.extras & {"all", "graph", "net"} for r in active))
        if bind_torch:
            parsed.append(Requirement("torch"))
        selected = self.store.select_private(project, parsed, self.tags, profile=profile, locked=locked)
        hscredit.add_compatibility_wheels(self, project, parsed, selected, locked=locked)
        selected["tianshu-model"] = self.sdk
        pins = [*requirements, "tianshu-model==" + self.sdk["version"]]
        if locked is not None:
            # 仅给本次 uv 解析附加完整版本约束，环境目录中的 requirements 仍是原直接声明。
            pins.extend(f"{k}=={v}" for k, v in locked.items())
        if bind_torch:
            pins.append("torch")
        # uv source bindings belong to project requirements; pin the private transitive closure too.
        pins.extend(f"{w['name']}=={w['version']}" for w in selected.values())
        required_names = {canonicalize_name(r.name) for r in parsed}
        if locked is not None:
            required_names.update(locked)
        if "torch-scatter" in required_names and "torch-scatter" not in selected:
            if profile == "gpu":
                raise ValueError("GPU 基座需要先登记与 CUDA 和 PyTorch 匹配的 torch-scatter Wheel")
            if locked is not None and (locked["torch-scatter"] != "2.1.2+pt25cpu" or locked.get("torch") != "2.5.1+cpu"):
                raise ValueError("迁移锁定版本与受管 PyG Wheel 不一致")
            tag = "win_amd64" if sys.platform == "win32" else "linux_x86_64"
            if f"cp312-cp312-{tag}" not in self.tags:
                raise ValueError("当前目标平台缺少已验收的 PyG 原生 Wheel")
            filename = f"torch_scatter-2.1.2+pt25cpu-cp312-cp312-{tag}.whl"
            scatter = {"name": "torch-scatter", "version": "2.1.2+pt25cpu", "file": filename, "sha256": SCATTER[tag]}
            self.store.fetch(scatter, "https://data.pyg.org/whl/torch-2.5.0%2Bcpu/" + filename.replace("+", "%2B"))
            selected["torch-scatter"] = scatter
            pins.append("torch==2.5.1+cpu")
            required_names.add("torch")
        with tempfile.TemporaryDirectory(dir=self.root) as work:
            work = Path(work)
            sources = {}
            for k, w in selected.items():
                local = work / "wheelhouse" / w["sha256"] / w["file"]
                local.parent.mkdir(parents=True, exist_ok=True)
                source = self.store.path(w)
                if not source.is_file() or hash_file(source) != w["sha256"]:
                    raise ValueError("已批准 Wheel 缺失或摘要不符")
                try:
                    os.link(source, local)
                except OSError:
                    shutil.copyfile(source, local)
                sources[k] = "{ path = " + json.dumps(local.relative_to(work).as_posix()) + " }"
            indexes = {}
            for k in required_names - selected.keys():
                if k in self.store.routes:
                    index = self.store.routes[k]
                    sources[k] = "{ index = " + json.dumps(index) + " }"
                    indexes[index] = self.store.indexes[index]["url"]
            marker = f"sys_platform == '{sys.platform}' and platform_machine == '{platform.machine()}'"
            pyproject = ('[project]\nname = "tianshu-managed-environment"\nversion = "0"\n'
                         f'requires-python = "=={self.version}"\ndependencies = {json.dumps(sorted(set(pins)))}\n'
                         f'[tool.uv]\npackage = false\nenvironments = {json.dumps([marker])}\n[tool.uv.sources]\n'
                         + "".join(f"{json.dumps(k)} = {sources[k]}\n" for k in sorted(sources))
                         + "".join(f'[[tool.uv.index]]\nname = {json.dumps(k)}\nurl = {json.dumps(indexes[k])}\nexplicit = true\n'
                                   for k in sorted(indexes)))
            (work / "pyproject.toml").write_text(pyproject, encoding="utf-8")
            if previous and all(pkg["source"]["registry"].rstrip("/") in self.store.urls
                                for pkg in tomllib.loads(old_lock.decode())["package"] if "registry" in pkg["source"]):
                (work / "uv.lock").write_bytes(old_lock)
            registry = self.store.default_index
            trust = ["--allow-insecure-host", self.store.trusted_host] if self.store.trusted_host else []
            run([self.uv, "--no-config", "lock", "--no-build", "--default-index", registry, "--python", self.python,
                 *trust, *lock_options], cwd=work)
            lock = (work / "uv.lock").read_text(encoding="utf-8")
            resolved = tomllib.loads(lock)
            for package in resolved["package"]:
                source = package["source"]
                if not (source.get("virtual") == "." or source.get("registry", "").rstrip("/") in self.store.urls or
                        source.get("path") in {"wheelhouse/" + w["sha256"] + "/" + w["file"] for w in selected.values()}):
                    raise ValueError("锁文件包含未批准的依赖来源")
            plan = json.loads(run([self.uv, "--no-config", "sync", "--locked", "--dry-run", "--output-format", "json",
                                   "--default-index", registry, "--no-dev", "--no-install-project", "--no-editable",
                                   "--no-build", "--python", self.python, *trust], cwd=work))
            inventory = {canonicalize_name(row["name"]): row["version"] for row in plan["sync"]["changes"]
                         if row["action"] == "installed"}
            if inventory.get("tianshu-model") != self.sdk["version"]:
                raise ValueError("uv 未报告环境内的 SDK")
            if locked is not None and inventory != locked:
                raise ValueError("目标环境的完整依赖解析结果与迁移锁定清单不一致")
            if "torch" in inventory and profile in TORCH_SUFFIX:
                suffix = TORCH_SUFFIX[profile]
                if not inventory["torch"].endswith(suffix):
                    raise ValueError(f"当前基座要求 PyTorch {suffix}，实际解析到 {inventory['torch']}")
            if previous and change["operation"] == "UPGRADE":
                if target not in inventory or Version(inventory[target]) <= Version(installed[target]):
                    raise ValueError(f"{target} 没有高于 {installed[target]} 的兼容版本")
            if previous and change["operation"] == "ADD" and target and target not in inventory:
                raise ValueError(f"安装计划中缺少 {target}")
            wheels = self._freeze_wheels(resolved, inventory, selected)
        env = {"baseProfileDigest": self.base_digest, "pythonVersion": self.version, "requirements": requirements,
               "interpreter": self.runtime, "sdk": self.sdk, "baseProfile": self.base, "profile": profile,
               "dependencies": sorted([f"{k}=={v}" for k, v in inventory.items()]), "wheels": wheels,
               "lockDigest": hashed(lock.encode()), "pyprojectDigest": hashed(pyproject.encode())}
        if previous:
            env["dependencyChange"] = change
        return self._save(project, name, env, lock.encode(), pyproject.encode(), getattr(self, "source_settings", None),
                          verify_reuse=locked is not None)

    def _save(self, project, name, env, lock, config, source_settings=None, *, verify_reuse=False):
        """写入环境锁文件并离线安装，校验通过后原子登记版本。

        输入参数
            project (str) 环境所属项目。
            name (str) 环境名称。
            env (dict) 待冻结清单。
            lock (bytes) uv.lock 内容。
            config (bytes) pyproject.toml 内容。
            source_settings (dict | None) 候选环境首次登记时继承的下载偏好。
            verify_reuse (bool) 迁移命中已有安装时也须重新核验真实安装清单。

        返回值
            dict 含版本 ID 和环境摘要的完整清单。

        使用示例
            desc = envs._save("11", "评分", env, lock, config)
        """
        digest = hashed(encoded(env))
        folder = self.root / "locks" / digest
        folder.mkdir(exist_ok=True, parents=True)
        with FileLock(str(folder / "write.lock")):
            (folder / "uv.lock").write_bytes(lock)
            (folder / "pyproject.toml").write_bytes(config)
            self._install(digest, env, verify_reuse=verify_reuse)
        owner = None if project == "0" else int(project)
        version_id = hashed(encoded([owner, name, digest]))
        desc = {**env, "id": version_id, "name": name, "projectId": owner, "envDigest": digest}
        if source_settings:
            download_sources.save(self, version_id, source_settings, inherit=True)
        # 同名同内容仍共享版本 ID。控制台用递增序号区分删除后的重新构建和旧任务回执。
        path = self.catalog_dir / (version_id + ".json")
        with FileLock(str(path) + ".lock"):
            previous = json.loads(path.read_bytes()) if path.exists() else {}
            desc["catalogRevision"] = previous.get("catalogRevision", 0) + 1
            atomic_json(path, desc)
        return desc

    def _freeze_wheels(self, lock, inventory, selected):
        """按锁文件和实际安装计划为每个包选定一个 Wheel。优先复用绑定的本地制品，其余按平台标签优先级选择并校验下载。
        包名版本不匹配、来源不受信或找不到匹配当前 ABI 的文件时拒绝冻结。

        输入参数
            lock (dict[str, object]) 解析 uv.lock 后的结构，package 数组含每个版本及可供选择的 wheels。
            inventory (dict[str, str]) 实际安装计划的规范包名到精确版本号的映射。
            selected (dict[str, dict]) 已绑定的本地包名与核准制品记录，包含平台 SDK。

        返回值
            list[dict[str, str]] 按包名排列的文件清单，每项保留 name、version、file 和 sha256。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            # 只演示已入库 SDK 的冻结分支，其他包可能触发受管下载。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                sdk = envs.sdk
                package = {"name": sdk["name"], "version": sdk["version"]}
                rows = envs._freeze_wheels({"package": [package]}, {sdk["name"]: sdk["version"]}, {sdk["name"]: sdk})
                assert rows[0]["sha256"] == sdk["sha256"]
        """
        all_packages = {(canonicalize_name(p["name"]), p["version"]): p for p in lock["package"]}
        result = []
        downloads = []
        for name, version in sorted(inventory.items()):
            pkg = all_packages[(canonicalize_name(name), version)]
            if name in selected:
                wheel = selected[name]
                result.append({k: wheel[k] for k in ("name", "version", "file", "sha256")})
                continue
            options = []
            for wheel in pkg.get("wheels", []):
                url = self.store._url(wheel["url"])
                filename = unquote(url.path.rsplit("/", 1)[-1])
                label, wheel_version, _, wheel_tags = wheel_name(filename)
                if label != name or str(wheel_version) != version:
                    raise ValueError("锁定 Wheel 名称或版本不符")
                ranks = [self.tags[str(tag)] for tag in wheel_tags if str(tag) in self.tags]
                if ranks:
                    options.append((min(ranks), filename, wheel))
            if not options:
                raise ValueError("依赖没有匹配当前平台的二进制 Wheel " + name)
            _, filename, wheel = min(options, key=lambda row: row[:2])
            digest = safe_digest(wheel["hash"].removeprefix("sha256:"))
            entry = {"name": canonicalize_name(name), "version": version, "file": filename, "sha256": digest}
            result.append(entry)
            downloads.append((entry, wheel["url"], wheel.get("size")))
        # 全量环境含数百个包。限制并发数并保持冻结清单顺序，任何校验失败都不发布。
        if downloads:
            with ThreadPoolExecutor(max_workers=6) as pool:
                futures = [pool.submit(self.store.fetch, *item) for item in downloads]
                for future in futures:
                    future.result()
        return result

    def _install(self, digest, env, *, verify_reuse=False):
        """按环境内容摘要锁定本地目录。命中就绪标记和现存解释器时复用，否则核验锁文件并用 uv 清理、重建该摘要下的虚拟环境。
        只从已验证的本地 Wheel 安装，完整依赖核对通过后才写入就绪标记。

        输入参数
            digest (str) 已验证的环境内容摘要 envDigest，须为 64 位十六进制文本。
            env (dict[str, object]) 与摘要对应的冻结记录，至少包含锁文件摘要、项目配置摘要、wheels 和完整 dependencies。
            verify_reuse (bool) 是否在命中节点就绪标记时也复核清单。

        返回值
            pathlib.Path 可执行的节点虚拟环境解释器路径。缺失制品、哈希或安装清单不一致时抛出异常。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            # 仅操作临时安装目录。正式使用时先通过 resolve 核对项目与版本归属。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                desc = envs.build(11, "离线安装", [])
                exe = envs._install(desc["envDigest"], desc)
                assert exe.is_file()
        """
        prefix = self.installs / safe_digest(digest)
        ready = prefix / ".tianshu-ready"
        executable = interpreter(prefix)
        with FileLock(str(prefix) + ".lock"):
            if ready.is_file() and ready.read_text() == digest and executable.is_file():
                if verify_reuse:
                    self._verify_inventory(executable, env)
                return executable
            lockdir = self.root / "locks" / digest
            if (hash_file(lockdir / "uv.lock") != env["lockDigest"]
                    or hash_file(lockdir / "pyproject.toml") != env["pyprojectDigest"]):
                raise ValueError("环境锁文件摘要不匹配")
            run([self.uv, "--offline", "--no-config", "venv", "--clear", "--python", self.python, prefix])
            locked = []
            for wheel in env["wheels"]:
                target = self.store.path(wheel)
                if not target.is_file() or hash_file(target) != wheel["sha256"]:
                    raise ValueError("离线 Wheel 缺失或摘要不符")
                locked.append(f'{wheel["name"]} @ {target.as_uri()} --hash=sha256:{wheel["sha256"]}')
            pins = prefix / "wheelhouse.txt"
            pins.write_text("\n".join(locked) + "\n", encoding="utf-8")
            if locked:
                run([self.uv, "--offline", "--no-config", "pip", "sync", "--no-index", "--no-build",
                     "--require-hashes", "--python", executable, pins])
            self._verify_inventory(executable, env)
            ready.write_text(digest, encoding="ascii")
        return executable

    def _verify_inventory(self, executable, env):
        """离线运行 uv pip check 检查依赖关系，再将实际安装的完整包名和版本与冻结清单逐项比较。多装、少装或版本不一致时抛出 ValueError。

        输入参数
            executable (pathlib.Path) 目标虚拟环境的 Python 可执行文件。
            env (dict[str, object]) 冻结环境记录，dependencies 是排序后的包名与精确版本字符串列表。

        返回值
            None 校验通过时正常结束，只查询环境，不重新安装依赖。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                desc = envs.build(11, "依赖核验", [])
                record, exe = envs.resolve(11, desc["id"])
                envs._verify_inventory(exe, record)
        """
        run([self.uv, "--offline", "--no-config", "pip", "check", "--python", executable])
        inventory = json.loads(run([self.uv, "--offline", "--no-config", "pip", "list", "--python", executable,
                                    "--format", "json"]))
        installed = sorted(f"{canonicalize_name(w['name'])}=={w['version']}" for w in inventory)
        if installed != env["dependencies"]:
            raise ValueError("离线安装的完整依赖清单与冻结环境不一致")

    def catalog(self, project):
        """读取当前基座可见的已发布版本，过滤其他项目私有版本和基座不兼容的记录。仅根据目录筛选，不检查每份制品的实际内容。

        输入参数
            project (int | str) 查询项目的数字主键或十进制文本，同时允许读取全局版本。

        返回值
            list[dict[str, object]] 按目录文件名排序的版本描述，含 id、name、projectId 与 envDigest 等字段。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                desc = envs.build(11, "项目专用", [])
                assert desc["id"] in {row["id"] for row in envs.catalog(11)}
                assert envs.catalog(12) == []
        """
        result = []
        for path in sorted(self.catalog_dir.glob("*.json")):
            desc = json.loads(path.read_bytes())
            if desc["projectId"] in (None, int(project)) and desc["baseProfileDigest"] == self.base_digest:
                result.append(desc)
        return result

    def verify(self, project, version_id):
        """按项目和版本标识解析环境，必要时离线恢复，然后复核解释器归档、锁文件、项目配置、全部 Wheel 和安装清单。
        制品缺失、摘要不一致或依赖验证失败时抛出异常。

        输入参数
            project (int | str) 查询项目的数字主键或十进制文本，同时允许读取全局版本。
            version_id (str) build 或 catalog 返回的 id，即绑定项目、环境名和内容的 64 位十六进制摘要。

        返回值
            dict[str, object] 含环境、基座、解释器和 SDK 摘要，wheelCount 为核验包数，inventoryVerified 为 True 表示完整清单一致。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                desc = envs.build(11, "环境验收", [])
                report = envs.verify(11, desc["id"])
                assert report["inventoryVerified"] and report["wheelCount"] == len(desc["wheels"])
        """
        env, executable = self.resolve(project, version_id)
        digest = env["envDigest"]
        archive = self.root / "interpreters" / (env["interpreter"]["sha256"] + ".tar")
        files = [(archive, env["interpreter"]["sha256"]),
                 (self.root / "locks" / digest / "uv.lock", env["lockDigest"]),
                 (self.root / "locks" / digest / "pyproject.toml", env["pyprojectDigest"])]
        files.extend((self.store.path(w), w["sha256"]) for w in env["wheels"])
        for path, expected in files:
            if not path.is_file() or hash_file(path) != expected:
                raise ValueError("环境制品缺失或摘要不符")
        self._verify_inventory(executable, env)
        return {"envDigest": digest, "baseProfileDigest": self.base_digest,
                "interpreterDigest": env["interpreter"]["sha256"], "wheelCount": len(env["wheels"]),
                "sdkDigest": env["sdk"]["sha256"], "inventoryVerified": True}

    def resolve(self, project, version_id):
        """根据版本 ID 读取已发布描述，重新计算环境内容和版本标识，核对项目归属及当前基座。必要时会在节点上离线重建安装目录。
        版本不存在、越权、基座不兼容或内容校验失败时拒绝加载。

        输入参数
            project (int | str) 查询项目的数字主键或十进制文本，同时允许读取全局版本。
            version_id (str) build 或 catalog 返回的 id，即绑定项目、环境名和内容的 64 位十六进制摘要。

        返回值
            tuple[dict[str, object], pathlib.Path] 通过身份校验的版本描述和节点内可直接用于启动 Worker 的 Python 解释器路径。

        使用示例
            # 需已安装 uv 与受管 CPython 3.12.12。示例在临时目录准备解释器和 SDK，退出后清理。
            from pathlib import Path
            from tempfile import TemporaryDirectory
            from tianshu_runtime.environments import Environments
            with TemporaryDirectory() as temp:
                root = Path(temp)
                envs = Environments(root / "state", "3.12.12")
                desc = envs.build(11, "运行环境", [])
                record, exe = envs.resolve(11, desc["id"])
                assert record["envDigest"] == desc["envDigest"] and exe.is_file()
        """
        desc = self._manifest(project, version_id)
        check_device(desc["profile"])
        return desc, self._install(desc["envDigest"], desc)

    def _manifest(self, project, version_id):
        """读取并核对版本和基座摘要，不触碰原安装目录。

        输入参数
            project (int | str) 查询项目主键。
            version_id (str) 完整环境版本 ID。

        返回值
            dict 已复核的环境清单。

        使用示例
            desc = envs._manifest("11", env_id)
        """
        path = self.catalog_dir / (safe_digest(version_id) + ".json")
        if not path.exists():
            raise ValueError("未找到已发布的环境版本")
        desc = json.loads(path.read_bytes())
        env = {k: v for k, v in desc.items() if k not in CATALOG_FIELDS}
        digest = hashed(encoded(env))
        if (desc.get("id") != version_id or desc["envDigest"] != digest or desc["baseProfileDigest"] != self.base_digest
                or desc["projectId"] not in (None, int(project))
                or hashed(encoded([desc["projectId"], desc["name"], digest])) != version_id):
            raise ValueError("不可使用不同项目、基座或摘要的环境版本")
        return desc
