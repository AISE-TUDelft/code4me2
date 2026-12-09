"""Self-bootstrapping test configuration.

Inserts the component directory into ``sys.path`` so ``import telemetry_acp_proxy``
works regardless of the pytest rootdir. ``pytest.ini`` disables the venv's
pytest-postgresql plugin (its psycopg wheel does not import under this Python),
which is unrelated to the proxy.
"""

from __future__ import annotations

import hashlib
import os
import subprocess
import sys
import time
from pathlib import Path
from typing import Optional

COMPONENT_DIR = Path(__file__).resolve().parents[1]
if str(COMPONENT_DIR) not in sys.path:
    sys.path.insert(0, str(COMPONENT_DIR))

# The shared canonical contract lives in the server tree. Bootstrap it here so a
# single test module (e.g. test_normalization.py) can be run on its own, not
# only as part of a full-suite run where an earlier module happens to import the
# package first.
try:
    from telemetry_acp_proxy._bootstrap import ensure_research_on_path

    ensure_research_on_path()
except Exception:  # pragma: no cover - a missing server checkout is not fatal here
    pass

FIXTURES = Path(__file__).resolve().parent / "fixtures"


def fixture_path(name: str) -> Path:
    """Return the absolute path to a test fixture."""
    return FIXTURES / name


def sha256_digest(path: Path) -> str:
    """Return the ``sha256:<hex>`` digest of a file."""
    return "sha256:" + hashlib.sha256(path.read_bytes()).hexdigest()


def python_digest() -> str:
    """Return the digest of the current Python interpreter (the pinned argv[0])."""
    return sha256_digest(Path(sys.executable))


IS_WINDOWS = os.name == "nt"

#: Set in CI (``=1``): a test that would skip because this machine lacks
#: something it needs (a console, an interpreter layout) fails instead, so a CI
#: run can never pass without exercising it.
STRICT_TESTS_ENV = "TELEMETRY_PROXY_STRICT_TESTS"


def skip_unless_strict(reason: str) -> None:
    """Skip the test for ``reason``; fail it instead under ``STRICT_TESTS_ENV=1``."""
    import pytest

    if os.environ.get(STRICT_TESTS_ENV) == "1":
        pytest.fail(f"{reason} ({STRICT_TESTS_ENV}=1 forbids skipping it)")
    pytest.skip(reason)


def remove_shared_file(path: Path, timeout: float = 2.0) -> None:
    """Delete a file a running proxy may be reading at this instant.

    On Windows a file another process has open without delete sharing cannot be
    deleted (``PermissionError``) until that reader closes it a moment later.
    """
    deadline = time.monotonic() + timeout
    while True:
        try:
            path.unlink()
            return
        except PermissionError:
            if not IS_WINDOWS or time.monotonic() >= deadline:
                raise
            time.sleep(0.01)


_SYNCHRONIZE = 0x00100000
_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
_WAIT_TIMEOUT = 0x00000102


def windows_kernel32():
    """kernel32 with the prototypes the Windows-only tests use (private instance)."""
    import ctypes

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)  # type: ignore[attr-defined]
    handle = ctypes.c_void_p
    for name, restype, argtypes in (
        ("OpenProcess", handle, (ctypes.c_uint32, ctypes.c_int, ctypes.c_uint32)),
        ("WaitForSingleObject", ctypes.c_uint32, (handle, ctypes.c_uint32)),
        ("CloseHandle", ctypes.c_int, (handle,)),
        ("IsProcessInJob", ctypes.c_int, (handle, handle, ctypes.POINTER(ctypes.c_int))),
        ("GetConsoleProcessList", ctypes.c_uint32, (ctypes.POINTER(ctypes.c_uint32), ctypes.c_uint32)),
        ("AllocConsole", ctypes.c_int, ()),
        ("GetStdHandle", handle, (ctypes.c_uint32,)),
        ("SetStdHandle", ctypes.c_int, (ctypes.c_uint32, handle)),
        (
            "CreateFileW",
            handle,
            (ctypes.c_wchar_p, ctypes.c_uint32, ctypes.c_uint32, ctypes.c_void_p,
             ctypes.c_uint32, ctypes.c_uint32, ctypes.c_void_p),
        ),
    ):
        function = getattr(kernel32, name)
        function.restype = restype
        function.argtypes = argtypes
    return kernel32


#: STD_INPUT_HANDLE, STD_OUTPUT_HANDLE, STD_ERROR_HANDLE as DWORDs.
_STD_HANDLES = (0xFFFFFFF6, 0xFFFFFFF5, 0xFFFFFFF4)


def ensure_console() -> None:
    """Windows: make sure this test process has a console a Ctrl+Break can travel in.

    ``GenerateConsoleCtrlEvent`` only reaches processes attached to the caller's
    console. Without one the test skips, unless ``STRICT_TESTS_ENV`` is set: then
    this process gets a console of its own (its standard handles are kept, so
    pytest's output still goes where it went) and fails only if that is refused.
    """
    import ctypes

    import pytest

    kernel32 = windows_kernel32()
    buffer = (ctypes.c_uint32 * 4)()
    if kernel32.GetConsoleProcessList(buffer, 4) != 0:
        return
    if os.environ.get(STRICT_TESTS_ENV) != "1":
        pytest.skip("this test process has no console, so Ctrl+Break cannot be delivered")
    saved = [kernel32.GetStdHandle(which) for which in _STD_HANDLES]
    allocated = kernel32.AllocConsole()
    error = ctypes.get_last_error()
    for which, handle in zip(_STD_HANDLES, saved):
        kernel32.SetStdHandle(which, handle)
    if not allocated or kernel32.GetConsoleProcessList(buffer, 4) == 0:
        pytest.fail(f"this test process has no console and AllocConsole failed (WinError {error}); "
                    f"{STRICT_TESTS_ENV}=1 forbids skipping the Ctrl+Break tests")


def _posix_process_state(pid: int) -> Optional[tuple[str, str]]:
    """``(state, start time)`` of ``pid`` from ``ps``, or ``None`` when there is none."""
    result = subprocess.run(
        ["ps", "-o", "stat=", "-o", "lstart=", "-p", str(pid)],
        capture_output=True,
        text=True,
        env={**os.environ, "LC_ALL": "C"},
        timeout=30,
    )
    line = result.stdout.strip()
    if result.returncode != 0 or not line:
        return None
    state, _, started = line.partition(" ")
    return state, " ".join(started.split())


class ProcessWatch:
    """Whether one particular process is still alive, immune to pid reuse.

    Create it while the process is known to be alive. Windows holds a process
    handle (the process object, and so its identity, outlives the pid); POSIX
    records the process's start time, and a different start time (a reused pid)
    or a zombie counts as gone. It never signals anything, unlike
    ``os.kill(pid, 0)``, which on Windows terminates whatever owns the pid.
    """

    def __init__(self, pid: int) -> None:
        self.pid = pid
        self._handle = None
        self._started: Optional[str] = None
        if IS_WINDOWS:
            import ctypes

            kernel32 = windows_kernel32()
            handle = kernel32.OpenProcess(
                _SYNCHRONIZE | _PROCESS_QUERY_LIMITED_INFORMATION, False, pid
            )
            if not handle:
                raise OSError(f"cannot open process {pid}: WinError {ctypes.get_last_error()}")
            self._kernel32 = kernel32
            self._handle = handle
        else:
            state = _posix_process_state(pid)
            if state is None or state[0].startswith("Z"):
                raise ProcessLookupError(f"process {pid} is not running")
            self._started = state[1]

    def alive(self) -> bool:
        if IS_WINDOWS:
            return self._kernel32.WaitForSingleObject(self._handle, 0) == _WAIT_TIMEOUT
        state = _posix_process_state(self.pid)
        return state is not None and not state[0].startswith("Z") and state[1] == self._started

    def wait_gone(self, timeout: float) -> bool:
        """True once the process has exited, False if it is still alive after ``timeout``."""
        deadline = time.monotonic() + timeout
        while self.alive():
            if time.monotonic() >= deadline:
                return False
            time.sleep(0.05)
        return True

    def in_job(self, job) -> bool:
        """Windows: whether the process belongs to the Job Object ``job`` (a handle).

        A particular job, never "any job": a CI runner may already run the
        tests inside a job of its own, which every child inherits.
        """
        import ctypes

        if not job:
            raise ValueError("in_job needs the handle of the job to look for")
        result = ctypes.c_int(0)
        if not self._kernel32.IsProcessInJob(self._handle, job, ctypes.byref(result)):
            raise OSError(f"IsProcessInJob failed: WinError {ctypes.get_last_error()}")
        return bool(result.value)

    def kill(self) -> None:
        """Clean-up only: end this very process if it is still alive."""
        if not self.alive():
            return
        if IS_WINDOWS:
            subprocess.run(["taskkill", "/F", "/PID", str(self.pid)], capture_output=True)
        else:
            import signal

            os.kill(self.pid, signal.SIGKILL)

    def close(self) -> None:
        if self._handle is not None:
            self._kernel32.CloseHandle(self._handle)
            self._handle = None

    def __enter__(self) -> "ProcessWatch":
        return self

    def __exit__(self, *_exc) -> None:
        self.close()


def read_line(stream, timeout: float = 30.0) -> bytes:
    """One line from a pipe, failing the test instead of hanging past ``timeout``."""
    import queue
    import threading

    lines: "queue.Queue[bytes]" = queue.Queue()
    threading.Thread(target=lambda: lines.put(stream.readline()), daemon=True).start()
    return lines.get(timeout=timeout)
