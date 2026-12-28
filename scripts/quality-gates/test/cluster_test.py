"""多主机离线部署清单的命令行回归。"""
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
NODES = ['10.20.1.11', '10.20.1.12']
CONFIG = {
    'MYSQL_HOST': 'db.internal', 'MYSQL_USERNAME': 'engine', 'MYSQL_PASSWORD': "'db-$# secret'",
    'MYSQL_DATABASE': 'rules', 'REDIS_HOST': '10.20.1.5', 'REDIS_PASSWORD': 'redis-test',
    'ENGINE_SFTP_HOST': 'store.internal', 'ENGINE_SFTP_PASSWORD': 'storage-test',
    'ENGINE_SFTP_HOST_FINGERPRINT': 'SHA256:' + 'a' * 43, 'SESSION_REDIS_NAMESPACE': 'tenant-A',
    'RULE_AUTH_MASTER_KEY': 'fixture-private-0123456789-abcdefghijk',
    'RULE_GLOBAL_ACCESS_ENABLED': 'false', 'CORS_ALLOWED_ORIGIN_PATTERNS': 'https://rules.example.org',
    'FRONTEND_PORT': '9191', 'SERVER_PUBLIC_PORT': '8282', 'SERVER_REPLICAS': '3',
    'RULE_EXECUTION_PARALLELISM': '6', 'MYSQL_ROOT_PASSWORD': 'unrelated-admin-secret',
}


class ClusterTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.cwd = Path(directory.name)
        self.output = self.cwd / 'plan'

    def generate(self, overrides=None, *args, nodes=NODES, extra='', fail=False):
        source = self.cwd / '.env.server'
        content = ''.join(f'{key}={value}\n' for key, value in {**CONFIG, **(overrides or {})}.items()) + extra
        source.write_text(content, encoding='utf-8')
        command = [sys.executable, '-B', '-X', 'utf8', str(ROOT / 'scripts/cluster.py'), '--nodes', ','.join(nodes),
                   '--gateway', '10.20.1.10', '--output', 'plan', *args]
        result = subprocess.run(command, cwd=self.cwd, capture_output=True, encoding='utf-8')
        self.assertEqual(source.read_text(encoding='utf-8'), content)
        self.assertEqual(result.returncode, 2 if fail else 0, result.stderr)
        self.assertNotIn('Traceback', result.stderr)
        for text in ['db-$# secret', CONFIG['RULE_AUTH_MASTER_KEY'], 'unrelated-admin-secret', 'sensitive-data']:
            self.assertNotIn(text, result.stdout + result.stderr)

    def test_per_node_files_gateway_and_drain(self):
        self.generate(None, '--trusted-proxy', '10.20.1.9')
        for ip in NODES:
            path = self.output / ip / '.env.server'
            if os.name != 'nt':
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            env = dict(line.split('=', 1) for line in path.read_text(encoding='utf-8').splitlines())
            self.assertEqual(env['APP_BIND_ADDRESS'], ip)
            self.assertEqual(env['SERVER_PUBLIC_BIND_ADDRESS'], ip)
            self.assertEqual(env['WEB_TRUSTED_PROXY'], '10.20.1.10')
            self.assertNotIn('MYSQL_ROOT_PASSWORD', env)
            for key in ('MYSQL_PASSWORD', 'ENGINE_SFTP_HOST_FINGERPRINT', 'SESSION_REDIS_NAMESPACE',
                        'RULE_AUTH_MASTER_KEY', 'FRONTEND_PORT', 'SERVER_PUBLIC_PORT', 'SERVER_REPLICAS'):
                self.assertEqual(env[key], CONFIG[key])
            drain = (self.output / 'drain' / (ip + '.conf')).read_text(encoding='utf-8')
            self.assertEqual(drain.count(' down;'), 3)
            self.assertIn('server ' + ip + ':9191 down;', drain)
            self.assertIn('server ' + ip + ':8282 down;', drain)
            self.assertIn('proxy_next_upstream error timeout http_404;', drain)
        nginx = (self.output / 'nginx.conf').read_text(encoding='utf-8')
        self.assertIn('least_conn;', nginx)
        self.assertIn('proxy_next_upstream off;', nginx)
        self.assertEqual(nginx.count('proxy_next_upstream error timeout http_404;'), 1)
        assets = nginx.split('location ^~ /assets/ {', 1)[1].split('proxy_pass http://ts_edge_web;', 1)[0]
        self.assertIn('limit_except GET { deny all; }', assets)
        self.assertIn('proxy_next_upstream error timeout http_404;', assets)
        self.assertEqual(nginx.count('proxy_next_upstream off;'), 2)
        self.assertEqual(nginx.count('proxy_read_timeout 1800s;'), 2)
        self.assertIn('hash "$cookie_SESSION:$cookie_JSESSIONID" consistent;', nginx)
        ai = nginx.split('location ~ ^/(api/rule/ai/|dsh-native/|oauth/callback) {', 1)[1].split('}', 1)[0]
        self.assertIn('proxy_pass http://ts_edge_ai;', ai)
        self.assertNotIn('proxy_next_upstream error', ai)
        self.assertIn('set_real_ip_from 10.20.1.9;', nginx)
        self.assertNotIn(' down;', nginx)
        plan = json.loads((self.output / 'plan.json').read_text(encoding='utf-8'))
        self.assertEqual(plan['replicas'], 6)
        self.assertEqual(plan['budget']['executionSlots'], 36)
        for file in self.output.rglob('*'):
            if file.is_file() and file.name != '.env.server':
                text = file.read_text(encoding='utf-8')
                self.assertNotIn(CONFIG['RULE_AUTH_MASTER_KEY'], text)
                self.assertNotIn('db-$# secret', text)

    def test_reject_local_dependencies_invalid_topology_and_ambiguous_configuration(self):
        for overrides in [{'MYSQL_HOST': '127.0.0.1'}, {'REDIS_HOST': 'redis'},
                          {'ENGINE_SFTP_HOST': 'host.docker.internal'}, {'ENGINE_SFTP_HOST_FINGERPRINT': 'untrusted'},
                          {'MYSQL_PASSWORD': ''}, {'RULE_AUTH_MASTER_KEY': 'sensitive-data'},
                          {'RULE_AUTH_TRUSTED_PROXY_CIDRS': '0.0.0.0/0'}, {'RULE_GLOBAL_ACCESS_ENABLED': 'true'},
                          {'MYSQL_PASSWORD': '$INHERITED'}, {'SERVER_PUBLIC_PORT': '9191'},
                          {'RULE_EXECUTION_QUEUE_CAPACITY': '-1'}, {'SERVER_REPLICAS': '0'}]:
            with self.subTest(overrides.keys()):
                self.generate(overrides, fail=True)
                self.assertFalse(self.output.exists())
        for nodes in [NODES[:1], [NODES[0]] * 2, NODES + ['8.8.8.8'], NODES + ['10.20.1.10'],
                      NODES + ['10.20.1.13; sensitive-data']]:
            self.generate(nodes=nodes, fail=True)
        self.generate(extra='MYSQL_PASSWORD=sensitive-data\n', fail=True)
        self.generate(extra='sensitive-data\n', fail=True)
        self.assertFalse(self.output.exists())

    def test_explicit_replicas_and_exclusive_output(self):
        self.generate({'RULE_EXECUTION_PARALLELISM': '0'}, '--replicas', '2')
        plan = json.loads((self.output / 'plan.json').read_text(encoding='utf-8'))
        self.assertEqual(plan['replicas'], 4)
        self.assertIsNone(plan['budget']['executionSlots'])
        first = self.output / NODES[0] / '.env.server'
        original = first.read_bytes()
        self.generate({'MYSQL_PASSWORD': 'unrelated-admin-secret'}, fail=True)
        self.assertEqual(first.read_bytes(), original)


if __name__ == '__main__':
    unittest.main()
