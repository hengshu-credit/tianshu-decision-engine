import hashlib
import json
import runpy
import tempfile
import unittest
import zipfile
from pathlib import Path


package = runpy.run_path(str(Path(__file__).resolve().parents[2] / 'package-offline-delivery.py'))['package']


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


class DeliveryTest(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        root = self.root = Path(work.name)
        self.plan = root / 'tianshu-deployment-test-all.json'
        self.bundle = root / 'tianshu-deployment-test-images'
        self.bundle.mkdir()
        archive = root / 'tianshu-deployment-test.zip'
        self.target = root / 'tianshu-offline-linux-amd64-test.zip'
        self.tar = self.bundle / 'image-001.tar'
        self.tar.write_bytes(b'tar fixture')
        (root / 'env.server').write_text('private')
        (self.bundle / 'unrelated').write_text('other')
        with zipfile.ZipFile(archive, 'x') as z:
            for name in ['DEPLOY.html', 'offline-images.py']:
                (root / name).write_bytes(name.encode())
                z.write(root / name, name)
        archive.with_suffix('.zip.sha256').write_text(f'{sha(archive)}  {archive.name}\n')
        plan = dict(archive=archive.name, platform='linux/amd64', images=['example:1'], ports=[80])
        self.plan.write_text(json.dumps(plan))
        self.manifest = self.bundle / 'manifest.json'
        self.manifest.write_text(json.dumps(dict(plan, archiveSha256=sha(archive), images=[
            dict(tag='example:1', file=self.tar.name, sha256=sha(self.tar))])))

    def test_verified_contents(self):
        target = package(self.plan, self.bundle)
        self.assertEqual(self.target, target)
        self.assertEqual(target.with_suffix('.zip.sha256').read_text(), f'{sha(target)}  {target.name}\n')
        with zipfile.ZipFile(target) as z:
            self.assertIsNone(z.testzip())
            self.assertNotIn('env.server', z.namelist())
            self.assertNotIn(self.bundle.name + '/unrelated', z.namelist())
            lines = z.read('DELIVERY-SHA256.txt').decode().splitlines()
            self.assertEqual(len(lines), len(z.namelist()) - 1)
            for line in lines:
                expected, name = line.split('  ')
                self.assertEqual(hashlib.sha256(z.read(name)).hexdigest(), expected)
        with self.assertRaises(FileExistsError):
            package(self.plan, self.bundle)

    def test_rejects_corruption(self):
        for path in (self.tar, self.root / 'DEPLOY.html', self.root / 'offline-images.py'):
            original = path.read_bytes()
            path.write_bytes(b'wrong')
            with self.assertRaisesRegex(ValueError, '摘要不符'):
                package(self.plan, self.bundle)
            self.assertFalse(self.target.exists())
            path.write_bytes(original)

    def test_rejects_wrong_manifest(self):
        manifest = json.loads(self.manifest.read_bytes())
        manifest['platform'] = 'linux/arm64'
        self.manifest.write_text(json.dumps(manifest))
        with self.assertRaisesRegex(ValueError, '不一致'):
            package(self.plan, self.bundle)


if __name__ == '__main__':
    unittest.main()
