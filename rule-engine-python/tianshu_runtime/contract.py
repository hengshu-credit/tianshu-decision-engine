"""Worker-only entry point resolution, immutable contract compilation and invocation."""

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
    pass


class OutputError(ModelError):
    pass


def _names(value):
    if not isinstance(value, str) or len(value) > 512:
        raise ValueError("invalid module or symbol name")
    parts = value.split(".")
    if not all(p.isidentifier() and not p.startswith("__") for p in parts):
        raise ValueError("invalid module or symbol name")
    return parts


def _module(root, name):
    path = root.joinpath(*_names(name))
    file = next((f.resolve() for f in [path / "__init__.py", path.with_suffix(".py")] if f.is_file()), None)
    if file is None or not file.is_relative_to(root):
        raise ValueError("selected module must be present in the model package")
    module = importlib.import_module(name)
    if not getattr(module, "__file__", None) or Path(module.__file__).resolve() != file:
        raise ValueError("selected module conflicts with an installed module")
    return module


def _symbol(root, name):
    if not isinstance(name, str) or name.count(":") != 1:
        raise ValueError("expected module:symbol")
    module_name, symbol = name.split(":")
    target = _module(root, module_name)
    for part in _names(symbol):
        target = getattr(target, part)
    return target


def _sync(target):
    if not callable(target):
        raise ValueError("entry point must be callable")
    actual = target if inspect.isroutine(target) or inspect.isclass(target) else target.__call__
    for fn in (actual, inspect.unwrap(actual)):
        if inspect.iscoroutinefunction(fn) or inspect.isgeneratorfunction(fn) or inspect.isasyncgenfunction(fn):
            raise ValueError("only synchronous single-record callables are supported")
    return actual


def _hook(target):
    _sync(target)
    inspect.signature(target).bind()
    result = target()
    if inspect.isawaitable(result) or inspect.isgenerator(result) or inspect.isasyncgen(result):
        raise ValueError("lifecycle hook must complete synchronously")


def _read_schema(root, spec):
    if isinstance(spec, str):
        path = (root / spec).resolve()
        if Path(spec).is_absolute() or not path.is_relative_to(root) or path.stat().st_size > MAX_CONTROL:
            raise ValueError("invalid package schema path")
        return decode(path.read_bytes())
    return spec


def _overlay(native, explicit):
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
    def __init__(self, root, config):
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
        if self.shutdown_hook:
            _hook(self.shutdown_hook)
        for hook in reversed(tianshu._registry.shutdowns):
            _hook(hook)
