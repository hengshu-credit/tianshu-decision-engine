"""Prepare one installation-only profile for the actual project ZIP digest."""

import argparse
import base64
import json
import os
from pathlib import Path
import secrets
import tempfile

from project_archive import digest, encode


def literal(value):
    return {"kind": "LITERAL", "valueType": "STRING", "value": value}


def token(url, body, *, headers=None, cookie=False):
    return {"tokenUrl": url, "method": "POST", "contentType": "application/json",
            "headers": {k: literal(v) for k, v in (headers or {}).items()},
            "body": {k: literal(v) for k, v in body.items()},
            "tokenPath": "body.cookie" if cookie else "body.access_token", "expiresInPath": "body.expires_in",
            "tokenPlacement": "HEADER", "tokenHeaderName": "Cookie" if cookie else "Authorization",
            "tokenPrefix": "" if cookie else "Bearer ", "nullPolicy": "FAIL"}


def script_vars(values):
    return {"scriptVariables": [{"name": k, "value": literal(v), "sensitive": True} for k, v in values.items()]}


def profile(state, api_key):
    if "db_ro" not in state:
        raise ValueError("请导出该部署默认机构的完整凭据（含演示只读库账号）")
    if state["db_database"] != "hengshu_demo":
        raise ValueError("数据库名称必须与迁移包声明的 hengshu_demo 一致")
    params = "useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true"
    jdbc = f"jdbc:mysql://{state['db_host']}:{state['db_port']}/{state['db_database']}?{params}"
    result = {
        "PROJECT:2": {"CREDIT_HTTP": {"secret": api_key}},
        "DATABASE:1": {"host": state["db_host"], "port": state["db_port"], "jdbcUrl": jdbc,
                       "username": state["db_username"], "password": state["db_ro"]},
        "SFTP:1": {"host": state["sftp_host"], "port": state["sftp_port"], "username": state["sftp_username"],
                   "password": state["sftp_password"], "knownHosts": state["sftp_known_hosts"]},
        "EXTERNAL_API:8": {"authApiConfig": script_vars({"signKey": state["multi"]})},
        "EXTERNAL_API:6": {"authApiConfig": script_vars({"tenant": state["tenant"],
                                "signKey": state["fraud_sign_private"], "encryptKey": state["fraud_encrypt_public"]})},
    }
    basic = base64.b64encode(f"{state['pboc_username']}:{state['pboc']}".encode()).decode()
    auth = {
        1: {"token": literal(state["black"]), "nullPolicy": "FAIL"},
        2: {},
        3: {"name": "X-Supplier-Key", "value": literal(state["late"]), "location": "HEADER", "nullPolicy": "FAIL"},
        4: token("/oauth/token", {"grant_type": "client_credentials", "client_id": "income_client",
                                  "client_secret": state["income"]}),
        5: {},
        6: token("/credit/login", {"username": "credit_client", "password": state["credit"]}, cookie=True),
        7: token("/pboc/auth", {}, headers={"Authorization": "Basic " + basic}),
        8: {"username": literal("court_client"), "password": literal(state["court"]), "nullPolicy": "FAIL"},
    }
    for num, settings in auth.items():
        result[f"EXTERNAL_DATASOURCE:{num}"] = {"baseUrl": state["http_url"], "authConfig": settings}
    return result


def prepare(member, state_path, output):
    from project_archive import Project
    # Match both the shape and identity of the package before binding installation credentials.
    project = Project(member)
    if (project.resources["PROJECT:2"]["configuration"]["projectCode"] != "HENGSHUCREDIT"
        or project.resources["EXTERNAL_API:7"]["configuration"]["executionConfig"]["steps"][-1]["id"] != "score"):
        raise ValueError("请使用本次生成的衡枢项目子包")
    state = json.loads(Path(state_path).read_text(encoding="utf-8-sig"))
    member_digest = digest(Path(member).read_bytes())
    output = Path(output)
    output.mkdir(mode=0o700, parents=True, exist_ok=True)
    file = output / (member_digest + ".json")
    # A re-bind must preserve the site-specific inbound API key used by credit decision callers.
    while True:
        existing = file.is_file()
        prior = file.read_bytes() if existing else None
        api_key = json.loads(prior)["PROJECT:2"]["CREDIT_HTTP"]["secret"] if existing else secrets.token_urlsafe(32)
        data = encode(profile(state, api_key))
        if data == prior:
            return file
        fd, temp = tempfile.mkstemp(dir=output)
        try:
            with os.fdopen(fd, "wb") as stream:
                stream.write(data)
            if existing:
                os.replace(temp, file)
            else:
                try:
                    os.link(temp, file)
                except FileExistsError:
                    # Another first-time bind won. Use that installation's generated inbound key.
                    continue
            return file
        finally:
            Path(temp).unlink(missing_ok=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("member", type=Path, help="HENGSHUCREDIT.zip 项目子包")
    parser.add_argument("state", type=Path, help="供应商 /app/export-bindings 的私有输出")
    parser.add_argument("output", type=Path, help="挂入 server 的私有绑定目录")
    args = parser.parse_args()
    print(prepare(args.member, args.state, args.output))
