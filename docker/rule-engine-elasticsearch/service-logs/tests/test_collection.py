"""Run with python -B -m unittest discover -s docker/rule-engine-elasticsearch/service-logs/tests."""
import json
import sqlite3
import sys
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from collector import Collector
from normalize import normalize, FIELDS
from setup_logs import HERE, LIMIT, POLICY, storage


class CollectionTests(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(":memory:")
        self.addCleanup(self.db.close)
        self.es = Mock()
        cfg = {"services":["server"], "prefix":"test", "environment":"unit"}
        self.collector = Collector(cfg, self.db, self.es)
        self.stamp = "2026-12-21T08:00:00.123456789Z"

    def count(self, table="queue"):
        return self.db.execute("SELECT COUNT(*) FROM "+table).fetchone()[0]

    @patch("collector.console", return_value=[])
    @patch("collector.discover")
    def test_regular_scans_are_silent_but_keep_failure_notices(self, discover, _console):
        discover.return_value = {"node": ("server", "running")}
        with ThreadPoolExecutor(max_workers=1) as pool:
            for check in (True, False, True):
                self.collector.scan(pool, check)
            self.assertEqual("running", self.collector.get("state:node"))
            self.assertEqual(0, self.count())
            self.db.execute("INSERT INTO rejected VALUES('bad','{}',400)")
            self.collector.scan(pool, True)
            discover.return_value = {"node": ("server", "exited")}
            self.collector.scan(pool, True)
        events = [json.loads(row[0]) for row in self.db.execute("SELECT doc FROM queue")]
        self.assertEqual(["DELIVERY_ALERT", "EXITED", "SERVICE_MISSING"], [e["stage"] for e in events])
        self.assertEqual(1, events[0]["records"])
        self.assertEqual("WARN", events[0]["level"])

    @patch("collector.console", return_value=[])
    @patch("collector.discover", return_value={"node": ("server", "running")})
    def test_delivery_backlog_alert_and_recovery_are_not_periodic(self, _discover, _console):
        self.db.executemany("INSERT INTO queue(id,doc) VALUES(?, '{}')", ((i,) for i in range(25000)))
        with ThreadPoolExecutor(max_workers=1) as pool:
            self.collector.scan(pool, True)
            self.collector.scan(pool, True)
            self.db.execute("DELETE FROM queue WHERE doc='{}'")
            self.collector.scan(pool, True)
            self.collector.scan(pool, True)
        events = [json.loads(row[0]) for row in self.db.execute("SELECT doc FROM queue ORDER BY rowid")]
        self.assertEqual(["DELIVERY_ALERT", "DELIVERY_RECOVERED"], [e["stage"] for e in events])
        self.assertEqual(25000, events[0]["queue_depth"])

    def test_successful_probes_advance_cursor_without_queuing_or_hiding_failures(self):
        base = {"event_type": "http_in", "http_method": "GET", "status_code": 200,
                "url_path": "/actuator/health/**"}
        keep = [{"status_code": 503}, {"status_code": 401}, {"request_success": False},
                {"level": "WARN"}, {"event_type": "order", "stage": "RUNNING"},
                {"url_path": "/api/rule/model/health"}, {"http_method": "POST"}, {"url_path": "/"}]
        skip = [{}, {"http_method": "HEAD", "url_path": "/actuator/health/liveness"},
                {"url_path": "/actuator/health/readiness"}]
        rows = [(self.stamp, i, "TIANSHU_EVENT "+json.dumps(dict(base, **values)))
                for i, values in enumerate(keep + skip)]
        self.collector.ingest("node", "server", rows)
        self.collector.ingest("node", "server", rows)
        self.assertEqual([self.stamp, len(rows)-1], json.loads(self.collector.get("time:node")))
        events = [json.loads(row[0]) for row in self.db.execute("SELECT doc FROM queue ORDER BY rowid")]
        self.assertEqual(len(keep), len(events))
        for event, expected in zip(events, keep):
            self.assertEqual(expected, {key: event[key] for key in expected})
        proxy = dict(base, event_type="proxy", seconds=0.1, url_path="/actuator/health")
        self.collector.ingest("gateway", "web", [(self.stamp, 0, "TIANSHU_EVENT "+json.dumps(proxy))])
        self.assertEqual(len(keep), self.count())

    def test_template_and_source_redaction(self):
        self.assertEqual(set(FIELDS), set(json.loads((HERE/"fields.json").read_text(encoding="utf8"))))
        self.assertEqual("7d", POLICY["policy"]["phases"]["delete"]["min_age"])
        sample = {"event_type":"http_out", "headers":{"Authorization":"SECRET"}, "message_template":"SECRET",
                  "request_id":"SECRET", "service_name":"forged", "request_body":"SECRET",
                  "destination":{"url_path":"/credit?key=SECRET", "destination_host":"supplier"}}
        doc = normalize("server", "node", self.stamp, "TIANSHU_EVENT "+json.dumps(sample), "id", "unit")
        self.assertEqual("server", doc["service_name"])
        self.assertEqual("supplier", doc["destination_host"])
        self.assertEqual("/{other}",doc["url_path"])
        self.assertNotIn("SECRET", json.dumps(doc))
        error = normalize("mysql","db",self.stamp,"[ERROR] connection refused pwd=SECRET", "id", "unit")
        self.assertNotIn("SECRET",json.dumps(error))
        self.assertEqual("CONNECTION_REFUSED", error["error_type"])

    def test_equal_timestamp_and_transactional_cursor(self):
        rows = [(self.stamp, i, "INFO same") for i in range(3)]
        with self.db:
            self.collector.ingest("node","server",rows[:2])
        with self.assertRaises(RuntimeError):
            with self.db:
                self.collector.ingest("node","server",rows)
                raise RuntimeError()
        self.assertEqual(2, self.count())
        self.collector.ingest("node","server",rows)
        self.collector.ingest("node","server",rows)
        self.assertEqual(3,self.count())

    def test_bulk_acknowledges_only_the_right_items(self):
        with self.db:
            self.collector.ingest("node","server",[(self.stamp,i,"INFO") for i in range(4)])
        ids = [row[0] for row in self.db.execute("SELECT id FROM queue ORDER BY rowid")]
        self.es.return_value = {"items":[{"create":{"_id":"wrong","status":201}}]*4}
        with self.assertRaises(ValueError):
            self.collector.send()
        self.assertEqual(4,self.count())
        self.es.return_value = {"items":[{"create":{"_id":key,"status":status,
            "error":{"type":"version_conflict_engine_exception" if status==409 else "test"}}}
            for key,status in zip(ids,[201,409,400,429])]}
        with self.assertRaises(RuntimeError):
            self.collector.send()
        self.assertEqual(1,self.count("rejected"))
        self.assertIn((ids[3],1),self.db.execute("SELECT id, failures FROM queue").fetchall())
        self.assertEqual(2,self.count())  # the retry and the rejection alert

    def test_size_alert_is_per_service_and_never_deletes(self):
        def reply(method, path):
            self.assertEqual("GET", method)
            if path.startswith("_data_stream/"):
                return {"data_streams":[{"name":"test-service-v1-server",
                    "indices":[{"index_name":"a"},{"index_name":"b"}]},
                    {"name":"test-service-v1-collector","indices":[{"index_name":"c"}]}]}
            return {"_shards":{"failed":0},"indices":{
                key:{"primaries":{"store":{"size_in_bytes":n}},"total":{"store":{"size_in_bytes":n*2}}}
                for key,n in [("a",LIMIT//2),("b",LIMIT//2),("c",LIMIT-1)]}}
        self.es.side_effect = reply
        self.assertEqual(LIMIT,storage(self.es,"test-service-v1-")["server"])
        self.collector.capacity()
        self.collector.capacity()
        self.assertEqual(1,self.count())
        event = json.loads(self.db.execute("SELECT doc FROM queue").fetchone()[0])
        self.assertEqual(("server","CAPACITY_EXCEEDED"),(event["service_name"],event["stage"]))

    def test_resume_link_includes_supplier_and_gateway(self):
        previous, current = "a"*32, "b"*32
        for i,service in enumerate(["web","server","hengshu-supplier"]):
            event = {"event_type":"order","request_id":current}
            if service=="server":
                event["origin_request_id"] = previous
            self.collector.ingest(str(i),service,[(self.stamp,0,"TIANSHU_EVENT "+json.dumps(event))])
        def bulk(method,path,body):
            rows = [json.loads(line) for line in body.splitlines()]
            for item in rows[1::2]:
                self.assertEqual([current,previous],item["request_id"])
            return {"items":[{"create":{"_id":line["create"]["_id"],"status":201}} for line in rows[::2]]}
        self.es.side_effect = bulk
        self.collector.send()
        self.assertEqual(0,self.count())
