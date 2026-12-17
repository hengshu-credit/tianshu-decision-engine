"""主管为每一代 Worker 管理独立的通信通道、日志管道、临时目录及操作系统进程树。"""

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
    """Windows 启动前将解释器或模型目录 path 转成常规绝对路径，优先返回系统短路径以兼容原生加载器，无法获取时回退到原绝对路径。"""
    from tianshu_runtime.windows_job import short_path
    # Native Java and ML loaders need a conventional path. CPython inherits its spelling in sys.prefix.
    value = str(path.absolute())
    if value.startswith("\\\\?\\UNC\\"):
        value = "\\\\" + value[8:]
    elif value.startswith("\\\\?\\"):
        value = value[4:]
    return Path(short_path(value) or value)


def environment(python, temp, threads):
    """给 Worker 生成独立的环境变量字典。按解释器 python 设置可执行文件搜索路径，把用户目录和临时目录指向 temp，
    再用 threads 设置各数值库的线程数。仅继承必要的系统变量，避免把主管或软件源的凭据传给模型。
    """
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
    """管理单个 Worker 从启动到回收的资源。主管用 start 创建实例，顺序调用 exchange 完成准备和预测，最后用 stop 释放进程树。"""
    def __init__(self, process, temp, parent_socket, child_socket):
        """接管子进程 process、临时目录 temp 和套接字对 parent_socket、child_socket，分配本代唯一标识。
        立即启动进程退出监听和日志读取任务，避免模型导入前的输出堵塞通信。
        """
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
        """用解释器 python 在模型目录 root 启动后台进程，threads 限制原生库线程数，memory_limit 以字节计。
        Windows 先将挂起的进程纳入 Job，POSIX 使用独立进程组，Linux 内存上限由后续准备消息下发。
        返回已启动的进程实例，调用方还须完成 prepare 交换才能预测。
        """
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
        """进程启动时自动读取合并后的标准输出和错误流，直到管道关闭。仅累加 log_bytes，不保存模型输出正文。"""
        # Drain native and Python logs independently. Count bytes, retain zero customer text.
        while data := await self.process.stdout.read(64 * 1024):
            self.log_bytes += len(data)

    def usage(self):
        """供主管采样 CPU 秒数和内存字节数。Windows 返回作业峰值提交量，Linux 返回当前及峰值驻留内存，进程信息已消失时可返回空字典。"""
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
        """向本代 Worker 发送操作 op、任务 task、尝试标识 attempt 和原始载荷 content。首次调用时建立私有连接。
        max_response 限制响应体字节数。校验代次、任务归属与结果格式后返回响应头和字节串，协议异常时拒绝交付结果。
        """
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
        """主管回收进程时调用。graceful 为真时先请求执行关闭钩子，消息交换与退出等待各以 grace 秒为限。
        随后终止残余进程树，关闭通道，等待日志任务和子进程退出，最后删除临时目录。
        """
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
