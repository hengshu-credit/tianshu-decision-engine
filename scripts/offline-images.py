#!/usr/bin/env python3
"""按 DEPLOY.html 导出的无凭据计划准备或核验镜像，独立运行，需 Python 3.10+。
containerd 镜像存储可能缺层，docker save 只导出索引和清单；导出端会自动改用
buildx 按本平台清单重建单平台镜像归档，目标端导入与校验方式不变。"""

import argparse
import gzip
import hashlib
import json
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import zipfile
import zlib
from pathlib import Path


IMAGE = re.compile(r'(?:[a-z0-9]+(?:(?:\.|-+)[a-z0-9]+)*:([1-9][0-9]{0,4})/)?'
                   r'(?:[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*/)*'
                   r'[a-z0-9]+(?:(?:[._]|__|-+)[a-z0-9]+)*:[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}')
IMAGE_ID = re.compile(r'sha256:[0-9a-f]{64}')


class OfflineError(Exception):
    pass


class IncompleteArchive(OfflineError):
    def __init__(self, tag, descriptor, platform_digest):
        super().__init__(f'{tag} 归档缺少镜像层或配置。')
        self.descriptor = descriptor
        self.platform_digest = platform_digest


def require(condition, message):
    if not condition:
        raise OfflineError(message)


def required_file(path):
    require(path.is_file() and not path.is_symlink(), f'缺少常规文件或使用了符号链接：{path}')
    return path


def stream_sha256(stream):
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b''):
        digest.update(chunk)
    return digest.hexdigest()


def sha256(path):
    with required_file(path).open('rb') as stream:
        return stream_sha256(stream)


def canonical(tag):
    # Docker Hub 的短标签、完整名称可能分别出现在 manifest.json 与 OCI index.json 中。
    name = tag.split('/', 1)[1] if tag.startswith(('docker.io/', 'index.docker.io/')) else tag
    return name.removeprefix('library/') if name.count('/') == 1 else name


def read_plan(path):
    plan = json.loads(required_file(path).read_text(encoding='utf-8-sig'))
    require(isinstance(plan, dict) and set(plan) == {'archive', 'platform', 'images', 'ports'},
            '需要只含 archive、platform、images、ports 的离线计划。')
    name = plan['archive']
    require(isinstance(name, str) and re.fullmatch(r'tianshu-deployment-[A-Za-z0-9_-]+\.zip', name),
            '计划中的发布包文件名无效。')
    require(plan['platform'] in ('linux/amd64', 'linux/arm64'), '仅支持 linux/amd64、linux/arm64 平台。')
    images, ports = plan['images'], plan['ports']
    require(isinstance(images, list) and images, '需要明确的镜像名称和版本标签。')
    for tag in images:
        match = isinstance(tag, str) and len(tag) <= 384 and IMAGE.fullmatch(tag)
        require(match and int(match.group(1) or 0) <= 65535, '需要有效的镜像名称、仓库端口和版本标签。')
    require(len(set(map(canonical, images))) == len(images), '计划中有重复的镜像标签。')
    require(isinstance(ports, list) and all(type(port) is int and 1 <= port <= 65535 for port in ports)
            and len(set(ports)) == len(ports), '端口必须是互不重复的 1 至 65535 整数。')
    package = path.parent / name
    expected = required_file(path.parent / (name + '.sha256')).read_text(encoding='utf-8').rstrip('\n')
    digest = sha256(package)
    require(expected[64:] == '  ' + name and expected[:64].lower() == digest, '发布包名称或 SHA256 不匹配。')
    with zipfile.ZipFile(package) as release:
        expanded = sum(item.file_size for item in release.infolist())
    print(f'发布包 {name} SHA256 {digest}，目标平台 {plan["platform"]}。')
    return plan, digest, expanded


def run(command, cwd=None):
    # 禁止通过 shell 拼接参数。不要在异常中回显 Docker 配置、代理和凭据。
    return subprocess.run(command, cwd=cwd, capture_output=True, encoding='utf-8', errors='replace')


def inspect(tag, platform):
    result = run(['docker', 'image', 'inspect', '--format', '{{.Id}} {{.Os}}/{{.Architecture}} {{.Size}}', tag])
    if result.returncode and 'no such image' in result.stderr.lower():
        return None
    require(result.returncode == 0, f'不能读取本地镜像 {tag}，请检查 Docker 和当前权限。')
    image_id, actual, size = result.stdout.split()
    require(actual == platform, f'{tag} 平台为 {actual}，请先准备 {platform} 镜像，已有标签不会被替换。')
    require(IMAGE_ID.fullmatch(image_id) and size.isdigit(), f'{tag} 的镜像 ID 或大小无效。')
    return image_id, int(size)


def verify_layers(archive, tag, layers, meta, details):
    rootfs = meta.get('rootfs', {})
    diff_ids = rootfs.get('diff_ids')
    require(rootfs.get('type') == 'layers' and isinstance(diff_ids, list) and len(diff_ids) == len(layers)
            and all(isinstance(value, str) and IMAGE_ID.fullmatch(value) for value in diff_ids),
            f'{tag} 镜像层与配置中的 diff_ids 不符。')
    if details is not None:
        descriptors = details.get('layers')
        require(isinstance(descriptors, list) and len(descriptors) == len(layers),
                f'{tag} OCI 和 Docker 镜像层数量不一致。')
    for index, name in enumerate(layers):
        member = archive.getmember(name)
        label = f'{tag} 第 {index + 1} 个镜像层'
        require(member.isfile() and member.size > 0, f'{label} 为空或不是常规文件。')
        expected = diff_ids[index]
        if details is not None:
            # OCI 的摘要和大小对应归档原始字节，直接流式核验，避免展开所有压缩层。
            descriptor = descriptors[index]
            expected = descriptor.get('digest')
            require(isinstance(expected, str) and IMAGE_ID.fullmatch(expected)
                    and name == 'blobs/sha256/' + expected[7:], f'{label} 与 OCI 摘要或顺序不符。')
            require(type(descriptor.get('size')) is int and descriptor['size'] == member.size,
                    f'{label} 与 OCI 声明的大小不符。')
        with archive.extractfile(member) as stream:
            if details is None and stream.peek(2).startswith(b'\x1f\x8b'):
                # 经典 Docker 归档没有 OCI 描述符，diff_id 对应未压缩的层。
                try:
                    with gzip.GzipFile(fileobj=stream) as uncompressed:
                        digest = stream_sha256(uncompressed)
                except (gzip.BadGzipFile, EOFError, zlib.error) as exc:
                    raise OfflineError(f'{label} gzip 数据无效。') from exc
            else:
                digest = stream_sha256(stream)
        require('sha256:' + digest == expected, f'{label} SHA256 不匹配。')


def archive_ids(path, tag, platform):
    # 不提取到文件系统。导入前同时检查经典 Docker 和 containerd 使用的标签及身份。
    with tarfile.open(path, mode='r:') as archive:
        names = archive.getnames()
        require(len(names) == len(set(names)) and all(not name.startswith('/') and '\\' not in name
                and not {'.', '..'}.intersection(name.split('/')) for name in names), f'{tag} 归档路径异常。')

        def read(name):
            member = archive.getmember(name)
            require(member.isfile() and member.size <= 16 * 2**20, f'{tag} 归档元数据无效。')
            return archive.extractfile(member).read()

        def read_descriptor(digest):
            require(IMAGE_ID.fullmatch(digest), f'{tag} OCI 镜像 ID 格式不符。')
            blob = read('blobs/sha256/' + digest[7:])
            require('sha256:' + hashlib.sha256(blob).hexdigest() == digest, f'{tag} OCI 镜像 ID 校验失败。')
            return json.loads(blob)

        records = json.loads(read('manifest.json'))
        require(len(records) == 1 and list(map(canonical, records[0]['RepoTags'])) == [canonical(tag)],
                f'{tag} 归档中含有其他镜像或标签，请只导出目标平台。')
        record = records[0]
        layers = record.get('Layers')
        require(isinstance(layers, list) and layers and all(isinstance(name, str) for name in layers),
                f'{tag} 镜像层清单为空或无效。')
        missing = record['Config'] not in names or not set(layers).issubset(names)
        if 'repositories' in names:
            tags = [canonical(f'{repo}:{version}') for repo, versions in json.loads(read('repositories')).items()
                    for version in versions]
            require(tags == [canonical(tag)], f'{tag} 归档的 repositories 标签不符。')
        descriptor = platform_digest = details = None
        if 'index.json' in names:
            entries = json.loads(read('index.json'))['manifests']
            require(len(entries) == 1, f'{tag} 的 OCI 归档含有多个镜像。')
            annotations = entries[0].get('annotations', {})
            require(canonical(annotations.get('io.containerd.image.name', tag)) == canonical(tag)
                    and annotations.get('org.opencontainers.image.ref.name', tag.split(':')[-1]) == tag.split(':')[-1],
                    f'{tag} 归档的 OCI 标签不符。')
            descriptor = platform_digest = entries[0]['digest']
            details = read_descriptor(descriptor)
            if 'manifests' in details:
                # 忽略其他平台和构建证明；不允许从多个候选中猜测要重建的版本。
                os_name, arch = platform.split('/')
                matches = [entry['digest'] for entry in details['manifests']
                           if entry.get('platform', {}).get('os') == os_name
                           and entry['platform'].get('architecture') == arch]
                require(len(matches) == 1, f'{tag} OCI 索引与目标平台不匹配。')
                platform_digest = matches[0]
                details = read_descriptor(platform_digest)
            elif 'platform' in entries[0]:
                target = entries[0]['platform']
                require(f'{target["os"]}/{target["architecture"]}' == platform, f'{tag} OCI 归档平台不符。')
            if missing:
                raise IncompleteArchive(tag, descriptor, platform_digest)
        require(not missing, f'{tag} 归档缺少镜像层或配置。')
        config = read(record['Config'])
        meta = json.loads(config)
        require(f'{meta["os"]}/{meta["architecture"]}' == platform, f'{tag} 归档平台不符。')
        config_id = 'sha256:' + hashlib.sha256(config).hexdigest()
        ids = {config_id}
        if descriptor:
            require(details['config']['digest'] == config_id, f'{tag} OCI 配置镜像 ID 不一致。')
            ids.update((descriptor, platform_digest))
        verify_layers(archive, tag, layers, meta, details)
        return config_id, ids, descriptor or config_id


def rebuild_platform_archive(path, tag, platform, digest):
    # 用 buildx 按本平台清单重建单平台 docker 格式归档，只依赖联网准备机的 Docker。
    reference = f'{tag.rsplit(":", 1)[0]}@{digest}'
    with tempfile.TemporaryDirectory(dir=path.parent) as context:
        Path(context, 'Dockerfile').write_text(f'FROM {reference}\n', encoding='utf-8')
        result = run(['docker', 'buildx', 'build', '--platform', platform, '--provenance=false',
                      '--output', 'type=docker,dest=image.tar', '--tag', tag,
                      '--file', 'Dockerfile', '.'], cwd=context)
        require(result.returncode == 0, f'buildx 重建 {tag} 失败，请检查磁盘、网络及仓库授权。')
        required_file(Path(context, 'image.tar')).replace(path)
    return archive_ids(path, tag, platform)


def check_space(path, size, label):
    free = shutil.disk_usage(path).free
    print(f'{label}预计需要 {size / 2**20:.1f} MiB，{path} 可用 {free / 2**20:.1f} MiB。')
    require(free >= size, f'{label}空间不足。')


def import_size(path, reported_size):
    # containerd 同时保留压缩 blob 和展开后的快照。只读层头尾，不把大层解压到内存。
    unpacked = 0
    with tarfile.open(path, mode='r:') as archive:
        for name in json.load(archive.extractfile('manifest.json'))[0]['Layers']:
            member = archive.getmember(name)
            size = member.size
            with archive.extractfile(member) as layer:
                if size >= 18 and layer.read(2) == b'\x1f\x8b':
                    layer.seek(-4, 2)
                    # gzip ISIZE 仅记录低 32 位，超大层仍须另留余量。
                    size = max(size, int.from_bytes(layer.read(4), 'little'))
            unpacked += size
    return max(reported_size, path.stat().st_size + unpacked)


def export_bundle(plan, digest, bundle):
    bundle.mkdir(parents=True, exist_ok=True)
    require(not any(bundle.iterdir()), '导出目录必须为空，请使用新目录以保留原有离线包。')
    sources = {}
    for tag in plan['images']:
        local = inspect(tag, plan['platform'])
        if not local:
            repo = tag.rsplit('/', 1)[-1].split(':')[0]
            require(not tag.startswith('tianshu-') and not repo.startswith('tianshu-')
                    and not repo.endswith('-python-runtime'),
                    f'缺少预制镜像 {tag}，请先按本次发布版本构建或导入。')
            print(f'拉取 {tag}。', flush=True)
            result = run(['docker', 'pull', '--platform', plan['platform'], tag])
            require(result.returncode == 0, f'拉取 {tag} 失败，请检查平台、网络及仓库授权。')
            local = inspect(tag, plan['platform'])
            require(local, f'拉取后仍缺少 {tag}。')
        sources[tag] = local
    check_space(bundle, sum(size for _, size in sources.values()), '镜像归档')
    manifest = {'archive': plan['archive'], 'archiveSha256': digest, 'platform': plan['platform'], 'images': []}
    with tempfile.TemporaryDirectory(dir=bundle) as work:
        for number, (tag, (image_id, size)) in enumerate(sources.items(), 1):
            path = Path(work) / f'image-{number:03d}.tar'
            print(f'导出 {tag} → {path.name}。', flush=True)
            result = run(['docker', 'image', 'save', '--output', str(path), tag])
            require(result.returncode == 0, f'导出 {tag} 失败，请检查磁盘可用空间。')
            try:
                config_id, ids, _ = archive_ids(path, tag, plan['platform'])
                require(image_id in ids, f'导出期间 {tag} 镜像 ID 发生变化。')
                entry_id = image_id
                rebuilt = False
            except IncompleteArchive as error:
                require(image_id == error.descriptor, f'导出期间 {tag} 镜像 ID 发生变化。')
                print(f'{tag} 常规导出不完整（{error}），用 buildx 按本平台清单重建。', flush=True)
                config_id, _, entry_id = rebuild_platform_archive(path, tag, plan['platform'], error.platform_digest)
                rebuilt = True
            entry = {'tag': tag, 'id': entry_id, 'configId': config_id, 'file': path.name,
                     'size': size, 'sha256': sha256(path)}
            if rebuilt:
                entry['rebuilt'] = True
                entry['sourceId'] = image_id
            manifest['images'].append(entry)
        for item in manifest['images']:
            (Path(work) / item['file']).rename(bundle / item['file'])
    (bundle / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n', encoding='utf-8')


def selected_images(plan, digest, bundle):
    manifest = json.loads(required_file(bundle / 'manifest.json').read_text(encoding='utf-8'))
    require(manifest['archive'] == plan['archive'] and manifest['archiveSha256'] == digest,
            '镜像清单与本次发布包不匹配。')
    require(manifest['platform'] == plan['platform'], '镜像清单平台不匹配。')
    entries = {item['tag']: item for item in manifest['images']}
    require(len(entries) == len(manifest['images']), '镜像清单含重复标签。')
    pending = []
    for tag in plan['images']:
        require(tag in entries, f'镜像清单缺少 {tag}。')
        item = entries[tag]
        require(re.fullmatch(r'image-[0-9]{3,}\.tar', item['file']) and type(item['size']) is int
                and item['size'] >= 0, f'{tag} 的归档路径或大小无效。')
        path = bundle / item['file']
        require(sha256(path) == item['sha256'], f'{tag} 镜像归档 SHA256 不匹配。')
        config_id, ids, _ = archive_ids(path, tag, plan['platform'])
        require(config_id == item['configId'] and item['id'] in ids, f'{tag} 镜像 ID 与归档不符。')
        local = inspect(tag, plan['platform'])
        if not local:
            pending.append((tag, path, ids, import_size(path, item['size'])))
        elif item.get('rebuilt') is True and local[0] == item.get('sourceId'):
            print(f'本机 {tag} 与重建前的源索引 ID 一致，保留原镜像 {local[0]}。')
        else:
            require(local[0] in ids, f'本机 {tag} 标签冲突，保留现场镜像，请先核对版本。')
            print(f'已核验本机镜像 {tag} {local[0]}。')
    return pending


def check_compose():
    with tempfile.TemporaryDirectory() as work:
        # 使用本地最小配置实测语义，避免读取业务目录的 .env 或启动容器。
        root = Path(work)
        (root / 'compose.yaml').write_text('include: [included.yaml]\n')
        (root / 'included.yaml').write_text('services:\n  probe:\n'
            '    extends: {file: base.yaml, service: base}\n    ports: !reset []\n')
        (root / 'base.yaml').write_text('services:\n  base:\n    image: busybox:1\n    ports: ["5432:5432"]\n')
        cmd = ['docker', 'compose']
        help_text = run(cmd + ['up', '--help'], cwd=work)
        if help_text.returncode and shutil.which('docker-compose'):
            cmd = ['docker-compose']
            help_text = run(cmd + ['up', '--help'], cwd=work)
        require(not help_text.returncode and {'--wait', '--wait-timeout', '--pull', '--no-build'}
                <= set(help_text.stdout.split()), '需要支持 --wait、--wait-timeout、--pull 和 --no-build 的 Compose。')
        probe = run(cmd + ['-p', 'tianshu-preflight', '-f', 'compose.yaml', 'config', '--format', 'json'], cwd=work)
        service = {} if probe.returncode else json.loads(probe.stdout).get('services', {}).get('probe', {})
        require(service.get('image') == 'busybox:1' and not service.get('ports'),
                'Compose 需要支持 include、extends、!reset 及 config --format json。')


def check_ports(ports):
    # 仅使用 NAT 的 Docker 端口映射不一定有监听套接字，还需核对已发布的 TCP 端口段。
    result = run(['docker', 'container', 'ls', '--format', '{{.Ports}}'])
    require(not result.returncode, '无法检查 Docker 已发布端口。')
    published = re.findall(r':(\d+)(?:-(\d+))?->\d+(?:-\d+)?/tcp', result.stdout)
    for port in ports:
        require(not any(int(low) <= port <= int(high or low) for low, high in published),
                f'主机 TCP 端口 {port} 已由 Docker 发布。')
        try:
            with socket.socket() as probe:
                if hasattr(socket, 'SO_EXCLUSIVEADDRUSE'):
                    probe.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                probe.bind(('0.0.0.0', port))
        except OSError as exc:
            raise OfflineError(f'主机 TCP 端口 {port} 已占用或无绑定权限。') from exc


def check_host(plan, upgrade):
    missing = [tool for tool in ('bash', 'python3', 'unzip', 'sha256sum', 'cmp', 'install', 'curl', 'docker')
               if not shutil.which(tool)]
    require(not missing, '主机缺少工具：' + '、'.join(missing))
    if not any(shutil.which(tool) for tool in ('vi', 'vim', 'nano')):
        print('未检测到 vi、vim、nano，请确认现场具备编辑配置文件的工具。')
    result = run(['docker', 'info', '--format', '{{json .}}'])
    require(result.returncode == 0, '无法连接 Docker，请检查服务和当前账户的权限。')
    info = json.loads(result.stdout)
    arch = {'x86_64': 'amd64', 'aarch64': 'arm64'}.get(info['Architecture'], info['Architecture'])
    platform = f'{info["OSType"]}/{arch}'
    require(platform == plan['platform'], f'Docker 主机平台 {platform} 和计划不一致。')
    print(f'Docker 主机 {platform}，总内存 {info["MemTotal"] / 2**30:.2f} GiB。')
    if Path('/proc/meminfo').is_file():
        available = re.search(r'(?m)^MemAvailable:\s*(\d+)', Path('/proc/meminfo').read_text())
        if available:
            print(f'Linux 主机可用内存 {int(available.group(1)) / 2**20:.2f} GiB，请核对所选服务内存配额。')
    check_compose()
    if upgrade:
        print('升级模式，跳过端口占用检查。')
    elif plan['ports']:
        check_ports(plan['ports'])
    return info


def check_target_space(info, destination, expanded, pending):
    check_space(destination, expanded, '完整解压发布包')
    if not pending:
        return
    required = sum(size for _, _, _, size in pending)
    docker_root = Path(info['DockerRootDir'])
    if 'Docker Desktop' in info['OperatingSystem'] or not docker_root.is_dir():
        print(f'无法直接核验 Docker 数据盘，请在虚拟机或 Docker 宿主机核对可用空间，'
              f'导入估算至少 {required / 2**20:.1f} MiB，另预留镜像展开、数据和备份空间。')
        return
    if docker_root.stat().st_dev == destination.stat().st_dev:
        required += expanded
    check_space(docker_root, required, 'Docker 镜像导入（同盘含发布包解压）')
    print('估算含归档及镜像层展开，超大层、非 gzip 压缩、独立 containerd 数据盘和业务备份需另核对余量。')


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('export', 'import', 'check'), help='联网导出、离线导入或只读核验')
    parser.add_argument('--plan', required=True, type=Path, help='与发布包、.sha256 同目录的 JSON 计划')
    parser.add_argument('--bundle', required=True, type=Path, help='存放 manifest.json 和镜像 TAR 的目录')
    parser.add_argument('--upgrade', action='store_true', help='已有安装升级，跳过主机端口占用检查')
    args = parser.parse_args(argv)
    try:
        require(sys.version_info >= (3, 10), '需要 Python 3.10 或更高版本。')
        require(not args.bundle.is_symlink(), '镜像目录不能是符号链接。')
        plan, digest, expanded = read_plan(args.plan)
        if args.action == 'export':
            export_bundle(plan, digest, args.bundle)
        else:
            info = check_host(plan, args.upgrade)
            pending = selected_images(plan, digest, args.bundle)
            check_target_space(info, args.plan.parent, expanded, pending)
            if args.action == 'check' and pending:
                raise OfflineError('本地缺少镜像，请先执行 import：' + '、'.join(row[0] for row in pending))
            for tag, path, ids, _ in pending:
                print(f'导入 {tag}。', flush=True)
                require(not inspect(tag, plan['platform']), f'导入前 {tag} 已出现，请重新核验。')
                require(run(['docker', 'image', 'load', '--input', str(path)]).returncode == 0, f'导入 {tag} 失败。')
                local = inspect(tag, plan['platform'])
                require(local and local[0] in ids, f'{tag} 导入后镜像 ID 不匹配。')
                print(f'导入完成 {tag} {local[0]}。')
        print(f'{args.action} 完成，共 {len(plan["images"])} 个镜像，manifest.json SHA256 '
              f'{sha256(args.bundle / "manifest.json")}。')
        return 0
    except (OfflineError, OSError, tarfile.TarError, zipfile.BadZipFile) as exc:
        print(f'离线镜像处理失败：{exc}', file=sys.stderr)
    except (ValueError, KeyError, IndexError, TypeError, AttributeError):
        print('离线计划、归档元数据或 Docker 返回格式无效，请检查版本和文件完整性。', file=sys.stderr)
    return 1


if __name__ == '__main__':
    sys.exit(main())
