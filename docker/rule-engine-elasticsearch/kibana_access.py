"""管理天枢标准日志服务账号，保留部署方自定义授权。"""
import re

from log_replica_policy import KINDS


DISCOVER_SETUP = [{"application": "kibana-.kibana", "resources": ["space:default"],
                   "privileges": ["feature_discover.all", "feature_indexPatterns.all"]}]


class AccessConfigurationError(ValueError):
    """部署参数错误，可向安装器返回由本工具编写的说明。"""


class AccessConflict(ValueError):
    """已有账户或角色与交付定义冲突。"""


class AccessDenied(ValueError):
    """既有凭据的权限不足。"""


class IdentityMismatch(RuntimeError):
    """认证结果的账号或角色与预期不同。"""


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


def writer_grant(prefix):
    return {"cluster": ["manage_index_templates"],
            "indices": [{"names": [f"{prefix}-{kind}-v1-*" for kind in KINDS],
                         "privileges": ["manage", "index", "read"]}]}


def validate_username(username):
    reserved = {"elastic", "kibana", "kibana_system", "logstash_system", "beats_system",
                "apm_system", "remote_monitoring_user", "_system", "_anonymous",
                "_has_privileges", "_privileges", "_password"}
    if not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", username) or username in reserved:
        raise AccessConfigurationError("请配置独立的有效账号，不能使用 ES 内置账号")


def validate_reader(username, password):
    if username or password:
        validate_username(username)
        if len(password) < 12:
            raise AccessConfigurationError('配置个人读者时需要有效的用户名和至少 12 位的密码')


def verify_account(service_api, username, role):
    identity = service_api("GET", "/_security/_authenticate")
    if identity.get("username") != username or identity.get("roles") != [role]:
        raise IdentityMismatch("服务账号复核失败，请核对密码和实际角色")


def provision_standard_account(api, service_api, prefix, app_password, *, discover=False, username=None):
    if not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,62}", prefix):
        raise AccessConfigurationError("索引前缀无效")
    user, role = username or prefix + "_logs", prefix + "_log_access"
    validate_username(user)
    definition = writer_grant(prefix)
    index_names = definition["indices"][0]["names"]
    privileges = definition["indices"][0]["privileges"]
    old_user = api("GET", "/_security/user/" + user, optional=True).get(user)
    if old_user is not None and (old_user.get("roles") != [role] or not old_user.get("enabled")):
        raise AccessConflict("同名用户的角色或启用状态与交付配置不符，请先核对")
    if old_user is not None:
        verify_account(service_api, user, role)
    elif len(app_password) < 6:
        raise AccessConfigurationError("新建 ES 写入账号的密码至少需要 6 个字符")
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
            raise AccessConflict("同名角色已存在且授权不同，请先核对")
    if discover:
        definition["applications"] = DISCOVER_SETUP
    if old_role is None or previous != normalize_role(definition):
        api("PUT", "/_security/role/" + role, definition)
    if old_user is None:
        api("PUT", "/_security/user/" + user, {"password": app_password, "roles": [role]})
    verify_account(service_api, user, role)
    return user


def reader_plan(api, prefix, username, password, service_api, *, operations=False):
    """先核对现有账号、密码和角色，再返回必要的写入操作。"""
    role = prefix + ('_operations_reader' if operations else '_log_reader')
    kinds = ('operations',) if operations else ('execution-log', 'runtime-call')
    names = [f'{prefix}-{kind}-v1-*' for kind in kinds]
    definition = {'indices': [{'names': names, 'privileges': ['read', 'view_index_metadata']}],
                  'applications': [{'application': 'kibana-.kibana', 'resources': ['space:default'],
                                    'privileges': ['feature_discover.read']}],
                  'metadata': {'managed_by': 'tianshu-discover'}}
    writes = []
    if username or password:
        user_path = '/_security/user/' + username
        user = api('GET', user_path, optional=True).get(username)
        if user is not None:
            if not user.get('enabled') or user.get('roles') != [role]:
                raise AccessConflict('同名账户已有其他授权或已停用，请管理员核对个人账户')
            verify_account(service_api, username, role)
        else:
            writes.append((user_path, {'password': password, 'roles': [role]}))
    path = '/_security/role/' + role
    existing = api('GET', path, optional=True).get(role)
    if existing is None:
        writes.insert(0, (path, definition))
    elif normalize_role(existing) != normalize_role(definition):
        purpose = '运维日志' if operations else '订单日志'
        raise AccessConflict('已有同名读者角色与部署范围不一致，请核对' + purpose + '读者角色')
    return writes
