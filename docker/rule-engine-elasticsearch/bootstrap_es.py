"""按本安装的 env 核对 Elasticsearch 服务账号和读者权限。"""
import argparse
import errno
import os
import re
import socket
import ssl
import sys
import time
import urllib.error
import urllib.parse

from kibana_access import (AccessConfigurationError, AccessConflict, AccessDenied, IdentityMismatch,
                           provision_standard_account, reader_plan, validate_reader, validate_username,
                           verify_account, writer_grant)
from log_replica_policy import EsHttpError, client


class EsUnavailable(RuntimeError):
    """尚未连接到就绪的 ES，未开始授权。"""


def managed_url(env):
    mode = env.get('MANAGED', 'auto').lower()
    if mode not in ('true', 'false', 'auto'):
        raise AccessConfigurationError('自动授权模式需为 true、false 或 auto')
    if mode == 'false':
        return None
    url = env.get('ES_URL', 'http://elasticsearch:9200')
    try:
        address = urllib.parse.urlsplit(url)
        port = address.port or (443 if address.scheme == 'https' else 80)
    except ValueError:
        raise AccessConfigurationError('ES 地址或端口格式无效，请核对服务地址') from None
    if (not address.hostname or address.scheme not in ('https', 'http') or address.username is not None
            or address.query or address.fragment or any(c.isspace() for c in url)):
        raise AccessConfigurationError('请配置有效 ES 地址，不得包含凭据、查询串或片段')
    bundled = (address.scheme == 'http' and address.path in ('', '/') and (
        (address.hostname == 'elasticsearch' and port == 9200)
        or (address.hostname in ('127.0.0.1', 'localhost', '::1')
            and str(port) == env.get('HOST_PORT', '9200'))))
    if mode == 'auto' and not bundled:
        return None
    if not bundled and address.scheme != 'https':
        raise AccessConfigurationError('远程自动授权需要受信任的 HTTPS 地址')
    if not env.get('BOOTSTRAP_PASSWORD'):
        if mode == 'auto':
            return None
        raise AccessConfigurationError('显式启用自动授权时需要配置 ELASTICSEARCH_BOOTSTRAP_PASSWORD')
    return 'http://elasticsearch:9200' if bundled else url.rstrip('/')


def credential_client(label, url, username, password, ca, **options):
    api = client(url, username, password, ca, **options)

    def request(*args, **kwargs):
        try:
            return api(*args, **kwargs)
        except EsHttpError as error:
            # 只标记发生拒绝的凭据用途，诊断中不包含用户名、URL 或提交的内容。
            error.credential = label
            raise

    return request


def connect_admin(api):
    deadline = time.monotonic() + 60
    retries_401 = 4
    while True:
        try:
            if api('GET', '/_security/_authenticate').get('username') != 'elastic':
                raise IdentityMismatch('ES 管理员身份复核失败')
            return
        except (OSError, EsHttpError) as error:
            # ES 重启初期 security 索引尚在恢复，即使正确的原密码也可能短暂返回 401。
            # 持续拒绝是配置错误，必须硬失败，不能按暂时离线放行安装。
            if isinstance(error, EsHttpError) and error.status == 401 and retries_401:
                retries_401 -= 1
                time.sleep(2)
                continue
            cause = error.reason if isinstance(error, urllib.error.URLError) else error
            temporary = (isinstance(cause, (ConnectionError, TimeoutError, socket.gaierror))
                         or isinstance(cause, OSError) and cause.errno in (errno.ENETUNREACH, errno.EHOSTUNREACH)
                         or isinstance(error, EsHttpError) and error.status in (429, 502, 503, 504))
            if isinstance(cause, ssl.SSLError) or not temporary:
                raise
            if time.monotonic() >= deadline:
                raise EsUnavailable('暂时无法连接到就绪的 Elasticsearch，尚未执行授权') from None
            time.sleep(2)


def check_external_writer(service, prefix):
    grant = writer_grant(prefix)
    required = {'cluster': grant['cluster'], 'index': grant['indices']}
    if service('POST', '/_security/user/_has_privileges', required).get('has_all_requested') is not True:
        raise AccessDenied('部署方管理的写入凭据缺少日志模板或五类索引权限，请核对 ROLE 或 API Key')
    print('已验证自管写入凭据的模板和五类索引权限。')


def prepare_writer(env, api, url, prefix, discover):
    ca = env.get('CA_FILE') or None
    key = env.get('WRITER_API_KEY', '')
    if key:
        check_external_writer(credential_client('WRITER', url, '', '', ca, api_key=key), prefix)
        return
    username, password = env.get('WRITER_USERNAME', ''), env.get('WRITER_PASSWORD', '')
    service = credential_client('WRITER', url, username, password, ca)
    if username != prefix + '_logs':
        existing = api('GET', '/_security/user/' + username, optional=True).get(username)
        if existing is not None and not existing.get('enabled'):
            raise AccessConflict('写入账号已停用，请核对部署配置')
        if existing is None or existing.get('roles') != [prefix + '_log_access']:
            # 原生用户 API 不返回 LDAP、文件等 realm 的账户。已使用这类账号时只核对权限。
            try:
                identity = service('GET', '/_security/_authenticate')
            except EsHttpError as error:
                if existing is not None or error.status != 401:
                    raise
            else:
                if identity.get('username') != username or 'superuser' in identity.get('roles', []):
                    raise AccessConfigurationError('请配置独立的非管理员写入身份')
                check_external_writer(service, prefix)
                return
    provision_standard_account(api, service, prefix, password, discover=discover, username=username)


def prepare_access(env, url, *, discover=False, before_writes=None):
    prefix = env.get('INDEX_PREFIX', 'tianshu')
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,62}', prefix):
        raise AccessConfigurationError('索引前缀无效')
    reader_configs = [(env.get(kind + '_USERNAME', ''), env.get(kind + '_PASSWORD', ''), operations)
                      for kind, operations in [('READER', False), ('OPERATIONS_READER', True)]]
    for username, password, _ in reader_configs:
        validate_reader(username, password)
    names = [username for username, _, _ in reader_configs]
    # Kibana 单独启动也要能准备服务令牌和人员角色。
    needs_writer = (not discover or env.get('SEARCH_ENABLED', 'false').lower() == 'true'
                    or any(env.get(key) for key in ('WRITER_API_KEY', 'WRITER_USERNAME', 'WRITER_PASSWORD')))
    if needs_writer and not env.get('WRITER_API_KEY'):
        username = env.get('WRITER_USERNAME', '')
        if not username or not env.get('WRITER_PASSWORD'):
            raise AccessConfigurationError('请配置 RULE_SEARCH_USERNAME 和 RULE_SEARCH_PASSWORD，或提供已有 RULE_SEARCH_API_KEY')
        validate_username(username)
        names.append(username)
    assigned = [name for name in names if name]
    if len(set(assigned)) != len(assigned):
        raise AccessConfigurationError('服务写入、订单读者、运维读者必须使用独立账号')

    ca = env.get('CA_FILE') or None
    api = credential_client('ADMIN', url, 'elastic', env['BOOTSTRAP_PASSWORD'], ca)
    connect_admin(api)
    if before_writes is not None:
        before_writes()
    deadline = time.monotonic() + 60
    while True:
        try:
            provision_access(env, api, url, prefix, reader_configs, needs_writer, discover)
            return api
        except EsHttpError as error:
            if error.status != 503 or time.monotonic() >= deadline:
                raise
            # Re-read existing roles and users after 503. A previous write may have succeeded.
            # Keep errors in this phase separate from the pre-authorization availability check.
            time.sleep(2)


def provision_access(env, api, url, prefix, reader_configs, needs_writer, discover):
    ca = env.get('CA_FILE') or None
    plans = []
    for username, password, operations in reader_configs:
        label = 'OPERATIONS_READER' if operations else 'READER'
        identity = credential_client(label, url, username, password, ca) if username else None
        writes = reader_plan(api, prefix, username, password, identity, operations=operations)
        plans.append((writes, identity, username, prefix + ('_operations_reader' if operations else '_log_reader')))
    if needs_writer:
        needs_discover = discover or env.get('DISCOVER_SETUP', '').lower() == 'true'
        setup_user = env.get('SETUP_USERNAME', '')
        writer_is_setup_user = (env.get('HAS_SETUP_KEY', '').lower() != 'true'
                                and (not setup_user or setup_user == env.get('WRITER_USERNAME')))
        prepare_writer(env, api, url, prefix, needs_discover and writer_is_setup_user)
    for writes, identity, username, role in plans:
        for path, definition in writes:
            api('PUT', path, definition)
        if username:
            verify_account(identity, username, role)


def main():
    env = os.environ
    if env.get('SEARCH_ENABLED', 'false').lower() != 'true':
        print('ES 检索已关闭，跳过日志授权。')
        return
    url = managed_url(env)
    if url is None:
        if (env.get('MANAGED', 'auto').lower() != 'false' and not env.get('WRITER_API_KEY')
                and not (env.get('WRITER_USERNAME') and env.get('WRITER_PASSWORD'))):
            raise AccessConfigurationError('ES 检索需要 RULE_SEARCH_USERNAME 和 RULE_SEARCH_PASSWORD，或已有 RULE_SEARCH_API_KEY')
        print('当前 ES 授权由部署方管理，已跳过写入凭据和读者角色核对。')
        return
    prepare_access(env, url)
    print('ES 日志写入授权及两类读者角色已核对。')


def diagnostic(error):
    if isinstance(error, EsHttpError):
        if error.status == 401:
            settings = {'ADMIN': 'ELASTICSEARCH_BOOTSTRAP_PASSWORD',
                        'WRITER': 'RULE_SEARCH_PASSWORD 或 RULE_SEARCH_API_KEY',
                        'READER': 'KIBANA_READER_PASSWORD',
                        'OPERATIONS_READER': 'KIBANA_OPERATIONS_READER_PASSWORD'}
            label = getattr(error, 'credential', None)
            if label in settings:
                return label + '_CREDENTIALS', 'ES 拒绝认证（HTTP 401），请核对 ' + settings[label]
        if error.status == 403:
            return 'PERMISSION', 'ES 拒绝执行所需的 Security API 操作（HTTP 403）'
        if error.status == 503:
            return 'RESPONSE', 'ES Security API 持续返回 HTTP 503，请检查集群健康、安全索引主分片及磁盘空间'
        return 'RESPONSE', f'ES Security API 返回 HTTP {error.status:d}，请查看集群日志'
    if isinstance(error, (AccessConflict, IdentityMismatch)):
        return 'CONFLICT', str(error)
    if isinstance(error, AccessDenied):
        return 'PERMISSION', str(error)
    if isinstance(error, AccessConfigurationError):
        return 'CONFIG', str(error)
    cause = error.reason if isinstance(error, urllib.error.URLError) else error
    if isinstance(cause, ssl.SSLError):
        return 'TLS', 'ES TLS 握手或证书校验失败，请核对主机名和受信 CA'
    if isinstance(cause, (FileNotFoundError, PermissionError)):
        return 'CA_FILE', '请核对已挂载的 CA 文件及引导容器的文件访问权限'
    if isinstance(cause, OSError):
        return 'NETWORK', 'ES 请求连接失败，请核对容器网络和 ES 运行状态'
    # URL 解析、TLS 库、异常响应等原始异常可能含现场配置或远端返回文本。
    return 'RESPONSE', 'ES 引导未完成，请核对端点格式和 ES 服务端日志'


def run_authorization(action, *, retry_unavailable=False):
    delay = 10
    while True:
        try:
            action()
            return 0
        except EsUnavailable:
            if not retry_unavailable:
                print('TIANSHU_ES_AUTH_ERROR [NETWORK] 暂时无法连接到就绪的 Elasticsearch，尚未执行授权',
                      file=sys.stderr)
                return 75
            print(f'Elasticsearch 尚未就绪，{delay} 秒后自动重试授权。', file=sys.stderr, flush=True)
            time.sleep(delay)
            delay = min(delay * 2, 300)
        except Exception as error:
            code, detail = diagnostic(error)
            print(f'TIANSHU_ES_AUTH_ERROR [{code}] {detail}', file=sys.stderr)
            return 1


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--retry-unavailable', action='store_true', help='ES 暂不可达时在后台退避重试')
    sys.exit(run_authorization(main, retry_unavailable=parser.parse_args().retry_unavailable))
