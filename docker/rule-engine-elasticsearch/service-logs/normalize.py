"""One field contract for application events and unstructured infrastructure logs."""
import datetime as dt
import hashlib
import json
import re

from setup_logs import TEMPLATE

FIELDS = TEMPLATE["template"]["mappings"]["properties"]
ID = re.compile("[a-f0-9]{32}")
CODE = re.compile(r"[A-Za-z0-9_.$:@-]{1,160}")
LEVEL = re.compile(r"\b(TRACE|DEBUG|INFO|WARNING|WARN|ERROR|FATAL|PANIC|SEVERE|CRITICAL)\b", re.I)
EXCEPTION = re.compile(r"\b([A-Za-z0-9_.$]+(?:Exception|Error))\b")
FRAME = re.compile(r"\s*at ([a-zA-Z0-9_.$<>]+\([A-Za-z0-9_.: -]+\))")
PATH = re.compile(r"(?:/[a-zA-Z_.*-]+|/v[0-9]{1,3}|/\{[a-zA-Z_][\w-]{0,50}\})+|/")
EVENT = "TIANSHU_EVENT "
# 来源和实例身份只能来自宿主。Java 端不展开消息参数，外部组件原文不透传。
CONTROLLED = {"server", "web", "sdk", "runtime-sdk", "sftp", "python-runtime", "hengshu-supplier", "example-supplier"}
RESERVED = {"service_name", "environment", "node_id", "event_id", "schema_version", "message_template",
            "signature", "log_file", "store_bytes", "threshold_bytes", "queue_depth", "event_source"}
CATEGORIES = [
    ("OUT_OF_MEMORY", r"outofmemory|out of memory|oom.kill"),
    ("TIMEOUT", r"timed? ?out|deadline.exceeded"),
    ("CONNECTION_REFUSED", r"connection refused|connectexception"),
    ("CONNECTION_RESET", r"connection reset|broken pipe"),
    ("PERMISSION_DENIED", r"permission denied|access denied|unauthorized"),
    ("NO_SPACE", r"no space left|disk watermark"),
    ("UNAVAILABLE", r"unavailable|no live upstreams"),
    ("SHUTDOWN", r"shut.?down|stopping|terminated"),
    ("STARTUP", r"startup|started|ready (for|to)|listening"),
    ("GC", r"\bGC\(\d+\)"),
]


def now():
    return dt.datetime.now(dt.timezone.utc).isoformat()


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def classify(text):
    """保留可搜索的错误类别、异常类、栈位置及分组指纹，丢弃自由文本和未知字段。"""
    level = LEVEL.search(text[:256])
    exc = EXCEPTION.search(text[:1024])
    frame = FRAME.match(text)
    fields = {"event_type": "process", "level": level[1].upper() if level else "INFO",
              "signature": digest(re.sub(r"\d+|[a-f0-9]{16,}", "#", text[:2000]))[:24]}
    if exc:
        fields.update(exception_type=exc[1][:160], level="ERROR")
    if frame:
        fields.update(stack_frame=frame[1][:256], event_type="exception_frame")
    logger = re.search(r"\]\s+([\w.$]{3,160})\s+: ", text[:512])
    if logger:
        fields["logger"] = logger[1]
    if "GC(" in text:
        pause = re.search(r"\b(Pause (?:Young|Full|Remark|Cleanup))\b.*?([0-9]+(?:\.[0-9]+)?)ms$", text.rstrip())
        if pause:
            fields.update(operation=pause[1].replace(" ", "_"), elapsed_ms=round(float(pause[2])))
    for name, rule in CATEGORIES:
        if re.search(rule, text[:2048], re.I):
            fields["stage" if name in {"GC", "STARTUP", "SHUTDOWN"} else "error_type"] = name
            if "error_type" in fields and not level:
                fields["level"] = "ERROR"
            break
    if text.startswith("{"):
        try:
            entry = json.loads(text)
            for field, key in (("log.level", "level"), ("log.logger", "logger"), ("error.type", "exception_type")):
                value = entry.get(field)
                if isinstance(value, str) and CODE.fullmatch(value):
                    fields[key] = value
        except (AttributeError, ValueError, RecursionError):
            pass
    return fields


def clean(event):
    result = {}
    for key, value in event.items():
        if key in RESERVED or key not in FIELDS or value is None:
            continue
        kind = FIELDS[key]["type"]
        if kind in ("integer", "long"):
            if type(value) is int and 0 <= value < (2**31 if kind == "integer" else 2**63):
                result[key] = value
        elif kind == "boolean" and type(value) is bool:
            result[key] = value
        elif isinstance(value, str):
            if key == "url_path":
                result[key] = value if len(value) <= 1024 and PATH.fullmatch(value) else "/{other}"
            elif key in {"request_id", "origin_request_id", "span_id", "parent_span_id"}:
                if ID.fullmatch(value):
                    result[key] = value
            elif key == "stack_frame":
                if re.fullmatch(r"[A-Za-z0-9_.$<>: -]{1,4096}", value):
                    result[key] = value
            elif key == "upstream_addr":
                if re.fullmatch(r"[\da-fA-F.:\[\] ,_-]{1,200}", value):
                    result[key] = value
            elif kind == "keyword" and CODE.fullmatch(value):
                result[key] = value
    return result


def normalize(service, node, stamp, text, identity, environment, source="docker"):
    extra = {}
    if service in CONTROLLED and text.startswith(EVENT):
        try:
            event = json.loads(text[len(EVENT):])
            if not isinstance(event, dict):
                raise ValueError()
            if event.get("event_type") == "python_lifecycle" and service == "server":
                life = event["lifecycle"]
                service, node = "python-runtime", life["node_id"]
                identity = "python:" + node + ":" + life["event_id"]
                stamp = life["created_at"]
                event = {**life, "event_type": "python_lifecycle"}
            dest = event.get("destination")
            if isinstance(dest, dict):
                for key in ("protocol", "destination_host", "destination_port", "url_path"):
                    event[key] = dest.get(key)
            extra = clean(event)
            if not extra.get("event_type"):
                raise ValueError()
            if extra["event_type"] == "proxy":
                seconds = float(event["seconds"])
                extra["elapsed_ms"] = round(seconds * 1000)
                upstream = event.get("upstream_seconds", "-")
                if re.fullmatch(r"[0-9]{1,10}(\.[0-9]{1,6})?", upstream):
                    extra["upstream_ms"] = float(upstream) * 1000
            if event.get("origin_request_id") and extra.get("request_id") and extra.get("origin_request_id") != extra["request_id"]:
                if "origin_request_id" in extra:
                    extra["request_id"] = [extra["request_id"], extra["origin_request_id"]]
        except (ValueError, KeyError, TypeError, OverflowError, RecursionError):
            extra = {"event_type": "parse_error", "level": "WARN"}
    else:
        extra = classify(text)
    status = extra.get("status_code", 0)
    level = extra.get("level", "INFO").upper()
    if level in {"FATAL", "PANIC", "CRITICAL", "SEVERE"} or status >= 500 or extra.get("success") is False:
        level = "ERROR"
    elif level == "WARNING" or (status >= 400 and level != "ERROR"):
        level = "WARN"
    outcome = extra.get("outcome", "").upper()
    if outcome in {"FAILED", "FAILURE", "ERROR", "TIMEOUT", "MODEL_ERROR", "UNKNOWN_OUTCOME"}:
        level = "ERROR"
    if level not in {"DEBUG","TRACE","INFO","WARN","ERROR"}:
        level = "INFO"
    extra.setdefault("outcome", "failure" if level == "ERROR" or status >= 400 else
                     "success" if 200 <= status < 400 or extra.get("success") else "observed")
    extra.update({"@timestamp": stamp, "event_id": digest(identity), "schema_version": "1",
                  "node_id": node, "environment": environment, "service_name": service,
                  "level": level, "event_source": source})
    return extra
