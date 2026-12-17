"""用受管 CPython 和 uv 构建环境；保留锁文件和实际平台的完整 Wheel 以供离线恢复。"""
import json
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
from packaging.utils import canonicalize_name

from .artifacts import encoded, hash_file, hashed, safe_digest
from .interpreter_store import base_host, managed_interpreter
from .wheelhouse import CPU_PROFILES, SCATTER, Wheelhouse, scope, wheel_name


def atomic_json(path, value):
    """将可序列化的 value 写入 path 同目录的临时文件，刷新到磁盘后原子替换目标，避免其他副本读到不完整的清单或作业状态。"""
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
    """环境构建器传入命令参数列表 args、工作目录 cwd 和额外环境变量 settings。仅向 uv 传递受管索引凭据。
    成功返回去除首尾空白的标准输出。非零退出时遮蔽诊断中的 URL 和索引密码并抛出 ValueError，超时上限 900 秒。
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
    """根据操作系统拼出虚拟环境 prefix 下的 Python 可执行文件路径，供安装依赖和启动 Worker 使用。"""
    return prefix / ("Scripts/python.exe" if os.name == "nt" else "bin/python")


class Environments:
    """管理共享的冻结环境与每个节点的独立安装。build 返回项目可用的版本描述，resolve 通过版本 ID 取回描述和解释器。
    相同内容可复用安装目录，版本 ID 还绑定所属项目和环境名。
    """
    def __init__(self, root, version, installs=None):
        """用 root 保存制品和目录记录，installs 指定节点安装位置，省略时落在 root 下。version 必须精确到 CPython 3.12 的补丁版本。
        准备受管解释器和 SDK，计算基座摘要并按目标解释器偏好排列 Wheel 标签，后续构建和恢复都以此为准。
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
        """为当前 SDK 源码与构建配置查找已核验的 Wheel。缓存缺失或摘要不符时加锁离线构建，返回入库后的文件描述。
        Wheel 摘要参与基座摘要计算，源码变动可能改变现有环境的可用性。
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
        """运维登记时将本地 path 和可选的批准摘要 expected 交给 Wheel 仓库核验，返回项目 project 的登记条目。项目 0 表示全局批准。"""
        return self.store.register(project, path, expected)

    def private_wheels(self, project):
        """运维按 project 查询可用的私有 Wheel，返回全局与该项目的登记记录列表，每条带所属项目。"""
        return self.store.private(project)

    @staticmethod
    def requirements(values):
        """构建前将 values 中至多 200 个依赖声明解析为规范字符串，去重排序后返回。拒绝直接 URL 和不符合要求的输入。"""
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

    def build(self, project, name, requirements, *, profile="custom"):
        """为 project 下的环境名 name 合并 requirements 与 profile 模板，按受管来源解析依赖，冻结锁文件和目标平台 Wheel。
        离线安装成功后发布并返回版本描述。id 用于按项目查找版本，envDigest 用于按内容复用制品和节点安装。
        """
        project = scope(project)
        if profile not in CPU_PROFILES:
            raise ValueError("未知的 CPU 环境模板")
        requirements = self.requirements([*self.requirements(requirements), *CPU_PROFILES[profile]])
        if not isinstance(name, str) or not name.strip() or len(name) > 100:
            raise ValueError("环境名称无效")
        parsed = [Requirement(r) for r in requirements]
        selected = self.store.select_private(project, parsed, self.tags)
        selected["tianshu-model"] = self.sdk
        pins = [*requirements, "tianshu-model==" + self.sdk["version"]]
        # uv source bindings belong to project requirements; pin the private transitive closure too.
        pins.extend(f"{w['name']}=={w['version']}" for w in selected.values())
        required_names = {canonicalize_name(r.name) for r in parsed}
        if "torch-scatter" in required_names and "torch-scatter" not in selected:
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
            registry = self.store.default_index
            run([self.uv, "--no-config", "lock", "--no-build", "--default-index", registry, "--python", self.python], cwd=work)
            lock = (work / "uv.lock").read_text(encoding="utf-8")
            resolved = tomllib.loads(lock)
            for package in resolved["package"]:
                source = package["source"]
                if not (source.get("virtual") == "." or source.get("registry", "").rstrip("/") in self.store.urls or
                        source.get("path") in {"wheelhouse/" + w["sha256"] + "/" + w["file"] for w in selected.values()}):
                    raise ValueError("锁文件包含未批准的依赖来源")
            plan = json.loads(run([self.uv, "--no-config", "sync", "--locked", "--dry-run", "--output-format", "json",
                                   "--default-index", registry, "--no-dev", "--no-install-project", "--no-editable",
                                   "--no-build", "--python", self.python], cwd=work))
            inventory = {canonicalize_name(row["name"]): row["version"] for row in plan["sync"]["changes"]
                         if row["action"] == "installed"}
            if inventory.get("tianshu-model") != self.sdk["version"]:
                raise ValueError("uv 未报告环境内的 SDK")
            wheels = self._freeze_wheels(resolved, inventory, selected)
        env = {"baseProfileDigest": self.base_digest, "pythonVersion": self.version, "requirements": requirements,
               "interpreter": self.runtime, "sdk": self.sdk, "baseProfile": self.base, "profile": profile,
               "dependencies": sorted([f"{k}=={v}" for k, v in inventory.items()]), "wheels": wheels,
               "lockDigest": hashed(lock.encode()), "pyprojectDigest": hashed(pyproject.encode())}
        digest = hashed(encoded(env))
        folder = self.root / "locks" / digest
        folder.mkdir(exist_ok=True, parents=True)
        with FileLock(str(folder / "write.lock")):
            (folder / "uv.lock").write_text(lock, encoding="utf-8", newline="\n")
            (folder / "pyproject.toml").write_text(pyproject, encoding="utf-8", newline="\n")
            self._install(digest, env)
        owner = None if project == "0" else int(project)
        version_id = hashed(encoded([owner, name, digest]))
        desc = {**env, "id": version_id, "name": name, "projectId": owner, "envDigest": digest}
        atomic_json(self.catalog_dir / (version_id + ".json"), desc)
        return desc

    def _freeze_wheels(self, lock, inventory, selected):
        """根据 uv 解析后的 lock 与目标安装清单 inventory，逐包确定实际使用的二进制文件。
        selected 中已绑定的文件直接登记，其余按平台标签优先级选择并校验下载，返回包名、版本、文件名和摘要列表。
        """
        all_packages = {(canonicalize_name(p["name"]), p["version"]): p for p in lock["package"]}
        result = []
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
            self.store.fetch(entry, wheel["url"], wheel.get("size"))
            result.append(entry)
        return result

    def _install(self, digest, env):
        """按环境摘要 digest 锁定最终安装目录。已就绪时返回解释器路径，否则按 env 的锁文件及 Wheel 摘要离线重建。
        安装清单与依赖关系核验通过后才写就绪标记，供后续恢复复用。
        """
        prefix = self.installs / safe_digest(digest)
        ready = prefix / ".tianshu-ready"
        executable = interpreter(prefix)
        with FileLock(str(prefix) + ".lock"):
            if ready.is_file() and ready.read_text() == digest and executable.is_file():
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
        """对 executable 所属环境运行离线依赖检查，再与 env 的完整包名和版本列表比较。不一致时抛出 ValueError。"""
        run([self.uv, "--offline", "--no-config", "pip", "check", "--python", executable])
        inventory = json.loads(run([self.uv, "--offline", "--no-config", "pip", "list", "--python", executable,
                                    "--format", "json"]))
        installed = sorted(f"{canonicalize_name(w['name'])}=={w['version']}" for w in inventory)
        if installed != env["dependencies"]:
            raise ValueError("离线安装的完整依赖清单与冻结环境不一致")

    def catalog(self, project):
        """控制台按 project 列举版本时，只返回当前基座兼容且属于该项目或全局的描述列表。"""
        result = []
        for path in sorted(self.catalog_dir.glob("*.json")):
            desc = json.loads(path.read_bytes())
            if desc["projectId"] in (None, int(project)) and desc["baseProfileDigest"] == self.base_digest:
                result.append(desc)
        return result

    def verify(self, project, version_id):
        """运维指定 project 和版本 ID version_id 后，先恢复环境，再逐一核验解释器归档、锁文件、项目配置、所有 Wheel 与安装清单。
        失败时抛出异常，成功返回环境、基座、解释器与 SDK 的摘要，以及 Wheel 数量和清单核验结果。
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
        """模型加载时按项目 project 与版本 ID version_id 查找记录，复核归属、基座及内容摘要。
        必要时在节点离线安装，返回版本描述和解释器路径。越权、版本缺失或摘要不符时拒绝加载。
        """
        path = self.catalog_dir / (safe_digest(version_id) + ".json")
        if not path.exists():
            raise ValueError("未找到已发布的环境版本")
        desc = json.loads(path.read_bytes())
        env = {k: v for k, v in desc.items() if k not in {"envDigest", "projectId", "id", "name"}}
        digest = hashed(encoded(env))
        if (desc.get("id") != version_id or desc["envDigest"] != digest or desc["baseProfileDigest"] != self.base_digest
                or desc["projectId"] not in (None, int(project))
                or hashed(encoded([desc["projectId"], desc["name"], digest])) != version_id):
            raise ValueError("不可使用不同项目、基座或摘要的环境版本")
        return desc, self._install(digest, env)
