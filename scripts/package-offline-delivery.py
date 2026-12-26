#!/usr/bin/env python3
"""在准备机将同版发布件封装为可单独传递、逐文件核验的 ZIP。"""
import argparse
import hashlib
import json
import re
import tempfile
import zipfile
from pathlib import Path


def digest(stream):
    value = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b''):
        value.update(chunk)
    return value.hexdigest()


def package(plan_path, bundle):
    root = plan_path.parent
    plan = json.loads(plan_path.read_bytes())
    archive, platform = plan['archive'], plan['platform']
    match = re.fullmatch(r'tianshu-deployment-([A-Za-z0-9_-]+)\.zip', archive)
    if not match or platform not in ('linux/amd64', 'linux/arm64'):
        raise ValueError('发布包名称或平台无效')
    base = archive[:-4]
    if bundle != root / (base + '-images') or plan_path.name != base + '-all.json':
        raise ValueError('请提供同版全量镜像计划与镜像目录')
    manifest = json.loads((bundle / 'manifest.json').read_bytes())
    if (manifest['archive'] != archive or manifest['platform'] != platform
            or [item['tag'] for item in manifest['images']] != plan['images'] or not plan['images']):
        raise ValueError('镜像目录与发布计划不一致')
    target = root / f'tianshu-offline-{platform.replace("/", "-")}-{match[1]}.zip'
    checksum = target.with_suffix('.zip.sha256')
    if target.exists() or checksum.exists():
        raise FileExistsError('同版运输包已存在，拒绝覆盖')
    # 不扫描 output 目录。只允许本次计划列出的交付物，不复制现场配置或其他版本。
    entries = [archive, archive + '.sha256', plan_path.name, 'DEPLOY.html', 'offline-images.py',
               bundle.name + '/manifest.json']
    expected = {archive: manifest['archiveSha256']}
    for index, item in enumerate(manifest['images'], 1):
        if item['file'] != f'image-{index:03d}.tar':
            raise ValueError('镜像文件名与清单顺序不符')
        name = bundle.name + '/' + item['file']
        expected[name] = item['sha256']
        entries.append(name)
    if (root / (archive + '.sha256')).read_text('ascii').strip() != expected[archive] + '  ' + archive:
        raise ValueError('发布包摘要文件与镜像目录不一致')
    with zipfile.ZipFile(root / archive) as release:
        for name in ('DEPLOY.html', 'offline-images.py'):
            expected[name] = hashlib.sha256(release.read(name)).hexdigest()
        if {'.env.server', '.env.client'}.intersection(release.namelist()):
            raise ValueError('断网运输包不允许携带现场环境文件')

    readme = f"""天枢断网交付 · {platform} · {match[1]}

先核对独立交接的外层 SHA256。将本文件所在的运输包解压到空目录，进入该目录。
先运行 sha256sum -c DELIVERY-SHA256.txt，再打开 DEPLOY.html 选择完全断网。
安装脚本只接受内层 {archive}，请保留原文件名和配套镜像目录。
目标机须预装 Linux Docker、现代 docker compose、Python 3.10+、Bash、unzip、sha256sum、cmp、install、vi 和 curl。

没有已有依赖时，点击“必需服务设为本机”。配置完成后在“部署步骤”下载 offline-plan.json，
放到内层 ZIP 旁。-all.json 用于全量导出，不能代替按目标机端口生成的计划。
按页面执行镜像导入和检查。只在受控环境下载和保管实际环境文件，首次启动 SFTP 后核对指纹。
衡枢真信演示仅用于隔离库。请核对病毒库日期并定期离线更新。内网模型服务、GPU 驱动、
自定义 Wheel 与私有证书按需另备。升级前备份配置、密钥和全部业务数据。
详细说明见内层 ZIP 的 docs/offline-deployment.md。
"""
    with tempfile.TemporaryDirectory(dir=root) as tmp:
        staging = Path(tmp) / target.name
        with zipfile.ZipFile(staging, 'x', compression=zipfile.ZIP_STORED) as output:
            output.writestr('READ-FIRST.txt', readme)
            for name in entries:
                source = root / name
                if not source.is_file() or source.is_symlink():
                    raise ValueError('交付文件无效 ' + name)
                output.write(source, name)
        sums = []
        with zipfile.ZipFile(staging) as check:
            for name in ['READ-FIRST.txt', *entries]:
                with check.open(name) as stream:
                    value = digest(stream)
                if name in expected and expected[name] != value:
                    raise ValueError('交付文件摘要不符 ' + name)
                sums.append(f'{value}  {name}\n')
        with zipfile.ZipFile(staging, 'a') as output:
            output.writestr('DELIVERY-SHA256.txt', ''.join(sums))
        with staging.open('rb') as stream:
            value = digest(stream)
        staging.rename(target)
        with checksum.open('x', encoding='ascii', newline='\n') as stream:
            stream.write(f'{value}  {target.name}\n')
    print(f'完整断网运输包 {target.resolve()}\nSHA256 {value}')
    return target


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plan', required=True, type=Path)
    parser.add_argument('--bundle', required=True, type=Path)
    options = parser.parse_args()
    package(options.plan, options.bundle)
