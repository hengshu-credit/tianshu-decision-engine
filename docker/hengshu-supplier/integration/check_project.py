"""Check both installation variants against the production five-parameter export."""

import argparse
from copy import deepcopy
import json
from pathlib import Path
import tempfile
import zipfile

from build_project import BASE_SHA, MATERIALS, build
from prepare_existing import plan
from project_archive import Project, digest, lookup


def require(ok, message):
    if not ok:
        raise ValueError(message)


def verify(source_path, original_set, prod_path, fresh_path):
    require(digest(source_path.read_bytes()) == BASE_SHA, "原始五参包不匹配")
    base = Project(source_path)
    prod, fresh = Project(prod_path / "HENGSHUCREDIT.zip"), Project(fresh_path / "HENGSHUCREDIT.zip")
    require(set(base.resources) <= set(prod.resources), "丢失原有资源")
    require(set(prod.resources) == set(fresh.resources), "两份配置包的资源集不同")
    require(prod.entries["model-files/1.bin"] == base.entries["model-files/1.bin"] == fresh.entries["model-files/1.bin"],
            "主 A 卡模型二进制发生变化")
    require(prod.resources == fresh.resources, "生产包与新库包未使用同一份七参配置")
    model = deepcopy(prod.resources["MODEL:1"])
    model["configuration"]["outputFields"][0]["transformOperand"] = base.resources["MODEL:1"]["configuration"]["outputFields"][0]["transformOperand"]
    require(model == base.resources["MODEL:1"], "转换函数以外的主模型配置发生变化")
    five = json.loads(base.resources["MODEL:1"]["configuration"]["outputFields"][0]["transformOperand"])
    seven = json.loads(fresh.resources["MODEL:1"]["configuration"]["outputFields"][0]["transformOperand"])
    require([v["value"] for v in five["args"][1:]] == ["600", "9", "50", "ASC"]
            and [v["value"] for v in seven["args"][1:]] == ["600", None, "0.1", "2", "50", "ASC"],
            "PDO 评分基准或方向不匹配")
    require(five["args"][0]["refId"] == seven["args"][0]["refId"], "PDO 输入变量 ID 不一致")
    old_checks = 0
    for key, row in base.resources.items():
        new = prod.resources[key]
        require(row["versionReferences"] == new["versionReferences"], f"版本引用发生变化 {key}")
        for ref in new["versionReferences"]:
            operand = lookup(new["configuration"], ref["path"])
            owner = prod.resources["MODEL:" + str(ref["ownerId"])]["configuration"]
            require(ref["refType"] == "MODEL_OUTPUT" and operand["versionMode"] == "FIXED"
                    and operand["versionId"] == ref["versionId"] == owner["_transferSourceGovernedSnapshot"]
                    and operand["version"] == ref["version"] == owner["_transferSourceModelVersion"]
                    and str(operand["versionOwnerId"]) == str(owner["id"])
                    and any(v["id"] == ref["refId"] == operand["refId"] for v in owner["outputFields"]),
                    f"固定引用未绑定原模型的冻结版本及字段 {key} {ref['path']}")
        for index, case in enumerate(row["pageSettings"]):
            updated = new["pageSettings"][index]
            if "expectedJson" in case:
                checks = json.loads(case["expectedJson"])
                actual = json.loads(updated["expectedJson"])
                for c in checks:
                    if key == "EXTERNAL_API:7" and c["path"] == ["steps", "apply", "body", "billable"]:
                        c["path"][1] = "receipt"
                    require(c in actual, f"{key} 旧断言缺失 {c}")
                old_checks += len(checks)
            elif "responseJson" in case:
                require(case["expectationJson"] == updated["expectationJson"]
                        and case["responseJson"] == updated["responseJson"], f"{key} 规则输出断言被修改")
    for key in ("RULE:32", "RULE:33", "RULE:34"):
        cfg = prod.resources[key]["configuration"]
        api = json.loads(cfg["content"]["openApiConfigJson"])
        for name, (num, _, _) in MATERIALS.items():
            require(any(x["targetVarId"] == num and x["sourcePath"] == "$."+name and x["required"]
                        for x in api["requestMappings"]), "OpenAPI 材料绑定缺失")
            require(any(x["fieldName"] == name and x["varId"] == num for x in cfg["inputFieldsJson"]),
                    "规则输入绑定缺失")
    with zipfile.ZipFile(original_set) as z:
        old = next(m for m in json.loads(z.read("project-set.json"))["projects"] if m["code"] == "HENGSHUCREDIT")
        require(old["sha256"] == BASE_SHA, "名单来源合集没有绑定原项目包")
    for new_dir, fresh_mode in ((prod_path, False), (fresh_path, True)):
        upgrade = Project(new_dir / "scoreByBadRatePdo-7.zip")
        require(upgrade.manifest["metadata"]["roots"] == ["FUNCTION:86"]
                and upgrade.resources == {"FUNCTION:86": prod.resources["FUNCTION:86"]},
                "独立升级包应仅含最新的全局 PDO 函数")
        names = [p["name"] for p in json.loads(upgrade.resources["FUNCTION:86"]["configuration"]["paramsJson"])]
        require(names == ["current_bad_rate", "base_score", "base_odds", "bad_rate", "rate", "pdo", "direction"],
                "PDO 函数签名不匹配")
        outer = new_dir / "hengshu-supplier.project-set.zip"
        with zipfile.ZipFile(outer) as z:
            require(all(e.compress_type == zipfile.ZIP_STORED for e in z.infolist()), "合集条目格式不正确")
            member = json.loads(z.read("project-set.json"))["projects"][0]
            require(member["records"] == old["records"], "原始名单样例发生变化")
            require(member["sha256"] == digest(z.read("projects/1.zip")), "内层 ZIP 摘要不正确")
            require(z.read("projects/1.zip") == (new_dir/"HENGSHUCREDIT.zip").read_bytes(), "内外包不一致")
        with tempfile.TemporaryDirectory() as tmp:
            require(build(source_path, tmp, fresh_mode).read_bytes() == outer.read_bytes(), "重复构建结果不一致")
    mapping = {k: v["configuration"]["id"] for k, v in base.resources.items()}
    def reject_binding(live, ids, reason):
        try:
            plan(base, prod, live, ids)
        except ValueError as error:
            require(reason in str(error), f"目标绑定应因 {reason} 被拒绝，实际为 {error}")
        else:
            raise AssertionError(f"目标绑定缺少 {reason} 检查")

    other_api = deepcopy(base)
    duplicate = deepcopy(other_api.resources["EXTERNAL_API:7"])
    duplicate["key"] = "EXTERNAL_API:101"
    duplicate["configuration"].update(id=101, datasourceId=8)
    duplicate["references"][0] = dict(duplicate["references"][0], targetKey="EXTERNAL_DATASOURCE:8")
    other_api.resources[duplicate["key"]] = duplicate
    reject_binding(other_api, {**mapping, "EXTERNAL_API:7": 101}, "接口所属数据源")
    missing_owner = dict(mapping)
    del missing_owner["EXTERNAL_DATASOURCE:7"]
    reject_binding(base, missing_owner, "接口所属数据源")
    wrong_owner = deepcopy(base)
    wrong_owner.resources["EXTERNAL_DATASOURCE:7"]["configuration"]["projectId"] = 999
    reject_binding(wrong_owner, mapping, "选定项目")
    for wrong_scope, wrong_project in [("PROJECT", 0), ("GLOBAL", 2), ("PROJECT", 2)]:
        wrong_function = deepcopy(base)
        wrong_function.resources["FUNCTION:67"]["configuration"].update(scope=wrong_scope, projectId=wrong_project)
        reject_binding(wrong_function, mapping, "全局资源")
    initial = plan(base, prod, base, mapping)
    require(not initial["conflicts"] and sum(x["action"] == "CREATE" for x in initial["changes"]) == 6,
            "已有项目第一阶段计划异常")
    live = deepcopy(base)
    for key in set(prod.resources) - set(base.resources):
        live.resources[key] = prod.resources[key]
        mapping[key] = live.resources[key]["configuration"]["id"]
    complete = plan(base, prod, live, mapping)
    require(not complete["pending"] and not complete["conflicts"], "已有项目第二阶段计划异常")
    # A site-specific change to a governed SQL statement must not get overwritten.
    cfg = live.resources["VARIABLE:60"]["configuration"]
    cfg["sourceConfig"] = json.dumps(dict(json.loads(cfg["sourceConfig"]), sql="SELECT 123 AS days"))
    require(any(x["resource"] == "VARIABLE:60" for x in plan(base, prod, live, mapping)["conflicts"]),
            "未发现现场 SQL 冲突")
    require(not plan(base, prod, prod, mapping)["changes"], "已升级项目重复生成变更")
    print(f"已核对 {len(prod.resources)} 项资源、{old_checks} 条原业务断言、原规则快照及 {len(old['records'])} 条样例名单。两套 ZIP 可重复生成。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("source", "original_set", "production_dir", "fresh_dir"):
        parser.add_argument(name, type=Path)
    a = parser.parse_args()
    verify(a.source, a.original_set, a.production_dir, a.fresh_dir)
