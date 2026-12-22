"""Host collector. Docker is read through the installed CLI, never mounted inside an application."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import datetime as dt
import json
import os
from pathlib import Path
import re
import socket
import sqlite3
import subprocess
import time
import urllib.error

from normalize import digest, normalize, now
from setup_logs import api, load_config, streams, storage, LIMIT

FILES = {"elasticsearch": "/usr/share/elasticsearch/logs/gc.log*",
         "router": "/app/model_platform/logs/*.log*",
         "mysql": "/var/log/mysql/*.log* /var/log/mysql/*.err*",
         "kafka": "/opt/kafka/logs/*.log*",
         "redis": "/logs/*.log*",
         **dict.fromkeys(("fixtures", "models", "sources-prod", "sources-test"),
                         "/offline/logs/*.log* /app/model_platform/logs/*.log*")}
TIME = re.compile(r"^\[?(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:?\d\d))")
WINDOW = 7 * 86400
HEALTH_PATHS = {"/actuator/health", "/actuator/health/**",
                "/actuator/health/liveness", "/actuator/health/readiness"}


def successful_probe(doc):
    """只忽略明确成功的健康探测，保留业务请求、异常和失败的探测。"""
    return (doc["event_type"] in {"http_in", "proxy"}
            and doc.get("http_method") in {"GET", "HEAD"}
            and doc.get("url_path") in HEALTH_PATHS
            and 200 <= doc.get("status_code", 0) < 300
            and doc["level"] in {"INFO", "DEBUG", "TRACE"}
            and doc["outcome"].lower() == "success"
            and doc.get("request_success") is not False and not doc.get("error_type"))


def docker(*args, merge=False):
    # Do not include Docker output in errors: it can contain sensitive content.
    result = subprocess.run(["docker", *args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT if merge else subprocess.PIPE,
                            timeout=40, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    if result.returncode:
        raise RuntimeError("docker " + args[0] + " failed")
    return result.stdout


def discover(cfg):
    result = {}
    for project in cfg["projects"]:
        listing = docker("ps", "-a", "--no-trunc", "--filter", "label=com.docker.compose.project="+project,
                         "--format", '{{.ID}} {{.Label "com.docker.compose.service"}} {{.State}}')
        for row in listing.decode().splitlines():
            cid, service, state = row.split()
            service = cfg.get("aliases", {}).get(service, service)
            if service in cfg["services"] and state in {"running", "restarting", "exited", "dead"}:
                result[cid] = (service, state)
    return result


def console(cid, since):
    records = docker("logs", "--timestamps", "--since", since, cid, merge=True)
    counts = {}
    for line in records.split(b"\n"):
        if not line:
            continue
        stamp, _, text = line.partition(b" ")
        stamp = stamp.decode("ascii", "replace")
        if not TIME.fullmatch(stamp):
            raise ValueError("invalid Docker timestamp")
        index = counts.get(stamp, 0)
        counts[stamp] = index+1
        yield stamp, index, text.decode("utf8", "replace")


def file_list(cid, svc):
    script = ('for f in ' + FILES[svc] + '; do [ -f "$f" ] && [ ! -L "$f" ] && '
              'stat -c "%i %s %Y %n" "$f"; done; exit 0')
    listing = docker("exec", cid, "sh", "-c", script)
    for line in listing.decode().splitlines():
        inode, size, mtime, name = line.split(" ", 3)
        if (not name.endswith((".gz", ".zip")) and int(mtime) > time.time()-WINDOW
                and re.fullmatch(r"/[a-zA-Z0-9./_-]+", name) and ".." not in name):
            yield inode, int(size), name


class Collector:
    def __init__(self, cfg, db, es):
        self.cfg = cfg
        self.db = db
        self.es = es
        self.prefix = streams(cfg)
        self.node = socket.gethostname()
        db.executescript("""
            PRAGMA journal_mode=WAL;
            PRAGMA synchronous=FULL;
            CREATE TABLE IF NOT EXISTS cursor(name TEXT PRIMARY KEY, value TEXT);
            CREATE TABLE IF NOT EXISTS queue(id TEXT PRIMARY KEY, doc TEXT NOT NULL, failures INTEGER DEFAULT 0);
            CREATE TABLE IF NOT EXISTS rejected(id TEXT PRIMARY KEY, doc TEXT NOT NULL, status INTEGER);
            CREATE TABLE IF NOT EXISTS links(task TEXT PRIMARY KEY, request TEXT, expires INTEGER);
        """)

    def get(self, key, default=""):
        row = self.db.execute("SELECT value FROM cursor WHERE name=?", (key,)).fetchone()
        return row[0] if row else default

    def put(self, key, value):
        self.db.execute("INSERT OR REPLACE INTO cursor VALUES(?,?)", (key, str(value)))

    def enqueue(self, doc):
        origins = doc.get("request_id")
        if isinstance(origins, list):
            self.db.execute("INSERT OR REPLACE INTO links VALUES(?,?,?)",
                            ("request:"+origins[0], json.dumps(origins), int(time.time())+WINDOW))
        if doc.get("event_type") == "rule_result" and origins and doc.get("root_trace_id"):
            self.db.execute("INSERT OR IGNORE INTO links VALUES(?,?,?)",
                            ("root:"+doc["root_trace_id"], json.dumps(origins), int(time.time())+WINDOW))
        task = doc.get("task_id")
        if task and doc.get("request_id"):
            self.db.execute("INSERT OR REPLACE INTO links VALUES(?,?,?)",
                            (task, json.dumps(doc["request_id"]), int(time.time())+WINDOW))
        self.db.execute("INSERT OR IGNORE INTO queue(id,doc) VALUES(?,?)",
                        (doc["event_id"], json.dumps(doc, ensure_ascii=False, separators=(",", ":"))))

    def notice(self, service, node, stage, level="INFO", **fields):
        stamp = now()
        self.enqueue({"@timestamp": stamp, "event_id": digest(node+stage+stamp),
                      "schema_version": "1", "service_name": service, "environment": self.cfg["environment"],
                      "node_id": node, "level": level, "event_type": "monitor", "stage": stage,
                      "event_source": "collector", "outcome": "observed", **fields})
        if level != "INFO" or stage == "CAPACITY_RECOVERED":
            print(stamp, service, stage, fields, flush=True)

    def ingest(self, cid, svc, rows):
        last, offset = json.loads(self.get("time:"+cid, '["",-1]'))
        cursor = last, offset
        for stamp, index, text in rows:
            if (stamp, index) <= (last, offset):
                continue
            doc = normalize(svc, cid[:12], stamp, text, f"{cid}:{stamp}:{index}", self.cfg["environment"])
            if not successful_probe(doc):
                self.enqueue(doc)
            cursor = max(cursor, (stamp, index))
        self.put("time:"+cid, json.dumps(cursor))

    def files(self, cid, svc):
        for inode, size, name in file_list(cid, svc):
            key = f"file:{cid}:{inode}"
            offset = int(self.get(key, "0"))
            if size < offset:
                self.notice(svc, cid[:12], "FILE_TRUNCATED", "WARN")
                offset = 0
            if offset == size:
                continue
            # Limit one file read to 1 MiB. Commit the offset with its sanitized events.
            raw = docker("exec", cid, "sh", "-c",
                         'test "$(stat -c %i "$1")" = "$2" || exit 2; tail -c +"$3" "$1" | head -c 1048576',
                         "read-log", name, inode, str(offset+1))
            for entry in raw.splitlines(keepends=True):
                if not entry.endswith(b"\n") and len(entry) < 1048576:
                    break
                text = entry.decode("utf8", "replace")
                stamp = TIME.match(text)
                at = stamp[1] if stamp else now()
                if re.search(r"[+-]\d{4}$", at):
                    at = at[:-2]+":"+at[-2:]
                doc = normalize(svc, cid[:12], at, text, f"{key}:{offset}:{digest(text)}", self.cfg["environment"], "file")
                doc["log_file"] = Path(name).name
                self.enqueue(doc)
                offset += len(entry)
            self.put(key, offset)

    def scan(self, pool, check):
        sources = discover(self.cfg)
        jobs = {}
        live = set()
        for cid, (svc, state) in sources.items():
            if state == "running":
                live.add(svc)
            if state in {"exited","dead"} and self.get("state:"+cid) == state:
                continue
            last, _ = json.loads(self.get("time:"+cid, '["",-1]'))
            # Docker --since is inclusive. Re-read the boundary second for equal timestamps.
            since = last[:19]+"Z" if last else "168h"
            jobs[cid] = pool.submit(lambda c, t: list(console(c, t)), cid, since)
        for cid, job in jobs.items():
            svc, state = sources[cid]
            try:
                with self.db:
                    self.ingest(cid, svc, job.result())
                    changed = self.get("state:"+cid) != state
                    if state != "running" and (check or changed):
                        self.notice(svc, cid[:12], state.upper(), "WARN")
                    if changed:
                        self.put("state:"+cid, state)
                if state=="running" and svc in FILES:
                    with self.db:
                        self.files(cid, svc)
            except (RuntimeError, ValueError, subprocess.SubprocessError, OSError) as exc:
                with self.db:
                    self.notice(svc, cid[:12], "COLLECTION_FAILED", "ERROR", reason=type(exc).__name__)
        if check:
            with self.db:
                for svc in set(self.cfg["services"])-live:
                    self.notice(svc, self.node, "SERVICE_MISSING", "ERROR")
                self.db.execute("DELETE FROM links WHERE expires<?", (int(time.time()),))
                pending = self.db.execute("SELECT COUNT(*) FROM queue").fetchone()[0]
                rejected = self.db.execute("SELECT COUNT(*) FROM rejected").fetchone()[0]
                alert = rejected > 0 or pending >= 25000
                if alert != (self.get("delivery_alert") == "1"):
                    self.notice("collector", self.node, "DELIVERY_ALERT" if alert else "DELIVERY_RECOVERED",
                                "WARN" if alert else "INFO", queue_depth=pending, records=rejected)
                    self.put("delivery_alert", int(alert))

    def capacity(self):
        sizes = storage(self.es, self.prefix)
        with self.db:
            for svc in set(self.cfg["services"]) | {"collector"}:
                if svc not in sizes:
                    self.notice("collector", self.node, "STREAM_MISSING", "ERROR", reason=svc)
                    continue
                size = sizes[svc]
                active = self.get("alert:"+svc) == "1"
                if size >= LIMIT and not active:
                    self.notice(svc, self.node, "CAPACITY_EXCEEDED", "WARN", store_bytes=size, threshold_bytes=LIMIT)
                    self.put("alert:"+svc, 1)
                elif active and size < LIMIT*0.9:
                    self.notice(svc, self.node, "CAPACITY_RECOVERED", store_bytes=size, threshold_bytes=LIMIT)
                    self.put("alert:"+svc, 0)

    def send(self):
        batch = self.db.execute("SELECT id, doc FROM queue ORDER BY failures, rowid LIMIT 500").fetchall()
        if not batch:
            return False
        lines = []
        for key, raw in batch:
            doc = json.loads(raw)
            # Python 生命周期和 SDK 批次回执异步到达。只按不可变标识关联。
            lookup = None
            request = doc.get("request_id")
            if isinstance(request, str):
                lookup = "request:"+request
            if doc.get("event_type") == "python_lifecycle" and doc.get("task_id"):
                lookup = doc["task_id"]
            if doc.get("event_type") == "sdk_receipt" and doc.get("root_trace_id"):
                lookup = "root:"+doc["root_trace_id"]
            if lookup:
                link = self.db.execute("SELECT request FROM links WHERE task=?", (lookup,)).fetchone()
                if link:
                    ids = json.loads(link[0])
                    ids = ids if isinstance(ids, list) else [ids]
                    if request and isinstance(request, str) and request not in ids:
                        ids.insert(0, request)
                    doc["request_id"] = ids if len(ids)>1 else ids[0]
                    raw = json.dumps(doc, ensure_ascii=False)
            lines.extend([json.dumps({"create": {"_index": self.prefix+doc["service_name"], "_id": key}}), raw])
        result = self.es("POST", "_bulk", ("\n".join(lines)+"\n").encode())
        if len(result["items"]) != len(batch):
            raise ValueError("Invalid bulk acknowledgement")
        retry = False
        with self.db:
            for (key, raw), item in zip(batch, result["items"]):
                ack = item["create"]
                status = ack["status"]
                if ack.get("_id") != key:
                    raise ValueError("Mismatched event acknowledgement")
                if status in (400, 413):
                    self.db.execute("INSERT OR REPLACE INTO rejected VALUES(?,?,?)", (key, raw, status))
                    self.notice("collector", self.node, "MAPPING_REJECTED", "ERROR", reason=str(status))
                elif not (status == 201 or (status == 409 and
                          ack.get("error", {}).get("type") == "version_conflict_engine_exception")):
                    self.db.execute("UPDATE queue SET failures=failures+1 WHERE id=?", (key,))
                    retry = True
                    continue
                self.db.execute("DELETE FROM queue WHERE id=?", (key,))
        if retry:
            raise RuntimeError("Unconfirmed events")
        return True


def run(config, once):
    cfg = load_config(config)
    root = config.resolve().parent
    es = api(cfg["es_url"], "ApiKey " + (root/"collector.key").read_text(encoding="ascii").strip())
    db = sqlite3.connect(root/"delivery.db")
    collector = Collector(cfg, db, es)
    check_at = retry_at = 0
    delay = 1
    with ThreadPoolExecutor(max_workers=5) as pool:
        while True:
            check = time.monotonic() >= check_at
            try:
                collector.scan(pool, check)
            except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as exc:
                if once:
                    raise
                print(now(), "scan error", type(exc).__name__, flush=True)
            if time.monotonic() >= retry_at:
                try:
                    if check:
                        collector.capacity()
                    for _ in range(50):
                        if not collector.send():
                            break
                    delay = 1
                except (OSError, RuntimeError, ValueError, KeyError) as exc:
                    if once:
                        raise
                    print(now(), "delivery error", type(exc).__name__, getattr(exc,"code",None), flush=True)
                    retry_at = time.monotonic()+delay
                    delay = min(60, delay*2)
            if once:
                while collector.send():
                    pass
                return
            if check:
                check_at = time.monotonic()+60
            time.sleep(3)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("config", type=Path)
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args()
    run(args.config, args.once)
