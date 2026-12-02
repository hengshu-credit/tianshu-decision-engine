"""为本机天枢 Elasticsearch 创建前缀受限的服务账号，重复执行时核对原凭据。"""
import argparse
import getpass
import re

from kibana_access import provision_standard_account
from log_replica_policy import client, reconcile


def provision(port, prefix, admin_password, app_password, *, role_only=False):
    if not 1 <= port <= 65535 or not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,62}", prefix):
        raise ValueError("请核对端口和索引前缀")
    user = prefix + "_logs"
    url = f"http://127.0.0.1:{port}"
    api = client(url, "elastic", admin_password)
    service_api = client(url, user, app_password)

    account = provision_standard_account(api, service_api, prefix, app_password)
    if not role_only:
        reconcile(api, prefix)
    return account


if __name__ == "__main__":
    args = argparse.ArgumentParser(description=__doc__)
    args.add_argument("--port", type=int, default=9200)
    args.add_argument("--prefix", default="tianshu")
    args.add_argument("--role-only", action="store_true", help="只配置服务账号和角色，保留现场副本策略")
    opt = args.parse_args()
    boot = getpass.getpass("elastic 当前密码：")
    secret = getpass.getpass("本前缀服务账号的密码（新建时设置，已有时核对）：")
    if len(secret) < 6:
        args.error("服务账号密码至少需要 6 个字符")
    print("服务账号已验证", provision(opt.port, opt.prefix, boot, secret, role_only=opt.role_only))
