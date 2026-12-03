"""Check both installation variants against the production five-parameter export."""

import argparse
from copy import deepcopy
import json
from pathlib import Path
import tempfile
import zipfile

from build_project import BASE_SHA, MATERIALS, build
from prepare_existing import plan, write_pointer
from project_archive import Project, digest, lookup


def require(ok, message):
    if not ok:
        raise ValueError(message)


def verify_label_centers(cfg):
    graph = json.loads(cfg["content"]["modelJson"])["logicflow"]
    labels = [e for e in graph["edges"] if e.get("text", {}).get("value")]
    pricing = cfg["ruleCode"] == "LLDJ"
    require(len(labels) == (6 if pricing else 4), f"{cfg['ruleCode']} 的条件标签数不符")
    for edge in labels:
        points, label = edge["pointsList"], edge["text"]
        segment = points[-2:] if pricing else max(zip(points, points[1:]), key=lambda pair:
            sum(abs(pair[0][k] - pair[1][k]) for k in ("x", "y")))
        require(all(label[k] == (segment[0][k] + segment[1][k]) / 2 for k in ("x", "y")),
                f"{cfg['ruleCode']} 的条件标签未在对应支段居中")


def verify_flow(cfg):
    graph = json.loads(cfg["content"]["modelJson"])
    nodes = {n["id"]: n for n in graph["nodes"]}
    visual = {n["id"]: n for n in graph["logicflow"]["nodes"]}
    require(nodes.keys() == visual.keys(), "画布和执行节点不一致")
    require(len(set(n["x"] for n in nodes.values())) <= 4, "授信流程超出四列")
    for key, node in nodes.items():
        view = visual[key]
        require(node["x"] % 20 == 0 and node["y"] % 20 == 0, "节点加载吸附后偏离保存的连线锚点")
        require((node["x"], node["y"], node["actionData"])
                == (view["x"], view["y"], view["properties"]["actionData"]), "画布动作与执行动作不一致")
        require(node["type"] != "task" or node["actionData"], "存在空的动作节点")
    edges = {e["id"]: e for e in graph["edges"]}
    require(edges.keys() == {e["id"] for e in graph["logicflow"]["edges"]}, "画布和执行连线不一致")
    for edge in graph["logicflow"]["edges"]:
        backend = edges[edge["id"]]
        require((backend["source"], backend["target"], backend.get("conditionConfig"), backend["name"])
                == (edge["sourceNodeId"], edge["targetNodeId"], edge["properties"].get("conditionConfig"),
                    edge["properties"].get("conditionName", "")), "画布分支与执行分支不一致")
        for start, end in zip(edge["pointsList"], edge["pointsList"][1:]):
            require(start != end and (start["x"] == end["x"] or start["y"] == end["y"]), "折线段无效")
            for key, node in visual.items():
                if key in (backend["source"], backend["target"]):
                    continue
                x, y = node["x"], node["y"]
                w, h = node["properties"]["width"]/2, node["properties"]["height"]/2
                overlaps = (max(start["x"], end["x"]) >= x-w and min(start["x"], end["x"]) <= x+w
                            and max(start["y"], end["y"]) >= y-h and min(start["y"], end["y"]) <= y+h)
                require(not overlaps, f"连线穿过节点 {node['properties']['nodeName']}")


def verify(source_path, original_set, prod_path, fresh_path, supplier_cutover=False):
    require(digest(source_path.read_bytes()) == BASE_SHA, "原始五参包不匹配")
    base = Project(source_path)
    prod, fresh = Project(prod_path / "HENGSHUCREDIT.zip"), Project(fresh_path / "HENGSHUCREDIT.zip")
    require(set(base.resources) <= set(prod.resources), "丢失原有资源")
    require(set(prod.resources) == set(fresh.resources), "两份配置包的资源集不同")
    require(prod.entries["model-files/1.bin"] == base.entries["model-files/1.bin"] == fresh.entries["model-files/1.bin"],
            "主 A 卡模型二进制发生变化")
    require(prod.resources == fresh.resources, "生产包与新库包未使用同一份七参配置")
    for row in prod.resources.values():
        cfg = row["configuration"]
        if cfg.get("ruleCode") in ("CREDIT_ADMISSION_PLUS", "LLDJ"):
            verify_label_centers(cfg)
    model = deepcopy(prod.resources["MODEL:1"])
    model["configuration"]["outputFields"][0]["transformOperand"] = base.resources["MODEL:1"]["configuration"]["outputFields"][0]["transformOperand"]
    expected = deepcopy(base.resources["MODEL:1"])
    if supplier_cutover:
        expected["configuration"]["description"] += " 本版本的外数输入通过 hengshu-supplier 获取。"
    require(model == expected, "主模型配置发生预期之外的变化")
    five = json.loads(base.resources["MODEL:1"]["configuration"]["outputFields"][0]["transformOperand"])
    seven = json.loads(fresh.resources["MODEL:1"]["configuration"]["outputFields"][0]["transformOperand"])
    require([v["value"] for v in five["args"][1:]] == ["600", "9", "50", "ASC"]
            and [v["value"] for v in seven["args"][1:]] == ["600", None, "0.1", "2", "50", "ASC"],
            "PDO 评分基准或方向不匹配")
    require(five["args"][0]["refId"] == seven["args"][0]["refId"], "PDO 输入变量 ID 不一致")
    old_checks = 0
    for key, row in base.resources.items():
        new = prod.resources[key]
        if key in ("RULE:32", "RULE:33", "RULE:34"):
            # The actions moved into business stages. Both graph surfaces must still bind the
            # same frozen field and operand, with the same multiplicity on each surface.
            def bindings(resource):
                return sorted(json.dumps([ref["path"].split("/nodes/")[0],
                                          {k: v for k, v in ref.items() if k != "path"},
                                          lookup(resource["configuration"], ref["path"])], sort_keys=True)
                              for ref in resource["versionReferences"])
            require(bindings(row) == bindings(new), f"流程冻结输入绑定发生变化 {key}")
        else:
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
        verify_flow(cfg)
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
            require(build(source_path, tmp, fresh_mode, supplier_cutover).read_bytes() == outer.read_bytes(), "重复构建结果不一致")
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
    graph_path = "/content/modelJson/@json"
    for key in ("RULE:32", "RULE:33", "RULE:34"):
        change = next(c for c in complete["changes"] if c["sourceKey"] == key)
        require(any(f.get("path") == graph_path and f["value"] == lookup(prod.resources[key]["configuration"],
                                                                         graph_path)
                    for f in change["fields"]), f"{key} 现场升级遗漏流程配置")
    custom_flow = deepcopy(live)
    content = custom_flow.resources["RULE:33"]["configuration"]["content"]
    graph = json.loads(content["modelJson"])
    graph["nodes"][1]["name"] = "现场自定义初始化"
    content["modelJson"] = json.dumps(graph)
    modified_plan = plan(base, prod, custom_flow, mapping)
    require(any(c["resource"] == "RULE:33" and c["path"] == graph_path for c in modified_plan["conflicts"]),
            "未报告现场流程定制冲突")
    require(not any(f.get("path") == graph_path for c in modified_plan["changes"]
                    if c["sourceKey"] == "RULE:33" for f in c["fields"]), "现场定制流程被覆盖")
    script_change = next(c for c in complete["changes"] if c["sourceKey"] == "RULE:14")
    require([f.get("path") for f in script_change["fields"]] == [graph_path + "/script"],
            "贷后脚本的现场治理应准确定位脚本文本")
    # A second site has its own model, output-field and governed-snapshot IDs.
    rebound = deepcopy(live)
    model_row = rebound.resources.pop("MODEL:1")
    model_row["key"] = "MODEL:401"
    model_cfg = model_row["configuration"]
    model_cfg.update(id=401, _transferSourceGovernedSnapshot=901)
    for output in model_cfg["outputFields"]:
        output["modelId"] = 401
    model_cfg["outputFields"][0]["id"] = 601
    rebound.resources[model_row["key"]] = model_row
    for row in rebound.resources.values():
        for ref in row["versionReferences"]:
            operand = lookup(row["configuration"], ref["path"])
            operand.update(versionOwnerId=401, refId=601, versionId=901)
            write_pointer(row["configuration"], ref["path"][1:].split("/"), operand)
            ref.update(ownerId="401", refId=601, versionId=901, sourceGovernedSnapshotId=901)
    rebound_ids = {**mapping, "MODEL:1": 401}
    rebound.check_references()
    rebound_plan = plan(base, prod, rebound, rebound_ids)
    require(not rebound_plan["conflicts"] and not rebound_plan["pending"], "现场冻结版本 ID 重映射失败")
    for key in ("RULE:32", "RULE:33", "RULE:34"):
        change = next(c for c in rebound_plan["changes"] if c["sourceKey"] == key)
        graph = next(f["value"] for f in change["fields"] if f.get("path") == graph_path)
        for ref in prod.resources[key]["versionReferences"]:
            operand = lookup(graph, ref["path"][len(graph_path):])
            require((operand["versionOwnerId"], operand["refId"], operand["versionId"]) == (401, 601, 901),
                    "建议流程未保留现场模型冻结输出")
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
    parser.add_argument("--supplier-cutover", action="store_true", help="校验供应商切换版本")
    a = parser.parse_args()
    verify(a.source, a.original_set, a.production_dir, a.fresh_dir, a.supplier_cutover)
