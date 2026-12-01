"""Bind an existing HENGSHUCREDIT project's outbound connections through its engine.

The distributable project ZIP is public. Only this process combines the destination's
own export and the supplier's installation credentials, for one transactional import.
"""
import argparse
from copy import deepcopy
import getpass
from http.cookiejar import CookieJar
import io
import json
from pathlib import Path
import sys
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit, urlencode
from urllib.request import build_opener, HTTPRedirectHandler, HTTPCookieProcessor, ProxyHandler, Request
import uuid

from bind_project import profile
from project_archive import Project, encode, lookup

# The supplier exports separate keys for each protocol. Match their intended resource codes
# before using the source IDs consumed by bind_project.profile().
PROFILE_CODES = {
    "DATABASE:1": "HS_DEMO_INTERNAL_RO", "SFTP:1": "HS_PBOC_SFTP",
    "EXTERNAL_DATASOURCE:1": "HS_SRC_BLACK", "EXTERNAL_DATASOURCE:2": "HS_SRC_MULTI",
    "EXTERNAL_DATASOURCE:3": "HS_SRC_OVERDUE", "EXTERNAL_DATASOURCE:4": "HS_SRC_INCOME",
    "EXTERNAL_DATASOURCE:5": "HS_SRC_FRAUD", "EXTERNAL_DATASOURCE:6": "HS_SRC_CREDIT",
    "EXTERNAL_DATASOURCE:7": "HS_SRC_PBOC", "EXTERNAL_DATASOURCE:8": "HS_SRC_COURT",
    "EXTERNAL_API:8": "HS_API_MULTI", "EXTERNAL_API:6": "HS_API_FRAUD",
}
CONNECTION_FIELDS = {
    "DATABASE": ("dbType", "connectionMode", "databaseName", "jdbcParams", "driverClassName"),
    "SFTP": ("connectionMode", "basePath", "strictHostKeyChecking"),
    "EXTERNAL_DATASOURCE": ("protocol", "authType", "tokenCacheSeconds"),
    "EXTERNAL_API": ("endpointUrl", "requestMethod", "authMode"),
}


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Engine:
    def __init__(self, url):
        parsed = urlsplit(url)
        if not parsed.hostname or parsed.username or parsed.password or parsed.query or parsed.fragment:
            raise ValueError("请填写天枢站点地址")
        if parsed.scheme != "https" and not (parsed.scheme == "http" and parsed.hostname in
                                              ("localhost", "127.0.0.1", "::1")):
            raise ValueError("远程连接使用 HTTPS；同机可使用回环地址")
        self.base = url.rstrip("/") + "/api"
        self.http = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()), NoRedirect())

    def call(self, path, data=None, *, content_type="application/json", binary=False):
        req = Request(self.base + path, data=data, headers={"Content-Type": content_type})
        try:
            with self.http.open(req, timeout=300) as response:
                if binary and response.headers.get_content_type() == "application/zip":
                    return response.read()
                reply = json.load(response)
        except HTTPError as error:
            raise RuntimeError(f"{path.split('?')[0]} HTTP {error.code}") from None
        # Some validation messages include submitted values. Never log a private request or its detail.
        if not reply.get("success") or binary:
            raise RuntimeError(f"{path.split('?')[0]} 未成功，业务码 {reply.get('code')}，请通过控制台核对权限或迁移日志")
        return reply["data"]

    def transfer(self, operation, member, options):
        boundary = "ts-" + uuid.uuid4().hex
        data = (f'--{boundary}\r\nContent-Disposition: form-data; name="options"\r\n'
                'Content-Type: application/json\r\n\r\n').encode() + encode(options)
        data += (f'\r\n--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="connections.zip"\r\n'
                 'Content-Type: application/zip\r\n\r\n').encode() + member
        data += f"\r\n--{boundary}--\r\n".encode()
        return self.call("/rule/transfer/" + operation, data,
                         content_type="multipart/form-data; boundary=" + boundary)


def project_id(project):
    rows = [row["configuration"] for row in project.resources.values()
            if row["key"].startswith("PROJECT:") and row["configuration"].get("projectCode") == "HENGSHUCREDIT"]
    if len(rows) != 1:
        raise ValueError("需要唯一的衡枢真信项目")
    return rows[0]["id"]


def connections(source, live, installation, target):
    if project_id(live) != target or installation.get("tenant") != "demo":
        raise ValueError("目标项目或供应商机构与交付不符")
    owner = project_id(source)
    values = profile(installation, None)
    for key, code in PROFILE_CODES.items():
        src = source.resources[key]["configuration"]
        if (src.get("datasourceCode") or src.get("apiCode")) != code:
            raise ValueError("供应商绑定和源包资源不匹配：" + key)
    for key in ("db_ro", "sftp_password", "sftp_known_hosts", "fraud_sign_private", "fraud_encrypt_public",
                "multi", "black", "late", "income", "credit", "court", "pboc", "pboc_username"):
        if not isinstance(installation.get(key), str) or not installation[key].strip():
            raise ValueError("本机供应商凭据导出缺少必填项：" + key)
    types = ("DATABASE", "SFTP", "EXTERNAL_DATASOURCE", "EXTERNAL_API")
    datasource_ids = {r["configuration"]["id"] for r in live.resources.values()
                      if r["key"].startswith("EXTERNAL_DATASOURCE:")
                      and (r["configuration"].get("scope"), r["configuration"].get("projectId")) == ("PROJECT", target)}
    by_code = {}
    for row in live.resources.values():
        kind = row["key"].split(":")[0]
        if kind not in types:
            continue
        config = row["configuration"]
        if kind == "EXTERNAL_API":
            if config.get("datasourceId") not in datasource_ids:
                continue
            code = config["apiCode"]
        else:
            if (config.get("scope"), config.get("projectId")) != ("PROJECT", target):
                continue
            code = config["datasourceCode"]
        by_code.setdefault((kind, code), []).append(row)
    match = {}
    for kind in types:
        name = "apiCode" if kind == "EXTERNAL_API" else "datasourceCode"
        for key, row in source.resources.items():
            if key.split(":")[0] != kind:
                continue
            cfg = row["configuration"]
            if kind != "EXTERNAL_API" and (cfg.get("projectId"), cfg.get("scope")) != (owner, "PROJECT"):
                raise ValueError(f"包中含非项目级连接 {key}")
            candidates = by_code.get((kind, cfg[name]), [])
            if len(candidates) != 1 or candidates[0]["configuration"].get("status") != 1:
                raise ValueError(f"目标项目需有唯一且已启用的 {kind} {cfg[name]}")
            if kind == "EXTERNAL_API":
                parent = match["EXTERNAL_DATASOURCE:" + str(cfg["datasourceId"])]
                if candidates[0]["configuration"].get("datasourceId") != parent["configuration"]["id"]:
                    raise ValueError(f"{cfg[name]} 所属数据源与包内引用不符")
            match[key] = candidates[0]
    if [sum(k.startswith(t + ":") for k in match) for t in types] != [1, 1, 8, 8]:
        raise ValueError("衡枢真信项目包的连接清单不匹配")

    project_key = "PROJECT:" + str(target)
    selected = {project_key: deepcopy(live.resources[project_key])}
    labels = {}
    for key, target_row in match.items():
        row = deepcopy(target_row)
        kind = key.split(":")[0]
        incoming = source.resources[key]["configuration"]
        config = row["configuration"]
        for name in CONNECTION_FIELDS[kind]:
            if name in incoming:
                config[name] = incoming[name]
        obsolete = {"SFTP": ("privateKey", "passphrase"), "DATABASE": ("sshPassword", "sshPrivateKey", "sshPassphrase")}
        configured = config.get("_secretConfigured") or {}
        clear = [field for field in obsolete.get(kind, ()) if configured.get("/" + field)]
        if clear:
            config["clearCredentials"] = clear
        # Credential JSON columns store strings. Match the representation used by
        # TransferInstallationBindings so the approval and its frozen version have identical evidence.
        for field, value in values.get(key, {}).items():
            config[field] = encode(value).decode("utf-8") if isinstance(value, dict) else value
        if kind == "EXTERNAL_API":
            if key not in values:
                config["authApiConfig"] = "{}"
            row["references"] = [ref for ref in row["references"] if ref["path"].split("/")[1] != "authApiConfig"]
        if kind == "EXTERNAL_DATASOURCE":
            row["references"] = [ref for ref in row["references"] if ref["path"].split("/")[1] != "authConfig"]
        selected[row["key"]] = row
        labels[row["key"]] = incoming.get("apiCode") or incoming["datasourceCode"]
    bound = {}
    fields = {}
    for row in selected.values():
        row["pageSettings"] = []
        for ref in row["references"]:
            dep = ref["targetKey"]
            if dep in selected:
                continue
            if ref.get("external") or dep not in live.resources:
                raise ValueError(f"现场导出缺少明确的上游资源 {dep}")
            ref["external"] = True
            bound[dep] = live.resources[dep]["configuration"]["id"]
            if ref.get("childPath"):
                fields["|".join((row["key"], ref["path"], dep, ref["childPath"]))] = int(
                    lookup(live.resources[dep]["configuration"], ref["childPath"]))
    live.resources = selected
    live.entries = {}
    live.manifest["metadata"]["roots"] = sorted(labels)
    return live.build(), {"targetScope": "PROJECT", "targetProjectId": target, "createProject": False,
                          "resourcePolicy": "OVERWRITE", "resourceBindings": bound, "fieldBindings": fields}, labels


def switch(engine, member, installation, target, apply):
    if target is None:
        result = engine.call("/rule/project/options?" + urlencode({"keyword": "HENGSHUCREDIT", "pageSize": 100}))
        matches = [r for r in result["records"] if r.get("projectCode") == "HENGSHUCREDIT"]
        if len(matches) != 1:
            raise ValueError("未找到唯一的现场衡枢真信项目，请核对权限或使用 --project-id 指定")
        target = matches[0]["id"]
    print(f"核对 HENGSHUCREDIT 目标项目 ID {target} 的生效配置…", flush=True)
    raw = engine.call("/rule/transfer/export", encode([{"resourceType": "PROJECT", "resourceId": target}]), binary=True)
    private, options, labels = connections(Project(member), Project(io.BytesIO(raw)), installation, target)
    pre = engine.transfer("preview/options", private, options)
    conflicts = {r["resourceKey"]: r for r in pre["conflicts"]}
    for key, code in labels.items():
        conflict = conflicts.get(key, {})
        if conflict.get("existingResourceKey") != key or conflict.get("recommendedAction") not in ("OVERWRITE", "REUSE"):
            raise ValueError(f"无法确认原资源 ID，停止切换：{key} {code}")
        print(f"{key}  {code}")
    if not apply:
        print("预检完成；加 --apply 提交上述 18 个连接的更新。")
        return
    if "overwriteCandidates" in pre:
        selected = {}
        for item in pre["overwriteCandidates"]:
            key = item["sourceKey"]
            if key not in labels or item["targetKey"] != key:
                raise ValueError("预检包含指定连接以外的覆盖项，请核对迁移清单")
            selected[key] = item["token"]
        options["overwriteSelection"] = selected
    print("预检通过，正在提交连接更新…", flush=True)
    result = engine.transfer("import", private, options)
    updated = {r["sourceKey"]: r for r in result["resources"] if r["sourceKey"] in labels}
    if set(updated) != set(labels) or any(r["status"] not in ("OVERWRITTEN", "REUSED")
            or str(r["targetId"]) != key.split(":")[1] for key, r in updated.items()):
        raise RuntimeError("服务已响应，请核对迁移日志内的目标资源 ID")
    print("已核对 18 个连接的原资源 ID。正在通过引擎测试 MySQL 和 SFTP…", flush=True)
    for kind, module in (("DATABASE", "database"), ("SFTP", "sftp")):
        key = next(key for key in labels if key.startswith(kind + ":"))
        engine.call(f"/rule/{module}/{updated[key]['targetId']}/test", b"{}")
    print("MySQL 和 SFTP 测试成功。请在离线迁移页面导入配套项目合集并恢复发布。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="在已有 HENGSHUCREDIT 项目切换供应商连接。默认仅预检。")
    parser.add_argument("--engine", required=True, help="天枢 web 入口，如 https://rule.example.com")
    parser.add_argument("--username", required=True, help="有对应项目导入及审批权限的控制台账号")
    parser.add_argument("--project-id", type=int, help="现场衡枢真信项目 ID，默认按编码查找")
    parser.add_argument("--supplier", required=True, help="本次安装导出的 demo.json 路径；- 表示由供应商管道输入")
    parser.add_argument("--member", type=Path, default=Path(__file__).with_name("HENGSHUCREDIT.zip"))
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    try:
        installation = json.loads(sys.stdin.buffer.read() if args.supplier == "-" else Path(args.supplier).read_bytes())
        server = Engine(args.engine)
        server.call("/auth/console/login", encode({"username": args.username, "password": getpass.getpass("天枢控制台密码：")}))
        switch(server, args.member, installation, args.project_id, args.apply)
    except (OSError, ValueError, RuntimeError, KeyError, URLError) as error:
        sys.exit(str(error))
