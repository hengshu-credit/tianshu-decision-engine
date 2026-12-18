'''在无网络的一次性容器内运行。宿主只接收受限 JSON，不挂载共享目录。'''
import base64
import json
import os
import stat
import subprocess
import sys
import tempfile

os.chdir('/tmp')
os.mkdir('out')
command = json.load(sys.stdin)['command']
with tempfile.TemporaryFile() as stdout, tempfile.TemporaryFile() as stderr:
    result = subprocess.run(
        ['/bin/sh', '-c', command], stdin=subprocess.DEVNULL, stdout=stdout, stderr=stderr,
        env={'HOME': '/tmp', 'PATH': '/usr/local/bin:/usr/bin:/bin', 'LANG': 'C.UTF-8'},
        start_new_session=True,
    )

    def read_output(stream):
        stream.seek(0)
        data = stream.read(16385)
        return data[:16384].decode('utf-8', 'replace') + ('\n…输出已截断' if len(data) > 16384 else '')

    response = dict(exitCode=result.returncode, stdout=read_output(stdout), stderr=read_output(stderr), files=[])

remaining = 10 << 20
if result.returncode == 0:
    folder = os.open('out', os.O_DIRECTORY | os.O_NOFOLLOW)
    for name in sorted(os.listdir(folder)):
        meta = os.stat(name, dir_fd=folder, follow_symlinks=False)
        if not stat.S_ISREG(meta.st_mode) or meta.st_nlink != 1:
            raise ValueError('只允许导出普通文件')
        if len(response['files']) >= 6 or not 0 < meta.st_size <= remaining:
            raise ValueError('文件数量或大小超限')
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=folder)
        with os.fdopen(fd, 'rb') as file:
            if not os.path.samestat(meta, os.fstat(fd)):
                raise ValueError('文件发生变化')
            data = file.read(remaining + 1)
            if len(data) != meta.st_size:
                raise ValueError('文件发生变化')
            response['files'].append(dict(name=name, data=base64.b64encode(data).decode('ascii')))
            remaining -= len(data)
    os.close(folder)
json.dump(response, sys.stdout)
