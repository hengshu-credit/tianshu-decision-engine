"""由冻结环境中的 CPython 执行。仅子进程导入模型，在专用套接字上依次处理准备、预测与关闭消息。"""

import os
import socket
import struct
import sys
from pathlib import Path


def main():
    """在隔离的 Python 子进程中装载模型并循环处理预测请求。先接收 prepare，再接受 infer 或 shutdown。
    主管通过 WorkerProcess.start 启动本入口，负责建立私有通道和回收进程。
    启动器在 sys.argv[1] 传入套接字描述符。Windows 则传入进程号文件路径，并通过标准输入交接套接字。
    首帧提供 config、memoryLimitBytes、maxInputBytes 和 maxOutputBytes。

    输入参数
        无

    返回值
        None 模型契约和推理结果经私有通道回传。收到关闭命令、进程代次不符或需退役的错误时结束。
            通道关闭导致的 EOFError 和 BrokenPipeError 由脚本入口处理。

    使用示例
        # 在运行时项目的 Python 环境中执行，通过主管启动和关闭真实 Worker。
        import asyncio
        import sys
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from tianshu_runtime import wire
        from tianshu_runtime.transport import WorkerProcess

        async def check_worker():
            with TemporaryDirectory() as folder:
                root = Path(folder)
                (root / "risk.py").write_text("def predict(row): return row", encoding="utf-8")
                proc = await WorkerProcess.start(Path(sys.executable), root, 1, 0)
                try:
                    entry = {"kind": "FUNCTION", "target": "risk:predict", "inputMode": "PAYLOAD"}
                    settings = {"config": {"entrypoint": entry}, "memoryLimitBytes": 0,
                                "maxInputBytes": 4096, "maxOutputBytes": 4096}
                    head, _ = await proc.exchange("prepare", "", "", wire.encode(settings), wire.MAX_CONTROL)
                    assert head["kind"] == "SUCCESS"
                    request = wire.encode({"amount": 21})
                    head, body = await proc.exchange("infer", "order-1", "1", request, 4096)
                    assert head["kind"] == "SUCCESS" and wire.decode(body) == {"amount": 21}
                finally:
                    await proc.stop(graceful=True, grace=2)

        asyncio.run(check_worker())
    """
    # stdout/stderr have always been log handles, including during Python's site initialization.
    if os.name == "nt":
        pidfile = Path(sys.argv[1])
        staging = pidfile.with_suffix(".tmp")
        staging.write_text(str(os.getpid()), encoding="ascii")
        staging.replace(pidfile)
        size, = struct.unpack("!I", sys.stdin.buffer.read(4))
        if not 0 < size <= 8192:
            return
        channel = socket.fromshare(sys.stdin.buffer.read(size))
    else:
        channel = socket.socket(fileno=int(sys.argv[1]))
    channel.set_inheritable(False)
    incoming = channel.makefile("rb")
    outgoing = channel.makefile("wb")
    runtime_root = Path(__file__).resolve().parent.parent
    sys.path.insert(0, str(runtime_root))
    from tianshu_runtime import wire

    def receive(limit):
        """从 main 建立的输入流按前缀、控制头、正文顺序读取一帧。连接已关闭或正文未读够时抛出 EOFError。
        长度或协议校验失败时终止当前读取，不把损坏数据交给模型。

        输入参数
            limit (int) 允许读取的最大正文字节数。prepare 使用 wire.MAX_CONTROL，推理使用配置的 maxInputBytes。

        返回值
            tuple[dict, bytes] 第一个元素是通过版本检查的控制头，第二个元素是尚未解码的正文。

        使用示例
            # 在 main 内使用。假定主管已将一条 infer 消息写入 incoming。
            head, raw = receive(limit=4096)
            assert head["op"] == "infer"
            payload = wire.decode(raw)
        """
        prefix = incoming.read(wire.PREFIX.size)
        if not prefix:
            raise EOFError
        head_size, body_size = wire.sizes(prefix, limit)
        head = wire.parse_header(incoming.read(head_size))
        body = incoming.read(body_size)
        if len(body) != body_size:
            raise EOFError
        return head, body

    def send(header, kind, data=b"", detail="", retire=False):
        """给主管回复一帧并刷新写入流。沿用请求的进程代次和任务身份，防止回复被交给其他尝试。

        输入参数
            header (dict) receive 返回的请求头，必须含 generation、op、task 和 attempt。
            kind (str) SUCCESS、INVALID_INPUT 或 MODEL_ERROR，失败时正文必须为空。
            data (bytes) 已编码的成功结果，默认空字节串。
            detail (str) 可向主管展示的诊断信息，默认空串，最多保留前 400 个字符。
            retire (bool) 是否要求主管回收该代进程，默认 False。

        返回值
            None 将控制头和正文依次写入 outgoing，再刷新缓冲区。

        使用示例
            # 在 main 的预测分支内，head 是 receive 取得的请求头。
            body = wire.encode({"score": 42}, limit=4096)
            send(head, "SUCCESS", data=body)
        """
        control = {k: header[k] for k in ("generation", "op", "task", "attempt")}
        control.update(kind=kind, detail=detail[:400], retire=retire)
        outgoing.write(wire.frame_header(control, len(data)))
        outgoing.write(data)
        outgoing.flush()

    header, raw = receive(wire.MAX_CONTROL)
    if header.get("op") != "prepare":
        return
    generation = header["generation"]
    try:
        import tianshu
        from tianshu_runtime.contract import ModelError, ModelExecutor, OutputError
        options = wire.decode(raw)
        memory_limit = options["memoryLimitBytes"]
        if memory_limit and sys.platform.startswith("linux"):
            import resource
            resource.setrlimit(resource.RLIMIT_AS, (memory_limit, memory_limit))
        executor = ModelExecutor(Path.cwd().resolve(), options["config"])
        contract = wire.encode(executor.contract)
    except Exception as error:
        tb = error.__traceback__
        while tb.tb_next:
            tb = tb.tb_next
        location = Path(tb.tb_frame.f_code.co_filename).resolve()
        platform_error = location.parent in (runtime_root / "tianshu_runtime", runtime_root / "tianshu")
        reason = str(error)[:320] if platform_error else type(error).__name__
        send(header, "MODEL_ERROR", detail="prepare failed: " + reason, retire=True)
        return
    send(header, "SUCCESS", contract)
    while True:
        header, raw = receive(options["maxInputBytes"])
        if header.get("generation") != generation:
            return
        if header.get("op") == "shutdown":
            executor.shutdown()
            send(header, "SUCCESS")
            return
        if header.get("op") != "infer":
            return
        try:
            result = executor.execute(wire.decode(raw))
            try:
                encoded = wire.encode(result, options["maxOutputBytes"])
            except (ValueError, TypeError, UnicodeError, RecursionError) as error:
                raise OutputError("output exceeds the JSON limit or has an invalid encoding") from error
        except wire.InputError as error:
            send(header, "INVALID_INPUT", detail=str(error))
        except (tianshu.ResourceError, OutputError) as error:
            send(header, "MODEL_ERROR", detail=str(error), retire=True)
            return
        except ModelError as error:
            send(header, "MODEL_ERROR", detail=str(error))
        except Exception as error:
            send(header, "MODEL_ERROR", detail="model adapter failed: " + type(error).__name__, retire=True)
            return
        else:
            send(header, "SUCCESS", encoded)


if __name__ == "__main__":
    try:
        main()
    except (BrokenPipeError, EOFError):
        pass
