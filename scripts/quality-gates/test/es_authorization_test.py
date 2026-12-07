"""ES 一次性授权的端点选择、权限边界、失败分类和重跑验证。"""
import io
import runpy
import ssl
import sys
import unittest
import urllib.error
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[3] / 'docker/rule-engine-elasticsearch'))
import bootstrap_es as es
import log_replica_policy


class AuthorizationTest(unittest.TestCase):
    def setUp(self):
        self.env = {'SEARCH_ENABLED': 'true', 'INDEX_PREFIX': 'qa',
                    'BOOTSTRAP_PASSWORD': 'bootstrap-test', 'WRITER_USERNAME': 'qa_logs',
                    'WRITER_PASSWORD': 'writer-test', 'READER_USERNAME': 'order_reader',
                    'READER_PASSWORD': 'order-password', 'OPERATIONS_READER_USERNAME': 'tech',
                    'OPERATIONS_READER_PASSWORD': 'operations-password'}
        self.users = {}
        self.roles = {}
        self.writes = []
        self.checks = []
        self.allowed = True
        self.clients = []
        self.url = 'http://elasticsearch:9200'

    def client(self, url, user, password, ca, *, api_key=None):
        self.clients.append((url, user, ca))

        def request(method, path, body=None, optional=False):
            if path == '/_security/user/_has_privileges':
                self.assertEqual(method, 'POST')
                self.checks.append((user, api_key, body))
                return {'has_all_requested': self.allowed}
            if path == '/_security/_authenticate':
                if user == 'elastic' and password == 'bootstrap-test':
                    return {'username': user, 'roles': ['superuser']}
                record = self.users.get(user, {})
                if record.get('password') != password or not record.get('enabled'):
                    raise es.EsHttpError(method, path, 401)
                return {'username': user, 'roles': record['roles']}
            self.assertEqual(user, 'elastic')
            _, _, resource, name = path.split('/')
            records = {'role': self.roles, 'user': self.users}[resource]
            if method == 'GET':
                self.assertTrue(optional)
                return {name: records[name]} if name in records else {}
            self.assertEqual(method, 'PUT')
            self.writes.append((resource, name))
            records[name] = dict(body, enabled=True) if resource == 'user' else body
            return {}

        return request

    def run_main(self):
        with patch.dict(es.os.environ, self.env, clear=True), patch.object(es, 'client', self.client):
            es.main()

    def test_fresh_existing_and_restricted_reader_roles_and_custom_service_name(self):
        self.env['WRITER_USERNAME'] = 'credit_engine'
        self.run_main()
        self.assertEqual(self.roles['qa_log_access'], es.writer_grant('qa'))
        self.assertEqual(self.users['credit_engine']['roles'], ['qa_log_access'])
        for name, role, kinds in [('tech', 'qa_operations_reader', ['operations']),
                                  ('order_reader', 'qa_log_reader', ['execution-log', 'runtime-call'])]:
            self.assertEqual(self.users[name]['roles'], [role])
            self.assertEqual(self.roles[role]['indices'], [{'names': [f'qa-{kind}-v1-*' for kind in kinds],
                'privileges': ['read', 'view_index_metadata']}])
            self.assertEqual(self.roles[role]['applications'], [{'application': 'kibana-.kibana',
                'resources': ['space:default'], 'privileges': ['feature_discover.read']}])
        self.writes.clear()
        self.run_main()
        self.assertFalse(self.writes)
        self.env['OPERATIONS_READER_PASSWORD'] = 'changed-password'
        with self.assertRaisesRegex(es.EsHttpError, '401'):
            self.run_main()
        self.assertFalse(self.writes)

    def test_missing_writer_reserved_names_collisions_and_conflicting_reader_reject_before_writes(self):
        for changes in ({'WRITER_USERNAME': ''}, {'WRITER_PASSWORD': ''}, {'WRITER_USERNAME': 'elastic'},
                        {'WRITER_USERNAME': 'order_reader'}, {'OPERATIONS_READER_USERNAME': 'order_reader'},
                        {'OPERATIONS_READER_USERNAME': 'kibana_system'}, {'READER_PASSWORD': ''}):
            with self.subTest(changes), patch.dict(self.env, changes), self.assertRaises(ValueError):
                self.run_main()
            self.assertFalse(self.writes)
        self.roles['qa_operations_reader'] = {'indices': [{'names': ['*'], 'privileges': ['all']}]}
        with self.assertRaisesRegex(ValueError, '读者角色'):
            self.run_main()
        self.assertFalse(self.writes)

    def test_standard_writer_discover_privileges_follow_configured_setup_identity(self):
        self.env['DISCOVER_SETUP'] = 'true'
        for config, needs in [({}, True), ({'SETUP_USERNAME': 'qa_logs'}, True),
                              ({'HAS_SETUP_KEY': 'true'}, False), ({'SETUP_USERNAME': 'other'}, False)]:
            with self.subTest(config=config), patch.dict(self.env, config):
                self.roles.clear()
                self.users.clear()
                self.run_main()
                self.assertEqual('applications' in self.roles['qa_log_access'], needs)

    def test_supplied_key_and_self_managed_user_effective_privileges_are_checked_without_mutation(self):
        self.users['existing'] = {'roles': ['local'], 'enabled': True, 'password': 'custom-password'}
        for changes, who, key in [({'WRITER_API_KEY': 'example-key'}, '', 'example-key'),
                                  ({'WRITER_USERNAME': 'existing', 'WRITER_PASSWORD': 'custom-password'},
                                   'existing', None)]:
            with self.subTest(who=who), patch.dict(self.env, changes):
                self.allowed = False
                self.writes.clear()
                with self.assertRaisesRegex(ValueError, '五类索引权限'):
                    self.run_main()
                self.assertEqual(self.writes, [])
                self.allowed = True
                self.run_main()
                grant = es.writer_grant('qa')
                self.assertEqual(self.checks[-1], (who, key, {'index': grant['indices'], 'cluster': grant['cluster']}))
                self.assertNotIn('qa_log_access', self.roles)
                self.assertNotIn('qa_logs', self.users)
                self.assertEqual(self.users['existing']['roles'], ['local'])

    def test_self_managed_scope_disabled_search_and_untrusted_auto_never_connect(self):
        for changes in ({'SEARCH_ENABLED': 'false'}, {'MANAGED': 'false'}, {'BOOTSTRAP_PASSWORD': ''},
                        {'ES_URL': 'https://external.example'}, {'ES_URL': 'http://127.0.0.1:9300'},
                        {'ES_URL': 'http://elasticsearch:9200/other'}, {'ES_URL': 'http://elasticsearch:9210'}):
            with self.subTest(changes), patch.dict(self.env, changes):
                self.run_main()
                self.assertFalse(self.clients)
        for changes in ({'MANAGED': 'maybe'}, {'MANAGED': 'true', 'BOOTSTRAP_PASSWORD': ''},
                        {'BOOTSTRAP_PASSWORD': '', 'WRITER_PASSWORD': ''},
                        {'MANAGED': 'true', 'ES_URL': 'http://remote.example:9200'},
                        {'MANAGED': 'true', 'ES_URL': 'https://u:p@remote.example:9200'}):
            with self.subTest(changes), patch.dict(self.env, changes), self.assertRaises(ValueError):
                self.run_main()
            self.assertFalse(self.clients)

    def test_published_loopback_only_for_configured_port_and_explicit_trusted_https_uses_ca(self):
        for host in ('127.0.0.1', 'localhost', '[::1]'):
            with patch.dict(self.env, {'ES_URL': f'http://{host}:9710', 'HOST_PORT': '9710'}):
                self.run_main()
                self.assertTrue(all(url == self.url for url, _, _ in self.clients))
        self.clients.clear()
        url = 'https://external.example:9443/es'
        with patch.dict(self.env, {'MANAGED': 'true', 'ES_URL': url + '/', 'CA_FILE': '/ca.pem'}):
            self.run_main()
            self.assertTrue(self.clients)
            self.assertTrue(all((endpoint, ca) == (url, '/ca.pem') for endpoint, _, ca in self.clients))

    def test_unavailable_only_before_setup_and_never_for_security_failures(self):
        for cause in (urllib.error.URLError(ConnectionRefusedError()), TimeoutError(),
                      es.EsHttpError('GET', '/test', 503)):
            with self.subTest(cause=cause), patch.object(es.time, 'monotonic', side_effect=[0, 100]), \
                    self.assertRaises(es.EsUnavailable):
                es.connect_admin(Mock(side_effect=cause))
        for cause in (es.EsHttpError('GET', '/test', 401), es.EsHttpError('GET', '/test', 403),
                      urllib.error.URLError(ssl.SSLCertVerificationError()), FileNotFoundError()):
            with self.subTest(cause=cause), patch.object(es.time, 'sleep'), self.assertRaises(type(cause)):
                es.connect_admin(Mock(side_effect=cause))
        with patch.object(es.time, 'sleep') as delay:
            es.connect_admin(Mock(side_effect=[ConnectionResetError(), es.EsHttpError('GET', '/test', 401),
                                               {'username': 'elastic'}]))
            self.assertEqual(delay.call_count, 2)

    def test_cli_marks_initial_connectivity_failure_with_exit_code_75(self):
        refused = Mock(side_effect=ConnectionRefusedError())
        with patch.dict(es.os.environ, self.env, clear=True), patch.object(sys, 'argv', [es.__file__]), \
                patch.object(log_replica_policy, 'client', return_value=refused), \
                patch.object(es.time, 'monotonic', side_effect=[0, 100]), self.assertRaises(SystemExit) as stopped:
            runpy.run_path(es.__file__, run_name='__main__')
        self.assertEqual(stopped.exception.code, 75)
        refused.assert_called_once_with('GET', '/_security/_authenticate')

    def test_background_retry_recovers_then_provisions_once(self):
        unavailable = [True, True, False]

        def recovering_client(url, user, password, ca):
            if user == 'elastic' and unavailable.pop(0):
                return Mock(side_effect=ConnectionRefusedError())
            return self.client(url, user, password, ca)

        with patch.dict(es.os.environ, self.env, clear=True), patch.object(es, 'client', recovering_client), \
                patch.object(es.time, 'monotonic', side_effect=[0, 61, 72, 133, 155, 156]), \
                patch.object(es.time, 'sleep') as sleep:
            self.assertEqual(es.run_authorization(es.main, retry_unavailable=True), 0)
            self.assertEqual([call.args for call in sleep.call_args_list], [(10,), (20,)])
        self.assertFalse(unavailable)
        self.assertEqual(set(self.users), {'qa_logs', 'order_reader', 'tech'})
        self.assertEqual(len(self.writes), 6)

    def test_wrong_password_has_safe_diagnostic_and_never_enters_background_retry(self):
        self.env['BOOTSTRAP_PASSWORD'] = 'deliberately-rejected'
        with patch.dict(es.os.environ, self.env, clear=True), patch.object(es, 'client', self.client), \
                patch.object(es.time, 'sleep') as sleep, patch.object(sys, 'stderr', new_callable=io.StringIO) as log:
            self.assertEqual(es.run_authorization(es.main, retry_unavailable=True), 1)
            # 只允许 security 索引恢复期间的短暂 401 复核。
            self.assertEqual([call.args for call in sleep.call_args_list], [(2,)] * 4)
            self.assertEqual(log.getvalue().strip(), 'TIANSHU_ES_AUTH_ERROR [ADMIN_CREDENTIALS] '
                             'ES 拒绝认证（HTTP 401），请核对 ELASTICSEARCH_BOOTSTRAP_PASSWORD')
            self.assertFalse(self.writes)

    def test_hard_errors_do_not_retry_or_forward_remote_text(self):
        for error, code in [(urllib.error.URLError(ssl.SSLError('remote secret')), 'TLS'),
                            (ValueError('remote secret'), 'RESPONSE'),
                            (es.AccessConflict('同名角色已存在且授权不同，请先核对'), 'CONFLICT')]:
            with self.subTest(code=code), patch.object(es.time, 'sleep') as sleep, \
                    patch.object(sys, 'stderr', new_callable=io.StringIO) as log:
                self.assertEqual(es.run_authorization(Mock(side_effect=error), retry_unavailable=True), 1)
                self.assertIn('TIANSHU_ES_AUTH_ERROR [' + code + ']', log.getvalue())
                self.assertNotIn('remote secret', log.getvalue())
                sleep.assert_not_called()

    def test_role_service_503_after_authentication_is_retried_without_duplicate_writes(self):
        retried = False

        def transient_client(*args, **kwargs):
            request = self.client(*args, **kwargs)

            def call(method, path, body=None, **options):
                nonlocal retried
                if method == 'PUT' and path == '/_security/user/qa_logs' and not retried:
                    retried = True
                    # The server applied the change, then failed to deliver the response.
                    request(method, path, body, **options)
                    raise es.EsHttpError(method, path, 503)
                return request(method, path, body, **options)

            return call

        with patch.dict(es.os.environ, self.env, clear=True), patch.object(es, 'client', transient_client), \
                patch.object(es.time, 'sleep') as sleep:
            self.assertEqual(es.run_authorization(es.main), 0)
        self.assertTrue(retried)
        sleep.assert_called_once()
        self.assertEqual(self.writes.count(('user', 'qa_logs')), 1)
        self.assertEqual(len(self.writes), 6)

    def test_persistent_503_after_authentication_does_not_allow_update(self):
        def unavailable_client(*args, **kwargs):
            request = self.client(*args, **kwargs)

            def call(method, path, body=None, **options):
                if path.startswith('/_security/role/'):
                    raise es.EsHttpError(method, path, 503)
                return request(method, path, body, **options)

            return call

        with patch.dict(es.os.environ, self.env, clear=True), patch.object(es, 'client', unavailable_client), \
                patch.object(es.time, 'monotonic', side_effect=[0, 0, 1, 61]), \
                patch.object(es.time, 'sleep') as sleep, patch.object(sys, 'stderr', new_callable=io.StringIO) as log:
            self.assertEqual(es.run_authorization(es.main, retry_unavailable=True), 1)
        sleep.assert_called_once()
        self.assertIn('[RESPONSE]', log.getvalue())
        self.assertIn('503', log.getvalue())
        self.assertFalse(self.writes)

    def test_mismatched_existing_password_names_the_affected_setting_without_retry(self):
        self.run_main()
        self.writes.clear()
        for field, code, setting in [('WRITER_PASSWORD', 'WRITER_CREDENTIALS', 'RULE_SEARCH_PASSWORD'),
                                     ('READER_PASSWORD', 'READER_CREDENTIALS', 'KIBANA_READER_PASSWORD'),
                                     ('OPERATIONS_READER_PASSWORD', 'OPERATIONS_READER_CREDENTIALS',
                                      'KIBANA_OPERATIONS_READER_PASSWORD')]:
            with self.subTest(field=field), patch.dict(self.env, {field: 'deliberately-rejected'}), \
                    patch.object(es.time, 'sleep') as sleep, patch.object(sys, 'stderr', new_callable=io.StringIO) as log:
                self.assertEqual(es.run_authorization(self.run_main, retry_unavailable=True), 1)
                self.assertIn(f'[{code}]', log.getvalue())
                self.assertIn(setting, log.getvalue())
                self.assertNotIn('deliberately-rejected', log.getvalue())
                self.assertFalse(self.writes)
                sleep.assert_not_called()


if __name__ == '__main__':
    unittest.main()
