"""The Windows Job Object that owns the agent's process tree (``win_job``).

Two layers:

* the logic, on every platform: ``AgentJob`` against a fake Win32 API, and
  ``ProxyProcess(windows=True)`` against a fake ``Popen`` and a fake job (its
  own console process group, start suspended, adopt, resume, a failed
  assignment, a frozen child, the hand-over to the agent when its stdin closes,
  the stop that gives the agent its grace period and then terminates the job);
* the real thing, on Windows only: the agent and the process it started die
  when the proxy is killed with ``TerminateProcess`` (what the IDE does) during
  a live chat, and a suspended start really resumes inside the proxy's job.
"""

from __future__ import annotations

import ctypes
import json
import os
import subprocess
import sys
import threading
import time

import pytest

from conftest import (  # type: ignore[import-not-found]
    COMPONENT_DIR,
    IS_WINDOWS,
    ProcessWatch,
    fixture_path,
    python_digest,
    read_line,
)

from telemetry_acp_proxy import win_job
from telemetry_acp_proxy.forwarder import AcpForwarder
from telemetry_acp_proxy.lifecycle import WINDOWS_ENV_ALLOWLIST, ProxyProcess, ProxyState
from telemetry_acp_proxy.observe import Observer
from telemetry_acp_proxy.win_job import (
    CREATE_NEW_PROCESS_GROUP,
    CREATE_SUSPENDED,
    JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    JOBOBJECT_BASIC_LIMIT_INFORMATION,
    JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
    THREADENTRY32,
    AgentJob,
)

windows_only = pytest.mark.skipif(not IS_WINDOWS, reason="Job Objects exist on Windows only")


# ---------------------------------------------------------------------------
# Structure layouts (they are handed to the kernel as raw memory)
# ---------------------------------------------------------------------------


@pytest.mark.skipif(ctypes.sizeof(ctypes.c_void_p) != 8, reason="64-bit layout")
def test_structures_have_the_win64_sizes():
    assert ctypes.sizeof(JOBOBJECT_BASIC_LIMIT_INFORMATION) == 64
    assert ctypes.sizeof(JOBOBJECT_EXTENDED_LIMIT_INFORMATION) == 144
    assert JOBOBJECT_BASIC_LIMIT_INFORMATION.LimitFlags.offset == 16
    assert JOBOBJECT_EXTENDED_LIMIT_INFORMATION.IoInfo.offset == 64
    assert ctypes.sizeof(THREADENTRY32) == 28


def test_the_win32_bindings_declare_exact_prototypes(monkeypatch):
    # The real kernel32 exists on Windows only; a stand-in DLL records what
    # Win32Api declares, so a wrong prototype fails here on every OS.
    class FakeFunction:
        restype = argtypes = "unset"

    class FakeDll:
        def __init__(self, name, use_last_error=False) -> None:
            self.functions: dict = {}

        def __getattr__(self, name):
            if name.startswith("__"):
                raise AttributeError(name)
            return self.functions.setdefault(name, FakeFunction())

    monkeypatch.setattr(ctypes, "WinDLL", FakeDll, raising=False)
    monkeypatch.setattr(ctypes, "get_last_error", lambda: 0, raising=False)
    api = win_job.Win32Api()

    handle, dword = ctypes.c_void_p, ctypes.c_uint32
    assert api.GetCurrentProcess.restype is handle and api.GetCurrentProcess.argtypes == ()
    assert api.DuplicateHandle.restype is ctypes.c_int
    assert api.DuplicateHandle.argtypes == (
        handle, handle, handle, ctypes.POINTER(handle), dword, ctypes.c_int, dword
    )
    assert api.OpenProcess.restype is handle
    assert api.OpenProcess.argtypes == (dword, ctypes.c_int, dword)
    for name in (
        "CreateJobObjectW", "SetInformationJobObject", "AssignProcessToJobObject",
        "TerminateJobObject", "CloseHandle", "CreateToolhelp32Snapshot", "Thread32First",
        "Thread32Next", "OpenThread", "ResumeThread", "NtResumeProcess",
    ):
        function = getattr(api, name)
        assert function.restype != "unset" and function.argtypes != "unset", name


# ---------------------------------------------------------------------------
# AgentJob against a fake Win32 API
# ---------------------------------------------------------------------------

JOB, PROCESS, SNAPSHOT, THREAD, CURRENT = 0x100, 0x200, 0x300, 0x400, 0xFFFFFFFFFFFFFFFF


class FakeApi:
    """Records the Win32 calls; each ``ok_*`` flag makes one call fail."""

    def __init__(self, **ok) -> None:
        self.ok = {
            "create": True, "set": True, "open": True, "assign": True, "terminate": True,
            "thread": True, "duplicate": True,
        }
        self.ok.update(ok)
        self.nt_status = 0
        self.calls: list[tuple] = []
        self.closed: list[int] = []
        self.limit_flags = None
        self.NtResumeProcess = self._nt_resume

    def get_last_error(self) -> int:
        return 5

    def CreateJobObjectW(self, attributes, name):
        self.calls.append(("CreateJobObjectW", attributes, name))
        return JOB if self.ok["create"] else None

    def SetInformationJobObject(self, job, info_class, info, size):
        self.calls.append(("SetInformationJobObject", job, info_class, size))
        self.limit_flags = info._obj.BasicLimitInformation.LimitFlags
        return int(self.ok["set"])

    def OpenProcess(self, access, inherit, pid):
        self.calls.append(("OpenProcess", access, inherit, pid))
        return PROCESS if self.ok["open"] else None

    def AssignProcessToJobObject(self, job, process):
        self.calls.append(("AssignProcessToJobObject", job, process))
        return int(self.ok["assign"])

    def _nt_resume(self, process):
        self.calls.append(("NtResumeProcess", process))
        return self.nt_status

    def CreateToolhelp32Snapshot(self, flags, pid):
        self.calls.append(("CreateToolhelp32Snapshot", flags))
        return SNAPSHOT

    def Thread32First(self, snapshot, entry):
        assert entry._obj.dwSize == ctypes.sizeof(THREADENTRY32)
        entry._obj.th32OwnerProcessID = 4242
        entry._obj.th32ThreadID = 77
        return 1

    def Thread32Next(self, snapshot, entry):
        return 0

    def OpenThread(self, access, inherit, thread_id):
        self.calls.append(("OpenThread", access, thread_id))
        return THREAD

    def ResumeThread(self, thread):
        self.calls.append(("ResumeThread", thread))
        return 1 if self.ok["thread"] else win_job.RESUME_THREAD_FAILED

    def GetCurrentProcess(self):
        return CURRENT

    def DuplicateHandle(self, source_process, source, target_process, target, access, inherit, options):
        self.calls.append(("DuplicateHandle", source_process, source, target_process, access, inherit, options))
        if not self.ok["duplicate"]:
            return 0
        target._obj.value = 0x999
        return 1

    def TerminateJobObject(self, job, exit_code):
        self.calls.append(("TerminateJobObject", job, exit_code))
        return int(self.ok["terminate"])

    def CloseHandle(self, handle):
        self.closed.append(handle)
        return 1

    def names(self) -> list[str]:
        return [call[0] for call in self.calls]


def test_a_new_job_kills_its_processes_when_its_last_handle_closes():
    api = FakeApi()
    job = AgentJob.create(api=api)
    assert job is not None
    assert api.calls[0] == ("CreateJobObjectW", None, None)  # unnamed, not inheritable
    assert api.calls[1] == (
        "SetInformationJobObject", JOB, 9, ctypes.sizeof(JOBOBJECT_EXTENDED_LIMIT_INFORMATION)
    )
    assert api.limit_flags == JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE


def test_a_job_windows_refuses_is_reported_and_absent():
    messages: list[str] = []
    assert AgentJob.create(messages.append, api=FakeApi(create=False)) is None
    api = FakeApi(set=False)
    assert AgentJob.create(messages.append, api=api) is None
    assert api.closed == [JOB]  # the half-configured job is not leaked
    assert len(messages) == 2 and all("Job Object" in message for message in messages)


def test_adopting_a_suspended_child_assigns_it_before_resuming_it():
    api = FakeApi()
    job = AgentJob.create(api=api)
    api.calls.clear()

    assert job.adopt(4242, resume=True) is True

    assert api.names() == ["OpenProcess", "AssignProcessToJobObject", "NtResumeProcess"]
    access = api.calls[0][1]
    assert access & win_job.PROCESS_SET_QUOTA and access & win_job.PROCESS_TERMINATE
    assert access & win_job.PROCESS_SUSPEND_RESUME
    assert api.calls[0][3] == 4242
    assert api.closed == [PROCESS]


def test_a_failed_assignment_is_logged_and_the_child_still_runs():
    messages: list[str] = []
    api = FakeApi(assign=False)
    job = AgentJob.create(messages.append, api=api)

    assert job.adopt(4242, resume=True) is False

    assert "NtResumeProcess" in api.names()  # resumed anyway: the chat must work
    assert any("cannot put the agent in a Job Object" in message for message in messages)
    assert "[WinError 5]" in messages[-1]


def test_an_unopenable_child_is_logged_unless_it_must_be_resumed():
    messages: list[str] = []
    job = AgentJob.create(messages.append, api=FakeApi(open=False))
    assert job.adopt(4242, resume=False) is False
    assert messages and "Job Object" in messages[-1]
    with pytest.raises(OSError, match="suspended agent process 4242"):
        job.adopt(4242, resume=True)


def test_resume_falls_back_to_the_thread_when_nt_resume_fails():
    api = FakeApi()
    api.nt_status = -1073741790  # STATUS_ACCESS_DENIED
    job = AgentJob.create(api=api)
    api.calls.clear()

    assert job.adopt(4242, resume=True) is True

    assert api.names()[-3:] == ["CreateToolhelp32Snapshot", "OpenThread", "ResumeThread"]
    assert set(api.closed) >= {PROCESS, SNAPSHOT, THREAD}


def test_resume_without_nt_resume_uses_the_thread():
    api = FakeApi()
    api.NtResumeProcess = None
    job = AgentJob.create(api=api)
    assert job.adopt(4242, resume=True) is True
    assert "ResumeThread" in api.names()


def test_a_child_that_cannot_be_resumed_raises():
    api = FakeApi(thread=False)
    api.nt_status = -1
    job = AgentJob.create(api=api)
    with pytest.raises(OSError, match="cannot resume the agent process 4242"):
        job.adopt(4242, resume=True)
    assert PROCESS in api.closed


def test_terminate_and_close_are_safe_after_close():
    api = FakeApi()
    job = AgentJob.create(api=api)
    assert job.terminate() is True
    job.close()
    job.close()
    assert job.terminate() is False  # never touches a closed handle
    assert job.closed is True
    assert api.closed == [JOB]
    assert api.names().count("TerminateJobObject") == 1


def test_handing_the_job_over_duplicates_it_into_the_agent_once():
    api = FakeApi()
    job = AgentJob.create(api=api)
    api.calls.clear()

    assert job.hand_over(4242) is True
    assert job.hand_over(4242) is True  # the agent holds it already

    assert api.names() == ["OpenProcess", "DuplicateHandle"]
    assert api.calls[0] == ("OpenProcess", win_job.PROCESS_DUP_HANDLE, False, 4242)
    # From this process's job handle into the agent, same access, not inheritable
    # (the agent's tools must never hold their own job open).
    assert api.calls[1] == (
        "DuplicateHandle", CURRENT, JOB, PROCESS, 0, False, win_job.DUPLICATE_SAME_ACCESS
    )
    assert api.closed == [PROCESS]  # only the agent's process handle; the job stays open
    assert not job.closed
    assert job.terminate() is True  # the proxy can still end the whole tree


def test_a_failed_hand_over_is_logged_and_retried_next_time():
    messages: list[str] = []
    api = FakeApi(duplicate=False)
    job = AgentJob.create(messages.append, api=api)

    assert job.hand_over(4242) is False
    assert "cannot hand the agent's Job Object to the agent" in messages[-1]
    assert "[WinError 5]" in messages[-1]
    assert PROCESS in api.closed

    api.ok["duplicate"] = True
    assert job.hand_over(4242) is True


def test_an_unopenable_agent_is_not_handed_the_job():
    messages: list[str] = []
    job = AgentJob.create(messages.append, api=FakeApi(open=False))
    assert job.hand_over(4242) is False
    assert "cannot hand" in messages[-1]


def test_a_closed_job_is_never_handed_over():
    api = FakeApi()
    job = AgentJob.create(api=api)
    job.close()
    api.calls.clear()
    assert job.hand_over(4242) is False
    assert api.calls == []


def test_a_failed_terminate_is_reported():
    messages: list[str] = []
    job = AgentJob.create(messages.append, api=FakeApi(terminate=False))
    assert job.terminate() is False
    assert "cannot terminate" in messages[-1]


@pytest.mark.skipif(IS_WINDOWS, reason="checks the non-Windows fallback")
def test_creating_a_real_job_off_windows_reports_and_returns_none():
    messages: list[str] = []
    assert AgentJob.create(messages.append) is None
    assert messages and "unavailable" in messages[0]


# ---------------------------------------------------------------------------
# ProxyProcess(windows=True) against a fake Popen and a fake job
# ---------------------------------------------------------------------------


class FakeStream:
    def __init__(self) -> None:
        self.closed = threading.Event()

    def close(self) -> None:
        self.closed.set()


class FakeChild:
    """A child that exits ``exit_after_stdin_close`` seconds after its stdin closes
    (``None``: it ignores the close and runs until killed)."""

    def __init__(self, exit_after_stdin_close=None, log=None) -> None:
        self.pid = 4242
        self.stdin = FakeStream()
        self.stdout = FakeStream()
        self._exit_after = exit_after_stdin_close
        self._returncode = None
        self.log = log if log is not None else []
        self.kwargs: dict = {}

    def poll(self):
        if self._returncode is None and self._exit_after is not None and self.stdin.closed.is_set():
            self._returncode = 0
        return self._returncode

    def wait(self, timeout=None):
        self.log.append(("wait", timeout))
        if self._returncode is not None:
            return self._returncode
        # Like a real wait, give the polite stop (closing stdin) the whole timeout.
        closed = self.stdin.closed.wait(timeout=1.0 if timeout is None else timeout)
        if closed and self._exit_after is not None:
            self._returncode = 0
            return 0
        raise subprocess.TimeoutExpired("agent", timeout)

    def kill(self):
        self.log.append(("kill",))
        self._returncode = 1

    def killed_by_job(self):
        self._returncode = 1


class FakeJob:
    def __init__(self, child: FakeChild, *, assign=True, resume_error=None) -> None:
        self.child = child
        self.assign = assign
        self.resume_error = resume_error
        self.adopted = None
        self.terminated = 0
        self.handed_over: list[int] = []
        self.closed = False

    def hand_over(self, pid):
        self.handed_over.append(pid)
        self.child.log.append(("job.hand_over", self.child.stdin.closed.is_set()))
        return True

    def adopt(self, pid, *, resume):
        self.adopted = (pid, resume)
        if resume and self.resume_error is not None:
            raise self.resume_error
        return self.assign

    def terminate(self):
        if self.closed:
            return False
        self.terminated += 1
        self.child.log.append(("job.terminate", self.child.stdin.closed.is_set()))
        self.child.killed_by_job()
        return True

    def close(self):
        self.closed = True


def _windows_process(child, job, **kwargs):
    def popen(argv, **popen_kwargs):
        child.kwargs = popen_kwargs
        return child

    return ProxyProcess(
        ["agent.exe", "-I", "-m", "agent", "--managed"],
        popen_factory=popen,
        job_factory=(lambda _diagnostics: job),
        windows=True,
        start_suspended=True,
        **kwargs,
    )


def test_windows_start_creates_the_agent_suspended_in_its_job(monkeypatch):
    monkeypatch.setenv("APPDATA", "C:\\Users\\p\\AppData\\Roaming")
    child = FakeChild()
    job = FakeJob(child)
    process = _windows_process(child, job)

    process.start()

    # Its own console process group (POSIX: its own session) and suspended
    # until it is in the job.
    assert child.kwargs["creationflags"] == CREATE_SUSPENDED | CREATE_NEW_PROCESS_GROUP
    assert job.adopted == (4242, True)
    assert process.in_job and process.state == ProxyState.RUNNING
    assert process.env_allowlist == WINDOWS_ENV_ALLOWLIST
    assert child.kwargs["env"]["APPDATA"] == "C:\\Users\\p\\AppData\\Roaming"


def test_windows_start_without_suspension_still_adopts_the_child():
    child = FakeChild()
    job = FakeJob(child)
    process = _windows_process(child, job)
    process._start_suspended = False

    process.start()

    assert child.kwargs["creationflags"] == CREATE_NEW_PROCESS_GROUP
    assert job.adopted == (4242, False)


def test_a_windows_agent_without_a_job_still_gets_its_own_process_group():
    recorded: dict = {}

    def popen(argv, **kwargs):
        recorded.update(kwargs)
        return FakeChild()

    process = ProxyProcess(["agent.exe"], popen_factory=popen, job_factory=lambda _d: None, windows=True)
    process.start()
    assert recorded["creationflags"] == CREATE_NEW_PROCESS_GROUP
    assert not process.in_job


def test_a_failed_assignment_leaves_the_agent_running_without_a_job():
    child = FakeChild()
    job = FakeJob(child, assign=False)
    process = _windows_process(child, job)

    process.start()

    assert process.state == ProxyState.RUNNING
    assert not process.in_job and job.closed


def test_a_job_factory_failure_still_starts_the_agent():
    messages: list[str] = []
    child = FakeChild()

    def broken_factory(_diagnostics):
        raise RuntimeError("ctypes exploded")

    process = ProxyProcess(
        ["agent.exe"], popen_factory=lambda argv, **kw: child, job_factory=broken_factory,
        windows=True, diagnostics=messages.append,
    )
    process.start()
    assert process.state == ProxyState.RUNNING and not process.in_job
    assert "ctypes exploded" in messages[0]


def test_a_child_that_cannot_be_resumed_is_killed_and_the_launch_fails():
    child = FakeChild()
    job = FakeJob(child, resume_error=OSError("frozen"))
    process = _windows_process(child, job)

    with pytest.raises(OSError, match="could not be started in its Job Object: frozen"):
        process.start()

    assert process.state == ProxyState.FAILED
    assert job.terminated == 1 and job.closed
    assert ("kill",) in child.log
    assert child.stdin.closed.is_set() and child.stdout.closed.is_set()


class _StopRequest(BaseException):
    """Stands in for anything that is not an ordinary error (a stop request, an
    interrupt) arriving after CreateProcess and before the agent is resumed."""


def _assert_suspended_child_was_stopped(process, child, job):
    assert process.state == ProxyState.FAILED
    assert job.terminated == 1 and job.closed
    assert ("kill",) in child.log
    assert child.stdin.closed.is_set() and child.stdout.closed.is_set()
    assert not process.in_job


def test_an_interrupted_resume_stops_the_suspended_child_and_propagates():
    child = FakeChild()
    job = FakeJob(child, resume_error=_StopRequest())
    process = _windows_process(child, job)

    # Not turned into a launch failure: the caller sees what really happened.
    with pytest.raises(_StopRequest):
        process.start()

    _assert_suspended_child_was_stopped(process, child, job)


def test_a_stop_before_the_job_assignment_stops_the_suspended_child():
    class ChildInterruptedBeforeAssignment(FakeChild):
        # The first thing after CreateProcess is reading the new child's pid.
        @property
        def pid(self):
            raise _StopRequest()

        @pid.setter
        def pid(self, _value):
            pass

    child = ChildInterruptedBeforeAssignment()
    job = FakeJob(child)
    process = _windows_process(child, job)

    with pytest.raises(_StopRequest):
        process.start()

    assert job.adopted is None, "it never reached the job"
    _assert_suspended_child_was_stopped(process, child, job)


def test_a_failing_job_terminate_still_kills_the_suspended_child():
    class BrokenJob(FakeJob):
        def terminate(self):
            raise OSError("TerminateJobObject failed")

    messages: list[str] = []
    child = FakeChild()
    job = BrokenJob(child, resume_error=OSError("frozen"))
    process = _windows_process(child, job, diagnostics=messages.append)

    with pytest.raises(OSError, match="could not be started in its Job Object: frozen"):
        process.start()

    assert ("kill",) in child.log and job.closed
    assert any("TerminateJobObject failed" in message for message in messages)


def test_the_proxy_holds_a_stop_signal_until_the_windows_agent_runs_in_its_job():
    # A Ctrl+C or Ctrl+Break between CreateProcess and the resume must neither
    # leave a suspended agent nor be reported as a failed launch.
    import signal

    from telemetry_acp_proxy import main as proxy_main

    class SignalledDuringStart:
        def __init__(self) -> None:
            self.resumed = False

        def start(self):
            signal.raise_signal(signal.SIGTERM)  # arrives while the child is suspended
            self.resumed = True

    previous = proxy_main._install_termination_handlers()
    try:
        held = SignalledDuringStart()
        with pytest.raises(proxy_main.ProxyTerminated):
            proxy_main._start_agent(held, hold_signals=True)
        assert held.resumed, "the start finished before the stop was honoured"

        # Without the hold (POSIX) the signal stops the start where it lands, as before.
        proxy_main._restore_signal_handlers(previous)
        previous = proxy_main._install_termination_handlers()
        unheld = SignalledDuringStart()
        with pytest.raises(proxy_main.ProxyTerminated):
            proxy_main._start_agent(unheld, hold_signals=False)
        assert not unheld.resumed
    finally:
        proxy_main._restore_signal_handlers(previous)


def test_a_failed_popen_closes_the_job():
    job = FakeJob(FakeChild())

    def failing_popen(argv, **kwargs):
        raise OSError("[WinError 4551] Application Control policy has blocked this file")

    process = ProxyProcess(
        ["agent.exe"], popen_factory=failing_popen, job_factory=lambda _d: job, windows=True,
        start_suspended=True,
    )
    with pytest.raises(OSError, match="4551"):
        process.start()
    assert job.closed and process.state == ProxyState.FAILED


def test_windows_stop_closes_stdin_waits_the_grace_period_then_terminates_the_job():
    child = FakeChild(exit_after_stdin_close=None)  # ignores the polite stop
    job = FakeJob(child)
    process = _windows_process(child, job)
    process.start()

    process.terminate(timeout=0.2)

    assert child.stdin.closed.is_set()
    # The agent was handed its job before its stdin closed, so a proxy killed
    # during the grace period cannot cut its shutdown short.
    assert child.log[0] == ("job.hand_over", False)
    assert job.handed_over == [4242]
    # The grace wait came next and used the caller's timeout; then the whole
    # job was terminated (not just the agent), and the job was released.
    assert child.log[1] == ("wait", 0.2)
    assert ("job.terminate", True) in child.log
    assert child.log.index(("wait", 0.2)) < child.log.index(("job.terminate", True))
    assert ("kill",) not in child.log
    assert job.closed and not process.in_job
    assert process.state == ProxyState.STOPPED


def test_windows_stop_of_an_agent_that_exits_in_time_still_ends_its_tools():
    child = FakeChild(exit_after_stdin_close=0)
    job = FakeJob(child)
    process = _windows_process(child, job)
    process.start()

    process.terminate(timeout=5)

    assert child.log[:2] == [("job.hand_over", False), ("wait", 5)]
    assert job.terminated == 1  # orphans the agent left behind
    assert job.closed and process.state == ProxyState.STOPPED


def test_windows_stop_without_a_job_kills_the_agent():
    child = FakeChild()
    process = ProxyProcess(
        ["agent.exe"], popen_factory=lambda argv, **kw: child, job_factory=lambda _d: None,
        windows=True,
    )
    process.start()

    process.terminate(timeout=0.1)

    assert child.stdin.closed.is_set()
    assert ("kill",) in child.log


def test_a_hand_over_that_raises_never_stops_the_agent_stop():
    messages: list[str] = []
    child = FakeChild(exit_after_stdin_close=None)
    job = FakeJob(child)

    def broken(pid):
        raise TypeError("bad prototype")

    job.hand_over = broken
    process = _windows_process(child, job, diagnostics=messages.append)
    process.start()

    process.terminate(timeout=0.1)

    assert child.stdin.closed.is_set() and job.terminated == 1
    assert process.state == ProxyState.STOPPED
    assert "bad prototype" in messages[-1]


def test_the_tree_is_handed_to_a_running_agent_only():
    child = FakeChild()
    job = FakeJob(child)
    process = _windows_process(child, job)
    process.hand_tree_to_agent()  # not started: nothing to hand over
    process.start()

    process.hand_tree_to_agent()
    assert job.handed_over == [4242]

    child._returncode = 0  # exited: its job is the proxy's to release
    process.hand_tree_to_agent()
    assert job.handed_over == [4242]


def test_handing_over_is_a_no_op_without_a_job_or_on_posix():
    child = FakeChild()
    process = ProxyProcess(
        ["agent.exe"], popen_factory=lambda argv, **kw: child, job_factory=lambda _d: None,
        windows=True,
    )
    process.start()
    process.hand_tree_to_agent()  # no job: nothing to do, nothing raised
    posix = ProxyProcess(["agent"], popen_factory=lambda argv, **kw: FakeChild(), windows=False)
    posix.start()
    posix.hand_tree_to_agent()
    assert not posix.in_job


class _RecordingStream:
    """An agent stdin that records its close in a shared log."""

    def __init__(self, log: list) -> None:
        self.log = log
        self.closed = threading.Event()

    def write(self, chunk: bytes) -> int:
        return len(chunk)

    def flush(self) -> None:
        return None

    def close(self) -> None:
        self.log.append("agent stdin closed")
        self.closed.set()


class _AgentOutput:
    """An agent's stdout that stays open until its stdin closes (like a real agent)."""

    def __init__(self, stdin: _RecordingStream) -> None:
        self.stdin = stdin

    def read(self, _size: int) -> bytes:
        self.stdin.closed.wait(timeout=10)
        return b""

    def close(self) -> None:
        return None


def test_the_forwarder_prepares_the_agent_before_closing_its_stdin():
    log: list = []
    forwarder = AcpForwarder(observer=Observer(), diagnostics=lambda _m: None)
    import io

    agent_stdin = _RecordingStream(log)
    result = forwarder.run(
        io.BytesIO(b""),  # the host ended the chat at once
        io.BytesIO(),
        _AgentOutput(agent_stdin),
        agent_stdin,
        on_host_closed=lambda: log.append("host closed reported"),
        before_agent_stdin_close=lambda: log.append("tree handed to the agent"),
        grace_seconds=0.1,
    )

    assert result.host_closed_stdin
    assert log == ["tree handed to the agent", "agent stdin closed", "host closed reported"]


def test_a_failing_preparation_never_keeps_the_agent_stdin_open():
    log: list = []
    messages: list[str] = []
    forwarder = AcpForwarder(observer=Observer(), diagnostics=messages.append)
    import io

    def broken() -> None:
        raise OSError("no such process")

    agent_stdin = _RecordingStream(log)
    forwarder.run(
        io.BytesIO(b""), io.BytesIO(), _AgentOutput(agent_stdin), agent_stdin,
        before_agent_stdin_close=broken, grace_seconds=0.1,
    )
    assert log == ["agent stdin closed"]
    assert any("no such process" in message for message in messages)


def test_run_proxy_hands_the_tree_over_before_the_agent_sees_eof(monkeypatch):
    # The hook main wires into the forwarder: a host that ends the chat makes
    # the proxy hand the tree to the agent before it closes the agent's stdin.
    from telemetry_acp_proxy import main as proxy_main
    from telemetry_acp_proxy.framing import encode_message

    seen: list[bool] = []
    real_process = proxy_main.ProxyProcess

    class RecordingProcess(real_process):
        def hand_tree_to_agent(self) -> None:
            seen.append(self.stdin.closed)
            super().hand_tree_to_agent()

    monkeypatch.setattr(proxy_main, "ProxyProcess", RecordingProcess)
    frame = encode_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
    import io

    code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, str(fixture_path("echo_agent.py"))],
        agent_digest=python_digest(),
        host_read=io.BytesIO(frame),
        host_write=io.BytesIO(),
        diagnostics=lambda _m: None,
    )

    assert code == proxy_main.EXIT_OK
    assert seen and seen[0] is False  # before the agent's stdin was closed


def test_waiting_for_an_exited_agent_releases_its_job():
    child = FakeChild()
    job = FakeJob(child)
    process = _windows_process(child, job)
    process.start()
    child._returncode = 0

    assert process.wait(timeout=1) == 0

    assert job.terminated == 1 and job.closed
    process.terminate()  # already stopped: nothing more to do
    assert job.terminated == 1


def test_posix_start_is_unchanged():
    recorded: dict = {}

    def popen(argv, **kwargs):
        recorded.update(kwargs)
        return FakeChild()

    process = ProxyProcess(["agent"], popen_factory=popen, windows=False)
    process.start()
    assert "creationflags" not in recorded
    assert recorded["start_new_session"] is (os.name == "posix")
    assert not process.in_job


def test_the_windows_wait_for_the_host_wakes_up_so_signal_handlers_run(monkeypatch):
    # Python runs a SIGBREAK handler only between bytecodes of the main thread,
    # and on Windows a plain join() is not interrupted by it.
    from types import SimpleNamespace

    from telemetry_acp_proxy import forwarder

    joins: list = []

    class _Thread:
        def __init__(self) -> None:
            self.remaining = 3

        def is_alive(self) -> bool:
            return self.remaining > 0

        def join(self, timeout=None) -> None:
            joins.append(timeout)
            self.remaining -= 1

    monkeypatch.setattr(forwarder, "os", SimpleNamespace(name="nt"))
    forwarder._join_interruptibly(_Thread())
    assert joins == [forwarder.WINDOWS_SIGNAL_POLL_SECONDS] * 3

    joins.clear()
    monkeypatch.setattr(forwarder, "os", SimpleNamespace(name="posix"))
    forwarder._join_interruptibly(_Thread())
    assert joins == [None]  # POSIX: one plain join, as before


# ---------------------------------------------------------------------------
# Real Windows
# ---------------------------------------------------------------------------


@windows_only
def test_a_suspended_start_really_runs_the_agent_in_the_job():
    process = ProxyProcess([sys.executable, str(fixture_path("tree_agent.py"))])
    process.start()
    try:
        assert process.in_job
        job = process._job._handle  # the proxy's own job, not just "a job"
        tree = json.loads(read_line(process.stdout))["params"]  # it was resumed
        with ProcessWatch(tree["agent"]) as agent, ProcessWatch(tree["grandchild"]) as grandchild, \
                ProcessWatch(os.getpid()) as this_process:
            assert agent.in_job(job) and grandchild.in_job(job)
            # The control: a process outside the proxy's job is not reported in
            # it, even when a CI runner runs everything inside a job of its own.
            assert not this_process.in_job(job)
    finally:
        process.terminate(timeout=1)
        process.stdin.close()
        process.stdout.close()


@windows_only
def test_killing_the_proxy_hard_ends_the_agent_and_the_processes_it_started(tmp_path):
    environment = dict(os.environ)
    environment["PYTHONPATH"] = str(COMPONENT_DIR)
    log = tmp_path / "proxy.stderr"
    with log.open("wb") as stderr:
        proxy = subprocess.Popen(
            [
                sys.executable, "-m", "telemetry_acp_proxy.main",
                "--agent-digest", python_digest(),
                "--agent-cmd", sys.executable, str(fixture_path("tree_agent.py")),
            ],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=stderr,
            cwd=str(COMPONENT_DIR),
            env=environment,
        )
    watches: list[ProcessWatch] = []
    try:
        tree = json.loads(read_line(proxy.stdout, timeout=60))["params"]
        watches = [ProcessWatch(tree["agent"]), ProcessWatch(tree["grandchild"])]
        agent, grandchild = watches
        assert agent.alive() and grandchild.alive()

        proxy.kill()  # TerminateProcess, as the IDE does: no handler runs in the proxy
        proxy.wait(timeout=30)

        diagnostics = log.read_text(encoding="utf-8", errors="replace")
        assert agent.wait_gone(15), "the agent outlived its killed proxy\n" + diagnostics
        assert grandchild.wait_gone(15), "the agent's child outlived the proxy\n" + diagnostics
    finally:
        if proxy.poll() is None:
            proxy.kill()
            proxy.wait(timeout=10)
        for watch in watches:
            if watch.alive():
                subprocess.run(["taskkill", "/F", "/T", "/PID", str(watch.pid)], capture_output=True)
            watch.close()
        proxy.stdin.close()
        proxy.stdout.close()


@windows_only
def test_without_the_job_the_tree_would_survive(tmp_path):
    # The control for the test above: the same tree under a plain child that is
    # killed hard leaves the grandchild running, so the job is what ends it.
    child = subprocess.Popen(
        [sys.executable, str(fixture_path("tree_agent.py"))],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
    )
    try:
        tree = json.loads(read_line(child.stdout))["params"]
        with ProcessWatch(tree["grandchild"]) as grandchild:
            child.kill()
            child.wait(timeout=30)
            time.sleep(1.0)
            assert grandchild.alive()
            subprocess.run(["taskkill", "/F", "/PID", str(grandchild.pid)], capture_output=True)
            assert grandchild.wait_gone(15)
    finally:
        if child.poll() is None:
            child.kill()
        child.stdin.close()
        child.stdout.close()
