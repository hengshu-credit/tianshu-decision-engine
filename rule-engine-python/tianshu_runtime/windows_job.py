"""在 Windows 上用 Job Object 约束和回收单个 Worker 的整棵进程树。"""

import ctypes as c
from ctypes import wintypes as w


class BasicLimits(c.Structure):
    """对应 Win32 作业基本限制的内存布局。作为 ExtendedLimits 的首字段传入内核，flags 决定哪些限制生效。"""
    _fields_ = [("perProcessTime", c.c_longlong), ("perJobTime", c.c_longlong), ("flags", w.DWORD),
                ("minWorkingSet", c.c_size_t), ("maxWorkingSet", c.c_size_t), ("activeLimit", w.DWORD),
                ("affinity", c.c_size_t), ("priority", w.DWORD), ("scheduling", w.DWORD)]


class ExtendedLimits(c.Structure):
    """为作业设置进程树内存上限或读取峰值时传给内核的扩展结构，jobMemory 与 peakJobMemory 均以字节计。"""
    _fields_ = [("basic", BasicLimits), ("ioCounters", c.c_ulonglong * 6), ("processMemory", c.c_size_t),
                ("jobMemory", c.c_size_t), ("peakProcessMemory", c.c_size_t), ("peakJobMemory", c.c_size_t)]


class Accounting(c.Structure):
    """接收内核返回的作业统计。times 前两项为累计用户态和内核态时间（每单位 100 纳秒），active 是尚未退出的进程数。"""
    _fields_ = [("times", c.c_longlong * 4), ("pageFaults", w.DWORD), ("total", w.DWORD),
                ("active", w.DWORD), ("terminated", w.DWORD)]


kernel = c.WinDLL("kernel32", use_last_error=True)


def _api(name, result, *args):
    """按 name 取得 kernel32 函数，使用 result 和 args 声明 ctypes 返回与参数类型，返回可直接调用的函数，避免句柄截断。"""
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
    """启动器传入已有文件或目录的 Windows 路径 path。返回系统提供的短路径字符串，调用失败或缓冲区不足时返回 None 供回退。"""
    size = get_short_path(path, None, 0)
    if not size:
        return None
    value = c.create_unicode_buffer(size)
    written = get_short_path(path, value, size)
    return value.value if 0 < written < size else None


class ThreadEntry(c.Structure):
    """接收系统线程快照中的单条记录。枚举前须填写 size，随后用 process 匹配目标进程并按 thread 打开线程。"""
    _fields_ = [("size", w.DWORD), ("usage", w.DWORD), ("thread", w.DWORD), ("process", w.DWORD),
                ("priority", w.LONG), ("delta", w.LONG), ("flags", w.DWORD)]


thread_first = _api("Thread32First", w.BOOL, w.HANDLE, c.POINTER(ThreadEntry))
thread_next = _api("Thread32Next", w.BOOL, w.HANDLE, c.POINTER(ThreadEntry))


def resume_main_thread(pid):
    """将新建进程纳入 Job 后，按 pid 在快照中查找并恢复其挂起的主线程。函数自行释放句柄，找不到线程或系统调用失败时抛出 OSError。"""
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
    """供以零表示失败的 Win32 调用使用。原样返回成功值 value，失败时根据线程保存的错误码抛出系统异常。"""
    if not value:
        raise c.WinError(c.get_last_error())
    return value


class WindowsJob:
    """每代 Worker 持有一个作业句柄，跟踪启动器、实际解释器及其子进程。回收时终止整个作业，确认活动进程归零后关闭句柄。"""
    def __init__(self, pid, memory_limit):
        """在恢复主线程前把挂起的进程 pid 加入新作业。memory_limit 为整个作业的内存字节上限，零表示不额外设限。
        设置最后一个句柄关闭时终止进程树的标志，初始化失败会释放已取得的句柄。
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
        """请求系统终止当前作业内全部进程。调用后由上层通过 active 等待实际退出，再释放句柄。"""
        checked(terminate(self.handle, 1))

    def owns(self, pid):
        """在共享套接字前查询 pid 对应进程是否属于本作业。返回布尔值，无法打开或查询该进程时抛出系统异常。"""
        process = checked(open_process(0x1000, False, pid))
        try:
            contained = w.BOOL()
            checked(in_job(process, self.handle, c.byref(contained)))
            return bool(contained.value)
        finally:
            close(process)

    def active(self):
        """清理期间查询本作业仍在运行的进程数，包括 Worker 派生的子进程。返回零时可结束等待。"""
        info = Accounting()
        checked(get_info(self.handle, 1, c.byref(info), c.sizeof(info), None))
        return info.active

    def usage(self):
        """监控采样时返回整个作业的累计 CPU 秒数和历史峰值内存提交字节数，后者用于跨 Worker 汇总。"""
        cpu = Accounting()
        memory = ExtendedLimits()
        checked(get_info(self.handle, 1, c.byref(cpu), c.sizeof(cpu), None))
        checked(get_info(self.handle, 9, c.byref(memory), c.sizeof(memory), None))
        return {"cpuSeconds": (cpu.times[0] + cpu.times[1]) / 10_000_000,
                "sumPeakJobCommitBytes": memory.peakJobMemory}

    def close(self):
        """等进程树退出后调用一次，释放持有的作业句柄。若仍有成员且这是最后一个句柄，系统会同时终止它们。"""
        checked(close(self.handle))
