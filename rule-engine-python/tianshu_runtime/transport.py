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
from tianshu_runtime.devices import check_device


def windows_execution_path(path, *, interpreter=False):
    """优先使用 8.3 路径。没有短名的卷上通过扩展路径启动虚拟环境，
    让 CPython 的 site-packages 可以加载深层依赖，工作目录仍使用普通路径。

    输入参数
        path (Path) 解释器文件或模型根目录，先转成绝对路径。
        interpreter (bool) 仅解释器需要把路径传递到子进程的 sys.prefix。

    返回值
        Path 供进程启动器使用的绝对路径。

    使用示例
        import sys
        from pathlib import Path
        from tianshu_runtime.transport import windows_execution_path

        # 仅在 Windows 上检查当前解释器的启动路径。
        python = windows_execution_path(Path(sys.executable))
        assert python.is_file()
    """
    from tianshu_runtime.windows_job import short_path
    # Native Java and ML loaders need a conventional path. CPython inherits its spelling in sys.prefix.
    value = str(path.absolute())
    if value.startswith("\\\\?\\UNC\\"):
        value = "\\\\" + value[8:]
    elif value.startswith("\\\\?\\"):
        value = value[4:]
    short = short_path(value)
    if not interpreter or short and len(short) < len(value):
        return Path(short or value)
    # 禁用 8.3 时 GetShortPathNameW 也可能成功并原样返回长路径。
    return Path("\\\\?\\UNC\\" + value[2:] if value.startswith("\\\\") else "\\\\?\\" + value)


def environment(python, temp, threads, *, gpu=False):
    """为单个 Worker 构造独立环境，将用户目录和临时目录指向本代私有目录。
    仅继承必要的系统、区域和 Java 设置，不复制主管的访问令牌和软件源配置。

    输入参数
        python (Path) 对应版本的解释器路径，用于构建可执行文件及原生依赖搜索路径。
        temp (str) 本代 Worker 的临时目录绝对路径，启动前必须已创建。
        threads (int) 每个原生计算库允许使用的线程数，由主管校验为正整数。
        gpu (bool) GPU 进程保留部署分配的设备范围，CPU 进程不使用 CUDA。

    返回值
        dict[str, str] 可传给子进程 env 参数的新映射，包含 PATH、临时目录及计算库线程设置。

    使用示例
        import sys
        import tempfile
        from pathlib import Path
        from tianshu_runtime.transport import environment

        with tempfile.TemporaryDirectory() as temp:
            env = environment(Path(sys.executable), temp, 2)
            assert env["OMP_NUM_THREADS"] == "2" and env["HOME"] == temp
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
    env["TIANSHU_DEVICE"] = "cuda" if gpu else "cpu"
    if not gpu:
        env["CUDA_VISIBLE_DEVICES"] = "-1"
    elif "CUDA_VISIBLE_DEVICES" in os.environ:
        env["CUDA_VISIBLE_DEVICES"] = os.environ["CUDA_VISIBLE_DEVICES"]
    for name in ("OMP_NUM_THREADS", "MKL_NUM_THREADS", "OPENBLAS_NUM_THREADS", "NUMEXPR_NUM_THREADS",
                 "VECLIB_MAXIMUM_THREADS", "BLIS_NUM_THREADS"):
        env[name] = str(threads)
    return env


class WorkerProcess:
    """管理一代 Worker 的进程树、私有通信和用户日志管道。通常使用异步工厂 start，
    再按顺序发送 prepare 和 infer，退出时在 finally 中调用 stop。直接构造仅用于启动器接管资源。

    输入参数
        process (asyncio.subprocess.Process) 已由启动器创建、标准输出和错误已合并到管道的子进程。
        temp (tempfile.TemporaryDirectory) 本代私有目录，由 stop 在进程树退出后清理。
        parent_socket (socket.socket) 主管持有的非阻塞套接字。
        child_socket (socket.socket) 子进程端套接字，POSIX 在启动后关闭本地副本，Windows 首次通信时转交。

    返回值
        WorkerProcess 已开始监听子进程退出并排空日志的实例，模型是否就绪还要根据准备响应判断。

    使用示例
        import sys
        import tempfile
        from pathlib import Path
        from tianshu_runtime import wire
        from tianshu_runtime.transport import WorkerProcess

        # 在异步函数内运行。示例只加载自己的临时模型，退出时回收该进程树。
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "algorithm.py").write_text('def predict(data): return {"score": data["n"] * 2}', encoding="utf-8")
            worker = await WorkerProcess.start(Path(sys.executable), root, threads=1, memory_limit=0)
            try:
                entry = {"kind": "FUNCTION", "target": "algorithm:predict", "inputMode": "PAYLOAD"}
                options = wire.encode({"config": {"entrypoint": entry}, "memoryLimitBytes": 0,
                                       "maxInputBytes": 4096, "maxOutputBytes": 4096})
                status, contract = await worker.exchange("prepare", "", "", options, wire.MAX_CONTROL)
                assert status["kind"] == "SUCCESS"
                status, body = await worker.exchange("infer", "t-1", "a-1", b'{"n": 4}', 4096)
                assert status["kind"] == "SUCCESS" and wire.decode(body)["score"] == 8
            finally:
                await worker.stop(graceful=True, grace=0.3)
    """
    def __init__(self, process, temp, parent_socket, child_socket):
        """接管启动器创建的子进程、临时目录和套接字对，分配本代唯一标识。
        构造时须有正在运行的事件循环，以便立即监听退出并排空用户日志，避免启动阶段被管道阻塞。

        输入参数
            process (asyncio.subprocess.Process) 已由启动器创建、标准输出和错误已合并到管道的子进程。
            temp (tempfile.TemporaryDirectory) 本代私有目录，由 stop 在进程树退出后清理。
            parent_socket (socket.socket) 主管持有的非阻塞套接字。
            child_socket (socket.socket) 子进程端套接字，POSIX 在启动后关闭本地副本，Windows 首次通信时转交。

        返回值
            None 初始化当前实例和两个后台任务，套接字在首次 exchange 时接入事件循环。

        使用示例
            from tianshu_runtime.transport import WorkerProcess

            # 在 POSIX 的异步启动器中，process 已创建独立进程组并继承 child 的描述符。
            # temp 是本代 TemporaryDirectory，parent 和 child 是专用套接字对。
            parent.setblocking(False)
            worker = WorkerProcess(process, temp, parent, child)
            child.close()
            try:
                print(worker.generation)
            finally:
                await worker.stop(graceful=False, grace=0.3)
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
    async def start(cls, python, root, threads, memory_limit, *, gpu=False):
        """用隔离模式启动模型解释器，建立私有套接字和临时目录。Windows 先把挂起进程加入作业再恢复主线程，
        POSIX 使用独立进程组，Linux 的内存上限由准备消息另行下发。启动时的系统错误会向上传播。

        输入参数
            python (Path) 已确认的模型环境解释器文件。
            root (Path) 已审核的模型根目录，将作为子进程工作目录。
            threads (int) 单进程各原生计算库的线程数。
            memory_limit (int) Windows 作业的内存上限，单位为字节，零表示不追加限制。
            gpu (bool) 根据进程池绑定的设备检查当前节点，包括崩溃后的替换进程。

        返回值
            WorkerProcess 启动完成的进程实例。首次通信必须为 prepare，成功后才能提交预测。

        使用示例
            import sys
            import tempfile
            from pathlib import Path
            from tianshu_runtime.transport import WorkerProcess

            # 在异步函数中仅检查进程启动。示例未加载模型，使用非优雅关闭回收本次进程。
            with tempfile.TemporaryDirectory() as directory:
                worker = await WorkerProcess.start(Path(sys.executable), Path(directory), 1, 0)
                try:
                    print(worker.process.pid)
                finally:
                    await worker.stop(graceful=False, grace=0.3)
        """
        if gpu:
            await asyncio.to_thread(check_device, "gpu")
        temp = tempfile.TemporaryDirectory(prefix="tianshu-worker-")
        parent, child = socket.socketpair()
        parent.setblocking(False)
        windows = os.name == "nt"
        if windows:
            python = windows_execution_path(python, interpreter=True)
            root = windows_execution_path(root)
        handle = str(Path(temp.name) / "worker.pid") if windows else str(child.fileno())
        inheritance = {"creationflags": 0x4} if windows else {"pass_fds": (child.fileno(),), "start_new_session": True}
        try:
            process = await asyncio.create_subprocess_exec(
                str(python), "-I", "-B", "-u", str(Path(__file__).with_name("worker.py")), handle,
                cwd=root, env=environment(python, temp.name, threads, gpu=gpu),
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
        """构造器自动启动的唯一日志读取任务，按块排空合并后的标准输出和错误管道，直到读取到文件尾。
        不得为同一管道并发启动另一个读取任务。

        输入参数
            无

        返回值
            None 累加 log_bytes 字节数，丢弃原始内容，不保存客户日志。

        使用示例
            # 在异步清理阶段使用构造器已为 worker 启动的 _discard_user_logs 任务。
            # worker 为本次 WorkerProcess，进程树已经退出，日志管道已关闭。
            await worker.logs
            discarded_bytes = worker.log_bytes
            assert worker.logs.done() and discarded_bytes >= 0
        """
        # Drain native and Python logs independently. Count bytes, retain zero customer text.
        while data := await self.process.stdout.read(64 * 1024):
            self.log_bytes += len(data)

    def usage(self):
        """读取当前 Worker 的资源消耗。Windows 通过作业对象统计进程树，Linux 从进程状态文件提取主进程计数。
        在进程清理前采样，避免对已关闭的 Windows 句柄查询。

        输入参数
            无

        返回值
            dict[str, int | float] cpuSeconds 为 CPU 秒数。Linux 还含 rssBytes 和 sumPeakRssBytes，Windows 含 sumPeakJobCommitBytes。进程信息缺失时可为空。

        使用示例
            # worker 为当前仍存活的 WorkerProcess。
            usage = worker.usage()
            cpu_seconds = usage.get("cpuSeconds", 0.0)
        """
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
        """独占通道完成一轮收发，首次使用时接入套接字。Windows 还会核对通道接收者属于当前作业。
        进程提前结束可抛出 EOFError，长度、身份或结果结构不符时抛出 wire.ProtocolError。调用方负责设置等待期限。

        输入参数
            op (str) 操作名称，首帧为 prepare，后续为 infer 或 shutdown。
            task (str) 推理任务标识，准备和关闭时传空串。
            attempt (str) 本次尝试标识，准备和关闭时传空串。
            content (bytes) 按操作编码的 JSON 字节，关闭时传空字节串。
            max_response (int) 允许接收的正文最大字节数，关闭时为零。

        返回值
            tuple[dict[str, object], bytes] 返回已验证的控制头与原始正文，kind 表明结果类别，retire 为真时须回收进程。

        使用示例
            import asyncio
            from tianshu_runtime import wire

            # worker 是已经完成 prepare 且当前独占的 WorkerProcess，模型接受 n 字段。
            async with asyncio.timeout(3):
                header, raw = await worker.exchange("infer", "order-9", "try-1", wire.encode({"n": 2}), 4096)
            if header["kind"] == "SUCCESS":
                print(wire.decode(raw))
            if header["retire"]:
                await worker.stop(graceful=False, grace=0.3)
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
        header = wire.frame_header(binding, len(content))
        # 同一帧一次提交。支持 sendmsg 的事件循环可直接发送分散的头和正文。
        if content:
            writer.writelines((header, content))
        else:
            writer.write(header)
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
        """停止本代 Worker。可先请求关闭钩子，再终止残留的整棵进程树、关闭通道并等待日志任务和进程退出。
        仅由持有该实例的维护任务收尾时调用一次，避免并发通信或重复关闭句柄。

        输入参数
            graceful (bool) 正常退池时传 True，超时、取消或故障进程传 False 直接清理。
            grace (float) 优雅关闭的等待秒数，关闭消息交换与等待退出分别使用该时限，后续进程树清理不计入。

        返回值
            None 释放本代进程、作业或进程组、套接字、日志管道及私有临时目录。

        使用示例
            # worker 是维护任务独占的 WorkerProcess，已完成准备且不再接收新请求。
            await worker.stop(graceful=True, grace=0.3)
            assert worker.process.returncode is not None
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
