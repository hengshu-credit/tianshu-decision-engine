"""Own a Windows Job Object for the worker and all descendants."""

import ctypes as c
from ctypes import wintypes as w


class BasicLimits(c.Structure):
    _fields_ = [("perProcessTime", c.c_longlong), ("perJobTime", c.c_longlong), ("flags", w.DWORD),
                ("minWorkingSet", c.c_size_t), ("maxWorkingSet", c.c_size_t), ("activeLimit", w.DWORD),
                ("affinity", c.c_size_t), ("priority", w.DWORD), ("scheduling", w.DWORD)]


class ExtendedLimits(c.Structure):
    _fields_ = [("basic", BasicLimits), ("ioCounters", c.c_ulonglong * 6), ("processMemory", c.c_size_t),
                ("jobMemory", c.c_size_t), ("peakProcessMemory", c.c_size_t), ("peakJobMemory", c.c_size_t)]


class Accounting(c.Structure):
    _fields_ = [("times", c.c_longlong * 4), ("pageFaults", w.DWORD), ("total", w.DWORD),
                ("active", w.DWORD), ("terminated", w.DWORD)]


kernel = c.WinDLL("kernel32", use_last_error=True)


def _api(name, result, *args):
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
    size = get_short_path(path, None, 0)
    if not size:
        return None
    value = c.create_unicode_buffer(size)
    written = get_short_path(path, value, size)
    return value.value if 0 < written < size else None


class ThreadEntry(c.Structure):
    _fields_ = [("size", w.DWORD), ("usage", w.DWORD), ("thread", w.DWORD), ("process", w.DWORD),
                ("priority", w.LONG), ("delta", w.LONG), ("flags", w.DWORD)]


thread_first = _api("Thread32First", w.BOOL, w.HANDLE, c.POINTER(ThreadEntry))
thread_next = _api("Thread32Next", w.BOOL, w.HANDLE, c.POINTER(ThreadEntry))


def resume_main_thread(pid):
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
    if not value:
        raise c.WinError(c.get_last_error())
    return value


class WindowsJob:
    def __init__(self, pid, memory_limit):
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
        checked(terminate(self.handle, 1))

    def owns(self, pid):
        process = checked(open_process(0x1000, False, pid))
        try:
            contained = w.BOOL()
            checked(in_job(process, self.handle, c.byref(contained)))
            return bool(contained.value)
        finally:
            close(process)

    def active(self):
        info = Accounting()
        checked(get_info(self.handle, 1, c.byref(info), c.sizeof(info), None))
        return info.active

    def usage(self):
        cpu = Accounting()
        memory = ExtendedLimits()
        checked(get_info(self.handle, 1, c.byref(cpu), c.sizeof(cpu), None))
        checked(get_info(self.handle, 9, c.byref(memory), c.sizeof(memory), None))
        return {"cpuSeconds": (cpu.times[0] + cpu.times[1]) / 10_000_000,
                "sumPeakJobCommitBytes": memory.peakJobMemory}

    def close(self):
        checked(close(self.handle))
