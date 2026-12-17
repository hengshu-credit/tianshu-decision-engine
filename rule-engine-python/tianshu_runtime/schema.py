"""在模型解释器中将 Python 类型提示和 JSON Schema 编译为校验节点，供契约生成、请求适配与返回值检查复用。"""

import copy
import dataclasses
import datetime
import decimal
import enum
import inspect
import math
import re
import sys
import types
import typing
from dataclasses import dataclass, field

from tianshu import FieldSpec, MISSING
from tianshu_runtime.wire import MAX_DEPTH, MAX_ITEMS, InputError, encode


def pointer(path, key):
    """将属性名或数组下标 key 追加到 JSON 指针 path，转义波浪号和斜线后返回完整路径，供字段目录和校验错误定位。"""
    token = str(key).replace("~", "~0").replace("/", "~1")
    return path + "/" + token


def same_json(left, right):
    """对 left 和 right 逐层比较 Python 类型、对象键、数组顺序与值，返回是否严格相等。用于默认值和枚举检查，区分布尔值与数字。"""
    if type(left) is not type(right):
        return False
    if isinstance(left, dict):
        return left.keys() == right.keys() and all(same_json(v, right[k]) for k, v in left.items())
    if isinstance(left, list):
        return len(left) == len(right) and all(same_json(a, b) for a, b in zip(left, right))
    return left == right


def _invalid(path, reason):
    """在校验失败的位置抛出 InputError，包含截断至 240 字符的字段路径 path 和原因 reason，根节点以斜线表示。"""
    raise InputError(f"{path[:240] or '/'}: {reason}")


def _scientific(value, kind, path):
    """按输出节点类型 kind 将已加载的 NumPy、Torch 或 pandas 值 value 转为标量、列表或字典。
    普通值原样返回，元素超限、形状或类型不受支持时按 path 报错，避免在适配前复制过大结果。
    """
    module = type(value).__module__.partition(".")[0]
    if module == "numpy":
        numpy = sys.modules["numpy"]
        if isinstance(value, (numpy.generic, numpy.ndarray)):
            if value.dtype.kind not in "biufUS" or value.size > MAX_ITEMS:
                _invalid(path, "unsupported NumPy dtype or element count")
            if isinstance(value, numpy.ndarray) and value.ndim and kind != "array":
                _invalid(path, "NumPy array needs an array output schema")
            return value.tolist()
    if module == "torch" and isinstance(value, sys.modules["torch"].Tensor):
        if value.numel() > MAX_ITEMS or (value.ndim and kind != "array"):
            _invalid(path, "tensor shape requires a matching array schema")
        return value.detach().cpu().tolist()
    if module == "pandas":
        pandas = sys.modules["pandas"]
        if isinstance(value, (pandas.Series, pandas.DataFrame)):
            if value.size > MAX_ITEMS:
                _invalid(path, "pandas element limit exceeded")
            if kind == "array":
                return value.to_dict("records") if isinstance(value, pandas.DataFrame) else value.tolist()
            if kind == "object" and isinstance(value, pandas.Series):
                return value.to_dict()
            _invalid(path, "pandas output requires a records, array or object schema")
    return value


@dataclass
class Column:
    """描述对象中的一个字段。name 是 Python 原名，public 是交换名称，aliases 为额外可接受的输入名，node 负责类型转换与校验。
    编译器还在此保存必填标志、缺省值和展示信息，供生成契约与处理缺失字段使用。
    """
    name: str
    node: object
    public: str
    aliases: tuple = ()
    required: bool = True
    default: object = MISSING
    label: str = ""
    description: str = ""
    example: object = MISSING


@dataclass
class Node:
    """表示契约树中的一个类型及其校验规则。对象维护字段与别名索引，数组保存元素规则，联合类型保存候选分支。
    编译完成后用 schema 和 adapter 导出描述，用 apply 将单条输入转为模型参数，或把预测结果转为 JSON 值。
    """
    kind: str = "any"
    fields: dict = field(default_factory=dict)
    extra: object = None
    item: object = None
    options: tuple = ()
    cls: object = None
    fixed_tuple: bool = False
    format: str = ""
    rules: dict = field(default_factory=dict)
    regex: object = None
    names: dict = field(default_factory=dict)
    raw_schema: dict | None = None
    native_schema: dict | None = None

    def index(self):
        """创建对象节点或调整字段后调用，按公开名称和输入别名重建查找表并返回当前节点。
        若不同字段的原名、公开名或兼容别名发生冲突则抛出 ValueError。
        """
        self.names = {}
        owned = {}
        for col in self.fields.values():
            for name in {col.name, col.public, *col.aliases}:
                if name in owned and owned[name] != col.name:
                    raise ValueError(f"field alias collision at {name}")
                owned[name] = col.name
            for name in (col.public, *col.aliases):
                self.names[name] = col
        return self

    def adapter(self):
        """递归导出类型、Python 适配类、字段名与接受的别名等信息。返回供冻结契约计算摘要的字典，使嵌套别名变化也能被检测。"""
        spec = {"kind": self.kind}
        if self.cls:
            spec["pythonType"] = self.cls.__module__ + "." + self.cls.__qualname__
        if self.item:
            spec["items"] = self.item.adapter()
        if self.extra:
            spec["additionalProperties"] = self.extra.adapter()
        if self.options:
            spec["alternatives" if self.kind == "union" else "positions"] = [v.adapter() for v in self.options]
        if self.fields:
            spec["fields"] = {c.name: {"publicName": c.public, "acceptedAliases": list(c.aliases),
                                       "adapter": c.node.adapter()} for c in self.fields.values()}
        return spec

    def schema(self, native=False):
        """将当前节点递归导出为 JSON Schema 字典。默认使用公开名称，native 为真时按 Python 原名生成，供双方比对字段路径。"""
        if native and self.native_schema is not None:
            return copy.deepcopy(self.native_schema)
        if self.raw_schema is not None and not native:
            return copy.deepcopy(self.raw_schema)
        if self.kind == "any":
            result = {}
        elif self.kind == "union":
            result = {"anyOf": [n.schema(native) for n in self.options]}
        elif self.kind == "object":
            result = {"type": "object", "properties": {}, "required": [],
                      "additionalProperties": self.extra.schema(native) if self.extra else False}
            if result["additionalProperties"] == {}:
                result["additionalProperties"] = True
            for col in self.fields.values():
                name = col.name if native else col.public
                prop = col.node.schema(native)
                if col.default is not MISSING:
                    prop["default"] = copy.deepcopy(col.default)
                if col.label:
                    prop["title"] = col.label
                if col.description:
                    prop["description"] = col.description
                if col.example is not MISSING:
                    prop["examples"] = [col.example]
                result["properties"][name] = prop
                if col.required:
                    result["required"].append(name)
        elif self.kind == "array" and self.fixed_tuple:
            result = {"type": "array", "prefixItems": [n.schema(native) for n in self.options],
                      "items": False, "minItems": len(self.options), "maxItems": len(self.options)}
        elif self.kind == "array":
            result = {"type": "array", "items": self.item.schema(native)}
        elif self.kind == "pydantic":
            result = copy.deepcopy(self.raw_schema)
        else:
            result = {"type": self.kind}
        if self.format:
            result["format"] = self.format
        result.update(self.rules)
        return result

    def apply(self, value, path, output, depth=0, remaining=None):
        """以 JSON 指针 path 定位 value。output 为假时把请求转换为 Python 值，为真时校验模型返回值并转为可交换的 JSON 值。
        根调用使用空路径并省略 depth 与 remaining，递归时传递当前深度并共享剩余元素计数。校验不通过时按字段路径报告 InputError。
        """
        if remaining is None:
            remaining = [MAX_ITEMS]
        remaining[0] -= 1
        if remaining[0] < 0:
            _invalid(path, "JSON element limit exceeded")
        if depth > MAX_DEPTH:
            _invalid(path, "nesting limit exceeded")
        if output:
            value = _scientific(value, self.kind, path)
        if self.kind == "union":
            for option in self.options:
                try:
                    return option.apply(value, path, output, depth + 1, remaining)
                except InputError:
                    continue
            _invalid(path, "no union alternative matches")
        if self.cls and isinstance(self.cls, enum.EnumMeta) and output and isinstance(value, self.cls):
            value = value.value
        if self.kind == "pydantic":
            if output:
                if not isinstance(value, self.cls):
                    _invalid(path, "expected annotated Pydantic model")
                return self.item.apply(value.model_dump(mode="json", by_alias=True), path, True, depth + 1, remaining)
            self.item.apply(value, path, False, depth + 1, remaining)
            try:
                return self.cls.model_validate_json(encode(value), strict=True)
            except ValueError:
                _invalid(path, "Pydantic validation failed")
        if self.kind == "object":
            return self._object(value, path, output, depth, remaining)
        if self.kind == "array":
            if not isinstance(value, (list, tuple) if output else list) or len(value) > MAX_ITEMS:
                _invalid(path, "expected a bounded array")
            if self.fixed_tuple and len(value) != len(self.options):
                _invalid(path, "tuple length mismatch")
            self._check(value, path)
            arr = [(self.options[i] if self.fixed_tuple else self.item).apply(v, pointer(path, i), output, depth + 1, remaining)
                   for i, v in enumerate(value)]
            return tuple(arr) if self.cls is tuple and not output else arr
        if self.kind == "any":
            if isinstance(value, dict):
                if len(value) > MAX_ITEMS:
                    _invalid(path, "object too large")
                result = {}
                for k, item in value.items():
                    if not isinstance(k, str):
                        _invalid(path, "expected a string property name")
                    result[k] = self.apply(item, pointer(path, k), output, depth + 1, remaining)
                return result
            if isinstance(value, (tuple, list)):
                if len(value) > MAX_ITEMS:
                    _invalid(path, "array too large")
                return [self.apply(item, pointer(path, i), output, depth + 1, remaining) for i, item in enumerate(value)]
            if value is not None and type(value) not in (str, int, bool, float):
                _invalid(path, "unsupported JSON value")
            if type(value) is float and not math.isfinite(value):
                _invalid(path, "non-finite number")
        elif self.kind == "string":
            if self.format:
                value = self._formatted(value, path, output)
            elif not isinstance(value, str):
                _invalid(path, "expected string")
        elif self.kind == "boolean" and type(value) is not bool:
            _invalid(path, "expected boolean")
        elif self.kind == "integer" and type(value) is not int:
            _invalid(path, "expected integer")
        elif self.kind == "number" and (type(value) not in (int, float) or type(value) is float and not math.isfinite(value)):
            _invalid(path, "expected a finite number")
        elif self.kind == "null" and value is not None:
            _invalid(path, "expected null")
        self._check(value, path)
        if self.cls and isinstance(self.cls, enum.EnumMeta) and not output:
            return self.cls(value)
        return value

    def _object(self, value, path, output, depth, remaining):
        """处理 path 处的对象 value。按 output 方向选择字段索引，输入侧解析别名并复制默认值，输出侧将原名映射为公开名。
        递归传入 depth 和共享计数 remaining，返回字典或输入端的数据类实例。重复拼写、缺失必填项及未授权的额外属性会报错。
        """
        if output and self.cls and dataclasses.is_dataclass(self.cls) and isinstance(value, self.cls):
            value = {f.name: getattr(value, f.name) for f in dataclasses.fields(value)}
        if not isinstance(value, dict) or len(value) > MAX_ITEMS:
            _invalid(path, "expected a bounded object")
        result, seen = {}, set()
        for key, item in value.items():
            if not isinstance(key, str):
                _invalid(path, "expected a string property name")
            col = self.fields.get(key) if output else self.names.get(key)
            subpath = pointer(path, key)
            if col is None:
                if self.extra is None or key in self.fields or key in self.names:
                    _invalid(subpath, "unexpected property")
                result[key] = self.extra.apply(item, subpath, output, depth + 1, remaining)
                continue
            if col.name in seen:
                _invalid(subpath, "two spellings of the same property")
            seen.add(col.name)
            dest = col.public if output else col.name
            result[dest] = col.node.apply(item, subpath, output, depth + 1, remaining)
        for col in self.fields.values():
            if col.name in seen:
                continue
            if not output and col.default is not MISSING:
                result[col.name] = col.node.apply(copy.deepcopy(col.default), pointer(path, col.public), False, depth + 1, remaining)
            elif col.required:
                _invalid(pointer(path, col.public), "missing required property")
        if not output and self.cls and dataclasses.is_dataclass(self.cls):
            return self.cls(**result)
        return result

    def _formatted(self, value, path, output):
        """在 path 处校验十进制数、日期或带时区时间戳 value。按 output 方向和 Python 注解返回原生对象、合法输入字符串或规范化输出字符串。"""
        converter = {"decimal": decimal.Decimal, "date": datetime.date, "date-time": datetime.datetime}[self.format]
        try:
            if output and self.cls is converter:
                if type(value) is not converter:
                    _invalid(path, "output does not match declared format")
                parsed = value
            else:
                if not isinstance(value, str) or len(value) > 1024:
                    _invalid(path, "expected a formatted string")
                if self.format == "decimal" and not re.fullmatch(r"-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?", value):
                    _invalid(path, "invalid decimal")
                parsed = converter(value) if converter is decimal.Decimal else converter.fromisoformat(value)
            if converter is decimal.Decimal and not parsed.is_finite():
                _invalid(path, "non-finite decimal")
            if converter is datetime.datetime and parsed.utcoffset() is None:
                _invalid(path, "timestamp must include a time zone")
            if not output:
                return parsed if self.cls is converter else value
            return str(parsed) if converter is decimal.Decimal else parsed.isoformat()
        except (ValueError, decimal.InvalidOperation):
            _invalid(path, "invalid " + self.format)

    def _check(self, value, path):
        """在类型适配后按当前规则检查 value 的枚举、长度、数值边界和正则约束。违反约束时以 path 标注出错字段，成功时直接返回。"""
        rules = self.rules
        if "enum" in rules and not any(same_json(value, candidate) for candidate in rules["enum"]):
            _invalid(path, "unexpected enum value")
        if isinstance(value, (str, list, tuple)):
            length = len(value)
            if length < rules.get("minLength", rules.get("minItems", 0)) or length > rules.get("maxLength", rules.get("maxItems", math.inf)):
                _invalid(path, "length out of range")
        if type(value) in (int, float):
            if ("minimum" in rules and value < rules["minimum"] or
                    "maximum" in rules and value > rules["maximum"] or
                    "exclusiveMinimum" in rules and value <= rules["exclusiveMinimum"] or
                    "exclusiveMaximum" in rules and value >= rules["exclusiveMaximum"]):
                _invalid(path, "number out of range")
        if self.regex and not self.regex.search(value):
            _invalid(path, "string does not match pattern")

    def constrain(self, rules):
        """编译时将 rules 合并到当前节点并返回自身。检查数值边界和长度与字段类型是否相符，只为普通字符串预编译受支持的正则表达式。"""
        for k, v in rules.items():
            if k in ("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum"):
                if self.kind not in ("integer", "number") or type(v) not in (int, float) or not math.isfinite(v):
                    raise ValueError("numeric constraint requires a finite bound and numeric field")
            elif k in ("minItems", "maxItems", "minLength", "maxLength"):
                if self.kind != ("array" if k.endswith("Items") else "string") or type(v) is not int or v < 0:
                    raise ValueError("invalid length constraint")
            elif k == "pattern":
                # A small deterministic subset keeps validation time bounded for long input.
                if not isinstance(v, str) or len(v) > 128 or re.search(r"[()|]|\\[1-9]", v) or sum(v.count(c) for c in "*+{") > 1:
                    raise ValueError("unsupported regular expression")
                if self.kind != "string" or self.format:
                    raise ValueError("pattern requires a plain string")
                self.regex = re.compile(v)
            self.rules[k] = v
        return self


class TypeCompiler:
    """由执行器为输入和输出分别创建，解析类型注解、装饰器字段声明与嵌套对象，生成可复用的 Column 和 Node。"""
    def __init__(self, output):
        """output 指定编译方向，影响默认值、别名和 Pydantic 模式。初始化空的活动类型集合，用于检测递归声明。"""
        self.output = output
        self.active = set()

    def column(self, name, hint, declaration=MISSING, required=True, native_default=False):
        """按原生字段名 name、注解 hint 与可选声明 declaration 生成 Column。required 给出原生必填性，native_default 表示原生端可提供默认值。
        合并字段约束时拒绝冲突声明，输入默认值先按契约试校验，输出字段不能指定默认值或额外输入别名。
        """
        if not isinstance(name, str) or not name:
            raise ValueError("field name must be a nonempty string")
        metadata = []
        while typing.get_origin(hint) is typing.Annotated:
            hint, *tags = typing.get_args(hint)
            if any(not isinstance(tag, FieldSpec) for tag in tags):
                raise ValueError(f"unsupported Annotated metadata at {name}")
            metadata.extend(tags)
        if isinstance(declaration, FieldSpec):
            metadata.append(declaration)
            declaration = MISSING
        spec = metadata[0] if metadata else FieldSpec()
        if len(metadata) > 1:
            # Combining ownership of defaults and aliases implicitly makes public names ambiguous.
            raise ValueError(f"duplicate field metadata at {name}")
        if spec.type_hint is not MISSING:
            declaration = spec.type_hint
        if isinstance(declaration, dict):
            node = self.compile(hint, declaration)
        else:
            node = self.compile(hint)
            if declaration is not MISSING:
                declared = self.compile(declaration)
                if node.kind != "any" and node.schema() != declared.schema():
                    raise ValueError(f"declared type conflicts with type annotation at {name}")
                node = declared
        rules = {"minimum": spec.ge, "exclusiveMinimum": spec.gt, "maximum": spec.le, "exclusiveMaximum": spec.lt,
                 "minItems" if node.kind == "array" else "minLength": spec.min_length,
                 "maxItems" if node.kind == "array" else "maxLength": spec.max_length, "pattern": spec.pattern}
        rules = {key: value for key, value in rules.items() if value is not None}
        if node.kind == "union" and rules:
            for branch in node.options:
                if branch.kind != "null":
                    branch.constrain(rules)
        else:
            node.constrain(rules)
        if self.output and (spec.default is not MISSING or spec.aliases):
            raise ValueError(f"output cannot declare a default or input aliases at {name}")
        if spec.default is not MISSING:
            encode(spec.default)
            node.apply(copy.deepcopy(spec.default), pointer("", name), False)
            required = False
        if spec.required is not None:
            if required and not spec.required and hint is not typing.Any and not native_default:
                raise ValueError(f"required native field cannot be omitted at {name}")
            required = spec.required
        return Column(name, node, spec.alias or name, spec.aliases, required, copy.deepcopy(spec.default),
                      spec.label, spec.description, copy.deepcopy(spec.example))

    def compile(self, hint, overlay=None):
        """递归编译注解 hint，返回处理该类型的节点。可用 overlay 按字段补充对象声明，已知结构中的字段须与注解匹配。
        识别基础类型、容器、枚举、数据类、TypedDict 和支持的 Pydantic 模型，拒绝递归类型与无法明确选择的对象联合。
        """
        if hint is inspect.Parameter.empty:
            hint = typing.Any
        origin, args = typing.get_origin(hint), typing.get_args(hint)
        if hint in (typing.Any, dict) or origin is dict:
            if origin is dict and args[0] is not str:
                raise ValueError("dictionary key type must be str")
            if overlay is not None:
                return Node("object", fields={name: self.column(name, typing.Any, d) for name, d in overlay.items()}).index()
            return Node() if hint is typing.Any else Node("object", extra=self.compile(args[1]) if args else Node())
        if origin is typing.Annotated:
            return self.column("_", hint).node
        if origin in (typing.Required, typing.NotRequired):
            return self.compile(args[0], overlay)
        if origin in (typing.Union, types.UnionType):
            options = tuple(self.compile(t) for t in args)
            if sum(n.kind in ("object", "pydantic") for n in options) > 1:
                raise ValueError("object union requires an unambiguous adapter")
            return Node("union", options=options)
        if origin is typing.Literal or inspect.isclass(hint) and issubclass(hint, enum.Enum):
            values = list(args) if origin is typing.Literal else [v.value for v in hint]
            if not values or any(v is not None and type(v) not in (bool, int, float, str) for v in values):
                raise ValueError("unsupported enum value")
            primitive = type(values[0]) if all(type(v) is type(values[0]) for v in values) else typing.Any
            node = self.compile(primitive)
            node.rules["enum"] = values
            node.cls = None if origin is typing.Literal else hint
            return node
        if overlay is not None and not (typing.is_typeddict(hint) or dataclasses.is_dataclass(hint)):
            raise ValueError("object declaration conflicts with annotation")
        if origin in (list, tuple) or hint in (tuple, list):
            if origin is tuple and args and args[-1] is not Ellipsis:
                return Node("array", cls=tuple, fixed_tuple=True, options=tuple(self.compile(t) for t in args))
            return Node("array", item=self.compile(args[0]) if args else Node(), cls=origin or hint)
        primitive = {type(None): "null", None: "null", int: "integer", float: "number", str: "string", bool: "boolean"}
        if hint in primitive:
            return Node(primitive[hint])
        formats = {decimal.Decimal: "decimal", datetime.date: "date", datetime.datetime: "date-time"}
        if hint in formats:
            return Node("string", cls=hint, format=formats[hint])
        if typing.is_typeddict(hint) or dataclasses.is_dataclass(hint):
            if hint in self.active or len(self.active) > MAX_DEPTH:
                raise ValueError("recursive or excessively nested type")
            self.active.add(hint)
            try:
                hints = typing.get_type_hints(hint, include_extras=True)
                typed = typing.is_typeddict(hint)
                declared_fields = {} if typed else {f.name: f for f in dataclasses.fields(hint)}
                if overlay and not overlay.keys() <= hints.keys():
                    raise ValueError("field declaration is absent from annotated object")
                fields = {}
                for name, child_hint in hints.items():
                    if not typed and (name not in declared_fields or not declared_fields[name].init and not self.output):
                        continue
                    required = name in hint.__required_keys__ if typed else (
                        declared_fields[name].default is dataclasses.MISSING and declared_fields[name].default_factory is dataclasses.MISSING)
                    modifier = typing.get_origin(child_hint)
                    if modifier in (typing.Required, typing.NotRequired):
                        required = modifier is typing.Required
                        child_hint = typing.get_args(child_hint)[0]
                    fields[name] = self.column(name, child_hint, (overlay or {}).get(name, MISSING), required)
                return Node("object", fields=fields, cls=None if typed else hint).index()
            finally:
                self.active.remove(hint)
        if inspect.isclass(hint) and hasattr(hint, "model_validate_json") and hasattr(hint, "model_json_schema"):
            mode = "serialization" if self.output else "validation"
            schema = hint.model_json_schema(mode=mode, by_alias=True)
            validator = from_schema(schema, self.output, annotations_from_model=True)
            if not self.output:
                _pydantic_names(hint, validator)
            catalog = {}
            for native, info in {**hint.model_fields, **getattr(hint, "model_computed_fields", {})}.items():
                if self.output:
                    name = getattr(info, "serialization_alias", None) or info.alias or native
                else:
                    alias = getattr(info, "validation_alias", None) or native
                    name = getattr(alias, "choices", [alias])[0]
                if name in validator.fields:
                    catalog[native] = dataclasses.replace(validator.fields[name], name=native)
            return Node("pydantic", cls=hint, fields=catalog, raw_schema=schema, item=validator,
                        native_schema=hint.model_json_schema(mode=mode, by_alias=False))
        raise ValueError("unsupported Python annotation; declare a supported adapter")


def _pydantic_names(hint, node):
    """根据 Pydantic 类型 hint 补全输入校验树 node 中的别名和可用原名，递归更新对象索引。
    这样结构检查能识别模型允许的多个拼写，实际模型仍由 Pydantic 使用原始 JSON 构造一次。
    """
    # Pydantic's exported JSON Schema contains only its first accepted spelling. Teach the
    # strict structural check all spellings, then pass the original JSON to Pydantic exactly once.
    origin, args = typing.get_origin(hint), typing.get_args(hint)
    if origin is typing.Annotated:
        return _pydantic_names(args[0], node)
    if node.kind == "array" and args:
        if node.fixed_tuple:
            for t, n in zip(args, node.options):
                _pydantic_names(t, n)
        else:
            _pydantic_names(args[0], node.item)
    elif node.kind == "union" and len(node.options) == len(args):
        for t, n in zip(args, node.options):
            _pydantic_names(t, n)
    elif origin is dict and node.extra and len(args) == 2:
        _pydantic_names(args[1], node.extra)
    elif node.kind == "object" and hasattr(hint, "model_fields"):
        config = hint.model_config
        for native, field_info in hint.model_fields.items():
            alias = field_info.validation_alias or native
            choices = getattr(alias, "choices", [alias])
            if not choices or any(not isinstance(k, str) for k in choices):
                raise ValueError("unsupported Pydantic alias path")
            if config.get("validate_by_alias") is False and choices != [native]:
                raise ValueError("Pydantic validation aliases must be enabled for aliased fields")
            canonical = choices[0]
            col = node.fields[canonical]
            accepted = list(choices[1:])
            if config.get("validate_by_name", config.get("populate_by_name", False)) and native != canonical:
                accepted.append(native)
            col.aliases = tuple(dict.fromkeys(accepted))
            _pydantic_names(field_info.annotation, col.node)
        node.index()


def from_schema(schema, output, *, annotations_from_model=False):
    """将显式 schema 编译为校验节点，output 决定按输入或输出约束处理默认值。annotations_from_model 表示声明来自模型导出，
    这时输出默认值由模型自行处理。仅解析无环的本地 $defs 引用，拒绝超出交换协议范围的关键字或过大的结构。
    """
    budget = 2048
    decorations = {"$schema", "$defs", "title", "description", "examples", "default"}
    bounds = {"minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "minLength", "maxLength",
              "minItems", "maxItems", "pattern", "enum"}

    def parse(doc, refs=(), depth=0):
        """递归编译当前片段 doc，返回对应的校验节点。refs 保存当前引用链以检测环，depth 限制嵌套层数，
        整份声明共享 2048 次解析预算，引用目标及未直接使用的定义也要通过检查。
        """
        nonlocal budget
        budget -= 1
        if depth > MAX_DEPTH or budget < 0 or not isinstance(doc, dict):
            raise ValueError("invalid or excessive schema")
        if "$ref" in doc:
            ref = doc["$ref"]
            if not isinstance(ref, str) or not ref.startswith("#/$defs/") or ref in refs or doc.keys() - decorations - {"$ref"}:
                raise ValueError("only acyclic local $defs references are supported")
            target = schema
            for token in ref[2:].split("/"):
                target = target[token.replace("~1", "/").replace("~0", "~")]
            return parse(target, (*refs, ref), depth + 1)
        parse_child = lambda d: parse(d, refs, depth + 1)
        typ = doc.get("type")
        used = decorations | bounds | {"type", "const"}
        if "anyOf" in doc or isinstance(typ, list):
            used.add("anyOf")
            variants = doc.get("anyOf") or [{"type": t} for t in typ]
            if not isinstance(variants, list) or not 1 <= len(variants) <= 16:
                raise ValueError("invalid schema union")
            node = Node("union", options=tuple(parse_child(d) for d in variants))
        elif typ == "object" or "properties" in doc:
            used |= {"properties", "required", "additionalProperties"}
            props = doc.get("properties", {})
            required = doc.get("required", [])
            if not isinstance(props, dict) or not isinstance(required, list) or set(required) - props.keys():
                raise ValueError("invalid required properties")
            fields = {}
            for k, d in props.items():
                child = parse_child(d)
                # A Pydantic serializer may document its model default. It owns materialization;
                # the platform never fills a missing output property.
                default = MISSING if annotations_from_model and output else d.get("default", MISSING)
                if default is not MISSING and (output or k in required):
                    raise ValueError("output or required field cannot use a default")
                if default is not MISSING:
                    child.apply(default, pointer("", k), False)
                fields[k] = Column(k, child, k, required=k in required, default=default)
            extra = doc.get("additionalProperties", not bool(props))
            node = Node("object", fields=fields, extra=(Node() if extra is True else parse_child(extra) if extra is not False else None)).index()
        elif typ == "array":
            used |= {"items", "prefixItems"}
            if "prefixItems" in doc:
                if doc.get("items") is not False or doc.get("minItems") != len(doc["prefixItems"]) or doc.get("maxItems") != len(doc["prefixItems"]):
                    raise ValueError("only fixed length prefixItems are supported")
                node = Node("array", fixed_tuple=True, options=tuple(parse_child(d) for d in doc["prefixItems"]))
            else:
                node = Node("array", item=parse_child(doc.get("items", {})))
        elif typ in ("string", "integer", "boolean", "number", "null", None):
            node = Node(typ or "any")
            if "format" in doc:
                used.add("format")
                if typ != "string" or doc["format"] not in ("date", "date-time", "decimal"):
                    raise ValueError("unsupported schema format")
                node.format = doc["format"]
        else:
            raise ValueError("unsupported schema type")
        if doc.keys() - used:
            raise ValueError("unsupported schema keyword: " + sorted(doc.keys() - used)[0])
        rules = {k: v for k, v in doc.items() if k in bounds}
        if "const" in doc:
            rules["enum"] = [doc["const"]]
        if "enum" in rules and (not isinstance(rules["enum"], list) or not rules["enum"]):
            raise ValueError("empty schema enum")
        if node.kind == "union" and rules:
            raise ValueError("declare constraints on schema union alternatives")
        return node.constrain(rules)

    root = parse(schema)
    if "$defs" in schema:
        root.raw_schema = copy.deepcopy(schema)
        for definition in schema["$defs"].values():
            parse(definition)
    return root
