#!/usr/bin/env python3
"""并行核验天枢内网入口。只发固定的存活和就绪 GET，不携带业务请求或凭据。"""

import argparse
from collections import Counter
import http.client
import ipaddress
import json
import math
from queue import SimpleQueue
import re
import socket
import ssl
import threading
import time
from urllib.parse import urlsplit


SCOPE = '本次仅核验 HTTP 存活与就绪。规则执行容量、负载均衡后的各个副本需另行验证'
MAX_BYTES = 65536


def add_arguments(parser):
    parser.add_argument('--node', action='append', default=[], help='内网 API 根地址，可重复，如 http://127.0.0.1:8080')
    parser.add_argument('--concurrency', type=int, help='每入口并发数，默认 1，合计最多 128')
    parser.add_argument('--requests', type=int, help='每入口预检后的就绪请求数，默认等于并发数')
    parser.add_argument('--max-p95-ms', type=float, help='任一入口 P95 超过此毫秒值即失败')
    parser.add_argument('--probe-deadline', type=int, help='含预检在内的总时限（秒），默认 30，最大 900')


def _origin(value):
    # 拒绝用户信息、任意路径和查询参数。错误信息中也不原样返回不可信地址。
    try:
        parsed = urlsplit(value)
        host, port = parsed.hostname, parsed.port
        if (not host or parsed.scheme not in ('http', 'https') or parsed.username is not None
                or parsed.path not in ('', '/') or port == 0 or parsed.netloc.endswith(':')
                or re.search(r'[\s\x00-\x1f\x7f?#%\\]', value)):
            raise ValueError
        if ':' in host:
            if not re.fullmatch(r'\[[0-9a-fA-F:.]+\](?::[0-9]+)?', parsed.netloc):
                raise ValueError
            host = '[' + ipaddress.IPv6Address(host).compressed + ']'
        else:
            host = host.rstrip('.').encode('idna').decode('ascii')
            if not re.fullmatch(r'[a-zA-Z0-9._-]+', host):
                raise ValueError
        default = 443 if parsed.scheme == 'https' else 80
        suffix = '' if port in (None, default) else ':' + str(port)
        return parsed.scheme + '://' + host + suffix
    except ValueError:
        raise ValueError('--node 只接受 HTTP/HTTPS 根地址，不能含凭据、路径或查询参数。') from None


def _read(node, probe, deadline, tls):
    # http.client 直连，不读取代理环境变量，不跟随 HTTP 重定向。
    timeout = min(5, deadline - time.perf_counter())
    if timeout <= 0:
        return '总时限已到'
    url = urlsplit(node)
    if url.scheme == 'https':
        connection = http.client.HTTPSConnection(url.hostname, url.port, timeout=timeout, context=tls)
    else:
        connection = http.client.HTTPConnection(url.hostname, url.port, timeout=timeout)
    try:
        connection.connect()
        if time.perf_counter() >= deadline:
            return '总时限已到'
        connection.request('GET', '/actuator/health/' + probe,
                           headers={'Accept': 'application/json', 'Connection': 'close', 'Cache-Control': 'no-cache'})
        with connection.getresponse() as response:
            if response.status != 200:
                return 'HTTP ' + str(response.status)
            content = response.read(MAX_BYTES + 1)
            if len(content) > MAX_BYTES:
                return '响应过大'
            if response.length:
                return '响应不完整'
            body = json.loads(content.decode('utf-8'))
            if not isinstance(body, dict) or 'status' not in body:
                return '缺少顶层 status'
            return 'UP' if body['status'] == 'UP' else '状态非 UP'
    except (socket.timeout, TimeoutError):
        return '请求超时'
    except ssl.SSLError:
        return 'TLS 校验或连接失败'
    except (OSError, http.client.HTTPException):
        return '连接或协议异常'
    except (ValueError, RecursionError):
        return '无效 JSON'
    finally:
        connection.close()


def _phase(nodes, lanes, probes, deadline, tls):
    """所有入口使用共同起点。每条并发通道串行执行自己的请求，不为每个请求创建线程。"""
    gate = threading.Event()
    replies = SimpleQueue()

    def worker(node, index):
        gate.wait()
        for probe in probes[index::lanes]:
            start = time.perf_counter()
            if start >= deadline:
                return
            outcome = _read(node, probe, deadline, tls)
            end = time.perf_counter()
            if end > deadline:
                return
            replies.put((node, probe, outcome, (end - start) * 1000))

    # DNS 解析不受 socket 超时约束。到总时限后停止等待；迟到的结果不会进入本次报告。
    threads = [threading.Thread(target=worker, args=(node, index), daemon=True)
               for node in nodes for index in range(lanes)]
    for thread in threads:
        thread.start()
    started = time.perf_counter()
    gate.set()
    for thread in threads:
        thread.join(max(0, deadline - time.perf_counter()))
    elapsed = time.perf_counter() - started
    grouped = {node: [] for node in nodes}
    while not replies.empty():
        node, probe, outcome, latency = replies.get()
        grouped[node].append((probe, outcome, latency))
    return grouped, elapsed


def _metrics(samples, planned):
    times = sorted(sample[2] for sample in samples)
    errors = Counter(status for _, status, _ in samples if status != 'UP')
    failed = sum(errors.values())
    return dict(total=len(times), success=len(times) - failed, failed=failed, skipped=planned - len(times),
                p95Ms=times[math.ceil(len(times) * 0.95) - 1] if times else None,
                p99Ms=times[math.ceil(len(times) * 0.99) - 1] if times else None, errors=dict(errors))


def run(options):
    """只检查明确指定的入口。任何入口未就绪、未测完、请求失败或延迟超标都返回失败。"""
    nodes = [_origin(raw) for raw in options.node]
    if not 1 <= len(nodes) <= 32 or len(set(nodes)) != len(nodes):
        raise ValueError('请用 --node 指定 1 至 32 个不同的天枢内网入口。')
    lanes = 1 if options.concurrency is None else options.concurrency
    count = lanes if options.requests is None else options.requests
    seconds = 30 if options.probe_deadline is None else options.probe_deadline
    limit = options.max_p95_ms
    if lanes < 1 or lanes * len(nodes) > 128:
        raise ValueError('每入口 --concurrency 至少为 1，各入口合计不能超过 128。')
    if count < lanes or count * len(nodes) > 100000:
        raise ValueError('每入口 --requests 不能低于并发数，各入口合计不能超过 100000。')
    if not 1 <= seconds <= 900:
        raise ValueError('--probe-deadline 应为 1 至 900 秒。')
    if limit is not None and (not math.isfinite(limit) or limit <= 0):
        raise ValueError('--max-p95-ms 必须是有限正数。')

    deadline = time.perf_counter() + seconds
    tls = ssl.create_default_context() if any(node.startswith('https://') for node in nodes) else None
    checks, _ = _phase(nodes, 1, ('liveness', 'readiness'), deadline, tls)
    health = {node: {name: status for name, status, _ in replies} for node, replies in checks.items()}
    ready = [node for node in nodes if health[node] == {'liveness': 'UP', 'readiness': 'UP'}]
    samples, elapsed = _phase(ready, lanes, ('readiness',) * count, deadline, tls)
    rows = []
    for node in nodes:
        row = _metrics(samples.get(node, []), count)
        failures = []
        for key in ('liveness', 'readiness'):
            row[key] = health[node].get(key, '总时限已到')
            if row[key] != 'UP':
                failures.append(f'{key} {row[key]}')
        if node in samples and row['skipped']:
            failures.append('总时限内未完成全部就绪请求')
        if row['failed']:
            failures.append('就绪请求失败')
        if limit is not None and row['p95Ms'] is not None and row['p95Ms'] > limit:
            failures.append(f'P95 超过 {limit:g} 毫秒')
        rows.append(dict(row, url=node, passed=not failures, failures=failures))

    # 吞吐基于各入口共同测量窗口，不相加各自的速率。预检不计入测量。
    summary = _metrics([item for group in samples.values() for item in group], count * len(nodes))
    summary.update(throughput=summary['success'] / elapsed if elapsed else 0, elapsedMs=elapsed * 1000,
                   concurrencyPerNode=lanes, requestsPerNode=count, maxP95Ms=limit, deadlineSeconds=seconds)
    return dict(passed=all(row['passed'] for row in rows), scope=SCOPE, nodes=rows, summary=summary)


def print_summary(result):
    print(result['scope'] + '。')
    for node in result['nodes']:
        latency = (f"P95 {node['p95Ms']:.2f} ms，P99 {node['p99Ms']:.2f} ms"
                   if node['total'] else '无测量样本')
        reason = '，'.join(node['failures']) or '通过'
        errors = '，'.join(f'{key} {value} 次' for key, value in node['errors'].items())
        print(f"{node['url']} 存活 {node['liveness']}，就绪 {node['readiness']}，{latency}，{reason}"
              + ('，' + errors if errors else ''))
    data = result['summary']
    print(f"就绪请求成功 {data['success']}，失败 {data['failed']}，未完成 {data['skipped']}，"
          f"共同窗口吞吐 {data['throughput']:.2f} 次/秒。")


def main():
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    add_arguments(parser)
    parser.add_argument('--json', action='store_true', help='仅输出 JSON 核验结果')
    args = parser.parse_args()
    try:
        result = run(args)
    except ValueError as error:
        parser.error(str(error))
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        print_summary(result)
    return 0 if result['passed'] else 1


if __name__ == '__main__':
    raise SystemExit(main())
