"""A Windows Job Object that owns the agent's process tree (ctypes only).

On POSIX the proxy starts the agent in its own session and signals that process
group. Windows has nothing that survives a hard kill of the proxy: the IDE stops
an ACP process with ``TerminateProcess``, no handler runs, and the agent plus
every tool it started would live on. So the proxy puts the agent in a Job Object
created with ``JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE``. Only the proxy holds the
(non-inheritable) job handle, so when the proxy exits for any reason the kernel
closes it and terminates every process in the job.

The agent is created suspended, assigned to the job and only then resumed, so no
process it starts can escape the job. Processes the agent starts join the job
automatically; nested jobs (the MCP SDK puts its servers in their own) work on
Windows 8 and later. It is also created in its own console process group
(``CREATE_NEW_PROCESS_GROUP``, the counterpart of POSIX's new session), so a
Ctrl+Break or Ctrl+C aimed at the proxy never reaches it: the proxy stops it.

Once the proxy closes the agent's stdin (the chat is ending), the agent may still
be saving its state: the built-in agent stores chat memory after stdin EOF, and
the IDE kills the proxy moments later. On POSIX the agent, in its own session,
outlives that kill. Here :meth:`AgentJob.hand_over` gives the agent a handle to
its own job at that point, so the job (and kill-on-close) now ends when the last
of the proxy and the agent exits: the agent finishes, and whatever it left
running dies with it. While the chat is live only the proxy holds the job.

Everything here is plain ctypes because the proxy bundle ships no pywin32. The
Win32 calls go through an ``api`` object so the logic can be tested with a fake
on any platform; the real bindings are created only on Windows.
"""

from __future__ import annotations

import ctypes
import sys
import threading
from typing import Any, Callable, Optional

__all__ = [
    "CREATE_NEW_PROCESS_GROUP",
    "CREATE_SUSPENDED",
    "JOBOBJECT_BASIC_LIMIT_INFORMATION",
    "JOBOBJECT_EXTENDED_LIMIT_INFORMATION",
    "JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE",
    "AgentJob",
    "THREADENTRY32",
]

#: ``CreateProcess`` flag: the primary thread starts suspended.
CREATE_SUSPENDED = 0x00000004
#: ``CreateProcess`` flag: the child roots a new console process group, so a
#: console control event sent to the parent's group does not reach it (and it
#: ignores Ctrl+C). ``subprocess.CREATE_NEW_PROCESS_GROUP`` exists only on Windows.
CREATE_NEW_PROCESS_GROUP = 0x00000200
JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000
#: ``JOBOBJECTINFOCLASS`` value of ``JobObjectExtendedLimitInformation``.
JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS = 9
PROCESS_TERMINATE = 0x0001
PROCESS_DUP_HANDLE = 0x0040
PROCESS_SET_QUOTA = 0x0100
PROCESS_SUSPEND_RESUME = 0x0800
THREAD_SUSPEND_RESUME = 0x0002
TH32CS_SNAPTHREAD = 0x00000004
#: ``INVALID_HANDLE_VALUE`` as a ``c_void_p`` restype returns it (unsigned).
INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value
#: ``ResumeThread`` failure value, ``(DWORD)-1``.
RESUME_THREAD_FAILED = 0xFFFFFFFF
#: Exit status of processes the job terminates (``Popen.kill`` uses 1 too).
JOB_EXIT_CODE = 1
#: ``DuplicateHandle`` option: the copy has the same access as the source.
DUPLICATE_SAME_ACCESS = 0x00000002

_HANDLE = ctypes.c_void_p
_DWORD = ctypes.c_uint32
_BOOL = ctypes.c_int
_NTSTATUS = ctypes.c_int32


class IO_COUNTERS(ctypes.Structure):
    _fields_ = [
        ("ReadOperationCount", ctypes.c_uint64),
        ("WriteOperationCount", ctypes.c_uint64),
        ("OtherOperationCount", ctypes.c_uint64),
        ("ReadTransferCount", ctypes.c_uint64),
        ("WriteTransferCount", ctypes.c_uint64),
        ("OtherTransferCount", ctypes.c_uint64),
    ]


class JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("PerProcessUserTimeLimit", ctypes.c_int64),  # LARGE_INTEGER
        ("PerJobUserTimeLimit", ctypes.c_int64),  # LARGE_INTEGER
        ("LimitFlags", _DWORD),
        ("MinimumWorkingSetSize", ctypes.c_size_t),  # SIZE_T
        ("MaximumWorkingSetSize", ctypes.c_size_t),  # SIZE_T
        ("ActiveProcessLimit", _DWORD),
        ("Affinity", ctypes.c_size_t),  # ULONG_PTR
        ("PriorityClass", _DWORD),
        ("SchedulingClass", _DWORD),
    ]


class JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("BasicLimitInformation", JOBOBJECT_BASIC_LIMIT_INFORMATION),
        ("IoInfo", IO_COUNTERS),
        ("ProcessMemoryLimit", ctypes.c_size_t),
        ("JobMemoryLimit", ctypes.c_size_t),
        ("PeakProcessMemoryUsed", ctypes.c_size_t),
        ("PeakJobMemoryUsed", ctypes.c_size_t),
    ]


class THREADENTRY32(ctypes.Structure):
    _fields_ = [
        ("dwSize", _DWORD),
        ("cntUsage", _DWORD),
        ("th32ThreadID", _DWORD),
        ("th32OwnerProcessID", _DWORD),
        ("tpBasePri", ctypes.c_int32),
        ("tpDeltaPri", ctypes.c_int32),
        ("dwFlags", _DWORD),
    ]


class Win32Api:
    """The Win32 functions the job needs, with exact ctypes prototypes.

    Every handle travels as a pointer-sized ``c_void_p`` (a default ``int``
    restype would truncate 64-bit handles). The library objects are private to
    this class, so setting prototypes never affects other ctypes users.
    """

    def __init__(self) -> None:
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)  # type: ignore[attr-defined]
        ntdll = ctypes.WinDLL("ntdll", use_last_error=True)  # type: ignore[attr-defined]

        def bind(library: Any, name: str, restype: Any, *argtypes: Any) -> Any:
            function = getattr(library, name)
            function.restype = restype
            function.argtypes = argtypes
            return function

        self.CreateJobObjectW = bind(kernel32, "CreateJobObjectW", _HANDLE, ctypes.c_void_p, ctypes.c_wchar_p)
        self.SetInformationJobObject = bind(
            kernel32, "SetInformationJobObject", _BOOL, _HANDLE, ctypes.c_int, ctypes.c_void_p, _DWORD
        )
        self.AssignProcessToJobObject = bind(kernel32, "AssignProcessToJobObject", _BOOL, _HANDLE, _HANDLE)
        self.TerminateJobObject = bind(kernel32, "TerminateJobObject", _BOOL, _HANDLE, ctypes.c_uint)
        self.OpenProcess = bind(kernel32, "OpenProcess", _HANDLE, _DWORD, _BOOL, _DWORD)
        self.CloseHandle = bind(kernel32, "CloseHandle", _BOOL, _HANDLE)
        self.CreateToolhelp32Snapshot = bind(kernel32, "CreateToolhelp32Snapshot", _HANDLE, _DWORD, _DWORD)
        self.Thread32First = bind(kernel32, "Thread32First", _BOOL, _HANDLE, ctypes.POINTER(THREADENTRY32))
        self.Thread32Next = bind(kernel32, "Thread32Next", _BOOL, _HANDLE, ctypes.POINTER(THREADENTRY32))
        self.OpenThread = bind(kernel32, "OpenThread", _HANDLE, _DWORD, _BOOL, _DWORD)
        self.ResumeThread = bind(kernel32, "ResumeThread", _DWORD, _HANDLE)
        self.GetCurrentProcess = bind(kernel32, "GetCurrentProcess", _HANDLE)
        self.DuplicateHandle = bind(
            kernel32, "DuplicateHandle", _BOOL,
            _HANDLE, _HANDLE, _HANDLE, ctypes.POINTER(_HANDLE), _DWORD, _BOOL, _DWORD,
        )
        # Undocumented but exported since Windows XP (psutil resumes processes
        # with it); the documented thread route below is the fallback.
        try:
            self.NtResumeProcess = bind(ntdll, "NtResumeProcess", _NTSTATUS, _HANDLE)
        except AttributeError:
            self.NtResumeProcess = None
        self.get_last_error = ctypes.get_last_error  # type: ignore[attr-defined]


def _describe(api: Any, code: Optional[int] = None) -> str:
    """``[WinError n] message`` for the calling thread's last error."""
    if code is None:
        code = api.get_last_error()
    format_error = getattr(ctypes, "FormatError", None)
    message = format_error(code).strip() if format_error is not None else "Windows error"
    return f"[WinError {code}] {message}"


def _stderr(message: str) -> None:
    print(message, file=sys.stderr)


def _resume_threads(api: Any, pid: int) -> bool:
    """Resume every thread of ``pid`` (a new suspended process has one)."""
    snapshot = api.CreateToolhelp32Snapshot(TH32CS_SNAPTHREAD, 0)
    if not snapshot or snapshot == INVALID_HANDLE_VALUE:
        return False
    resumed = False
    try:
        entry = THREADENTRY32()
        entry.dwSize = ctypes.sizeof(THREADENTRY32)
        more = api.Thread32First(snapshot, ctypes.byref(entry))
        while more:
            if entry.th32OwnerProcessID == pid:
                thread = api.OpenThread(THREAD_SUSPEND_RESUME, False, entry.th32ThreadID)
                if thread:
                    try:
                        if api.ResumeThread(thread) != RESUME_THREAD_FAILED:
                            resumed = True
                    finally:
                        api.CloseHandle(thread)
            entry.dwSize = ctypes.sizeof(THREADENTRY32)
            more = api.Thread32Next(snapshot, ctypes.byref(entry))
    finally:
        api.CloseHandle(snapshot)
    return resumed


def resume_process(api: Any, process: Any, pid: int) -> None:
    """Resume a process created with ``CREATE_SUSPENDED``; raise ``OSError`` if it stays frozen."""
    if api.NtResumeProcess is not None:
        status = api.NtResumeProcess(process)
        if status >= 0:  # NT_SUCCESS
            return
        first = f"NtResumeProcess returned {status & 0xFFFFFFFF:#010x}"
    else:
        first = "NtResumeProcess is unavailable"
    if _resume_threads(api, pid):
        return
    raise OSError(f"cannot resume the agent process {pid}: {first}, and its thread could not be resumed")


class AgentJob:
    """A kill-on-close Job Object owning one agent's process tree.

    ``terminate`` and ``close`` may race (a stale-session stop on a timer thread
    and the forwarder's stop): the handle is used and released under one lock,
    so it is never used after it was closed.
    """

    def __init__(self, handle: Any, api: Any, diagnostics: Callable[[str], None]) -> None:
        self._handle = handle
        self._api = api
        self._diagnostics = diagnostics
        self._lock = threading.Lock()
        self._handed_over = False

    @classmethod
    def create(
        cls,
        diagnostics: Optional[Callable[[str], None]] = None,
        *,
        api: Any = None,
    ) -> Optional["AgentJob"]:
        """A new job, or ``None`` (with one diagnostic) when Windows refuses it."""
        diag = diagnostics or _stderr
        try:
            api = api if api is not None else Win32Api()
        except (AttributeError, OSError) as error:
            diag(f"proxy: Windows Job Objects are unavailable ({error}); the agent can outlive a killed proxy")
            return None
        handle = api.CreateJobObjectW(None, None)
        if not handle:
            diag(f"proxy: cannot create a Job Object for the agent ({_describe(api)}); "
                 "the agent can outlive a killed proxy")
            return None
        info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        if not api.SetInformationJobObject(
            handle, JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS, ctypes.byref(info), ctypes.sizeof(info)
        ):
            error = _describe(api)
            api.CloseHandle(handle)
            diag(f"proxy: cannot make the agent's Job Object kill on close ({error}); "
                 "the agent can outlive a killed proxy")
            return None
        return cls(handle, api, diag)

    @property
    def closed(self) -> bool:
        with self._lock:
            return self._handle is None

    def adopt(self, pid: int, *, resume: bool) -> bool:
        """Put process ``pid`` in the job; resume it when it was created suspended.

        Returns whether it joined the job. A failed assignment is logged and the
        agent runs without the job (as before this module existed). A suspended
        process that cannot be resumed raises ``OSError``: the caller stops it
        rather than leave a chat that never answers.
        """
        api = self._api
        access = PROCESS_SET_QUOTA | PROCESS_TERMINATE | (PROCESS_SUSPEND_RESUME if resume else 0)
        process = api.OpenProcess(access, False, pid)
        if not process:
            error = _describe(api)
            if resume:
                raise OSError(f"cannot open the suspended agent process {pid}: {error}")
            self._diagnostics(f"proxy: cannot put the agent in a Job Object ({error}); "
                              "it can outlive a killed proxy")
            return False
        try:
            with self._lock:
                assigned = self._handle is not None and bool(
                    api.AssignProcessToJobObject(self._handle, process)
                )
                error = None if assigned else _describe(api)
            if not assigned:
                self._diagnostics(f"proxy: cannot put the agent in a Job Object ({error}); "
                                  "it can outlive a killed proxy")
            if resume:
                resume_process(api, process, pid)
            return assigned
        finally:
            api.CloseHandle(process)

    def hand_over(self, pid: int) -> bool:
        """Let process ``pid`` (the agent) keep the job open for as long as it runs.

        Duplicates the job handle into the agent (not inheritable, so the tools
        it starts never hold it). From then on the job, and kill-on-close, ends
        when the last of the proxy and the agent exits: a proxy killed while the
        agent finishes its work no longer kills the agent, and whatever the
        agent leaves running still dies when it exits. The proxy's own handle is
        kept, so :meth:`terminate` still ends the whole tree. Returns whether the
        agent holds the job (again ``True`` once it does); a failure is logged
        and leaves the job as it was.
        """
        with self._lock:
            if self._handle is None:
                return False
            if self._handed_over:
                return True
            api = self._api
            target = api.OpenProcess(PROCESS_DUP_HANDLE, False, pid)
            if not target:
                error: Optional[str] = _describe(api)
            else:
                try:
                    duplicate = _HANDLE()
                    copied = api.DuplicateHandle(
                        api.GetCurrentProcess(), self._handle, target, ctypes.byref(duplicate),
                        0, False, DUPLICATE_SAME_ACCESS,
                    )
                    error = None if copied else _describe(api)
                finally:
                    api.CloseHandle(target)
            self._handed_over = error is None
        if error is not None:
            self._diagnostics(f"proxy: cannot hand the agent's Job Object to the agent ({error}); "
                              "killing the proxy now also ends the agent at once")
            return False
        return True

    def terminate(self) -> bool:
        """Terminate every process in the job now; ``False`` if it could not."""
        with self._lock:
            if self._handle is None:
                return False
            if self._api.TerminateJobObject(self._handle, JOB_EXIT_CODE):
                return True
            error = _describe(self._api)
        self._diagnostics(f"proxy: cannot terminate the agent's Job Object ({error})")
        return False

    def close(self) -> None:
        """Close the job handle; kill-on-close ends any process still in it."""
        with self._lock:
            handle, self._handle = self._handle, None
            if handle is not None:
                self._api.CloseHandle(handle)
