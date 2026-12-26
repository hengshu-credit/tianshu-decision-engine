"""验证交付给运维人员的实际离线报告。"""
from contextlib import redirect_stdout
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))
import deploy
from deployment_report import DeploymentReport


class ReportTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        for change in (patch.object(Path, 'cwd', return_value=self.root), redirect_stdout(io.StringIO()),
                       patch.object(deploy, 'REPORT', DeploymentReport('运行态复检'))):
            change.__enter__()
            self.addCleanup(change.__exit__, None, None, None)
        self.report = deploy.REPORT
        self.plan = {'config': {'services': {'server': {'scale': 2, 'environment': {'SECRET': 'private-value'}}}}}

    def read(self):
        [file] = (self.root / 'reports').glob('*.json')
        data = file.read_text(encoding='utf-8')
        html = file.with_suffix('.html').read_text(encoding='utf-8')
        self.assertNotIn('private-value', data + html)
        self.assertNotIn('sensitive-host', data + html)
        self.assertIn(json.loads(data)['status'], html)
        return json.loads(data), html

    def test_replica_failure_does_not_disclose_config(self):
        with self.assertRaises(deploy.DeployError), self.report, \
                patch.object(deploy, '_compose_service_ids', return_value=['a' * 64]):
            deploy.verify_started_service(self.plan, self.root, 'server', audit=True)
        result, html = self.read()
        self.assertEqual((result['exitCode'], result['status']), (1, '失败'))
        self.assertEqual(result['services'][0]['observed'], 1)
        self.assertIn('1 / 2', html)
        self.assertIn('未核验', html)

    def test_mixed_status(self):
        with self.report, patch.object(deploy, '_compose_service_ids', return_value=['a' * 64, 'b' * 64]), \
                patch.object(deploy, '_inspect_json', side_effect=[{'Running': True}, ['SECRET=private-value']] * 2), \
                patch.object(deploy, 'read_component_checks', side_effect=[[], ['elasticsearch']]):
            issues = deploy.verify_started_service(self.plan, self.root, 'server')
            self.report.degraded.update(issues)
            self.report.code = 2
        result, html = self.read()
        self.assertEqual(result['status'], '降级')
        self.assertEqual([r['status'] for r in result['services'][0]['replicas']], ['通过', '降级'])
        self.assertIn('verify all', html)

    def test_unsafe_output_never_inherits_stderr(self):
        with self.assertRaises(RuntimeError), self.report:
            self.report.phase('应用连接与协议预检')
            raise RuntimeError('sensitive-host password=private-value')
        result, _ = self.read()
        self.assertIn('未进入停止', result['nextStep'])

    def test_snapshot_is_aggregated_and_escaped(self):
        with self.report, self.report.service('server', 1):
            self.report.inventory(['f' * 64])
            self.report.checking('f' * 64)
            self.report.component('测试 <script>', '连接成功')
            self.report.replica('通过')
            self.report.code = 0
        result, html = self.read()
        self.assertEqual(result['status'], '通过')
        self.assertIn('测试 &lt;script&gt;', html)
        self.assertNotIn('<script>', html)


if __name__ == '__main__':
    unittest.main()
