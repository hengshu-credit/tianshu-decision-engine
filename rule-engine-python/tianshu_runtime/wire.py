"""Length-delimited control headers and independent JSON payloads for private pipes."""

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
    pass


class ProtocolError(ValueError):
    pass


def _pairs(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise InputError("duplicate JSON property")
        result[key] = value
    return result


def decode(raw):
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
    data = encode({"v": 1, **header}, MAX_HEADER)
    return PREFIX.pack(len(data), size) + data


def sizes(prefix, limit):
    header, body = PREFIX.unpack(prefix)
    if not 0 < header <= MAX_HEADER or body > limit:
        raise ProtocolError("IPC frame length exceeds limit")
    return header, body


def parse_header(data):
    header = decode(data)
    if not isinstance(header, dict) or type(header.get("v")) is not int or header["v"] != 1:
        raise ProtocolError("unsupported IPC header")
    return header
