"""在 Kibana 默认空间初始化天枢 Discover 数据视图和个人日志读者角色。"""
import argparse
import base64
import getpass
import json
import re
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request

from log_replica_policy import NoRedirect


def kibana_client(url, username, password, ca_file=None):
    address = urllib.parse.urlsplit(url)
    if (address.scheme not in ('https', 'http') or not address.hostname or address.username is not None
            or address.query or address.fragment):
        raise ValueError('需要无凭据、查询串和片段的 Kibana HTTP(S) 地址')
    if address.scheme == 'http' and address.hostname not in ('127.0.0.1', '::1', 'localhost'):
        raise ValueError('远程管理员连接请使用 HTTPS，或通过 SSH 转发到回环地址')
    transport = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(),
                                            urllib.request.HTTPSHandler(context=ssl.create_default_context(cafile=ca_file)))
    credentials = base64.b64encode(f'{username}:{password}'.encode()).decode()
    headers = {'Authorization': 'Basic ' + credentials, 'kbn-xsrf': 'tianshu', 'Content-Type': 'application/json'}

    def api(method, path, body=None, *, optional=False):
        request = urllib.request.Request(url.rstrip('/') + path, method=method, headers=headers,
                                         data=json.dumps(body).encode() if body is not None else None)
        try:
            with transport.open(request, timeout=45) as response:
                data = response.read()
                return json.loads(data) if data else {}
        except urllib.error.HTTPError as error:
            if optional and error.code == 404:
                return None
            raise RuntimeError(f'{method} {path} 返回 HTTP {error.code}') from None

    return api


def provision(api, prefix):
    if not re.fullmatch(r'[a-z0-9][a-z0-9-]{0,62}', prefix):
        raise ValueError('索引前缀无效')
    patterns = [f'{prefix}-{kind}-v1-*' for kind in ('execution-log', 'runtime-call')]
    role = prefix + '_log_reader'
    role_path = '/api/security/role/' + role
    grant = {'elasticsearch': {'indices': [{'names': patterns, 'privileges': ['read', 'view_index_metadata']}]},
             'kibana': [{'spaces': ['default'], 'base': [], 'feature': {'discover': ['read']}}],
             'metadata': {'managed_by': 'tianshu-discover'}}
    current = api('GET', role_path, optional=True)
    if current is None:
        api('PUT', role_path + '?createOnly=true', grant)
    else:
        # Kibana 的 GET 会补上空授权和 allow_restricted_indices 的默认值。
        expected_es = {'cluster': [], 'run_as': [], 'indices': [
            {**grant['elasticsearch']['indices'][0], 'allow_restricted_indices': False}]}
        if (current.get('metadata') != grant['metadata'] or current.get('elasticsearch') != expected_es
                or current.get('kibana') != grant['kibana'] or current.get('_unrecognized_applications')
                or current.get('_transform_error') or current.get('transient_metadata', {}).get('enabled') is False):
            raise ValueError('已有同名角色与日志只读权限不符，请管理员核对：' + role)

    view_id = prefix + '-execution-and-call-logs'
    view = {'id': view_id, 'name': f'执行与调用日志（{prefix}）', 'title': ','.join(patterns),
            'timeFieldName': 'created_at', 'allowNoIndex': True}
    existing = api('GET', '/api/data_views/data_view/' + view_id, optional=True)
    if existing is None:
        api('POST', '/api/data_views/data_view', {'data_view': view})
    elif any(existing['data_view'].get(key) != view[key] for key in ('title', 'timeFieldName')):
        raise ValueError('已有同 ID 的数据视图，索引或时间字段不符，请管理员核对：' + view_id)
    if not api('GET', '/api/data_views/default').get('data_view_id'):
        api('POST', '/api/data_views/default', {'data_view_id': view_id, 'force': False})
    print(f'数据视图：{view["name"]}。请管理员向获准查看这些日志的个人账户分配角色 {role}。')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--url', default='http://127.0.0.1:8090/es')
    parser.add_argument('--ca-file', help='Kibana HTTPS 私有 CA 证书')
    parser.add_argument('--username', default='elastic')
    parser.add_argument('--prefix', default='tianshu')
    args = parser.parse_args()
    try:
        api = kibana_client(args.url, args.username, getpass.getpass(f'{args.username} 当前密码：'), args.ca_file)
        provision(api, args.prefix)
    except (ValueError, RuntimeError, OSError) as error:
        sys.exit(str(error))


if __name__ == '__main__':
    main()
