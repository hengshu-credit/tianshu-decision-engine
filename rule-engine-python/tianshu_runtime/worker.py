"""由冻结环境中的 CPython 执行。仅子进程导入模型，在专用套接字上依次处理准备、预测与关闭消息。"""

import os
import socket
import struct
import sys
from pathlib import Path


def main():
    """主管启动进程时通过命令行传入套接字描述符，Windows 则传入用于交换真实进程号的文件路径。
    按首帧选项设置资源限制并加载模型，回传契约后逐条执行预测。收到关闭请求、代次不符或需退役的错误时退出。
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
        """从私有通道读取一帧，先检查头部长度和正文上限 limit（字节），再返回解析后的控制头与原始正文。
        通道关闭或正文提前结束时抛出 EOFError，避免将不完整结果交给模型。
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
        """复用请求 header 中的进程代次、操作和任务身份，将结果码 kind、正文 data、诊断 detail 和退役标志 retire 写入响应。
        诊断最多保留 400 个字符，每次写完立即刷新，供主管决定交付结果或替换进程。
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
