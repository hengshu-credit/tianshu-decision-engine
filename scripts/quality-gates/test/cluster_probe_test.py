import argparse
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import time
import unittest
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[2] / 'cluster_probe.py'
spec = importlib.util.spec_from_file_location('probe', SCRIPT)
probe = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probe)

LIVE = '/actuator/health/liveness'
READY = '/actuator/health/readiness'
UP = b'{"status":"UP"}'


def options(*args):
    parser = argparse.ArgumentParser()
    probe.add_arguments(parser)
    return parser.parse_args(args)


@contextmanager
def service(respond):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_GET(self):
            code, body = respond(self.path)
            self.send_response(code)
            if code == 302:
                self.send_header('Location', '/redirected?secret=do-not-log')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, args=(0.02,), daemon=True)
    thread.start()
    try:
        yield 'http://127.0.0.1:' + str(server.server_port)
    finally:
        server.shutdown()
        server.server_close()
        thread.join()


class ClusterProbeTest(unittest.TestCase):
    def test_nodes_share_the_window_and_respect_concurrency(self):
        # 每个入口预检两次。测量阶段的第一批 4 个请求必须同时到达。
        barrier = threading.Barrier(4, timeout=3)
        paths = [[], []]

        def reply(index):
            def respond(path):
                paths[index].append(path)
                if len(paths[index]) in (3, 4):
                    barrier.wait()
                return 200, UP
            return respond

        with service(reply(0)) as first, service(reply(1)) as second:
            result = probe.run(options('--node', first, '--node', second, '--concurrency', '2', '--requests', '5'))
        self.assertTrue(result['passed'], result)
        self.assertEqual(paths, [[LIVE] + [READY] * 6] * 2)
        self.assertEqual([row['success'] for row in result['nodes']], [5, 5])
        summary = result['summary']
        self.assertEqual((summary['total'], summary['success'], summary['failed'], summary['skipped']), (10, 10, 0, 0))
        self.assertGreater(summary['throughput'], 0)
        self.assertGreaterEqual(summary['p99Ms'], summary['p95Ms'])

    def test_bad_health_is_not_loaded_and_never_leaks_response_or_redirect(self):
        for code, body in [(302, UP), (503, UP), (200, b'<html>do-not-log</html>'),
                           (200, b'{"components":{"db":{"status":"UP"}},"status":"DOWN"}'),
                           (200, UP + b' ' * 70000)]:
            calls = []

            def respond(path):
                calls.append(path)
                return (200, UP) if path == LIVE else (code, body)

            with self.subTest(code=code, size=len(body)), service(respond) as url:
                result = probe.run(options('--node', url, '--requests', '8'))
                self.assertFalse(result['passed'])
                self.assertEqual(calls, [LIVE, READY])
                self.assertEqual(result['summary']['skipped'], 8)
                self.assertNotIn('do-not-log', json.dumps(result))

    def test_unhealthy_peer_does_not_hide_good_node_and_sample_errors_fail(self):
        count = 0

        def intermittent(path):
            nonlocal count
            count += 1
            return (503, b'private') if count == 4 else (200, UP)

        with service(intermittent) as first, service(lambda path: (200, UP)) as second:
            result = probe.run(options('--node', first, '--node', second, '--requests', '3'))
        self.assertFalse(result['passed'])
        self.assertEqual([row['passed'] for row in result['nodes']], [False, True])
        self.assertEqual(result['summary']['failed'], 1)
        self.assertEqual(result['summary']['success'], 5)
        self.assertNotIn('private', json.dumps(result))

    def test_strict_total_deadline_bounds_even_blocked_dns(self):
        release = threading.Event()
        self.addCleanup(release.set)
        with patch('socket.getaddrinfo', side_effect=lambda *args, **kwargs: release.wait(3) and []):
            started = time.monotonic()
            result = probe.run(options('--node', 'https://internal.invalid', '--probe-deadline', '1'))
            self.assertLess(time.monotonic() - started, 2.5)
        self.assertFalse(result['passed'])
        self.assertEqual(result['summary']['skipped'], 1)

    def test_invalid_settings_never_start_traffic(self):
        base = ('--node', 'http://localhost')
        for args in [(), ('--node', 'http://name:do-not-log@host'), ('--node', 'http://host:65536'),
                     ('--node', 'http://[::1]bad'),
                     ('--node', 'http://host/?token=do-not-log'), ('--node', 'https://host/prefix'),
                     (*base, '--node', 'http://LOCALHOST:80/'), (*base, '--concurrency', '0'),
                     (*base, '--max-p95-ms', 'nan'), (*base, '--probe-deadline', '0'),
                     (*base, '--requests', '10000000'), (*base, '--concurrency', '3', '--requests', '2')]:
            with self.subTest(args=args), self.assertRaises(ValueError) as error:
                probe.run(options(*args))
            self.assertNotIn('do-not-log', str(error.exception))

    def test_percentiles_use_nearest_rank_and_include_failures(self):
        samples = [('readiness', 'UP', n) for n in range(1, 20)]
        samples.append(('readiness', 'HTTP 503', 50))
        metrics = probe._metrics(samples, 25)
        self.assertEqual((metrics['p95Ms'], metrics['p99Ms']), (19, 50))
        self.assertEqual(metrics['errors'], {'HTTP 503': 1})
        self.assertEqual((metrics['success'], metrics['skipped']), (19, 5))

    def test_ipv6_normalization_and_liveness_failure(self):
        self.assertEqual(probe._origin('https://[0:0:0:0:0:0:0:1]:443/'), 'https://[::1]')
        with service(lambda path: (503 if path == LIVE else 200, UP)) as down, service(lambda path: (200, UP)) as good:
            result = probe.run(options('--node', down, '--node', good, '--requests', '3'))
        self.assertFalse(result['passed'])
        self.assertEqual([node['passed'] for node in result['nodes']], [False, True])
        self.assertEqual((result['summary']['success'], result['summary']['skipped']), (3, 3))

    def test_cli_json_exit_codes_threshold_and_no_proxy(self):
        def respond(path):
            time.sleep(0.01)
            return 200, UP

        env = {**os.environ, 'http_proxy': 'http://127.0.0.1:1', 'no_proxy': ''}
        with service(respond) as url:
            command = [sys.executable, '-B', '-X', 'utf8', str(SCRIPT), '--node', url, '--json']
            for extra, code in [([], 0), (['--max-p95-ms', '1'], 1)]:
                result = subprocess.run(command + extra, env=env, capture_output=True, timeout=6)
                self.assertEqual(result.returncode, code, result.stderr)
                self.assertEqual(json.loads(result.stdout)['passed'], code == 0)


if __name__ == '__main__':
    unittest.main()
