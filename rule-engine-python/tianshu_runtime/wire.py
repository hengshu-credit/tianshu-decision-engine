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
    """JSON 解码或契约校验发现内容无效时抛出的异常。Worker 在输入阶段捕获后返回 INVALID_INPUT，避免执行模型。"""
    pass


class ProtocolError(ValueError):
    """通信帧的长度、版本或任务身份不符合约定时抛出，主管据此停止使用当前进程的通道。"""
    pass


def _pairs(pairs):
    """由 JSON 解码器逐个对象传入键值对序列 pairs，返回字典。重复键会抛出 InputError，避免后值悄悄覆盖前值。"""
    result = {}
    for key, value in pairs:
        if key in result:
            raise InputError("duplicate JSON property")
        result[key] = value
    return result


def decode(raw):
    """将 raw 中的 UTF-8 JSON 字节还原为 Python 值，遍历检查嵌套深度、元素数、Unicode 和数字合法性。
    供控制头、契约与预测载荷共用。编码无效、属性重复或内容超限时抛出 InputError。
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
    """将 value 分块编码成紧凑的 UTF-8 JSON 字节串，limit 为字节上限，默认采用控制消息额度。
    调用方可传入独立的输出上限，超过上限或含非有限数字时拒绝编码。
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
    """发送前将控制字段 header 与协议版本编码，按网络字节序写入头部长度及正文长度 size。
    返回前缀和控制头组成的字节串，调用方另行写入正文。
    """
    data = encode({"v": 1, **header}, MAX_HEADER)
    return PREFIX.pack(len(data), size) + data


def sizes(prefix, limit):
    """在分配或读取正文前，从固定长度 prefix 解出控制头及正文的字节数。返回这两个长度，头部无效或正文超过 limit 字节时抛出 ProtocolError。"""
    header, body = PREFIX.unpack(prefix)
    if not 0 < header <= MAX_HEADER or body > limit:
        raise ProtocolError("IPC frame length exceeds limit")
    return header, body


def parse_header(data):
    """将控制头字节 data 解码为字典并核对整数版本号。返回支持的头部，格式或协议版本不匹配时拒绝继续读取。"""
    header = decode(data)
    if not isinstance(header, dict) or type(header.get("v")) is not int or header["v"] != 1:
        raise ProtocolError("unsupported IPC header")
    return header
