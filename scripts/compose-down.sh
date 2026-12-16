#!/usr/bin/env bash
# 在天枢安装目录运行；只操作归属本安装的 Compose 项目。
set -euo pipefail
exec python3 - "$@" <<'PY'
import argparse
import hashlib
import json
import os
import tempfile
from pathlib import Path
import re
import shlex
import subprocess
import sys

APP = {'server', 'web', 'sdk', 'runtime-sdk'}
BASE_FILES = {'compose.yaml', 'docker-compose.yml', 'docker-compose.full.yml', 'docker-compose.server.yml',
              'docker-compose.client.yml', 'docker-compose.mysql.yml', 'docker-compose.redis.yml',
              'docker-compose.kafka.yml', 'docker-compose.clamd.yml', 'docker-compose.elasticsearch.yml',
              'docker-compose.kibana.yml', 'docker-compose.sftp.yml', 'docker-compose.hengshu-supplier.yml',
              # 旧安装仍可按原 Compose 标签和配置关闭原服务。
              'docker-compose.elasticvue.yml', 'docker-compose.elasticvue2.yml'}


def output(args):
    return subprocess.check_output(args, text=True)


def detect_compose():
    # 独立交付的停机脚本也要在传项目参数前探测入口，与 deploy.py 的版本要求一致。
    for command in (['docker', 'compose'], ['docker-compose']):
        try:
            probe = subprocess.run([*command, 'version', '--short'], capture_output=True, text=True)
        except FileNotFoundError:
            continue
        version = re.match(r'v?(\d+)\.', probe.stdout.strip())
        if probe.returncode == 0 and version and int(version.group(1)) >= 2:
            return command
    raise ValueError('找不到可用的 Compose v2+。请检查 docker compose version 或 docker-compose version。')


def commands(root, all_services, dry_run):
    layout = (root / '.deployment-layout.json').is_file()
    if not layout and (root / 'config').is_dir():
        raise ValueError('缺少 .deployment-layout.json，请先核对生效配置目录。')
    installs = [root]
    if not layout and (root / 'deploy-prod/docker').is_dir():
        installs.append(root / 'deploy-prod')
    bases = {install / 'docker' / name: install for install in installs for name in BASE_FILES}
    if not any(file.is_file() for file in bases):
        raise ValueError('请在包含天枢 docker/ 部署定义的安装目录运行。')

    # 仅读 Compose 标签。沿用创建容器时的项目名、配置文件顺序及 override。
    for attempt in range(3):
        ids = output(['docker', 'ps', '-aq', '--no-trunc', '--filter', 'label=com.docker.compose.project']).split()
        if not ids:
            return []
        try:
            labels = output(['docker', 'inspect', '--format', '{{json .Config.Labels}}', *ids])
            break
        except subprocess.CalledProcessError:
            # 一次性授权容器可能在 ps 与 inspect 之间完成并自动移除。
            if attempt == 2:
                raise
    groups = {}
    applications = {}
    outside = set()
    owners = {}
    pending = []
    for identifier, line in zip(ids, labels.splitlines()):
        item = json.loads(line)
        prefix = 'com.docker.compose.'
        project = item[prefix + 'project']
        # The installer's detached retry uses the verified release's Compose file under releases/.
        # A different installation may use the same service name; match its installation and project too.
        if (item.get(prefix + 'oneoff', '').lower() == 'true' and item.get(prefix + 'service') == 'es-authorization'
                and any(item.get('com.hengshucredit.tianshu.es-auth-owner') ==
                        hashlib.sha256((str(install) + '\0' + project).encode()).hexdigest() for install in installs)):
            if not re.fullmatch(r'[0-9a-f]{64}', identifier):
                raise ValueError('无法确认 ES 后台授权任务的容器 ID。')
            actual = subprocess.run(['docker', 'inspect', '--format', '{{.Name}}', identifier], capture_output=True, text=True)
            owner = item['com.hengshucredit.tianshu.es-auth-owner']
            if actual.returncode == 0 and actual.stdout.strip() == '/tianshu-es-auth-' + owner[:24]:
                pending.append(['docker', 'rm', '-f', identifier])
            continue
        files = tuple(Path(s).resolve() for s in item.get(prefix + 'project.config_files', '').split(',') if s)
        if not files or files[0] not in bases:
            outside.add(project)
            continue
        if item.get(prefix + 'oneoff', '').lower() == 'true':
            continue
        service = item[prefix + 'service']
        if not all_services and service not in APP and service != 'python-runtime':
            continue
        recorded = item.get(prefix + 'project.environment_file', '')
        envs = tuple(Path(s).resolve() for s in recorded.split(',') if s)
        if not envs:
            directory = root / 'config' if layout else bases[files[0]]
            names = ['.env.client'] if files[0].name == 'docker-compose.client.yml' else ['.env.server']
            unified_sdk = (files[0].name == 'compose.yaml' and files[0].is_file()
                           and re.search(r'(?m)^[ \t]+runtime-sdk\s*:', files[0].read_text(encoding='utf-8-sig')))
            if unified_sdk or files[0].name in ('docker-compose.yml', 'docker-compose.full.yml'):
                names = ['.env.client', '.env.server']
            envs = tuple(directory / name for name in names)
        directory = item.get(prefix + 'project.working_dir') or str(files[0].parent)
        group = project, directory, files, envs
        if owners.setdefault((project, service), group) != group:
            raise ValueError(f'{project}/{service} 有多套启动配置，请先核对容器归属。')
        if (service in APP or service == 'python-runtime') and bases[files[0]] == root:
            counts = applications.setdefault(group, {})
            counts[service] = counts.get(service, 0) + 1
        if all_services or service in APP:
            groups.setdefault(group, set()).add(service)

    if not groups:
        return pending
    compose = detect_compose()
    down_help = output([*compose, 'down', '--help'])
    selective_down = re.search(r'\[SERVICES?(?:\.\.\.)?\]', down_help, re.IGNORECASE)
    result = pending
    for (project, directory, files, envs), services in sorted(groups.items(), key=lambda pair: not bool(pair[1] & APP)):
        if project in outside:
            raise ValueError(f'项目名 {project} 同时被其他部署定义使用，请先核对归属。')
        args = [*compose, '--project-name', project, '--project-directory', directory]
        for flag, paths in [('--env-file', envs), ('-f', files)]:
            for path in paths:
                if not path.is_file():
                    raise ValueError(f'缺少原部署文件：{path}')
                args.extend([flag, str(path)])
        args.extend(['--profile', '*'])
        defined = set(output([*args, 'config', '--services']).splitlines())
        if services - defined:
            raise ValueError(f'{project} 的容器和当前 Compose 服务定义不一致。')
        selected = sorted(services)
        # 统一项目中的网络和卷由应用与依赖共用，日常停应用不能拆除整个网络。
        if selective_down and (all_services or files[0].name != 'compose.yaml'):
            result.append([*args, 'down', '--remove-orphans=false', *selected])
        else:
            # 早期 v2 的 down 只能关闭整组，逐服务停止并移除，保留共享设施和网络。
            result.append([*args, 'stop', *selected])
            result.append([*args, 'rm', '--force', *selected])
    if applications and not dry_run:
        # 删除容器也会删除 Compose 标签。首次手工部署尚无更新记录，先原子保存其归属和副本数。
        record = root / '.deployment-apps.json'
        if not record.exists() and not layout:
            projects = [{'project': project, 'files': [os.path.relpath(f, root) for f in files],
                         'env_files': [os.path.relpath(f, root) for f in envs], 'directory': directory,
                         'services': sorted(counts), 'counts': counts, 'inventory': True}
                        for (project, directory, files, envs), counts in applications.items()]
            with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8', dir=root, delete=False) as file:
                json.dump({'projects': projects}, file, ensure_ascii=False)
            Path(file.name).replace(record)
    return result


def main():
    parser = argparse.ArgumentParser(prog='compose-down.sh', description='停止并移除本安装的应用容器，保留数据卷。')
    parser.add_argument('--all', action='store_true', help='同时关闭本安装 Compose 管理的基础设施及其他服务')
    parser.add_argument('--dry-run', action='store_true', help='仅显示将执行的命令')
    options = parser.parse_args()
    root = Path.cwd().resolve()
    lock = root / '.deploy.lock'
    if not options.dry_run:
        try:
            lock.mkdir()
        except FileExistsError:
            raise ValueError('安装目录已有部署锁，请先核对正在执行的操作。') from None
    try:
        planned = commands(root, options.all, options.dry_run)
        if not planned:
            print('本安装没有匹配的容器。')
        for args in planned:
            print(' '.join(shlex.quote(str(arg)) for arg in args), flush=True)
            if not options.dry_run:
                if args[:3] == ['docker', 'rm', '-f']:
                    removed = subprocess.run(args, capture_output=True)
                    if removed.returncode and output(['docker', 'ps', '-aq', '--filter', 'id=' + args[-1]]).strip():
                        raise ValueError('无法停止本安装的 ES 后台授权任务。')
                else:
                    subprocess.run(args, check=True)
    finally:
        if not options.dry_run:
            lock.rmdir()


try:
    main()
except (OSError, ValueError, subprocess.CalledProcessError) as error:
    sys.exit(str(error))
PY
