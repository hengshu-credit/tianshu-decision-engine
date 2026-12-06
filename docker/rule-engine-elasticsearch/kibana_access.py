"""管理天枢标准日志服务账号，保留部署方自定义授权。"""
import re

from log_replica_policy import KINDS


DISCOVER_SETUP = [{"application": "kibana-.kibana", "resources": ["space:default"],
                   "privileges": ["feature_discover.all", "feature_indexPatterns.all"]}]


def normalize_role(role):
    # ES GET 会补齐默认值，索引名、权限名和空间名是集合。其它字段保留参与比对。
    defaults = {"run_as": [], "cluster": [], "metadata": {}, "applications": [],
                "transient_metadata": {"enabled": True}}
    result = {k: v for k, v in role.items() if k not in defaults or v != defaults[k]}
    for section, keys in (("indices", ("names", "privileges")), ("applications", ("resources", "privileges"))):
        if section in result:
            rules = []
            for grant in result[section]:
                rule = dict(grant)
                if section == "indices" and rule.get("allow_restricted_indices") is False:
                    del rule["allow_restricted_indices"]
                for key in keys:
                    if key in rule:
                        rule[key] = sorted(rule[key])
                rules.append(rule)
            result[section] = rules
    return result


def provision_standard_account(api, service_api, prefix, app_password, *, discover=False):
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,62}", prefix):
        raise ValueError("索引前缀无效")
    user, role = prefix + "_logs", prefix + "_log_access"
    index_names = [f"{prefix}-{kind}-v1-*" for kind in KINDS]
    privileges = ["manage", "index", "read"]
    definition = {"cluster": ["manage_index_templates"],
                  "indices": [{"names": index_names, "privileges": privileges}]}
    old_user = api("GET", "/_security/user/" + user, optional=True).get(user)
    if old_user is not None and (old_user.get("roles") != [role] or not old_user.get("enabled")):
        raise ValueError("同名用户的角色或启用状态与交付配置不符，请先核对")
    if old_user is not None and service_api("GET", "/_security/_authenticate").get("username") != user:
        raise RuntimeError("服务账号复核失败")
    old_role = api("GET", "/_security/role/" + role, optional=True).get(role)
    if old_role is not None:
        previous = normalize_role(old_role)
        if "applications" in previous:
            definition["applications"] = DISCOVER_SETUP
        # Only migrate documented standard roles, including the previous four-index writer.
        previous_names = [f"{prefix}-{kind}-v1-*" for kind in KINDS if kind != "operations"]
        standard_roles = [normalize_role({**definition, "indices": [{"names": names, "privileges": grants}]})
                          for names in (index_names, previous_names)
                          for grants in (privileges, ["create_index", "index", "read", "maintenance"])]
        if previous not in standard_roles:
            raise ValueError("同名角色已存在且授权不同，请先核对")
    if discover:
        definition["applications"] = DISCOVER_SETUP
    if old_role is None or previous != normalize_role(definition):
        api("PUT", "/_security/role/" + role, definition)
    if old_user is None:
        api("PUT", "/_security/user/" + user, {"password": app_password, "roles": [role]})
    if service_api("GET", "/_security/_authenticate").get("username") != user:
        raise RuntimeError("服务账号复核失败")
    return user
