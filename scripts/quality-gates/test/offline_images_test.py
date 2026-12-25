import hashlib
import importlib.util
import io
import json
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


def sha(data):
    return hashlib.sha256(data).hexdigest()


def config(tag, arch='amd64'):
    return json.dumps({'os': 'linux', 'architecture': arch, 'comment': tag}).encode()


def image_id(tag):
    return 'sha256:' + sha(config(tag))


def write_tar(path, tag, arch='amd64', extra_tag=None, oci=False, oci_tag=None):
    files = {'config.json': config(tag, arch)}
    manifest = [{'Config': 'config.json', 'RepoTags': [tag], 'Layers': []}]
    if extra_tag:
        manifest[0]['RepoTags'].append(extra_tag)
    files['manifest.json'] = json.dumps(manifest).encode()
    if oci or oci_tag:
        descriptor = json.dumps({'config': {'digest': image_id(oci_tag or tag)}}).encode()
        files['blobs/sha256/' + sha(descriptor)] = descriptor
        files['index.json'] = json.dumps({'manifests': [{'digest': 'sha256:' + sha(descriptor),
            'annotations': {'io.containerd.image.name': 'docker.io/library/' + tag}}]}).encode()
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
            write_tar(args[args.index('--output') + 1], args[-1], oci=self.oci)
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
        descriptor = json.dumps({'config': {'digest': image_id(DEMO)}}).encode()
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

    def test_do_not_pull_custom_images_or_interpret_plan_as_options_or_paths(self):
        for invalid in ['--help', 'nginx', '../bad:1', '..:5000/bad:1', 'nginx:1;exit', 'nginx:1\n']:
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
