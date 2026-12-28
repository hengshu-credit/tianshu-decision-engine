"""从同一份私有配置生成多主机 server + web 部署清单，不连接或修改目标机器。"""
import argparse
import ipaddress
import json
import os
from pathlib import Path
import re

PRIVATE = tuple(ipaddress.ip_network(cidr) for cidr in ('10.0.0.0/8', '172.16.0.0/12', '192.168.0.0/16'))


def private_ip(value):
    try:
        address = ipaddress.IPv4Address(value.strip())
    except ValueError:
        raise ValueError('节点、网关和上游代理请使用内网 IPv4 地址。') from None
    if not any(address in network for network in PRIVATE):
        raise ValueError('节点、网关和上游代理只接受 RFC 1918 内网地址。')
    return str(address)


def number(value, key, low=1, high=2147483647):
    if not re.fullmatch('[0-9]{1,10}', value) or not low <= int(value) <= high:
        raise ValueError(f'{key} 须为 {low} 到 {high} 的整数。')
    return int(value)


def read_env(path):
    # 只处理 .env.server.example 约定的单行格式，保留引号和字面量。绝不执行 shell。
    settings, raw = {}, {}
    for index, line in enumerate(path.read_text(encoding='utf-8-sig').splitlines(), 1):
        line = line.strip()
        if not line or line.startswith('#'):
            continue
        key, separator, value = line.partition('=')
        if not separator or not re.fullmatch('[A-Z][A-Z0-9_]*', key) or key in settings:
            raise ValueError(f'第 {index} 行配置名称重复或格式有误。')
        value = value.strip()
        raw[key] = value
        if len(value) >= 2 and value[0] == value[-1] == "'":
            value = value[1:-1].replace("\\'", "'")
        elif '$' in value or '#' in value or value.startswith(('"', "'")):
            raise ValueError(f'第 {index} 行请按模板使用单引号保护特殊字符，勿用变量插值。')
        settings[key] = value
    return settings, raw


def validate_shared(env):
    for key in ('MYSQL_HOST', 'REDIS_HOST', 'ENGINE_SFTP_HOST'):
        host = env.get(key, '').rstrip('.').lower()
        if (not re.fullmatch('[a-z0-9][a-z0-9.-]*', host) or host.startswith('127.')
                or host in ('0.0.0.0', 'localhost', 'host.docker.internal', 'mysql', 'redis', 'sftp')):
            raise ValueError(f'{key} 需填写所有机器都能访问的同一个外部服务地址。')
    for key in ('MYSQL_USERNAME', 'MYSQL_PASSWORD', 'REDIS_PASSWORD', 'ENGINE_SFTP_PASSWORD',
                'CORS_ALLOWED_ORIGIN_PATTERNS'):
        if not env.get(key, '').strip():
            raise ValueError(f'请设置 {key}。')
    if not re.fullmatch(r'SHA256:[A-Za-z0-9+/]{43}', env.get('ENGINE_SFTP_HOST_FINGERPRINT', '')):
        raise ValueError('请从可信服务日志核对 ENGINE_SFTP_HOST_FINGERPRINT。')
    master = env.get('RULE_AUTH_MASTER_KEY', '')
    if len(master) < 32 or len(set(master)) < 8 or master == 'tianshu-dev-auth-master-key-change-me':
        raise ValueError('请设置至少 32 位的专用 RULE_AUTH_MASTER_KEY。')
    if env.get('RULE_GLOBAL_ACCESS_ENABLED', 'true').lower() != 'false' and not env.get('RULE_GLOBAL_ACCESS_PUBLIC_KEY'):
        raise ValueError('启用全局签名时需要 RULE_GLOBAL_ACCESS_PUBLIC_KEY。')
    example = Path(__file__).resolve().with_name('.env.server.example')
    if not example.is_file():
        example = example.parent.parent / '.env.server.example'
    if example.is_file():
        defaults, _ = read_env(example)
        keys = ['MYSQL_PASSWORD', 'REDIS_PASSWORD', 'RULE_AUTH_MASTER_KEY']
        if env.get('RULE_GLOBAL_ACCESS_ENABLED', 'true').lower() != 'false':
            keys.append('RULE_GLOBAL_ACCESS_PUBLIC_KEY')
        for key in keys:
            if env.get(key) and env[key] == defaults.get(key):
                raise ValueError(f'请更换公开示例中的 {key}。')
    if '*' in [part.strip() for part in env['CORS_ALLOWED_ORIGIN_PATTERNS'].split(',')]:
        raise ValueError('请将 CORS_ALLOWED_ORIGIN_PATTERNS 限定为实际控制台来源。')
    for cidr in filter(None, env.get('RULE_AUTH_TRUSTED_PROXY_CIDRS', '').split(',')):
        try:
            network = ipaddress.IPv4Network(cidr.strip(), strict=False)
            if not any(network.subnet_of(allowed) for allowed in PRIVATE):
                raise ValueError
        except ValueError:
            raise ValueError('RULE_AUTH_TRUSTED_PROXY_CIDRS 仅可填写 web 独占的内网 IP 或网段。') from None


def budget(env, total):
    def across(key, default, low=1):
        return total * number(env.get(key, str(default)), key, low)
    return {
        'executionSlots': across('RULE_EXECUTION_PARALLELISM', 0, 0) or None,
        'executionQueue': across('RULE_EXECUTION_QUEUE_CAPACITY', 256, 0),
        'modelThreads': across('RULE_MODEL_EXECUTION_PARALLELISM', 8),
        'sourceParallelism': across('SOURCE_RESOLUTION_PARALLELISM', 4),
        'databaseQueries': across('RULE_DATABASE_MAX_CONCURRENT_QUERIES', 128),
    }


def nginx(nodes, gateway, trusted, web_port, api_port, drain=None):
    # 放在专用网关 http 上下文。各主机仍通过原 web 映射端口访问本机 server 副本。
    lines = ['map $http_upgrade $ts_edge_connection { default upgrade; "" ""; }',
             'map "$realip_remote_addr:$http_x_forwarded_proto" $ts_edge_proto {', '    default $scheme;']
    if trusted:
        lines.append(f'    "{trusted}:https" https;')
    lines.append('}')
    for name, port in [('web', web_port), ('ai', web_port), ('api', api_port)]:
        lines.extend([f'upstream ts_edge_{name} {{', f'    zone ts_edge_{name} 64k;',
                      '    hash "$cookie_SESSION:$cookie_JSESSIONID" consistent;' if name == 'ai' else '    least_conn;'])
        for node in nodes:
            options = 'down' if node == drain else 'max_fails=1 fail_timeout=10s'
            lines.append(f'    server {node}:{port} {options};')
        lines.extend(['    keepalive 32;', '}'])
    for name, port in [('web', web_port), ('api', api_port)]:
        lines.extend(['server {', f'    listen {gateway}:{port};', '    server_tokens off;', '    access_log off;'])
        if trusted:
            lines.extend([f'    set_real_ip_from {trusted};', '    real_ip_header X-Real-IP;'])
        lines.extend([
            '    client_max_body_size 1056m;', '    proxy_http_version 1.1;',
            '    proxy_next_upstream off;', '    proxy_connect_timeout 3s;',
            '    proxy_read_timeout 1800s;', '    proxy_send_timeout 1800s;',
            '    proxy_set_header Host $http_host;', '    proxy_set_header X-Real-IP $remote_addr;',
            '    proxy_set_header Forwarded "";', '    proxy_set_header X-Forwarded-For $remote_addr;',
            '    proxy_set_header X-Forwarded-Proto $ts_edge_proto;', '    proxy_set_header Upgrade $http_upgrade;',
            '    proxy_set_header Connection $ts_edge_connection;',
            '    location ^~ /actuator { return 404; }',
        ])
        if name == 'web':
            # 滚动期间首页和静态资源可能命中不同版本，仅静态读取可向其他在线节点补取。
            lines.extend(['    location ^~ /assets/ {',
                          '        limit_except GET { deny all; }',
                          '        proxy_next_upstream error timeout http_404;',
                          '        proxy_pass http://ts_edge_web;', '    }',
                          '    location ~ ^/(api/rule/ai/|dsh-native/|oauth/callback) {',
                          '        proxy_buffering off;', '        proxy_pass http://ts_edge_ai;', '    }'])
        lines.extend([f'    location / {{ proxy_pass http://ts_edge_{name}; }}', '}'])
    return '\n'.join(lines) + '\n'


def rollout(nodes, port, plan):
    controls = plan['budget']
    slots = controls['executionSlots'] or '各 JVM 按 max(4, 可用处理器数 × 4) 自动计算，请逐副本核对'
    probes = []
    for start in range(0, len(nodes), 32):
        arguments = ' '.join(f'--node http://{ip}:{port}' for ip in nodes[start:start + 32])
        probes.append(f'python3 cluster_probe.py {arguments} --requests 20 --concurrency 4 --max-p95-ms 1000 --json')
    return f"""共 {len(nodes)} 台主机，{plan['replicas']} 个 server 副本。此清单只代表计划，尚未执行验收。
首装逐台安全复制对应目录下的 .env.server、同版安装脚本、发布包与同名 .sha256，核对权限。
在每台安装目录执行 bash install-release.sh 本次发布包.zip，再执行 bash install-release.sh verify server web。
完成超级管理员初始化并逐台验收后，才将 nginx.conf 加入专用内网网关的 http 配置，检查 nginx -t 后再接入流量。
更新前先核对数据库备份、跨版本结构兼容性、剩余容量和会话影响。任一不满足则安排维护窗口。
首次使用滚动更新前，同步更新完整和摘流网关配置并检查 nginx -t。仅 /assets/ 静态读取可跨节点补取，应用更新保留上一个前端版本的带摘要资源。
按顺序一次仅处理一台。用对应的摘流配置替换网关正在使用的清单，检查并平滑重载，确认在途请求排空。
{os.linesep.join(f'{index}. {ip} 使用 drain/{ip}.conf' for index, ip in enumerate(nodes, 1))}
每台按首装相同命令更新、验收，恢复完整清单并复核流量后再继续。失败保持摘流并停止后续更新。
所有节点恢复后，在可直连各主机的受信环境运行
{os.linesep.join(probes)}
以上探测不代表业务吞吐。上线前按真实请求核对错误率、p95、积压和单机退出后的余量。
规则执行名额合计 {slots}。规则排队上限合计 {controls['executionQueue']}。
模型线程配置合计 {controls['modelThreads']}，来源解析并行度合计 {controls['sourceParallelism']}。
业务外部数据库查询并发上限合计 {controls['databaseQueries']}，另按各副本连接池上限之和预留 MySQL 和 Redis 连接及运维余量。
"""


def write_private(path, text):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w', encoding='utf-8', newline='\n') as file:
        file.write(text)


def generate(options):
    nodes = [private_ip(node) for node in options.nodes.split(',')]
    gateway = private_ip(options.gateway)
    trusted = private_ip(options.trusted_proxy) if options.trusted_proxy else None
    if len(nodes) < 2 or len(set(nodes)) != len(nodes) or gateway in nodes or trusted in [*nodes, gateway]:
        raise ValueError('至少需要两台不同的应用主机，且网关、上游代理和应用主机地址不能重复。')
    env, raw = read_env(options.env_file)
    validate_shared(env)
    web = number(env.get('FRONTEND_PORT', '9090'), 'FRONTEND_PORT', high=65535)
    api = number(env.get('SERVER_PUBLIC_PORT', '8080'), 'SERVER_PUBLIC_PORT', high=65535)
    if web == api:
        raise ValueError('控制台与 API 端口不能相同。')
    replicas = number(options.replicas or env.get('SERVER_REPLICAS', '2'), 'SERVER_REPLICAS')
    total = len(nodes) * replicas
    plan = {'nodes': nodes, 'gateway': gateway, 'webPort': web, 'apiPort': api, 'replicasPerHost': replicas,
            'replicas': total, 'budget': budget(env, total)}
    target = options.output
    target.mkdir(mode=0o700, parents=True, exist_ok=False)
    write_private(target / '.gitignore', '*\n')
    (target / 'drain').mkdir(mode=0o700)
    for key in ('MYSQL_ROOT_PASSWORD', 'ELASTICSEARCH_BOOTSTRAP_PASSWORD', 'KIBANA_SERVICE_ACCOUNT_TOKEN',
                'RULE_GLOBAL_ACCESS_PRIVATE_KEY', 'SDK_ACCESS_TOKEN'):
        raw.pop(key, None)
    for node in nodes:
        (target / node).mkdir(mode=0o700)
        settings = dict(raw, APP_BIND_ADDRESS=node, SERVER_PUBLIC_BIND_ADDRESS=node, SERVER_REPLICAS=str(replicas),
                        WEB_TRUSTED_PROXY=gateway, WEB_REAL_IP_HEADER='X-Real-IP')
        write_private(target / node / '.env.server', ''.join(f'{key}={value}\n' for key, value in settings.items()))
        write_private(target / 'drain' / (node + '.conf'), nginx(nodes, gateway, trusted, web, api, node))
    write_private(target / 'nginx.conf', nginx(nodes, gateway, trusted, web, api))
    write_private(target / 'plan.json', json.dumps(plan, indent=2) + '\n')
    write_private(target / 'rollout.txt', rollout(nodes, api, plan))
    print(f'已生成 {len(nodes)} 台主机、{total} 个 server 副本的私有清单。请从 {target / "rollout.txt"} 查看安装与验收顺序。')


def main():
    parser = argparse.ArgumentParser(prog='install-release.sh cluster', description=__doc__)
    parser.add_argument('--nodes', required=True, help='至少两个内网 IPv4，以英文逗号分开')
    parser.add_argument('--gateway', required=True, help='专用内网网关的监听和出站 IPv4')
    parser.add_argument('--trusted-proxy', help='可选，覆盖 X-Real-IP 的上游 NPM 内网 IPv4')
    parser.add_argument('--env-file', type=Path, default=Path('.env.server'), help='各主机共用的外接服务配置')
    parser.add_argument('--replicas', help='每台 server 副本数，默认沿用配置')
    parser.add_argument('--output', type=Path, default=Path('output/cluster'), help='全新的私有输出目录')
    options = parser.parse_args()
    try:
        generate(options)
    except FileExistsError:
        parser.error('输出目录已存在，请指定新目录。已有配置不会被覆盖。')
    except (OSError, UnicodeError):
        parser.error('请检查环境文件的 UTF-8 编码、读写权限及输出目录。')
    except ValueError as error:
        parser.error(str(error))


if __name__ == '__main__':
    main()
