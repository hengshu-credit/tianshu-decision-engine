"""Install only TianShu service streams. Run once with temporary admin credentials."""
import argparse
import base64
import json
import os
import re
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

HERE = Path(__file__).resolve().parent
TEMPLATE = json.loads((HERE / "template.json").read_text(encoding="utf-8"))
POLICY = json.loads((HERE / "policy.json").read_text(encoding="utf-8"))
LIMIT = 50_000_000


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


def api(url, auth):
    parsed = urllib.parse.urlsplit(url)
    if parsed.username or parsed.password or parsed.query or parsed.fragment or not parsed.hostname:
        raise ValueError("Invalid endpoint")
    if parsed.scheme != "https" and not (parsed.scheme == "http" and parsed.hostname in ("127.0.0.1", "localhost", "::1")):
        raise ValueError("Use HTTPS outside the loopback interface")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def send(method, path, data=None, optional=False):
        bulk = isinstance(data, bytes)
        body = data if bulk or data is None else json.dumps(data).encode()
        req = urllib.request.Request(url.rstrip("/") + "/" + path, data=body, method=method, headers={
            "Content-Type": "application/x-ndjson" if bulk else "application/json",
            "Authorization": auth, "kbn-xsrf": "tianshu"})
        try:
            with opener.open(req, timeout=20) as resp:
                return json.loads(resp.read() or b"{}")
        except urllib.error.HTTPError as exc:
            if optional and exc.code == 404:
                return None
            raise
    return send


def load_config(path):
    cfg = json.loads(Path(path).read_text(encoding="utf-8-sig"))
    for item in [cfg["prefix"], cfg["environment"], *cfg["projects"], *cfg["services"], *cfg.get("aliases", {}).values()]:
        if not re.fullmatch("[a-z0-9][a-z0-9_-]{0,79}", item):
            raise ValueError("Invalid deployment identifier")
    if not cfg["projects"] or not cfg["services"]:
        raise ValueError("Declare the Compose deployments and expected services")
    return cfg


def streams(cfg):
    return cfg["prefix"] + "-service-v1-"


def storage(es, prefix):
    data = es("GET", "_data_stream/" + prefix + "*")["data_streams"]
    stats = es("GET", prefix + "*/_stats/store?filter_path=_shards,indices.*.primaries.store.size_in_bytes")
    if stats["_shards"]["failed"] or not data:
        raise RuntimeError("Incomplete service log statistics")
    return {s["name"][len(prefix):]: sum(stats["indices"][i["index_name"]]["primaries"]["store"]["size_in_bytes"]
                                       for i in s["indices"]) for s in data}


def install(cfg, es, kb):
    prefix = streams(cfg)
    pattern = prefix + "*"
    name = prefix.rstrip("-")
    policy = name + "-keep7d"
    template = json.loads(json.dumps(TEMPLATE))
    template["index_patterns"] = [pattern]
    template["template"]["settings"]["index.lifecycle.name"] = policy
    if es("GET", "_ilm/status")["operation_mode"] != "RUNNING":
        raise RuntimeError("ILM is not running")
    existing = es("GET", "_ilm/policy/" + policy, optional=True)
    if existing:
        phases = existing[policy]["policy"]["phases"]
        # ES expands these two defaults on read, including on 8.x.
        if phases.get("hot", {}).get("min_age") == "0ms":
            phases["hot"].pop("min_age")
        action = phases.get("delete", {}).get("actions", {}).get("delete", {})
        if action.get("delete_searchable_snapshot") is True:
            action.pop("delete_searchable_snapshot")
        if phases != POLICY["policy"]["phases"]:
            raise RuntimeError("Refusing to overwrite a different lifecycle policy")
    if not existing:
        es("PUT", "_ilm/policy/" + policy, POLICY)
    template["_meta"] = {"managed_by": "tianshu-service-logs"}
    old = es("GET", "_index_template/" + name, optional=True)
    if old and old["index_templates"][0]["index_template"].get("_meta") != template["_meta"]:
        raise RuntimeError("Unmanaged template conflict")
    es("PUT", "_index_template/" + name, template)
    for service in sorted(set(cfg["services"]) | {"collector"}):
        stream = prefix + service
        if not es("GET", "_data_stream/" + stream, optional=True):
            es("PUT", "_data_stream/" + stream)
        else:
            es("PUT", stream + "/_mapping", template["template"]["mappings"])
    managed = es("GET", pattern + "/_ilm/explain")["indices"]
    if not managed or any(not i.get("managed") or i.get("policy") != policy for i in managed.values()):
        raise RuntimeError("Check stream lifecycle assignments")
    role = cfg["prefix"] + "_service_reader"
    reader = {"indices": [{"names": [pattern], "privileges": ["read", "view_index_metadata"]}],
              "applications": [{"application": "kibana-.kibana", "resources": ["space:default"],
                                "privileges": ["feature_discover.read"]}],
              "metadata": template["_meta"]}
    old = es("GET", "_security/role/" + role, optional=True)
    if old and old[role].get("metadata") != reader["metadata"]:
        raise RuntimeError("Unmanaged reader conflict")
    es("PUT", "_security/role/" + role, reader)
    path = "api/data_views/data_view"
    view = kb("GET", path + "/" + name, optional=True)
    if not view:
        kb("POST", path, {"data_view": {"id": name, "title": pattern, "name": "天枢 · 组件与调用链",
                                         "timeFieldName": "@timestamp"}})
    elif view["data_view"]["title"] != pattern:
        raise RuntimeError("Unmanaged Kibana view conflict")
    hints = json.loads((HERE / "fields.json").read_text(encoding="utf-8"))
    kb("POST", path + "/" + name + "/fields", {"fields": {
        key: {"customDescription": label} for key, label in hints.items()}})
    print("Installed", name, "reader", role)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("config")
    parser.add_argument("--issue-key", action="store_true")
    args = parser.parse_args()
    cfg = load_config(args.config)
    auth = "Basic " + base64.b64encode((os.getenv("ES_ADMIN_USER", "elastic") + ":" +
                                        os.environ["ES_ADMIN_PASSWORD"]).encode()).decode()
    es = api(cfg["es_url"], auth)
    install(cfg, es, api(cfg["kibana_url"], auth))
    if args.issue_key:
        key = Path(args.config).resolve().parent / "collector.key"
        with os.fdopen(os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
            result = es("POST", "_security/api_key", {"name": streams(cfg) + "collector",
                "role_descriptors": {"logs": {"indices": [{"names": [streams(cfg)+"*"],
                    "privileges": ["monitor", "view_index_metadata", "create_doc"]}]}}})
            out.write(result["encoded"])


if __name__ == "__main__":
    main()
