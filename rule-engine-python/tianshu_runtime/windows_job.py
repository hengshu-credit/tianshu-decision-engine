"""在 Windows 上用 Job Object 约束和回收单个 Worker 的整棵进程树。"""

import ctypes as c
from ctypes import wintypes as w


class BasicLimits(c.Structure):
    """与 Win32 作业基本限制结构对齐，嵌入 ExtendedLimits 的首字段。可按字段名构造，
    未指定的数值由 ctypes 初始化为零。只有 flags 中开启的限制才会应用到作业。

    输入参数
        perProcessTime (int) 单个进程的用户态时间上限，单位为 100 纳秒。
        perJobTime (int) 整个作业的用户态时间上限，单位为 100 纳秒。
        flags (int) 启用哪些资源限制的位掩码，主管使用 0x2000 设置关闭最后句柄时终止作业。
        minWorkingSet (int) 单进程最小工作集字节数。
        maxWorkingSet (int) 单进程最大工作集字节数。
        activeLimit (int) 同时允许的活动进程数上限。
        affinity (int) 作业内进程的处理器亲和性掩码。
        priority (int) 作业内进程的优先级类别。
        scheduling (int) 作业调度优先级类别。

    返回值
        BasicLimits 与系统结构布局一致的实例，仅构造对象不会更改进程限制。

    使用示例
        # Windows 本机内存结构示例，不向系统提交限制。
        from tianshu_runtime.windows_job import BasicLimits

        basic = BasicLimits(flags=0x2000)
        assert basic.activeLimit == 0
    """
    _fields_ = [("perProcessTime", c.c_longlong), ("perJobTime", c.c_longlong), ("flags", w.DWORD),
                ("minWorkingSet", c.c_size_t), ("maxWorkingSet", c.c_size_t), ("activeLimit", w.DWORD),
                ("affinity", c.c_size_t), ("priority", w.DWORD), ("scheduling", w.DWORD)]


class ExtendedLimits(c.Structure):
    """设置 Windows 作业内存上限和读取历史峰值所用的扩展结构。字段顺序与系统调用要求一致，
    按需指定构造字段，其余内存由 ctypes 清零。

    输入参数
        basic (BasicLimits) 作业基本设置，其中 flags 决定内存限制是否生效。
        ioCounters (ctypes.Array[ctypes.c_ulonglong]) 对应系统 I/O 计数的六个无符号长整数槽，通常保持零初始化。
        processMemory (int) 单进程允许提交的最大内存字节数。
        jobMemory (int) 整个作业允许提交的最大内存字节数。
        peakProcessMemory (int) 内核返回的单进程历史峰值提交字节数。
        peakJobMemory (int) 内核返回的整个作业历史峰值提交字节数。

    返回值
        ExtendedLimits 可通过 ctypes.byref 传给设置或查询作业信息接口的结构实例。

    使用示例
        # 仅在 Windows 构造配置示例，不修改实际作业。
        from tianshu_runtime.windows_job import BasicLimits, ExtendedLimits

        limits = ExtendedLimits(basic=BasicLimits(flags=0x2000 | 0x200), jobMemory=512 << 20)
        assert limits.jobMemory == 536870912
    """
    _fields_ = [("basic", BasicLimits), ("ioCounters", c.c_ulonglong * 6), ("processMemory", c.c_size_t),
                ("jobMemory", c.c_size_t), ("peakProcessMemory", c.c_size_t), ("peakJobMemory", c.c_size_t)]


class Accounting(c.Structure):
    """Windows 作业统计的接收缓冲区。通常直接调用 Accounting() 创建全零结构，
    再使用作业查询接口填充实际 CPU 时间与进程数。

    输入参数
        times (ctypes.Array[ctypes.c_longlong]) 四个以 100 纳秒为单位的时间计数，依次为累计用户态、累计内核态及本统计期的两项时间。
        pageFaults (int) 作业内进程累计的缺页次数。
        total (int) 曾加入作业的进程总数。
        active (int) 作业内当前仍在运行的进程数。
        terminated (int) 因达到作业限制而被终止的进程数。

    返回值
        Accounting 供查询接口写入作业统计的 ctypes 结构实例。

    使用示例
        # Windows 上演示时间单位换算，用构造出的计数替代真实作业采样。
        from tianshu_runtime.windows_job import Accounting

        stats = Accounting()
        stats.times[0], stats.times[1] = 2_000_000, 500_000
        cpu_seconds = (stats.times[0] + stats.times[1]) / 10_000_000
        assert cpu_seconds == 0.25
    """
    _fields_ = [("times", c.c_longlong * 4), ("pageFaults", w.DWORD), ("total", w.DWORD),
                ("active", w.DWORD), ("terminated", w.DWORD)]


kernel = c.WinDLL("kernel32", use_last_error=True)


def _api(name, result, *args):
    """为 kernel32 导出函数声明 ctypes 返回和参数类型，避免 64 位句柄被截断。
    应只按真实系统签名配置一次，此操作会修改该函数对象的 restype 和 argtypes。

    输入参数
        name (str) kernel32 中已存在的函数名，区分大小写。
        result (type | None) 返回值的 ctypes 类型，系统函数没有返回值时为 None。
        *args (type) 按 Win32 声明顺序传入的 ctypes 参数类型，无参数时省略。

    返回值
        ctypes._CFuncPtr 已设置调用签名的内核函数对象，函数不存在时抛出 AttributeError。

    使用示例
        # Windows 上绑定只读的进程号查询。
        import os
        from ctypes import wintypes
        from tianshu_runtime.windows_job import _api

        get_pid = _api("GetCurrentProcessId", wintypes.DWORD)
        assert get_pid() == os.getpid()
    """
    fn = getattr(kernel, name)
    fn.restype, fn.argtypes = result, args
    return fn


create = _api("CreateJobObjectW", w.HANDLE, w.LPVOID, w.LPCWSTR)
set_info = _api("SetInformationJobObject", w.BOOL, w.HANDLE, c.c_int, w.LPVOID, w.DWORD)
get_info = _api("QueryInformationJobObject", w.BOOL, w.HANDLE, c.c_int, w.LPVOID, w.DWORD, w.LPVOID)
open_process = _api("OpenProcess", w.HANDLE, w.DWORD, w.BOOL, w.DWORD)
assign = _api("AssignProcessToJobObject", w.BOOL, w.HANDLE, w.HANDLE)
in_job = _api("IsProcessInJob", w.BOOL, w.HANDLE, w.HANDLE, c.POINTER(w.BOOL))
terminate = _api("TerminateJobObject", w.BOOL, w.HANDLE, w.UINT)
close = _api("CloseHandle", w.BOOL, w.HANDLE)
snapshot = _api("CreateToolhelp32Snapshot", w.HANDLE, w.DWORD, w.DWORD)
open_thread = _api("OpenThread", w.HANDLE, w.DWORD, w.BOOL, w.DWORD)
resume_thread = _api("ResumeThread", w.DWORD, w.HANDLE)
get_short_path = _api("GetShortPathNameW", w.DWORD, w.LPCWSTR, w.LPWSTR, w.DWORD)


def short_path(path):
    """查询实际存在的 Windows 文件或目录的短路径。先获取缓冲区大小再读取，调用方应准备原路径作为后备。

    输入参数
        path (str) 传给 GetShortPathNameW 的现有文件或目录路径。

    返回值
        str | None 系统返回的可用路径，查询失败或缓冲区不足时为 None。

    使用示例
        # 仅适用于 Windows。
        import sys
        from tianshu_runtime.windows_job import short_path

        executable = short_path(sys.executable) or sys.executable
    """
    size = get_short_path(path, None, 0)
    if not size:
        return None
    value = c.create_unicode_buffer(size)
    written = get_short_path(path, value, size)
    return value.value if 0 < written < size else None


class ThreadEntry(c.Structure):
    """表示 Win32 线程快照中的单条记录。默认各字段清零，枚举前须将 size 设置为当前结构的字节数。
    主管根据 process 查找本次创建的挂起进程，再用 thread 打开对应的主线程。

    输入参数
        size (int) 结构体的字节大小，枚举前使用 ctypes.sizeof 计算。
        usage (int) 系统保留的使用计数字段，默认零。
        thread (int) 快照中线程的系统标识。
        process (int) 该线程所属进程的 PID。
        priority (int) 线程的基础优先级。
        delta (int) 保留的优先级调整字段，默认零。
        flags (int) 系统保留标志，默认零。

    返回值
        ThreadEntry 可由线程快照枚举函数直接填充的结构实例。

    使用示例
        # Windows 线程枚举前初始化接收缓冲区。
        import ctypes
        from tianshu_runtime.windows_job import ThreadEntry

        entry = ThreadEntry(size=ctypes.sizeof(ThreadEntry))
        assert entry.size == ctypes.sizeof(entry)
    """
    _fields_ = [("size", w.DWORD), ("usage", w.DWORD), ("thread", w.DWORD), ("process", w.DWORD),
                ("priority", w.LONG), ("delta", w.LONG), ("flags", w.DWORD)]


thread_first = _api("Thread32First", w.BOOL, w.HANDLE, c.POINTER(ThreadEntry))
thread_next = _api("Thread32Next", w.BOOL, w.HANDLE, c.POINTER(ThreadEntry))


def resume_main_thread(pid):
    """仅用于主管刚刚挂起启动、还只有主线程的 Windows 子进程。先分配到专属作业再恢复主线程。
    系统调用失败或目标线程不存在时抛出 OSError，取得的线程及快照句柄会在退出时释放。

    输入参数
        pid (int) 当前启动器以 CREATE_SUSPENDED 创建的 Worker 进程 PID。

    返回值
        None 恢复目标线程，使该子进程开始执行启动代码。

    使用示例
        from tianshu_runtime.windows_job import resume_main_thread

        # 仅限 Windows 启动器。process 是本次专门创建的挂起 Worker，job 已接管其进程树。
        # 恢复后子进程将实际运行，外层维护任务负责其最终回收。
        if job.owns(process.pid):
            resume_main_thread(process.pid)
    """
    # asyncio closes CreateProcess's primary thread handle. A suspended new process has one thread.
    threads = snapshot(0x4, 0)  # TH32CS_SNAPTHREAD
    if threads == c.c_void_p(-1).value:
        raise c.WinError(c.get_last_error())
    try:
        entry = ThreadEntry()
        entry.size = c.sizeof(entry)
        present = thread_first(threads, c.byref(entry))
        while present:
            if entry.process == pid:
                thread = checked(open_thread(0x2, False, entry.thread))  # THREAD_SUSPEND_RESUME
                try:
                    if resume_thread(thread) == 0xffffffff:
                        raise c.WinError(c.get_last_error())
                finally:
                    close(thread)
                return
            present = thread_next(threads, c.byref(entry))
        raise OSError("suspended worker thread missing")
    finally:
        close(threads)


def checked(value):
    """检查以零表示失败的 Win32 调用结果。失败时根据当前线程保存的错误码抛出 OSError。
    对使用其他失败标记的函数，例如线程快照创建，需按各自协议单独判断。

    输入参数
        value (int | bool | None) 系统调用返回的句柄或成功标记。

    返回值
        int | bool 成功时原样返回非零的调用结果，不接管句柄所有权。

    使用示例
        # Windows 上读取当前进程号，示例不打开或关闭任何句柄。
        from ctypes import wintypes
        from tianshu_runtime.windows_job import _api, checked

        pid = checked(_api("GetCurrentProcessId", wintypes.DWORD)())
    """
    if not value:
        raise c.WinError(c.get_last_error())
    return value


class WindowsJob:
    """为一代 Windows Worker 建立专属 Job Object，覆盖启动器、解释器及其派生进程。
    先在挂起状态完成分配，正常退出后再关闭。关闭最后一个句柄也会终止仍留在作业中的进程。

    输入参数
        pid (int) 主管刚以挂起方式创建、尚未运行用户代码的 Worker 启动进程 PID。
        memory_limit (int) 作业内全部进程共享的内存提交上限，单位为字节，零表示不追加该上限。

    返回值
        WindowsJob 持有专属作业句柄并提供归属检查、资源统计和整树回收的实例。

    使用示例
        # 仅在 Windows 使用。示例只管理新建的空操作子进程，不接触已有进程。
        import subprocess
        import sys
        from tianshu_runtime.windows_job import WindowsJob, resume_main_thread

        flags = subprocess.CREATE_NO_WINDOW | 0x00000004  # CREATE_SUSPENDED
        with subprocess.Popen([sys.executable, "-I", "-c", "pass"], creationflags=flags) as child:
            job = None
            try:
                job = WindowsJob(child.pid, memory_limit=0)
                assert job.owns(child.pid)
                resume_main_thread(child.pid)
                child.wait(timeout=5)
            finally:
                if job is not None:
                    job.close()
                if child.poll() is None:
                    child.kill()
    """
    def __init__(self, pid, memory_limit):
        """创建带关闭终止标记的 Windows 作业，按需设置整个作业的内存限制，再分配尚未运行的子进程。
        初始化出错时关闭已取得的句柄并传播系统异常，启动方仍须清理未成功接管的子进程。

        输入参数
            pid (int) 主管刚以挂起方式创建、尚未运行用户代码的 Worker 启动进程 PID。
            memory_limit (int) 作业内全部进程共享的内存提交上限，单位为字节，零表示不追加该上限。

        返回值
            None 将作业句柄保存在实例中，主线程仍保持挂起，需由启动器恢复。

        使用示例
            from tianshu_runtime.windows_job import WindowsJob

            # Windows 启动器已有一个以 CREATE_SUSPENDED 创建的专用测试子进程 child。
            # 本例只测试挂接，退出时终止该测试进程，不传入正在服务的进程 PID。
            try:
                job = WindowsJob(child.pid, memory_limit=512 << 20)
                try:
                    assert job.owns(child.pid)
                finally:
                    job.close()
            finally:
                if child.poll() is None:
                    child.kill()
                child.wait()
        """
        self.handle = checked(create(None, None))
        try:
            limits = ExtendedLimits()
            limits.basic.flags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            if memory_limit:
                limits.basic.flags |= 0x200  # JOB_OBJECT_LIMIT_JOB_MEMORY
                limits.jobMemory = memory_limit
            checked(set_info(self.handle, 9, c.byref(limits), c.sizeof(limits)))
            process = checked(open_process(0x101, False, pid))  # SET_QUOTA | TERMINATE
            try:
                checked(assign(self.handle, process))
            finally:
                close(process)
        except BaseException:
            close(self.handle)
            raise

    def kill(self):
        """请求操作系统终止当前作业的全部进程，失败时抛出 OSError。
        调用成功只表示已发起终止，释放资源前仍需等待 active 返回零。

        输入参数
            无

        返回值
            None 对整个作业发出终止请求，保留作业句柄供后续检查。

        使用示例
            import asyncio

            # 仅在 Windows 的异步清理阶段调用。job 属于已停止接收请求的独立 Worker。
            job.kill()
            while job.active():
                await asyncio.sleep(0.02)
            job.close()
        """
        checked(terminate(self.handle, 1))

    def owns(self, pid):
        """在向解释器共享套接字前核对 PID 是否仍属于本作业，进程不存在或无法打开时可能抛出 OSError。

        输入参数
            pid (int) Worker 启动阶段上报的真实解释器 PID。

        返回值
            bool 对应进程属于此作业时为 True，查询所用的进程句柄会自动关闭。

        使用示例
            # Windows 启动器中，job 是当前 WindowsJob，pid 来自本代 Worker 的私有 PID 文件。
            if not job.owns(pid):
                raise RuntimeError("worker outside current job")
        """
        process = checked(open_process(0x1000, False, pid))
        try:
            contained = w.BOOL()
            checked(in_job(process, self.handle, c.byref(contained)))
            return bool(contained.value)
        finally:
            close(process)

    def active(self):
        """读取 Windows 作业中尚未退出的进程数量，包含启动器派生的子进程。查询失败时抛出 OSError。

        输入参数
            无

        返回值
            int 仍活动的作业成员数，为零时可完成正常回收。

        使用示例
            # Windows 清理流程内，job 已请求停止且仍持有有效句柄。
            remaining = job.active()
            print("待退出进程数", remaining)
        """
        info = Accounting()
        checked(get_info(self.handle, 1, c.byref(info), c.sizeof(info), None))
        return info.active

    def usage(self):
        """在作业句柄有效时查询全部成员的累计 CPU 时间和峰值内存提交量。内核查询失败会抛出 OSError。

        输入参数
            无

        返回值
            dict[str, int | float] cpuSeconds 为用户态与内核态合计秒数，sumPeakJobCommitBytes 为本作业历史峰值提交字节数。

        使用示例
            # Windows 节点上，job 是当前 Worker 的有效 WindowsJob。
            sample = job.usage()
            peak_mib = sample["sumPeakJobCommitBytes"] / (1 << 20)
        """
        cpu = Accounting()
        memory = ExtendedLimits()
        checked(get_info(self.handle, 1, c.byref(cpu), c.sizeof(cpu), None))
        checked(get_info(self.handle, 9, c.byref(memory), c.sizeof(memory), None))
        return {"cpuSeconds": (cpu.times[0] + cpu.times[1]) / 10_000_000,
                "sumPeakJobCommitBytes": memory.peakJobMemory}

    def close(self):
        """释放 Windows 作业句柄，只可由持有者调用一次。
        若关闭的是最后一个句柄，系统还会终止作业内的残留进程。关闭失败时抛出 OSError。

        输入参数
            无

        返回值
            None 释放内核句柄，之后不能再调用该实例的查询或终止方法。

        使用示例
            # Windows 上，job 为当前维护任务独占的作业，子进程已停止。
            if job.active() == 0:
                job.close()
        """
        checked(close(self.handle))
