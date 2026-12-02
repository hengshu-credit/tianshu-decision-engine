"""为随包 Kibana 准备部署凭据。数据视图和订单追踪页由天枢 server 启动时维护。"""
import json
import os
import re
import ssl
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

from log_replica_policy import NoRedirect, client
from kibana_access import normalize_role, provision_standard_account


def prepare_reader(api, prefix, username, password):
    role = prefix + '_log_reader'
    user_path = None
    user = None
    if username or password:
        if not re.fullmatch(r'[a-zA-Z0-9_-]{1,64}', username) or len(password) < 12:
            raise ValueError('配置个人读者时需要有效的用户名和至少 12 位的密码')
        user_path = '/_security/user/' + username
        user = api('GET', user_path, optional=True).get(username)
        # 用户可能已经绑定尚未创建的角色。先核对账户，避免失败时意外激活授权。
        if user is not None and (not user.get('enabled') or user.get('roles') != [role]):
            raise ValueError('同名账户已有其他授权或已停用，请管理员核对个人账户')
    path = '/_security/role/' + role
    patterns = [f'{prefix}-{kind}-v1-*' for kind in ('execution-log', 'runtime-call')]
    definition = {'indices': [{'names': patterns, 'privileges': ['read', 'view_index_metadata']}],
                  'applications': [{'application': 'kibana-.kibana', 'resources': ['space:default'],
                                    'privileges': ['feature_discover.read']}],
                  'metadata': {'managed_by': 'tianshu-discover'}}
    existing = api('GET', path, optional=True).get(role)
    if existing is None:
        api('PUT', path, definition)
    elif normalize_role(existing) != normalize_role(definition):
        raise ValueError('已有同名读者角色与部署范围不一致，请核对 ' + role)
    if user_path is not None and user is None:
        api('PUT', user_path, {'password': password, 'roles': [role]})


def ensure_token(api, file, valid):
    if file.is_file() and valid(file.read_text().strip()):
        return
    name = 'tianshu-' + uuid.uuid4().hex
    path = '/_security/service/elastic/kibana/credential/token/' + name
    token = api('POST', path)['token']['value']
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode='w', dir=file.parent, delete=False) as temp:
            temporary = Path(temp.name)
            os.fchmod(temp.fileno(), 0o400)
            os.fchown(temp.fileno(), 1000, 0)
            temp.write(token)
            temp.flush()
            os.fsync(temp.fileno())
        os.replace(temporary, file)
    except BaseException:
        try:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
        finally:
            api('DELETE', path)
        raise


def main():
    env = os.environ
    url = env['ES_URL'].rstrip('/')
    address = urllib.parse.urlsplit(url)
    local = address.scheme == 'http' and address.hostname == 'elasticsearch'
    managed = env.get('MANAGED', 'auto').lower()
    if managed not in ('true', 'false', 'auto'):
        raise ValueError('KIBANA_MANAGED_BOOTSTRAP 需为 true、false 或 auto')
    supplied = bool(env.get('SERVICE_TOKEN'))
    admin = env.get('BOOTSTRAP_PASSWORD', '')
    if managed == 'false' or (managed == 'auto' and (not admin or not local)):
        if not supplied:
            raise ValueError('外部集群请配置 KIBANA_SERVICE_ACCOUNT_TOKEN；随包 ES 请配置管理员密码')
        return
    if not admin or address.username is not None or address.query or address.fragment or not address.hostname or not (
            local or address.scheme == 'https'):
        raise ValueError('自动准备需要有效管理员密码，以及随包 ES 地址或受信 HTTPS 地址')
    prefix = env['INDEX_PREFIX']
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,62}', prefix):
        raise ValueError('索引前缀无效')
    ca = env.get('CA_FILE') or None
    api = client(url, 'elastic', admin, ca)
    for attempt in range(30):
        try:
            api('GET', '/_security/_authenticate')
            break
        except (OSError, RuntimeError):
            if attempt == 29:
                raise
            time.sleep(2)
    user, pw = env.get('WRITER_USERNAME', ''), env.get('WRITER_PASSWORD', '')
    if user == prefix + '_logs' and pw:
        provision_standard_account(api, client(url, user, pw, ca), prefix, pw, discover=True)
    prepare_reader(api, prefix, env.get('READER_USERNAME', ''), env.get('READER_PASSWORD', ''))
    if not supplied:
        transport = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(),
                                                urllib.request.HTTPSHandler(context=ssl.create_default_context(cafile=ca)))

        def valid(token):
            request = urllib.request.Request(url + '/_security/_authenticate',
                                             headers={'Authorization': 'Bearer ' + token})
            try:
                with transport.open(request, timeout=15) as response:
                    return json.load(response).get('username') == 'elastic/kibana'
            except urllib.error.HTTPError as error:
                if error.code == 401:
                    return False
                raise
        ensure_token(api, Path('/run/tianshu-kibana/service-token'), valid)
    print('Kibana 服务凭据和读者角色已就绪。')


if __name__ == '__main__':
    main()
