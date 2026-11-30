"""Verify a restored project using the same approval and regression endpoints as the console.

Run only against a dedicated local acceptance installation. Supply credentials in memory
through QA_CONSOLE_USER / QA_CONSOLE_PASSWORD. A fresh database needs --initialize.
"""
import argparse
import json
import os
from pathlib import Path
import re
from urllib.parse import urlsplit

import requests


class Console:
    def __init__(self, url):
        if urlsplit(url).hostname not in ("127.0.0.1", "::1", "localhost"):
            raise ValueError("验收脚本仅连接本机隔离引擎")
        self.url = url.rstrip("/") + "/api"
        self.session = requests.Session()
        self.session.trust_env = False

    def call(self, method, path, **kwargs):
        response = self.session.request(method, self.url + path, timeout=1800, **kwargs)
        result = response.json()
        if not result.get("success"):
            raise RuntimeError(f"{path}: {result.get('code')} {result.get('message')}")
        return result["data"]

    def upload(self, package, digest=None):
        action = "import" if digest else "preview"
        with package.open("rb") as file:
            return self.call("POST", "/rule/transfer/project-set/" + action,
                             files={"file": (package.name, file, "application/zip")},
                             data={"digest": digest} if digest else {})

    def check_api_cases(self, pboc_run_id=""):
        root = "/rule/datasource/api-config"
        records = self.call("GET", root + "/list", params={"projectCode": "HENGSHUCREDIT", "pageSize": 100})["records"]
        covered = set()
        total = 0
        for record in records:
            endpoint = root + "/" + str(record["id"])
            cases = self.call("GET", endpoint + "/test-cases")
            for case in cases:
                params = json.loads(case["paramsJson"])
                if pboc_run_id and record["apiCode"] == "HS_API_PBOC":
                    params["request_id"] += "-" + pboc_run_id
                data = self.call("POST", endpoint + "/invoke", json=params)
                for check in json.loads(case["expectedJson"]):
                    value = data
                    for part in check["path"]:
                        value = value[part]
                    if check["op"] == "eq":
                        assert value == check["value"], (record["apiCode"], case["code"], check["path"])
                    elif check["op"] == "reportPath":
                        assert re.fullmatch(r"/reports/[0-9a-f]{32}\.json", value), (record["apiCode"], case["code"])
                    else:
                        raise ValueError("未识别固定断言 " + check["op"])
                total += 1
            covered.add(record["apiCode"])
            print(record["apiCode"], len(cases), "API cases passed", flush=True)
        assert covered == {"HS_API_COURT", "HS_API_BLACK", "HS_API_OVERDUE", "HS_INCOME", "HS_CREDIT",
                           "HS_API_MULTI", "HS_API_FRAUD", "HS_API_PBOC"} and total == 48

    def approve(self, action_id, resource_type, target_id, digest=None):
        path = "/rule/governance/requests/" + str(action_id)
        item = self.call("GET", path)["request"]
        assert item["resourceType"] == resource_type and str(item["resourceId"]) == str(target_id)
        assert digest is None or digest == item["snapshotDigest"]
        if item["status"] == "EDITING":
            self.call("POST", path + "/submit", json={"comment": "隔离环境验收", "expectedSnapshotDigest": item["snapshotDigest"]})
            item = self.call("GET", path)["request"]
        if item["status"] == "PENDING":
            approved = self.call("POST", path + "/approve", json={"comment": "隔离环境验收"})
            assert approved["status"] == "APPROVED"
        else:
            assert item["status"] == "APPROVED"

    def restore(self, step):
        target, action = step["targetId"], step["actionId"]
        if step["type"] == "EXPERIMENT":
            self.approve(action, "EXPERIMENT", target, step["digest"])
            print(step["code"], "APPROVED", flush=True)
            return
        path = "/rule/definition/" + str(target)
        rev_path = path + "/revisions/" + str(action)
        rev = self.call("GET", rev_path)
        if rev["state"] == "PUBLISHED":
            print(step["code"], "already published", flush=True)
            return
        assert rev["contentDigest"] == step["digest"]
        if rev["state"] == "DRAFT":
            assert rev["lockVersion"] == step["lockVersion"]
            source = {"sourceType": "REVISION", "sourceId": str(action), "lockVersion": str(rev["lockVersion"])}
            for case in self.call("GET", path + "/api-scenarios"):
                if int(case["status"]) != 1:
                    continue
                result = self.call("POST", path + "/api-scenarios/execute-validated",
                                   json={"scenarioId": case["id"], "executionSource": source})
                val = result.get("validation") or {}
                execution = result.get("execution") or {}
                print(step["code"], case["scenarioName"], val.get("status"), flush=True)
                if not execution.get("success") or val.get("status") != "PASSED":
                    raise RuntimeError(f"{step['code']} / {case['scenarioName']}: {val.get('message')} {execution.get('errorMessage')}")
            gate = self.call("POST", path + "/api-scenarios/reports/check", json={"revisionId": action})
            if not gate["allowed"]:
                raise RuntimeError(f"{step['code']}: {gate.get('message')}")
            self.call("POST", rev_path + "/submit", json={"comment": "隔离环境验收", "expectedLockVersion": rev["lockVersion"],
                                                          "expectedContentDigest": rev["contentDigest"]})
            rev = self.call("GET", rev_path)
        if rev["state"] == "REVIEW":
            self.approve(rev["governanceRequestId"], "RULE", target)
            rev = self.call("GET", rev_path)
        if rev["state"] == "APPROVED":
            self.call("POST", rev_path + "/publish", json={"comment": "隔离环境验收"})
            rev = self.call("GET", rev_path)
        assert rev["state"] == "PUBLISHED"
        print(step["code"], "PUBLISHED", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", required=True)
    parser.add_argument("--package", type=Path, required=True)
    parser.add_argument("--initialize", action="store_true")
    parser.add_argument("--pboc-run-id", default="", help="共享供应商验收时，以本次独立进件号核对征信固定断言")
    args = parser.parse_args()
    console = Console(args.url)
    creds = {"username": os.environ["QA_CONSOLE_USER"], "password": os.environ["QA_CONSOLE_PASSWORD"]}
    config = console.call("GET", "/auth/console/config")
    if config["initializationRequired"]:
        if not args.initialize:
            raise RuntimeError("新安装须显式提供 --initialize 创建验收管理员")
        console.call("POST", "/auth/console/initialize", json={**creds, "displayName": "隔离验收"})
    console.call("POST", "/auth/console/login", json=creds)
    preview = console.upload(args.package)
    for project in preview["projects"]:
        print(project["code"], project["resources"], project["settings"], project["issues"], flush=True)
        assert project["code"] == "HENGSHUCREDIT" and project["installationBound"]
    if not preview["applied"]:
        assert preview["ready"]
        preview = console.upload(args.package, preview["digest"])
    assert preview["applied"] and preview["steps"]
    for step in preview["steps"]:
        console.restore(step)
    console.check_api_cases(args.pboc_run_id)


if __name__ == "__main__":
    main()
