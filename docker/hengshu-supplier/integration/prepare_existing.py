"""Make a reviewable, ID-bound field change list from a live export. No database or network writes."""

import argparse
from copy import deepcopy
import json
from pathlib import Path

from build_project import BASE_SHA, MATERIALS, dump
from credit_flows import FLOW_CODES, MODEL_PATH
from project_archive import Project, digest, lookup


def write_pointer(obj, parts, value):
    if not parts:
        return value
    k, *rest = parts
    if k == "@json":
        return dump(write_pointer(json.loads(obj), rest, value))
    index = int(k) if isinstance(obj, list) else k
    obj[index] = write_pointer(obj[index], rest, value)
    return obj


def identity(row):
    c = row["configuration"]
    for name in ("projectCode", "apiCode", "datasourceCode", "varCode", "funcCode", "modelCode", "ruleCode"):
        # Rules also have a projectCode.
        if name in c and (name != "projectCode" or row["key"].startswith("PROJECT:")):
            return c[name]
    return None


def plan(source, upgraded, live, mapping):
    rows = []
    pending = []
    conflicts = []
    keys = [k for k, v in upgraded.resources.items() if source.resources.get(k) != v]
    scoped = lambda key: f"{key.split(':')[0]}:{mapping[key]}"
    project = live.resources[scoped("PROJECT:2")]
    if identity(project) != "HENGSHUCREDIT":
        raise ValueError("目标项目 ID 与现场导出不符")
    for key, target_id in mapping.items():
        if key not in upgraded.resources or scoped(key) not in live.resources:
            continue
        left, right = upgraded.resources[key], live.resources[scoped(key)]
        expected, observed = left["configuration"], right["configuration"]
        if observed["id"] != target_id:
            raise ValueError(f"{key} 映射 ID 与现场资源记录不符")
        if identity(left) != identity(right):
            raise ValueError(f"{key} 指定的目标资源编码不匹配")
        if expected.get("scope") == "GLOBAL" and (observed.get("scope"), observed.get("projectId")) != ("GLOBAL", 0):
            raise ValueError(f"{key} 目标必须为全局资源且 projectId 为 0")
        if expected.get("projectId") == 2 and (observed.get("projectId") != mapping["PROJECT:2"]
                or observed.get("scope") != expected.get("scope")):
            raise ValueError(f"{key} 目标资源不属于选定项目")
        if key.startswith("EXTERNAL_API:"):
            owner_key = f"EXTERNAL_DATASOURCE:{expected['datasourceId']}"
            if (owner_key not in mapping or scoped(owner_key) not in live.resources
                    or observed.get("datasourceId") != mapping[owner_key]):
                raise ValueError(f"{key} 接口所属数据源必须与 {owner_key} 映射的现场资源相符")

    def changes(key, old, new, current):
        fields = []
        def add(path, before, after, actual):
            if actual == after:
                return
            if actual != before:
                conflicts.append({"resource": key, "path": path, "expectedBefore": before, "observed": actual,
                                  "suggested": after})
                return
            fields.append({"path": path, "value": after})

        def append_items(path, actual, items, item_key):
            for item in items:
                matches = [other for other in actual if other.get(item_key) == item[item_key]]
                if not matches:
                    fields.append({"appendTo": path, "value": item})
                elif len(matches) != 1 or any(matches[0].get(k) != v for k, v in item.items()
                                               if k not in ("sortOrder", "validationOverride")):
                    conflicts.append({"resource": key, "path": path, "occupied": item[item_key]})

        def bound(row, p):
            result = deepcopy(lookup(row["configuration"], p))
            for dep in row["references"]:
                if dep["path"].startswith(p + "/"):
                    if dep["targetKey"] not in mapping or scoped(dep["targetKey"]) not in live.resources:
                        raise KeyError(dep["targetKey"])
                    if dep["childPath"]:
                        raise ValueError("子字段依赖需要现场逐项确认")
                    suffix = dep["path"][len(p) + 1:].split("/")
                    result = write_pointer(result, suffix, mapping[dep["targetKey"]])
            return result

        original = old["configuration"]
        updated = new["configuration"]
        actual = current["configuration"]
        if key == "MODEL:1":
            path = "/outputFields/0/transformOperand"
            target_var = mapping["VARIABLE:42"]
            candidates = [(i, f) for i, f in enumerate(actual["outputFields"])
                          if f.get("refType") == "VARIABLE" and f.get("varId") == target_var]
            if len(candidates) != 1:
                conflicts.append({"resource": key, "path": path, "issue": "无法按目标变量 ID 唯一定位主 A 卡输出"})
            else:
                index, field = candidates[0]
                before, after = bound(old, path), bound(new, path)
                observed = json.loads(field["transformOperand"]) if field.get("transformOperand") else None
                add(f"/outputFields/{index}/transformOperand/@json", json.loads(before), json.loads(after), observed)
        elif key.startswith("RULE:"):
            if identity(old) in FLOW_CODES or identity(old) == "LLDJ":
                # Bind both graph surfaces to site IDs before comparing the entire graph, including
                # layout and actions. A site edit must become a conflict, not a partial rewrite.
                def site_flow(row):
                    graph = bound(row, MODEL_PATH)
                    versions = []
                    for ref in row["versionReferences"]:
                        owner_key = "MODEL:" + str(ref["ownerId"])
                        target_model = live.resources[scoped(owner_key)]["configuration"]
                        source_model = source.resources[owner_key]["configuration"]
                        source_field = next(f for f in source_model["outputFields"] if f["id"] == ref["refId"])
                        variable_key = f"{source_field['refType']}:{source_field['varId']}"
                        candidates = [f for f in target_model["outputFields"]
                                      if f["refType"] == source_field["refType"] and f["varId"] == mapping[variable_key]]
                        snapshot = target_model.get("_transferSourceGovernedSnapshot")
                        if (len(candidates) != 1 or not snapshot or ref["refType"] != "MODEL_OUTPUT"
                                or ref["versionSource"] != "BUSINESS_VERSION"
                                or ref["version"] != target_model.get("_transferSourceModelVersion")):
                            raise ValueError("无法按现场模型、输出变量和冻结版本唯一确定模型输出")
                        operand = lookup(graph, ref["path"][len(MODEL_PATH):])
                        operand.update(refId=candidates[0]["id"], versionId=snapshot,
                                       versionOwnerId=target_model["id"])
                        versions.append(dict(ref, ownerId=str(target_model["id"]), refId=candidates[0]["id"],
                                             versionId=snapshot, sourceGovernedSnapshotId=snapshot))
                    return graph, versions

                try:
                    before, old_versions = site_flow(old)
                    after, new_versions = site_flow(new)
                    observed = lookup(actual, MODEL_PATH)
                    expected_versions = new_versions if observed == after else old_versions
                    if (observed in (before, after) and
                            sorted(expected_versions, key=lambda r: r["path"]) !=
                            sorted(current["versionReferences"], key=lambda r: r["path"])):
                        raise ValueError("现场流程的冻结版本绑定与模型输出不一致")
                    add(MODEL_PATH, before, after, observed)
                except ValueError as err:
                    conflicts.append({"resource": key, "path": MODEL_PATH, "issue": str(err)})
            elif identity(old) == "POST_FOLLOW_SCRIPT":
                script = MODEL_PATH + "/script"
                add(script, lookup(original, script), lookup(updated, script), lookup(actual, script))
            for path in ("/inputFieldsJson", "/content/openApiConfigJson/@json/requestMappings"):
                if path.endswith("requestMappings") and not updated["content"]["openApiConfigJson"]:
                    continue
                if path.endswith("requestMappings") and not json.loads(updated["content"]["openApiConfigJson"] or "{}").get("enabled"):
                    continue
                # Only append new fields. Leave the site's existing fields, object-child IDs and model versions intact.
                id_key = "targetVarId" if path.endswith("requestMappings") else "varId"
                type_key = "targetRefType" if path.endswith("requestMappings") else "refType"
                material_ids = {item[0] for item in MATERIALS.values()}
                existing_ids = {item[id_key] for item in lookup(original, path) if item.get(type_key) == "VARIABLE"}
                added_materials = material_ids - existing_ids
                new_fields = [deepcopy(item) for item in lookup(updated, path)
                              if item.get(type_key) == "VARIABLE" and item[id_key] in added_materials]
                candidates = lookup(actual, path)
                for i, item in enumerate(new_fields):
                    var_key = f"VARIABLE:{item[id_key]}"
                    if var_key not in mapping or scoped(var_key) not in live.resources:
                        raise KeyError(var_key)
                    item[id_key] = mapping[var_key]
                    if "definitionId" in item:
                        item.update(definitionId=mapping[key], sortOrder=len(candidates)+i)
                append_items(path, candidates, new_fields, "sourcePath" if path.endswith("requestMappings") else "fieldName")
        else:
            for prop in sorted(set(updated) | set(original)):
                if prop == "_secretConfigured" or original.get(prop) == updated.get(prop):
                    continue
                if prop == "sourceConfig":
                    paths = ["/sourceConfig/@json/sql"]
                elif prop == "executionConfig":
                    paths = ["/executionConfig/" + k for k in ("requestFields", "steps", "responseSample")]
                else:
                    paths = ["/" + prop]
                for path in paths:
                    before = bound(old, path) if prop in original else None
                    after = bound(new, path) if prop in updated else None
                    current_value = lookup(actual, path) if prop in actual else None
                    # Endpoints/DB usernames are intentionally local. Show both explicitly for operator review.
                    if prop in ("host", "port", "jdbcUrl", "baseUrl", "username", "databaseName"):
                        before = current_value
                    add(path, before, after, current_value)

        index_key = "scenarioName" if key.startswith("RULE:") else "code"
        before_cases = {c[index_key]: c for c in old["pageSettings"]}
        live_cases = {c[index_key]: c for c in current["pageSettings"]}
        for case in new["pageSettings"]:
            code = case[index_key]
            was = before_cases.get(code)
            if was == case:
                continue
            now = live_cases.get(code)
            if was is None and now is None:
                fields.append({"addCase": code, "value": case})
                continue
            if now is None or was is None:
                if now != case:
                    conflicts.append({"resource": key, "case": code, "issue": "现场用例缺失或编码已被占用"})
                continue
            for prop, val in case.items():
                if was.get(prop) != val:
                    before, after, actual_val = was.get(prop), val, now.get(prop)
                    if prop.endswith("Json"):
                        before, after, actual_val = map(json.loads, (before, after, actual_val))
                    add(f"case[{code}]/{prop}", before, after, actual_val)
        return fields

    for key in keys:
        new = upgraded.resources[key]
        if key not in source.resources:
            configured = key in mapping and scoped(key) in live.resources
            occupied = [r["key"] for r in live.resources.values() if r["key"].startswith("VARIABLE:")
                        and identity(r) == identity(new) and r["configuration"]["projectId"] in (0, mapping["PROJECT:2"])]
            if not configured and occupied:
                conflicts.append({"resource": key, "occupied": occupied, "issue": "核实真实 ID 后补充映射"})
                continue
            config = deepcopy(new["configuration"])
            config.pop("id")
            for dep in new["references"]:
                if dep["targetKey"] not in mapping or scoped(dep["targetKey"]) not in live.resources:
                    raise ValueError(f"缺少 {key} 所需真实 ID {dep['targetKey']}")
                config = write_pointer(config, dep["path"][1:].split("/"), mapping[dep["targetKey"]])
            if configured:
                current = live.resources[scoped(key)]["configuration"]
                for prop in ("varType", "varSource", "sourceConfig", "scope", "projectId"):
                    expected, observed = config.get(prop), current.get(prop)
                    if prop == "sourceConfig":
                        expected, observed = (json.loads(v) if v else None for v in (expected, observed))
                    if expected != observed:
                        conflicts.append({"resource": key, "path": prop, "issue": "已关联变量与预期定义不匹配"})
                continue
            rows.append({"sourceKey": key, "action": "CREATE", "code": identity(new),
                         "configuration": config, "cases": new["pageSettings"]})
        else:
            if key not in mapping or scoped(key) not in live.resources:
                pending.append({"resource": key, "needsMapping": key})
                continue
            try:
                values = changes(key, source.resources[key], new, live.resources[scoped(key)])
                if values:
                    rows.append({"sourceKey": key, "targetKey": scoped(key), "code": identity(new),
                                 "action": "EDIT", "fields": values})
            except KeyError as missing:
                pending.append({"resource": key, "needsMapping": str(missing)})
    return {"targetProjectId": mapping["PROJECT:2"], "changes": rows, "pending": pending, "conflicts": conflicts}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("source", "upgraded", "live", "mapping", "output"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args()
    if digest(args.source.read_bytes()) != BASE_SHA:
        parser.error("原包 SHA-256 不匹配")
    ids = json.loads(args.mapping.read_bytes())
    result = plan(Project(args.source), Project(args.upgraded), Project(args.live), ids.get("resourceIdMapping", ids))
    args.output.write_text(json.dumps(result, indent=2, ensure_ascii=False), encoding="utf8")
    print(f"待治理 {len(result['changes'])} 项，待映射 {len(result['pending'])} 项，现场冲突 {len(result['conflicts'])} 项")
