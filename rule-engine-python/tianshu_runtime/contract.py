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
    """封装模型代码抛出的异常。执行阶段只向主管暴露异常类型，避免将业务输入或凭据带入诊断信息。"""
    pass


class OutputError(ModelError):
    """模型返回值违反输出契约或无法在限制内编码时抛出。Worker 回报模型错误后退出，由主管替换进程。"""
    pass


def _names(value):
    """解析入口配置中的点分名称 value，返回逐段的 Python 标识符。名称过长、片段非法或以双下划线开头时拒绝解析。"""
    if not isinstance(value, str) or len(value) > 512:
        raise ValueError("invalid module or symbol name")
    parts = value.split(".")
    if not all(p.isidentifier() and not p.startswith("__") for p in parts):
        raise ValueError("invalid module or symbol name")
    return parts


def _module(root, name):
    """在模型根目录 root 内定位并导入模块 name，核对实际加载的文件与包内路径一致才返回模块，防止误用同名已安装包。"""
    path = root.joinpath(*_names(name))
    file = next((f.resolve() for f in [path / "__init__.py", path.with_suffix(".py")] if f.is_file()), None)
    if file is None or not file.is_relative_to(root):
        raise ValueError("selected module must be present in the model package")
    module = importlib.import_module(name)
    if not getattr(module, "__file__", None) or Path(module.__file__).resolve() != file:
        raise ValueError("selected module conflicts with an installed module")
    return module


def _symbol(root, name):
    """根据配置 name 中以冒号分隔的模块名和属性路径，在 root 的模型包内查找并返回入口或生命周期钩子对象。"""
    if not isinstance(name, str) or name.count(":") != 1:
        raise ValueError("expected module:symbol")
    module_name, symbol = name.split(":")
    target = _module(root, module_name)
    for part in _names(symbol):
        target = getattr(target, part)
    return target


def _sync(target):
    """检查 target 及解开装饰器后的实际调用函数。返回可用于检查签名的函数、类或绑定的 __call__，拒绝异步和生成器入口。"""
    if not callable(target):
        raise ValueError("entry point must be callable")
    actual = target if inspect.isroutine(target) or inspect.isclass(target) else target.__call__
    for fn in (actual, inspect.unwrap(actual)):
        if inspect.iscoroutinefunction(fn) or inspect.isgeneratorfunction(fn) or inspect.isasyncgenfunction(fn):
            raise ValueError("only synchronous single-record callables are supported")
    return actual


def _hook(target):
    """校验生命周期钩子 target 可以无参同步调用，执行一次并忽略普通返回值。返回可等待对象或生成器时判定钩子无效。"""
    _sync(target)
    inspect.signature(target).bind()
    result = target()
    if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
        raise ValueError("lifecycle hook must complete synchronously")


def _read_schema(root, spec):
    """配置 spec 为字符串时，按模型目录 root 内的相对文件读取并解码 JSON，限制在控制消息大小内。
    内联声明直接返回，绝对路径、目录外文件或超限内容均拒绝加载。
    """
    if isinstance(spec, str):
        path = (root / spec).resolve()
        if Path(spec).is_absolute() or not path.is_relative_to(root) or path.stat().st_size > MAX_CONTROL:
            raise ValueError("invalid package schema path")
        return decode(path.read_bytes())
    return spec


def _overlay(native, explicit):
    """将显式契约节点 explicit 按公开字段名递归合入注解节点 native，保留已有 Python 适配规则，返回最终节点。
    编译过程中可原地更新节点和字段索引。类型、默认值或约束冲突，以及无默认值却放宽必填条件时会报错。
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
    """预热时递归比较实际结果 actual 与期望 expected，返回是否匹配。absolute 和 relative 分别为绝对及相对误差上限。
    等值的整型与浮点数可匹配，两侧均为整数或含超出双精度安全范围的大整数时不做近似比较。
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
    """每代 Worker 建立一个执行器，加载模型、编译契约并预热一次。准备成功后可反复调用 execute，正常退出前调用 shutdown。"""
    def __init__(self, root, config):
        """root 是已展开的模型目录，config 指定入口、资源模块、字段契约、钩子与预热用例。
        将目录加入模块搜索路径，解析同步函数或工厂实例，核对 SDK 与冻结契约摘要，再按顺序预加载资源、执行钩子和用例。
        任一步失败都会阻止该 Worker 进入就绪状态。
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
        """把类型提示 hints 和装饰器中的字段声明 declarations 编译为输入节点，同时记录签名调用计划。
        PAYLOAD 按一个位置参数处理，PARAMETERS 逐项处理原生默认值、可变位置参数和关键字参数。签名不兼容时拒绝加载。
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
        """以入口配置 entry 和已编译的输入输出节点生成公开与原生 Schema、字段目录、适配规则和调用计划。
        返回带 contractDigest 的契约字典。摘要取自添加摘要字段之前的规范 JSON，供多进程与恢复时核对。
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
        """将已校验的原生值 native 整理成调用模型所需的位置参数序列与关键字参数字典。
        展开可变参数前补齐必要的位置默认值，附加关键字与保留名冲突或绑定失败时抛出 InputError。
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
        """对解码后的单条 payload 应用输入映射，调用绑定入口，再按输出契约返回使用公开字段名的对象。
        输入不合规、模型异常和无效输出分别报告 InputError、ModelError 和 OutputError。资源异常原样传播以触发进程替换。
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
        """Worker 正常关闭时先执行配置指定的关闭钩子，再逆序执行 SDK 登记的钩子。钩子异常会中止后续调用并向上传播。"""
        if self.shutdown_hook:
            _hook(self.shutdown_hook)
        for hook in reversed(tianshu._registry.shutdowns):
            _hook(hook)
