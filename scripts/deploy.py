#!/usr/bin/env python3
"""发布包的 Linux 应用部署入口；只使用 Python 3 标准库。"""
import argparse
from contextlib import ExitStack
from datetime import datetime, timezone
import getpass
import hashlib
import http.cookiejar
import ipaddress
import json
import os
from pathlib import Path
import re
import secrets
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
from urllib.parse import quote, urljoin, urlsplit


APP_SERVICES = ('python-runtime', 'server', 'web', 'runtime-sdk', 'sdk')
REPORT = None


def phase(name):
    if REPORT:
        REPORT.phase(name)

SERVICE_ORDER = ('mysql', 'redis', 'kafka', 'elasticsearch') + APP_SERVICES
LAYOUT_FILE = '.deployment-layout.json'
APP_RECORD = '.deployment-apps.json'
UNIFIED_FILE = 'compose.yaml'
AUTH_RELEASE = '.es-authorization-release'
PENDING_LABEL = 'com.hengshucredit.tianshu.es-auth-owner'
AUTH_FILES = ('docker/es-authorization.compose.yml', 'docker/es-authorization.ca.yml',
              'docker/rule-engine-elasticsearch/bootstrap_es.py')
ARTIFACTS = {'server': ('server.jar', '/app/app.jar'),
             'python-runtime': ('python-runtime', '/opt/tianshu/runtime'),
             'web': ('dist', '/usr/share/nginx/html'),
             'runtime-sdk': ('runtime.jar', '/app/app.jar'),
             'sdk': ('runtime.jar', '/app/app.jar')}


class DeployError(Exception):
    pass


def validate_layout(release, target):
    if target == Path(target.anchor) or target == Path.home().resolve():
        raise DeployError('部署目标不能是文件系统根目录或用户主目录；请使用 /root/tianshu-decision-engine。')
    if release != target and release.parent not in (target / 'releases', target / 'deploy-prod/releases'):
        raise DeployError('新包必须解压到部署目录的 deploy-prod/releases/（旧平铺为 releases/）下，再指定外层目录为 --target。')


def run(command, cwd=None, check=True, env=None, input_text=None):
    result = subprocess.run(command, cwd=cwd, env=env, text=True, encoding='utf-8',
                            input=input_text, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=1800)
    if check and result.returncode:
        # Compose config / inspect 中有凭据，不把完整输出写入终端或日志。
        raise DeployError('命令失败，请检查原配置及服务日志：' + ' '.join(map(str, command)))
    return result


def _string_value(value):
    if isinstance(value, bool):
        return str(value).lower()
    return '' if value is None else str(value)


def _service_environment(service_config):
    environment = service_config.get('environment') or {}
    if isinstance(environment, list):
        return dict(item.split('=', 1) for item in environment if '=' in item)
    # Compose serializes literal dollars doubled so that its JSON can be reused as an override.
    return {str(key): _string_value(value).replace('$$', '$') for key, value in environment.items() if value is not None}


def _configured_network_names(plan, service):
    service_networks = plan['config']['services'][service].get('networks') or {}
    if isinstance(service_networks, list):
        keys = service_networks
    else:
        keys = service_networks.keys()
    names = set()
    for key in keys:
        definition = plan['config'].get('networks', {}).get(key, {})
        if isinstance(definition, dict):
            names.add(str(definition.get('name') or f"{plan['project']}_{key}"))
        else:
            names.add(f"{plan['project']}_{key}")
    return names


def _inspect_json(identifier, template, target):
    result = run(['docker', 'inspect', '--format', template, identifier], cwd=target, check=False)
    if result.returncode or not result.stdout.strip():
        raise DeployError('无法读取容器运行状态：' + identifier)
    try:
        return json.loads(result.stdout)
    except json.JSONDecodeError as error:
        raise DeployError('Docker 返回了无法解析的容器状态：' + identifier) from error


def _compose_service_ids(plan, target, service):
    result = run(plan['args'] + ['ps', '-q', service], cwd=target, check=False)
    if result.returncode:
        raise DeployError('无法读取 Compose 服务状态：' + service)
    return [item for item in result.stdout.split() if re.fullmatch(r'[0-9a-fA-F]{12,64}', item)]


def _expected_replicas(plan, service):
    configured = plan['config']['services'].get(service, {})
    declared = configured.get('scale', configured.get('deploy', {}).get('replicas', 1))
    requested = plan.get('counts', {}).get(service, declared)
    try:
        return int(requested)
    except (TypeError, ValueError) as error:
        raise DeployError('服务副本数不是有效整数：' + service) from error


def check_es_health(health, blocks):
    indices = health.get('indices', {})
    unavailable = [name for name, state in indices.items()
                   if state.get('status') == 'red' or state.get('unassigned_primary_shards')]
    if health.get('status') not in ('green', 'yellow') or health.get('timed_out') or \
            health.get('unassigned_primary_shards') or unavailable:
        names = '、'.join(sorted(unavailable)[:12]) or '请检查集群分片和磁盘水位'
        raise DeployError('ES 集群未就绪，健康请求超时或主分片不可用：' + names)
    for name, restrictions in {'_cluster': blocks.get('global', {}), **blocks.get('indices', {})}.items():
        if name != '_cluster' and not name.startswith(('.security', '.kibana')):
            continue
        for block in restrictions.values():
            if any(level.lower() in ('write', 'read') for level in block.get('levels', [])):
                raise DeployError(f'ES {name} 存在读取或写入限制，请检查磁盘水位和索引锁。')
    if not any(name.startswith('.security-profile-') for name in indices):
        print('ES 用户配置索引尚未初始化或不可见，建议使用 verify kibana --login 验证登录。')


def verify_es(identifier, target, audit):
    def read_api(path):
        # 通过管道传递授权头，进程参数和异常均不含口令。
        script = ('auth=$(printf "elastic:%s" "$ELASTIC_PASSWORD" | base64 -w0); '
                  """printf 'Authorization: Basic %s\\n' "$auth" | """
                  'curl -q -fsS -H @- --retry 10 --retry-connrefused --retry-delay 2 --max-time 8 "$1"')
        command = ['docker', 'exec', identifier, 'sh', '-ec', script, 'probe', 'http://127.0.0.1:9200/' + path]
        result = run(command, cwd=target, check=False)
        if not result.returncode:
            try:
                payload = json.loads(result.stdout)
                if isinstance(payload, dict) and 'error' not in payload:
                    return payload
            except ValueError:
                pass
        raise DeployError('ES 无法读取 ' + path.partition('?')[0] + '，请检查认证、权限及服务状态。')

    query = '_cluster/health?level=indices&filter_path=status,timed_out,unassigned_primary_shards,indices.*.status'
    if not audit:
        query += '&wait_for_status=yellow&timeout=5s'
    health = read_api(query)
    blocks = read_api('_cluster/state/blocks?filter_path=blocks') if audit else {}
    check_es_health(health, blocks.get('blocks', {}))
    if audit:
        stats = read_api('_nodes/_local/stats/fs?filter_path=nodes.*.fs.total')
        for node in stats.get('nodes', {}).values():
            space = node['fs']['total']
            report_disk_usage('ES 数据盘', space['total_in_bytes'], space['available_in_bytes'])


def verify_started_service(plan, target, service, *, audit=False):
    """确认 Compose 成功返回后，容器真的按解析后的配置运行。"""
    if not REPORT:
        return inspect_started_service(plan, target, service, audit=audit)
    with REPORT.service(service, _expected_replicas(plan, service)):
        return inspect_started_service(plan, target, service, audit=audit)


def inspect_started_service(plan, target, service, *, audit=False):
    service_config = plan['config']['services'][service]
    identifiers = _compose_service_ids(plan, target, service)
    if REPORT:
        REPORT.inventory(identifiers)
    expected = _expected_replicas(plan, service)
    if len(identifiers) != expected:
        raise DeployError(f'服务 {service} 实际运行 {len(identifiers)} 个副本，期望 {expected} 个。')
    configured_environment = _service_environment(service_config)
    expected_networks = _configured_network_names(plan, service)
    if expected <= 0:
        raise DeployError(f'服务 {service} 期望副本数必须大于零，无法确认就绪。')
    completed_probe = None
    degraded = []
    check_errors = []
    for identifier in identifiers:
        if REPORT:
            REPORT.checking(identifier)
        state = _inspect_json(identifier, '{{json .State}}', target)
        if state.get('OOMKilled') is True:
            # Docker 可能在自动重启后保留 OOM 标志。当前可用性仍单独按存活、健康和组件探测判断。
            warning = '曾因内存不足退出，请核对宿主机内存事件、容器限额和同期负载'
            print(f'内存预警：{service} 副本 {identifier[:12]} {warning}。', file=sys.stderr)
            if REPORT:
                REPORT.component('OOMKilled', warning)
        if not state.get('Running'):
            raise DeployError(f'服务 {service} 的容器未运行：{identifier}')
        health = state.get('Health') or {}
        check = service_config.get('healthcheck') or {}
        expects_health = check and not check.get('disable') and check.get('test') != ['NONE']
        if (expects_health or health) and health.get('Status') != 'healthy':
            raise DeployError(f'服务 {service} 的容器健康状态为 {health.get("Status", "unknown")}：{identifier}')
        live_environment = _inspect_json(identifier, '{{json .Config.Env}}', target)
        live_environment = dict(item.split('=', 1) for item in live_environment or [] if '=' in item)
        mismatched = sorted(key for key, value in configured_environment.items()
                            if live_environment.get(key) != value)
        if mismatched:
            raise DeployError('服务 ' + service + ' 的容器环境与生效 Compose 配置不一致：' + ', '.join(mismatched))
        if expected_networks:
            live_networks = set(_inspect_json(identifier, '{{json .NetworkSettings.Networks}}', target).keys())
            missing = sorted(expected_networks - live_networks)
            if missing:
                raise DeployError('服务 ' + service + ' 未加入生效网络：' + ', '.join(missing))
        fixed_ports = [port for port in service_config.get('ports', []) if port.get('published')]
        if fixed_ports:
            actual_ports = _inspect_json(identifier, '{{json .HostConfig.PortBindings}}', target) or {}
            for port in fixed_ports:
                key = f"{port['target']}/{port.get('protocol', 'tcp')}"
                published = str(port['published'])
                bindings = actual_ports.get(key) or []
                if not any(item['HostPort'] == published and (
                        not port.get('host_ip') or item['HostIp'] == port['host_ip']) for item in bindings):
                    raise DeployError(f'{service} 的 {key} 宿主机端口映射与 Compose 不一致。')
        # Run read-only requests on the actual replica, including legacy Compose files.
        probe = SERVICE_PROBES.get(service)
        if service == 'elasticsearch':
            if configured_environment.get('xpack.security.http.ssl.enabled') == 'false':
                verify_es(identifier, target, audit)
                completed_probe = 'ES 主分片检查通过。'
            else:
                print('ES 使用自定义连接配置，未检查分片。请从集群管理端核对安全索引。')
        if probe:
            completed_probe = PROBE_DESCRIPTIONS.get(service, 'ES 集群健康接口')
            result = run(['docker', 'exec', identifier, *probe], cwd=target, check=False)
            if result.returncode:
                raise DeployError(f'{service} 副本 {identifier[:12]} 功能探测失败：{completed_probe}')
        if service == 'server':
            try:
                issues = read_component_checks(identifier, state.get('StartedAt'), target, configured_environment,
                                               audit, plan.get('require_snapshot', False))
                degraded.extend(issues)
            except DeployError as error:
                check_errors.append(str(error))
                if REPORT:
                    REPORT.replica('失败')
                continue
        if REPORT:
            REPORT.replica('降级' if service == 'server' and issues else '通过')
    if check_errors:
        raise DeployError('；'.join(check_errors))
    if service == 'server':
        switches = {'Kafka 日志消费': configured_environment.get('RULE_KAFKA_ENABLED', '').lower() == 'true',
                    'ES 日志检索': configured_environment.get('RULE_SEARCH_ENABLED', '').lower() == 'true',
                    'Kibana Discover': bool(configured_environment.get('KIBANA_PUBLIC_URL')) and
                                       configured_environment.get('RULE_SEARCH_ENABLED', '').lower() == 'true',
                    'ClamD 上传扫描': bool(configured_environment.get('UPLOAD_ANTIVIRUS_HOST')),
                    'Python 模型执行': bool(configured_environment.get('RULE_PYTHON_ENDPOINTS'))}
        print('server 功能配置：' + '，'.join(name + ('已启用' if enabled else '未启用')
                                             for name, enabled in switches.items()), flush=True)
    print(f'{service}: {len(identifiers)} 个副本运行，配置与网络已核对。'
          + (completed_probe or ('已通过容器健康检查。' if health else '未定义容器健康检查。')), flush=True)
    return degraded


def expected_checks(env):
    search = env.get('RULE_SEARCH_ENABLED', '').lower() == 'true'
    checks = {'mysql': True, 'redis': True, 'sftp': True,
              'clamd': bool(env.get('UPLOAD_ANTIVIRUS_HOST', env.get('LEDGER_ANTIVIRUS_HOST', '')).strip()),
              'elasticsearch': search, 'kibana': search and bool(env.get('KIBANA_PUBLIC_URL', '').strip())}
    nodes = {item.strip() for item in env.get('RULE_PYTHON_ENDPOINTS', '').split(',') if item.strip()}
    if nodes:
        checks.update({f'python-{index + 1}': True for index in range(len(nodes))})
    else:
        checks['python'] = False
    return checks


def check_snapshot(identifier, report, env, started_ms, audit):
    now = int(time.time() * 1000)
    problems, summary = [], []
    expected = expected_checks(env)
    for name, enabled in expected.items():
        entry = report.get(name)
        status = entry.get('status') if isinstance(entry, dict) else None
        stamp = entry.get('checkedAt') if isinstance(entry, dict) else None
        fresh = (type(stamp) is int and started_ms <= stamp <= now + 5000
                 and (not enabled or now - stamp <= 90000))
        if not fresh:
            result = '缺失或过期'
        elif status == 'UP' and enabled:
            result = '连接成功'
        elif status == 'DISABLED' and not enabled:
            result = '未启用'
        else:
            result = '连接失败' if status == 'DOWN' else '状态与配置不符'
        summary.append(name + '=' + result)
        if REPORT:
            REPORT.component(name, result)
        if result not in ('连接成功', '未启用'):
            problems.append(name)
    print(f'server {identifier[:12]} 当前探测：' + '，'.join(summary), flush=True)
    for key in report.keys() - expected.keys():
        if re.fullmatch(r'python(?:-[0-9]+)?', key):
            problems.append('python 节点数与配置不符')
            break
    if problems and (audit or set(problems).intersection(('mysql', 'redis', 'sftp'))):
        raise DeployError(f'server {identifier[:12]} 组件核验失败：' + '、'.join(problems))
    return problems


def read_component_checks(identifier, started, target, env, audit, require_snapshot):
    if not started:
        raise DeployError('无法确认 server 容器启动时间，不能核验组件状态。')
    # Docker 的时间戳可含纳秒，较早的 Python 只接受 3 或 6 位小数。
    timestamp = re.sub(r'(\.\d{6})\d+', r'\1', started.replace('Z', '+00:00'))
    started_ms = int(datetime.fromisoformat(timestamp).timestamp() * 1000)
    # 探测在 ApplicationReadyEvent 后异步执行。只在启动时短暂等待第一轮，不把旧进程快照当成结果。
    deadline = time.monotonic() + (0 if audit else 25)
    expected = expected_checks(env)
    while True:
        result = run(['docker', 'exec', identifier, 'cat', '/tmp/tianshu-component-checks.json'],
                     cwd=target, check=False)
        try:
            report = json.loads(result.stdout) if not result.returncode else {}
        except ValueError:
            report = {}
        if not isinstance(report, dict):
            report = {}
        if all(isinstance(report.get(key), dict) and type(report[key].get('checkedAt')) is int
               and report[key]['checkedAt'] >= started_ms for key in expected) or time.monotonic() >= deadline:
            break
        time.sleep(1)
    if not report:
        report_component_checks(identifier, started, target, audit)
        if audit or require_snapshot:
            raise DeployError(f'server {identifier[:12]} 缺少实时组件快照，请核对 JAR 版本及 /tmp 写入权限。')
        print('未取得实时组件状态，仅显示旧版启动日志，组件待核验。', file=sys.stderr)
        return ['状态未知']
    return check_snapshot(identifier, report, env, started_ms, audit)


def report_component_checks(identifier, started, target, audit):
    result = run(['docker', 'logs', '--since', started, '--tail', '2000', identifier], cwd=target, check=False)
    statuses = {}
    for line in (result.stdout + '\n' + result.stderr).splitlines():
        match = re.search(r'ComponentConnectionReporter\s*:\s*基础组件(未启用|连接成功|连接失败) '
                          r'component=(mysql|redis|sftp|clamd|elasticsearch|kibana|python)\b(?: target=(\S+))?', line)
        if match:
            statuses[(match[2], match[3])] = match[1]
    if result.returncode or not statuses:
        print(f'server {identifier[:12]}：当前启动的最近日志无可用组件探测记录。')
        return
    by_component = {}
    for (component, _), status in statuses.items():
        by_component.setdefault(component, set()).add(status)
    summary = {name: ('连接失败' if '连接失败' in values else '连接成功' if '连接成功' in values else '未启用')
               for name, values in by_component.items()}
    print(f'server {identifier[:12]} 最近探测：' + '，'.join(k + '=' + v for k, v in sorted(summary.items())))
    if audit and '连接失败' in summary.values():
        raise DeployError('应用最近一次组件探测失败：' + '、'.join(k for k, v in summary.items() if v == '连接失败'))


SERVICE_PROBES = {
    'mysql': ['sh', '-ec', 'MYSQL_PWD="$MYSQL_PASSWORD" mysql --protocol=TCP -h127.0.0.1 '
              '-u"$MYSQL_USER" --connect-timeout=5 --database="$MYSQL_DATABASE" -Nse "SELECT 1" | grep -qx 1'],
    'redis': ['sh', '-ec', 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --raw ping | grep -qx PONG'],
    'web': ['sh', '-ec', 'wget -T 5 -qO /dev/null http://127.0.0.1/index.html && '
            'wget -T 5 -qO- http://127.0.0.1:8080/actuator/health/readiness | grep -q ' + """'"status":"UP"'"""],
    'python-runtime': ['/opt/supervisor/bin/python', '-m', 'tianshu_runtime.readiness', 'wait'],
}
PROBE_DESCRIPTIONS = {'mysql': '应用账号在目标库执行 SELECT 1', 'redis': '认证 PING 返回 PONG',
                      'web': '首页和代理至 server 的 readiness', 'python-runtime': '管理 RPC 与在线模型就绪'}


def validate_server_settings(env):
    if env.get('RULE_GLOBAL_ACCESS_ENABLED', '').lower() == 'true' and not env.get('RULE_GLOBAL_ACCESS_PUBLIC_KEY', '').strip():
        raise DeployError('已启用全局签名，请在停服前补齐 RULE_GLOBAL_ACCESS_PUBLIC_KEY。')
    endpoints = env.get('RULE_PYTHON_ENDPOINTS', '').strip()
    if endpoints:
        for endpoint in endpoints.split(','):
            if (not re.fullmatch(r'[A-Za-z0-9.-]+:[1-9][0-9]{0,4}', endpoint.strip())
                    or int(endpoint.rsplit(':', 1)[1]) > 65535):
                raise DeployError('RULE_PYTHON_ENDPOINTS 需要有效的主机名和端口，节点之间使用英文逗号。')
        admin, data = env.get('PYTHON_MANAGEMENT_TOKEN', ''), env.get('PYTHON_EXECUTION_TOKEN', '')
        if min(len(admin), len(data)) < 32 or admin == data:
            raise DeployError('Python 管理与执行令牌须各至少 32 位且不同。')
    if env.get('RULE_SEARCH_ENABLED', '').lower() == 'true' and 'RULE_SEARCH_URL' in env:
        try:
            url = urlsplit(env['RULE_SEARCH_URL'])
            valid = (url.scheme in ('http', 'https') and url.hostname and url.username is None
                     and not url.query and not url.fragment and url.port != 0)
        except ValueError:
            valid = False
        if not valid:
            raise DeployError('RULE_SEARCH_URL 需要有效的 HTTP(S) 地址，请将凭据单独配置。')


def preflight_protocols(plan, target, release):
    """在调用方网络运行新包的独立预检入口，不挂载现场目录或执行 Spring 初始化。"""
    for service in plan['services']:
        if service not in ('server', 'sdk', 'runtime-sdk'):
            continue
        consumer = plan['config']['services'][service]
        env = _service_environment(consumer)
        role = 'server' if service == 'server' else 'sdk'
        settings = {key: env.get('SPRING_DATA_' + key, env.get(key, ''))
                    for key in ('REDIS_HOST', 'REDIS_PORT', 'REDIS_PASSWORD', 'REDIS_DATABASE')}
        if not settings['REDIS_DATABASE']:
            settings['REDIS_DATABASE'] = '0'
        if role == 'server':
            validate_server_settings(env)
            for key in ('MYSQL_HOST', 'MYSQL_PORT', 'MYSQL_DATABASE', 'MYSQL_USERNAME', 'MYSQL_PASSWORD',
                        'ENGINE_SFTP_HOST', 'ENGINE_SFTP_PORT', 'ENGINE_SFTP_HOST_FINGERPRINT',
                        'ENGINE_SFTP_USERNAME', 'ENGINE_SFTP_PASSWORD'):
                settings[key] = env.get(key, '')
        # 使用独立环境变量传递凭据，避免出现在命令行、临时覆盖文件或异常中。
        process_env = os.environ.copy()
        values = {'TIANSHU_PROBE_ROLE': role,
                  'TIANSHU_FIRST_INSTALL': str(not plan['counts'].get('server')).lower()}
        for key, value in settings.items():
            source = 'TIANSHU_PREFLIGHT_' + key
            process_env[source] = value
            values[key] = '${' + source + ':-}'
        probe = {key: consumer[key] for key in ('image', 'platform', 'extra_hosts', 'dns', 'dns_search',
                                               'dns_opt', 'network_mode') if key in consumer}
        if consumer.get('networks'):
            probe['networks'] = list(consumer['networks'])
        probe.update(environment=values, read_only=True, cap_drop=['ALL'], tmpfs=['/tmp:rw,nosuid,nodev,size=64m'],
                     volumes=[{'type': 'bind', 'source': str(release / 'docker/runtime/server.jar'),
                               'target': '/probe.jar', 'read_only': True, 'bind': {'create_host_path': False}}],
                     entrypoint=['timeout', '-k', '3', '50', 'java', '-Xmx192m', '-jar', '/probe.jar',
                                 '--check-infrastructure'])
        name = 'tianshu-protocol-probe'
        result = run(plan['args'] + ['-f', '-', 'run', '--rm', '--no-deps', '-T', name],
                     cwd=target, check=False, env=process_env, input_text=json.dumps({'services': {name: probe}}))
        lines = result.stdout.splitlines()
        hints = {'mysql': 'MySQL 认证或 SELECT 1 失败，请核对目标库、应用账号和权限',
                 'redis': 'Redis 认证、选库或 PING 失败，请核对密码及数据库编号',
                 'sftp': 'SFTP 指纹、登录或托管目录校验失败，请核对服务账号和 ENGINE_SFTP_HOST_FINGERPRINT'}
        for component, hint in hints.items():
            if 'CHECK_FAILED=' + component in lines:
                raise DeployError(f'{service} 发布前预检失败：{hint}。旧应用尚未停止。')
        if result.returncode or 'CHECK_OK=' + role not in lines:
            raise DeployError(f'{service} 协议预检未完成，请核对 JAR、Java 镜像、网络和超时。旧应用尚未停止。')
        if 'CHECK_PENDING=sftp' in lines:
            print('首次空库部署，本机 SFTP 认证依赖策略表，将在初始化后逐副本核验。', flush=True)
        print(f'{service} 发布前协议预检通过。', flush=True)


def preflight_connections(plan, target):
    """Use a disposable client on the consumer networks, before stopping the installed apps."""
    for service in plan['services']:
        if service not in ('server', 'runtime-sdk', 'sdk'):
            continue
        consumer = plan['config']['services'][service]
        env = _service_environment(consumer)
        endpoints = [(label, env[host], env[port]) for label, host, port in (
            ('MySQL', 'MYSQL_HOST', 'MYSQL_PORT'), ('Redis', 'REDIS_HOST', 'REDIS_PORT'),
            ('SFTP', 'ENGINE_SFTP_HOST', 'ENGINE_SFTP_PORT')) if env.get(host) and env.get(port)]
        for label, host, port in endpoints:
            if not re.fullmatch(r'[a-zA-Z0-9_.:%-]+', host) or not port.isdecimal() or not 0 < int(port) <= 65535:
                raise DeployError(f'{service} 的 {label} 连接地址或端口无效。')
        if not endpoints:
            continue
        if service == 'server' and env.get('ENGINE_SFTP_HOST') == 'sftp':
            validate_local_host_key(plan, target, env)
        # Reuse networking options without copying published ports, data mounts or secrets.
        probe = {key: consumer[key] for key in ('image', 'platform', 'extra_hosts', 'dns', 'dns_search',
                                                  'dns_opt', 'network_mode') if key in consumer}
        if consumer.get('networks'):
            probe['networks'] = list(consumer['networks'])
        probe['entrypoint'] = ['bash', '-ec']
        probe['read_only'] = True
        probe['cap_drop'] = ['ALL']
        name = 'tianshu-connection-probe'
        overlay = json.dumps({'services': {name: probe}})
        script = ('while (( $# )); do '
                  """if ! timeout 5 bash -c 'exec 3<>"/dev/tcp/$1/$2"' probe "$2" "$3"; then """
                  'echo "CHECK_FAILED=$1"; exit 1; fi; shift 3; done')
        argv = [value for endpoint in endpoints for value in endpoint]
        result = run(plan['args'] + ['-f', '-', 'run', '--rm', '--no-deps', '-T', name, script, 'probe', *argv],
                     cwd=target, input_text=overlay, check=False)
        for label, host, port in endpoints:
            if f'CHECK_FAILED={label}' in result.stdout.splitlines():
                raise DeployError(f'{service} 无法从应用网络连接 {label} {host}:{port}。核对生效 env、'
                                  '网络和监听端口。同机随包服务使用 mysql:3306、redis:6379、sftp:2222。')
        if result.returncode:
            raise DeployError(f'{service} 网络预检容器失败，请核对镜像中的 bash、timeout 及网络配置。')
        print(service + ' TCP 连接通过：' + '、'.join(f'{label}={host}:{port}' for label, host, port in endpoints))


def detect_compose():
    for command in (['docker', 'compose'], ['docker-compose']):
        try:
            result = run(command + ['version', '--short'], check=False)
        except FileNotFoundError:
            continue
        version = re.search(r'v?(\d+)\.', result.stdout)
        if result.returncode == 0 and version and int(version.group(1)) >= 2:
            return command
    raise DeployError('需要现代 Compose v2+：docker compose 或 docker-compose（不支持 Python v1）。')


def digest(file):
    value = hashlib.sha256()
    with file.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            value.update(chunk)
    return value.hexdigest()


def verify_release(release):
    manifest = release / 'SHA256SUMS.txt'
    if not manifest.is_file():
        raise DeployError('缺少 SHA256SUMS.txt，请使用完整的新发布包。')
    verified = set()
    for line in manifest.read_text(encoding='utf-8').splitlines():
        match = re.fullmatch(r'([0-9a-fA-F]{64})  (.+)', line)
        if not match:
            raise DeployError('发布包校验清单格式错误。')
        relative = Path(match[2])
        file = release / relative
        if relative.is_absolute() or '..' in relative.parts or file.resolve() != file.absolute():
            raise DeployError('发布包清单包含越界路径或符号链接。')
        if match[2] in ('.env.server', '.env.client'):
            # 显式附带配置的私有包首次安装后，允许部署方编辑这两份配置。
            continue
        if not file.is_file() or digest(file) != match[1].lower():
            raise DeployError('发布包文件缺失或校验失败：' + match[2])
        verified.add(match[2])
    for name in ('deploy.py', 'docker/runtime/server.jar', 'docker/runtime/runtime.jar',
                 'docker/runtime/dist/index.html', 'BUILD-INFO.txt'):
        if name not in verified:
            raise DeployError('发布包清单缺少：' + name)
    # 不复制清单之外的前端文件，防止重复解压留下旧资源。
    frontend = list((release / 'docker/runtime/dist').rglob('*'))
    if any(file.is_symlink() for file in frontend):
        raise DeployError('dist 不允许符号链接。')
    actual = {file.relative_to(release).as_posix() for file in frontend if file.is_file()}
    if not actual.issubset(verified):
        raise DeployError('dist 存在未校验的文件，请解压到一个新的空目录。')
    python = release / 'docker/runtime/python-runtime'
    if python.exists():
        if python.is_symlink() or any(p.is_symlink() or (p.is_file() and p.relative_to(release).as_posix() not in verified)
                                      for p in python.rglob('*')):
            raise DeployError('Python Runtime 含清单外的文件或符号链接。')
    return verified


def quickstart_digest(config, compose):
    # 续装允许安装器补写本机主机密钥指纹，不能在重试时悄悄切换项目、依赖或挂载。
    env = re.sub(rb'(?m)^ENGINE_SFTP_HOST_FINGERPRINT=.*$', b'ENGINE_SFTP_HOST_FINGERPRINT=', config.read_bytes())
    return hashlib.sha256(env + b'\0' + compose.read_bytes()).hexdigest()


def prepare_quickstart(release, target, verified, options):
    """仅在新目录创建本机五服务项目。失败续装复用密钥，永不重置已安装的配置。"""
    ports = (options.web_port, options.api_port)
    if any(not 1 <= port <= 65535 for port in ports) or len(set(ports)) != 2:
        raise DeployError('Web 和 API 端口须在 1 到 65535 之间，且不能相同。')
    if not 1 <= options.replicas <= 32:
        raise DeployError('server 副本数须在 1 到 32 之间。')
    subnet = options.subnet
    if subnet:
        try:
            network = ipaddress.IPv4Network(subnet)
        except ValueError:
            raise DeployError('请指定有效的 IPv4 子网 CIDR。') from None
        if not any(network.subnet_of(ipaddress.ip_network(block)) for block in
                   ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16')) or network.num_addresses < options.replicas + 10:
            raise DeployError('请指定有足够地址的私有 IPv4 子网，并避开现有网段。')
        subnet = str(network)
    config = target / '.env.server'
    compose = target / 'docker' / UNIFIED_FILE
    marker = target / '.quickstart.json'
    settings = dict(web=ports[0], api=ports[1], replicas=options.replicas, subnet=subnet or '')
    if any((target / name).exists() for name in (APP_RECORD, LAYOUT_FILE, 'config', 'deploy-prod', '.env.client', '.env')):
        raise DeployError('快速安装仅适用于新目录。已有环境请去掉 --quickstart，按原配置更新。')
    template = '.env.server.example'
    if template not in verified or any((release / name).exists() for name in ('.env.server', '.env.client')):
        raise DeployError('快速安装需要已校验的公开配置模板，不能带入私有配置。')
    text = (release / template).read_text(encoding='utf-8')
    keys = set(re.findall(r'(?m)^([A-Z0-9_]+)=', text))
    conflicts = (keys | {'COMPOSE_PROJECT_NAME', 'SFTP_SERVER_JAR', 'COMPOSE_FILE', 'COMPOSE_ENV_FILES'}) & os.environ.keys()
    conflicts.discard('SPRING_SQL_INIT_MODE')
    if conflicts:
        raise DeployError('快速安装请清除与配置同名的环境变量：' + '、'.join(sorted(conflicts)))
    if marker.exists():
        if any(item.resolve() != item or not item.is_file() for item in (marker, compose, config)):
            raise DeployError('上次快速安装文件不完整，请先核对实际目录。')
        settings['digest'] = quickstart_digest(config, compose)
        if json.loads(marker.read_text(encoding='utf-8')) != settings:
            raise DeployError('配置或参数已改变，请先核对原快速安装目录和命令。')
        print('继续上次快速安装，沿用原有凭据和数据。', flush=True)
        return
    if any(path.exists() or path.is_symlink() for path in (config, compose.parent, marker)):
        raise DeployError('快速安装不会覆盖已有配置或 docker 目录，请使用新安装目录。')
    project = 'tianshu-' + secrets.token_hex(5)
    values = dict(DEPLOY_PROJECT=project, ENGINE_NETWORK=project + '-engine', MYSQL_HOST='mysql',
                  REDIS_HOST='redis', ENGINE_SFTP_HOST='sftp', ENGINE_SFTP_HOST_FINGERPRINT='',
                  FRONTEND_PORT=str(ports[0]), SERVER_PUBLIC_PORT=str(ports[1]), SERVER_REPLICAS=str(options.replicas),
                  RULE_GLOBAL_ACCESS_ENABLED='false', RULE_GLOBAL_ACCESS_PUBLIC_KEY='',
                  RULE_ENGINE_INITIAL_DATA_ENABLED='false')
    for prefix in ('APP', 'SERVER_PUBLIC', 'MYSQL', 'REDIS', 'ENGINE_SFTP'):
        values[prefix + '_BIND_ADDRESS'] = '127.0.0.1'
    for key in ('MYSQL_PASSWORD', 'MYSQL_ROOT_PASSWORD', 'REDIS_PASSWORD', 'RULE_AUTH_MASTER_KEY',
                'ENGINE_SFTP_PASSWORD', 'KAFKA_PASSWORD'):
        values[key] = secrets.token_hex(32)
    for key, value in values.items():
        text, count = re.subn(r'(?m)^' + key + '=.*$', key + '=' + value, text)
        if count != 1:
            raise DeployError('快速安装模板字段缺失或重复：' + key)
    text += '\nSFTP_SERVER_JAR=./rule-engine-sftp/server.jar\n'
    lines = ['name: ${DEPLOY_PROJECT}', 'services:']
    for service in CORE:
        stack = 'server' if service == 'web' else service
        lines += ['  ' + service + ':', '    extends: {file: docker-compose.' + stack + '.yml, service: ' + service + '}']
        if service in ('mysql', 'redis', 'sftp'):
            lines.append('    ports: !reset []')
        if service == 'sftp':
            lines.append('    networks: [rule-engine]')
    lines += ['volumes:', '  server-logs: {}', '  model-files: {}', '  sftp-data: {}',
              'networks:', '  rule-engine:', '    name: ${ENGINE_NETWORK}']
    if subnet:
        lines += ['    ipam:', '      config:', '        - subnet: ' + subnet]
    with tempfile.TemporaryDirectory(dir=target, prefix='.quickstart-') as temp:
        stage = Path(temp)
        staged = stage / config.name
        with staged.open('x', encoding='utf-8') as stream:
            staged.chmod(0o600)
            stream.write(text)
        install_app_definitions(release, stage, verified, infrastructure=('mysql', 'redis', 'sftp'))
        (stage / 'docker' / UNIFIED_FILE).write_text('\n'.join(lines) + '\n', encoding='utf-8')
        settings['digest'] = quickstart_digest(staged, stage / 'docker' / UNIFIED_FILE)
        (stage / marker.name).write_text(json.dumps(settings), encoding='utf-8')
        staged.rename(config)
        (stage / 'docker').rename(compose.parent)
        (stage / marker.name).rename(marker)
    print('已创建本机独立项目。MySQL、Redis、SFTP 仅在项目网络内可用，请安全备份 .env.server。', flush=True)


def install_app_definitions(release, target, verified, sdk=False, infrastructure=()):
    """只补齐用户点名的本机组件。连接参数、远端地址和包内模板都不代表启动意图。"""
    if (target / 'docker' / UNIFIED_FILE).is_file():
        check_install_layout(target)
        if infrastructure or sdk:
            raise DeployError('统一项目请先在清单中选取服务并手动部署，更新命令不追加 --with 或 --sdk。')
        print('已保留现场 docker/compose.yaml 和各模块定义，只更新应用制品。', flush=True)
        return
    selected = {SERVICE_ALIASES.get(name, name) for name in infrastructure}
    names = []
    if sdk:
        names.append('docker/docker-compose.client.yml')
    for service in ('mysql', 'redis', 'kafka', 'upload-clamd', 'sftp', 'elasticsearch', 'kibana'):
        if service in selected:
            names.append('docker/' + SERVICE_STACKS[service][0])
    if 'mysql' in selected:
        names.extend(('docker/credit-example.compose.yml', 'docker/rule-engine-mysql/conf.d/itlubber.cnf'))
    if 'redis' in selected:
        names.append('docker/rule-engine-redis/redis.conf')
    if 'kafka' in selected:
        names.append('docker/rule-engine-kafka/start-kafka.sh')
    if 'sftp' in selected:
        names.append('docker/docker-compose.sftp.engine-network.yml')
    if selected & {'elasticsearch', 'kibana'}:
        names.extend((*AUTH_FILES, 'docker/rule-engine-elasticsearch/README.md',
                      'docker/rule-engine-elasticsearch/kibana_access.py',
                      'docker/rule-engine-elasticsearch/log_replica_policy.py'))
    if 'elasticsearch' in selected:
        names.extend(('docker/docker-compose.elasticsearch.snapshot.yml',
                      'docker/rule-engine-elasticsearch/setup_es_user.py'))
    if 'kibana' in selected:
        names.extend(('docker/docker-compose.kibana.npm-network.yml', 'docker/docker-compose.kibana.ca.yml',
                      'docker/publish-ports/kibana.yml', 'docker/rule-engine-elasticsearch/bootstrap_kibana.py',
                      'docker/rule-engine-elasticsearch/setup_kibana.py'))
    if (target / LAYOUT_FILE).is_file():
        print('识别为已有部署，按布局记录更新应用。', flush=True)
    else:
        if any((target / name).exists() for name in ('config', 'deploy-prod/current', 'deploy-prod/docker')):
            raise DeployError('请核对旧部署布局，再执行应用安装。')
        for name in ['.env.server'] + (['.env.client'] if sdk else []):
            if not (target / name).is_file():
                raise DeployError('请在安装目录配置实际的 ' + name + '，模板在 ' + str(release / (name + '.example')))
        if any((target / 'docker' / file).exists() for file in (
                'docker-compose.server.yml', 'docker-compose.full.yml', 'docker-compose.yml')):
            print('识别为已有部署，使用现有 Compose 更新应用。', flush=True)
        else:
            names.extend(('docker/nginx/default.conf', 'docker/nginx/proxy.conf', 'docker/docker-compose.server.yml'))
    # 老版本 server 仍需连接参数的兼容映射，覆盖文件本身不会定义其他服务。
    names.extend(name for name in ('docker/compose.server-compat.yml', 'docker/server-compat.env') if name in verified)
    for name in names:
        destination = target / name
        if name not in verified or destination.resolve() != destination:
            raise DeployError('无效的应用配置路径或缺少包内校验：' + name)
        if destination.exists() and not destination.is_file():
            raise DeployError('应用配置目标不是文件：' + name)
    for name in names:
        destination = target / name
        if not destination.exists():
            destination.parent.mkdir(parents=True, exist_ok=True)
            replace_file(release / name, destination)
    es_tool = Path('docker/rule-engine-elasticsearch/setup_es_user.py')
    if 'elasticsearch' in selected and digest(target / es_tool) != digest(release / es_tool):
        print('已保留现场 ES 账号脚本。安装器使用已校验的新包授权器；命令行工具见 ' + str(release / es_tool), flush=True)
    kibana = Path('docker/docker-compose.kibana.yml')
    if 'kibana' in selected and digest(target / kibana) != digest(release / kibana):
        print('已保留现场 Kibana 定义。直接通过 Compose 启动时请核对引导脚本和令牌挂载：'
              + str(release / kibana), flush=True)


def compose_plan(command, target, files, project=None, containers=(), sdk=False, selected=None, env_root=None,
                 env_files=None):
    names = [file.name for file in files]
    # 清单仅在选取 SDK 时声明 runtime-sdk。容器标签里的实际 env 列表仍优先。
    unified = next((file.read_text(encoding='utf-8-sig') for file in files
                    if file.name == UNIFIED_FILE and file.is_file()), '')
    if re.search(r'(?m)^[ \t]+runtime-sdk\s*:', unified) or any(name in ('docker-compose.full.yml', 'docker-compose.yml') for name in names):
        envs = ['.env.client', '.env.server']
    elif 'docker-compose.client.yml' in names:
        envs = ['.env.client']
    else:
        envs = ['.env.server']
    args = list(command)
    if project:
        args += ['--project-name', project]
    env_root = env_root or (target / 'config' if (target / LAYOUT_FILE).is_file() else target)
    env_files = env_files or [env_root / name for name in envs]
    for env_file in env_files:
        if not env_file.is_file():
            raise DeployError('请先填写生效的环境文件：' + str(env_file))
        args += ['--env-file', str(env_file)]
    for file in files:
        if not file.is_file():
            raise DeployError('原 Compose 文件不存在：' + str(file))
        args += ['-f', str(file)]
    if 'docker-compose.python.yml' in names or 'docker-compose.python.yml' in unified:
        args += ['--profile', 'python-runtime']
    config = json.loads(run(args + ['config', '--format', 'json'], cwd=target).stdout)
    compat = target / 'docker/compose.server-compat.yml'
    server = config['services'].get('server')
    if server is not None and compat.is_file() and compat not in files:
        original = server.get('environment', {})
        if 'RULE_SEARCH_ENABLED' not in original or 'ENGINE_SFTP_HOST' not in original:
            args.extend(['-f', str(compat)])
            files = [*files, compat]
            config = json.loads(run(args + ['config', '--format', 'json'], cwd=target).stdout)
            effective = config['services']['server'].get('environment', {})
            if any(effective.get(key) != value for key, value in original.items()):
                raise DeployError('旧版 server 连接映射与现场环境覆盖冲突，请核对生效的 env_file。')
    inherited = set()
    for path in env_files:
        assignments = re.findall(r'(?m)^\s*(?:export\s+)?([A-Za-z_][A-Za-z_0-9]*)\s*=',
                                 path.read_text(encoding='utf-8-sig'))
        inherited.update(set(assignments).intersection(os.environ))
    inherited.discard('SPRING_SQL_INIT_MODE')  # explicitly forced by the ZIP upgrade entry
    if inherited:
        print('Compose 同名环境变量优先于 ' + '、'.join(map(str, env_files)) + '：'
              + ', '.join(sorted(inherited)) + '。如需文件值，请 unset 对应变量。', flush=True)
    counts = {}
    for item in containers:
        name = item['Config']['Labels']['com.docker.compose.service']
        counts[name] = counts.get(name, 0) + 1
    for name, observed in list(counts.items()):
        definition = config['services'].get(name, {})
        declared = definition.get('scale', definition.get('deploy', {}).get('replicas'))
        if declared is not None:
            counts[name] = max(int(declared), observed)
    # 兼容旧停机入口只留下 Python 的情况，保留原先只部署 server 的独立项目。
    include_app = not counts or UNIFIED_FILE in names or set(counts) == {'python-runtime'}
    services = [name for name in APP_SERVICES if name in config['services']
                and (name in counts or (include_app and name in ('server', 'web'))
                     or (name in ('sdk', 'runtime-sdk') and (sdk or envs == ['.env.client'])))]
    if selected is not None:
        services = [name for name in dict.fromkeys(selected) if name in config['services']]
        if not services:
            raise DeployError('Compose 配置中找不到指定服务：' + ', '.join(selected))
    if not services:
        raise DeployError('没有找到可部署的应用服务。')
    # 固定解析后的项目名，保留通过 -p 创建的现有项目和命名卷。
    if not project:
        args[len(command):len(command)] = ['--project-name', config['name']]
    return {'args': args, 'config': config, 'services': services, 'counts': counts,
            'files': files, 'env_files': env_files, 'project': project or config['name'], 'containers': containers}


def compose_containers():
    for attempt in range(3):
        ids = run(['docker', 'ps', '-aq', '--filter', 'label=com.docker.compose.project']).stdout.split()
        if not ids:
            return []
        try:
            labels_output = run(['docker', 'inspect', '--format', '{{json .Config.Labels}}'] + ids).stdout
            break
        except DeployError:
            # A completed --rm authorization job may disappear between the inventory and inspect.
            if attempt == 2:
                raise
    return [{'Config': {'Labels': json.loads(line)}, '_id': identifier}
            for identifier, line in zip(ids, labels_output.splitlines()) if line.strip()]


def container_groups(target, services=APP_SERVICES, containers=None):
    groups = {}
    if containers is None:
        containers = compose_containers()
    for item in containers:
        labels = item.get('Config', {}).get('Labels') or {}
        if services is not None and labels.get('com.docker.compose.service') not in services:
            continue
        if labels.get('com.docker.compose.oneoff', '').lower() == 'true':
            continue
        files = tuple(Path(p).resolve() for p in labels.get('com.docker.compose.project.config_files', '').split(',') if p)
        if not any(file.parent == target / 'docker' for file in files):
            continue
        groups.setdefault((labels['com.docker.compose.project'], files), []).append(item)
    return groups


def check_install_layout(target):
    if not (target / LAYOUT_FILE).is_file():
        if (target / 'config').is_dir() or (target / 'deploy-prod/current').exists():
            raise DeployError('共享目录缺少 .deployment-layout.json，不能回退读取外层 env 备份；请恢复原布局记录。')
        if (target / 'deploy-prod/docker').is_dir():
            raise DeployError('检测到旧 deploy-prod 布局；外层 env 是备份。请在原运行目录操作或先执行 --adopt-layout。')


# 第一项是首次启动的默认定义，其他项是可以承载同一服务的现有拓扑。
SERVER_STACKS = ('docker-compose.server.yml', 'docker-compose.full.yml', 'docker-compose.yml')
SERVICE_STACKS = {
    **{s: ('docker-compose.' + s + '.yml', 'docker-compose.full.yml') for s in ('mysql', 'redis', 'kafka')},
    'elasticsearch': ('docker-compose.elasticsearch.yml',), 'sftp': ('docker-compose.sftp.yml',),
    'upload-clamd': ('docker-compose.clamd.yml',), 'kibana': ('docker-compose.kibana.yml',),
    'server': SERVER_STACKS, 'web': SERVER_STACKS, 'python-runtime': SERVER_STACKS,
    'runtime-sdk': ('docker-compose.client.yml', 'docker-compose.full.yml', 'docker-compose.yml'),
    'hengshu-supplier': ('docker-compose.hengshu-supplier.yml',),
}
SERVICE_ALIASES = {'es': 'elasticsearch', 'python': 'python-runtime', 'clamd': 'upload-clamd',
                   'sdk': 'runtime-sdk', 'supplier': 'hengshu-supplier'}
CORE = ('mysql', 'redis', 'sftp', 'server', 'web')
START_ORDER = ('mysql', 'redis', 'kafka', 'sftp', 'upload-clamd', 'elasticsearch', 'kibana',
               'python-runtime', 'server', 'web', 'runtime-sdk', 'hengshu-supplier')


def ordered_services(names):
    requested = {SERVICE_ALIASES.get(item, item) for name in names for item in (CORE if name == 'core' else [name])}
    return [name for name in START_ORDER if name in requested]


def service_catalog():
    aliases = {name: alias for alias, name in SERVICE_ALIASES.items()}
    print('仅启动明确列出的服务。core 只适用于 verify 检查。')
    for name in START_ORDER:
        print(f'{aliases.get(name, name):10} {name:18} docker/{SERVICE_STACKS[name][0]}'
              + (' + docker/docker-compose.python.yml' if name == 'python-runtime' else ''))


def recorded_projects(target):
    # 共享布局还登记了基础服务。平铺安装只记录曾经部署的应用，不能从文件存在推断 SDK 启动意图。
    records = {}
    for name in (LAYOUT_FILE, APP_RECORD):
        file = target / name
        if not file.exists():
            continue
        if file.is_symlink():
            raise DeployError('部署记录不能是符号链接：' + name)
        for row in json.loads(file.read_text(encoding='utf-8'))['projects']:
            files = tuple((target / path).resolve() for path in row['files'])
            if not files or files[0].parent != target / 'docker':
                raise DeployError('部署记录主文件与当前安装不匹配：' + name)
            key = row['project'], files
            if key in records:
                previous = records[key]
                row['services'] = list(dict.fromkeys(previous['services'] + row['services']))
                row['counts'] = {**previous.get('counts', {}), **row.get('counts', {})}
            records[key] = row
    return records


def save_app_record(target, plans):
    rows = []
    for plan in plans:
        names = [service for service in plan['services'] if service in APP_SERVICES]
        if not names:
            continue
        rows.append({'project': plan['project'], 'files': [os.path.relpath(f, target) for f in plan['files']],
                     'env_files': [os.path.relpath(f, target) for f in plan['env_files']],
                     'directory': plan.get('directory', ''), 'services': names,
                     'counts': {s: _expected_replicas(plan, s) for s in names}})
    with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', dir=target, delete=False) as temp:
        json.dump({'projects': rows}, temp, ensure_ascii=False)
    Path(temp.name).replace(target / APP_RECORD)


def existing_service_stack(docker_dir, service, groups, saved, project, files):
    """优先取服务自身的容器，其次是登记的安装，再匹配其他服务所在的拓扑。"""
    names = {service, 'sdk'} if service == 'runtime-sdk' else {service}
    candidates = []
    for key in groups.keys() | saved.keys():
        owner, stack = key
        if not stack or stack[0].parent != docker_dir or (project and owner != project):
            continue
        labels = [c['Config']['Labels'] for c in groups.get(key, [])]
        live = {item['com.docker.compose.service'] for item in labels}
        recorded = set(saved.get(key, {}).get('services', []))
        compatible = any(f.name == UNIFIED_FILE or f.name in SERVICE_STACKS[service] for f in stack)
        if live & names:
            rank = 0
        elif recorded & names:
            rank = 1
        elif compatible:
            rank = 2 if service == 'python-runtime' and 'server' in live else 3
        else:
            continue
        if files and stack != files[:len(stack)]:
            if rank == 0:
                raise DeployError('指定文件与已有服务的 Compose 配置不同，请保留原文件和覆盖顺序。')
            continue
        candidates.append(((rank, -len(stack) if files else 0), key))
    if not candidates:
        return None
    best = min(rank for rank, _ in candidates)
    matches = [key for rank, key in candidates if rank == best]
    if len(matches) != 1:
        raise DeployError('有多套匹配的部署，请用 -p 和 -f 指定原项目及完整 Compose 配置。')
    return matches[0]


def installed_compose_plan(command, target, files, project, items, sdk=False, selected=None, record=None):
    # 同一项目可能有多个副本，它们的工作目录及有序的环境文件必须一致。
    contexts = {(c['Config']['Labels'].get('com.docker.compose.project.working_dir', ''),
                 c['Config']['Labels'].get('com.docker.compose.project.environment_file', '')) for c in items}
    if len(contexts) > 1:
        raise DeployError('原项目的工作目录或环境文件不一致，请先核对容器配置。')
    directory, envs = next(iter(contexts), ('', ''))
    env_files = None
    if envs and not (target / LAYOUT_FILE).is_file():
        env_files = [Path(directory or target) / p for p in envs.split(',') if p]
    if not items and record:
        directory = record.get('directory', '')
        if record.get('env_files') and not (target / LAYOUT_FILE).is_file():
            env_files = [(target / name).resolve() for name in record['env_files']]
    if directory:
        command = [*command, '--project-directory', directory]
    plan = compose_plan(command, target, files, project, items, sdk, selected, env_files=env_files)
    plan['directory'] = directory
    if record:
        for name, count in record.get('counts', {}).items():
            if name in plan['services']:
                # 停机前首次采集到的容器数可能已经不足。成功发布的计划和迁移记录则保留显式 --scale。
                if record.get('inventory'):
                    count = max(int(count), _expected_replicas(plan, name))
                plan['counts'][name] = int(count)
    return plan


def check_project_owner(plan, target, containers):
    for item in containers:
        labels = item['Config']['Labels']
        if labels.get('com.docker.compose.project') == plan['project']:
            if (labels.get('com.docker.compose.service') == 'es-authorization'
                    and labels.get(PENDING_LABEL) == pending_owner(target, plan['project'])):
                continue
            first = labels.get('com.docker.compose.project.config_files', '').split(',')[0]
            if not first or Path(first).resolve().parent != target / 'docker':
                raise DeployError('项目名已被其他安装目录使用：' + plan['project'])


def single_service_plan(command, target, service, project=None, files=(), local_stack=False, python_stack=False):
    check_install_layout(target)
    docker_dir = target / 'docker'
    if not docker_dir.is_dir():
        raise DeployError('请在已准备好 docker/ 和环境配置的天枢安装目录运行。')
    service = SERVICE_ALIASES.get(service, service)
    files = tuple((target / f).resolve() for f in files)
    if files and files[0].parent != docker_dir:
        raise DeployError('首个 -f 必须指向本安装 docker/ 中的主 Compose 文件。')
    containers = compose_containers()
    groups = container_groups(target, services=None, containers=containers)
    shared = (target / LAYOUT_FILE).is_file()
    saved = recorded_projects(target)
    key = existing_service_stack(docker_dir, service, groups, saved, project, files)
    if key:
        project, original_files = key
        files = files or original_files
    if not key and not files and (docker_dir / UNIFIED_FILE).is_file():
        files = [docker_dir / UNIFIED_FILE]
    if not key and not files and service == 'sftp':
        shared_network = docker_dir / 'docker-compose.sftp.engine-network.yml'
        if shared_network.is_file():
            env_file = (target / 'config' if shared else target) / '.env.server'
            probe = {'services': {'options': {'image': 'scratch', 'environment': {'HOST': '${ENGINE_SFTP_HOST:-}'}}}}
            local = run([*command, '-p', project or 'tianshu-options', '--env-file', str(env_file),
                         '-f', '-', 'config', '--format', 'json'], cwd=target, input_text=json.dumps(probe))
            if local_stack or json.loads(local.stdout)['services']['options']['environment']['HOST'] == 'sftp':
                files = [docker_dir / SERVICE_STACKS[service][0], shared_network]
    files = list(files or [docker_dir / SERVICE_STACKS[service][0]])
    if (service == 'python-runtime' or python_stack and service in ('server', 'web')) and not any(
            file.name in (UNIFIED_FILE, 'docker-compose.python.yml') for file in files):
        files.append(docker_dir / 'docker-compose.python.yml')
    if service == 'runtime-sdk' and any(f.name == 'docker-compose.full.yml' for f in files):
        service = 'sdk'

    items = groups.get(key, [])
    plan = installed_compose_plan(command, target, files, project, items, selected=[service], record=saved.get(key))
    check_project_owner(plan, target, containers)
    args = plan['args'] + ['up', '-d', '--no-deps', '--remove-orphans=false',
                           '--wait', '--wait-timeout', '900' if service == 'upload-clamd' else '300']
    replicas = plan['counts'].get(service)
    if replicas is not None:
        args += ['--scale', f'{service}={int(replicas)}']
    return plan, args + [service]


def authorization_release(target):
    # 可直接从已解压的新包运行 start es，为首次安装准备 ES。
    entry = Path(__file__).resolve().parent
    if entry != target and entry.parent in (target / 'releases', target / 'deploy-prod/releases'):
        return entry
    pointer = target / AUTH_RELEASE
    if not pointer.exists() and not pointer.is_symlink():
        return target
    if pointer.is_symlink() or not pointer.is_file():
        raise DeployError('ES 授权器发布目录记录无效。')
    relative = Path(pointer.read_text(encoding='utf-8').strip())
    release = target / relative
    if relative.is_absolute() or '..' in relative.parts or release.resolve() != release or release.parent not in (
            target / 'releases', target / 'deploy-prod/releases'):
        raise DeployError('ES 授权器发布目录超出安装范围。')
    return release


def check_authorization_files(release, kibana, require_ca=False):
    names = set(AUTH_FILES) | {'docker/rule-engine-elasticsearch/kibana_access.py',
                               'docker/rule-engine-elasticsearch/log_replica_policy.py'}
    if kibana:
        names.update(('docker/docker-compose.kibana.yml', 'docker/docker-compose.kibana.ca.yml',
                      'docker/rule-engine-elasticsearch/bootstrap_kibana.py'))
    # 兼容按旧清单解压的安装。未启用 CA 时可缺少覆盖文件，已存在的文件仍要校验摘要。
    for name in tuple(names):
        if name.endswith('.ca.yml') and not (require_ca and ('kibana' in name) == kibana):
            if not (release / name).exists() and not (release / name).is_symlink():
                names.remove(name)
    manifest = release / 'SHA256SUMS.txt'
    if manifest.is_file() and manifest.resolve() == manifest:
        for line in manifest.read_text(encoding='utf-8').splitlines():
            checksum, _, name = line.partition('  ')
            if name in names:
                path = release / name
                if path.resolve() != path or not path.is_file() or digest(path) != checksum.lower():
                    raise DeployError('ES 授权器文件校验失败：' + name)
                names.remove(name)
    if names:
        raise DeployError('缺少已校验的 ES 授权器。请从本版完整 ZIP 执行安装或使用其中的 install-release.sh。')


def authorization_options(args, target, kibana, environment=None):
    # 交给 Compose 解释 env 的优先级、引用与引号；探测配置不读取任何凭据。
    managed = '${ELASTICSEARCH_MANAGED_BOOTSTRAP:-auto}'
    es_url = '${RULE_SEARCH_URL:-http://elasticsearch:9200}'
    if kibana:
        managed = '${KIBANA_MANAGED_BOOTSTRAP:-' + managed + '}'
        es_url = '${KIBANA_ELASTICSEARCH_URL:-' + es_url + '}'
    probe = {'services': {'options': {'image': 'scratch', 'environment': {
        'MANAGED': managed, 'SEARCH_ENABLED': '${RULE_SEARCH_ENABLED:-false}',
        'ES_URL': es_url, 'HOST_PORT': '${ELASTICSEARCH_HOST_PORT:-9200}',
        'HAS_ADMIN': '${ELASTICSEARCH_BOOTSTRAP_PASSWORD:+true}', 'HAS_API_KEY': '${RULE_SEARCH_API_KEY:+true}',
        'HAS_WRITER': '${RULE_SEARCH_USERNAME:+true}', 'HAS_PASSWORD': '${RULE_SEARCH_PASSWORD:+true}',
        'CA_HOST_FILE': '${KIBANA_ES_CA_FILE:-}'}}}}
    rendered = run(args + ['--project-directory', str(target / 'docker'), '-f', '-', 'config', '--format', 'json'],
                   cwd=target, input_text=json.dumps(probe), env=environment)
    return json.loads(rendered.stdout)['services']['options']['environment']


def authorization_environment(config, service):
    current = config['services'][service]
    settings = _service_environment(current)
    # 凭据由子进程环境传入。原服务 YAML 覆盖过 env 的值时，以实际调用方为准。
    environment = os.environ.copy()
    # 独立任务沿用现场项目名，其他长期服务不在本次 -f 文件中。
    environment['COMPOSE_REMOVE_ORPHANS'] = 'false'
    if service == 'server':
        for key, value in settings.items():
            if (key.startswith('RULE_SEARCH_') or key in ('KIBANA_PUBLIC_URL', 'KIBANA_SETUP_USERNAME',
                                                          'KIBANA_SETUP_API_KEY')) and value is not None:
                environment[key] = str(value)
    elif service == 'elasticsearch' and settings.get('ELASTIC_PASSWORD'):
        environment['ELASTICSEARCH_BOOTSTRAP_PASSWORD'] = settings['ELASTIC_PASSWORD']
    if service == 'kibana':
        if 'ELASTICSEARCH_SERVICEACCOUNTTOKEN' in settings:
            environment['KIBANA_SERVICE_ACCOUNT_TOKEN'] = settings['ELASTICSEARCH_SERVICEACCOUNTTOKEN'] or ''
        if settings.get('TIANSHU_INDEX_PREFIX'):
            environment['RULE_SEARCH_INDEX_PREFIX'] = settings['TIANSHU_INDEX_PREFIX']
        if settings.get('ELASTICSEARCH_HOSTS'):
            raw = settings['ELASTICSEARCH_HOSTS'].strip()
            hosts = json.loads(raw) if raw.startswith('[') else [raw]
            if not isinstance(hosts, list) or len(hosts) != 1 or not isinstance(hosts[0], str):
                raise DeployError('自动引导需可确认的单一 Kibana ES 地址；请核对现场 Compose。')
            environment['KIBANA_ELASTICSEARCH_URL'] = hosts[0]
        mount = next((m for m in current.get('volumes', []) if m['target'] == '/run/tianshu-kibana'), None)
        if mount and mount['type'] == 'volume':
            environment['KIBANA_SERVICE_AUTH_VOLUME'] = config['volumes'][mount['source']]['name']
        elif not settings.get('ELASTICSEARCH_SERVICEACCOUNTTOKEN'):
            raise DeployError('现场 Kibana 缺少标准服务令牌卷。请合并本包 Kibana 定义或配置有效服务令牌。')
        ca = settings.get('ELASTICSEARCH_SSL_CERTIFICATEAUTHORITIES')
        if ca:
            mount = next((m for m in current.get('volumes', []) if m['target'] == ca and m['type'] == 'bind'), None)
            if not mount:
                raise DeployError('请核对现场 Kibana 的 ES CA 挂载路径。')
            environment['KIBANA_ES_CA_FILE'] = str(mount['source'])
    return environment


def pending_owner(target, project):
    return hashlib.sha256((str(target) + '\0' + project).encode('utf-8')).hexdigest()


def pending_name(owner):
    return 'tianshu-es-auth-' + owner[:24]


def remove_pending_authorization(target, project):
    owner = pending_owner(target, project)
    query = ['docker', 'ps', '--all', '--quiet', '--no-trunc', '--filter', 'name=^/' + pending_name(owner) + '$',
             '--filter', 'label=' + PENDING_LABEL + '=' + owner, '--filter', 'label=com.docker.compose.project=' + project,
             '--filter', 'label=com.docker.compose.service=es-authorization']
    for identifier in run(query).stdout.split():
        if not re.fullmatch(r'[0-9a-f]{64}', identifier):
            raise DeployError('无法确认待清理的 ES 后台授权任务 ID。')
        template = ('{{.Name}} {{index .Config.Labels "' + PENDING_LABEL + '"}} '
                    '{{index .Config.Labels "com.docker.compose.project"}} '
                    '{{index .Config.Labels "com.docker.compose.service"}}')
        identity = run(['docker', 'inspect', '--format', template, identifier], check=False)
        if identity.returncode:
            if run(query + ['--filter', 'id=' + identifier]).stdout.strip():
                raise DeployError('无法确认旧 ES 后台授权任务归属。')
            continue
        if identity.stdout.split() != ['/' + pending_name(owner), owner, project, 'es-authorization']:
            continue
        # 可能刚好已完成并自动移除；即使名称被重新占用，也只操作之前查到的 ID。
        removed = run(['docker', 'rm', '-f', identifier], check=False)
        if removed.returncode and run(query + ['--filter', 'id=' + identifier]).stdout.strip():
            raise DeployError('无法清理本安装的旧 ES 后台授权任务。')


def uses_external_authorization(options):
    # 此探测也服务于只替换入口脚本的旧安装，不能依赖新版发布包中的 Python 模块。
    try:
        url = options['ES_URL']
        address = urlsplit(url)
        port = address.port or (443 if address.scheme == 'https' else 80)
        valid = (address.hostname and address.scheme in ('http', 'https') and address.username is None
                 and not address.query and not address.fragment and not any(c.isspace() for c in url))
    except ValueError:
        valid = False
    if not valid:
        raise DeployError('请配置有效 ES 地址，不得包含凭据、查询串或片段。')
    local = (address.scheme == 'http' and address.path in ('', '/') and (
        (address.hostname == 'elasticsearch' and port == 9200)
        or (address.hostname in ('127.0.0.1', 'localhost', '::1') and str(port) == options['HOST_PORT'])))
    return not (local and options['HAS_ADMIN'])


def authorize_search(command, target, plan, service, release=None, dry_run=False, preflight=False):
    if service not in ('server', 'elasticsearch', 'kibana'):
        return
    config = plan['config']
    current = config['services'][service]
    settings = current.get('environment', {})
    if service == 'server' and not (dry_run or preflight):
        remove_pending_authorization(target, plan['project'])
    if service == 'server' and str(settings.get('RULE_SEARCH_ENABLED', 'false')).lower() != 'true':
        return
    kibana = service == 'kibana'
    job = 'kibana-bootstrap' if kibana else 'es-authorization'
    args = list(command) + ['--project-name', plan['project']]
    for env_file in plan['env_files']:
        args += ['--env-file', str(env_file)]
    environment = None if kibana else authorization_environment(config, service)
    options = authorization_options(args, target, kibana, environment)
    mode = options['MANAGED'].lower()
    if mode not in ('true', 'false', 'auto'):
        raise DeployError('ES 自动授权模式需为 true、false 或 auto，请核对生效的环境文件。')
    if service == 'elasticsearch' and options['SEARCH_ENABLED'].lower() != 'true':
        if not preflight:
            print('未启用 ES 日志检索，跳过引擎授权。', flush=True)
        return
    if mode == 'false':
        if kibana and not settings.get('ELASTICSEARCH_SERVICEACCOUNTTOKEN'):
            raise DeployError('Kibana 关闭自动引导时需要提供 KIBANA_SERVICE_ACCOUNT_TOKEN。')
        if not preflight:
            print('已配置关闭 ' + job + ' 自动引导。', flush=True)
        return
    if kibana:
        environment = authorization_environment(config, service)
        options['ES_URL'] = environment.get('KIBANA_ELASTICSEARCH_URL', options['ES_URL'])
    managed = mode == 'true' or not uses_external_authorization(options)
    needs_writer = not kibana or (managed and (options['SEARCH_ENABLED'].lower() == 'true'
                                              or options['HAS_WRITER'] or options['HAS_PASSWORD']))
    if needs_writer and not options['HAS_API_KEY'] and not (options['HAS_WRITER'] and options['HAS_PASSWORD']):
        missing = [name for flag, name in (('HAS_WRITER', 'RULE_SEARCH_USERNAME'),
                                           ('HAS_PASSWORD', 'RULE_SEARCH_PASSWORD')) if not options[flag]]
        env_paths = '、'.join(str(file) for file in plan['env_files'])
        raise DeployError('ES 缺少写入用户名和密码。请在生效环境 ' + env_paths + ' 补齐 ' + '、'.join(missing)
                          + '，或提供已有 RULE_SEARCH_API_KEY。')
    if not kibana and not managed:
        if not preflight:
            print('当前 ES 授权由部署方管理，已跳过写入凭据和读者角色核对。', flush=True)
        return
    release = release or authorization_release(target)
    ca_file = environment.get('KIBANA_ES_CA_FILE') or options.get('CA_HOST_FILE')
    check_authorization_files(release, kibana, require_ca=bool(ca_file))
    directory = release / 'docker'
    args += ['--project-directory', str(directory), '-f',
             str(directory / ('docker-compose.kibana.yml' if kibana else 'es-authorization.compose.yml'))]
    if ca_file:
        if not Path(ca_file).is_absolute():
            raise DeployError('KIBANA_ES_CA_FILE 需要使用宿主机绝对路径。')
        environment['KIBANA_ES_CA_FILE'] = ca_file
        args += ['-f', str(directory / ('docker-compose.kibana.ca.yml' if kibana else 'es-authorization.ca.yml'))]
    networks = current.get('networks') or config.get('networks', {})
    if len(networks) > 1 and 'rule-engine' not in networks:
        raise DeployError('无法确定现场 ES 授权器使用的网络，请核对 Compose 中的 rule-engine 网络。')
    network_key = 'rule-engine' if 'rule-engine' in networks else next(iter(networks), None)
    network = config.get('networks', {}).get(network_key)
    network_input = None
    if network:
        environment['ENGINE_NETWORK'] = network['name']
        if network_key == 'rule-engine' and not network.get('external'):
            # 首次安装时 server 项目自己的网络可能还未创建。使用该项目原有的网络定义。
            args += ['-f', '-']
            network_input = json.dumps({'networks': {'rule-engine': dict(network, external=False)}})
    args += ['run', '--rm', '--no-deps', '-T']
    if preflight:
        return
    print(' '.join(shlex.quote(s) for s in args + [job]), flush=True)
    if dry_run:
        return
    result = run(args + [job], cwd=target, check=False, env=environment, input_text=network_input)
    if result.returncode == 75 and service == 'server' and mode == 'auto':
        owner = pending_owner(target, plan['project'])
        name = pending_name(owner)
        retry = args + ['-d', '--name', name, '--label', PENDING_LABEL + '=' + owner, job,
                        'python3', '-B', '/opt/tianshu/bootstrap_es.py', '--retry-unavailable']
        try:
            run(retry, cwd=target, env=environment, input_text=network_input)
        except (DeployError, subprocess.TimeoutExpired):
            remove_pending_authorization(target, plan['project'])
            raise
        print('ES 暂不可连接，授权待处理。后台任务将在 ES 恢复后完成授权；运行期间可查看 docker logs ' + name, flush=True)
    elif result.returncode == 75 and kibana:
        raise DeployError('Kibana 无法从容器网络连接到 ES。随包部署请先运行 bash install-release.sh start es，'
                          '再启动 Kibana；复用已有 ES 时请核对 KIBANA_ELASTICSEARCH_URL 及原 Docker 网络。')
    elif result.returncode:
        codes = ('ADMIN_CREDENTIALS|WRITER_CREDENTIALS|READER_CREDENTIALS|OPERATIONS_READER_CREDENTIALS|'
                 'PERMISSION|CONFLICT|CONFIG|TLS|CA_FILE|NETWORK|RESPONSE')
        for line in result.stderr.splitlines():
            if len(line) <= 200 and re.fullmatch(r'TIANSHU_ES_AUTH_ERROR \[(' + codes + r')\] [^\x00-\x1f]+', line):
                raise DeployError(line)
        raise DeployError(f'{job} 引导失败（退出码 {result.returncode}），请检查 ES 连接、CA、管理员凭据及已有角色。')
    else:
        # 已校验脚本在标准输出中只报告运行结果；Compose 诊断与异常留在标准错误中。
        print(result.stdout.strip() or (job + ' 已正常退出。'), flush=True)


def es_directories(plan, target, dry_run):
    base = target / 'docker/rule-engine-elasticsearch'
    for mount in plan['config']['services']['elasticsearch'].get('volumes', []):
        path = Path(mount.get('source', ''))
        if mount.get('type') != 'bind' or path not in (base / 'data', base / 'logs') or path.is_dir():
            continue
        if path.resolve() != path or path.exists():
            raise DeployError('ES 数据或日志目录无效：' + str(path))
        print('准备 ES 目录：' + str(path), flush=True)
        if dry_run:
            continue
        if os.name == 'posix' and os.geteuid() not in (0, 1000):
            raise DeployError('请先为 ES 创建可写目录：sudo install -d -o 1000 -g 0 -m 0770 ' + shlex.quote(str(path)))
        path.mkdir(parents=True, exist_ok=True)
        if os.name == 'posix' and os.geteuid() == 0:
            os.chown(path, 1000, 0)
        path.chmod(0o770)


def local_host_keys(identifier):
    started = run(['docker', 'inspect', '--format', '{{.State.StartedAt}}', identifier]).stdout.strip()
    logs = run(['docker', 'logs', '--since', started, '--tail', '2000', identifier])
    return set(re.findall(r'SFTP host fingerprint (SHA256:[A-Za-z0-9+/]{43})(?=\s|$)', logs.stdout + '\n' + logs.stderr))


def validate_local_host_key(plan, target, env):
    expected = env.get('ENGINE_SFTP_HOST_FINGERPRINT', '')
    if not expected:
        raise DeployError('本机 SFTP 缺少 ENGINE_SFTP_HOST_FINGERPRINT，请先核对 SFTP 启动日志。')
    networks = _configured_network_names(plan, 'server')
    for items in container_groups(target, services={'sftp'}).values():
        for item in items:
            identifier = item['_id']
            attached = _inspect_json(identifier, '{{json .NetworkSettings.Networks}}', target) or {}
            if not any('sftp' in (attached[name].get('Aliases') or []) for name in networks.intersection(attached)):
                continue
            if not _inspect_json(identifier, '{{json .State}}', target).get('Running'):
                continue
            pins = local_host_keys(identifier)
            if pins and pins != {expected}:
                raise DeployError('应用配置的 ENGINE_SFTP_HOST_FINGERPRINT 与本安装 SFTP 当前启动日志不符，请核对指纹。')


def pin_local_sftp(command, target, plan):
    env_file = (target / 'config' if (target / LAYOUT_FILE).is_file() else target) / '.env.server'
    if env_file not in plan['env_files']:
        return
    probe = {'services': {'pin': {'image': 'scratch', 'environment': {
        'HOST': '${ENGINE_SFTP_HOST:-}', 'PIN': '${ENGINE_SFTP_HOST_FINGERPRINT:-}'}}}}
    args = [*command, '--project-name', plan['project']]
    for path in plan['env_files']:
        args += ['--env-file', str(path)]
    rendered = run(args + ['-f', '-', 'config', '--format', 'json'], cwd=target, input_text=json.dumps(probe))
    settings = json.loads(rendered.stdout)['services']['pin']['environment']
    if settings['HOST'] != 'sftp':
        return
    # Read only the latest startup of the actual local SFTP container, never trust a remote SSH handshake.
    ids = run(plan['args'] + ['ps', '-q', 'sftp'], cwd=target).stdout.split()
    if len(ids) != 1:
        raise DeployError('无法唯一确认本安装的 SFTP 容器。')
    pins = local_host_keys(ids[0])
    if settings['PIN']:
        if pins and pins != {settings['PIN']}:
            raise DeployError('本次 SFTP 启动日志与 ENGINE_SFTP_HOST_FINGERPRINT 不符，请核对主机密钥。')
        return  # after log rotation, the application still verifies the configured pin
    if len(pins) != 1:
        raise DeployError('请从该 SFTP 容器的启动日志核对 ENGINE_SFTP_HOST_FINGERPRINT。')
    pin = pins.pop()
    if env_file.resolve() != env_file:
        raise DeployError('请在生效 env 中固定本机 SFTP 主机指纹：' + pin)
    original = env_file.read_bytes()
    key = b'ENGINE_SFTP_HOST_FINGERPRINT'
    value = key + b'=' + pin.encode('ascii')
    pattern = rb'(?m)^[ \t]*(?:export[ \t]+)?' + key + rb'[ \t]*=.*?(?=\r?$)'
    matches = re.findall(pattern, original)
    if matches and (len(matches) != 1 or matches[0].split(b'=', 1)[1].strip() not in (b'', b'""', b"''")):
        raise DeployError('请在生效 env 中固定本机 SFTP 主机指纹：' + pin)
    updated = re.sub(pattern, value, original) if matches else original + b'\n' + value + b'\n'
    with tempfile.NamedTemporaryFile(dir=env_file.parent, delete=False) as temp:
        tmp = Path(temp.name)
    try:
        tmp.write_bytes(updated)
        shutil.copystat(env_file, tmp)
        if os.name == 'posix' and os.geteuid() == 0:
            stat = env_file.stat()
            os.chown(tmp, stat.st_uid, stat.st_gid)
        if env_file.read_bytes() != original:
            raise DeployError('配置在启动期间发生变化，请重试。')
        tmp.replace(env_file)
    finally:
        tmp.unlink(missing_ok=True)
    print('已将本安装 SFTP 主机指纹写入 ' + str(env_file), flush=True)


def check_kibana_ports(plan, target):
    published = [port for port in plan['config']['services']['kibana'].get('ports', []) if port.get('published')]
    if not published:
        return
    template = ('{"name":{{json .Name}},'
                '"project":{{json (index .Config.Labels "com.docker.compose.project")}},'
                '"service":{{json (index .Config.Labels "com.docker.compose.service")}},'
                '"ports":{{json .NetworkSettings.Ports}}}')
    for attempt in range(3):
        ids = run(['docker', 'ps', '-q', '--no-trunc'], cwd=target).stdout.split()
        if not ids:
            return
        details = run(['docker', 'inspect', '--format', template, *ids], cwd=target, check=False)
        if details.returncode == 0:
            break
    else:
        raise DeployError('容器列表发生变化，无法核对 Kibana 端口占用，请重试。')
    wildcard = {'', '0.0.0.0', '::'}
    for line in details.stdout.splitlines():
        owner = json.loads(line)
        if (owner['project'], owner['service']) == (plan['project'], 'kibana'):
            continue
        for container_port, bindings in (owner['ports'] or {}).items():
            for binding in bindings or []:
                host_ip = binding['HostIp']
                for port in published:
                    requested_ip = port.get('host_ip', '')
                    if (str(port['published']) != binding['HostPort']
                            or port.get('protocol', 'tcp') != container_port.partition('/')[2]
                            or (host_ip != requested_ip and host_ip not in wildcard and requested_ip not in wildcard)):
                        continue
                    hint = ('。切换时先用原 Compose 停止 Elasticvue 网页服务，再重试 start kibana。'
                            if owner['service'] == 'elasticvue'
                            else '。请核对端口用途后再释放端口或调整 Kibana 的监听配置。')
                    raise DeployError(f"Kibana 宿主机端口 {port['published']} 已由 {owner['name'].lstrip('/')} 占用" + hint)


def local_python_image(image, target, offline):
    result = run(['docker', 'image', 'inspect', '--format', '{{.Id}}', image], cwd=target, check=False)
    if result.returncode and offline:
        raise DeployError('本机缺少配置的 Python Runtime 镜像 ' + image
                          + '。请 docker load 导入本版离线镜像并核对生效 .env.server 的 PYTHON_RUNTIME_IMAGE。')
    return result.returncode == 0


def python_start_flags(plan, target, offline, dry_run):
    profile = plan['config']['services']['python-runtime']
    image = profile['image']
    policy = profile.get('pull_policy')
    offline = offline or policy == 'never'
    if not offline and policy in ('always', 'build'):
        return []
    if local_python_image(image, target, offline):
        return ['--no-build', '--pull', 'never']
    if not profile.get('build') or '@' in image:
        return []
    command = plan['args'] + ['build', 'python-runtime']
    print(' '.join(shlex.quote(s) for s in command), flush=True)
    if not dry_run:
        result = run(command, cwd=target, check=False)
        if result.returncode:
            detail = result.stdout + result.stderr
            if re.search(r'proxyconnect|failed to fetch anonymous token|registry|i/o timeout|context deadline', detail,
                         re.IGNORECASE):
                raise DeployError('Python 镜像构建无法访问镜像仓库。请核对 Docker/BuildKit 代理，'
                                  '或在联网机器构建并导入镜像后使用 --python-offline。')
            raise DeployError('Python 镜像构建失败，请用上述 Compose 构建命令检查构建日志。')
    return ['--no-build', '--pull', 'never']


def start_requested(command, target, names, project=None, files=(), dry_run=False, release=None, python_offline=False):
    services = ordered_services(names)
    if release is not None and 'sftp' in services:
        # Older sites can pin the independent SFTP executable before replacing the running server JAR.
        storage_jar = target / 'docker/rule-engine-sftp/server.jar'
        if storage_jar.resolve() != storage_jar:
            raise DeployError('请核对 SFTP 制品的实际路径。')
        if not storage_jar.exists():
            storage_jar.parent.mkdir(parents=True, exist_ok=True)
            replace_file(release / 'docker/runtime/server.jar', storage_jar)
    degraded = set()
    for name in services:
        plan, args = single_service_plan(command, target, name, project, files, local_stack='mysql' in services,
                                         python_stack='python-runtime' in services)
        if name in ('server', 'runtime-sdk') and not dry_run:
            if name == 'server':
                validate_server_settings(_service_environment(plan['config']['services']['server']))
            preflight_connections(plan, target)
        if name == 'kibana':
            check_kibana_ports(plan, target)
        if name == 'python-runtime':
            args[-1:-1] = python_start_flags(plan, target, python_offline, dry_run)
        if name == 'elasticsearch':
            if not dry_run:
                authorize_search(command, target, plan, name, release=release, preflight=True)
            es_directories(plan, target, dry_run)
        else:
            authorize_search(command, target, plan, name, release=release, dry_run=dry_run)
        print(' '.join(shlex.quote(s) for s in args), flush=True)
        if not dry_run:
            since = datetime.now(timezone.utc).isoformat()
            result = subprocess.run(args, cwd=target, timeout=1800)
            if result.returncode:
                if REPORT:
                    REPORT.failed_service(args[-1])
                report_start_failure(plan, target, args[-1], since)
                if name == 'kibana':
                    raise DeployError(f'Compose 启动 kibana 失败，退出码 {result.returncode}。'
                                      '若日志提示 Bind 或 port is already allocated，请用 ss -ltnp 核对宿主机监听端口。')
                raise DeployError(f'Compose 启动 {args[-1]} 失败，退出码 {result.returncode}。')
            degraded.update(verify_started_service(plan, target, args[-1]) or [])
            if name == 'sftp':
                pin_local_sftp(command, target, plan)
        if name == 'elasticsearch':
            authorize_search(command, target, plan, name, release=release, dry_run=dry_run)

    if degraded:
        print('已启动，组件降级或待核验：' + '、'.join(sorted(degraded)), file=sys.stderr)
        return 2


def start_service(argv):
    parser = argparse.ArgumentParser(prog='install-release.sh start', description='使用本安装的 Compose 配置启动单项服务')
    parser.add_argument('service', nargs='+', choices=sorted(SERVICE_STACKS.keys() | SERVICE_ALIASES.keys() | {'core'}))
    parser.add_argument('-p', '--project-name', help='使用原 Compose 项目名')
    parser.add_argument('-f', '--file', action='append', default=[], help='主 Compose 文件及有序覆盖文件，可重复')
    parser.add_argument('--dry-run', action='store_true', help='解析配置并打印命令')
    parser.add_argument('--python-offline', action='store_true', help='Python Runtime 只使用已导入的本地镜像')
    options = parser.parse_args(argv)
    if 'core' in options.service:
        raise DeployError('请逐项指定本机服务，外部依赖只填写连接配置。可用 services 查看清单。')
    target = Path.cwd().resolve()
    command = detect_compose()
    with ExitStack() as cleanup:
        if not options.dry_run:
            lock = target / '.deploy.lock'
            try:
                lock.mkdir()
            except FileExistsError:
                raise DeployError('安装目录已有部署操作，请等待完成。') from None
            cleanup.callback(lock.rmdir)
        return start_requested(command, target, options.service, options.project_name, options.file, options.dry_run,
                               python_offline=options.python_offline)


class NoProxyRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def verify_kibana_entry(settings, login=False):
    base = settings.get('SERVER_PUBLICBASEURL', '').rstrip('/')
    address = urlsplit(base)
    if (address.scheme not in ('http', 'https') or not address.hostname or address.username is not None
            or address.query or address.fragment or address.path != settings.get('SERVER_BASEPATH', '/es')):
        raise DeployError('请配置含正确路径的 KIBANA_PUBLIC_URL，例如 https://example.com/es。')
    jar = http.cookiejar.CookieJar()
    client = urllib.request.build_opener(NoProxyRedirect(), urllib.request.HTTPCookieProcessor(jar))

    def fetch(path, data=None, page=False):
        # Kibana 对浏览器页面返回登录跳转，对带内部 API 头的匿名请求返回 401。
        headers = {'Accept': 'text/html'} if page else {'kbn-xsrf': 'tianshu-verify', 'x-elastic-internal-origin': 'Kibana'}
        if data is not None:
            headers['Content-Type'] = 'application/json'
        request = urllib.request.Request(base + path, headers=headers,
                                         data=None if data is None else json.dumps(data).encode())
        try:
            with client.open(request, timeout=15) as response:
                if page:
                    if not response.headers.get('kbn-name') or response.headers.get_content_type() != 'text/html':
                        raise DeployError('Kibana 登录地址返回了其他页面，请检查代理上游与路径。')
                    return
                result = json.load(response)
                if isinstance(result, dict):
                    return result
        except urllib.error.HTTPError as error:
            if path == '/' and error.code in (301, 302, 303, 307, 308):
                location = urlsplit(urljoin(base + '/', error.headers.get('Location', '')))
                if (location.scheme, location.netloc, location.path) == (address.scheme, address.netloc, address.path + '/login'):
                    return
                raise DeployError('Kibana 登录跳转离开了预期域名或路径，请核对代理转发。') from None
            raise DeployError(f'Kibana 入口 {path} 返回 HTTP {error.code}，请核对代理与服务日志。') from None
        except (ValueError, OSError):
            pass
        raise DeployError('Kibana 入口请求失败，请核对域名、证书、代理上游和返回格式。')

    if fetch('/api/status').get('status', {}).get('overall', {}).get('level') != 'available':
        raise DeployError('Kibana 对外状态尚未达到 available。')
    fetch('/', page=True)
    fetch('/login', page=True)
    print('Kibana 外部状态、入口和登录页检查通过。')
    if not login:
        return
    if address.scheme != 'https' and address.hostname not in ('127.0.0.1', 'localhost', '::1'):
        raise DeployError('远程登录验收需要可信 HTTPS 入口。')
    if not sys.stdin.isatty():
        raise DeployError('请在交互终端输入专用验收账号及密码。')
    print('登录验收目标 ' + base)
    username = input('验收账号：').strip()
    password = getpass.getpass('验收密码：')
    if not username or not password:
        raise DeployError('验收账号和密码不能为空。')
    fetch('/internal/security/login', {'providerType': 'basic', 'providerName': 'basic',
          'currentURL': base + '/login', 'params': {'username': username, 'password': password}})
    if fetch('/internal/security/me').get('username') != username:
        raise DeployError('Kibana 登录会话身份核对失败。')
    object_id = settings.get('TIANSHU_INDEX_PREFIX', 'tianshu') + '-order-history'
    if fetch('/api/saved_objects/search/' + quote(object_id, safe='')).get('id') != object_id:
        raise DeployError('Kibana 订单历史保存对象核对失败。')
    print('Kibana 读者登录、会话身份和 Discover 订单历史读取通过。')


def verify_service(argv):
    parser = argparse.ArgumentParser(prog='install-release.sh verify', description='核对已部署服务的运行态配置和健康状态')
    parser.add_argument('service', nargs='*', help='省略或 all 检查本安装已部署服务，core 检查同机基础服务')
    parser.add_argument('-p', '--project-name')
    parser.add_argument('-f', '--file', action='append', default=[])
    parser.add_argument('--public', action='store_true', help='验证 Kibana 对外入口和登录页')
    parser.add_argument('--login', action='store_true', help='交互登录 Kibana 并读取订单历史保存对象')
    if REPORT or __name__ == '__main__':
        import cluster_probe
        cluster_probe.add_arguments(parser)
    options = parser.parse_args(argv)
    if REPORT and not options.node and any(getattr(options, key) is not None for key in
                                          ('concurrency', 'requests', 'max_p95_ms', 'probe_deadline')):
        raise DeployError('并发验收参数须搭配 --node 指定节点入口。')
    phase('定位已部署服务')
    target = Path.cwd().resolve()
    check_install_layout(target)
    command = detect_compose()
    names = options.service or ['all']
    if names == ['all']:
        groups = container_groups(target, services=None)
        installed = {item['Config']['Labels']['com.docker.compose.service']
                     for (project, _), items in groups.items() for item in items
                     if not options.project_name or project == options.project_name}
        for row in recorded_projects(target).values():
            if not options.project_name or row['project'] == options.project_name:
                installed.update(row['services'])
        if (target / 'docker' / UNIFIED_FILE).is_file() and (installed or not options.project_name):
            installed.update(('server', 'web'))
            if (target / '.quickstart.json').is_file():
                installed.update(CORE)
        names = [s for s in installed if s in SERVICE_STACKS or s == 'sdk']
        if not names:
            raise DeployError('本安装尚未发现已部署服务。')
    elif any(s not in SERVICE_STACKS.keys() | SERVICE_ALIASES.keys() | {'core'} for s in names):
        parser.error('未知服务；请运行 services 查看服务清单，all 单独使用')
    check_entry = options.public or options.login
    if check_entry and 'kibana' not in names:
        raise DeployError('入口验收请指定已部署的 kibana 服务。')
    failures = []
    for name in ordered_services(names):
        phase('运行态核验 ' + name)
        try:
            plan, args = single_service_plan(command, target, name, options.project_name, options.file)
            verify_started_service(plan, target, args[-1], audit=True)
            if name == 'kibana':
                if check_entry:
                    verify_kibana_entry(_service_environment(plan['config']['services'][name]), options.login)
                if not options.login:
                    print('本次未验证读者登录，交互验收可执行 bash install-release.sh verify kibana --login。')
        except (DeployError, OSError, subprocess.TimeoutExpired, ValueError) as error:
            failures.append(f'{name}: {error}')
            if REPORT:
                REPORT.failed_service(name)
    if REPORT and options.node:
        phase('跨节点 HTTP 验收')
        REPORT.cluster = cluster_probe.run(options)
        cluster_probe.print_summary(REPORT.cluster)
        if not REPORT.cluster['passed']:
            failures.append('集群节点探测未达到要求，请检查各入口与延迟阈值。')
    if failures:
        raise DeployError('运行态核验失败：\n' + '\n'.join(failures))
    print('服务运行态核验完成。', flush=True)


def discover_plans(command, target, sdk=False, client_only=False):
    check_install_layout(target)
    containers = compose_containers()
    groups = container_groups(target, containers=containers)
    # 启用可选 profile 后，未重建的 web 可能仍记录同项目的基础 Compose 文件。
    def extends_stack(files, base):
        return files != base and tuple(f for f in files if f in base or f.name not in (
            'docker-compose.python.yml', 'compose.python-external.yml', 'compose.server-compat.yml')) == base

    for project, files in sorted(list(groups), key=lambda key: -len(key[1])):
        if (project, files) in groups:
            for owner, base in list(groups):
                if project == owner and extends_stack(files, base):
                    groups[project, files].extend(groups.pop((owner, base)))
    if client_only:
        groups = {key: [c for c in items if c['Config']['Labels']['com.docker.compose.service'] in ('sdk', 'runtime-sdk')]
                  for key, items in groups.items()}
        groups = {key: items for key, items in groups.items() if items}
    saved = recorded_projects(target)
    for (project, files), record in list(saved.items()):
        selected = [s for s in record['services'] if s in APP_SERVICES and (not client_only or s in ('sdk', 'runtime-sdk'))]
        if not selected:
            continue
        extensions = [fs for p, fs in groups if project == p and extends_stack(fs, files)]
        if len(extensions) == 1:
            saved[project, extensions[0]] = record
        else:
            groups.setdefault((project, files), [])
    plans = []
    for (project, files), items in groups.items():
        record = saved.get((project, files))
        selected = None
        if record:
            names = set(record['services']) | {item['Config']['Labels']['com.docker.compose.service'] for item in items}
            if files[0].name == UNIFIED_FILE:
                names.update(('server', 'web'))
            if sdk and 'server' in names and 'sdk' not in names:
                names.add('runtime-sdk')
            selected = [s for s in APP_SERVICES if s in names and (not client_only or s in ('sdk', 'runtime-sdk'))]
        plan = installed_compose_plan(command, target, list(files), project, items, sdk, selected, record)
        if client_only:
            plan['services'] = [s for s in plan['services'] if s in ('sdk', 'runtime-sdk')]
        if record:
            missing = set(selected).intersection(record['services']) - set(plan['services'])
            if missing:
                raise DeployError('当前 Compose 缺少已登记的应用，请核对部署记录：' + '、'.join(sorted(missing)))
        plans.append(plan)
    unified = target / 'docker' / UNIFIED_FILE
    if not plans:
        if unified.is_file():
            plans.append(compose_plan(command, target, [unified], sdk=sdk,
                                      selected=['runtime-sdk'] if client_only else None))
        else:
            kind = 'client' if client_only else 'server'
            plans.append(compose_plan(command, target, [target / f'docker/docker-compose.{kind}.yml']))
    if sdk and not any(any(s in p['services'] for s in ('sdk', 'runtime-sdk')) for p in plans):
        if unified.is_file():
            raise DeployError('统一项目未选择 SDK，请先核对 docker/compose.yaml。')
        plans.append(compose_plan(command, target, [target / 'docker/docker-compose.client.yml']))
    seen = set()
    for plan in plans:
        check_project_owner(plan, target, containers)
        for service in plan['services']:
            if _expected_replicas(plan, service) < 1:
                raise DeployError(f'{service} 期望副本数必须大于零。')
            if service in seen:
                raise DeployError('同一目录发现多套应用部署，请先明确并分开安装目录。')
            seen.add(service)
    if not client_only and 'server' not in seen:
        raise DeployError('升级计划缺少 server，请核对本安装的 Compose 和应用部署记录。独立 SDK 请用 --client-only。')
    return sorted(plans, key=lambda p: 'server' not in p['services'])


def preflight_directory(parent, prefix, cleanup):
    directory = Path(tempfile.mkdtemp(prefix=prefix, dir=parent))
    cleanup.callback(shutil.rmtree, directory)
    return directory


def tree_size(path):
    if path.is_symlink():
        raise DeployError('请核对目录中的符号链接：' + str(path))
    if path.is_file():
        return path.stat().st_size
    return sum(tree_size(entry) for entry in path.iterdir())


def report_disk_usage(label, total, free):
    used = 100 * (1 - free / total)
    print(f'{label} 已用 {used:.1f}%，可用 {free / 2**30:.2f} GiB。')
    if used >= 85:
        print('空间预警：请核对 ES 实际磁盘水位和分片分配情况，并检查可归档的旧版本。', file=sys.stderr)


def check_deployment_space(copies):
    filesystems = {}
    for path, size in copies:
        while not path.exists():
            path = path.parent
        device = path.stat().st_dev
        root, total = filesystems.get(device, (path, 0))
        filesystems[device] = (root, total + size)
    for root, needed in filesystems.values():
        usage = shutil.disk_usage(root)
        print(f'制品暂存与备份预计需要 {needed / 2**20:.1f} MiB，所在路径 {root}')
        if usage.free < needed:
            raise DeployError(f'{root} 空间不足，可用 {usage.free / 2**20:.1f} MiB。请先核对 archive 预览。')
        report_disk_usage('预计复制后', usage.total, usage.free - needed)


def archive_history(argv):
    parser = argparse.ArgumentParser(prog='install-release.sh archive', description='预览旧解包目录及备份，指定输出时写入独立归档')
    parser.add_argument('--output', type=Path, help='新建 tar 文件，建议放到独立备份盘')
    options = parser.parse_args(argv)
    target = Path.cwd().resolve()
    check_install_layout(target)
    versioned = (target / LAYOUT_FILE).is_file()
    base = target / 'deploy-prod' if versioned else target
    pinned = authorization_release(target)
    candidates = []
    for directory in (base / 'releases', base / ('history' if versioned else 'backups')):
        if directory.resolve() != directory:
            raise DeployError('历史目录不能使用符号链接：' + str(directory))
        entries = [p for p in directory.glob('update-*') if p.is_dir() and not p.is_symlink()]
        # 分别保留最近的解包目录和最近一次更新的回退资料。
        entries.sort(key=lambda p: (p.stat().st_mtime_ns, p.name), reverse=True)
        candidates.extend(p for p in entries[1:] if p != pinned)
    total = 0
    for entry in candidates:
        size = tree_size(entry)
        total += size
        print(f'{entry.relative_to(target)}  {size / 2**20:.1f} MiB')
    print(f'可归档 {len(candidates)} 个目录，源文件合计 {total / 2**30:.2f} GiB。归档后保留原件。')
    if not options.output or not candidates:
        return
    destination = options.output.absolute()
    if destination.exists() or destination.is_symlink() or destination.resolve() != destination:
        raise DeployError('请指定未占用的真实归档文件路径。')
    if any(entry in destination.parents for entry in candidates):
        raise DeployError('请将归档写入待归档目录以外的位置。')
    with tempfile.NamedTemporaryFile(dir=destination.parent, prefix='.tianshu-archive-') as staging:
        with tarfile.open(fileobj=staging, mode='w') as archive:
            for entry in candidates:
                archive.add(entry, arcname=entry.relative_to(target).as_posix())
        staging.flush()
        os.fsync(staging.fileno())
        os.link(staging.name, destination)
    print('已生成 ' + str(destination) + '，SHA256 ' + digest(destination))


def artifact_sources(release, target, plans):
    sources = {}
    for plan in plans:
        mounts = []
        for service in plan['services']:
            name, mount = ARTIFACTS[service]
            volumes = plan['config']['services'][service].get('volumes', [])
            matches = [v for v in volumes if v.get('target') == mount and v.get('type') == 'bind']
            if len(matches) != 1:
                raise DeployError('应用必须使用明确的制品挂载：' + service)
            destination = Path(matches[0]['source']).absolute()
            mounts.append((name, destination))
            if (service == 'server' and (destination.parent / 'python-runtime/Dockerfile').is_file()
                    and (release / 'docker/runtime/python-runtime/Dockerfile').is_file()):
                # 保留原来已安装的本机源码。外部 Python 仅更新 server，不创建本地运行目录。
                mounts.append(('python-runtime', destination.parent / 'python-runtime'))
        for name, destination in mounts:
            if (target / LAYOUT_FILE).is_file() and destination.parent != target / 'deploy-prod/current':
                raise DeployError('应用制品必须位于 deploy-prod/current，请检查 config/ 中的 RUNTIME_DIR。')
            if destination.resolve() != destination or (name in ('dist', 'python-runtime') and destination.name != name):
                raise DeployError('请使用真实制品路径，前端目录名必须为 dist：' + str(destination))
            source = release / 'docker/runtime' / name
            if destination == source:
                if plan['counts']:
                    raise DeployError('已有部署不能直接解压覆盖运行目录，请把新包解压到独立目录。')
                continue
            sources[destination] = source
    return sources


WEB_ASSET = re.compile(r'.+-(?:[A-Za-z0-9_-]{8}|[a-f0-9]{16})\.(?:m?js|css|json|png|svg|webp|woff2?|ttf|wasm)')


def web_asset_plan(current, source):
    """只保留上一版带内容摘要的静态文件，重复部署同版不提前清掉旧页的懒加载资源。"""
    def files(dist):
        assets = dist / 'assets'
        if not assets.is_dir():
            return set()
        return {entry.name for entry in assets.iterdir() if entry.is_file() and WEB_ASSET.fullmatch(entry.name)}

    index = current.parent / '.web-retained-assets.json'
    if index.is_symlink():
        raise DeployError('前端资源保留清单不能是符号链接')
    retained = set()
    if index.is_file():
        values = json.loads(index.read_text(encoding='utf-8'))
        if not isinstance(values, list) or not all(isinstance(value, str) for value in values):
            raise DeployError('前端资源保留清单格式无效')
        retained = set(values)
    existing, incoming = files(current), files(source)
    # 从实际目录取名，清单只作筛选，不用其中的文本拼接路径。
    previous = existing - retained
    keep = existing - incoming if previous == incoming else previous - incoming
    return index, sorted(keep)


def prepare_artifacts(release, target, plans, backup, cleanup):
    sources = artifact_sources(release, target, plans)
    versioned = (target / LAYOUT_FILE).is_file()
    current = target / 'deploy-prod/current'
    copies = [(dest.parent, tree_size(source)) for dest, source in sources.items()]
    if versioned:
        copies.append((backup, tree_size(current)))
    else:
        copies.extend((backup, tree_size(dest)) for dest in sources if dest.exists())
    web = {}
    for dest, source in sources.items():
        if source.name == 'dist' and dest.exists():
            index, keep = web_asset_plan(dest, source)
            web[dest] = (index, keep)
            copies.append((dest.parent, sum((dest / 'assets' / name).stat().st_size for name in keep)))
    es_data = target / 'docker/rule-engine-elasticsearch/data'
    if es_data.is_dir():
        copies.append((es_data, 0))
    check_deployment_space(copies)
    if versioned:
        shutil.copytree(current, backup / 'previous')
    artifacts = []
    for destination, source in sources.items():
        destination.parent.mkdir(parents=True, exist_ok=True)
        stage = preflight_directory(destination.parent, '.' + source.name + '-update-', cleanup)
        artifacts.append({'destination': destination, 'stage': stage, 'installed': False})
        copy = shutil.copytree if source.is_dir() else shutil.copy2
        copy(source, stage / 'new')
        if destination.exists() and not versioned:
            copy(destination, backup / (str(len(artifacts)) + '-' + source.name))
        if destination in web:
            index, keep = web[destination]
            if keep:
                assets = stage / 'new/assets'
                assets.mkdir(exist_ok=True)
                for name in keep:
                    shutil.copy2(destination / 'assets' / name, assets / name)
            # 清单放在静态站点之外，与 dist 使用同一套替换和失败回退流程。
            if keep or index.exists():
                marker = preflight_directory(destination.parent, '.web-index-update-', cleanup)
                (marker / 'new').write_text(json.dumps(keep), encoding='utf-8')
                artifacts.append({'destination': index, 'stage': marker, 'installed': False})
    return artifacts


def stop_apps(plans, target):
    for service in reversed(SERVICE_ORDER):
        for plan in plans:
            if service in plan['services']:
                run(plan['args'] + ['stop', service], cwd=target)


def start_apps(plans, target, backup=None, python_offline=False, *, recovering=False):
    errors = []
    degraded = set()
    for service in SERVICE_ORDER:
        for plan in plans:
            if service not in plan['services']:
                continue
            # 普通更新只选择应用；一次性目录迁移按基础设施、server、web、SDK 顺序恢复。
            args = ['up', '-d', '--no-deps', '--no-build', '--force-recreate', '--remove-orphans=false',
                    '--wait', '--wait-timeout', '300']
            if service == 'python-runtime' and python_offline:
                args += ['--pull', 'never']
            if service in plan['counts']:
                args += ['--scale', service + '=' + str(plan['counts'][service])]
            since = datetime.now(timezone.utc).isoformat()
            try:
                run(plan['args'] + args + [service], cwd=target)
                degraded.update(verify_started_service(plan, target, service) or [])
            except (DeployError, OSError, ValueError, subprocess.TimeoutExpired) as error:
                if REPORT:
                    REPORT.failed_service(service)
                report_start_failure(plan, target, service, since)
                if not recovering:
                    raise
                errors.append(f'{service}: {error}')
            finally:
                if service == 'server' and backup is not None:
                    save_schema_upgrade_log(plan, target, backup, since)
    if errors:
        raise DeployError('旧部署恢复不完整，请核对以下服务：' + '；'.join(errors))
    return degraded


def report_start_failure(plan, target, service, since):
    args = plan['args'] + ['logs', '--no-color', '--since', since, '--tail', '400', service]
    print('启动失败，查看本次服务日志：' + ' '.join(map(shlex.quote, args)), file=sys.stderr)
    # Match known signatures, never echo raw exception text (connection strings may contain credentials).
    try:
        logs = run(args, cwd=target, check=False)
        signatures = {'Server key did not validate': 'SFTP 主机指纹不匹配，请核对 ENGINE_SFTP_HOST_FINGERPRINT',
                      'RedisConnectionFailureException': 'Redis 连接失败，请核对 REDIS_HOST、REDIS_PORT 和认证',
                      '默认 SFTP 启动连接失败': 'SFTP 连接失败，请核对主机指纹、服务账号和托管目录',
                      '请配置默认 SFTP': '请补齐 ENGINE_SFTP_HOST、服务账号、密码和 SHA256 主机指纹',
                      'Python Runtime 地址格式': '请核对 RULE_PYTHON_ENDPOINTS 中每个节点的主机名与端口',
                      'Global access public key must be configured': '启用全局签名时请配置 RULE_GLOBAL_ACCESS_PUBLIC_KEY',
                      'WRONGPASS': 'Redis 拒绝认证，请核对实际实例的 REDIS_PASSWORD',
                      'Communications link failure': 'MySQL 连接失败，请核对 MYSQL_HOST、MYSQL_PORT',
                      'Access denied for user': 'MySQL 拒绝认证，请核对应用账户与授权'}
        for signature, hint in signatures.items():
            if signature in logs.stdout or signature in logs.stderr:
                print(hint, file=sys.stderr)
    except (OSError, DeployError, subprocess.TimeoutExpired):
        pass  # preserve the original startup failure


def save_schema_upgrade_log(plan, target, backup, since):
    """Archive this startup's tagged messages only, also when the health check failed."""
    try:
        result = run(plan['args'] + ['logs', '--no-color', '--since', since, 'server'], cwd=target, check=False)
        lines = [line for line in (result.stdout + '\n' + result.stderr).splitlines() if re.search(
            r'(?:SchemaInitializationConfig|MysqlSchemaUpgrade|SchemaSyncService)\s+:\s+\[SchemaUpgrade\] ', line)]
        if result.returncode or not lines:
            print('本次未取得 server 结构升级日志，请核对初始化模式及容器日志。', file=sys.stderr)
            return
        log = backup / 'schema-upgrade.log'
        with log.open('a', encoding='utf-8') as out:
            out.write('\n'.join(lines) + '\n')
        print('数据库升级记录：' + str(log), flush=True)
        for line in lines:
            if any(item in line for item in ('执行 object=', '结构就绪', '升级失败', '初始化未完成')):
                print(line, flush=True)
    except (OSError, UnicodeError, subprocess.TimeoutExpired) as error:
        # 不因日志采集失败遮盖原启动错误，或回退已经健康的应用。
        print('无法归档数据库升级日志：' + type(error).__name__, file=sys.stderr)


def host_path(value):
    # Docker Desktop 的 Linux daemon 返回宿主机路径；服务器原生 Linux 无需转换。
    if os.name == 'nt':
        for prefix in ('/run/desktop/mnt/host/', '/host_mnt/'):
            if value.startswith(prefix):
                drive, rest = value[len(prefix):].split('/', 1)
                return Path(drive + ':/' + rest).resolve()
    return Path(value).resolve()


def check_live_mounts(plans):
    for plan in plans:
        for item in plan['containers']:
            service = item['Config']['Labels']['com.docker.compose.service']
            actual = json.loads(run(['docker', 'inspect', '--format', '{{json .Mounts}}', item['_id']]).stdout)
            by_target = {mount['Destination']: mount for mount in actual}
            for mount in plan['config']['services'][service].get('volumes', []):
                live = by_target.get(mount['target'])
                if not live or live['Type'] != mount['type']:
                    raise DeployError('实际容器挂载与旧 Compose 不一致，停止整理：' + service)
                if mount['type'] == 'bind' and host_path(live['Source']) != Path(mount['source']).resolve():
                    raise DeployError('实际数据目录与旧 Compose 不一致，停止整理：' + service)
                if mount['type'] == 'volume':
                    expected = plan['config']['volumes'][mount['source']]['name']
                    if live['Name'] != expected:
                        raise DeployError('实际数据卷名称与旧 Compose 不一致，停止整理：' + service)


def replace_file(source, destination):
    handle, name = tempfile.mkstemp(prefix='.' + destination.name + '-recovery-', dir=destination.parent)
    os.close(handle)
    temporary = Path(name)
    try:
        shutil.copy2(source, temporary)
        temporary.replace(destination)
    finally:
        if temporary.exists():
            temporary.unlink()


def install_release_tools(release, target, verified):
    # 独立服务使用已经完整校验的工具，应用制品仍走单独的更新与回退流程。
    if release == target or 'install-release.sh' not in verified:
        return
    for entry in ('deployment_report.py', 'cluster_probe.py', 'cluster.py', 'deploy.py', 'install-release.sh', 'compose-down.sh'):
        if entry not in verified:
            continue
        replace_file(release / entry, target / entry)
        if entry.endswith('.sh'):
            (target / entry).chmod(0o755)
    with tempfile.NamedTemporaryFile(mode='w', dir=target, delete=False, encoding='utf-8') as tmp:
        tmp.write(release.relative_to(target).as_posix() + '\n')
    Path(tmp.name).replace(target / AUTH_RELEASE)


def copy_container_file(container_id, destination):
    # 孤立 bind mount 的宿主机源路径已不存在，docker cp 可能无法重新解析挂载。
    # 从仍运行的容器直接读取；不分配 TTY、不做文本解码，确保 JAR 字节原样落盘。
    with destination.open('xb') as output:
        result = subprocess.run(['docker', 'exec', container_id, 'cat', '/app/app.jar'],
                                stdout=output, stderr=subprocess.PIPE, timeout=1800)
    if result.returncode:
        raise DeployError('无法从运行中的 SDK 取回 JAR；请保留旧容器，不要停止或删除。')


def recover_orphan_sdk(command, legacy, plans, indexes, archive):
    """恢复迁移目录后仅存于容器挂载中的 SDK，绝不以发布目录的另一版 JAR 代替。"""
    sdk_plans = [p for p in plans if any(s in ('runtime-sdk', 'sdk') for s in p['services'])]
    if len(indexes) != 1 or len(sdk_plans) != 1:
        raise DeployError('存在多套 SDK 制品，无法自动合并到同一 current；请先核对各自版本。')
    index = indexes[0]
    plan = plans[index]
    if plan['services'] != ['runtime-sdk'] or plan['files'] != [legacy / 'docker/docker-compose.client.yml']:
        raise DeployError('旧 SDK 使用非标准 Compose，不能自动修复失效挂载。')
    env_file = legacy / '.env.client'
    canonical = legacy / 'docker/runtime/runtime.jar'
    if not env_file.is_file() or env_file.resolve() != env_file or not canonical.is_file() or canonical.resolve() != canonical:
        raise DeployError('缺少真实的内层 SDK 配置/制品，不能修复失效挂载。')
    containers = plan['containers']
    if not containers:
        raise DeployError('缺少旧 SDK 容器，无法取回正在运行的 JAR。')

    def mounted_digest(item):
        result = run(['docker', 'exec', item['_id'], 'sha256sum', '/app/app.jar'])
        match = re.fullmatch(r'([0-9a-fA-F]{64})\s+\*?/app/app.jar', result.stdout.strip())
        if not match:
            raise DeployError('无法确认容器内 SDK JAR 的摘要。')
        return match[1].lower()

    digests = {mounted_digest(item) for item in containers}
    if len(digests) != 1:
        raise DeployError('SDK 各副本正在运行不同 JAR，不能自动选择版本。')
    expected = digests.pop()
    # 修复路径不能顺带改变正在运行的凭据/参数；只比较配置指定的键，不输出值。
    configured = plan['config']['services']['runtime-sdk'].get('environment', {})
    for item in containers:
        values = json.loads(run(['docker', 'inspect', '--format', '{{json .Config.Env}}', item['_id']]).stdout)
        live = dict(value.split('=', 1) for value in values or [] if '=' in value)
        changed = [key for key, value in configured.items() if value is not None
                   and live.get(key) != (str(value).lower() if isinstance(value, bool) else str(value))]
        if changed:
            raise DeployError('SDK 运行参数与内层配置不同，请先核对这些键：' + ', '.join(sorted(changed)))
    recovery = archive / 'sdk-mount-recovery'
    recovery.mkdir(mode=0o700)
    (recovery / 'env-original').mkdir(mode=0o700)
    candidate_env_root = recovery / 'env-fixed'
    candidate_env_root.mkdir(mode=0o700)
    captured = recovery / 'runtime-from-container.jar'
    copy_container_file(containers[0]['_id'], captured)
    if not captured.is_file() or captured.is_symlink() or digest(captured) != expected:
        raise DeployError('取回的 SDK JAR 摘要不一致，未停止服务或替换原文件。')
    if any(mounted_digest(item) != expected for item in containers):
        raise DeployError('取回期间 SDK JAR 已变化，未停止服务。')
    original_jar = recovery / 'runtime-before-recovery.jar'
    original_env = recovery / 'env-original/.env.client'
    shutil.copy2(canonical, original_jar)
    shutil.copy2(env_file, original_env)
    original_env.chmod(0o600)
    before_digest = digest(original_jar)
    lines = [line for line in env_file.read_text(encoding='utf-8').splitlines()
             if not re.match(r'^\s*(?:export\s+)?RUNTIME_DIR\s*=', line)]
    candidate_env = candidate_env_root / '.env.client'
    candidate_env.write_text('\n'.join(lines) + '\nRUNTIME_DIR=./runtime\n', encoding='utf-8')
    candidate_env.chmod(0o600)
    normalized = compose_plan(command, legacy, plan['files'], plan['project'], containers,
                              selected=plan['services'], env_root=candidate_env_root)
    mounts = normalized['config']['services']['runtime-sdk'].get('volumes', [])
    if not any(m.get('type') == 'bind' and m.get('target') == '/app/app.jar'
               and Path(m['source']).resolve() == canonical for m in mounts):
        raise DeployError('修正 RUNTIME_DIR 后 SDK 仍未指向内层制品，未停止服务。')
    if normalized['config']['services']['runtime-sdk'].get('environment', {}) != configured:
        raise DeployError('路径修复意外改变了 SDK 运行参数，未停止服务。')
    if digest(canonical) != before_digest or env_file.read_bytes() != original_env.read_bytes():
        raise DeployError('SDK 文件或配置在检查期间发生变化，未停止服务。')
    record = {'container_ids': [item['_id'] for item in containers],
              'running_sha256': expected, 'previous_local_sha256': before_digest,
              'runtime_dir': './runtime'}
    (recovery / 'recovery.json').write_text(json.dumps(record, indent=2) + '\n', encoding='utf-8')
    try:
        replace_file(captured, canonical)
        replace_file(candidate_env, env_file)
    except BaseException:
        replace_file(original_jar, canonical)
        replace_file(original_env, env_file)
        raise
    normalized['args'] = [str(env_file) if arg == str(candidate_env) else arg for arg in normalized['args']]
    plans[index] = normalized
    print('已取回正在运行的 SDK JAR 并修复旧挂载路径，SHA256=' + expected + '；原 JAR 和配置保留在 ' + str(recovery), flush=True)


def adopt_layout(target, command):
    """一次性整理用户已有 deploy-prod 布局，不安装新版应用或执行 SQL。"""
    legacy = target / 'deploy-prod'
    if (target / LAYOUT_FILE).exists():
        print('目录已整理，无需重复执行 --adopt-layout。')
        return
    if (legacy / '.deploy.lock').exists():
        raise DeployError('旧 deploy-prod 中存在部署锁，请先确认旧更新已经结束。')
    for destination in (target / 'docker', target / 'config', legacy / 'current', legacy / 'previous'):
        if destination.exists() or destination.is_symlink():
            raise DeployError('目标已存在，不能自动覆盖：' + str(destination))
    for source in (legacy, legacy / 'docker', legacy / 'docker/runtime'):
        if not source.is_dir() or source.resolve() != source.absolute():
            raise DeployError('旧部署目录不存在或含符号链接：' + str(source))
    if not (legacy / '.env.server').is_file():
        raise DeployError('缺少 deploy-prod 内正在使用的 .env.server；不能使用外层备份代替。')
    groups = container_groups(legacy, SERVICE_ORDER)
    if not groups:
        raise DeployError('未找到旧 deploy-prod 对应的容器，无法确认原项目名和数据卷；请先核对原部署。')
    old_plans = []
    for (project, files), items in groups.items():
        if any(file.parent != legacy / 'docker' for file in files):
            raise DeployError('存在部署目录外的 Compose override，请先单独整理：' + project)
        selected = [item['Config']['Labels']['com.docker.compose.service'] for item in items]
        old_plans.append(compose_plan(command, legacy, list(files), project, items, selected=selected))
    check_live_mounts(old_plans)
    orphan_sdk_indexes = []
    for plan_index, plan in enumerate(old_plans):
        for service in plan['services']:
            for mount in plan['config']['services'][service].get('volumes', []):
                if mount['type'] != 'bind':
                    continue
                source = Path(mount['source']).absolute()
                if legacy in source.parents:
                    if legacy / 'docker' not in source.parents or source.resolve() != source:
                        raise DeployError('旧目录存在额外挂载或符号链接，不能自动搬迁：' + service)
            if service not in ARTIFACTS:
                continue
            artifact, destination = ARTIFACTS[service]
            mounts = plan['config']['services'][service].get('volumes', [])
            expected = legacy / 'docker/runtime' / artifact
            if not any(m.get('target') == destination and m.get('type') == 'bind'
                       and Path(m['source']).resolve() == expected for m in mounts):
                orphan_source = target / 'docker/runtime/runtime.jar'
                if service == 'runtime-sdk' and not orphan_source.exists() and any(
                        m.get('target') == destination and m.get('type') == 'bind'
                        and Path(m['source']).resolve() == orphan_source for m in mounts):
                    orphan_sdk_indexes.append(plan_index)
                else:
                    actual = [m.get('source') for m in mounts if m.get('target') == destination]
                    raise DeployError('旧应用使用自定义制品路径，不能自动搬迁：' + service
                                      + '；期望 ' + str(expected) + '；实际 ' + str(actual))
    archive_root = target / 'legacy'
    archive_root.mkdir(exist_ok=True)
    archive = Path(tempfile.mkdtemp(prefix='before-layout-', dir=archive_root))
    archive.chmod(0o700)
    if orphan_sdk_indexes:
        recover_orphan_sdk(command, legacy, old_plans, orphan_sdk_indexes, archive)
    config = archive / 'config-next'
    config.mkdir(mode=0o700)
    for name in ('.env.server', '.env.client'):
        source = legacy / name
        if source.is_file():
            text = source.read_text(encoding='utf-8')
            lines = [line for line in text.splitlines() if not re.match(r'^\s*(?:export\s+)?RUNTIME_DIR\s*=', line)]
            (config / name).write_text('\n'.join(lines) + '\nRUNTIME_DIR=../deploy-prod/current\n', encoding='utf-8')
            (config / name).chmod(0o600)
    moved = []
    new_plans = []
    added_build_info = False
    started_new = False
    state_written = False

    def move(source, destination):
        source.rename(destination)
        moved.append((source, destination))

    print('一次性目录整理：停止旧应用及本机相关基础设施，保留原项目名、卷和数据。', flush=True)
    try:
        stop_apps(old_plans, legacy)
        move(legacy / 'docker', target / 'docker')
        move(target / 'docker/runtime', legacy / 'current')
        move(config, target / 'config')
        if (legacy / 'BUILD-INFO.txt').is_file() and not (legacy / 'current/BUILD-INFO.txt').exists():
            shutil.copy2(legacy / 'BUILD-INFO.txt', legacy / 'current/BUILD-INFO.txt')
            added_build_info = True
        for old in old_plans:
            files = [target / 'docker' / file.name for file in old['files']]
            new = compose_plan(command, target, files, old['project'], old['containers'],
                               selected=old['services'], env_root=target / 'config')
            # 拒绝 YAML 中仍写死旧绝对路径的挂载，避免 MySQL/Redis 创建一个空数据目录。
            for service in old['services']:
                updated = {m['target']: m for m in new['config']['services'][service].get('volumes', [])}
                for mount in old['config']['services'][service].get('volumes', []):
                    if mount['type'] != 'bind':
                        continue
                    before = Path(mount['source'])
                    expected = before
                    if legacy / 'docker/runtime' in before.parents:
                        expected = legacy / 'current' / before.relative_to(legacy / 'docker/runtime')
                    elif legacy / 'docker' in before.parents:
                        expected = target / 'docker' / before.relative_to(legacy / 'docker')
                    after = updated.get(mount['target'], {})
                    if after.get('type') != 'bind' or Path(after.get('source', '')) != expected:
                        raise DeployError('迁移后的挂载路径不匹配，请先调整写死的旧路径：' + service)
            new_plans.append(new)
        started_new = True
        start_apps(new_plans, target)
        # 旧配置、文档和源码按原样归档；外层两份 env 备份完全不动。
        for item in list(legacy.iterdir()):
            if item.name not in ('current', 'previous', 'releases', 'history', '.deploy.lock'):
                move(item, archive / item.name)
        state = {'version': 1, 'projects': [
            {'project': p['project'], 'files': [f.relative_to(target).as_posix() for f in p['files']],
             'services': p['services'], 'counts': p['counts']} for p in new_plans]}
        state_file = archive / 'layout.json'
        state_file.write_text(json.dumps(state, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
        state_file.rename(target / LAYOUT_FILE)
        state_written = True
        print('目录整理完成。生效配置位于 config/，共享服务位于 docker/，当前应用位于 deploy-prod/current/。', flush=True)
    except BaseException:
        # 只有确认新容器已停止，才能把数据目录搬回去。
        if started_new:
            stop_apps(new_plans, target)
        if state_written:
            (target / LAYOUT_FILE).unlink()
        if added_build_info:
            (legacy / 'current/BUILD-INFO.txt').unlink()
        for source, destination in reversed(moved):
            destination.rename(source)
        try:
            start_apps(old_plans, legacy, recovering=True)
        except DeployError as recovery:
            print('已恢复旧目录。' + str(recovery), file=sys.stderr)
        else:
            print('目录整理失败，已恢复旧目录与旧部署。外层 env 备份未修改。', file=sys.stderr)
        raise


def verify_python_upgrade(release, target, plan, backup, python_offline=False):
    profile = plan['config']['services']['python-runtime']
    image = profile['image']
    python_offline = python_offline or profile.get('pull_policy') == 'never'
    source = str(release / 'docker/runtime/python-runtime')
    override = {'volumes': [{'type': 'bind', 'source': source, 'target': '/opt/tianshu/runtime', 'read_only': True}]}
    if python_offline:
        local_python_image(image, target, offline=True)
    elif profile.get('build') and '@' not in image:
        stamp = hashlib.sha256((plan['project'] + digest(release / 'SHA256SUMS.txt')).encode()).hexdigest()[:24]
        override.update(image='tianshu-python-candidate:' + stamp, build={'context': source})
    overlay = backup / 'python-preflight.compose.json'
    overlay.write_text(json.dumps({'services': {'python-runtime': override}}), encoding='utf-8')
    args = plan['args'] + ['-f', str(overlay)]
    if 'image' in override:
        run(args + ['build', 'python-runtime'], cwd=target)
    # 从独立节点缓存完整恢复并验分。失败时旧容器和现场镜像标签都保留。
    offline_args = ['--pull', 'never'] if python_offline else []
    run(args + ['run', '--rm', '--no-deps', '-T'] + offline_args + ['--entrypoint', '/opt/supervisor/bin/python',
                'python-runtime', '-m', 'tianshu_runtime.readiness', 'preflight'], cwd=target)
    if 'image' in override:
        run(['docker', 'image', 'tag', override['image'], image], cwd=target)


def deploy(release, target, command, sdk=False, client_only=False, migration=None, python_offline=False):
    phase('应用连接与协议预检')
    validate_layout(release, target)
    plans = discover_plans(command, target, sdk, client_only)
    for plan in plans:
        preflight_connections(plan, target)
        if 'server' in plan['services']:
            env = plan['config']['services']['server'].get('environment', {})
            if 'RULE_ENGINE_SFTP_BIND' in env and not all(env.get(key) for key in (
                    'ENGINE_SFTP_HOST', 'ENGINE_SFTP_PASSWORD', 'ENGINE_SFTP_HOST_FINGERPRINT')):
                raise DeployError('检测到旧内置 SFTP。请先配置独立 SFTP 地址、服务密码和可信主机指纹，'
                                  '并核对原文件卷与网关转发，再更新应用。')
        preflight_protocols(plan, target, release)
        plan['require_snapshot'] = True
    phase('制品检查与备份')
    versioned = (target / LAYOUT_FILE).is_file()
    app_root = target / 'deploy-prod'
    backup_root = app_root / 'history' if versioned else target / 'backups'
    backup_root.mkdir(parents=True, exist_ok=True)
    with ExitStack() as cleanup:
        backup = preflight_directory(backup_root, 'update-', cleanup)
        backup.chmod(0o700)
        artifacts = prepare_artifacts(release, target, plans, backup, cleanup)
        for plan in plans:
            if 'python-runtime' in plan['services']:
                verify_python_upgrade(release, target, plan, backup, python_offline)
            if 'server' in plan['services'] and not client_only:
                authorize_search(command, target, plan, 'server', release=release)
        shutil.copy2(release / 'BUILD-INFO.txt', backup / 'new-BUILD-INFO.txt')
        if versioned:
            destination = app_root / 'current/BUILD-INFO.txt'
            stage = preflight_directory(destination.parent, '.build-info-update-', cleanup)
            shutil.copy2(release / 'BUILD-INFO.txt', stage / 'new')
            artifacts.append({'destination': destination, 'stage': stage, 'installed': False})
        print('[2/5] 配置与新制品检查完成；备份：' + str(backup), flush=True)
        # 从停服开始，备份和暂存的旧制品交由下方回退流程管理。
        cleanup.pop_all()
    try:
        phase('停止旧应用')
        stop_apps(plans, target)
        print('[3/5] 旧应用已停止，共享 MySQL / Redis / Kafka 保持运行。', flush=True)
        if migration:
            phase('运行指定迁移脚本')
            environment = dict(os.environ, TIANSHU_RELEASE_DIR=str(release),
                               TIANSHU_DEPLOY_DIR=str(target), TIANSHU_BACKUP_DIR=str(backup))
            run(['bash', str(migration)], cwd=target, env=environment)
        phase('替换应用制品')
        for item in artifacts:
            dest, stage = item['destination'], item['stage']
            if dest.exists():
                dest.rename(stage / 'old')
            try:
                (stage / 'new').rename(dest)
            except BaseException:
                if (stage / 'old').exists():
                    (stage / 'old').rename(dest)
                raise
            item['installed'] = True
        print('[4/5] 应用制品已替换，正在重启并等待健康检查。', flush=True)
        phase('启动与逐副本核验')
        degraded = start_apps(plans, target, backup, python_offline)
        if REPORT:
            REPORT.degraded.update(degraded)
        if versioned:
            previous = app_root / 'previous'
            if previous.exists():
                previous.rename(backup / 'older-previous')
            try:
                (backup / 'previous').rename(previous)
                if not client_only:
                    save_app_record(target, plans)
            except BaseException:
                if previous.exists():
                    previous.rename(backup / 'previous')
                if (backup / 'older-previous').exists():
                    (backup / 'older-previous').rename(previous)
                raise
        elif not client_only:
            save_app_record(target, plans)
        if degraded:
            print('[5/5] 应用已更新，部分组件降级或待核验：' + '、'.join(sorted(degraded))
                  + '。请修复后执行 bash install-release.sh verify all。', flush=True)
        else:
            print('[5/5] 部署完成，已核验应用：' + '、'.join(s for p in plans for s in p['services']), flush=True)
        return 2 if degraded else 0
    except BaseException:
        # 启动阶段可能执行数据库 DDL，不自动启动旧版或声称数据库已回退。
        try:
            stop_apps(plans, target)
        except Exception:
            print('停止应用失败，请检查容器状态后使用备份恢复。', file=sys.stderr)
            raise
        for item in reversed(artifacts):
            if item['installed']:
                item['destination'].rename(item['stage'] / 'failed')
                if (item['stage'] / 'old').exists():
                    (item['stage'] / 'old').rename(item['destination'])
        print('部署失败；原制品已保留/恢复，应用保持停止。请根据上方失败服务及日志修复后重新部署。', file=sys.stderr)
        raise
    finally:
        for item in artifacts:
            # 只清理本次创建的暂存目录；回退异常时保留 old 供人工恢复。
            if not (item['stage'] / 'old').exists() or sys.exc_info()[0] is None:
                shutil.rmtree(item['stage'])


def main():
    if sys.argv[1:2] == ['archive']:
        lock = Path.cwd() / '.deploy.lock'
        try:
            lock.mkdir()
        except FileExistsError:
            raise DeployError('安装目录已有部署操作，请等待完成。') from None
        try:
            return archive_history(sys.argv[2:])
        finally:
            lock.rmdir()
    if sys.argv[1:] == ['services']:
        return service_catalog()
    if sys.argv[1:2] == ['start']:
        return start_service(sys.argv[2:])
    if sys.argv[1:2] in (['verify'], ['status']):
        return verify_service(sys.argv[2:])
    parser = argparse.ArgumentParser(description='校验、备份、更新 JAR/dist 并重启应用；保留共享基础设施。')
    parser.add_argument('--target', type=Path, default=Path.cwd(), help='固定安装目录，默认当前目录')
    parser.add_argument('--install-app', action='store_true', help='在已配置数据库和 Redis 的新安装目录准备应用部署文件')
    parser.add_argument('--quickstart', action='store_true', help='首次同机安装 MySQL、Redis、SFTP、server 和 web')
    parser.add_argument('--web-port', type=int, help='快速安装的本机 Web 端口，默认 9090')
    parser.add_argument('--api-port', type=int, help='快速安装的本机 API 端口，默认 8080')
    parser.add_argument('--replicas', type=int, help='快速安装的 server 副本数，默认 2')
    parser.add_argument('--subnet', help='快速安装专用 Docker 私网 CIDR，默认自动分配')
    parser.add_argument('--with', dest='infrastructure', nargs='+', default=[],
                        choices=['mysql', 'redis', 'sftp', 'kafka', 'clamd', 'es', 'elasticsearch', 'kibana'],
                        help='应用更新前先启动选定的基础服务；示例：发布包.zip --with es')
    parser.add_argument('--sdk', action='store_true', help='首次同时启动 SDK；已有 SDK 自动更新')
    parser.add_argument('--python-offline', action='store_true', help='Python 升级只使用已导入的本地镜像')
    parser.add_argument('--client-only', action='store_true', help='仅部署独立 SDK 机器')
    parser.add_argument('--adopt-layout', action='store_true', help='一次性整理旧 deploy-prod：共享服务和生效配置移到外层，保留原应用版本')
    parser.add_argument('--migration-script', type=Path, help='在停应用后、替换前执行指定 Bash 迁移脚本；脚本须先完成数据库备份')
    options = parser.parse_args()
    release = Path(__file__).resolve().parent
    target = options.target.resolve()
    validate_layout(release, target)
    phase('校验发布清单与部署工具')
    verified = verify_release(release)
    if REPORT:
        REPORT.release = digest(release / 'SHA256SUMS.txt')
    if options.quickstart:
        if not options.install_app or any((options.sdk, options.infrastructure, options.client_only,
                                           options.adopt_layout, options.migration_script, options.python_offline)):
            raise DeployError('请单独使用 bash install-release.sh 发布包.zip --quickstart。')
        for name, value in (('web_port', 9090), ('api_port', 8080), ('replicas', 2)):
            if getattr(options, name) is None:
                setattr(options, name, value)
    elif any(opt is not None for opt in (options.web_port, options.api_port, options.replicas, options.subnet)):
        raise DeployError('端口、子网和副本数选项仅适用于首次 --quickstart。')
    command = detect_compose()
    print('[1/5] 发布包校验通过；使用 ' + ' '.join(command), flush=True)
    if not target.is_dir():
        raise DeployError('首次部署请先将包解压到安装目录并填写 env。')
    migration = options.migration_script.resolve() if options.migration_script else None
    if options.adopt_layout and migration:
        raise DeployError('--adopt-layout 只整理目录；数据库迁移请在后续应用更新时执行。')
    if options.install_app and (options.adopt_layout or options.client_only):
        raise DeployError('应用安装入口用于 server/web；独立 SDK 或旧目录整理请直接使用 deploy.py。')
    if options.infrastructure and not options.install_app:
        raise DeployError('--with 用于 install-release.sh 发布包.zip 的安装或更新。')
    if migration and not migration.is_file():
        raise DeployError('迁移脚本不存在：' + str(migration))
    if not options.adopt_layout and (release / 'migrations/upgrade.sh').exists() and migration is None:
        raise DeployError('本版包含迁移入口，请检查后添加 --migration-script ' + str(release / 'migrations/upgrade.sh'))
    lock = target / '.deploy.lock'
    try:
        lock.mkdir()
    except FileExistsError:
        raise DeployError('已有部署锁 .deploy.lock；请确认没有其他更新运行。')
    try:
        if options.adopt_layout:
            adopt_layout(target, command)
        else:
            if options.install_app:
                phase('准备部署配置')
                if options.quickstart:
                    prepare_quickstart(release, target, verified, options)
                    options.infrastructure = ['mysql', 'redis', 'sftp']
                else:
                    install_app_definitions(release, target, verified, options.sdk, options.infrastructure)
                install_release_tools(release, target, verified)
                if options.infrastructure:
                    phase('启动指定的基础服务')
                    start_requested(command, target, options.infrastructure, release=release,
                                    python_offline=options.python_offline)
            result = deploy(release, target, command, options.sdk, options.client_only, migration, options.python_offline)
            if options.quickstart and result in (0, 2):
                url = f'http://127.0.0.1:{options.web_port}/#/register'
                print(f'首次注册入口 {url}，请创建首个超管后再配置外部访问。')
                if REPORT:
                    REPORT.entry = url
            return result
    finally:
        lock.rmdir()


def cli():
    global REPORT
    verify = sys.argv[1:2] in (['verify'], ['status'])
    if not verify and '--install-app' not in sys.argv:
        return main()
    if '--help' in sys.argv or '-h' in sys.argv:
        return main()
    from deployment_report import DeploymentReport
    action = '运行态复检' if verify else '首次快速安装' if '--quickstart' in sys.argv else '应用部署'
    REPORT = DeploymentReport(action)
    with REPORT:
        result = main()
        REPORT.code = result or 0
        return result


if __name__ == '__main__':
    try:
        sys.exit(cli())
    except (DeployError, OSError, ValueError, subprocess.TimeoutExpired) as error:
        print('错误：' + str(error), file=sys.stderr)
        sys.exit(1)
