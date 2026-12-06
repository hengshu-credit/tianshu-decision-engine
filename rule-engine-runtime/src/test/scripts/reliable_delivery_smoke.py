"""Run against a packaged runtime JAR. Each invocation uses an isolated encrypted store and ephemeral ports."""
import base64
import contextlib
import http.client
import http.server
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time


def free_port():
    with contextlib.closing(socket.socket()) as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


class Upstream(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        assert self.path == "/api/rule/sync/orders/Risk"
        key = self.headers["Idempotency-Key"]
        body = self.rfile.read(int(self.headers["Content-Length"]))
        assert key == "smoke-1" and json.loads(body)["params"]["original"] == 123
        self.server.posts += 1
        previous = self.server.orders.setdefault(key, body)
        assert previous == body
        if self.server.posts == 1:
            self.connection.shutdown(socket.SHUT_RDWR)
            self.connection.close()
            return
        self.respond(202, "400008", "执行结果尚未就绪", None)

    def do_GET(self):
        self.server.gets.append(self.path)
        if self.path == "/api/rule/runtime/executions/trace-smoke":
            data = dict(traceId="trace-smoke", status="SUCCEEDED", pollingDisposition="SUCCEEDED")
        else:
            assert self.path == "/api/rule/runtime/executions/trace-smoke/result"
            data = dict(traceId="trace-smoke", success=True, result={"risk": "ok"})
        self.respond(200, "000000", "成功", data)

    def respond(self, status, code, message, data):
        body = json.dumps(dict(code=code, message=message, data=data, success=status == 200, traceId="trace-smoke")).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def verify(jar, directory):
    port = free_port()
    upstream_port = free_port()
    token = secrets.token_hex(32)
    env = dict(os.environ, SDK_RUNTIME_PROFILE="delivery", RULE_AUTH_TYPE="LEGACY_TOKEN",
               RULE_SERVER_URL=f"http://127.0.0.1:{upstream_port}", PROJECT_ACCESS_TOKEN=secrets.token_hex(16),
               RUNTIME_ACCESS_TOKEN=token, RULE_ALLOWED_CODES="Risk", DELIVERY_CALLER_SCOPE="smoke",
               DELIVERY_STORE_KEY=base64.b64encode(os.urandom(32)).decode(),
               DELIVERY_STORE_DIR=str(directory / "orders"), SERVER_PORT=str(port))

    def request(path, body=None, key=None, authorized=True):
        headers = {"Content-Type": "application/json"}
        if authorized:
            headers["Authorization"] = "Bearer " + token
        if key is not None:
            headers["Idempotency-Key"] = key
        with contextlib.closing(http.client.HTTPConnection("127.0.0.1", port, timeout=2)) as client:
            client.request("GET" if body is None else "POST", path, json.dumps(body) if body is not None else None, headers)
            response = client.getresponse()
            return response.status, json.loads(response.read())

    def start(cleanup):
        process = subprocess.Popen(["java", "-Xmx320m", "-jar", str(jar)], env=env, cwd=directory,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT,
                                   creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))

        def kill():
            if process.poll() is None:
                process.kill()
                process.wait(timeout=10)

        cleanup.callback(kill)
        deadline = time.monotonic() + 45
        while time.monotonic() < deadline:
            assert process.poll() is None, "runtime exited before readiness"
            try:
                if request("/actuator/health/readiness")[0] == 200:
                    return kill
            except OSError:
                pass
            time.sleep(0.1)
        raise AssertionError("runtime readiness timeout")

    with contextlib.ExitStack() as cleanup:
        stop = start(cleanup)
        body = {"params": {"original": 123}}
        assert request("/api/rule/orders/Risk", body, "smoke-1", False)[0] == 401
        status, accepted = request("/api/rule/orders/Risk", body, "smoke-1")
        assert status == 202 and accepted["data"]["status"] == "QUEUED", accepted
        assert request("/api/rule/orders/Risk", {"params": {}}, "smoke-1")[0] == 409
        stop()
        stop = start(cleanup)
        assert request("/api/rule/orders/smoke-1")[1]["data"]["status"] == "QUEUED"
        upstream = http.server.ThreadingHTTPServer(("127.0.0.1", upstream_port), Upstream)
        upstream.orders, upstream.posts, upstream.gets = {}, 0, []
        threading.Thread(target=upstream.serve_forever, daemon=True).start()
        cleanup.callback(upstream.server_close)
        cleanup.callback(upstream.shutdown)
        deadline = time.monotonic() + 15
        while upstream.posts == 0 and time.monotonic() < deadline:
            time.sleep(0.05)
        assert upstream.posts == 1
        stop()
        start(cleanup)
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            receipt = request("/api/rule/orders/smoke-1")[1]["data"]
            if receipt["status"] in ("SUCCEEDED", "FAILED", "REVIEW"):
                break
            time.sleep(0.15)
        assert receipt["status"] == "SUCCEEDED", (receipt, upstream.posts, upstream.gets)
        assert receipt["result"]["result"] == {"risk": "ok"}
        assert upstream.posts == 2 and len(upstream.orders) == 1
        assert upstream.gets == ["/api/rule/runtime/executions/trace-smoke", "/api/rule/runtime/executions/trace-smoke/result"]
        print("Offline acceptance 202, authorization 401, conflict 409, two abrupt restarts, one upstream order and one recovered result")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as temp:
        verify(Path(sys.argv[1]).resolve(), Path(temp))
