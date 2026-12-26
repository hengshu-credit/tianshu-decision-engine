"""用随包的真实模块文件检查快捷安装，Compose 只解析配置，不启动容器。"""

import importlib.util
import io
import json
import os
from contextlib import redirect_stdout
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[3]
SPEC = importlib.util.spec_from_file_location('deployment', ROOT / 'scripts/deploy.py')
deployment = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(deployment)


class QuickstartTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory(prefix='ts quickstart ')
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name).resolve()
        self.target = self.root / 'install'
        self.target.mkdir()
        self.release = self.root / 'release'
        self.verified = set()
        for name in (
            '.env.server.example', 'docker/build.env', 'docker/docker-compose.server.yml',
            'docker/docker-compose.mysql.yml', 'docker/docker-compose.redis.yml',
            'docker/docker-compose.sftp.yml', 'docker/docker-compose.sftp.engine-network.yml',
            'docker/credit-example.compose.yml', 'docker/rule-engine-mysql/conf.d/itlubber.cnf',
            'docker/rule-engine-redis/redis.conf', 'docker/nginx/default.conf', 'docker/nginx/proxy.conf',
            'docker/compose.server-compat.yml', 'docker/server-compat.env',
        ):
            destination = self.release / name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / name, destination)
            self.verified.add(name)
        self.options = SimpleNamespace(web_port=9090, api_port=8080, replicas=2, subnet=None)
        # 不让 CI 机器的既有 Compose 项目、端口、凭据覆盖测试数据。
        template = (self.release / '.env.server.example').read_text(encoding='utf-8')
        keys = set(re.findall(r'(?m)^([A-Z0-9_]+)=', template))
        env = {k: v for k, v in os.environ.items()
               if k not in keys and k != 'SFTP_SERVER_JAR' and not k.startswith('COMPOSE_')}
        clean = patch.dict(os.environ, env, clear=True)
        clean.start()
        self.addCleanup(clean.stop)

    def prepare(self, **changes):
        options = SimpleNamespace(**{**vars(self.options), **changes})
        with redirect_stdout(io.StringIO()) as output:
            deployment.prepare_quickstart(self.release, self.target, self.verified, options)
        return output.getvalue()

    def render(self):
        result = subprocess.run(
            ['docker', 'compose', '--env-file', '.env.server', '-f', 'docker/compose.yaml',
             'config', '--format', 'json'], cwd=self.target, capture_output=True, check=True,
        )
        return json.loads(result.stdout)

    def test_isolated_services_and_fresh_secrets(self):
        previous = set()
        for suffix, options in [('default', {}), ('custom', dict(
                web_port=39090, api_port=38080, replicas=3, subnet='10.247.212.0/27'))]:
            with self.subTest(suffix=suffix):
                self.target = self.root / suffix
                self.target.mkdir()
                output = self.prepare(**options)
                env_file = self.target / '.env.server'
                if os.name == 'posix':
                    self.assertEqual(env_file.stat().st_mode & 0o777, 0o600)
                config = self.render()
                services = config['services']
                self.assertEqual(set(services), {'web', 'server', 'mysql', 'redis', 'sftp'})
                for service in ('mysql', 'redis', 'sftp', 'server'):
                    self.assertFalse(services[service].get('ports'), service)
                ports = {(p['target'], int(p['published']), p['host_ip']) for p in services['web']['ports']}
                self.assertEqual(ports, {(80, options.get('web_port', 9090), '127.0.0.1'),
                                         (8080, options.get('api_port', 8080), '127.0.0.1')})
                self.assertEqual(deployment._expected_replicas({'config': config}, 'server'), options.get('replicas', 2))
                shared = set.intersection(*(set(service['networks']) for service in services.values()))
                self.assertEqual(len(shared), 1)
                if 'subnet' in options:
                    network = config['networks'][shared.pop()]
                    self.assertIn(options['subnet'], [item['subnet'] for item in network['ipam']['config']])
                sftp_jar = next(v for v in services['sftp']['volumes'] if v['target'] == '/app/server.jar')
                self.assertTrue(sftp_jar['source'].replace('\\', '/').endswith('/docker/rule-engine-sftp/server.jar'))
                self.assertTrue(sftp_jar['read_only'])
                env = services['server']['environment']
                deployment.validate_server_settings(env)
                for key, service in [('MYSQL', 'mysql'), ('REDIS', 'redis'), ('ENGINE_SFTP', 'sftp')]:
                    self.assertEqual(env[key + '_HOST'], service)
                    password = key + '_PASSWORD'
                    self.assertTrue(env[password] == services[service]['environment'][password], password)
                secrets = [env['RULE_AUTH_MASTER_KEY'], env['ENGINE_SFTP_PASSWORD'], env['MYSQL_PASSWORD'],
                           env['REDIS_PASSWORD'], services['mysql']['environment']['MYSQL_ROOT_PASSWORD']]
                self.assertEqual(len(set(secrets)), len(secrets))
                self.assertTrue(all(len(value) >= 24 and value not in output for value in secrets))
                self.assertTrue(previous.isdisjoint(secrets))
                previous.update(secrets)

    def test_retry_without_changing_identity_and_refuse_completed_install(self):
        self.prepare()
        env, compose = self.target / '.env.server', self.target / 'docker/compose.yaml'
        # 真实启动 SFTP 后会补写指纹。模拟已完成这一步、server 尚未启动时的中断。
        pin = 'SHA256:' + 'A' * 43
        responses = [json.dumps({'services': {'pin': {'environment': {'HOST': 'sftp', 'PIN': ''}}}}),
                     'local-container', 'timestamp', 'SFTP host fingerprint ' + pin]
        plan = {'project': 'local', 'env_files': [env], 'args': ['docker', 'compose']}
        with patch.object(deployment, 'run', side_effect=[
                subprocess.CompletedProcess([], 0, text, '') for text in responses]):
            deployment.pin_local_sftp(['docker', 'compose'], self.target, plan)
        original = env.read_bytes(), compose.read_bytes()
        self.prepare()
        for changes in ({'web_port': 39090}, {'api_port': 38080}, {'replicas': 3}, {'subnet': '10.247.212.0/27'}):
            with self.subTest(changes=changes), self.assertRaises(deployment.DeployError):
                self.prepare(**changes)
        config = self.render()
        self.assertEqual(config['services']['server']['environment']['ENGINE_SFTP_HOST_FINGERPRINT'], pin)
        deployment.save_app_record(self.target, [{'project': config['name'], 'files': [compose],
                                    'env_files': [env], 'services': ['server', 'web'], 'config': config}])
        with self.assertRaises(deployment.DeployError):
            self.prepare()
        self.assertTrue(original == (env.read_bytes(), compose.read_bytes()))

    def test_existing_configuration_is_not_a_quickstart(self):
        for name in ('.env.server', '.env.client', 'docker/compose.yaml', 'docker/docker-compose.server.yml'):
            with self.subTest(name=name):
                self.target = self.root / ('existing-' + Path(name).name)
                file = self.target / name
                file.parent.mkdir(parents=True)
                file.write_bytes(b'private settings\n')
                with self.assertRaises(deployment.DeployError):
                    self.prepare()
                self.assertEqual(file.read_bytes(), b'private settings\n')
                self.assertEqual([p for p in self.target.rglob('*') if p.is_file()], [file])

    def test_invalid_options_rejected_before_writing(self):
        for changes in ({'web_port': 0}, {'api_port': 65536}, {'api_port': 9090}, {'replicas': 0}, {'replicas': 33},
                        {'subnet': 'not-a-subnet'}, {'subnet': '10.1.1.1/24'}, {'subnet': '10.1.1.0/30'},
                        {'subnet': '127.0.0.0/24'}, {'subnet': '203.0.113.0/24'}):
            with self.subTest(changes=changes), self.assertRaises(deployment.DeployError):
                self.prepare(**changes)
            self.assertFalse(any(self.target.iterdir()))

    def test_refuse_private_unverified_or_inherited_settings_before_install(self):
        for name in ('.env.server.example', 'docker/docker-compose.mysql.yml'):
            with self.subTest(name=name):
                self.verified.remove(name)
                with self.assertRaises(deployment.DeployError):
                    self.prepare()
                self.assertFalse(any(self.target.iterdir()))
                self.verified.add(name)
        for key in ('MYSQL_HOST', 'ENGINE_NETWORK', 'COMPOSE_PROJECT_NAME', 'SFTP_SERVER_JAR'):
            with self.subTest(key=key), patch.dict(os.environ, {key: 'external-installation'}):
                with self.assertRaises(deployment.DeployError):
                    self.prepare()
                self.assertFalse(any(self.target.iterdir()))
        (self.release / '.env.server').write_bytes(b'private configuration')
        with self.assertRaises(deployment.DeployError):
            self.prepare()
        self.assertFalse(any(self.target.iterdir()))


if __name__ == '__main__':
    unittest.main()
