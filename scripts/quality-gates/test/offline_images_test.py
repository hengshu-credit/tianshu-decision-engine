import gzip
import hashlib
import importlib.util
import io
import json
import os
import shutil
import socket
import subprocess
import tarfile
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

spec = importlib.util.spec_from_file_location('offline', Path(__file__).resolve().parents[2] / 'offline-images.py')
offline = importlib.util.module_from_spec(spec)
spec.loader.exec_module(offline)

JAVA = 'eclipse-temurin:17-jre-jammy'
DEMO = 'tianshu-credit-example:20261225T000000Z'
PLATFORM = 'linux/amd64'
LAYERS = (b'base layer', b'application layer')


def sha(data):
    return hashlib.sha256(data).hexdigest()


def config(tag, arch='amd64', layers=LAYERS):
    return json.dumps({'os': 'linux', 'architecture': arch, 'comment': tag, 'rootfs': {
        'type': 'layers', 'diff_ids': ['sha256:' + sha(layer) for layer in layers]}}).encode()


def image_id(tag):
    return 'sha256:' + sha(config(tag))


def save_tar(path, files):
    with tarfile.open(path, 'w') as archive:
        for name, data in files.items():
            item = tarfile.TarInfo(name)
            item.size = len(data)
            archive.addfile(item, io.BytesIO(data))


def oci_descriptor(tag):
    return {'config': {'digest': image_id(tag)},
            'layers': [{'digest': 'sha256:' + sha(layer), 'size': len(layer)} for layer in LAYERS]}


def add_oci_index(files, tag, details, buildx=False):
    descriptor = json.dumps(details).encode()
    files['blobs/sha256/' + sha(descriptor)] = descriptor
    annotations = {'io.containerd.image.name': 'docker.io/library/' + tag}
    if buildx:
        annotations = {'io.containerd.image.name': tag, 'org.opencontainers.image.ref.name': tag.split(':')[-1]}
    files['index.json'] = json.dumps({'manifests': [{'digest': 'sha256:' + sha(descriptor),
        'annotations': annotations}]}).encode()


def image_files(tag, arch='amd64', extra_tag=None, oci=False, oci_tag=None, layer=None, buildx=False):
    oci = oci or oci_tag or buildx
    content = config(tag, arch, LAYERS if layer is None else [layer])
    config_path = 'blobs/sha256/' + sha(content) if oci else 'config.json'
    files = {config_path: content}
    manifest = {'Config': config_path, 'RepoTags': [tag], 'Layers': []}
    for number, data in enumerate(LAYERS if layer is None else [gzip.compress(layer)]):
        name = 'blobs/sha256/' + sha(data) if oci else f'{number}/layer.tar'
        files[name] = data
        manifest['Layers'].append(name)
    if extra_tag:
        manifest['RepoTags'].append(extra_tag)
    files['manifest.json'] = json.dumps([manifest]).encode()
    if oci:
        add_oci_index(files, tag, oci_descriptor(oci_tag or tag), buildx)
    return files


def write_tar(path, tag, **options):
    save_tar(path, image_files(tag, **options))


def buildx_id(tag):
    descriptor = json.dumps(oci_descriptor(tag)).encode()
    return 'sha256:' + sha(descriptor)


def broken_descriptors(tag, arch='amd64'):
    manifest = json.dumps({'config': {'digest': image_id(tag)}, 'layers': [{'digest': 'sha256:' + 'e' * 64}]}).encode()
    index = json.dumps({'manifests': [{'digest': 'sha256:' + sha(manifest),
        'platform': {'os': 'linux', 'architecture': arch}}]}).encode()
    return manifest, index


def write_broken_tar(path, tag, arch='amd64', corrupt=False, missing_config_only=False):
    # 模拟 containerd 镜像存储下 docker save 只导出索引与清单、缺少层内容的残缺归档。
    files = {'manifest.json': json.dumps([{'Config': 'blobs/sha256/' + image_id(tag)[7:],
        'RepoTags': [tag], 'Layers': ['blobs/sha256/' + 'e' * 64]}]).encode()}
    if missing_config_only:
        files['blobs/sha256/' + 'e' * 64] = b'layer'
    platform_manifest, index = broken_descriptors(tag, arch)
    files['blobs/sha256/' + sha(platform_manifest)] = platform_manifest
    files['index.json'] = json.dumps({'manifests': [{'digest': 'sha256:' + sha(index)}]}).encode()
    files['blobs/sha256/' + sha(index)] = index + (b' ' if corrupt else b'')
    with tarfile.open(path, 'w') as archive:
        for name, data in files.items():
            item = tarfile.TarInfo(name)
            item.size = len(data)
            archive.addfile(item, io.BytesIO(data))


class OfflineImagesTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(prefix='offline test ')
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.bundle = self.root / 'bundle'
        self.manifest = self.bundle / 'manifest.json'
        self.plan = {'archive': 'tianshu-deployment-test.zip', 'platform': PLATFORM,
                     'images': [JAVA, DEMO], 'ports': []}
        self.archive = self.root / self.plan['archive']
        self.checksum = self.root / (self.archive.name + '.sha256')
        self.release(b'app')
        self.images = {DEMO: image_id(DEMO)}
        self.operations = []
        self.info = {'OSType': 'linux', 'Architecture': 'x86_64', 'MemTotal': 4 * 2**30,
                     'DockerRootDir': str(self.root), 'OperatingSystem': 'Linux'}
        self.help = '--wait --wait-timeout --pull --no-build'
        self.published = ''
        self.probe = {'services': {'probe': {'image': 'busybox:1'}}}
        self.oci = False
        self.broken = {}
        self.load_id = image_id
        self.start_patch(subprocess, 'run', side_effect=self.docker)
        self.which = self.start_patch(shutil, 'which', side_effect=lambda name: name)

    def start_patch(self, obj, name, **kwargs):
        mock = patch.object(obj, name, **kwargs)
        self.addCleanup(mock.stop)
        return mock.start()

    def release(self, data):
        with ZipFile(self.archive, 'w') as package:
            package.writestr('server.jar', data)
        self.checksum.write_text(sha(self.archive.read_bytes()) + '  ' + self.archive.name + '\n')

    def docker(self, command, **kwargs):
        self.assertFalse(kwargs.get('shell'))
        self.assertEqual(command[0], 'docker')
        args = command[1:]
        output = ''
        if args[0] == 'info':
            output = json.dumps(self.info)
        elif args[:2] == ['container', 'ls']:
            output = self.published
        elif args[:2] == ['image', 'inspect']:
            tag = args[-1]
            if tag not in self.images:
                return subprocess.CompletedProcess(command, 1, '', 'Error: No such image: ' + tag)
            output = f'{self.images[tag]} {PLATFORM} 1024'
        elif args[0] == 'pull':
            self.operations.append(('pull', args[-1]))
            self.assertEqual(args[1:3], ['--platform', PLATFORM])
            self.images[args[-1]] = image_id(args[-1])
        elif args[:2] == ['image', 'save']:
            self.operations.append(('save', args[-1]))
            if args[-1] in self.broken:
                write_broken_tar(args[args.index('--output') + 1], args[-1], **self.broken[args[-1]])
            else:
                write_tar(args[args.index('--output') + 1], args[-1], oci=self.oci)
        elif args[0] == 'buildx':
            tag = args[args.index('--tag') + 1]
            self.operations.append(('buildx', tag))
            self.assertEqual(args[args.index('--platform') + 1], PLATFORM)
            dockerfile = Path(kwargs['cwd'], 'Dockerfile').read_text(encoding='utf-8')
            expected = 'sha256:' + sha(broken_descriptors(tag)[0])
            self.assertEqual(dockerfile, f'FROM {tag.rsplit(":", 1)[0]}@{expected}\n')
            destination = args[args.index('--output') + 1].split('dest=')[1]
            write_tar(Path(kwargs['cwd']) / destination, tag, buildx=True)
        elif args[:2] == ['image', 'load']:
            with tarfile.open(args[args.index('--input') + 1]) as archive:
                tag = json.load(archive.extractfile('manifest.json'))[0]['RepoTags'][0]
            self.operations.append(('load', tag))
            self.images[tag] = self.load_id(tag)
        elif args[0] == 'compose' and '--help' in args:
            output = self.help
        elif args[0] == 'compose' and 'config' in args:
            output = json.dumps(self.probe)
        else:
            self.fail(f'非预期命令 {command}')
        return subprocess.CompletedProcess(command, 0, output, '')

    def run_tool(self, action, *options, error=None):
        plan = self.root / 'offline-plan.json'
        plan.write_text(json.dumps(self.plan), encoding='utf-8')
        out = io.StringIO()
        with redirect_stdout(out), redirect_stderr(out):
            status = offline.main([action, '--plan', str(plan), '--bundle', str(self.bundle), *options])
        report = out.getvalue()
        self.assertEqual(status, 1 if error else 0, report)
        if error:
            self.assertRegex(report, error)
        return report

    def export(self):
        self.run_tool('export')
        self.images.clear()
        self.operations.clear()
        return json.loads(self.manifest.read_text(encoding='utf-8'))

    def test_only_pull_absent_public_images_and_reuse_local_on_import(self):
        self.run_tool('export')
        self.assertEqual([op for op in self.operations if op[0] == 'pull'], [('pull', JAVA)])
        self.assertEqual(sorted(tag for op, tag in self.operations if op == 'save'), sorted([JAVA, DEMO]))
        self.operations.clear()
        self.images.pop(JAVA)
        self.run_tool('check', error=JAVA)
        self.assertFalse(self.operations)
        self.run_tool('import')
        self.run_tool('import')
        self.run_tool('check')
        self.assertEqual(self.operations, [('load', JAVA)])

    def incomplete_source(self, **options):
        self.broken[JAVA] = options
        self.images[JAVA] = 'sha256:' + sha(broken_descriptors(JAVA, options.get('arch', 'amd64'))[1])
        return self.images[JAVA]

    def test_incomplete_save_rebuilds_single_platform_archive_and_imports(self):
        # containerd 存储缺层导致 save 残缺时，导出端按索引中的本平台清单用 buildx 重建。
        self.incomplete_source()
        self.run_tool('export')
        buildx = [op for op in self.operations if op[0] == 'buildx']
        manifest = json.loads(self.manifest.read_text(encoding='utf-8'))
        entry = next(item for item in manifest['images'] if item['tag'] == JAVA)
        self.assertTrue(entry['rebuilt'])
        self.assertEqual(entry['id'], buildx_id(JAVA))
        self.assertEqual(buildx, [('buildx', JAVA)])
        self.images.clear()
        self.operations.clear()
        self.plan['images'] = [JAVA]
        self.run_tool('import')
        self.run_tool('check')
        self.assertEqual(self.operations, [('load', JAVA)])

    def test_only_original_index_can_be_reused_for_rebuilt_archive(self):
        source_id = self.incomplete_source()
        self.export()
        self.plan['images'] = [JAVA]
        self.images[JAVA] = source_id
        self.run_tool('import')
        self.assertIn('索引', self.run_tool('check'))
        self.images[JAVA] = image_id('unrelated:1')
        for action in ('check', 'import'):
            self.run_tool(action, error='标签冲突')
        self.assertFalse(self.operations)

    def test_missing_config_rebuilds_even_with_relative_bundle_path(self):
        self.incomplete_source(missing_config_only=True)
        self.addCleanup(os.chdir, Path.cwd())
        os.chdir(self.root)
        self.bundle = Path('bundle')
        self.run_tool('export')
        self.assertIn(('buildx', JAVA), self.operations)
        self.assertTrue(self.manifest.is_file())

    def test_export_never_rebuilds_on_id_drift_corrupt_index_or_wrong_platform(self):
        self.images[JAVA] = image_id('old:1')
        self.run_tool('export', error='ID 发生变化')
        self.incomplete_source(corrupt=True)
        self.run_tool('export', error='ID 校验失败')
        self.incomplete_source(arch='arm64')
        self.run_tool('export', error='平台')
        self.incomplete_source()
        self.images[JAVA] = image_id('old:1')
        self.run_tool('export', error='ID 发生变化')
        self.assertFalse(any(op == 'buildx' for op, _ in self.operations))
        self.assertFalse(self.manifest.exists())

    def test_selection_may_omit_unrelated_archives_and_add_new_ports(self):
        manifest = self.export()
        first = next(entry for entry in manifest['images'] if entry['tag'] == JAVA)
        (self.bundle / first['file']).unlink()
        self.plan['images'] = [DEMO]
        with socket.socket() as listener:
            listener.bind(('127.0.0.1', 0))
            listener.listen()
            self.plan['ports'] = [listener.getsockname()[1]]
            self.run_tool('import', error='端口')
            self.assertFalse(self.operations)
            self.run_tool('import', '--upgrade')
            self.run_tool('check', '--upgrade')
        self.assertEqual(self.operations, [('load', DEMO)])

    def test_no_load_before_all_archives_local_tags_and_plan_checked(self):
        manifest = self.export()
        self.images[DEMO] = image_id('existing')
        self.run_tool('import', error='冲突')
        self.images.clear()
        self.plan['images'].append('missing:v1')
        self.run_tool('import', error='missing:v1')
        self.plan['images'].pop()
        tar = self.bundle / manifest['images'][-1]['file']
        tar.write_bytes(tar.read_bytes() + b'changed')
        self.run_tool('import', error='SHA256')
        tar.unlink()
        self.run_tool('import', error='缺少')
        self.assertFalse(self.operations)

    def test_published_tcp_port_ranges_checked_even_when_docker_uses_only_nat(self):
        self.export()
        self.published = '8080/tcp, 0.0.0.0:34000-34005->8000-8005/tcp, :::34000-34005->8000-8005/tcp'
        self.plan['ports'] = [34002]
        self.run_tool('import', error='34002.*Docker')
        self.assertFalse(self.operations)
        self.run_tool('import', '--upgrade')
        self.assertEqual(self.operations, [('load', JAVA), ('load', DEMO)])

    def test_oci_export_can_load_on_classic_image_store(self):
        self.oci = True
        self.plan['images'] = [DEMO]
        descriptor = json.dumps(oci_descriptor(DEMO)).encode()
        self.images[DEMO] = 'sha256:' + sha(descriptor)
        manifest = self.export()
        self.assertEqual(manifest['images'][0]['id'], 'sha256:' + sha(descriptor))
        self.assertEqual(manifest['images'][0]['configId'], image_id(DEMO))
        self.run_tool('import')
        self.run_tool('check')
        self.assertEqual(self.operations, [('load', DEMO)])

    def test_tar_metadata_and_image_identity_must_agree_before_loading(self):
        manifest = self.export()
        item = manifest['images'][-1]
        tar = self.bundle / item['file']
        for change, expected in [({'arch': 'arm64'}, '平台'), ({'extra_tag': 'existing:1'}, '标签'),
                                 ({'oci_tag': 'another:1'}, 'ID'), ({}, 'ID')]:
            write_tar(tar, item['tag'], **change)
            item['sha256'] = sha(tar.read_bytes())
            if not change:
                item['id'] = image_id('replacement')
            self.manifest.write_text(json.dumps(manifest))
            self.run_tool('import', error=expected)
        item['file'] = '../outside.tar'
        self.manifest.write_text(json.dumps(manifest))
        self.run_tool('import', error='归档')
        self.assertFalse(self.operations)

    def test_layer_count_order_and_content_checked_before_any_import(self):
        manifest = self.export()
        item = manifest['images'][-1]
        path = self.bundle / item['file']
        for oci in (False, True):
            for fault in ('empty', 'omitted', 'reordered', 'damaged', 'none'):
                with self.subTest(oci=oci, fault=fault):
                    files = image_files(DEMO, oci=oci)
                    records = json.loads(files['manifest.json'])
                    layers = records[0]['Layers']
                    if fault == 'empty':
                        files[layers[-1]] = b''
                    elif fault == 'omitted':
                        layers.pop()
                    elif fault == 'reordered':
                        layers.reverse()
                    elif fault == 'damaged':
                        files[layers[-1]] = b'x' * len(files[layers[-1]])
                    else:
                        layers.clear()
                    files['manifest.json'] = json.dumps(records).encode()
                    save_tar(path, files)
                    # 外层 TAR 摘要与坏归档一致，须由镜像内部校验拒绝。
                    item['sha256'] = sha(path.read_bytes())
                    self.manifest.write_text(json.dumps(manifest))
                    self.run_tool('import', error='镜像层')
                    self.assertFalse(self.operations)

    def test_oci_layer_descriptors_must_match_docker_manifest_and_members(self):
        path = self.root / 'image.tar'
        for fault in ('missing', 'size', 'digest', 'order', 'count'):
            with self.subTest(fault=fault):
                files = image_files(DEMO, oci=True)
                details = oci_descriptor(DEMO)
                if fault == 'missing':
                    del details['layers']
                elif fault == 'size':
                    details['layers'][0]['size'] += 1
                elif fault == 'digest':
                    details['layers'][0]['digest'] = 'sha256:' + 'a' * 64
                elif fault == 'order':
                    details['layers'].reverse()
                else:
                    details['layers'].pop()
                add_oci_index(files, DEMO, details)
                save_tar(path, files)
                with self.assertRaisesRegex(offline.OfflineError, '镜像层') as error:
                    offline.archive_ids(path, DEMO, PLATFORM)
                self.assertNotIsInstance(error.exception, offline.IncompleteArchive)

    def test_load_must_create_the_expected_id_before_continuing(self):
        self.export()
        self.load_id = lambda tag: image_id('another')
        self.run_tool('import', error='导入后镜像 ID 不匹配')
        self.assertEqual(self.operations, [('load', JAVA)])

    def test_docker_errors_neither_pull_nor_expose_private_values(self):
        self.export()
        with patch.object(subprocess, 'run', return_value=subprocess.CompletedProcess([], 1, '', 'secret')):
            output = self.run_tool('import', error='无法连接 Docker')
        self.assertNotIn('secret', output)
        self.assertFalse(self.operations)

    def test_valid_new_zip_and_sha_cannot_replace_the_exported_release(self):
        self.export()
        self.release(b'another')
        self.run_tool('import', error='发布包')
        self.checksum.write_text('a' * 64 + '  ' + self.archive.name + '\n')
        self.run_tool('import', error='SHA256')
        self.assertFalse(self.operations)

    def test_compose_features_host_arch_and_space_checked_before_import(self):
        self.export()
        self.info['Architecture'] = 'aarch64'
        self.run_tool('import', error='平台')
        self.info['Architecture'] = 'x86_64'
        self.help = '--wait-timeout'
        self.run_tool('import', error='--wait')
        self.help = '--wait --wait-timeout --pull --no-build'
        self.probe['services']['probe']['ports'] = ['5432:5432']
        self.run_tool('import', error='!reset')
        self.probe['services']['probe'].pop('ports')
        self.which.side_effect = lambda name: None if name == 'unzip' else name
        self.run_tool('import', error='unzip')
        self.which.side_effect = lambda name: name
        with patch.object(shutil, 'disk_usage', return_value=shutil._ntuple_diskusage(20000, 19900, 100)):
            self.run_tool('import', error='空间不足')
        self.assertFalse(self.operations)
        self.info.update(OperatingSystem='Docker Desktop', DockerRootDir='/var/lib/docker')
        self.assertIn('虚拟机', self.run_tool('import'))

    def test_import_reserves_space_for_compressed_and_unpacked_layers(self):
        self.plan['images'] = [DEMO]
        manifest = self.export()
        item = manifest['images'][0]
        path = self.bundle / item['file']
        write_tar(path, DEMO, layer=b'x' * 2**20)
        item['id'] = item['configId'] = 'sha256:' + sha(config(DEMO, layers=[b'x' * 2**20]))
        item['sha256'] = sha(path.read_bytes())
        self.manifest.write_text(json.dumps(manifest))
        free = 2**20 + path.stat().st_size // 2
        with patch.object(shutil, 'disk_usage', return_value=shutil._ntuple_diskusage(2**22, 0, free)):
            self.run_tool('import', error='镜像导入.*空间不足')
        self.assertFalse(self.operations)

    def test_do_not_pull_custom_images_or_interpret_plan_as_options_or_paths(self):
        for invalid in ['--help', 'nginx', '../bad:1', '..:5000/bad:1', 'registry:65536/bad:1', 'nginx:1;exit', 'nginx:1\n']:
            self.plan['images'] = [invalid]
            self.run_tool('export', error='标签')
        for custom in ['private/tianshu-demo:1', 'local-python-runtime:1']:
            self.plan['images'] = [custom]
            self.run_tool('export', error='预制')
        self.plan['archive'] = '../' + self.archive.name
        self.run_tool('export', error='发布包')
        self.assertFalse(self.operations)


if __name__ == '__main__':
    unittest.main()
