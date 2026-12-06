"""A bounded private channel and OS process-tree ownership for each generation."""

import asyncio
import os
import signal
import socket
import struct
import tempfile
import uuid
from pathlib import Path

from tianshu_runtime import wire


def windows_execution_path(path):
    from tianshu_runtime.windows_job import short_path
    # Native Java and ML loaders need a conventional path. CPython inherits its spelling in sys.prefix.
    value = str(path.absolute())
    if value.startswith("\\\\?\\UNC\\"):
        value = "\\\\" + value[8:]
    elif value.startswith("\\\\?\\"):
        value = value[4:]
    return Path(short_path(value) or value)


def environment(python, temp, threads):
    keep = ("SYSTEMROOT", "WINDIR", "COMSPEC", "LANG", "LC_ALL", "TZ", "JAVA_HOME")
    env = {k: os.environ[k] for k in keep if os.environ.get(k)}
    path = [str(python.parent), os.defpath]
    if os.name == "nt":
        path = [str(python.parent), str(python.parent / "Library" / "bin"),
                str(Path(env["SYSTEMROOT"]) / "System32")]
    if "JAVA_HOME" in env:
        path.append(str(Path(env["JAVA_HOME"]) / "bin"))
    env.update(PATH=os.pathsep.join(path), HOME=temp, USERPROFILE=temp, TMPDIR=temp, TMP=temp, TEMP=temp)
    for name in ("OMP_NUM_THREADS", "MKL_NUM_THREADS", "OPENBLAS_NUM_THREADS", "NUMEXPR_NUM_THREADS",
                 "VECLIB_MAXIMUM_THREADS", "BLIS_NUM_THREADS"):
        env[name] = str(threads)
    return env


class WorkerProcess:
    def __init__(self, process, temp, parent_socket, child_socket):
        self.process = process
        self.temp = temp
        self.generation = uuid.uuid4().hex
        self.job = None
        self.socket = parent_socket
        self.child_socket = child_socket
        self.reader = self.writer = None
        self.log_bytes = 0
        self.exited = asyncio.create_task(process.wait())
        self.logs = asyncio.create_task(self._discard_user_logs())

    @classmethod
    async def start(cls, python, root, threads, memory_limit):
        temp = tempfile.TemporaryDirectory(prefix="tianshu-worker-")
        parent, child = socket.socketpair()
        parent.setblocking(False)
        windows = os.name == "nt"
        if windows:
            python = windows_execution_path(python)
            root = windows_execution_path(root)
        handle = str(Path(temp.name) / "worker.pid") if windows else str(child.fileno())
        inheritance = {"creationflags": 0x4} if windows else {"pass_fds": (child.fileno(),), "start_new_session": True}
        try:
            process = await asyncio.create_subprocess_exec(
                str(python), "-I", "-B", "-u", str(Path(__file__).with_name("worker.py")), handle,
                cwd=root, env=environment(python, temp.name, threads),
                stdin=asyncio.subprocess.PIPE if windows else asyncio.subprocess.DEVNULL,
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT, limit=64 * 1024, **inheritance)
        except BaseException:
            parent.close()
            child.close()
            temp.cleanup()
            raise
        worker = cls(process, temp, parent, child)
        if windows:
            try:
                from tianshu_runtime.windows_job import WindowsJob, resume_main_thread
                # uv/venv's Windows launcher can spawn the interpreter before Python code runs.
                worker.job = WindowsJob(process.pid, memory_limit)
                resume_main_thread(process.pid)
            except BaseException:
                if worker.job is not None:
                    worker.job.kill()
                    worker.job.close()
                else:
                    process.kill()
                await worker.exited
                await worker.logs
                parent.close()
                child.close()
                temp.cleanup()
                raise
        else:
            child.close()
        return worker

    async def _discard_user_logs(self):
        # Drain native and Python logs independently. Count bytes, retain zero customer text.
        while data := await self.process.stdout.read(64 * 1024):
            self.log_bytes += len(data)

    def usage(self):
        if self.job:
            return self.job.usage()
        proc = Path("/proc") / str(self.process.pid)
        if not proc.exists():
            return {}
        try:
            # Split after comm, which may itself contain spaces and parentheses.
            fields = (proc / "stat").read_text().rsplit(")", 1)[1].split()
            status = (proc / "status").read_text().splitlines()
            high_water = next(int(line.split()[1]) * 1024 for line in status if line.startswith("VmHWM:"))
            return {"cpuSeconds": (int(fields[11]) + int(fields[12])) / os.sysconf("SC_CLK_TCK"),
                    "rssBytes": int(fields[21]) * os.sysconf("SC_PAGE_SIZE"), "sumPeakRssBytes": high_water}
        except (FileNotFoundError, ProcessLookupError, StopIteration):
            return {}

    async def exchange(self, op, task, attempt, content, max_response):
        if self.writer is None:
            if self.job:
                pidfile = Path(self.temp.name) / "worker.pid"
                while not pidfile.is_file():
                    if self.process.returncode is not None:
                        raise EOFError("worker exited before obtaining its IPC endpoint")
                    await asyncio.sleep(.005)
                pid = int(pidfile.read_text(encoding="ascii"))
                if not self.job.owns(pid):
                    raise wire.ProtocolError("IPC endpoint requested outside worker job")
                endpoint = self.child_socket.share(pid)
                self.process.stdin.write(struct.pack("!I", len(endpoint)) + endpoint)
                await self.process.stdin.drain()
                self.process.stdin.close()
                self.child_socket.close()
            self.reader, self.writer = await asyncio.open_connection(sock=self.socket)
        binding = {"generation": self.generation, "op": op, "task": task, "attempt": attempt}
        writer = self.writer
        writer.write(wire.frame_header(binding, len(content)))
        writer.write(content)
        await writer.drain()
        reader = self.reader
        head_size, body_size = wire.sizes(await reader.readexactly(wire.PREFIX.size), max_response)
        head = wire.parse_header(await reader.readexactly(head_size))
        if any(head.get(k) != v for k, v in binding.items()):
            raise wire.ProtocolError("wrong IPC generation or task identity")
        if head.get("kind") not in {"SUCCESS", "MODEL_ERROR", "INVALID_INPUT"} or type(head.get("retire")) is not bool:
            raise wire.ProtocolError("invalid IPC result")
        if not isinstance(head.get("detail"), str) or head["kind"] != "SUCCESS" and body_size:
            raise wire.ProtocolError("invalid IPC error data")
        return head, await reader.readexactly(body_size)

    async def stop(self, graceful, grace):
        if graceful and self.process.returncode is None:
            try:
                await asyncio.wait_for(self.exchange("shutdown", "", "", b"", 0), grace)
                await asyncio.wait_for(asyncio.shield(self.exited), grace)
            except (TimeoutError, OSError, EOFError, ValueError):
                pass
        if self.job:
            self.job.kill()
        else:
            try:
                os.killpg(self.process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
        if self.process.stdin:
            self.process.stdin.close()
        if self.writer:
            self.writer.close()
        else:
            self.socket.close()
        self.child_socket.close()
        # Proactor/wait() can wait for pipe handles inherited by descendants; kill the tree first.
        await self.exited
        if self.job:
            while self.job.active():
                await asyncio.sleep(.02)
            self.job.close()
        else:
            while True:
                try:
                    os.killpg(self.process.pid, 0)
                except ProcessLookupError:
                    break
                await asyncio.sleep(.02)
        await self.logs
        self.temp.cleanup()
