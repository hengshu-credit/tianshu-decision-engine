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
    """将对象属性名或数组下标追加到 JSON 指针，先转义波浪号再转义斜线，供字段目录和校验错误精确定位。

    输入参数
        path (str) 父节点的 JSON 指针，根节点传空字符串。
        key (str | int) 原始字段名或从零开始的数组下标。

    返回值
        str 追加一段并完成转义的指针，不改动原有路径。

    使用示例
        from tianshu_runtime.schema import pointer
        path = pointer("/orders", 0)
        assert pointer(path, "fee/tax~1") == "/orders/0/fee~1tax~01"
    """
    token = str(key).replace("~", "~0").replace("/", "~1")
    return path + "/" + token


def same_json(left, right):
    """比较默认值或枚举候选时递归核对 Python 类型和值。对象键的排列顺序不影响比较，数组顺序必须一致。布尔、整数与浮点数分别判断。

    输入参数
        left (object) 左侧已解码的 JSON 值。
        right (object) 需要与左侧逐层比较的 JSON 值。

    返回值
        bool 所有对应位置的类型、键、元素顺序和值均一致时返回 True。

    使用示例
        from tianshu_runtime.schema import same_json
        assert same_json({"a": 1, "b": [0]}, {"b": [0], "a": 1})
        assert not same_json({"enabled": True}, {"enabled": 1})
    """
    if type(left) is not type(right):
        return False
    if isinstance(left, dict):
        return left.keys() == right.keys() and all(same_json(v, right[k]) for k, v in left.items())
    if isinstance(left, list):
        return len(left) == len(right) and all(same_json(a, b) for a, b in zip(left, right))
    return left == right


def _invalid(path, reason):
    """在契约校验失败处统一抛出 InputError，限制路径长度并给根节点提供明确位置。

    输入参数
        path (str) 错误所在的 JSON 指针，只保留前 240 个字符，空值显示为斜线。
        reason (str) 具体违反的契约条件，避免包含敏感的原始取值。

    返回值
        NoReturn 始终抛出含字段位置和原因的 InputError。

    使用示例
        from tianshu_runtime.schema import _invalid
        from tianshu_runtime.wire import InputError
        try:
            _invalid("/scores/0", "expected integer")
        except InputError as exc:
            assert str(exc).startswith("/scores/0")
    """
    raise InputError(f"{path[:240] or '/'}: {reason}")


def _scientific(value, kind, path):
    """将已加载的 NumPy、Torch 或 pandas 对象适配为当前输出节点可继续校验的值。转换前检查元素数量、类型及容器形状。
    张量会脱离计算图并移至 CPU，不支持的类型或过大的数组会触发 InputError。

    输入参数
        value (object) 模型返回的单个值，可为标量、数组、张量、Series 或 DataFrame。
        kind (str) 输出节点种类，多维数组要求 array，Series 也可映射为 object。
        path (str) 当前值的 JSON 指针，用于报告不匹配的位置。

    返回值
        object 转换后的 Python 标量、列表或字典，未识别为上述科学计算对象的值原样返回。

    使用示例
        # 需要当前模型环境已安装 NumPy。
        import numpy as np
        from tianshu_runtime.schema import _scientific
        scores = np.array([0.25, 0.75])
        assert _scientific(scores, "array", "/scores") == [0.25, 0.75]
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
    """描述契约对象中的一个字段，将 Python 原名与交换名称分开。把字段放入对象节点后调用 index 建立输入别名索引，实际取值检查由 node 执行。

    输入参数
        name (str) Python 参数、属性或字典键的原始名称。
        node (Node) 本字段使用的类型适配和约束节点。
        public (str) 请求和响应契约中的公开字段名。
        aliases (tuple[str, ...]) 可额外接受的输入拼写，默认为空元组。
        required (bool) 字段缺失时是否报错，默认 True。
        default (object) 输入端缺省值，默认 MISSING，显式 None 与未设置不同。
        label (str) 导出为 Schema 标题的展示名称，默认空串。
        description (str) 字段说明，默认空串。
        example (object) 对外展示的示例值，默认 MISSING，不参与缺省值填充。

    返回值
        Column 字段定义实例，供对象节点创建索引及导出字段契约。

    使用示例
        from tianshu_runtime.schema import Column, Node
        age = Column("age", Node("integer"), "ageYears", aliases=("years",))
        request = Node("object", fields={age.name: age}).index()
        assert request.apply({"years": 21}, "", False) == {"age": 21}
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
    """表示契约树中的一个类型。通常由 TypeCompiler 或 from_schema 编译生成，手工创建对象节点后要调用 index。
    使用 schema 和 adapter 导出结构与适配规则，用 apply 转换输入或校验输出。

    输入参数
        kind (str) 节点种类，如 object、array、integer、union，默认 any。
        fields (dict[str, Column]) 按原生名称索引的对象字段，默认新建空字典。
        extra (Node | None) 额外属性的校验节点，默认 None 表示禁止未声明属性。
        item (Node | None) 普通数组的元素节点或 Pydantic 的结构校验节点，默认 None。
        options (tuple[Node, ...]) 联合分支或定长元组各位置的节点，默认为空。
        cls (type | None) 需还原或序列化的 Python 类型，默认 None。
        fixed_tuple (bool) 是否按位置严格校验元组，默认 False。
        format (str) 字符串的特殊格式，支持 decimal、date、date-time，默认空串。
        rules (dict[str, object]) 数值、长度和枚举等约束，默认空字典，新增约束宜用 constrain。
        regex (re.Pattern[str] | None) 已编译的普通字符串匹配规则，默认 None。
        names (dict[str, Column]) 公开名和输入别名索引，默认空字典，由 index 重建。
        raw_schema (dict | None) 原始公开结构，提供时供 schema 直接复制，默认 None。
        native_schema (dict | None) 原生字段名结构的快照，默认 None。

    返回值
        Node 可复用的校验节点实例，包含类型信息及其嵌套字段或分支。

    使用示例
        from tianshu_runtime.schema import Node
        batch = Node("array", item=Node("integer")).constrain({"minItems": 1})
        assert batch.apply([4, 8], "", False) == [4, 8]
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
        """新建对象或更改字段后重建 names 索引。字段原名、公开名和别名不能跨字段冲突，冲突时抛出 ValueError。

        输入参数
            无

        返回值
            Node 当前实例。names 仅登记公开名与允许接收的别名，供输入查找。

        使用示例
            from tianshu_runtime.schema import Column, Node
            field = Column("amount", Node("number"), "total", aliases=("sum",))
            root = Node("object", fields={"amount": field}).index()
            assert root.names["sum"] is root.names["total"]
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
        """递归导出原生类型、嵌套字段、集合元素、候选分支以及公开名和可接受的别名。契约冻结时将这些信息计入摘要。

        输入参数
            无

        返回值
            dict[str, object] 包含 kind 的适配描述，按节点类型附加 pythonType、fields、items、alternatives 或 positions。

        使用示例
            from tianshu_runtime.schema import TypeCompiler
            spec = TypeCompiler(False).compile(list[int]).adapter()
            assert spec["kind"] == "array" and spec["items"]["kind"] == "integer"
        """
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
        """按当前节点的结构与约束递归生成 JSON Schema。若已有对应方向的原始结构，复制后返回。

        输入参数
            native (bool) 默认 False，使用公开字段名。传 True 改用 Python 原生字段名。

        返回值
            dict[str, object] 可供契约展示的类型、属性、必填清单、默认值及相应限制。

        使用示例
            from tianshu_runtime.schema import Column, Node
            field = Column("age", Node("integer"), "ageYears")
            node = Node("object", fields={"age": field}).index()
            assert node.schema()["required"] == ["ageYears"]
            assert node.schema(native=True)["required"] == ["age"]
        """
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
        """按当前节点递归转换并校验一个值。输入时恢复原生名称和 Python 类型，输出时导出公开字段和可交换的 JSON 值。
        超过深度、元素预算或字段约束时抛出带路径的 InputError。

        输入参数
            value (object) 已解码的请求值或 Python 模型返回的原生结果。
            path (str) 当前 JSON 指针，处理整条记录时传空字符串。
            output (bool) False 表示解析输入，True 表示校验并编码输出。
            depth (int) 当前递归深度，根节点默认 0。
            remaining (list[int] | None) 递归共享的单元素计数列表，原地扣减，默认 None 时按 MAX_ITEMS 初始化。

        返回值
            object 输入侧得到供模型使用的原生值，输出侧得到 JSON 可表示的标量、列表、字典或 None。

        使用示例
            from decimal import Decimal
            from tianshu_runtime.schema import TypeCompiler
            node = TypeCompiler(False).compile(Decimal)
            value = node.apply("12.50", "/price", output=False)
            assert node.apply(value, "/price", output=True) == "12.50"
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
        """按转换方向匹配对象字段，输入侧识别别名并逐次复制默认值，输出侧从原名映射到公开名。
        同一字段出现两种拼写、缺少必填项或存在未允许的额外属性时抛出 InputError。

        输入参数
            value (dict | object) 输入字典或原生输出对象。输出端也接受与 cls 匹配的数据类实例。
            path (str) 当前对象在报文中的 JSON 指针。
            output (bool) 输入解析传 False，输出转换传 True。
            depth (int) 当前对象所在的递归深度，子项在此基础上加一。
            remaining (list[int]) 已扣除本节点的共享剩余元素数，校验子项时继续扣减。

        返回值
            dict | object 按对应方向命名的字段映射。输入声明为数据类时返回构造好的数据类实例。

        使用示例
            from tianshu_runtime.schema import Column, Node
            field = Column("qty", Node("integer"), "count", required=False, default=1)
            node = Node("object", fields={"qty": field}).index()
            assert node._object({}, "", False, 0, [10]) == {"qty": 1}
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
        """检查十进制数、日期或带时区时间戳。拒绝非有限十进制数、无时区的日期时间和超过 1024 个字符的输入，格式错误时抛出 InputError。

        输入参数
            value (str | decimal.Decimal | datetime.date | datetime.datetime) 输入的格式化字符串，或与输出注解一致的原生值。
            path (str) 需要标出格式错误的字段路径。
            output (bool) False 为输入解析，True 为输出规范化。

        返回值
            str | decimal.Decimal | datetime.date | datetime.datetime 输入按注解恢复原生值，只有显式格式约束时保留合法字符串，输出统一为字符串。

        使用示例
            from datetime import date
            from tianshu_runtime.schema import TypeCompiler
            node = TypeCompiler(False).compile(date)
            assert node._formatted("2026-12-17", "/day", False) == date(2026, 12, 17)
        """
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
        """对已完成类型适配的值检查枚举、长度、数值界限和正则匹配。未满足约束时抛出带字段路径的 InputError。

        输入参数
            value (object) 已经按节点类型处理的标量或集合。
            path (str) 错误信息中要标明的 JSON 指针。

        返回值
            None 校验通过时直接结束，不改写字段值。

        使用示例
            from tianshu_runtime.schema import Node
            amount = Node("number").constrain({"minimum": 0})
            amount._check(12.5, "/amount")
        """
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
        """编译阶段将约束逐项加入当前节点，检查数值与长度限制是否适用，只为普通字符串预编译受支持的正则。
        不兼容的边界或不支持的正则表达式会导致编译失败。

        输入参数
            rules (dict[str, object]) 以 Schema 关键字为键的约束，如 minimum、minItems 或 pattern。

        返回值
            Node 已原地更新规则的当前节点，可继续调用 schema 或 apply。

        使用示例
            from tianshu_runtime.schema import Node
            code = Node("string").constrain({"pattern": "^[A-Z]+$", "maxLength": 3})
            assert code.apply("CNY", "/currency", False) == "CNY"
        """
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
    """把 Python 注解与装饰器声明编译成可复用的字段和节点。输入端和输出端应分别创建实例，避免混用方向相关的规则。

    输入参数
        output (bool) False 编译请求输入，True 编译模型输出，决定默认值、别名和 Pydantic 导出模式。

    返回值
        TypeCompiler 持有编译方向及递归检测状态的编译器实例。

    使用示例
        from tianshu_runtime.schema import TypeCompiler
        compiler = TypeCompiler(output=True)
        assert compiler.compile(tuple[int, str]).fixed_tuple
    """
    def __init__(self, output):
        """设置本次编译的方向并初始化活动类型集合，递归解析数据类和 TypedDict 时用它识别自引用。

        输入参数
            output (bool) False 编译请求输入，True 编译模型输出，决定默认值、别名和 Pydantic 导出模式。

        返回值
            None 在实例上记录 output 并将 active 初始化为空集合。

        使用示例
            from tianshu_runtime.schema import TypeCompiler
            compiler = TypeCompiler(output=False)
            assert not compiler.output and not compiler.active
        """
        self.output = output
        self.active = set()

    def column(self, name, hint, declaration=MISSING, required=True, native_default=False):
        """将单个形参或对象字段的注解、FieldSpec 和声明合成字段定义。约束冲突、重复元信息、输出默认值或额外输入别名都会导致编译失败。
        输入默认值会先经过编码与试校验。

        输入参数
            name (str) 非空的 Python 原始字段名。
            hint (object) 已解析的 Python 类型提示，可含 Annotated 和 FieldSpec。
            declaration (object) 附加的类型、字段字典或 FieldSpec，默认 MISSING 表示没有显式声明。
            required (bool) 由原生签名推断的必填性，默认 True，平台默认值可使输入变为可选。
            native_default (bool) 原生端是否已有缺省值，默认 False，用于判断是否允许放宽必填约束。

        返回值
            Column 包含原名、公开名、别名、必填性、默认值和已编译子节点的字段。

        使用示例
            from tianshu import field
            from tianshu_runtime.schema import TypeCompiler
            col = TypeCompiler(False).column("age", int, field(alias="years", ge=0))
            assert col.public == "years" and col.node.schema()["minimum"] == 0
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
        """递归解析基础类型、容器、枚举、数据类、TypedDict 和支持的 Pydantic 模型。
        拒绝递归类型、非字符串字典键、无法区分的对象联合以及不属于已知对象的补充字段。

        输入参数
            hint (object) 待编译的 Python 类型提示，未注解的 inspect.Parameter.empty 按 Any 处理。
            overlay (dict[str, object] | None) 按原生字段名提供的额外对象声明，默认 None。

        返回值
            Node 与该注解及编译方向匹配的校验节点，可用于导出 Schema 或实际转换。

        使用示例
            from tianshu_runtime.schema import TypeCompiler
            node = TypeCompiler(False).compile(tuple[int, str])
            assert node.apply([7, "A"], "", False) == (7, "A")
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
    """沿模型和容器注解递归补齐 Pydantic 输入 Schema 中未列出的兼容别名，并按模型配置决定是否同时接受原名。
    不支持的别名路径及关闭别名校验的冲突配置会抛出 ValueError。

    输入参数
        hint (object) Pydantic 模型类或包含该模型的注解，可含联合、容器及 Annotated。
        node (Node) 从同一模型的输入 JSON Schema 编译出的可变校验树。

    返回值
        None 原地更新字段的 aliases 并重建名称索引，随后仍由 Pydantic 根据原始 JSON 创建实例。

    使用示例
        # 需要模型环境已安装 Pydantic 2。
        from pydantic import BaseModel, ConfigDict, Field
        from tianshu_runtime.schema import _pydantic_names, from_schema
        class Order(BaseModel):
            model_config = ConfigDict(populate_by_name=True)
            price: int = Field(alias="amount")
        schema = Order.model_json_schema(by_alias=True)
        node = from_schema(schema, False, annotations_from_model=True)
        _pydantic_names(Order, node)
        assert node.names["price"] is node.names["amount"]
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
    """将显式 JSON Schema 编译为字段校验树。只支持无环的本地 $defs 引用，限制结构深度和解析总次数，拒绝不支持的关键字。
    输入默认值必须通过子节点校验，显式输出和必填字段不能由平台填充默认值。

    输入参数
        schema (dict[str, object]) 根结构声明，可含 properties、required、items、anyOf、$defs 及支持的字段约束。
        output (bool) False 校验输入契约，True 校验输出契约。
        annotations_from_model (bool) 仅限关键字，默认 False。模型导出的输出默认值由模型自身负责。

    返回值
        Node 已完成引用展开和约束检查的根节点，包含 $defs 时保留原始公开结构的副本。

    使用示例
        from tianshu_runtime.schema import from_schema
        spec = {"type": "object", "properties": {"qty": {"type": "integer", "default": 1}}}
        node = from_schema(spec, output=False)
        assert node.apply({}, "", False) == {"qty": 1}
    """
    budget = 2048
    decorations = {"$schema", "$defs", "title", "description", "examples", "default"}
    bounds = {"minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum", "minLength", "maxLength",
              "minItems", "maxItems", "pattern", "enum"}

    def parse(doc, refs=(), depth=0):
        """在 from_schema 内解析当前结构片段，按本次引用链识别循环。根声明、被引用节点及未直接用到的定义共享 2048 次解析预算。

        输入参数
            doc (dict[str, object]) 正在展开的子结构，引用从外层 schema 根节点解析。
            refs (tuple[str, ...]) 本条路径已访问的本地引用，默认空元组。
            depth (int) 当前递归深度，默认从 0 开始，子结构和引用目标各递增一层。

        返回值
            Node 当前片段对应的校验节点，结构非法、循环引用或超出预算时抛出 ValueError。

        使用示例
            # 通过外层入口触发内部 parse 对 $ref 和数组元素的递归解析。
            from tianshu_runtime.schema import from_schema
            spec = {"type": "array", "items": {"$ref": "#/$defs/count"},
                    "$defs": {"count": {"type": "integer", "minimum": 1}}}
            node = from_schema(spec, output=False)
            assert node.apply([1, 3], "", False) == [1, 3]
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
