import hashlib
import importlib.util
import io
import json
import os
from contextlib import redirect_stderr, redirect_stdout
from copy import deepcopy
from pathlib import Path
import subprocess
import sys
import tempfile
import shutil
import tarfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location('deployment', ROOT / 'scripts/deploy.py')
deployment = importlib.util.module_from_spec(spec)
spec.loader.exec_module(deployment)


class SingleServiceTest(unittest.TestCase):
    def test_red_profile_fails_even_when_es_returns_http_200(self):
        profile = '.security-profile-8'
        state = {'status': 'red', 'unassigned_primary_shards': 1,
                 'indices': {profile: {'status': 'red'}}}
        with self.assertRaisesRegex(deployment.DeployError, r'\.security-profile-8'):
            deployment.check_es_health(state, {})
        state.update(status='yellow', unassigned_primary_shards=0)
        state['indices'][profile]['status'] = 'yellow'
        deployment.check_es_health(state, {})
        block = {'indices': {profile: {'12': {'levels': ['write'], 'description': 'private detail'}}}}
        with self.assertRaisesRegex(deployment.DeployError, '写入') as error:
            deployment.check_es_health(state, block)
        self.assertNotIn('private detail', str(error.exception))
        with self.assertRaises(deployment.DeployError):
            deployment.check_es_health({}, {})
        with self.assertRaises(deployment.DeployError):
            deployment.check_es_health({'status': 'yellow', 'timed_out': True}, {})
        with redirect_stdout(io.StringIO()) as output:
            deployment.check_es_health({'status': 'green', 'indices': {}}, {})
        self.assertIn('尚未', output.getvalue())

    def test_disk_space_combines_copies_before_staging(self):
        footprint = {'temporary': 600, 'backup': 700}
        with patch.object(shutil, 'disk_usage', return_value=shutil._ntuple_diskusage(3000, 2000, 1000)):
            with self.assertRaisesRegex(deployment.DeployError, '空间不足'):
                deployment.check_deployment_space([(self.root / name, size) for name, size in footprint.items()])

    def test_public_probe_rejects_wrong_redirect_and_never_follows_login_to_another_site(self):
        settings = {'SERVER_PUBLICBASEURL': 'https://example.org/es'}
        from urllib.error import HTTPError
        client = unittest.mock.Mock()
        def reply(request, **kwargs):
            if request.full_url.endswith('/api/status'):
                return io.BytesIO(b'{"status":{"overall":{"level":"available"}}}')
            self.assertEqual(request.get_header('Accept'), 'text/html')
            raise HTTPError(request.full_url, 302, 'redirect', {'Location': 'https://other.example/es/login'}, None)
        client.open.side_effect = reply
        with patch.object(deployment.urllib.request, 'build_opener', return_value=client), \
                patch.object(deployment.getpass, 'getpass') as password:
            with self.assertRaisesRegex(deployment.DeployError, '跳转'):
                deployment.verify_kibana_entry(settings, login=True)
            self.assertEqual(client.open.call_count, 2)
            password.assert_not_called()

    def test_es_http_success_with_red_profile_never_passes_audit(self):
        responses = [subprocess.CompletedProcess([], 0, payload, '') for payload in [
            '{"status":"red","indices":{".security-profile-8":{"status":"red"}}}', '{}']]
        with patch.object(deployment, 'run', side_effect=responses):
            with self.assertRaisesRegex(deployment.DeployError, r'\.security-profile-8'):
                deployment.verify_es('es-id', self.root, True)

    def test_history_preserves_pinned_release_and_latest_rollback(self):
        for name in ('releases/update-first', 'releases/update-active', 'releases/update-newest',
                     'backups/update-first', 'backups/update-newest', 'backups/manual'):
            directory = self.root / name
            directory.mkdir(parents=True)
            (directory / 'sample').write_text('fixture')
            if 'newest' in name:
                os.utime(directory, (2000000000, 2000000000))
        (self.root / deployment.AUTH_RELEASE).write_text('releases/update-active\n')
        with patch.object(Path, 'cwd', return_value=self.root):
            destination = self.root.parent / (self.root.name + '-history.tar')
            self.addCleanup(destination.unlink, missing_ok=True)
            deployment.archive_history([])
            self.assertFalse(destination.exists())
            deployment.archive_history(['--output', str(destination)])
            with tarfile.open(destination) as archive:
                self.assertEqual(sorted(n for n in archive.getnames() if n.endswith('sample')),
                                 ['backups/update-first/sample', 'releases/update-first/sample'])
            self.assertTrue((self.root / 'backups/update-first/sample').is_file())
            with self.assertRaises(deployment.DeployError):
                deployment.archive_history(['--output', str(destination)])

    def test_core_order_deduplicates_aliases_and_keeps_optional_services_explicit(self):
        self.assertEqual(deployment.ordered_services(['web', 'core', 'redis']), list(deployment.CORE))
        self.assertEqual(deployment.ordered_services(['sdk', 'python', 'core', 'es', 'python-runtime']),
                         ['mysql', 'redis', 'sftp', 'elasticsearch', 'python-runtime', 'server', 'web', 'runtime-sdk'])

    def test_start_requires_individual_service_names_before_reading_docker(self):
        with patch.object(deployment, 'detect_compose') as detect, redirect_stdout(io.StringIO()):
            with self.assertRaisesRegex(deployment.DeployError, '逐项'):
                deployment.start_service(['core'])
            detect.assert_not_called()

    def test_pin_preserves_existing_settings_and_uses_local_container_identity(self):
        file = self.root / '.env.server'
        file.write_bytes(b'# preserved\r\nENGINE_SFTP_HOST_FINGERPRINT=\r\n')
        plan = {'project': 'local', 'env_files': [file], 'args': ['docker', 'compose']}
        pin = 'SHA256:' + 'A' * 43
        with patch.object(deployment, 'run', side_effect=[subprocess.CompletedProcess([], 0, value, '') for value in
                [json.dumps({'services': {'pin': {'environment': {'HOST': 'sftp', 'PIN': ''}}}}), 'container', 'timestamp',
                 'SFTP host fingerprint ' + pin + '\n']]) as run:
            deployment.pin_local_sftp(['docker','compose'], self.root, plan)
            self.assertEqual(run.call_args.args[0][-1], 'container')
        self.assertEqual(file.read_bytes(), b'# preserved\r\nENGINE_SFTP_HOST_FINGERPRINT=' + pin.encode() + b'\r\n')
        for previous, output, mismatch in [(pin, pin, False), (pin, '', False), ('SHA256:' + 'B' * 43, pin, True)]:
            replies = [json.dumps({'services': {'pin': {'environment': {'HOST': 'sftp', 'PIN': previous}}}}),
                       'container', 'timestamp', 'SFTP host fingerprint ' + output]
            with patch.object(deployment, 'run', side_effect=[
                    subprocess.CompletedProcess([], 0, value, '') for value in replies]):
                if mismatch:
                    with self.assertRaisesRegex(deployment.DeployError, '指纹|FINGERPRINT'):
                        deployment.pin_local_sftp(['docker', 'compose'], self.root, plan)
                else:
                    deployment.pin_local_sftp(['docker', 'compose'], self.root, plan)
            self.assertEqual(file.read_bytes(), b'# preserved\r\nENGINE_SFTP_HOST_FINGERPRINT=' + pin.encode() + b'\r\n')

    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix='single service ')
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.docker = self.root / 'docker'
        self.docker.mkdir()
        for name in ('mysql', 'redis', 'elasticsearch', 'server', 'full', 'python', 'snapshot'):
            (self.docker / f'docker-compose.{name}.yml').touch()
        for name in ('.env.server', '.env.client'):
            (self.root / name).touch()
        self.containers = []
        inventory = patch.object(deployment, 'compose_containers', return_value=self.containers)
        inventory.start()
        self.addCleanup(inventory.stop)
        config = {'name': 'configured', 'services': {name: {} for name in ('mysql', 'redis', 'elasticsearch', 'python-runtime', 'sdk')}}
        renderer = patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, json.dumps(config), ''))
        renderer.start()
        self.addCleanup(renderer.stop)

    def plan(self, service, **opts):
        return deployment.single_service_plan(['docker-compose'], self.root, service, **opts)[1]

    def container(self, project, base, service, **extra):
        labels = {'project': project, 'service': service, 'project.config_files': str(base), **extra}
        self.containers.append({'Config': {'Labels': {'com.docker.compose.' + k: v for k, v in labels.items()}}})

    def test_unified_start_uses_declared_services_only(self):
        entry = self.docker / 'compose.yaml'
        entry.write_text('name: tianshu\nservices:\n  runtime-sdk:\n    extends: {file: docker-compose.client.yml, service: runtime-sdk}\n')
        args = self.plan('mysql')
        self.assertIn(str(entry), args)
        self.assertLess(args.index(str(self.root / '.env.client')), args.index(str(self.root / '.env.server')))
        self.assertNotIn(str(self.docker / 'docker-compose.mysql.yml'), args)
        with self.assertRaisesRegex(deployment.DeployError, '找不到指定服务'):
            self.plan('sftp')
        self.assertFalse((self.docker / 'rule-engine-sftp').exists())

    def test_first_start_selects_only_requested_service_and_python_overlay(self):
        for name, service, stack in [('mysql', 'mysql', 'mysql'), ('redis', 'redis', 'redis'),
                                     ('es', 'elasticsearch', 'elasticsearch'), ('python', 'python-runtime', 'server')]:
            with self.subTest(name=name):
                args = self.plan(name)
                self.assertEqual(args[0], 'docker-compose')
                self.assertIn(str(self.docker / f'docker-compose.{stack}.yml'), args)
                self.assertEqual(args[args.index('up'):], ['up', '-d', '--no-deps',
                                 '--remove-orphans=false', '--wait', '--wait-timeout', '300', service])
                self.assertEqual('--profile' in args, name == 'python')
                if name == 'python':
                    self.assertIn(str(self.docker / 'docker-compose.python.yml'), args)

    def test_probe_checks_actual_target_before_update_and_preserves_external_endpoints(self):
        config = {'image': 'java-image', 'networks': {'rule-engine': None}, 'environment': {
            'REDIS_HOST': 'redis.site.example', 'REDIS_PORT': '26379', 'REDIS_PASSWORD': 'private'}}
        plan = {'services': ['server'], 'config': {'services': {'server': config}}, 'args': ['docker-compose']}
        with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 1, 'CHECK_FAILED=Redis', '')) as run:
            with self.assertRaisesRegex(deployment.DeployError, 'redis.site.example:26379'):
                deployment.preflight_connections(plan, self.root)
            self.assertNotIn('private', str(run.call_args))
            self.assertIn('--rm', run.call_args.args[0])
            run.return_value = subprocess.CompletedProcess([], 0, '', '')
            deployment.preflight_connections(plan, self.root)

    def test_recovered_replica_reports_oom_without_misclassifying_current_health(self):
        plan = {'config': {'services': {'elasticsearch': {}}}, 'args': ['docker', 'compose']}
        state = {'Running': True, 'OOMKilled': True, 'Health': {'Status': 'healthy'}}
        with patch.object(deployment, '_compose_service_ids', return_value=['a' * 12]), \
                patch.object(deployment, '_inspect_json', side_effect=[state, []]), \
                patch.object(deployment, 'REPORT') as report, redirect_stderr(io.StringIO()) as output:
            self.assertEqual(deployment.inspect_started_service(plan, self.root, 'elasticsearch', audit=True), [])
            self.assertIn('elasticsearch', output.getvalue())
            self.assertIn('内存不足', output.getvalue())
            self.assertEqual('OOMKilled', report.component.call_args.args[0])
            report.replica.assert_called_once_with('通过')

    def test_runtime_check_rejects_container_environment_drift(self):
        plan = {'project': 'site', 'services': ['server'], 'counts': {'server': 1},
                'args': ['docker', 'compose'],
                'config': {'services': {'server': {'environment': {'REDIS_HOST': 'redis'},
                                                    'networks': ['rule-engine'], 'healthcheck': {'test': ['CMD']}}},
                           'networks': {'rule-engine': {'name': 'site-engine'}}}}
        def inspect(command, **_):
            template = command[command.index('--format') + 1]
            if template == '{{json .State}}':
                return subprocess.CompletedProcess(command, 0, json.dumps({'Running': True,
                                                                              'Health': {'Status': 'healthy'}}), '')
            if template == '{{json .Config.Env}}':
                return subprocess.CompletedProcess(command, 0, json.dumps(['REDIS_HOST=other']), '')
            if template == '{{json .NetworkSettings.Networks}}':
                return subprocess.CompletedProcess(command, 0, json.dumps({'site-engine': {}}), '')
            raise AssertionError(command)
        def invoke(command, **kwargs):
            if command[-3:-1] == ['ps', '-q']:
                return subprocess.CompletedProcess(command, 0, 'a' * 12 + '\n', '')
            return inspect(command, **kwargs)
        with patch.object(deployment, 'run', side_effect=invoke):
            with self.assertRaisesRegex(deployment.DeployError, 'REDIS_HOST'):
                deployment.verify_started_service(plan, self.root, 'server')

    def test_verify_all_discovers_only_installed_services_including_independent_projects(self):
        self.container('site', self.docker / 'docker-compose.server.yml', 'server')
        self.container('site', self.docker / 'docker-compose.server.yml', 'web')
        self.container('site-storage', self.docker / 'docker-compose.sftp.yml', 'sftp')
        def select(cmd, target, name, project, files):
            return {'services': [name]}, [name]
        with patch.object(Path, 'cwd', return_value=self.root), patch.object(deployment, 'detect_compose'), \
                patch.object(deployment, 'single_service_plan', side_effect=select), \
                patch.object(deployment, 'verify_started_service') as verify:
            deployment.verify_service([])
            self.assertEqual([call.args[-1] for call in verify.call_args_list], ['sftp', 'server', 'web'])

    def test_verify_literal_dollars_are_compared_with_container_values(self):
        self.assertEqual(deployment._service_environment({'environment': {
            'SAMPLE': 'v$$a$$$$b', 'FILTER': '^WEB_$$'}}), {'SAMPLE': 'v$a$$b', 'FILTER': '^WEB_$'})

    def test_verify_reports_latest_component_check_per_node_without_printing_target(self):
        logger = 'nfrastructureComponentConnectionReporter : 基础组件'
        lines = [logger + '连接失败 component=python target=node-a reason=private-error',
                 logger + '连接成功 component=python target=node-a',
                 logger + '连接失败 component=python target=node-b reason=private-error',
                 logger + '未启用 component=kibana']
        result = subprocess.CompletedProcess([], 0, '\n'.join(lines), '')
        with patch.object(deployment, 'run', return_value=result), redirect_stdout(io.StringIO()) as output:
            with self.assertRaisesRegex(deployment.DeployError, 'python'):
                deployment.report_component_checks('id', 'time', self.root, True)
            self.assertIn('kibana=未启用', output.getvalue())
            self.assertNotIn('private', output.getvalue())
            self.assertNotIn('node-', output.getvalue())
            result.stdout += '\n' + logger + '连接成功 component=python target=node-b'
            deployment.report_component_checks('id', 'time', self.root, True)
            self.assertIn('python=连接成功', output.getvalue())

    def test_snapshot_rejects_missing_expired_and_partial_probes_and_retains_python_failures(self):
        import time
        now = int(time.time() * 1000)
        state = {name: {'status': 'UP', 'checkedAt': now} for name in
                 ('mysql', 'redis', 'sftp', 'clamd', 'elasticsearch', 'kibana', 'python-1', 'python-2')}
        env = {'UPLOAD_ANTIVIRUS_HOST': 'scanner', 'RULE_SEARCH_ENABLED': 'true',
               'KIBANA_PUBLIC_URL': 'https://example.org/es', 'RULE_PYTHON_ENDPOINTS': 'a:50051,b:50051'}
        for name, status in [('clamd', 'DOWN'), ('redis', 'DISABLED'), ('python-2', 'DOWN'),
                             ('mysql', 'UNKNOWN'), ('sftp', 'STALE'), ('python-1', 'MISSING')]:
            with self.subTest(name=name, status=status):
                report = deepcopy(state)
                if status == 'STALE':
                    report[name]['checkedAt'] -= 120000
                elif status == 'MISSING':
                    del report[name]
                else:
                    report[name]['status'] = status
                with self.assertRaisesRegex(deployment.DeployError, name.split('-')[0]):
                    deployment.check_snapshot('abc', report, env, now - 300000, True)
        self.assertFalse(deployment.check_snapshot('abc', state, env, now - 1000, True))
        state['clamd']['status'] = 'DOWN'
        self.assertTrue(deployment.check_snapshot('abc', state, env, now - 1000, False))
        with self.assertRaisesRegex(deployment.DeployError, 'mysql'):
            deployment.check_snapshot('abc', state, env, now + 1000, False)

    def test_log_tail_cannot_certify_current_state_after_rotation(self):
        log = 'InfrastructureComponentConnectionReporter : 基础组件连接成功 component=redis target=spring.data.redis'
        for payload in ('', 'truncated', '{}'):
            with self.subTest(payload=payload), patch.object(deployment, 'run', side_effect=[
                    subprocess.CompletedProcess([], 0, payload, ''), subprocess.CompletedProcess([], 0, log, '')]):
                with self.assertRaisesRegex(deployment.DeployError, '缺少实时组件快照'):
                    deployment.read_component_checks('id', '2026-01-01T01:02:03.123456789Z', self.root,
                                                     {'UPLOAD_ANTIVIRUS_HOST': 'scanner'}, True, False)

    def test_saved_scale_and_deployment_scale_override_partial_inventory(self):
        config = {'name': 'site', 'services': {'server': {'scale': 2}, 'web': {}, 'python-runtime': {}}}
        entry = self.docker / 'compose.yaml'
        entry.touch()
        self.container('site', entry, 'python-runtime')
        with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, json.dumps(config), '')):
            plans = deployment.discover_plans(['docker', 'compose'], self.root)
            self.assertEqual(plans[0]['services'], ['python-runtime', 'server', 'web'])
            self.container('site', entry, 'server')
            plan, args = deployment.single_service_plan(['docker', 'compose'], self.root, 'server')
            self.assertEqual(deployment._expected_replicas(plan, 'server'), 2)
            self.assertNotIn('server=1', args)
            (self.root / 'config').mkdir()
            (self.root / 'config/.env.server').touch()
            saved = {'project': 'site', 'files': ['docker/compose.yaml'], 'services': ['server','web'],
                     'counts': {'server': 3, 'web': 1}}
            (self.root / deployment.LAYOUT_FILE).write_text(json.dumps({'projects': [saved]}))
            plan, args = deployment.single_service_plan(['docker', 'compose'], self.root, 'server')
            self.assertIn('server=3', args)
            self.assertEqual(deployment._expected_replicas(plan, 'server'), 3)
            self.assertEqual(deployment.discover_plans(['docker', 'compose'], self.root)[0]['counts']['server'], 3)

    def test_invalid_login_and_endpoint_settings_are_rejected_before_restart(self):
        for env, expected in [
                ({'RULE_GLOBAL_ACCESS_ENABLED': 'true', 'RULE_GLOBAL_ACCESS_PUBLIC_KEY': ''}, 'RULE_GLOBAL_ACCESS_PUBLIC_KEY'),
                ({'RULE_PYTHON_ENDPOINTS': 'qa_east-python-api:50051'}, 'RULE_PYTHON_ENDPOINTS'),
                ({'RULE_PYTHON_ENDPOINTS': 'worker:70001'}, 'RULE_PYTHON_ENDPOINTS'),
                ({'RULE_PYTHON_ENDPOINTS': 'worker:50051', 'PYTHON_MANAGEMENT_TOKEN': 'a' * 32,
                  'PYTHON_EXECUTION_TOKEN': 'a' * 32}, '令牌'),
                ({'RULE_SEARCH_ENABLED': 'true', 'RULE_SEARCH_URL': 'bad-url'}, 'RULE_SEARCH_URL')]:
            with self.subTest(setting=expected), self.assertRaisesRegex(deployment.DeployError, expected):
                deployment.validate_server_settings(env)
        deployment.validate_server_settings({'RULE_SEARCH_ENABLED': 'false', 'RULE_SEARCH_URL': 'bad-url'})

    def test_missing_recorded_service_cannot_be_recovered_into_another_project_directory(self):
        entry = self.docker / 'compose.yaml'
        entry.touch()
        self.container('site', self.root.parent / 'other/docker/compose.yaml', 'server')
        record = {'project': 'site', 'files': ['docker/compose.yaml'], 'services': ['server', 'web'],
                  'counts': {'server': 2, 'web': 1}}
        (self.root / deployment.APP_RECORD).write_text(json.dumps({'projects': [record]}))
        response = json.dumps({'name': 'site', 'services': {'server': {}, 'web': {}}})
        with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, response, '')):
            with self.assertRaisesRegex(deployment.DeployError, '其他安装目录'):
                deployment.discover_plans(['docker', 'compose'], self.root)

    def test_authorization_uses_the_same_dollars_as_server(self):
        config = {'services': {'server': {'environment': {'RULE_SEARCH_PASSWORD': 'pass$$word$$$$'}}}}
        self.assertEqual(deployment.authorization_environment(config, 'server')['RULE_SEARCH_PASSWORD'], 'pass$word$$')

    def test_start_error_reports_safe_cause_without_echoing_credentials(self):
        logs = 'Caused by: RedisConnectionFailureException private-example-password'
        with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, logs, '')), \
                redirect_stderr(io.StringIO()) as output:
            deployment.report_start_failure({'args': ['docker', 'compose']}, self.root, 'server', 'timestamp')
        self.assertIn('Redis 连接失败', output.getvalue())
        self.assertNotIn('private-example-password', output.getvalue())

    def test_existing_custom_stack_keeps_env_workdir_overrides_and_replicas(self):
        files = [self.docker / 'docker-compose.full.yml', self.docker / 'docker-compose.snapshot.yml']
        env = self.root / '.env.server'
        for _ in range(2):
            self.container('actual', ','.join(map(str, files)), 'mysql',
                           **{'project.working_dir': str(self.docker), 'project.environment_file': str(env)})
        args = self.plan('mysql')
        self.assertEqual(args[args.index('--project-name') + 1], 'actual')
        self.assertEqual(args[args.index('--project-directory') + 1], str(self.docker))
        self.assertEqual([args[i+1] for i, flag in enumerate(args) if flag == '-f'], list(map(str, files)))
        self.assertEqual([args[i+1] for i, flag in enumerate(args) if flag == '--env-file'], [str(env)])
        self.assertEqual(args[-3:], ['--scale', 'mysql=2', 'mysql'])
        self.assertRaises(deployment.DeployError, self.plan, 'mysql', files=[self.docker / 'docker-compose.mysql.yml'])

    def test_shared_full_topology_recovers_without_containers_and_uses_active_config(self):
        (self.root / 'config').mkdir()
        self.assertRaisesRegex(deployment.DeployError, '布局|deployment-layout', self.plan, 'redis')
        for name in ('.env.server', '.env.client'):
            (self.root / 'config' / name).touch()
        record = {'project': 'old-project', 'files': ['docker/docker-compose.full.yml'],
                  'services': ['server'], 'counts': {'server': 2}}
        (self.root / deployment.LAYOUT_FILE).write_text(json.dumps({'projects': [record]}))
        args = self.plan('python')
        self.assertIn('old-project', args)
        self.assertIn(str(self.docker / 'docker-compose.full.yml'), args)
        self.assertIn(str(self.root / 'config/.env.client'), args)
        self.assertNotIn(str(self.root / '.env.server'), args)
        self.assertEqual(self.plan('sdk')[-1], 'sdk')

    def test_rejects_foreign_project_and_ambiguous_local_candidates(self):
        self.container('configured', self.root.parent / 'other/docker/docker-compose.redis.yml', 'redis')
        self.assertRaisesRegex(deployment.DeployError, '其他安装', self.plan, 'redis')
        self.containers.clear()
        for project in ('first', 'second'):
            self.container(project, self.docker / 'docker-compose.full.yml', 'mysql')
        self.assertRaisesRegex(deployment.DeployError, '多套', self.plan, 'mysql')
        self.assertIn('second', self.plan('mysql', project='second'))

    def test_release_worker_of_this_installation_does_not_block_future_service_starts(self):
        self.container('configured', self.root / 'releases/new/docker/es-authorization.compose.yml', 'es-authorization')
        labels = self.containers[-1]['Config']['Labels']
        labels['com.docker.compose.oneoff'] = 'True'
        labels[deployment.PENDING_LABEL] = deployment.pending_owner(self.root, 'configured')
        self.assertEqual(self.plan('mysql')[-1], 'mysql')
        labels[deployment.PENDING_LABEL] = deployment.pending_owner(self.root.parent, 'configured')
        self.assertRaisesRegex(deployment.DeployError, '其他安装', self.plan, 'mysql')

    def test_preview_and_failed_start_do_not_leave_a_lock_or_enter_the_update_path(self):
        lock = self.root / '.deploy.lock'
        with patch.object(Path, 'cwd', return_value=self.root), \
                patch.object(deployment, 'detect_compose', return_value=['docker-compose']), \
                patch.object(subprocess, 'run') as execute:
            deployment.start_service(['redis', '--dry-run'])
            execute.assert_not_called()
            lock.mkdir()
            self.assertRaises(deployment.DeployError, deployment.start_service, ['redis'])
            self.assertTrue(lock.is_dir())
            lock.rmdir()
            execute.return_value = subprocess.CompletedProcess([], 7)
            self.assertRaisesRegex(deployment.DeployError, '退出码 7', deployment.start_service, ['redis'])
            self.assertEqual(execute.call_args.args[0][-1], 'redis')
            self.assertFalse(lock.exists())
            self.assertFalse((self.root / 'releases').exists())

    def test_start_python_uses_local_image_without_building_or_pulling(self):
        plan = {'args': ['docker-compose'],
                'config': {'services': {'python-runtime': {'image': 'fixture-python:1', 'build': {'context': '.'}}}}}
        with patch.object(deployment, 'single_service_plan', return_value=(plan, ['docker-compose', 'up', 'python-runtime'])), \
                patch.object(deployment, 'verify_started_service') as verify, \
                patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, '', '')) as execute, \
                patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 0)) as start:
            deployment.start_requested(['docker-compose'], self.root, ['python'])
        verify.assert_called_once_with(plan, self.root, 'python-runtime')
        execute.assert_called_once_with(['docker', 'image', 'inspect', '--format', '{{.Id}}', 'fixture-python:1'],
                                        cwd=self.root, check=False)
        self.assertEqual(start.call_args.args[0],
                         ['docker-compose', 'up', '--no-build', '--pull', 'never', 'python-runtime'])

    def test_offline_python_start_rejects_missing_image_before_compose_up(self):
        plan = {'args': ['docker-compose'],
                'config': {'services': {'python-runtime': {'image': 'fixture-python:1', 'build': {'context': '.'}}}}}
        with patch.object(deployment, 'single_service_plan', return_value=(plan, ['docker-compose', 'up', 'python-runtime'])), \
                patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 1, '', '')) as execute, \
                patch.object(subprocess, 'run') as start:
            with self.assertRaisesRegex(deployment.DeployError, 'docker load'):
                deployment.start_requested(['docker-compose'], self.root, ['python'], python_offline=True)
        self.assertEqual(execute.call_count, 1)
        start.assert_not_called()

    def test_registry_failure_identifies_python_build_proxy_without_printing_response(self):
        plan = {'args': ['docker-compose'],
                'config': {'services': {'python-runtime': {'image': 'fixture-python:1', 'build': {'context': '.'}}}}}
        with patch.object(deployment, 'single_service_plan', return_value=(plan, ['docker-compose', 'up', 'python-runtime'])), \
                patch.object(deployment, 'run', side_effect=[
                    subprocess.CompletedProcess([], 1, '', ''),
                    subprocess.CompletedProcess([], 1, '', 'proxyconnect tcp: connection refused; private diagnostic')]), \
                patch.object(subprocess, 'run') as start:
            with self.assertRaisesRegex(deployment.DeployError, '代理.*--python-offline') as error:
                deployment.start_requested(['docker-compose'], self.root, ['python'])
        self.assertNotIn('private diagnostic', str(error.exception))
        start.assert_not_called()

    def test_occupied_kibana_port_reports_actual_owner_before_authorization(self):
        plan = {'project': 'site-kibana', 'config': {'services': {'kibana': {
            'ports': [{'target': 5601, 'published': '28092', 'host_ip': '127.0.0.1', 'protocol': 'tcp'}]}}}}
        port_owner = {'name': '/site-elasticvue', 'project': 'legacy', 'service': 'elasticvue',
                      'ports': {'8080/tcp': [{'HostIp': '0.0.0.0', 'HostPort': '28092'}]}}
        with patch.object(deployment, 'single_service_plan', return_value=(plan, ['docker-compose', 'up', 'kibana'])), \
                patch.object(deployment, 'run', side_effect=[
                    subprocess.CompletedProcess([], 0, 'a' * 64 + '\n', ''),
                    subprocess.CompletedProcess([], 0, json.dumps(port_owner), '')]), \
                patch.object(deployment, 'authorize_search') as authorize, patch.object(subprocess, 'run') as start:
            with self.assertRaisesRegex(deployment.DeployError, '28092.*site-elasticvue'):
                deployment.start_requested(['docker-compose'], self.root, ['kibana'])
        authorize.assert_not_called()
        start.assert_not_called()


class DeployTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='tianshu deploy ')
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        self.target = self.root / 'installation'
        self.release = self.target / 'releases/release'
        self.commands = []
        self.fail_start = False
        self.schema_logs = ''
        self.fail_migration = False
        self.layout_mode = False
        self.fail_layout_service = None
        self.fail_new_config = False
        self.search_settings = {}
        self.managed = 'auto'
        self.search_enabled = 'true'
        self.ca_file = ''
        self.auth_status = 0
        self.auth_environment = {}
        self.auth_probe = {'ES_URL': 'http://elasticsearch:9200', 'HOST_PORT': '9200', 'HAS_ADMIN': 'true',
                           'HAS_WRITER': 'true', 'HAS_PASSWORD': 'true', 'HAS_API_KEY': ''}
        self.auth_stderr = 'sensitive server response'
        self.pending_worker = None
        self.worker_timeout = False
        self.keep_old_data_path = False
        self.orphan_sdk = False
        self.corrupt_sdk_copy = False
        self.sdk_payload = b'container-sdk-version'
        self.sdk_env = ['SDK_ACCESS_TOKEN=active-sdk']
        self.sdk_payloads = {}
        self.files = {
            '.env.server': 'secret-server', '.env.client': 'secret-client',
            'uploaded-package.zip': 'keep-uploaded-archive',
            'docker/docker-compose.server.yml': 'original-compose',
            'docker/docker-compose.client.yml': 'original-client-compose',
            'docker/nginx/default.conf': 'original-nginx',
            'docker/rule-engine-mysql/data/keep': 'mysql-data',
            'docker/rule-engine-redis/data/keep': 'redis-data',
            'docker/rule-engine-kafka/start-kafka.sh': 'original-kafka',
            'docker/runtime/server.jar': 'old-server',
            'docker/runtime/runtime.jar': 'old-runtime',
            'docker/runtime/dist/index.html': 'old-index',
            'docker/runtime/dist/obsolete.js': 'old-asset',
        }
        for name, content in self.files.items():
            self.write(self.target / name, content)
        for name, content in {'deploy.py': 'entry', 'BUILD-INFO.txt': 'version',
                              'docker/runtime/server.jar': 'new-server',
                              'docker/runtime/runtime.jar': 'new-runtime',
                              'docker/runtime/dist/index.html': 'new-index',
                              'docker/runtime/dist/new.js': 'new-asset'}.items():
            self.write(self.release / name, content)
        lines = [hashlib.sha256(p.read_bytes()).hexdigest() + '  ' + p.relative_to(self.release).as_posix()
                 for p in self.release.rglob('*') if p.is_file()]
        self.write(self.release / 'SHA256SUMS.txt', '\n'.join(lines) + '\n')
        self.containers = [self.container('server'), self.container('server'),
                           self.container('web'), self.container('runtime-sdk', client=True)]

    @staticmethod
    def write(file, text):
        file.parent.mkdir(parents=True, exist_ok=True)
        file.write_text(text, encoding='utf-8')

    def container(self, service, client=False):
        return {'Config': {'Labels': {'com.docker.compose.service': service,
                                      'com.docker.compose.project': 'original-client' if client else 'original-server',
                                      'com.docker.compose.project.config_files': str(self.target / ('docker/docker-compose.client.yml' if client else 'docker/docker-compose.server.yml'))}}}

    def fake_run(self, command, cwd=None, check=True, env=None, input_text=None):
        self.commands.append(command)
        output = ''
        if '--check-infrastructure' in (input_text or ''):
            role = json.loads(input_text)['services']['tianshu-protocol-probe']['environment']['TIANSHU_PROBE_ROLE']
            output = 'CHECK_OK=' + role
        elif command[:2] == ['docker', 'exec'] and command[-1] == '/tmp/tianshu-component-checks.json':
            import time
            output = json.dumps({key: {'status': 'UP' if enabled else 'DISABLED', 'checkedAt': int(time.time()*1000)}
                                 for key, enabled in deployment.expected_checks(self.search_settings).items()})
        elif 'logs' in command:
            output = self.schema_logs
        elif 'ps' in command and '-q' in command:
            service = command[-1]
            output = ' '.join(format(index + 1, 'x').rjust(12, '0') for index, item in enumerate(self.containers)
                              if item['Config']['Labels'].get('com.docker.compose.service') == service)
        elif command[1:3] == ['ps', '-aq']:
            output = ' '.join(str(i) for i in range(len(self.containers)))
        elif command[:3] == ['docker', 'ps', '--all']:
            if self.pending_worker is not None:
                owner, name, project, identifier = self.pending_worker
                filters = {command[i+1] for i,v in enumerate(command) if v == '--filter'}
                self.assertTrue({'name=^/' + name + '$', 'label=' + deployment.PENDING_LABEL + '=' + owner,
                                 'label=com.docker.compose.project=' + project,
                                 'label=com.docker.compose.service=es-authorization'} <= filters)
                self.assertIn('--no-trunc', command)
                output = identifier
        elif command[:3] == ['docker', 'rm', '-f']:
            self.assertEqual(command[-1], self.pending_worker[-1])
            self.pending_worker = None
        elif command[1] == 'inspect':
            if any(deployment.PENDING_LABEL in part for part in command):
                owner, name, project, identifier = self.pending_worker
                self.assertEqual(command[-1], identifier)
                output = ' '.join(('/' + name, owner, project, 'es-authorization'))
            elif '{{json .Mounts}}' in command:
                output = json.dumps(self.live_mounts[int(command[-1])])
            elif '{{json .State}}' in command:
                output = json.dumps({'Running': True, 'StartedAt': '2025-01-01T00:00:00.000000000Z'})
            elif '{{json .NetworkSettings.Networks}}' in command:
                output = json.dumps({})
            elif '{{json .Config.Env}}' in command:
                identifier = command[-1]
                index = int(identifier, 16) - 1 if len(identifier) >= 12 else int(identifier, 16)
                service = self.containers[index]['Config']['Labels'].get('com.docker.compose.service') if 0 <= index < len(self.containers) else ''
                values = self.search_settings if service == 'server' else (
                    dict(item.split('=', 1) for item in self.sdk_env if '=' in item)
                    if service in ('runtime-sdk', 'sdk') else {})
                output = json.dumps([key + '=' + str(value) for key, value in values.items()])
            else:
                self.assertIn('{{json .Config.Labels}}', command)
                output = '\n'.join(json.dumps(c['Config']['Labels']) for c in self.containers)
        elif 'config' in command and input_text:
            probe = json.loads(input_text)['services']['options']['environment']
            self.assertIn('MANAGED', probe)
            return subprocess.CompletedProcess(command, 0, json.dumps({'services': {'options': {'environment':
                    {**self.auth_probe, 'MANAGED': self.managed, 'SEARCH_ENABLED': self.search_enabled,
                     'CA_HOST_FILE': self.ca_file}}}}), '')
        elif command[-1] == '--retry-unavailable':
            self.assertIsNone(self.pending_worker)
            owner = command[command.index('--label')+1].split('=', 1)[1]
            self.pending_worker = (owner, command[command.index('--name')+1], command[command.index('--project-name')+1],
                                   'b' * 64)
            if self.worker_timeout:
                raise subprocess.TimeoutExpired(command, 1800)
            output = self.pending_worker[-1]
        elif command[-1] in ('es-authorization', 'kibana-bootstrap') and 'run' in command:
            self.auth_environment = env
            return subprocess.CompletedProcess(command, self.auth_status, '', self.auth_stderr)
        elif 'config' in command:
            compose_file = Path(command[command.index('-f') + 1])
            if compose_file.name == 'docker-compose.elasticsearch.yml':
                mounts = [{'type': 'bind', 'source': str(compose_file.parent / 'rule-engine-elasticsearch' / folder),
                           'target': '/usr/share/elasticsearch/' + folder} for folder in ('data', 'logs')]
                return subprocess.CompletedProcess(command, 0, json.dumps({
                    'name': 'original-es', 'services': {'elasticsearch': {'volumes': mounts}}}), '')
            services = ['runtime-sdk'] if any('docker-compose.client.yml' in str(x) for x in command) else ['server', 'web']
            config = {'name': 'env-default-project', 'services': {}}
            base = Path(command[command.index('-f') + 1]).parent.parent
            if self.layout_mode and self.fail_new_config and base == self.target:
                raise deployment.DeployError('new config failed')
            runtime = self.target / 'docker/runtime'
            if self.layout_mode:
                runtime = self.target / 'deploy-prod/current' if base == self.target else base / 'docker/runtime'
                if self.orphan_sdk and services == ['runtime-sdk'] and base != self.target:
                    env_file = Path(command[command.index('--env-file') + 1])
                    if 'RUNTIME_DIR=./runtime' not in env_file.read_text():
                        runtime = self.target / 'docker/runtime'
            for service in services:
                name, mount = deployment.ARTIFACTS[service]
                config['services'][service] = {'volumes': [{'type': 'bind', 'source': str(runtime / name), 'target': mount}]}
                if service == 'server':
                    config['services'][service]['environment'] = self.search_settings
                if service == 'runtime-sdk':
                    config['services'][service]['environment'] = {'SDK_ACCESS_TOKEN': 'active-sdk'}
            if self.layout_mode and 'server' in services:
                config['services']['mysql'] = {'volumes': [{'type': 'bind', 'source': str(base / 'docker/rule-engine-mysql/data'), 'target': '/var/lib/mysql'}]}
                if self.keep_old_data_path and base == self.target:
                    config['services']['mysql']['volumes'][0]['source'] = str(self.target / 'deploy-prod/docker/rule-engine-mysql/data')
                config['services']['redis'] = {'volumes': [{'type': 'bind', 'source': str(base / 'docker/rule-engine-redis/data'), 'target': '/data'}]}
                config['services']['kafka'] = {'volumes': [{'type': 'volume', 'source': 'kafka-data', 'target': '/var/lib/kafka/data'}]}
                config['volumes'] = {'kafka-data': {'name': 'original-server_kafka-data'}}
            else:
                config['services']['mysql'] = {'image': 'must-not-start'}
            output = json.dumps(config)
        elif command[:2] == ['docker', 'exec'] and 'sha256sum' in command:
            output = hashlib.sha256(self.sdk_payloads.get(command[2], self.sdk_payload)).hexdigest() + '  /app/app.jar\n'
        elif 'up' in command and self.fail_start and command[-1] == 'web':
            raise deployment.DeployError('readiness failed')
        elif 'up' in command and not self.layout_mode:
            count = sum(c['Config']['Labels']['com.docker.compose.service'] == command[-1] for c in self.containers)
            expected = int(command[command.index('--scale') + 1].split('=')[1]) if '--scale' in command else 1
            for _ in range(count, expected):
                item = self.container(command[-1], client=command[-1] == 'runtime-sdk')
                item['Config']['Labels']['com.docker.compose.project'] = command[command.index('--project-name') + 1]
                item['Config']['Labels']['com.docker.compose.project.config_files'] = ','.join(
                    command[i + 1] for i, option in enumerate(command) if option == '-f')
                self.containers.append(item)
        elif 'up' in command and self.layout_mode:
            base = Path(command[command.index('-f') + 1]).parent.parent
            if command[-1] == self.fail_layout_service and base == self.target:
                raise deployment.DeployError('infrastructure start failed')
            for item in self.containers:
                labels = item['Config']['Labels']
                if labels['com.docker.compose.service'] == command[-1]:
                    labels['com.docker.compose.project.config_files'] = str(base / 'docker' / Path(labels['com.docker.compose.project.config_files']).name)
        elif command[0] == 'bash':
            self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'old-server')
            self.assertTrue(any('stop' in c for c in self.commands))
            self.assertEqual(env['TIANSHU_RELEASE_DIR'], str(self.release))
            if self.fail_migration:
                raise deployment.DeployError('migration failed')
        return subprocess.CompletedProcess(command, 0, output, '')

    def deploy(self, **kwargs):
        with patch.object(deployment, 'run', side_effect=self.fake_run):
            deployment.deploy(self.release, self.target, ['docker', 'compose'], **kwargs)

    def prepare_auth_release(self):
        resources = list(deployment.AUTH_FILES) + [
            'docker/docker-compose.kibana.yml', 'docker/docker-compose.kibana.ca.yml',
            'docker/rule-engine-elasticsearch/bootstrap_kibana.py',
            'docker/rule-engine-elasticsearch/kibana_access.py', 'docker/rule-engine-elasticsearch/log_replica_policy.py']
        with (self.release / 'SHA256SUMS.txt').open('a', encoding='utf-8') as manifest:
            for name in resources:
                self.write(self.release / name, 'checked ' + name)
                manifest.write(deployment.digest(self.release / name) + '  ' + name + '\n')
        self.write(self.target / deployment.AUTH_RELEASE, self.release.relative_to(self.target).as_posix())

    def test_zip_update_runs_verified_job_before_stop_and_rejects_credentials_without_disclosure(self):
        self.prepare_auth_release()
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true', 'RULE_SEARCH_PASSWORD': 'site-secret'}
        self.ca_file = str(self.root / 'es-ca.pem')
        self.auth_status = 1
        stream = io.StringIO()
        with redirect_stdout(stream), self.assertRaises(deployment.DeployError) as error:
            self.deploy()
        jobs = [c for c in self.commands if c[-1] == 'es-authorization']
        self.assertEqual(len(jobs), 1)
        self.assertIn('original-server', jobs[0])
        self.assertIn(str(self.release / 'docker/es-authorization.ca.yml'), jobs[0])
        self.assertEqual(jobs[0][-5:], ['run', '--rm', '--no-deps', '-T', 'es-authorization'])
        self.assertEqual(self.auth_environment['RULE_SEARCH_PASSWORD'], 'site-secret')
        self.assertEqual(self.auth_environment['COMPOSE_REMOVE_ORPHANS'], 'false')
        self.assertNotIn('site-secret', str(jobs) + stream.getvalue() + str(error.exception))
        self.assertNotIn('sensitive server response', str(error.exception))
        self.assertFalse(any('stop' in c for c in self.commands))
        self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'old-server')

    def test_only_transient_unavailability_in_auto_mode_allows_server_update(self):
        self.prepare_auth_release()
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.auth_status = 75
        self.managed = 'true'
        self.assertRaises(deployment.DeployError, self.deploy)
        self.assertFalse(any('stop' in c for c in self.commands))
        self.commands.clear()
        self.managed = 'auto'
        output = io.StringIO()
        with redirect_stdout(output):
            self.deploy()
        self.assertIn('授权待处理', output.getvalue())
        owner = deployment.pending_owner(self.target, 'original-server')
        self.assertIn('docker logs ' + deployment.pending_name(owner), output.getvalue())
        retry = next(c for c in self.commands if c[-1] == '--retry-unavailable')
        self.assertIn('--rm', retry)
        self.assertIn('-d', retry)
        self.assertIn('--no-deps', retry)
        self.assertIn(deployment.PENDING_LABEL + '=' + owner, retry)
        self.assertLess(next(i for i,c in enumerate(self.commands) if c[-1] == 'es-authorization'),
                        next(i for i,c in enumerate(self.commands) if 'stop' in c))

    def test_server_replaces_only_its_owned_worker_and_cleans_it_when_auth_is_disabled(self):
        self.prepare_auth_release()
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.auth_status = 75
        self.deploy()
        self.commands.clear()
        self.deploy()
        deletion = ['docker', 'rm', '-f', 'b' * 64]
        self.assertLess(self.commands.index(deletion), next(i for i,c in enumerate(self.commands) if c[-1] == '--retry-unavailable'))
        self.assertIsNotNone(self.pending_worker)
        self.commands.clear()
        self.managed = 'false'
        self.deploy()
        self.assertIn(deletion, self.commands)
        self.assertIsNone(self.pending_worker)
        self.assertFalse(any(c[-1] in ('es-authorization', '--retry-unavailable') for c in self.commands))

    def test_background_launch_timeout_reclaims_its_own_container_and_keeps_old_server_running(self):
        self.prepare_auth_release()
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.auth_status = 75
        self.worker_timeout = True
        self.assertRaises(subprocess.TimeoutExpired, self.deploy)
        self.assertFalse(any('stop' in c for c in self.commands))
        self.assertIsNone(self.pending_worker)
        self.assertIn(['docker', 'rm', '-f', 'b' * 64], self.commands)

    def test_cleanup_leaves_same_named_container_with_wrong_owner_untouched(self):
        owner = deployment.pending_owner(self.target, 'original-server')
        outputs = [subprocess.CompletedProcess([], 0, 'a' * 64, ''),
                   subprocess.CompletedProcess([], 0, '/' + deployment.pending_name(owner) + ' other original-server es-authorization', '')]
        with patch.object(deployment, 'run', side_effect=outputs) as invoke:
            deployment.remove_pending_authorization(self.target, 'original-server')
        self.assertEqual([c.args[0][1] for c in invoke.call_args_list], ['ps', 'inspect'])

    def test_auto_external_or_undelegated_search_skips_helper_files_and_network(self):
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.auth_probe['ES_URL'] = 'https://external.example'
        self.deploy()
        self.auth_probe.update(ES_URL='http://127.0.0.1:19200', HOST_PORT='19200', HAS_ADMIN='')
        self.deploy()
        self.assertFalse(any(c[-1] in ('es-authorization', '--retry-unavailable') for c in self.commands))
        self.auth_probe.update(HAS_WRITER='', HAS_PASSWORD='')
        self.assertRaisesRegex(deployment.DeployError, '写入用户名和密码', self.deploy)
        self.auth_probe['HAS_API_KEY'] = 'true'
        self.deploy()
        self.auth_probe['HAS_ADMIN'] = 'true'
        self.assertRaisesRegex(deployment.DeployError, '完整 ZIP', self.deploy)

    def test_actionable_auth_diagnostics_discard_other_stderr_lines(self):
        self.prepare_auth_release()
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.auth_status = 1
        self.auth_stderr = 'private-data\nTIANSHU_ES_AUTH_ERROR [WRITER_CREDENTIALS] 写入凭据无效'
        with self.assertRaises(deployment.DeployError) as error:
            self.deploy()
        self.assertIn('WRITER_CREDENTIALS', str(error.exception))
        self.assertNotIn('private-data', str(error.exception))
        self.assertIsNone(self.pending_worker)

    def test_missing_writer_reports_active_environment_before_starting_a_job(self):
        self.prepare_auth_release()
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.auth_probe.update(HAS_WRITER='true', HAS_PASSWORD='')
        with self.assertRaises(deployment.DeployError) as error:
            self.deploy()
        self.assertIn(str(self.target / '.env.server'), str(error.exception))
        self.assertIn('RULE_SEARCH_PASSWORD', str(error.exception))
        self.assertNotIn('RULE_SEARCH_USERNAME', str(error.exception))
        self.assertFalse(any(c[-1] == 'es-authorization' or 'stop' in c for c in self.commands))

    def test_bundled_kibana_missing_writer_reports_active_environment_before_authorization(self):
        self.prepare_auth_release()
        self.auth_probe.update(HAS_WRITER='true', HAS_PASSWORD='')
        plan = {'project': 'site-kibana', 'env_files': [self.target / '.env.server'],
                'config': {'services': {'kibana': {'environment': {'ELASTICSEARCH_HOSTS': '["http://elasticsearch:9200"]'},
                                                   'volumes': [{'target': '/run/tianshu-kibana', 'source': 'auth',
                                                                'type': 'volume'}]}},
                           'volumes': {'auth': {'name': 'site-kibana-service-auth'}}}}
        with patch.object(deployment, 'run', side_effect=self.fake_run):
            with self.assertRaisesRegex(deployment.DeployError, r'\.env\.server.*RULE_SEARCH_PASSWORD'):
                deployment.authorize_search(['docker', 'compose'], self.target, plan, 'kibana')
        self.assertFalse(any('run' in command for command in self.commands))

    def test_single_start_sequence_and_preview_use_release_job_original_network_envs_and_kibana_token_volume(self):
        self.prepare_auth_release()
        self.ca_file = str(self.root / 'custom-ca.pem')
        env_files = [self.target / 'config/.env.client', self.target / 'config/.env.server']
        services = {'elasticsearch': {}, 'kibana': {'environment': {
            'ELASTICSEARCH_HOSTS': '["https://external-es:9200"]'}, 'volumes': [
                {'target': '/run/tianshu-kibana', 'source': 'tokens', 'type': 'volume'}]}}
        config = {'services': services, 'networks': {'rule-engine': {'name': 'site-net', 'external': True}},
                  'volumes': {'tokens': {'name': 'original-token-volume'}}}
        plan = {'config': config, 'project': 'site-project', 'env_files': env_files}
        def select(command, target, name, *args, **kwargs):
            return plan, command + ['up', deployment.SERVICE_ALIASES.get(name, name)]
        def up(args, **kwargs):
            self.commands.append(args)
            return subprocess.CompletedProcess(args, 0)
        with patch.object(Path, 'cwd', return_value=self.target), \
                patch.object(deployment, 'detect_compose', return_value=['docker-compose']), \
                patch.object(deployment, 'single_service_plan', side_effect=select), \
                patch.object(deployment, 'verify_started_service'), \
                patch.object(deployment, 'run', side_effect=self.fake_run), patch.object(subprocess, 'run', side_effect=up):
            for name, job in [('es', 'es-authorization'), ('kibana', 'kibana-bootstrap')]:
                self.commands.clear()
                stream = io.StringIO()
                with redirect_stdout(stream):
                    deployment.start_service([name, '--dry-run'])
                self.assertIn('run --rm --no-deps -T ' + job, stream.getvalue())
                self.assertFalse(any('run' in c or 'up' in c for c in self.commands))
                deployment.start_service([name])
                actions = [c for c in self.commands if 'run' in c or 'up' in c]
                self.assertEqual([c[-1] for c in actions], ['elasticsearch', job] if name == 'es' else [job, 'kibana'])
                launch = next(c for c in actions if 'run' in c)
                self.assertEqual(launch[0], 'docker-compose')
                self.assertIn('site-project', launch)
                self.assertEqual([launch[i+1] for i,f in enumerate(launch) if f == '--env-file'], list(map(str, env_files)))
                self.assertEqual(self.auth_environment['ENGINE_NETWORK'], 'site-net')
                if name == 'kibana':
                    self.assertIn(str(self.release / 'docker/docker-compose.kibana.ca.yml'), launch)
                    self.assertEqual(self.auth_environment['KIBANA_SERVICE_AUTH_VOLUME'], 'original-token-volume')
                    self.assertEqual(self.auth_environment['KIBANA_ELASTICSEARCH_URL'], 'https://external-es:9200')
            self.auth_status = 75
            self.assertRaises(deployment.DeployError, deployment.start_service, ['es'])
            self.search_enabled = 'false'
            (self.target / deployment.AUTH_RELEASE).unlink()
            self.commands.clear()
            deployment.start_service(['es'])
            self.assertEqual([c[-1] for c in self.commands if 'run' in c or 'up' in c], ['elasticsearch'])

    def test_unmanaged_or_disabled_server_and_client_only_need_no_new_files(self):
        self.search_settings = {'RULE_SEARCH_ENABLED': 'true'}
        self.managed = 'false'
        self.deploy()
        self.assertFalse(any(c[-1] == 'es-authorization' for c in self.commands))
        self.managed = 'true'
        self.commands.clear()
        self.deploy(client_only=True)
        self.assertEqual([c[-1] for c in self.commands if '-' in c or 'run' in c], ['tianshu-protocol-probe'])
        self.assertFalse(any('es-authorization' in c for c in self.commands))
        self.commands.clear()
        self.search_settings['RULE_SEARCH_ENABLED'] = 'false'
        self.deploy()
        self.assertEqual([c[-1] for c in self.commands if '-' in c or 'run' in c], ['tianshu-protocol-probe'] * 2)
        self.assertFalse(any('es-authorization' in c for c in self.commands))

    def test_authorization_pointer_and_scripts_cannot_escape_or_silently_fall_back(self):
        self.prepare_auth_release()
        self.assertEqual(deployment.authorization_release(self.target), self.release)
        deployment.check_authorization_files(self.release, True)
        self.write(self.release / deployment.AUTH_FILES[-1], 'modified')
        self.assertRaisesRegex(deployment.DeployError, '校验失败', deployment.check_authorization_files, self.release, False)
        self.write(self.target / deployment.AUTH_RELEASE, '../untrusted')
        self.assertRaisesRegex(deployment.DeployError, '安装范围', deployment.authorization_release, self.target)
        self.assertRaisesRegex(deployment.DeployError, '完整 ZIP', deployment.check_authorization_files, self.target, False)

    def test_selection_can_omit_unused_ca_but_enabled_ca_must_be_verified(self):
        self.prepare_auth_release()
        for file in ['docker/es-authorization.ca.yml', 'docker/docker-compose.kibana.ca.yml']:
            (self.release / file).unlink()
        for kibana in (False, True):
            deployment.check_authorization_files(self.release, kibana)
            with self.assertRaisesRegex(deployment.DeployError, 'ca.yml'):
                deployment.check_authorization_files(self.release, kibana, require_ca=True)

    def make_nested_legacy(self):
        self.layout_mode = True
        legacy = self.target / 'deploy-prod'
        legacy.mkdir()
        (self.target / 'docker').rename(legacy / 'docker')
        (self.target / 'releases').rename(legacy / 'releases')
        self.release = legacy / 'releases/release'
        self.write(legacy / '.env.server', 'MYSQL_PASSWORD=active-secret\nRUNTIME_DIR=./runtime\n')
        self.write(legacy / '.env.client', 'SDK_ACCESS_TOKEN=active-sdk\nRUNTIME_DIR=./runtime\n')
        self.write(legacy / 'BUILD-INFO.txt', 'old-version')
        self.write(legacy / 'docs/keep', 'old-docs')
        self.containers.extend([self.container(s) for s in ('mysql', 'redis', 'kafka')])
        self.live_mounts = []
        for item in self.containers:
            labels = item['Config']['Labels']
            labels['com.docker.compose.project.config_files'] = str(legacy / 'docker' / Path(labels['com.docker.compose.project.config_files']).name)
            service = labels['com.docker.compose.service']
            if service in deployment.ARTIFACTS:
                name, dest = deployment.ARTIFACTS[service]
                mounts = [{'Type': 'bind', 'Source': str(legacy / 'docker/runtime' / name), 'Destination': dest}]
            elif service == 'kafka':
                mounts = [{'Type': 'volume', 'Name': 'original-server_kafka-data', 'Destination': '/var/lib/kafka/data'}]
            else:
                dest = '/var/lib/mysql' if service == 'mysql' else '/data'
                mounts = [{'Type': 'bind', 'Source': str(legacy / 'docker' / ('rule-engine-' + service) / 'data'), 'Destination': dest}]
            self.live_mounts.append(mounts)
        return legacy

    def adopt(self):
        def copy(container, destination):
            self.commands.append(['docker', 'exec', container, 'cat', '/app/app.jar'])
            destination.write_bytes(b'corrupt' if self.corrupt_sdk_copy else self.sdk_payload)
        with patch.object(deployment, 'run', side_effect=self.fake_run), patch.object(deployment, 'copy_container_file', side_effect=copy):
            deployment.adopt_layout(self.target, ['docker', 'compose'])

    def make_orphan_sdk(self):
        legacy = self.make_nested_legacy()
        self.orphan_sdk = True
        self.write(legacy / '.env.client', 'SDK_ACCESS_TOKEN=active-sdk\nRUNTIME_DIR=' + str(self.target / 'docker/runtime') + '\n')
        self.live_mounts[3][0]['Source'] = str(self.target / 'docker/runtime/runtime.jar')
        return legacy

    def test_adopt_recovers_orphan_sdk_from_container_instead_of_using_different_bundled_jar(self):
        legacy = self.make_orphan_sdk()
        self.adopt()
        self.assertEqual((legacy / 'current/runtime.jar').read_bytes(), self.sdk_payload)
        archive = next((self.target / 'legacy').glob('before-layout-*'))
        self.assertEqual((archive / 'sdk-mount-recovery/runtime-before-recovery.jar').read_text(), 'old-runtime')
        self.assertEqual((archive / 'sdk-mount-recovery/runtime-from-container.jar').read_bytes(), self.sdk_payload)
        self.assertIn(str(self.target / 'docker/runtime'), (archive / 'sdk-mount-recovery/env-original/.env.client').read_text())
        self.assertEqual((self.target / '.env.client').read_text(), 'secret-client')
        copy_index = next(i for i,c in enumerate(self.commands) if 'cat' in c)
        stop_index = next(i for i,c in enumerate(self.commands) if 'stop' in c)
        self.assertLess(copy_index, stop_index)

    def test_orphan_sdk_copy_hash_failure_does_not_stop_services_or_change_old_files(self):
        legacy = self.make_orphan_sdk()
        self.corrupt_sdk_copy = True
        env_before = (legacy / '.env.client').read_bytes()
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertFalse(any('stop' in c for c in self.commands))
        self.assertEqual((legacy / 'docker/runtime/runtime.jar').read_text(), 'old-runtime')
        self.assertEqual((legacy / '.env.client').read_bytes(), env_before)
        self.assertTrue(any('cat' in c for c in self.commands))

    def test_container_jar_copy_uses_raw_binary_without_tty_or_text_decoding(self):
        payload = b'PK\x03\x04\x00\xff\xfe\r\n'
        destination = self.root / 'captured.jar'
        def invoke(command, **kwargs):
            self.assertEqual(command, ['docker', 'exec', 'sdk-id', 'cat', '/app/app.jar'])
            self.assertNotIn('text', kwargs)
            self.assertNotIn('encoding', kwargs)
            kwargs['stdout'].write(payload)
            return subprocess.CompletedProcess(command, 0, b'', b'')
        with patch.object(deployment.subprocess, 'run', side_effect=invoke):
            deployment.copy_container_file('sdk-id', destination)
        self.assertEqual(destination.read_bytes(), payload)

    def test_orphan_sdk_layout_failure_keeps_recovered_live_version_and_working_path(self):
        legacy = self.make_orphan_sdk()
        self.fail_layout_service = 'redis'
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertEqual((legacy / 'docker/runtime/runtime.jar').read_bytes(), self.sdk_payload)
        self.assertIn('RUNTIME_DIR=./runtime', (legacy / '.env.client').read_text())
        self.assertFalse((self.target / deployment.LAYOUT_FILE).exists())

    def test_orphan_sdk_parameter_mismatch_is_rejected_without_disclosing_values(self):
        legacy = self.make_orphan_sdk()
        self.sdk_env = ['SDK_ACCESS_TOKEN=private-live-value']
        with self.assertRaises(deployment.DeployError) as result:
            self.adopt()
        self.assertIn('SDK_ACCESS_TOKEN', str(result.exception))
        self.assertNotIn('private-live-value', str(result.exception))
        self.assertFalse(any('cat' in c or 'stop' in c for c in self.commands))
        self.assertEqual((legacy / 'docker/runtime/runtime.jar').read_text(), 'old-runtime')

    def test_orphan_sdk_replicas_with_different_jars_are_not_merged(self):
        self.make_orphan_sdk()
        self.containers.append(json.loads(json.dumps(self.containers[3])))
        self.live_mounts.append(json.loads(json.dumps(self.live_mounts[3])))
        self.sdk_payloads[str(len(self.containers) - 1)] = b'another-running-sdk'
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertFalse(any('cat' in c or 'stop' in c for c in self.commands))

    def test_adopt_uses_active_inner_env_and_preserves_outer_backup_and_data(self):
        legacy = self.make_nested_legacy()
        self.adopt()
        self.assertEqual((self.target / '.env.server').read_text(), 'secret-server')
        self.assertEqual((self.target / '.env.client').read_text(), 'secret-client')
        active = (self.target / 'config/.env.server').read_text()
        self.assertIn('MYSQL_PASSWORD=active-secret', active)
        self.assertIn('RUNTIME_DIR=../deploy-prod/current', active)
        self.assertEqual((self.target / 'docker/rule-engine-mysql/data/keep').read_text(), 'mysql-data')
        self.assertEqual((self.target / 'docker/rule-engine-redis/data/keep').read_text(), 'redis-data')
        self.assertEqual((legacy / 'current/server.jar').read_text(), 'old-server')
        self.assertEqual((legacy / 'current/BUILD-INFO.txt').read_text(), 'old-version')
        self.assertEqual(set(p.name for p in legacy.iterdir()), {'current', 'releases'})
        archive = next((self.target / 'legacy').glob('before-layout-*'))
        self.assertIn('active-secret', (archive / '.env.server').read_text())
        self.assertEqual((archive / 'docs/keep').read_text(), 'old-docs')
        state = json.loads((self.target / deployment.LAYOUT_FILE).read_text())
        self.assertEqual({p['project'] for p in state['projects']}, {'original-server', 'original-client'})
        self.assertEqual([c[-1] for c in self.commands if 'up' in c], ['mysql', 'redis', 'kafka', 'server', 'web', 'runtime-sdk'])
        self.assertFalse(any('down' in c or 'rm' in c for c in self.commands))

    def test_nested_legacy_is_not_started_using_outer_env_backups(self):
        self.make_nested_legacy()
        self.assertRaises(deployment.DeployError, self.deploy)
        self.assertFalse(self.commands)

    def test_adopt_rebinds_es_data_and_logs_under_the_new_outer_docker_directory(self):
        legacy = self.make_nested_legacy()
        compose_file = legacy / 'docker/docker-compose.elasticsearch.yml'
        self.write(compose_file, 'existing ES configuration')
        es = self.container('elasticsearch')
        es['Config']['Labels'].update({'com.docker.compose.project': 'original-es',
                                       'com.docker.compose.project.config_files': str(compose_file)})
        self.containers.append(es)
        mounts = []
        for name in ('data', 'logs'):
            source = compose_file.parent / 'rule-engine-elasticsearch' / name
            self.write(source / 'keep', name)
            mounts.append({'Type': 'bind', 'Source': str(source), 'Destination': '/usr/share/elasticsearch/' + name})
        self.live_mounts.append(mounts)
        self.adopt()
        self.assertEqual([c[-1] for c in self.commands if 'stop' in c].count('elasticsearch'), 1)
        self.assertEqual([c[-1] for c in self.commands if 'up' in c].count('elasticsearch'), 1)
        for name in ('data', 'logs'):
            self.assertEqual((self.target / 'docker/rule-engine-elasticsearch' / name / 'keep').read_text(), name)
        self.assertTrue(any(p['project'] == 'original-es' and p['services'] == ['elasticsearch']
                            for p in json.loads((self.target / deployment.LAYOUT_FILE).read_text())['projects']))

    def test_missing_layout_record_never_falls_back_to_outer_env_backup(self):
        self.make_nested_legacy()
        self.adopt()
        (self.target / deployment.LAYOUT_FILE).unlink()
        self.commands.clear()
        self.assertRaises(deployment.DeployError, self.deploy)
        self.assertFalse(self.commands)

    def test_adopt_refuses_changed_live_mounts_before_stopping(self):
        self.make_nested_legacy()
        self.live_mounts[-1][0]['Name'] = 'different-kafka-volume'
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertFalse(any('stop' in c for c in self.commands))
        self.assertFalse((self.target / 'docker').exists())

    def test_adopt_failure_restores_old_paths_and_restarts_original_projects(self):
        legacy = self.make_nested_legacy()
        self.fail_layout_service = 'redis'
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertTrue((legacy / 'docker/runtime/server.jar').is_file())
        self.assertFalse((legacy / 'docker/runtime/BUILD-INFO.txt').exists())
        self.assertEqual((legacy / 'docker/rule-engine-mysql/data/keep').read_text(), 'mysql-data')
        self.assertFalse((self.target / 'config').exists())
        self.assertFalse((self.target / 'docker').exists())
        self.assertFalse((self.target / deployment.LAYOUT_FILE).exists())
        self.assertEqual((self.target / '.env.server').read_text(), 'secret-server')
        self.assertIn('original-client', [c for c in self.commands if 'up' in c][-1])

    def test_rollback_continues_after_probe_failure_and_keeps_original_error(self):
        legacy = self.make_nested_legacy()
        self.fail_new_config = True
        def verify(plan, target, service):
            if target == legacy and service == 'mysql':
                raise deployment.DeployError('mysql probe failed')
        with patch.object(deployment, 'verify_started_service', side_effect=verify), redirect_stderr(io.StringIO()) as errors:
            with self.assertRaisesRegex(deployment.DeployError, 'new config failed'):
                self.adopt()
        self.assertEqual([c[-1] for c in self.commands if 'up' in c],
                         ['mysql', 'redis', 'kafka', 'server', 'web', 'runtime-sdk'])
        self.assertIn('mysql probe failed', errors.getvalue())
        self.assertNotIn('已恢复旧目录与旧部署', errors.getvalue())

    def test_adopt_config_failure_after_move_restores_without_using_missing_old_files(self):
        legacy = self.make_nested_legacy()
        self.fail_new_config = True
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertTrue((legacy / 'docker/runtime/server.jar').is_file())
        self.assertTrue((legacy / '.env.server').is_file())
        self.assertFalse((self.target / 'config').exists())
        self.assertFalse((self.target / deployment.LAYOUT_FILE).exists())
        for command in (c for c in self.commands if 'up' in c):
            self.assertEqual(Path(command[command.index('-f') + 1]).parent, legacy / 'docker')

    def test_adopt_rejects_hardcoded_old_data_path_before_starting_new_containers(self):
        legacy = self.make_nested_legacy()
        self.keep_old_data_path = True
        self.assertRaises(deployment.DeployError, self.adopt)
        self.assertEqual((legacy / 'docker/rule-engine-mysql/data/keep').read_text(), 'mysql-data')
        self.assertFalse((self.target / deployment.LAYOUT_FILE).exists())
        for command in (c for c in self.commands if 'up' in c):
            self.assertEqual(Path(command[command.index('-f') + 1]).parent, legacy / 'docker')

    def assert_preflight_failure_keeps_files(self, app_root, exception, message):
        current = app_root / 'current'
        history = app_root / 'history'
        self.write(current / '.server.jar-update-earlier/old', 'recoverable older artifact')
        self.write(history / 'earlier/keep', 'existing release history')

        def contents(folder):
            return {path.relative_to(folder): path.read_bytes() if path.is_file() else None
                    for path in folder.rglob('*')}

        before = contents(current), contents(history)
        self.commands.clear()
        with self.assertRaisesRegex(exception, message):
            self.deploy()
        self.assertEqual(contents(current), before[0])
        self.assertEqual(contents(history), before[1])
        self.assertFalse(any('stop' in cmd or 'up' in cmd for cmd in self.commands))

    def test_second_service_mount_failure_cleans_only_this_preflight(self):
        app_root = self.make_nested_legacy()
        self.adopt()
        discover = deployment.discover_plans

        def missing_web_mount(*args):
            plans = discover(*args)
            plan = next(item for item in plans if 'web' in item['services'])
            self.assertLess(plan['services'].index('server'), plan['services'].index('web'))
            plan['config']['services']['web']['volumes'] = []
            return plans

        with patch.object(deployment, 'discover_plans', side_effect=missing_web_mount):
            self.assert_preflight_failure_keeps_files(app_root, deployment.DeployError, '制品挂载：web')

    def test_build_info_copy_failure_cleans_partial_file_and_all_staged_artifacts(self):
        app_root = self.make_nested_legacy()
        self.adopt()
        copy = deployment.shutil.copy2

        def partial_build_info(src, dst, *args, **kwargs):
            if Path(src) == self.release / 'BUILD-INFO.txt' and Path(dst).parent.name.startswith('.build-info-update-'):
                self.assertTrue(any((app_root / 'current').glob('.dist-update-*/new/index.html')))
                Path(dst).write_bytes(b'partial')
                raise OSError('build info copy interrupted')
            return copy(src, dst, *args, **kwargs)

        with patch.object(deployment.shutil, 'copy2', side_effect=partial_build_info):
            self.assert_preflight_failure_keeps_files(app_root, OSError, 'build info copy interrupted')

    def test_versioned_updates_previous_only_after_success_and_never_restarts_infrastructure(self):
        legacy = self.make_nested_legacy()
        self.adopt()
        self.commands.clear()
        change = 'server-1 | c.h.r.server.schema.MysqlSchemaUpgrade : [SchemaUpgrade] 执行 object=rule_project action=新增索引'
        summary = 'server-1 | c.h.r.server.schema.MysqlSchemaUpgrade : [SchemaUpgrade] 结构就绪 applied=2'
        self.schema_logs = '\n'.join([change, summary, 'other private output'])
        terminal = io.StringIO()
        with redirect_stdout(terminal):
            self.deploy()
        self.assertIn(change, terminal.getvalue())
        self.assertIn(summary, terminal.getvalue())
        self.assertNotIn('other private output', terminal.getvalue())
        read_log = next(i for i, command in enumerate(self.commands) if 'logs' in command)
        start_web = next(i for i, command in enumerate(self.commands) if 'up' in command and command[-1] == 'web')
        self.assertLess(read_log, start_web)
        self.assertEqual([p.read_text(encoding='utf-8').strip() for p in (legacy / 'history').glob('*/schema-upgrade.log')],
                         [change + '\n' + summary])
        self.assertEqual((legacy / 'current/server.jar').read_text(), 'new-server')
        self.assertEqual((legacy / 'previous/server.jar').read_text(), 'old-server')
        self.assertEqual((legacy / 'previous/BUILD-INFO.txt').read_text(), 'old-version')
        self.assertEqual((legacy / 'current/BUILD-INFO.txt').read_text(), 'version')
        self.assertEqual([c[-1] for c in self.commands if 'up' in c], ['server', 'web', 'runtime-sdk'])
        for command in (c for c in self.commands if 'up' in c):
            self.assertEqual(Path(command[command.index('--env-file') + 1]).parent, self.target / 'config')
        self.write(self.release / 'docker/runtime/server.jar', 'third-server')
        self.commands.clear()
        self.fail_start = True
        self.schema_logs = 'server-2 | c.h.r.server.schema.MysqlSchemaUpgrade : [SchemaUpgrade] 升级失败 step=orders\nother private output'
        self.assertRaises(deployment.DeployError, self.deploy)
        self.assertIn(self.schema_logs.splitlines()[0], [p.read_text(encoding='utf-8').strip()
                      for p in (legacy / 'history').glob('*/schema-upgrade.log')])
        self.assertEqual((legacy / 'current/server.jar').read_text(), 'new-server')
        self.assertEqual((legacy / 'previous/server.jar').read_text(), 'old-server')
        self.fail_start = False
        self.schema_logs = 'server-1 | c.h.r.server.schema.MysqlSchemaUpgrade : [SchemaUpgrade] 结构就绪 applied=0'
        self.deploy()
        self.assertEqual((legacy / 'current/server.jar').read_text(), 'third-server')
        self.assertEqual((legacy / 'previous/server.jar').read_text(), 'new-server')
        self.assertTrue(any(p.read_text() == 'old-server' for p in (legacy / 'history').glob('*/older-previous/server.jar')))

    def test_auto_selects_both_compose_commands_and_rejects_v1(self):
        for plugin in (True, False):
            def version(command, **kwargs):
                available = plugin or command[0] == 'docker-compose'
                return subprocess.CompletedProcess(command, 0 if available else 1, 'v5.1.4' if available else '', '')
            with patch.object(deployment, 'run', side_effect=version):
                self.assertEqual(deployment.detect_compose(), ['docker', 'compose'] if plugin else ['docker-compose'])
        with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, '1.29.2', '')):
            self.assertRaises(deployment.DeployError, deployment.detect_compose)

    def test_deployment_layout_keeps_release_under_installation(self):
        deployment.validate_layout(self.release, self.target)
        deployment.validate_layout(self.target, self.target)
        self.assertRaises(deployment.DeployError, deployment.validate_layout, self.root / 'release', self.target)
        self.assertRaises(deployment.DeployError, deployment.validate_layout, self.target / 'docker/runtime', self.target)
        self.assertRaises(deployment.DeployError, deployment.validate_layout, self.release, Path.home().resolve())

    def test_verified_zip_registers_independent_tools_even_if_app_update_fails(self):
        entry = self.release / 'install-release.sh'
        self.write(entry, '#!/bin/sh\nexit 0\n')
        self.write(self.target / 'compose-down.sh', 'older stop entry')
        stop = self.release / 'compose-down.sh'
        self.write(stop, 'new stop entry')
        with (self.release / 'SHA256SUMS.txt').open('a', encoding='utf-8') as manifest:
            manifest.write(deployment.digest(entry) + '  install-release.sh\n')
        with patch.object(deployment, '__file__', str(self.release / 'deploy.py')), \
                patch.object(sys, 'argv', ['deploy.py', '--target', str(self.target), '--install-app']), \
                patch.object(deployment, 'detect_compose', return_value=['docker', 'compose']), \
                patch.object(deployment, 'install_app_definitions'), patch.object(deployment, 'deploy') as update:
            update.side_effect = deployment.DeployError('failed update')
            self.assertRaises(deployment.DeployError, deployment.main)
            self.assertEqual((self.target / 'install-release.sh').read_bytes(), entry.read_bytes())
            self.assertEqual((self.target / deployment.AUTH_RELEASE).read_text().strip(), 'releases/release')
            self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'old-server')
            update.side_effect = None
            deployment.main()
            self.assertEqual((self.target / 'compose-down.sh').read_text(), 'older stop entry')
            with (self.release / 'SHA256SUMS.txt').open('a', encoding='utf-8') as manifest:
                manifest.write(deployment.digest(stop) + '  compose-down.sh\n')
            deployment.main()
        for name in ('deploy.py', 'install-release.sh', 'compose-down.sh'):
            self.assertEqual((self.target / name).read_bytes(), (self.release / name).read_bytes())
        self.assertRaises(deployment.DeployError, deployment.validate_layout, self.release, Path(self.target.anchor))

    def test_outside_release_fails_before_docker_or_file_updates(self):
        with patch.object(deployment, 'run', side_effect=self.fake_run):
            self.assertRaises(deployment.DeployError, deployment.deploy, self.root / 'release', self.target, ['docker', 'compose'])
        self.assertFalse(self.commands)
        self.assertFalse((self.target / 'backups').exists())

    def test_integrity_and_extra_frontend_files(self):
        deployment.verify_release(self.release)
        self.write(self.release / 'docker/runtime/dist/stale.js', 'unexpected')
        self.assertRaises(deployment.DeployError, deployment.verify_release, self.release)
        (self.release / 'docker/runtime/dist/stale.js').unlink()
        self.write(self.release / 'docker/runtime/server.jar', 'tampered')
        self.assertRaises(deployment.DeployError, deployment.verify_release, self.release)

    def test_integrity_rejects_manifest_traversal(self):
        with (self.release / 'SHA256SUMS.txt').open('a') as stream:
            stream.write('0' * 64 + '  ../outside\n')
        self.assertRaises(deployment.DeployError, deployment.verify_release, self.release)

    def test_garbled_legacy_filename_does_not_bypass_integrity_verification(self):
        filename = 'README-部署.md'
        self.write(self.release / filename, 'original UTF-8 content')
        with (self.release / 'SHA256SUMS.txt').open('a', encoding='utf-8') as stream:
            stream.write(hashlib.sha256(b'original UTF-8 content').hexdigest() + '  ' + filename + '\n')
        deployment.verify_release(self.release)
        (self.release / filename).rename(self.release / filename.encode('utf-8').decode('cp437'))
        self.assertRaises(deployment.DeployError, deployment.verify_release, self.release)

    def test_private_package_allows_editing_env_but_still_checks_artifacts(self):
        self.write(self.release / '.env.server', 'initial')
        with (self.release / 'SHA256SUMS.txt').open('a') as stream:
            stream.write(hashlib.sha256(b'initial').hexdigest() + '  .env.server\n')
        self.write(self.release / '.env.server', 'production-configuration')
        deployment.verify_release(self.release)
        self.write(self.release / 'docker/runtime/runtime.jar', 'broken')
        self.assertRaises(deployment.DeployError, deployment.verify_release, self.release)

    def test_rolling_web_keeps_one_previous_asset_set_and_rolls_back_its_index(self):
        dist = self.target / 'docker/runtime/dist'
        new = self.release / 'docker/runtime/dist'
        assets = dist / 'assets'
        self.write(assets / 'index-AAAAAAAA.js', 'old')
        self.write(assets / 'map-0123456789abcdef.json', 'shared')
        self.write(assets / 'settings.json', 'obsolete')
        self.write(new / 'assets/map-0123456789abcdef.json', 'shared')
        self.write(new / 'assets/index-BBBBBBBB.js', 'second')
        for _ in range(2):
            self.deploy()
            self.assertEqual((assets / 'index-AAAAAAAA.js').read_text(), 'old')
            self.assertEqual((assets / 'index-BBBBBBBB.js').read_text(), 'second')
            self.assertFalse((assets / 'settings.json').exists())
            self.assertFalse((dist / 'obsolete.js').exists())
        index = dist.parent / '.web-retained-assets.json'
        self.assertEqual(json.loads(index.read_text()), ['index-AAAAAAAA.js'])
        (new / 'assets/index-BBBBBBBB.js').unlink()
        self.write(new / 'assets/index-CCCCCCCC.js', 'third')
        self.fail_start = True
        self.assertRaises(deployment.DeployError, self.deploy)
        self.assertEqual(json.loads(index.read_text()), ['index-AAAAAAAA.js'])
        self.assertTrue((assets / 'index-AAAAAAAA.js').is_file())
        self.assertFalse((assets / 'index-CCCCCCCC.js').exists())
        self.fail_start = False
        self.deploy()
        self.assertEqual(json.loads(index.read_text()), ['index-BBBBBBBB.js'])
        self.assertEqual({p.name for p in assets.iterdir()},
                         {'index-BBBBBBBB.js', 'index-CCCCCCCC.js', 'map-0123456789abcdef.json'})
        self.assertFalse((new / 'assets/index-BBBBBBBB.js').exists())

    def test_update_preserves_projects_replicas_env_infrastructure_and_backup(self):
        self.deploy()
        for name, content in self.files.items():
            if not name.startswith('docker/runtime/'):
                self.assertEqual((self.target / name).read_text(), content)
        self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'new-server')
        self.assertEqual((self.target / 'docker/runtime/runtime.jar').read_text(), 'new-runtime')
        self.assertFalse((self.target / 'docker/runtime/dist/obsolete.js').exists())
        self.assertEqual((self.target / 'docker/runtime/dist/new.js').read_text(), 'new-asset')
        self.assertEqual((self.release / 'docker/runtime/server.jar').read_text(), 'new-server')
        backups = list((self.target / 'backups').glob('update-*'))
        self.assertEqual(len(backups), 1)
        self.assertTrue(any(p.read_text() == 'old-server' for p in backups[0].glob('*server.jar')))
        updates = [c for c in self.commands if 'up' in c]
        self.assertEqual([c[-1] for c in updates], ['server', 'web', 'runtime-sdk'])
        for command in updates:
            self.assertIn('--no-deps', command)
            self.assertIn('--wait', command)
            self.assertIn('--force-recreate', command)
            self.assertNotIn('--remove-orphans', command)
        self.assertIn('server=2', updates[0])
        self.assertIn('original-server', updates[0])
        self.assertIn('original-client', updates[-1])

    def test_bad_protocol_prevents_stop_and_service_credentials_are_not_printed(self):
        self.search_settings = {'MYSQL_HOST': 'wrong', 'MYSQL_PORT': '3306', 'MYSQL_PASSWORD': 'private-pw',
                                'ENGINE_SFTP_HOST': 'files.remote', 'ENGINE_SFTP_PORT': '2222',
                                'ENGINE_SFTP_HOST_FINGERPRINT': 'SHA256:' + 'a' * 43}
        def execute(command, **kwargs):
            if 'run' in command and '--check-infrastructure' in str(kwargs.get('input_text')):
                self.assertNotIn('private-pw', str(command))
                return subprocess.CompletedProcess(command, 1, 'CHECK_FAILED=mysql', 'private-pw')
            return self.fake_run(command, **kwargs)
        with patch.object(deployment, 'run', side_effect=execute), redirect_stdout(io.StringIO()) as logs:
            with self.assertRaisesRegex(deployment.DeployError, 'MySQL') as failure:
                deployment.deploy(self.release, self.target, ['docker', 'compose'])
        self.assertNotIn('private-pw', str(failure.exception) + logs.getvalue())
        self.assertFalse(any('stop' in c for c in self.commands))
        self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'old-server')

    def test_degraded_release_keeps_new_artifacts_and_returns_distinct_status(self):
        self.search_settings = {'UPLOAD_ANTIVIRUS_HOST': 'scanner'}
        def execute(command, **kwargs):
            response = self.fake_run(command, **kwargs)
            if command[-1] == '/tmp/tianshu-component-checks.json':
                data = json.loads(response.stdout)
                data['clamd']['status'] = 'DOWN'
                response.stdout = json.dumps(data)
            return response
        with patch.object(deployment, 'run', side_effect=execute), redirect_stdout(io.StringIO()) as output:
            self.assertEqual(2, deployment.deploy(self.release, self.target, ['docker', 'compose']))
        self.assertIn('降级', output.getvalue())
        self.assertNotIn('[5/5] 部署完成', output.getvalue())
        self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'new-server')
        self.assertEqual([c[-1] for c in self.commands if 'up' in c], ['server', 'web', 'runtime-sdk'])
        self.assertNotIn('scanner', (self.target / deployment.APP_RECORD).read_text())

    def test_readiness_failure_restores_files_and_leaves_apps_stopped(self):
        self.fail_start = True
        self.assertRaises(deployment.DeployError, self.deploy)
        for name, content in self.files.items():
            self.assertEqual((self.target / name).read_text(), content)
        self.assertIn('stop', self.commands[-1])
        self.assertFalse((self.target / 'docker/runtime/dist/new.js').exists())

    def test_migration_runs_between_stop_and_replace_failure_prevents_start(self):
        self.fail_migration = True
        self.assertRaises(deployment.DeployError, self.deploy, migration=self.release / 'migration.sh')
        self.assertFalse(any('up' in c for c in self.commands))
        for name, content in self.files.items():
            self.assertEqual((self.target / name).read_text(), content)

    def test_missing_env_and_invalid_mount_fail_before_stopping(self):
        (self.target / '.env.server').unlink()
        self.assertRaises(deployment.DeployError, self.deploy)
        self.assertFalse(any('stop' in c for c in self.commands))

    def test_client_only_does_not_touch_server(self):
        self.deploy(client_only=True)
        self.assertEqual((self.target / 'docker/runtime/server.jar').read_text(), 'old-server')
        self.assertEqual([c[-1] for c in self.commands if 'up' in c], ['runtime-sdk'])

    def test_existing_server_only_and_explicit_sdk_never_expand_to_web_or_local_python(self):
        files = [self.target / 'docker/docker-compose.server.yml']
        services = {'server': {}, 'web': {}, 'sdk': {}, 'python-runtime': {}}
        rendered = json.dumps({'name': 'existing', 'services': services})
        with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, rendered, '')):
            app = deployment.compose_plan(['docker', 'compose'], self.target, files,
                                          containers=[self.container('server')])
            self.assertEqual(app['services'], ['server'])
            with_sdk = deployment.compose_plan(['docker', 'compose'], self.target, files,
                                               containers=[self.container('server')], sdk=True)
            self.assertEqual(with_sdk['services'], ['server', 'sdk'])
            existing = deployment.compose_plan(['docker', 'compose'], self.target, files,
                                               containers=[self.container('server'), self.container('python-runtime')])
            self.assertEqual(existing['services'], ['python-runtime', 'server'])

    def test_unified_release_never_restarts_infrastructure_or_changes_project(self):
        entry = self.target / 'docker/compose.yaml'
        self.write(entry, 'name: tianshu\ninclude:\n  - path: [docker-compose.server.yml]\n')
        self.containers = [self.container(service) for service in ('mysql','sftp','redis','server','server','web')]
        for container in self.containers:
            labels = container['Config']['Labels']
            labels['com.docker.compose.project'] = 'tianshu'
            labels['com.docker.compose.project.config_files'] = str(entry)
        self.deploy()
        for command in [cmd for cmd in self.commands if 'up' in cmd or 'stop' in cmd]:
            self.assertIn(str(entry), command)
            self.assertIn('tianshu', command)
            self.assertIn(command[-1], ('server','web'))
        self.assertEqual([cmd[-1] for cmd in self.commands if 'up' in cmd], ['server','web'])
        self.commands.clear()
        self.containers = []
        self.deploy()
        self.assertTrue(all(str(entry) in c for c in self.commands if 'up' in c))
        self.assertEqual([c[-1] for c in self.commands if 'up' in c], ['server', 'web'])
        self.assertIn('server=2', next(c for c in self.commands if 'up' in c and c[-1] == 'server'))
        with self.assertRaisesRegex(deployment.DeployError, '统一'):
            deployment.install_app_definitions(self.release, self.target, set(), infrastructure=['redis'])

    def test_fresh_server_install_does_not_start_optional_sdk(self):
        self.containers = []
        self.deploy()
        updates = [c for c in self.commands if 'up' in c]
        self.assertEqual([c[-1] for c in updates], ['server', 'web'])
        self.assertIn('env-default-project', updates[0])
        self.assertEqual((self.target / 'docker/runtime/runtime.jar').read_text(), 'old-runtime')

    def test_only_previously_installed_python_source_is_refreshed_without_starting_or_building_it(self):
        self.containers = []
        code = 'docker/runtime/python-runtime/Dockerfile'
        self.write(self.release / code, 'verified runtime')
        manifest = self.release / 'SHA256SUMS.txt'
        with manifest.open('a', encoding='utf-8') as output:
            output.write(deployment.digest(self.release / code) + '  ' + code + '\n')
        self.deploy()
        self.assertFalse((self.target / 'docker/runtime/python-runtime').exists())
        self.write(self.target / code, 'existing explicit local runtime')
        self.deploy()
        self.assertEqual((self.target / code).read_text(), 'verified runtime')
        self.assertFalse(any('python-runtime' in cmd for cmd in self.commands if 'up' in cmd or 'build' in cmd))

    def test_incompatible_python_candidate_never_retags_the_existing_image(self):
        backup = self.root / 'preflight'
        backup.mkdir()
        plan = {'args': ['docker','compose'], 'project':'one',
                'config': {'services': {'python-runtime': {'build': {'context': 'current'}, 'image': 'local-one:1'}}}}
        commands = []
        def reject(argv, **_):
            commands.append(argv)
            if 'preflight' in argv:
                raise deployment.DeployError('版本无法恢复')
        with patch.object(deployment, 'run', side_effect=reject), self.assertRaises(deployment.DeployError):
            deployment.verify_python_upgrade(self.release, self.target, plan, backup)
        self.assertEqual(len(commands), 2)
        self.assertIn('build', commands[0])
        self.assertIn('preflight', commands[1])
        override = json.loads((backup / 'python-preflight.compose.json').read_text())['services']['python-runtime']
        self.assertNotEqual(override['image'], 'local-one:1')
        self.assertEqual(Path(override['build']['context']), self.release / 'docker/runtime/python-runtime')

    def test_offline_python_upgrade_preflights_preloaded_image_with_no_build_or_pull(self):
        backup = self.root / 'offline-preflight'
        backup.mkdir()
        plan = {'args': ['docker', 'compose'], 'project': 'offline-site',
                'config': {'services': {'python-runtime': {'image': 'python-runtime:release',
                                                            'build': {'context': 'current'}}}}}
        for flag in (True, False):
            with self.subTest(flag=flag):
                if not flag:
                    plan['config']['services']['python-runtime']['pull_policy'] = 'never'
                with patch.object(deployment, 'run', return_value=subprocess.CompletedProcess([], 0, '', '')) as execute:
                    deployment.verify_python_upgrade(self.release, self.target, plan, backup, python_offline=flag)
                inspect, preflight = [call.args[0] for call in execute.call_args_list]
                self.assertEqual(inspect, ['docker', 'image', 'inspect', '--format', '{{.Id}}', 'python-runtime:release'])
                self.assertIn('preflight', preflight)
                self.assertEqual(preflight[preflight.index('--pull') + 1], 'never')
                override = json.loads((backup / 'python-preflight.compose.json').read_text())
                self.assertEqual(set(override['services']['python-runtime']), {'volumes'})

    def test_all_python_replicas_check_their_own_loaded_versions(self):
        ids = ['a' * 12, 'b' * 12]
        plan = {'args': ['docker', 'compose'], 'services': ['python-runtime'], 'counts': {'python-runtime': 2},
                'config': {'services': {'python-runtime': {}}}}
        def respond(cmd, **kwargs):
            output = ''
            if 'ps' in cmd:
                output = '\n'.join(ids)
            if 'inspect' in cmd:
                output = json.dumps({'Running': True}) if '.State' in cmd[3] else '[]'
            return subprocess.CompletedProcess(cmd, 0, output, '')
        with patch.object(deployment, 'run', side_effect=respond) as run:
            deployment.start_apps([plan], self.target)
        commands = [call.args[0] for call in run.call_args_list]
        self.assertIn('up', commands[0])
        self.assertEqual([cmd[2] for cmd in commands if cmd[-1] == 'wait'], ids)

    def test_external_stack_writes_only_application_files_then_only_named_services(self):
        destination = self.root / 'external'
        self.write(destination / '.env.server', 'MYSQL_HOST=remote-db\nREDIS_HOST=remote-cache\nENGINE_SFTP_HOST=remote-files')
        app = {'docker/nginx/default.conf', 'docker/nginx/proxy.conf', 'docker/docker-compose.server.yml'}
        sftp = {'docker/docker-compose.sftp.yml', 'docker/docker-compose.sftp.engine-network.yml'}
        local_db = {'docker/docker-compose.mysql.yml', 'docker/credit-example.compose.yml',
                    'docker/rule-engine-mysql/conf.d/itlubber.cnf'}
        optional = {'docker/docker-compose.' + name + '.yml' for name in
                    ('client', 'python', 'redis', 'kafka', 'elasticsearch', 'kibana', 'clamd')}
        names = app | sftp | local_db | optional
        for name in names:
            self.write(self.release / name, 'release file')
        def files():
            return {path.relative_to(destination).as_posix() for path in (destination / 'docker').rglob('*') if path.is_file()}
        deployment.install_app_definitions(self.release, destination, names)
        self.assertEqual(files(), app)
        deployment.install_app_definitions(self.release, destination, names, infrastructure=['sftp'])
        self.assertEqual(files(), app | sftp)
        self.assertFalse((destination / 'docker/rule-engine-mysql').exists())
        self.assertFalse((destination / 'docker/rule-engine-redis').exists())
        deployment.install_app_definitions(self.release, destination, names, infrastructure=['mysql'])
        self.assertEqual(files(), app | sftp | local_db)
        self.assertIn('MYSQL_HOST=remote-db', (destination / '.env.server').read_text())
        self.assertFalse((destination / '.env.client').exists())

    def test_bootstrap_adds_es_files_and_preserves_existing_deployment_and_storage(self):
        destination = self.root / 'fresh'
        self.write(destination / '.env.server', 'existing credentials')
        self.write(destination / '.env.client', 'existing client')
        self.write(destination / 'docker/docker-compose.mysql.yml', 'existing MySQL')
        self.write(destination / 'docker/nginx/proxy.conf', 'custom proxy')
        names = {'docker/nginx/default.conf', 'docker/nginx/proxy.conf', 'docker/docker-compose.sftp.yml',
                 'docker/docker-compose.sftp.engine-network.yml',
                 'docker/docker-compose.server.yml', 'docker/docker-compose.client.yml',
                 'docker/docker-compose.elasticsearch.yml', 'docker/docker-compose.elasticsearch.snapshot.yml',
                 'docker/docker-compose.kibana.yml', 'docker/docker-compose.kibana.npm-network.yml',
                 'docker/docker-compose.kibana.ca.yml', 'docker/publish-ports/kibana.yml',
                 'docker/rule-engine-elasticsearch/README.md', 'docker/rule-engine-elasticsearch/setup_es_user.py',
                 'docker/rule-engine-elasticsearch/bootstrap_kibana.py', 'docker/rule-engine-elasticsearch/kibana_access.py',
                 'docker/rule-engine-elasticsearch/log_replica_policy.py', 'docker/rule-engine-elasticsearch/setup_kibana.py',
                 'docker/es-authorization.compose.yml', 'docker/es-authorization.ca.yml',
                 'docker/rule-engine-elasticsearch/bootstrap_es.py'}
        for name in names:
            self.write(self.release / name, 'release file')
        deployment.install_app_definitions(self.release, destination, names, sdk=True,
                                               infrastructure=['sftp', 'es', 'kibana'])
        self.assertEqual((destination / 'docker/docker-compose.server.yml').read_text(), 'release file')
        self.assertEqual((destination / 'docker/nginx/proxy.conf').read_text(), 'custom proxy')
        self.assertEqual((destination / 'docker/docker-compose.mysql.yml').read_text(), 'existing MySQL')
        self.assertEqual((destination / '.env.server').read_text(), 'existing credentials')
        self.assertFalse((destination / 'docker/rule-engine-mysql').exists())
        es = destination / 'docker/docker-compose.elasticsearch.yml'
        self.assertEqual(es.read_text(), 'release file')
        for name in names:
            if name != 'docker/nginx/proxy.conf':
                self.assertEqual((destination / name).read_text(), 'release file', name)
        self.assertFalse((destination / 'docker/rule-engine-elasticsearch/data').exists())
        kibana = destination / 'docker/docker-compose.kibana.yml'
        self.write(kibana, 'custom Kibana configuration')
        legacy_ui = destination / 'docker/docker-compose.elasticvue2.yml'
        self.write(legacy_ui, 'installed legacy UI')
        self.write(es, 'existing ES definition with original volume')
        setup_script = Path('docker/rule-engine-elasticsearch/setup_es_user.py')
        self.write(destination / setup_script, 'existing role tool')
        data = destination / 'docker/rule-engine-elasticsearch/data/existing'
        self.write(data, 'persisted ES data')
        self.write(destination / 'docker/docker-compose.server.yml', 'installed definition')
        output = io.StringIO()
        with redirect_stdout(output):
            deployment.install_app_definitions(self.release, destination, names, sdk=True,
                                               infrastructure=['sftp', 'es', 'kibana'])
        self.assertIn(str(self.release / setup_script), output.getvalue())
        self.assertIn(str(self.release / 'docker/docker-compose.kibana.yml'), output.getvalue())
        self.assertEqual((destination / setup_script).read_text(), 'existing role tool')
        self.assertEqual((destination / 'docker/docker-compose.server.yml').read_text(), 'installed definition')
        self.assertEqual(es.read_text(), 'existing ES definition with original volume')
        es.unlink()
        self.write(destination / deployment.LAYOUT_FILE, '{}')
        deployment.install_app_definitions(self.release, destination, names, sdk=True,
                                               infrastructure=['sftp', 'es', 'kibana'])
        self.assertEqual(es.read_text(), 'release file')
        self.assertEqual(data.read_text(), 'persisted ES data')
        self.assertEqual(kibana.read_text(), 'custom Kibana configuration')
        self.assertEqual(legacy_ui.read_text(), 'installed legacy UI')

    def test_bootstrap_fails_before_writing_if_env_or_checked_files_missing(self):
        destination = self.root / 'unconfigured'
        destination.mkdir()
        with self.assertRaisesRegex(deployment.DeployError, '.env.server'):
            deployment.install_app_definitions(self.release, destination, set())
        self.write(destination / '.env.server', 'existing credentials')
        with self.assertRaisesRegex(deployment.DeployError, '校验'):
            deployment.install_app_definitions(self.release, destination, set())
        self.assertFalse((destination / 'docker').exists())


class EsServiceRoleTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with patch.object(sys, 'path', [str(ROOT / 'docker/rule-engine-elasticsearch'), *sys.path]):
            import setup_es_user
        cls.setup_tool = setup_es_user

    def setUp(self):
        self.role = 'qa_log_access'
        self.user = 'qa_logs'
        original_names = [f'qa-{kind}-v1-*' for kind in ('execution-log', 'runtime-call', 'history-feature', 'rule-step')]
        self.names = [*original_names, 'qa-operations-v1-*']
        self.legacy = {'cluster': ['manage_index_templates'],
                       'indices': [{'names': list(reversed(original_names)),
                                    'privileges': ['maintenance', 'read', 'create_index', 'index'],
                                    'allow_restricted_indices': False}],
                       'metadata': {}, 'run_as': [], 'applications': [], 'transient_metadata': {'enabled': True}}
        self.roles = {self.role: deepcopy(self.legacy)}
        self.users = {self.user: {'roles': [self.role], 'enabled': True}}
        self.writes = []

    def admin(self, method, path, body=None, **kwargs):
        _, _, resource, name = path.split('/')
        records = {'role': self.roles, 'user': self.users}[resource]
        if method == 'GET':
            return {name: records[name]} if name in records else {}
        self.assertEqual(method, 'PUT')
        self.writes.append((resource, name))
        records[name] = body
        return {}

    def provision(self, *, role_only=False):
        def service(method, path):
            self.assertEqual((method, path), ('GET', '/_security/_authenticate'))
            return {'username': self.user, 'roles': [self.role]}

        with patch.object(self.setup_tool, 'client', side_effect=[self.admin, service]), patch.object(self.setup_tool, 'reconcile') as replicas:
            user = self.setup_tool.provision(9200, 'qa', 'admin-test', 'service-test', role_only=role_only)
            self.assertEqual(user, self.user)
            if role_only:
                replicas.assert_not_called()
            else:
                replicas.assert_called_once_with(self.admin, 'qa')

    def test_upgrade_only_standard_service_role_and_rerun_without_role_or_user_writes(self):
        reader = {'cluster': ['monitor'], 'indices': [{'names': self.names, 'privileges': ['read']}]}
        self.roles['qa_reader'] = deepcopy(reader)
        self.provision(role_only=True)
        self.provision(role_only=True)
        self.assertEqual(self.writes, [('role', self.role)])
        self.assertEqual(self.roles[self.role], {'cluster': ['manage_index_templates'],
                         'indices': [{'names': self.names, 'privileges': ['manage', 'index', 'read']}]})
        self.assertEqual(self.roles['qa_reader'], reader)

    def test_fresh_install_creates_same_service_role_and_user(self):
        self.roles.clear()
        self.users.clear()
        self.provision()
        self.assertEqual(self.writes, [('role', self.role), ('user', self.user)])
        self.assertEqual(self.users[self.user]['roles'], [self.role])
        self.assertEqual(self.roles[self.role]['indices'], [{'names': self.names, 'privileges': ['manage', 'index', 'read']}])

    def test_custom_grants_restrictions_and_operator_metadata_are_preserved(self):
        for changes in [{'run_as': ['operator']}, {'cluster': ['monitor']}, {'metadata': {'tag': 'local'}},
                        {'description': 'managed by ops'}, {'restriction': {'workflows': ['search_application_query']}},
                        {'remote_indices': [{'clusters': ['other']}]}, {'transient_metadata': {'enabled': False}},
                        {'indices': [dict(self.legacy['indices'][0], names=['*'])]},
                        {'indices': [dict(self.legacy['indices'][0], query={'term': {'tenant': 1}})]},
                        {'indices': [dict(self.legacy['indices'][0], privileges=['read'])]},
                        {'indices': [dict(self.legacy['indices'][0], field_security={'grant': ['trace_id']})]}]:
            with self.subTest(changes=changes):
                self.roles[self.role] = dict(self.legacy, **changes)
                with self.assertRaisesRegex(ValueError, '同名角色'):
                    self.provision()
                self.assertFalse(self.writes)

    def test_custom_user_roles_prevent_automatic_grant(self):
        self.users[self.user]['roles'].append('local_role')
        with self.assertRaisesRegex(ValueError, '同名用户'):
            self.provision()
        self.assertFalse(self.writes)

    def test_discover_grants_merge_from_both_supported_writer_roles_and_survive_cli_rerun(self):
        import kibana_access
        def authenticate(method, path):
            return {'username': self.user, 'roles': [self.role]}
        for privileges in (['create_index', 'index', 'read', 'maintenance'], ['manage', 'index', 'read']):
            with self.subTest(privileges=privileges):
                previous = deepcopy(self.legacy)
                previous['indices'][0]['privileges'] = privileges
                self.roles[self.role] = previous
                self.writes.clear()
                kibana_access.provision_standard_account(self.admin, authenticate, 'qa', 'unused', discover=True)
                granted = deepcopy(self.roles[self.role])
                self.roles[self.role] = granted
                self.assertEqual(granted['indices'], [{'names': self.names, 'privileges': ['manage', 'index', 'read']}])
                self.assertEqual(granted['applications'], [{'application': 'kibana-.kibana',
                    'privileges': ['feature_discover.all', 'feature_indexPatterns.all'], 'resources': ['space:default']}])
                granted['applications'][0]['privileges'] = list(reversed(granted['applications'][0]['privileges']))
                self.provision(role_only=True)
                kibana_access.provision_standard_account(self.admin, authenticate, 'qa', 'unused', discover=True)
                self.assertEqual(self.writes, [('role', self.role)])

    def test_bootstrap_preserves_custom_kibana_grants_and_rejects_unverified_writer(self):
        import kibana_access
        original = deepcopy(self.roles[self.role])
        with self.assertRaisesRegex(RuntimeError, '服务账号复核失败'):
            kibana_access.provision_standard_account(self.admin, lambda *_: {'username': 'different'},
                                                     'qa', 'unused', discover=True)
        self.assertEqual(self.roles[self.role], original)
        self.roles[self.role]['applications'] = [dict(kibana_access.DISCOVER_SETUP[0], resources=['*'])]
        custom = deepcopy(self.roles[self.role])
        with self.assertRaisesRegex(ValueError, '同名角色'):
            kibana_access.provision_standard_account(self.admin, lambda *_: {'username': self.user, 'roles': [self.role]},
                                                     'qa', 'unused', discover=True)
        self.assertEqual(self.roles[self.role], custom)
        self.assertFalse(self.writes)


class KibanaBootstrapTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with patch.object(sys, 'path', [str(ROOT / 'docker/rule-engine-elasticsearch'), *sys.path]):
            import bootstrap_es
            import bootstrap_kibana
        cls.es = bootstrap_es
        cls.tool = bootstrap_kibana

    def setUp(self):
        self.records = {}
        self.writes = []

    def api(self, method, path, body=None, *, optional=False):
        name = path.rsplit('/', 1)[-1]
        if method == 'GET':
            return {name: self.records[path]} if path in self.records else {}
        self.assertEqual(method, 'PUT')
        self.writes.append(path)
        self.records[path] = deepcopy(body)
        if path.startswith('/_security/user/'):
            self.records[path]['enabled'] = True
        return {}

    def client(self, url, user, password, ca):
        self.assertEqual(url, 'http://elasticsearch:9200')
        if user == 'elastic':
            def admin(method, path, *args, **kwargs):
                if path == '/_security/_authenticate':
                    return {'username': 'elastic'}
                return self.api(method, path, *args, **kwargs)
            return admin

        def authenticate(method, path):
            self.assertEqual((method, path), ('GET', '/_security/_authenticate'))
            record = self.records.get('/_security/user/' + user, {})
            if record.get('password') != password:
                raise self.es.EsHttpError(method, path, 401)
            return {'username': user, 'roles': record['roles']}
        return authenticate

    def prepare_reader(self, username, password):
        identity = self.client('http://elasticsearch:9200', username, password, None)
        writes = self.es.reader_plan(self.api, 'qa', username, password, identity)
        for path, body in writes:
            self.api('PUT', path, body)

    def test_personal_account_reuses_password_and_role_ignores_grant_order(self):
        role, user = '/_security/role/qa_log_reader', '/_security/user/reader'
        self.prepare_reader('', '')
        self.assertEqual(self.writes, [role])
        self.prepare_reader('reader', 'initial-reader-password')
        self.assertEqual(self.records[user]['roles'], ['qa_log_reader'])
        self.records[role]['indices'][0]['names'].reverse()
        self.records[role]['indices'][0]['privileges'].reverse()
        self.records[role]['indices'][0]['allow_restricted_indices'] = False
        self.prepare_reader('reader', 'initial-reader-password')
        with self.assertRaisesRegex(self.es.EsHttpError, '401'):
            self.prepare_reader('reader', 'different-reader-password')
        self.assertEqual(self.records[user]['password'], 'initial-reader-password')
        self.assertEqual(self.writes, [role, user])

    def test_custom_reader_role_and_existing_account_are_never_overwritten(self):
        self.prepare_reader('reader', 'initial-reader-password')
        self.writes.clear()
        user, role = self.records['/_security/user/reader'], self.records['/_security/role/qa_log_reader']
        for changes in ({'roles': ['admin']}, {'enabled': False}):
            with self.subTest(changes=changes), patch.dict(user, changes), self.assertRaisesRegex(ValueError, '同名账户'):
                self.prepare_reader('reader', 'different-reader-password')
        role['indices'][0]['field_security'] = {'grant': ['order_no']}
        with self.assertRaisesRegex(ValueError, '同名读者角色'):
            self.prepare_reader('reader', 'initial-reader-password')
        self.assertEqual(user['password'], 'initial-reader-password')
        self.assertEqual(self.writes, [])

    def test_existing_personal_account_cannot_activate_a_missing_role_on_failed_setup(self):
        self.records['/_security/user/reader'] = {'roles': ['qa_log_reader', 'operator-role'], 'enabled': True}
        with self.assertRaisesRegex(ValueError, '同名账户'):
            self.prepare_reader('reader', 'unused-reader-password')
        self.assertFalse(self.writes)
        self.assertNotIn('/_security/role/qa_log_reader', self.records)

    def test_external_deployments_do_not_use_bootstrap_admin_or_create_local_credentials(self):
        for mode, url in [('false', 'http://elasticsearch:9200'), ('auto', 'https://external.example')]:
            for token in ('', 'provided-service-token'):
                env = {'MANAGED': mode, 'ES_URL': url, 'SERVICE_TOKEN': token, 'BOOTSTRAP_PASSWORD': 'unused'}
                with self.subTest(mode=mode, token=bool(token)), patch.dict(self.tool.os.environ, env, clear=True), \
                        patch.object(self.es, 'client') as client, patch.object(self.tool, 'ensure_token') as create:
                    if token:
                        self.tool.main()
                    else:
                        with self.assertRaisesRegex(ValueError, 'KIBANA_SERVICE_ACCOUNT_TOKEN'):
                            self.tool.main()
                    client.assert_not_called()
                    create.assert_not_called()

    def test_managed_install_creates_writer_and_reader_once_and_keeps_supplied_service_token(self):
        env = {'MANAGED': 'auto', 'ES_URL': 'http://elasticsearch:9200', 'INDEX_PREFIX': 'qa',
               'BOOTSTRAP_PASSWORD': 'admin-test', 'WRITER_USERNAME': 'qa_logs', 'WRITER_PASSWORD': 'writer-test',
               'READER_USERNAME': 'analyst', 'READER_PASSWORD': 'initial-reader-password', 'SERVICE_TOKEN': 'operator-token'}
        with patch.dict(self.tool.os.environ, env, clear=True), patch.object(self.es, 'client', self.client), \
                patch.object(self.tool, 'valid_token', return_value=True) as validate, \
                patch.object(self.tool, 'ensure_token') as mint:
            validate.return_value = False
            with self.assertRaisesRegex(ValueError, 'KIBANA_SERVICE_ACCOUNT_TOKEN'):
                self.tool.main()
            self.assertFalse(self.writes)
            validate.return_value = True
            self.tool.main()
            self.tool.main()
            self.tool.os.environ['READER_PASSWORD'] = 'changed-in-env'
            with self.assertRaisesRegex(self.es.EsHttpError, '401'):
                self.tool.main()
            mint.assert_not_called()
        self.assertEqual(self.writes, ['/_security/role/qa_log_access', '/_security/user/qa_logs',
                                      '/_security/role/qa_log_reader', '/_security/user/analyst',
                                      '/_security/role/qa_operations_reader'])
        self.assertEqual(self.records['/_security/user/analyst']['password'], 'initial-reader-password')

    def test_service_token_reuse_and_failed_replacement_keep_only_original_file(self):
        issued, revoked = [], []
        def tokens(method, path):
            if method == 'POST':
                issued.append(path)
                return {'token': {'value': 'token-' + str(len(issued))}}
            self.assertEqual(method, 'DELETE')
            revoked.append(path)
        with tempfile.TemporaryDirectory() as folder, \
                patch.object(self.tool.os, 'fchmod', create=True) as chmod, \
                patch.object(self.tool.os, 'fchown', create=True) as chown:
            file = Path(folder) / 'service-token'
            self.tool.ensure_token(tokens, file, lambda _: False)
            self.assertEqual(file.read_text(), 'token-1')
            self.assertEqual(chmod.call_args.args[1:], (0o400,))
            self.assertEqual(chown.call_args.args[1:], (1000, 0))
            self.tool.ensure_token(tokens, file, lambda value: value == 'token-1')
            self.assertEqual(len(issued), 1)
            with patch.object(self.tool.os, 'replace', side_effect=OSError('read-only')), self.assertRaises(OSError):
                self.tool.ensure_token(tokens, file, lambda _: False)
            self.assertEqual(revoked, [issued[1]])
            self.assertEqual(file.read_text(), 'token-1')
            self.assertEqual(list(Path(folder).iterdir()), [file])


class KibanaDiscoveryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with patch.object(sys, 'path', [str(ROOT / 'docker/rule-engine-elasticsearch'), *sys.path]):
            import setup_kibana
        cls.kibana = setup_kibana

    def setUp(self):
        self.objects = {}
        self.default = 'existing-operations-view'
        self.writes = []

    def api(self, method, path, body=None, *, optional=False):
        if method == 'GET':
            if path == '/api/data_views/default':
                return {'data_view_id': self.default}
            return self.objects.get(path)
        self.writes.append((method, path))
        if method == 'PUT' and path.endswith('?createOnly=true'):
            role = deepcopy(body)
            role['elasticsearch'].update(cluster=[], run_as=[])
            role['elasticsearch']['indices'][0]['allow_restricted_indices'] = False
            self.objects[path.split('?')[0]] = role
        elif method == 'POST' and path == '/api/data_views/data_view':
            self.objects[path + '/' + body['data_view']['id']] = body
        else:
            self.fail(f'不应覆盖现场设置：{method} {path}')

    def test_provision_is_repeatable_and_keeps_existing_default(self):
        self.kibana.provision(self.api, 'tenant-a')
        view = self.objects['/api/data_views/data_view/tenant-a-execution-and-call-logs']['data_view']
        self.assertEqual(view['title'], 'tenant-a-execution-log-v1-*,tenant-a-runtime-call-v1-*')
        self.assertEqual(view['timeFieldName'], 'created_at')
        self.assertTrue(view['allowNoIndex'])
        role = self.objects['/api/security/role/tenant-a_log_reader']
        self.assertEqual(role['elasticsearch']['indices'][0]['names'], view['title'].split(','))
        self.assertEqual(role['elasticsearch']['indices'][0]['privileges'], ['read', 'view_index_metadata'])
        self.assertEqual(role['kibana'], [{'spaces': ['default'], 'base': [], 'feature': {'discover': ['read']}}])
        self.writes.clear()
        self.kibana.provision(self.api, 'tenant-a')
        self.assertEqual(self.writes, [])

    def test_existing_role_with_extra_privilege_is_not_accepted_or_overwritten(self):
        self.kibana.provision(self.api, 'tenant-a')
        self.objects['/api/security/role/tenant-a_log_reader']['elasticsearch']['cluster'] = ['all']
        self.writes.clear()
        with self.assertRaisesRegex(ValueError, '只读权限'):
            self.kibana.provision(self.api, 'tenant-a')
        self.assertEqual(self.writes, [])


class ReplicaPolicyTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec = importlib.util.spec_from_file_location(
            'log_replica_policy', ROOT / 'docker/rule-engine-elasticsearch/log_replica_policy.py')
        cls.policy = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.policy)

    def run_policy(self, discovery, indices=None, successful=1):
        writes = {}

        def api(method, path, body=None, **kwargs):
            if method == 'PUT':
                writes[path] = body
                return {'acknowledged': True}
            if path.startswith('/_nodes/settings'):
                return {'_nodes': {'total': 1, 'successful': successful},
                        'nodes': {'n': {'settings': {'discovery': {'type': discovery}}}}}
            if path.startswith('/qa-execution-log-v1-*/_settings'):
                return indices or {}
            return {}

        self.policy.reconcile(api, 'qa')
        return writes

    def test_single_node_adopts_only_monthly_indices_with_default_redundancy(self):
        indices = {'qa-execution-log-v1-' + suffix: {'settings': {'index.number_of_replicas': count}}
                   for suffix, count in [('2026.10', '2'), ('2026.11', '1'), ('aux', '1')]}
        writes = self.run_policy('single-node', indices)
        setting = {'index.auto_expand_replicas': '0-1'}
        self.assertEqual(writes.pop('/qa-execution-log-v1-2026.11/_settings'), setting)
        self.assertEqual(writes.pop('/_component_template/qa-log-replicas-v1')['template']['settings'], setting)
        self.assertFalse(writes)

    def test_degraded_ha_or_incomplete_discovery_never_lowers_replication(self):
        self.assertEqual(self.run_policy('multi-node'), {})
        with self.assertRaisesRegex(ValueError, '节点配置返回不完整'):
            self.run_policy('single-node', successful=0)


if __name__ == '__main__':
    unittest.main()
