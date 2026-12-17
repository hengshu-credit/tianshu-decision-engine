"""主管和 Worker 的私有通信协议。长度前缀分别标明控制头和载荷的字节数，两部分独立编解码。"""

import json
import math
import re
import struct

PREFIX = struct.Struct("!II")
MAX_HEADER = 4096
MAX_CONTROL = 2 * 1024 * 1024
MAX_DEPTH = 48
MAX_ITEMS = 200_000
SURROGATE = re.compile(r"[\ud800-\udfff]")


class InputError(ValueError):
    """标识业务输入在 JSON 解码或契约校验阶段被拒绝。Worker 捕获这类输入错误后返回 INVALID_INPUT。

    输入参数
        args (tuple[object, ...]) 异常构造器的位置参数，通常传一条可以返回给调用者的字段错误说明。

    返回值
        InputError 可在输入校验边界捕获的 ValueError 子类实例。

    使用示例
        from tianshu_runtime.wire import InputError, decode

        try:
            decode(b'{"age":20,"age":21}')
        except InputError as exc:
            assert "duplicate JSON property" in str(exc)
    """
    pass


class ProtocolError(ValueError):
    """表示进程间通信帧违反协议，例如版本不支持、正文超限或返回任务身份不匹配。
    主管收到此异常后不能把该帧作为当前任务的有效结果。

    输入参数
        args (tuple[object, ...]) 异常构造器的位置参数，通常包含具体的协议违约原因。

    返回值
        ProtocolError 表示通道或协议错误的异常实例。

    使用示例
        from tianshu_runtime.wire import ProtocolError, parse_header

        try:
            parse_header(b'{"v":2}')
        except ProtocolError as exc:
            assert "unsupported IPC header" in str(exc)
    """
    pass


def _pairs(pairs):
    """作为 json.loads 的 object_pairs_hook，在构造字典前拒绝同一对象中的重复键。
    嵌套对象分别检查，出现重名时抛出 InputError，防止后一个值覆盖前一个值。

    输入参数
        pairs (list[tuple[str, object]]) 解码器按原始顺序给出的属性名和值。应保留全部键值对。

    返回值
        dict[str, object] 已确认属性名唯一的对象。

    使用示例
        import json
        from tianshu_runtime.wire import _pairs

        order = json.loads('{"amount":120,"currency":"CNY"}', object_pairs_hook=_pairs)
        assert order["amount"] == 120
    """
    result = {}
    for key, value in pairs:
        if key in result:
            raise InputError("duplicate JSON property")
        result[key] = value
    return result


def decode(raw):
    """解析控制头、模型契约或预测输入中的 UTF-8 JSON，并检查所有嵌套值。
    编码损坏、键重复、孤立的 Unicode 代理码、非有限数或结构超限时抛出 InputError。

    输入参数
        raw (bytes) 一份完整的 JSON 字节串，不含帧头。根节点深度为 0，最大深度 48，
            总计最多 200000 个值（含根节点）。字节上限由接收帧的调用方检查。

    返回值
        dict | list | str | int | float | bool | None JSON 对应的 Python 值，整数不经浮点转换。

    使用示例
        from tianshu_runtime.wire import decode

        data = decode(b'{"id":9007199254740993,"tags":[null]}')
        assert data["id"] == 9007199254740993
        assert data["tags"] == [None]
    """
    try:
        value = json.loads(raw.decode("utf-8"), object_pairs_hook=_pairs)
        pending = [(value, 0)]
        seen_items = 1
        while pending:
            item, depth = pending.pop()
            if depth > MAX_DEPTH:
                raise InputError("JSON nesting limit exceeded")
            if isinstance(item, (dict, list)):
                if isinstance(item, dict) and any(SURROGATE.search(key) for key in item):
                    raise InputError("invalid Unicode property name")
                seen_items += len(item)
                if seen_items > MAX_ITEMS:
                    raise InputError("JSON element limit exceeded")
                children = item.values() if isinstance(item, dict) else item
                pending.extend((child, depth + 1) for child in children)
            elif isinstance(item, str) and SURROGATE.search(item):
                raise InputError("invalid Unicode string")
            elif isinstance(item, float) and not math.isfinite(item):
                raise InputError("non-finite JSON number")
        return value
    except (UnicodeError, ValueError, RecursionError) as exc:
        if isinstance(exc, InputError):
            raise
        raise InputError("invalid JSON encoding") from exc


def encode(value, limit=MAX_CONTROL):
    """分块生成紧凑的 UTF-8 JSON。累计编码大小超限或数值非有限时抛出 ValueError，
    对象无法序列化时抛出 TypeError。调用方可分别限制控制消息和模型输出。

    输入参数
        value (JSON兼容值) 待发送的字典、列表、字符串、数值、布尔值或 None。
        limit (int) 编码后的最大字节数，默认 MAX_CONTROL，即 2 MiB。按字节计算中文字符占用。

    返回值
        bytes 可直接作为消息正文发送的 JSON 字节，不含长度前缀和控制头。

    使用示例
        from tianshu_runtime.wire import decode, encode

        data = encode({"decision": "通过"}, limit=64)
        assert len(data) <= 64
        assert decode(data)["decision"] == "通过"
    """
    encoder = json.JSONEncoder(ensure_ascii=False, allow_nan=False, separators=(",", ":"))
    buf = bytearray()
    for chunk in encoder.iterencode(value):
        if len(chunk) > limit - len(buf):
            raise ValueError("JSON size limit exceeded")
        buf.extend(chunk.encode("utf-8"))
        if len(buf) > limit:
            raise ValueError("JSON size limit exceeded")
    return bytes(buf)


def frame_header(header, size):
    """按网络字节序写入控制头和正文的长度，随后附上版本为 1 的 JSON 控制头。
    控制头最多 4096 字节。发送时将本函数的结果与正文依次写入同一条连接。

    输入参数
        header (dict) 传输层生成的字段，含 generation、op、task、attempt。保留字段 v 由协议提供。
        size (int) 已编码的正文字节数，传 len(body)，空正文传 0。取值必须适合无符号 32 位整数。

    返回值
        bytes 前 8 字节是两个长度，其后是编码后的控制头。结果不包含正文。

    使用示例
        from tianshu_runtime import wire

        body = wire.encode({"amount": 21})
        header = {"generation": "g1", "op": "infer", "task": "t1", "attempt": "1"}
        packet = wire.frame_header(header, len(body)) + body
        assert packet.endswith(body)
    """
    data = encode({"v": 1, **header}, MAX_HEADER)
    return PREFIX.pack(len(data), size) + data


def sizes(prefix, limit):
    """读取报文前验证帧中声明的长度，防止按无效长度读取数据。前缀长度不对会触发 struct.error，
    控制头为空、控制头过大或正文超出当前接收上限时抛出 ProtocolError。

    输入参数
        prefix (bytes) 恰好 PREFIX.size 个字节，按顺序存放控制头长度和正文长度。
        limit (int) 当前操作允许的最大正文字节数，不包含前缀和控制头。

    返回值
        tuple[int, int] 控制头和正文的字节数。接收端应按此顺序精确读取这两段数据。

    使用示例
        from tianshu_runtime.wire import PREFIX, sizes

        header_size, body_size = sizes(PREFIX.pack(12, 256), limit=1024)
        assert (header_size, body_size) == (12, 256)
    """
    header, body = PREFIX.unpack(prefix)
    if not 0 < header <= MAX_HEADER or body > limit:
        raise ProtocolError("IPC frame length exceeds limit")
    return header, body


def parse_header(data):
    """检查控制头的 JSON 格式和协议版本。解码错误抛出 InputError，根值不是对象或 v 不是整数 1 时
    抛出 ProtocolError。进程代次和任务身份由收发层继续核对。

    输入参数
        data (bytes) 根据前缀长度单独取出的控制头字节，不含前缀或业务正文。

    返回值
        dict 控制字段及整数版本号 v，保留发送方提供的其他字段。

    使用示例
        from tianshu_runtime import wire

        header = wire.frame_header({"op": "shutdown"}, 0)
        fields = wire.parse_header(header[wire.PREFIX.size:])
        assert fields == {"v": 1, "op": "shutdown"}
    """
    header = decode(data)
    if not isinstance(header, dict) or type(header.get("v")) is not int or header["v"] != 1:
        raise ProtocolError("unsupported IPC header")
    return header
