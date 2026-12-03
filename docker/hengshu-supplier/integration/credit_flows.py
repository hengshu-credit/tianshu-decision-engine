"""Build the three compact, editable HENGSHUCREDIT decision flows from the demo's original actions."""

import json
from pathlib import Path
from uuid import NAMESPACE_URL, uuid5

from project_archive import digest, encode, lookup


FLOW_CODES = {"CREDIT_ADMISSION", "CREDIT_ADMISSION_PLUS", "CREDIT_WHITELIST"}
MODEL_PATH = "/content/modelJson/@json"
GROUPS = (
    ("基础准入与反欺诈", ("基础准入", "内部反欺诈", "外部反欺诈")),
    ("多头与收入核验", ("多头筛查", "收入核验")),
    ("评分与征信准入", ("外部评分", "异步征信准入")),
)
PRICING = ("额度授信交叉表", "期数交叉表", "利率定价决策树", "确认授信通过")
FOLLOW_UP = ("授信结论分层", "复核周期交叉表", "贷后跟踪评分", "贷后复核动作")


def check_original_routes(old, nodes, code, result):
    # The legacy builder also accepts user exports. Only regroup the known workflow.
    stages = [name for _, group in GROUPS for name in group]
    route = ["开始", "初始化决策结果、额度、利率和期数"]
    branches = []
    reject_edges = set()
    empty = []
    for name in stages:
        route.append(name)
        if code != "CREDIT_WHITELIST":
            gate, exit_node = name + "结果", name + "拒绝返回"
            route.append(gate)
            reject_edges.add((gate, exit_node))
            branches.extend(((gate, exit_node), (exit_node, FOLLOW_UP[0])))
            empty.extend((gate, exit_node))
    route.extend((*PRICING, "授信结果返回"))
    if code != "CREDIT_WHITELIST":
        empty.append("授信结果返回")
        route.extend(FOLLOW_UP)
        if code == "CREDIT_ADMISSION_PLUS":
            route.extend(("核对最终授信额度", "额度是否非正"))
            branches.extend((("额度是否非正", "额度非正，拒绝并清零"), ("额度是否非正", "是否已通过审批"),
                             ("是否已通过审批", "通过件额度加 1000"), ("是否已通过审批", "返回最终授信结论"),
                             ("通过件额度加 1000", "返回最终授信结论"), ("额度非正，拒绝并清零", "返回最终授信结论")))
        else:
            route.append("返回最终授信结论")
    names = {node["id"]: node["name"] for node in old["nodes"]}
    edges = {(names[e["source"]], names[e["target"]]): e for e in old["edges"]}
    expected = set(zip(route, route[1:])) | set(branches)
    if (edges.keys() != expected or len(edges) != len(old["edges"])
            or len(nodes) != len(old["nodes"]) or nodes.keys() != {n for endpoints in expected for n in endpoints}
            or any(nodes[n].get("actionData") or nodes[n].get("qlExpressScript") for n in empty)):
        raise ValueError(f"{code} 流程包含定制动作或连线，请保留现场配置并人工合并")
    for pair, edge in edges.items():
        if pair in reject_edges:
            leaf = {"type": "leaf", "leftOperand": result, "operator": "==",
                    "rightOperand": {"kind": "LITERAL", "value": "1", "valueType": "STRING"}}
            if edge.get("conditionConfig") != {"type": "group", "op": "AND", "children": [leaf]}:
                raise ValueError(f"{code} 的 {pair[0]} 拒绝条件已定制，请人工合并")
        elif pair[0] not in ("额度是否非正", "是否已通过审批") and (
                edge.get("conditionConfig") or edge.get("conditionExpression")):
            raise ValueError(f"{code} 的 {pair[0]} 存在定制分支条件，请人工合并")


def relocate_references(row, old, new, key):
    # Source action/operand objects are reused in their new parents (and on both graph surfaces).
    # Carry their exact portable target, child-field and frozen-version bindings to every new path.
    preserved = []
    pointers = {}
    for ref in row[key]:
        if not ref["path"].startswith(MODEL_PATH + "/"):
            preserved.append(ref)
            continue
        parent, field = ref["path"][len(MODEL_PATH):].rsplit("/", 1)
        pointers[id(lookup(old, parent)), field] = ref

    def collect(obj, path):
        for name, value in (obj.items() if isinstance(obj, dict) else enumerate(obj)):
            child = path + "/" + str(name)
            ref = pointers.get((id(obj), str(name)))
            if ref:
                preserved.append(dict(ref, path=child))
            if isinstance(value, (dict, list)):
                collect(value, child)

    collect(new, MODEL_PATH)
    row[key] = preserved


def connect(graph, src, dst, original=None):
    node_id, target_id = src["id"], dst["id"]
    edge = dict(original or {}, source=node_id, target=target_id)
    edge.setdefault("id", str(uuid5(NAMESPACE_URL, node_id + "/" + target_id)))
    edge.setdefault("name", "")
    edge.setdefault("conditionConfig", None)
    edge.setdefault("conditionExpression", "")
    edge.setdefault("priority", 10)
    graph["edges"].append(edge)

    sx, sy, tx, ty = src["x"], src["y"], dst["x"], dst["y"]
    # The only diagonal pair is the approved increase returning around the outer corner.
    start_side = (2 if sy < ty else 0) if sy != ty else (1 if sx < tx else 3)
    end_side = (3 if sx < tx else 1) if sx != tx else (0 if sy < ty else 2)

    def anchor(node, side):
        props = node["properties"]
        dx = (0, props["width"] / 2, 0, -props["width"] / 2)[side]
        dy = (-props["height"] / 2, 0, props["height"] / 2, 0)[side]
        return {"x": node["x"] + dx, "y": node["y"] + dy}

    a, b = anchor(src, start_side), anchor(dst, end_side)
    points = [a, {"x": a["x"], "y": b["y"]}, b] if sx != tx and sy != ty else [a, b]
    view = dict(id=edge["id"], type="polyline", sourceNodeId=node_id, targetNodeId=target_id,
                sourceAnchorId=f"{node_id}_{start_side}", targetAnchorId=f"{target_id}_{end_side}",
                startPoint=a, endPoint=b, pointsList=points,
                properties=dict(conditionConfig=edge["conditionConfig"], conditionName=edge["name"],
                                conditionExpr=edge["conditionExpression"], priority=edge["priority"]))
    if edge["name"]:
        # Keep branch names beside vertical segments and above horizontal ones.
        start, end = max(zip(points, points[1:]), key=lambda pair:
                         abs(pair[0]["x"] - pair[1]["x"]) + abs(pair[0]["y"] - pair[1]["y"]))
        x, y = (start["x"] + end["x"]) / 2, (start["y"] + end["y"]) / 2
        if start["x"] == end["x"]:
            x += len(edge["name"]) * 6 + 8
        else:
            y -= 12
        view["text"] = dict(value=edge["name"], x=x, y=y)
    graph["logicflow"]["edges"].append(view)


def compact_credit_flow(row):
    cfg = row["configuration"]
    content = cfg["content"]
    old = json.loads(content["modelJson"])
    nodes = {node["name"]: node for node in old["nodes"]}
    if GROUPS[0][0] in nodes:
        return False
    views = {node["id"]: node for node in old["logicflow"]["nodes"]}
    original_edges = {(edge["source"], edge["target"]): edge for edge in old["edges"]}
    graph = dict(old, nodes=[], edges=[], logicflow={"nodes": [], "edges": []})
    whitelist = cfg["ruleCode"] == "CREDIT_WHITELIST"

    def place(original, col, line, name=None, actions=None):
        node = nodes[original]
        # LogicFlow snaps node centers to its 20px grid when opening the saved graph.
        x, y = 120 + col * 220, 80 + line * 120
        label = name or original
        actions = node["actionData"] if actions is None else actions
        graph["nodes"].append(dict(node, name=label, x=x, y=y, actionData=actions))
        view = views[node["id"]]
        placed = dict(view, x=x, y=y, properties=dict(view["properties"], nodeName=label, actionData=actions))
        graph["logicflow"]["nodes"].append(placed)
        return placed

    initialized = nodes["初始化决策结果、额度、利率和期数"]["actionData"]
    result = initialized[0]["targetOperand"]
    check_original_routes(old, nodes, cfg["ruleCode"], result)

    def unless_rejected(actions):
        return {"type": "if-block", "branches": [
            {"type": "if", "leftOperand": result, "operator": "!=",
             "rightOperand": {"kind": "LITERAL", "value": "1", "valueType": "STRING"}, "actions": actions}]}

    chain = [place("开始", 0, 0), place("初始化决策结果、额度、利率和期数", 1, 0, "初始化授信结果")]
    for (label, members), (col, line) in zip(GROUPS, ((2, 0), (3, 0), (3, 1))):
        actions = []
        for name in members:
            stage = nodes[name]["actionData"]
            # Each original gateway runs after an entire stage, including both calls in 多头筛查.
            if not whitelist and name != "基础准入":
                actions.append(unless_rejected(stage))
            else:
                actions.extend(stage)
        chain.append(place(members[0], col, line, label, actions))
    pricing = [action for name in PRICING for action in nodes[name]["actionData"]]
    chain.append(place(PRICING[0], 2, 1, "授信额度、期数与定价",
                       pricing if whitelist else [unless_rejected(pricing)]))
    if whitelist:
        chain.append(place("授信结果返回", 1, 1))
    else:
        follow = [action for name in FOLLOW_UP for action in nodes[name]["actionData"]]
        chain.append(place(FOLLOW_UP[0], 1, 1, "授信分层与贷后复核", follow))
        if cfg["ruleCode"] == "CREDIT_ADMISSION_PLUS":
            chain.append(place("核对最终授信额度", 0, 1))
            guard = place("额度是否非正", 0, 2, "额度非正")
            chain.append(guard)
            denied = place("额度非正，拒绝并清零", 0, 3)
            allowed = place("是否已通过审批", 1, 2, "审批通过")
            increase = place("通过件额度加 1000", 2, 2)
            end = place("返回最终授信结论", 1, 3)
            for src, dst in ((guard, denied), (guard, allowed), (allowed, increase), (allowed, end),
                             (denied, end), (increase, end)):
                connect(graph, src, dst, original_edges[src["id"], dst["id"]])
        else:
            chain.append(place("返回最终授信结论", 0, 1))
    for src, dst in zip(chain, chain[1:]):
        connect(graph, src, dst)
    for key in ("references", "versionReferences"):
        relocate_references(row, old, graph, key)
    content["modelJson"] = encode(graph).decode()
    content["compileStatus"] = 0
    for key in ("compiledScript", "compileMessage", "compileTime", "compiledType"):
        content.pop(key, None)
    return True


def compact_credit_flows(rows):
    return {key for key, row in rows.items() if key.startswith("RULE:")
            and row["configuration"]["ruleCode"] in FLOW_CODES and compact_credit_flow(row)}


def pricing_geometry_digest(visual):
    # Resource IDs are rebound during import, but drawing IDs are stable. Ignore
    # business properties and JSON object/array ordering when matching the seed.
    nodes = [dict(id=n["id"], type=n.get("type"), x=n.get("x"), y=n.get("y"), text=n.get("text"),
                  **{k: n.get("properties", {}).get(k) for k in ("nodeName", "width", "height")})
             for n in visual.get("nodes", [])]
    edges = [{k: v for k, v in e.items() if k != "properties"} |
             {"edgeLineType": e.get("properties", {}).get("edgeLineType")} for e in visual.get("edges", [])]
    return digest(encode([sorted(items, key=lambda item: item["id"]) for items in (nodes, edges)]))


def update_pricing_layout(rows):
    changes = set()
    for key, row in rows.items():
        cfg = row["configuration"]
        if not key.startswith("RULE:") or cfg.get("ruleCode") != "LLDJ" or cfg.get("modelType") != "TREE":
            continue
        content = cfg["content"]
        graph = json.loads(content["modelJson"])
        visual = graph.get("logicflow")
        if not isinstance(visual, dict) or not all(isinstance(visual.get(k), list) for k in ("nodes", "edges")):
            continue
        template = json.loads(Path(__file__).with_name("pricing_layout.json").read_bytes())
        if graph.get("defaultEdgeLineType", "polyline") != "polyline" or pricing_geometry_digest(visual) != template["originalGeometryDigest"]:
            continue
        positions = {n["id"]: (n["x"], n["y"]) for n in visual["nodes"]}
        business_nodes = graph.get("nodes")
        if not isinstance(business_nodes, list) or len(business_nodes) != len(positions):
            continue
        if {n.get("id"): (n.get("x"), n.get("y")) for n in business_nodes} != positions:
            continue
        for n in graph["nodes"] + visual["nodes"]:
            n["x"], n["y"] = template["nodes"][n["id"]]
        for edge in visual["edges"]:
            layout = template["edges"][edge["id"]]
            source, target = layout["ports"]
            edge["sourceAnchorId"] = f'{edge["sourceNodeId"]}_{source}'
            edge["targetAnchorId"] = f'{edge["targetNodeId"]}_{target}'
            points = [{"x": x, "y": y} for x, y in layout["points"]]
            edge.update(startPoint=points[0], endPoint=points[-1], pointsList=points)
            if "label" in layout:
                edge["text"]["x"], edge["text"]["y"] = layout["label"]
        content["modelJson"] = encode(graph).decode()
        changes.add(key)
    return changes
