"""Worker 加载模型时解析入口并编译冻结契约，后续每次预测按同一份签名、字段映射和类型规则调用模型。"""

import hashlib
import importlib
import inspect
import json
import math
import sys
import typing
from importlib import metadata
from pathlib import Path

import tianshu
from tianshu_runtime.schema import Column, Node, TypeCompiler, from_schema, pointer, same_json
from tianshu_runtime.wire import MAX_CONTROL, InputError, decode, encode


class ModelError(Exception):
    """表示模型入口在执行期间抛出的异常。向主管报告时只说明异常类型，避免把输入、凭据或内部堆栈写入对外诊断。

    输入参数
        args (tuple[object, ...]) 传给 Exception 的位置参数，通常只传一条不含敏感值的错误说明。

    返回值
        ModelError 保留错误说明的异常实例，可用 raise 和 from 关联原始异常。

    使用示例
        from tianshu_runtime.contract import ModelError
        error = ModelError("model raised ArithmeticError")
        assert "ArithmeticError" in str(error)
    """
    pass


class OutputError(ModelError):
    """标记模型输出与契约不符或无法按协议编码。Worker 按模型错误报告该异常并退出，由主管替换进程。

    输入参数
        args (tuple[object, ...]) 传给父类的异常参数，通常是一条字段校验原因或通用的输出错误提示。

    返回值
        OutputError 可作为 ModelError 捕获的输出异常实例。

    使用示例
        from tianshu_runtime.contract import ModelError, OutputError
        error = OutputError("/score: expected integer")
        assert isinstance(error, ModelError)
    """
    pass


def _names(value):
    """按点号拆分 Python 模块名或属性路径。非字符串、长度超过 512、出现非法标识符或双下划线开头的片段时抛出 ValueError。

    输入参数
        value (str) 配置中的模块名或属性链，保留各段原始大小写。

    返回值
        list[str] 按出现顺序排列的标识符，可逐段用于路径拼接或属性查找。

    使用示例
        from tianshu_runtime.contract import _names
        assert _names("scores.LoanModel.predict") == ["scores", "LoanModel", "predict"]
    """
    if not isinstance(value, str) or len(value) > 512:
        raise ValueError("invalid module or symbol name")
    parts = value.split(".")
    if not all(p.isidentifier() and not p.startswith("__") for p in parts):
        raise ValueError("invalid module or symbol name")
    return parts


def _module(root, name):
    """导入指定的包或 Python 文件，核对文件位于模型根目录且实际加载路径与选定文件一致。
    找不到包内文件、路径越界或与系统中的同名模块冲突时抛出 ValueError。首次导入会执行模块顶层代码。

    输入参数
        root (pathlib.Path) 已解析为绝对路径且可在 sys.path 中找到的受信模型包根目录。
        name (str) 点分模块名，不带 .py 后缀或入口属性名。

    返回值
        types.ModuleType 已确认来自指定包目录的模块。

    使用示例
        # 以当前运行时包演示路径核验，只导入受信代码。
        from pathlib import Path
        from tianshu_runtime import schema
        from tianshu_runtime.contract import _module
        root = Path(schema.__file__).resolve().parents[1]
        assert _module(root, "tianshu_runtime.schema") is schema
    """
    path = root.joinpath(*_names(name))
    file = next((f.resolve() for f in [path / "__init__.py", path.with_suffix(".py")] if f.is_file()), None)
    if file is None or not file.is_relative_to(root):
        raise ValueError("selected module must be present in the model package")
    module = importlib.import_module(name)
    if not getattr(module, "__file__", None) or Path(module.__file__).resolve() != file:
        raise ValueError("selected module conflicts with an installed module")
    return module


def _symbol(root, name):
    """解析模型入口或生命周期钩子，核对模块来源后逐段读取属性。表达式格式无效时抛出 ValueError，属性不存在时抛出 AttributeError。

    输入参数
        root (pathlib.Path) 已解析为绝对路径且可在 sys.path 中找到的受信模型包根目录。
        name (str) 由一个冒号分隔模块名与属性链，例如 algorithm:Model.predict。

    返回值
        object 目标属性本身。若用作执行入口，调用方还须检查其签名和同步调用能力。

    使用示例
        from pathlib import Path
        from tianshu_runtime import schema
        from tianshu_runtime.contract import _symbol
        root = Path(schema.__file__).resolve().parents[1]
        compare = _symbol(root, "tianshu_runtime.schema:same_json")
        assert compare({"n": 2}, {"n": 2})
    """
    if not isinstance(name, str) or name.count(":") != 1:
        raise ValueError("expected module:symbol")
    module_name, symbol = name.split(":")
    target = _module(root, module_name)
    for part in _names(symbol):
        target = getattr(target, part)
    return target


def _sync(target):
    """检查待调用对象及其解开装饰器后的实现，拒绝非可调用对象、协程、生成器和异步生成器。检查过程不执行模型。

    输入参数
        target (object) 配置中解析出的函数、类、绑定方法或可调用实例。

    返回值
        Callable 可供读取签名和类型注解的函数、类或绑定的 __call__，不支持时抛出 ValueError。

    使用示例
        from tianshu_runtime.contract import _sync
        from tianshu_runtime.schema import same_json
        assert _sync(same_json) is same_json
    """
    if not callable(target):
        raise ValueError("entry point must be callable")
    actual = target if inspect.isroutine(target) or inspect.isclass(target) else target.__call__
    for fn in (actual, inspect.unwrap(actual)):
        if inspect.iscoroutinefunction(fn) or inspect.isgeneratorfunction(fn) or inspect.isasyncgenfunction(fn):
            raise ValueError("only synchronous single-record callables are supported")
    return actual


def _hook(target):
    """确认生命周期钩子支持无参同步调用后执行一次。签名无法绑定时抛出 TypeError，返回可等待对象或生成器时抛出 ValueError。钩子异常会向上传播。

    输入参数
        target (Callable[[], object]) 已选定的初始化、预热或关闭函数。

    返回值
        None 保留钩子的业务副作用，忽略其普通返回值。

    使用示例
        from tianshu_runtime.contract import _hook
        events = []
        _hook(lambda: events.append("ready"))
        assert events == ["ready"]
    """
    _sync(target)
    inspect.signature(target).bind()
    result = target()
    if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
        raise ValueError("lifecycle hook must complete synchronously")


def _read_schema(root, spec):
    """按文件或内联方式取得模型的输入输出声明。文件路径须在模型包内，内容不能超过控制消息上限。
    绝对路径、越界或超限时抛出 ValueError，文件读取和 JSON 解码异常向上传播。

    输入参数
        root (pathlib.Path) 已展开并解析为绝对路径的模型包根目录。
        spec (dict | str) 内联 JSON Schema，或相对于模型根目录的 UTF-8 JSON 文件名。

    返回值
        object 内联声明原样返回，文件则返回解码结果。后续由 from_schema 检查其结构。

    使用示例
        from pathlib import Path
        from tianshu_runtime.contract import _read_schema
        spec = {"type": "integer", "minimum": 0}
        assert _read_schema(Path.cwd(), spec) is spec
    """
    if isinstance(spec, str):
        path = (root / spec).resolve()
        if Path(spec).is_absolute() or not path.is_relative_to(root) or path.stat().st_size > MAX_CONTROL:
            raise ValueError("invalid package schema path")
        return decode(path.read_bytes())
    return spec


def _overlay(native, explicit):
    """按公开字段名递归合并显式契约与类型注解，保留可兼容的 Python 适配器，并重建对象名称索引。
    类型、约束或默认值冲突，以及没有默认值却放宽必填要求时抛出 ValueError。

    输入参数
        native (Node) 注解生成的节点，合并可能直接修改其规则、字段或子节点。
        explicit (Node) 从显式 Schema 编译的节点，可为未限定类型补充完整结构。

    返回值
        Node 最终生效的节点。宽泛类型可被显式声明替换，调用方应使用返回值。

    使用示例
        from tianshu_runtime.contract import _overlay
        from tianshu_runtime.schema import Node, from_schema
        policy = from_schema({"type": "integer", "minimum": 0}, output=False)
        score = _overlay(Node("integer"), policy)
        assert score.schema()["minimum"] == 0
    """
    if native.kind == "any":
        return explicit
    if native.kind != explicit.kind:
        raise ValueError("explicit schema conflicts with the annotated type")
    if native.kind == "object":
        if not native.fields and native.extra and native.extra.kind == "any":
            return explicit
        declared = {col.public: col for col in native.fields.values()}
        for name, col in explicit.fields.items():
            if name in declared:
                annotated = declared[name]
                annotated.node = _overlay(annotated.node, col.node)
                if annotated.required and not col.required and col.default is tianshu.MISSING:
                    raise ValueError(f"explicit schema weakens required field {name}")
                annotated.required = col.required
                if col.default is not tianshu.MISSING:
                    if annotated.default is not tianshu.MISSING and not same_json(annotated.default, col.default):
                        raise ValueError(f"conflicting defaults at {name}")
                    annotated.default = col.default
            elif native.extra:
                col.node = _overlay(native.extra, col.node)
                native.fields[name] = col
            else:
                raise ValueError(f"explicit property {name} is absent from the annotation")
        if explicit.extra is None:
            native.extra = None
        elif native.extra is None:
            raise ValueError("explicit schema opens a closed annotated object")
        else:
            native.extra = _overlay(native.extra, explicit.extra)
        return native.index()
    if native.kind == "array":
        if native.fixed_tuple != explicit.fixed_tuple or len(native.options) != len(explicit.options):
            raise ValueError("explicit array does not match the declared tuple shape")
        if native.fixed_tuple:
            native.options = tuple(_overlay(a, b) for a, b in zip(native.options, explicit.options))
        else:
            native.item = _overlay(native.item, explicit.item)
    if native.kind in ("union", "pydantic") and native.schema() != explicit.schema():
        raise ValueError("explicit schema conflicts with an annotated adapter")
    if native.format and native.format != explicit.format:
        raise ValueError("explicit schema conflicts with the field format")
    for name, before in native.rules.items():
        if name in explicit.rules and before != explicit.rules[name]:
            raise ValueError(f"conflicting schema constraint {name}")
    native.format = explicit.format
    return native.constrain(explicit.rules)


def _matches(actual, expected, absolute, relative):
    """逐层核对预热结果，要求字典键相同、列表顺序一致，数值允许整型和浮点型精确等值。
    两侧均为整数，或混合比较中的整数超出双精度安全范围时，不采用近似比较。

    输入参数
        actual (object) 本次预测产生的公开 JSON 值。
        expected (object) 预热用例声明的期望 JSON 值。
        absolute (int | float) 允许的非负绝对误差，单位与被比较的值相同。
        relative (int | float) 允许的非负相对误差比例，两个容差均为零时要求精确等值。

    返回值
        bool 所有子项都满足比较条件时返回 True，布尔值与数字始终分开比较。

    使用示例
        from tianshu_runtime.contract import _matches
        assert _matches({"score": 0.30000001}, {"score": 0.3}, 1e-6, 0)
        assert not _matches({"valid": True}, {"valid": 1}, 0, 0)
    """
    if type(actual) in (int, float) and type(expected) in (int, float):
        # JSON uses one numeric domain. Python's mixed int/float equality compares the exact
        # values, whereas isclose first casts large integer identifiers to an inexact double.
        if actual == expected:
            return True
        if not (absolute or relative) or type(actual) is int and type(expected) is int:
            return False
        if any(type(n) is int and abs(n) > 2**53 for n in (actual, expected)):
            return False
        return math.isclose(actual, expected, rel_tol=relative, abs_tol=absolute)
    if isinstance(actual, dict) and isinstance(expected, dict):
        return actual.keys() == expected.keys() and all(_matches(v, expected[k], absolute, relative) for k, v in actual.items())
    if isinstance(actual, list) and isinstance(expected, list):
        return len(actual) == len(expected) and all(_matches(a, b, absolute, relative) for a, b in zip(actual, expected))
    return same_json(actual, expected)


class ModelExecutor:
    """为每代 Worker 导入一个受信的单条预测入口，编译字段契约并预热一次。加载失败时禁止进入就绪状态。
    成功后可对多条输入分别调用 execute，退出前调用 shutdown。

    输入参数
        root (pathlib.Path) 当前 Worker 已展开且可信的模型包根目录，使用解析后的绝对路径。
        config (dict[str, object]) entrypoint 指定 kind、target 和 inputMode。可另给字段声明、输出名称、冻结摘要、资源模块、钩子及预热用例。

    返回值
        ModelExecutor 已预热的执行器实例。contract 保存有效契约和 contractDigest，target 为本代进程实际调用的入口。

    使用示例
        # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
        from pathlib import Path
        from tianshu_runtime import schema
        from tianshu_runtime.contract import ModelExecutor
        root = Path(schema.__file__).resolve().parents[1]
        entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:same_json", inputMode="PARAMETERS")
        config = {"entrypoint": entry, "outputName": "same"}
        model = ModelExecutor(root, config)
        try:
            assert model.execute({"left": [1], "right": [1]}) == {"same": True}
        finally:
            model.shutdown()
    """
    def __init__(self, root, config):
        """检查已安装 SDK 版本，加入模型搜索路径并加载同步函数或无参工厂，按入口签名编译契约。
        摘要核对通过后预加载资源，再按顺序执行预热钩子和用例。格式、签名或预热不符合要求时中止初始化。

        输入参数
            root (pathlib.Path) 当前 Worker 已展开且可信的模型包根目录，使用解析后的绝对路径。
            config (dict[str, object]) entrypoint 指定 kind、target 和 inputMode。可另给字段声明、输出名称、冻结摘要、资源模块、钩子及预热用例。

        返回值
            None 在实例中保存入口、调用计划、输入输出节点及关闭钩子。初始化代码和预热用例会实际运行。

        使用示例
            # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
            from pathlib import Path
            from tianshu_runtime import schema
            from tianshu_runtime.contract import ModelExecutor
            root = Path(schema.__file__).resolve().parents[1]
            entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:same_json", inputMode="PARAMETERS")
            config = {"entrypoint": entry, "outputName": "same"}
            config["warmupCases"] = [{"input": {"left": 1, "right": True}, "expected": {"same": False}}]
            model = ModelExecutor(root, config)
            try:
                assert len(model.contract["contractDigest"]) == 64
            finally:
                model.shutdown()
        """
        self.root = root
        try:
            installed_sdk = metadata.version("tianshu-model")
        except metadata.PackageNotFoundError:
            installed_sdk = tianshu.__version__
        if installed_sdk != tianshu.__version__:
            raise ValueError("installed SDK version differs from the worker protocol")
        sys.path.insert(0, str(root))
        entry = config["entrypoint"]
        target = _symbol(root, entry["target"])
        modules = config.get("resourceModules", config.get("resources", []))
        if not isinstance(modules, list) or len(modules) > 128:
            raise ValueError("resourceModules must be a bounded list of package module names")
        for name in modules:
            _module(root, name)
        if config.get("initialize"):
            _hook(_symbol(root, config["initialize"]))
        if entry["kind"] == "FACTORY":
            _sync(target)
            inspect.signature(target).bind()
            target = target()
            if entry.get("method"):
                method, = _names(entry["method"])
                target = getattr(target, method)
        elif entry["kind"] != "FUNCTION" or entry.get("method"):
            raise ValueError("expected a function or factory entry point")
        annotated_target = _sync(target)
        self.target = target
        self.signature = inspect.signature(target)
        self.params = list(self.signature.parameters.values())
        hints = typing.get_type_hints(inspect.unwrap(annotated_target), include_extras=True)
        meta = getattr(annotated_target, "__tianshu_contract__", {}) or {}
        self.mode = str(entry["inputMode"]).upper()
        if meta.get("input_mode") and self.mode != meta["input_mode"]:
            raise ValueError("selected input mode conflicts with @model")
        self.output_name = config.get("outputName", entry.get("outputName", meta.get("output_name")))
        if meta.get("output_name") and self.output_name != meta["output_name"]:
            raise ValueError("selected output name conflicts with @model")
        self.call_plan = []
        self.input = self._inputs(hints, meta.get("inputs"))
        annotated_output = hints.get("return", typing.Any)
        declaration = meta.get("outputs")
        self.output = TypeCompiler(True).column("_", annotated_output, declaration if declaration is not None else tianshu.MISSING).node
        explicit = dict(config.get("contract", {}))
        for side in ("inputSchema", "outputSchema"):
            if config.get(side) is not None:
                if side in explicit and explicit[side] != config[side]:
                    raise ValueError("conflicting explicit schemas for " + side)
                explicit[side] = config[side]
        if explicit.get("inputSchema") is not None:
            self.input = _overlay(self.input, from_schema(_read_schema(root, explicit["inputSchema"]), False))
        if explicit.get("outputSchema") is not None:
            self.output = _overlay(self.output, from_schema(_read_schema(root, explicit["outputSchema"]), True))
        if self.input.kind == "any":
            self.input = Node("object", extra=Node())
        if self.output_name:
            if not isinstance(self.output_name, str):
                raise ValueError("output name must be a string")
            self.output = Node("object", fields={self.output_name: Column(self.output_name, self.output, self.output_name)}).index()
        elif self.output.kind == "any":
            self.output = Node("object", extra=Node())
        elif self.output.kind not in ("object", "pydantic"):
            raise ValueError("scalar and array outputs require output_name")
        self.contract = self._contract(entry)
        frozen = config.get("contractDigest") or config.get("effectiveContract", {}).get("contractDigest")
        if frozen and frozen != self.contract["contractDigest"]:
            raise ValueError("frozen contract digest differs from the loaded model")
        tianshu._registry.preload()
        for hook in tianshu._registry.warmups:
            _hook(hook)
        if config.get("warmup"):
            _hook(_symbol(root, config["warmup"]))
        for i, case in enumerate(config.get("warmupCases", [])):
            actual = self.execute(case["input"])
            absolute, relative = case.get("absTolerance", 0), case.get("relTolerance", 0)
            if any(type(v) not in (int, float) or not math.isfinite(v) or v < 0 for v in (absolute, relative)):
                raise ValueError("invalid warmup tolerance")
            if not _matches(actual, case["expected"], absolute, relative):
                raise ValueError(f"warmup case {i + 1} did not match expected output")
        self.shutdown_hook = _symbol(root, config["shutdown"]) if config.get("shutdown") else None

    def _inputs(self, hints, declarations):
        """按入口签名编译输入节点，并把参数名称、类别和原生默认值依次追加到 call_plan。
        PAYLOAD 接收单个位置实参，PARAMETERS 支持原生参数、可变位置参数和关键字参数。声明与签名不匹配时拒绝加载。

        输入参数
            hints (dict[str, object]) 已解析的类型提示，按 Python 形参原名索引，未声明的参数按 Any 处理。
            declarations (dict[str, object] | None) 装饰器提供的字段声明。按参数传入时键必须属于入口签名，None 表示无附加声明。

        返回值
            Node 对应调用模式的输入校验树，供合并显式 Schema 后转换请求。

        使用示例
            # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
            from pathlib import Path
            from tianshu_runtime import schema
            from tianshu_runtime.contract import ModelExecutor
            root = Path(schema.__file__).resolve().parents[1]
            entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:same_json", inputMode="PARAMETERS")
            config = {"entrypoint": entry, "outputName": "same"}
            model = ModelExecutor(root, config)
            try:
                from copy import copy
                plan = copy(model)
                plan.call_plan = []
                node = plan._inputs({"left": int, "right": int}, None)
                assert node.schema()["required"] == ["left", "right"]
            finally:
                model.shutdown()
        """
        compiler = TypeCompiler(False)
        if self.mode == "PAYLOAD":
            self.signature.bind(object())
            if not self.params or self.params[0].kind not in (inspect.Parameter.POSITIONAL_ONLY, inspect.Parameter.POSITIONAL_OR_KEYWORD):
                raise ValueError("PAYLOAD requires a positional payload argument")
            p = self.params[0]
            self.call_plan.append({"name": p.name, "kind": p.kind.name})
            return compiler.compile(hints.get(p.name, typing.Any), declarations)
        if self.mode != "PARAMETERS" or declarations is not None and not isinstance(declarations, dict):
            raise ValueError("invalid parameter contract")
        declarations = declarations or {}
        if declarations.keys() - self.signature.parameters.keys():
            raise ValueError("field declaration names an unknown parameter")
        fields = {}
        for p in self.params:
            hint = hints.get(p.name, typing.Any)
            required = p.default is p.empty
            if isinstance(p.default, (dict, list, set, bytearray)):
                raise ValueError(f"mutable native default for {p.name}; use field(default=...)")
            if p.kind == p.VAR_POSITIONAL:
                hint, required = list[hint], False
            elif p.kind == p.VAR_KEYWORD:
                if typing.get_origin(hint) is typing.Unpack:
                    hint, = typing.get_args(hint)
                    if not typing.is_typeddict(hint):
                        raise ValueError("**kwargs Unpack requires TypedDict")
                    required = any(f.required for f in compiler.compile(hint).fields.values())
                else:
                    hint, required = dict[str, hint], False
            col = compiler.column(p.name, hint, declarations.get(p.name, tianshu.MISSING), required)
            if p.default is p.empty and p.kind not in (p.VAR_KEYWORD, p.VAR_POSITIONAL) and not col.required and col.default is tianshu.MISSING:
                raise ValueError(f"missing native parameter {p.name} cannot be omitted")
            fields[p.name] = col
            plan = {"name": p.name, "kind": p.kind.name}
            if p.default is not p.empty:
                plan["nativeDefault"] = col.node.apply(p.default, pointer("", p.name), True)
            self.call_plan.append(plan)
        return Node("object", fields=fields).index()

    def _contract(self, entry):
        """导出公开与原生 Schema、字段目录、调用计划和适配信息。加入摘要字段之前对排序后的紧凑 JSON 计算 SHA-256，供不同进程核验冻结契约。

        输入参数
            entry (dict[str, str]) 已通过入口选择检查的 entrypoint 配置，须与当前签名和输入模式一致。

        返回值
            dict[str, object] 含 inputSchema、outputSchema、fieldCatalog、adapterSpecs 和 contractDigest 等字段的契约。

        使用示例
            # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
            from pathlib import Path
            from tianshu_runtime import schema
            from tianshu_runtime.contract import ModelExecutor
            root = Path(schema.__file__).resolve().parents[1]
            entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:same_json", inputMode="PARAMETERS")
            config = {"entrypoint": entry, "outputName": "same"}
            model = ModelExecutor(root, config)
            try:
                snapshot = model._contract(entry)
                assert snapshot["contractDigest"] == model.contract["contractDigest"]
            finally:
                model.shutdown()
        """
        catalog = []
        for direction, root in (("INPUT", self.input), ("OUTPUT", self.output)):
            for col in root.fields.values():
                native, public = pointer("", col.name), pointer("", col.public)
                catalog.append({"direction": direction, "nativePath": native, "publicPath": public,
                                "stableKey": f"{direction}:{native}", "aliases": list(col.aliases),
                                "required": col.required, "schema": col.node.schema()})
        result = {"contractVersion": 1, "compilerVersion": "1", "sdkVersion": tianshu.__version__,
                  "entrypoint": entry, "inputMode": self.mode,
                  "callPlan": self.call_plan, "outputName": self.output_name, "fieldCatalog": catalog,
                  "inputSchema": self.input.schema(), "outputSchema": self.output.schema(),
                  "nativeInputSchema": self.input.schema(True), "nativeOutputSchema": self.output.schema(True),
                  "adapterSpecs": {"input": self.input.adapter(), "output": self.output.adapter()}}
        canonical = json.dumps(result, ensure_ascii=False, sort_keys=True, allow_nan=False, separators=(",", ":"))
        result["contractDigest"] = hashlib.sha256(canonical.encode("utf-8")).hexdigest()
        return result

    def _bind(self, native):
        """根据签名分配位置实参与关键字实参，在展开可变参数前补齐必要的位置默认值。额外关键字占用保留名称或最终绑定失败时抛出 InputError。

        输入参数
            native (object) 经输入节点转换的原生值。PARAMETERS 模式下为按 Python 参数名组织的字典，PAYLOAD 模式下为完整的单个值。

        返回值
            tuple[list | tuple, dict] 可用 *args 和 **kwargs 调用入口的实参对。PAYLOAD 返回单元素元组，PARAMETERS 返回位置参数列表。

        使用示例
            # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
            from pathlib import Path
            from tianshu_runtime import schema
            from tianshu_runtime.contract import ModelExecutor
            root = Path(schema.__file__).resolve().parents[1]
            entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:same_json", inputMode="PARAMETERS")
            config = {"entrypoint": entry, "outputName": "same"}
            model = ModelExecutor(root, config)
            try:
                native = model.input.apply({"left": 7, "right": 7}, "", False)
                args, kwargs = model._bind(native)
                assert model.target(*args, **kwargs) is True
            finally:
                model.shutdown()
        """
        if self.mode == "PAYLOAD":
            return (native,), {}
        args, kwargs = [], {}
        varargs = next((native.get(p.name, []) for p in self.params if p.kind == p.VAR_POSITIONAL), [])
        last_pos = max((i for i, p in enumerate(self.params) if p.kind == p.POSITIONAL_ONLY and p.name in native), default=-1)
        for i, p in enumerate(self.params):
            if p.kind in (p.POSITIONAL_ONLY, p.POSITIONAL_OR_KEYWORD) and (varargs or i <= last_pos):
                args.append(native[p.name] if p.name in native else p.default)
            elif p.kind == p.VAR_POSITIONAL:
                args.extend(varargs)
            elif p.kind == p.VAR_KEYWORD:
                options = native.get(p.name, {})
                reserved = {"task_id", "attempt_id", "trace_id", "remaining_ms", "dispatch_ticket", "execution_digest"}
                if any(k in self.signature.parameters or k in reserved or k.startswith("__") for k in options):
                    raise InputError("**kwargs conflicts with a reserved name or declared parameter")
                kwargs.update(options)
            elif p.name in native:
                kwargs[p.name] = native[p.name]
        try:
            self.signature.bind(*args, **kwargs)
        except TypeError as exc:
            raise InputError("input does not bind to the model signature") from exc
        return args, kwargs

    def execute(self, payload):
        """先转换输入并绑定签名，再调用同步入口，最后检查输出并应用公开字段名。
        输入非法、模型异常和无效输出分别报告 InputError、ModelError 和 OutputError。资源异常原样传播以触发 Worker 替换。

        输入参数
            payload (object) 解码后的单条请求。按参数模式提交公开字段字典，整体载荷模式提交输入契约允许的值。

        返回值
            dict[str, object] 通过输出契约的 JSON 对象。指定 outputName 时，模型的原始结果作为该公开字段的值。

        使用示例
            # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
            from pathlib import Path
            from tianshu_runtime import schema
            from tianshu_runtime.contract import ModelExecutor
            root = Path(schema.__file__).resolve().parents[1]
            entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:pointer", inputMode="PARAMETERS")
            config = {"entrypoint": entry, "outputName": "path"}
            model = ModelExecutor(root, config)
            try:
                result = model.execute({"path": "/orders", "key": "a/b"})
                assert result == {"path": "/orders/a~1b"}
            finally:
                model.shutdown()
        """
        native = self.input.apply(payload, "", False)
        args, kwargs = self._bind(native)
        try:
            result = self.target(*args, **kwargs)
        except tianshu.ResourceError:
            raise
        except Exception as exc:
            # User exception messages can contain customer data or credentials.
            raise ModelError(f"model raised {type(exc).__name__}") from exc
        try:
            wrapped = {self.output_name: result} if self.output_name else result
            return self.output.apply(wrapped, "", True)
        except (TypeError, ValueError, RecursionError) as exc:
            raise OutputError(str(exc) if isinstance(exc, InputError) else "invalid model output") from exc

    def shutdown(self):
        """Worker 正常退出时先调用配置的关闭钩子，再按注册的逆序执行 SDK 关闭钩子。任一钩子抛错会中断余下调用。

        输入参数
            无

        返回值
            None 执行钩子定义的清理操作。此方法没有重复调用保护，应由 Worker 在退出时调用一次。

        使用示例
            # 在独立 Worker 中运行，导入受信的示例入口会修改模块搜索路径并冻结 SDK 资源注册。
            from pathlib import Path
            from tianshu_runtime import schema
            from tianshu_runtime.contract import ModelExecutor
            root = Path(schema.__file__).resolve().parents[1]
            entry = dict(kind="FUNCTION", target="tianshu_runtime.schema:same_json", inputMode="PARAMETERS")
            config = {"entrypoint": entry, "outputName": "same"}
            model = ModelExecutor(root, config)
            try:
                assert model.execute({"left": 2, "right": 3})["same"] is False
            finally:
                model.shutdown()
        """
        if self.shutdown_hook:
            _hook(self.shutdown_hook)
        for hook in reversed(tianshu._registry.shutdowns):
            _hook(hook)
