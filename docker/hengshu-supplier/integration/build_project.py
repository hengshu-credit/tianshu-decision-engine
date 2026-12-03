"""Upgrade the identified five-parameter production demo export and emit secret-free import packages."""

import argparse
from copy import deepcopy
import json
from pathlib import Path
import re
import zipfile

from project_archive import Project, digest, encode, pack, save
from credit_flows import compact_credit_flows, update_pricing_layout

BASE_SHA = "116ec62597935fb080fea3d28e61191a60b0a81dd0450e21e04d3f876e0192c1"
HTTP = "http://hengshu-supplier:28084"
MODEL = "PBOC_DEMO_V1"
MATERIALS = {
    "live_photo_url": (80, "活体照片 URL", HTTP + "/fixtures/live.jpg"),
    "id_photo_url": (81, "证件照片 URL", HTTP + "/fixtures/id.jpg"),
    "authorization_path": (82, "征信授权书 SFTP 相对路径", "samples/authorization.pdf"),
    "guarantee_path": (83, "担保合同 SFTP 相对路径", "samples/guarantee.pdf"),
}
SCORES = {"PASS": 700, "FREE": 700, "EDGE": 460, "REJECT": 460, "NULL": None, "LATE": 665}
FRAUD_SCRIPT = r'''tenant = mapGet(vars, "tenant");
requestId = mapGet(body, "request_id");
ts = toStringValue(apiTimestampMillis());
nonce = apiUuid32();
ciphertext = apiRsaEncryptBase64(toJson(body), mapGet(vars, "encryptKey"));
source = "POST\n/data/fraud\n" + tenant + "\n" + requestId + "\n" + ts + "\n" + nonce + "\n" + apiSha256(ciphertext);
signature = apiRsaSignBase64(source, mapGet(vars, "signKey"), "SHA256withRSA");
return {"tenant":tenant, "request_id":requestId, "timestamp":ts, "nonce":nonce, "ciphertext":ciphertext, "signature":signature};'''


def dump(value):
    return encode(value).decode()


def ref(path, num, code, label):
    return {"path": path, "targetKey": f"VARIABLE:{num}", "targetCode": code,
            "targetName": label, "external": False, "childPath": None}


def path_operand(value):
    return {"kind": "PATH", "protocolPath": True, "resolved": True, "value": value}


def literal(value):
    return {"kind": "LITERAL", "value": value, "valueType": "BOOLEAN" if isinstance(value, bool) else "STRING"}


def eq(path, value):
    return {"type": "condition", "left": path_operand(path), "operator": "==", "right": literal(value)}


def exists(path):
    return {"type": "condition", "left": path_operand(path), "operator": "not_null"}


def group(*conditions, operator="AND"):
    return {"type": "group", "operator": operator, "children": list(conditions)}


def field(code, value, location="JSON"):
    return {"id": code, "path": code, "value": value, "location": location,
            "required": True, "nullPolicy": "DEFAULT", "overridable": False, "validationRuleIds": []}


def assertions(case):
    return json.loads(case["expectedJson"])


def check(path, value):
    return {"path": path, "op": "eq", "value": value}


def add_fixtures(case, rule=False):
    key = "requestJson" if rule else "paramsJson"
    request = json.loads(case[key])
    params = request["params"] if rule else request
    params.update({name: item[2] for name, item in MATERIALS.items()})
    case[key] = dump(request)


def workflow(resource):
    cfg = resource["configuration"]
    spec = cfg["executionConfig"]
    inputs = spec["requestFields"]
    resource["references"] = [item for item in resource["references"] if "/steps/" not in item["path"]]
    for code, (num, label, _) in MATERIALS.items():
        operand = dict(inputs[0]["value"], refId=num, code=code, value=code, label=label)
        inputs.append(field(code, operand))
        resource["references"].append(ref(f"/executionConfig/requestFields/{len(inputs)-1}/value/refId",
                                          num, code, label))
    for i, item in enumerate(inputs):
        operand = item["value"]
        resource["references"].append(ref(f"/executionConfig/steps/0/requestFields/{i}/value/refId",
                                          operand["refId"], operand["code"], operand["label"]))

    cfg.pop("requestScript")
    cfg.pop("_secretConfigured")
    resource["requiredEnvironmentFields"].remove("/authApiConfig")
    cfg.update(authMode="INHERIT", tokenCacheSeconds=300, tokenRefreshAheadSeconds=5,
               billingCondition=dump({"mode": "STEP_RESPONSE", "stepId": "receipt",
                                      "flagPath": "response.body.billable"}))
    def step(code, name, endpoint, method, fields, sample):
        return {"id": code, "type": "HTTP", "name": name, "endpointUrl": endpoint,
                "requestMethod": method, "authMode": "INHERIT", "contentType": "application/json",
                "requestFields": fields, "responseSample": sample, "retryCount": 0}

    serial = field("serial", path_operand("steps.apply.response.body.serial"), "QUERY")
    receipt_sample = {"code": "READY", "serial": "example", "reportFound": True, "billable": True,
                      "receiptId": "example"}
    report_sample = {"code": "READY", "serial": "example", "reportId": "example", "reportVersion": "1",
                     "report": {"maxOverdueDays": 0, "overdueAccountCount": 0, "badDebt": 0}}
    score_sample = dict(report_sample, reportFound=True, score=700, modelVersion=MODEL, missingFields=[],
                        report_path="/reports/" + "0" * 32 + ".json")
    apply = step("apply", "提交征信申请", "/pboc/apply", "POST", deepcopy(inputs),
                 {"code": "ACCEPTED", "serial": "example"})
    apply["successConditionTree"] = group(eq("body.code", "ACCEPTED"), exists("body.serial"))
    status = step("status", "轮询材料处理状态", "/pboc/status", "GET", [serial], receipt_sample)
    def poll(*failures):
        return {"until": group(eq("response.body.code", "READY")),
                "failure": group(*(eq("response.body.code", err) for err in failures), operator="OR"),
                "failureMode": "TERMINATE", "intervalMs": 500, "maxAttempts": 45, "backoffMultiplier": 1}
    status["poll"] = poll("ERROR")
    receipt = step("receipt", "读取最终收费回执", "/pboc/status", "GET", [serial], receipt_sample)
    receipt["successConditionTree"] = group(eq("body.code", "READY"), exists("body.receiptId"),
                                             exists("body.reportFound"), exists("body.billable"))
    when_found = group(eq("steps.receipt.response.body.reportFound", True))
    report = step("report", "轮询征信报告", "/pboc/report", "GET", [serial], report_sample)
    report.update(when=when_found, poll=poll("ERROR", "REPORT_FAILED"))
    fields = [field(k, path_operand("steps.report.response.body." + k))
              for k in ("serial", "reportId", "reportVersion", "report")]
    fields.append(field("modelVersion", literal(MODEL)))
    score = step("score", "提交报告进行外部模型评分", "/model/score", "POST", fields, score_sample)
    score.update(when=when_found, successConditionTree=group(eq("body.code", "READY"),
                 eq("body.modelVersion", MODEL), exists("body.report_path")))
    spec.update(steps=[apply, status, receipt, report, score], responseSample=score_sample)

    cases = resource["pageSettings"]
    for old_code, new_code, label in [("PASS", "LATE", "轻度逾期"),
                                      ("NO-HIT", "NO-HIT-FREE", "未查得免收费")]:
        case = deepcopy(next(row for row in cases if row["code"] == old_code))
        case.update(code=new_code, name=label)
        case["paramsJson"] = dump(dict(json.loads(case["paramsJson"]), request_id="DEMO-PBOC-" + new_code))
        cases.append(case)
    for case in cases:
        add_fixtures(case)
        checks = assertions(case)
        for item in checks:
            if item["path"] == ["steps", "apply", "body", "billable"]:
                item["path"][1] = "receipt"
                if case["code"] == "NO-HIT-FREE":
                    item["value"] = False
                checks.append(check(["steps", "status", "body", "billable"], item["value"]))
        if case["code"] in SCORES:
            checks += [check(["body", "score"], SCORES[case["code"]]), check(["body", "modelVersion"], MODEL)]
        else:
            checks += [check(["steps", name, "status"], "SKIPPED") for name in ("report", "score")]
        case["expectedJson"] = dump(checks)


def variables(rows):
    for code, (num, label, _) in MATERIALS.items():
        row = deepcopy(rows["VARIABLE:53"])
        row["key"] = f"VARIABLE:{num}"
        row["configuration"].update(id=num, varCode=code, varLabel=label, scriptName=code, description=label)
        rows[row["key"]] = row
    for row_id, code, label, kind, result in [
        (84, "pboc_model_score", "征信报告模型分", "NUMBER", "score"),
        (85, "pboc_model_version", "征信报告评分模型版本", "STRING", "modelVersion"),
    ]:
        row = deepcopy(rows["VARIABLE:79"])
        row["key"] = f"VARIABLE:{row_id}"
        cfg = row["configuration"]
        source = json.loads(cfg["sourceConfig"])
        source["expression"]["args"][1]["value"] = result
        cfg.update(id=row_id, varCode=code, varLabel=label, varType=kind, sourceConfig=dump(source))
        for case in row["pageSettings"]:
            expected = SCORES.get(case["code"]) if result == "score" else (
                None if case["code"] == "NO-HIT" else MODEL)
            case["expectedJson"] = dump([check(["output"], expected)])
        rows[row["key"]] = row
    for num in (77, 78, 79, 84, 85):
        for case in rows[f"VARIABLE:{num}"]["pageSettings"]:
            add_fixtures(case)


def rules(rows):
    # Determine the complete transitive caller set from portable rule-to-rule references.
    owners = {"RULE:24", "RULE:31"}
    while True:
        callers = {k for k, r in rows.items() if k.startswith("RULE:")
                   and any(dep["targetKey"] in owners for dep in r["references"])}
        if callers <= owners:
            break
        owners |= callers
    for key in owners:
        row = rows[key]
        cfg = row["configuration"]
        fields = cfg["inputFieldsJson"]
        api = json.loads(cfg["content"]["openApiConfigJson"] or "{}")
        for code, (num, label, _) in MATERIALS.items():
            fields.append({"definitionId": cfg["id"], "fieldLabel": label, "fieldName": code,
                           "fieldType": "STRING", "refType": "VARIABLE", "scriptName": code,
                           "sortOrder": len(fields), "status": 1, "validationOverride": 0, "varId": num})
            row["references"].append(ref(f"/inputFieldsJson/{len(fields)-1}/varId", num, code, label))
            if api.get("enabled"):
                mappings = api["requestMappings"]
                mappings.append({"required": True, "sourcePath": "$." + code, "sourceType": "BODY",
                                 "targetRefType": "VARIABLE", "targetType": "STRING", "targetVarId": num})
                prefix = "/content/openApiConfigJson/@json/requestMappings"
                row["references"].append(ref(f"{prefix}/{len(mappings)-1}/targetVarId", num, code, label))
        if api:
            cfg["content"]["openApiConfigJson"] = dump(api)
        for case in row["pageSettings"]:
            add_fixtures(case, rule=True)


def update_follow_up(rows):
    row = rows["RULE:14"]
    cfg = row["configuration"]
    if cfg["ruleCode"] != "POST_FOLLOW_SCRIPT":
        raise ValueError("贷后复核动作的源规则 ID 不匹配")
    content = cfg["content"]
    model = json.loads(content["modelJson"])
    model["script"] = Path(__file__).with_name("post_follow.ql").read_text(encoding="utf-8").strip()
    content["modelJson"] = dump(model)
    content["compileStatus"] = 0
    for key in ("compiledScript", "compileTime", "compileMessage", "compiledType"):
        content.pop(key, None)
    for field in cfg["inputFieldsJson"] + cfg["outputFieldsJson"]:
        field["fieldLabel"] = rows[f"{field['refType']}:{field['varId']}"]["configuration"]["varLabel"]


def upgrade(project):
    rows = project.resources
    for row in rows.values():
        if row["key"].startswith("EXTERNAL_DATASOURCE:"):
            row["configuration"]["baseUrl"] = HTTP
    pboc = rows["EXTERNAL_DATASOURCE:7"]
    pboc["configuration"].update(authType="TOKEN_API", tokenCacheSeconds=300,
                                 description="机构凭据换取短期 Bearer 令牌，受理、查询、取报和模型评分。",
                                 _secretConfigured={"/authConfig": True})
    pboc["requiredEnvironmentFields"].insert(0, "/authConfig")
    rows["EXTERNAL_DATASOURCE:5"]["configuration"]["description"] = "业务报文 RSA 公钥加密，机构私钥签名。"
    rows["EXTERNAL_API:6"]["configuration"]["requestScript"] = FRAUD_SCRIPT
    db = rows["DATABASE:1"]["configuration"]
    db.update(host="hengshu-supplier", port=3306, databaseName="hengshu_demo", username="hs_demo_ro",
              description="以只读账号查询供应商的还款计划和投诉记录。")
    db["jdbcUrl"] = "jdbc:mysql://hengshu-supplier:3306/hengshu_demo?" + db["jdbcParams"]
    for num in (60, 61, 62, 63):
        cfg = rows[f"VARIABLE:{num}"]["configuration"]
        src = json.loads(cfg["sourceConfig"])
        sql, count = re.subn(r" FROM \(\s*SELECT .+?\)\s+AS (repayment_plan|complaint) WHERE ",
                             r" FROM \1 WHERE ", src["sql"], flags=re.S)
        if count != 1:
            raise ValueError(f"原 SQL 形态发生变化：{cfg['varCode']}")
        src["sql"] = sql
        cfg["sourceConfig"] = dump(src)
    rows["SFTP:1"]["configuration"].update(host="hengshu-supplier", username="demo_reports")
    update_follow_up(rows)
    variables(rows)
    workflow(rows["EXTERNAL_API:7"])
    rules(rows)
    compact_credit_flows(rows)
    update_pricing_layout(rows)


def build(source, out, fresh=False, supplier_cutover=False):
    if digest(Path(source).read_bytes()) != BASE_SHA:
        raise ValueError("请指定生产五参版原始 HENGSHUCREDIT.zip；源包 SHA-256 不符")
    project = Project(source)
    upgrade(project)
    current = json.loads(Path(__file__).with_name("fresh_pdo.json").read_bytes())
    func = project.resources["FUNCTION:86"]["configuration"]
    func.update(description=current["description"], paramsJson=dump(current["parameters"]))
    model = project.resources["MODEL:1"]["configuration"]
    if supplier_cutover:
        # Produce a new governed model revision after the site's connections have switched.
        # Rules pinned to the imported MAIN_A must freeze this installation's upstream APIs.
        model["description"] += " 本版本的外数输入通过 hengshu-supplier 获取。"
        project.resources["SFTP:1"]["configuration"]["description"] = "通过 hengshu-supplier 的只读报告账号读取 /reports 征信结果。"
    output = model["outputFields"][0]
    output["transformOperand"] = dump(current["transformOperand"])
    out = Path(out)
    out.mkdir(parents=True, exist_ok=True)
    member = project.build()
    save(out, "HENGSHUCREDIT.zip", member)
    # Existing sites can upgrade their global function without importing another project.
    function_key = "FUNCTION:86"
    project.manifest["metadata"]["roots"] = [function_key]
    project.resources = {function_key: project.resources[function_key]}
    project.entries = {}
    save(out, "scoreByBadRatePdo-7.zip", project.build())
    records = [
        {"libraryKey": "LIST_LIBRARY:3", "itemType": "GPS", "itemContent": "1001010.02",
         "reason": "内部反欺诈演示使用的合成高风险网格"},
        {"libraryKey": "LIST_LIBRARY:1", "itemType": "MOBILE", "itemContent": "13900001111",
         "reason": "条件分流验收合成样例"},
        {"libraryKey": "LIST_LIBRARY:1", "itemType": "ID_CARD", "itemContent": "540105199002039878",
         "reason": "条件分流验收合成样例"}]
    header = {"format": "TIANSHU_PROJECT_SET_V1", "projects": [
        {"code": "HENGSHUCREDIT", "sha256": digest(member), "restorePublished": True, "records": records}]}
    archive = pack({"project-set.json": encode(header), "projects/1.zip": member}, zipfile.ZIP_STORED)
    return save(out, "hengshu-supplier.project-set.zip", archive)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--fresh", action="store_true", help="兼容旧命令；所有项目包统一使用七参 PDO")
    parser.add_argument("--supplier-cutover", action="store_true", help="为现有项目切换供应商后生成主 A 卡新修订")
    args = parser.parse_args()
    print(build(args.source, args.output, args.fresh, args.supplier_cutover))
