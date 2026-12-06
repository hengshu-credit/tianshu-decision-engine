"""为随包 Kibana 准备部署凭据。数据视图和订单追踪页由天枢 server 启动时维护。"""
import json
import os
import ssl
import sys
import tempfile
import urllib.error
import urllib.request
import uuid
from pathlib import Path

from bootstrap_es import managed_url, prepare_access, run_authorization
from kibana_access import AccessConfigurationError
from log_replica_policy import NoRedirect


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


def valid_token(url, ca, token):
    transport = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect(),
                                            urllib.request.HTTPSHandler(context=ssl.create_default_context(cafile=ca)))
    request = urllib.request.Request(url + '/_security/_authenticate', headers={'Authorization': 'Bearer ' + token})
    try:
        with transport.open(request, timeout=15) as response:
            return json.load(response).get('username') == 'elastic/kibana'
    except urllib.error.HTTPError as error:
        if error.code == 401:
            return False
        raise


def main():
    env = os.environ
    supplied = bool(env.get('SERVICE_TOKEN'))
    url = managed_url(env)
    if url is None:
        if not supplied:
            raise AccessConfigurationError('自管集群请配置 KIBANA_SERVICE_ACCOUNT_TOKEN')
        return
    ca = env.get('CA_FILE') or None

    def check_supplied():
        if not valid_token(url, ca, env['SERVICE_TOKEN']):
            raise AccessConfigurationError('请核对 KIBANA_SERVICE_ACCOUNT_TOKEN，需使用有效的 elastic/kibana 服务令牌')

    api = prepare_access(env, url, discover=True, before_writes=check_supplied if supplied else None)
    if not supplied:
        ensure_token(api, Path('/run/tianshu-kibana/service-token'), lambda token: valid_token(url, ca, token))
    print('Kibana 服务凭据和读者角色已就绪。')


if __name__ == '__main__':
    sys.exit(run_authorization(main))
