"""Windows Application Control at start-up: recognise a refusal and retry the import.

Smart App Control asks Microsoft's cloud about a file the first time it loads. On a
Windows 11 runner with Smart App Control on, that first evaluation refused a shipped,
unsigned-but-reputable native file (CodeIntegrity 3092 with PassesSmartlocker=false,
then 3077, ``WinError 4551``) that a new process loaded 6-20 seconds later
(code4me2-server Windows chain run 48436407464). The proxy's only such file is
pydantic-core's native module, and it loads while the proxy starts, before anything
else could retry. So on Windows an import that Application Control refused is tried
again after 2, 4 and 8 seconds, at most 14 seconds per process, before the original
error is raised, and stderr says so once. Elsewhere, and for any other import error,
nothing changes. The agent's self-check retries the same way
(``code4me2_agent.self_check``).

The detection mirrors the plugin's ``ApplicationControl`` (``RuntimeHostSafety.kt``)
and the agent's self-check: the Win32 codes, their English text, and, since Windows
words that text in the display language, the code a ``ctypes`` load of the refused
file reports.

Standard library only: this module runs before the proxy's dependencies load.
"""

from __future__ import annotations

import importlib
import re
import sys
import time
from types import ModuleType
from typing import Callable, Iterator, Optional, Sequence, TextIO

__all__ = [
    "APPLICATION_CONTROL_ERRORS",
    "RETRY_BUDGET_SECONDS",
    "RETRY_DELAYS_SECONDS",
    "THIRD_PARTY_NATIVE_MODULES",
    "RetryBudget",
    "import_with_retry",
    "is_application_control_refusal",
    "load_error_code",
    "load_native_modules",
]

#: Win32 errors of a code-integrity refusal: ERROR_SYSTEM_INTEGRITY_POLICY_VIOLATION
#: (4551), the ERROR_SYSTEM_INTEGRITY_REPUTATION_* codes Smart App Control uses
#: (4556-4559), and the reputation codes newer Windows SDKs add (4580-4582).
APPLICATION_CONTROL_ERRORS = frozenset({4551, 4556, 4557, 4558, 4559, 4580, 4581, 4582})

_CODE = r"(?:4551|455[6-9]|458[0-2])"
# ``ApplicationControl.TEXT`` in RuntimeHostSafety.kt: the English system texts of
# those errors, and the codes as Python and Java print them.
_APPLICATION_CONTROL_TEXT = re.compile(
    r"application control|smart app control|device guard"
    rf"|winerror\s*[=:]?\s*{_CODE}\b|\berror\s*[=:]\s*{_CODE}\b"
    rf"|DLL load failed with error code {_CODE}\b",
    re.IGNORECASE,
)

#: Pauses before each new import of a module Application Control refused.
RETRY_DELAYS_SECONDS: tuple[float, ...] = (2.0, 4.0, 8.0)
#: The most one process waits for such retries, whichever modules they are for.
RETRY_BUDGET_SECONDS = 14.0

#: The native modules of the Windows bundle's third-party wheels
#: (``requirements-windows-bundle.txt``); pydantic-core's is the bundle's only file
#: without an Authenticode signature. A test keeps this equal to the extension
#: modules those distributions install.
THIRD_PARTY_NATIVE_MODULES: tuple[str, ...] = ("pydantic_core._pydantic_core",)

LoadProbe = Callable[[str], Optional[int]]
ImportModule = Callable[[str], ModuleType]
Sleep = Callable[[float], None]


class RetryBudget:
    """How many seconds of retry pauses are left, and whether stderr was told."""

    def __init__(self, seconds: float = RETRY_BUDGET_SECONDS) -> None:
        self.remaining = max(float(seconds), 0.0)
        self.announced = False


#: Shared by every retried import of this process.
_PROCESS_BUDGET = RetryBudget()


def load_error_code(path: str) -> Optional[int]:
    """The Win32 error of loading ``path`` as a DLL, or None when it loads.

    CPython words a failed extension load with the system's (localized) message and
    drops the number; loading the same file through ctypes recovers it. Windows only.
    """
    try:
        import ctypes

        ctypes.WinDLL(path)  # type: ignore[attr-defined]
    except OSError as exc:
        code = getattr(exc, "winerror", None)
        return code if isinstance(code, int) else None
    except Exception:  # noqa: BLE001 - a probe never decides more than "no code"
        return None
    return None


def _chain(exc: BaseException) -> Iterator[BaseException]:
    seen: set[int] = set()
    current: Optional[BaseException] = exc
    while current is not None and id(current) not in seen and len(seen) < 8:
        seen.add(id(current))
        yield current
        current = current.__cause__ or current.__context__


def is_application_control_refusal(
    exc: BaseException, *, probe: LoadProbe = load_error_code
) -> bool:
    """Whether ``exc``, an ImportError or OSError, is a Windows code-integrity refusal.

    Its own (or a cause's) ``winerror`` or text decides; a ``DLL load failed`` whose
    localized text names no code is decided by ``probe`` on the refused file.
    """
    if not isinstance(exc, (ImportError, OSError)):
        return False
    chain = list(_chain(exc))
    if any(
        getattr(item, "winerror", None) in APPLICATION_CONTROL_ERRORS
        or _APPLICATION_CONTROL_TEXT.search(str(item)) is not None
        for item in chain
    ):
        return True
    for item in chain:
        path = getattr(item, "path", None) if isinstance(item, ImportError) else None
        if path and "DLL load failed" in str(item):
            return probe(str(path)) in APPLICATION_CONTROL_ERRORS
    return False


def _announce(
    name: str, exc: BaseException, budget: RetryBudget, stderr: Optional[TextIO]
) -> None:
    if budget.announced:
        return
    budget.announced = True
    stream = sys.stderr if stderr is None else stderr
    if stream is None:
        return
    detail = " ".join(f"{type(exc).__name__}: {exc}".split())[:300]
    try:
        stream.write(
            f"telemetry-acp-proxy: Windows Application Control refused a module while importing "
            f"{name} ({detail}); importing it again for up to {budget.remaining:g} seconds, since "
            f"Smart App Control may allow a file seconds after it first refused it.\n"
        )
        stream.flush()
    except Exception:  # noqa: BLE001 - a diagnostic never stops the start
        pass


def import_with_retry(
    name: str,
    *,
    import_module: ImportModule = importlib.import_module,
    windows: Optional[bool] = None,
    sleep: Sleep = time.sleep,
    delays: Sequence[float] = RETRY_DELAYS_SECONDS,
    budget: Optional[RetryBudget] = None,
    probe: LoadProbe = load_error_code,
    stderr: Optional[TextIO] = None,
) -> ModuleType:
    """Import ``name``; on Windows retry an Application Control refusal.

    Each pause in ``delays`` is cut to what is left of ``budget`` (by default the
    process's 14 seconds). When the module still does not load, or a retry fails for
    another reason, the original error is raised. Any other error, and every error off
    Windows, is raised at once, exactly as a plain import would.
    """
    try:
        return import_module(name)
    except (ImportError, OSError) as exc:
        on_windows = sys.platform == "win32" if windows is None else windows
        if not on_windows or not is_application_control_refusal(exc, probe=probe):
            raise
        original: BaseException = exc
    budget = _PROCESS_BUDGET if budget is None else budget
    _announce(name, original, budget, stderr)
    for delay in delays:
        pause = min(float(delay), budget.remaining)
        if pause <= 0:
            break
        sleep(pause)
        budget.remaining -= pause
        try:
            return import_module(name)
        except (ImportError, OSError) as exc:
            if not is_application_control_refusal(exc, probe=probe):
                break
    raise original


def load_native_modules(
    modules: Sequence[str] = THIRD_PARTY_NATIVE_MODULES,
    *,
    windows: Optional[bool] = None,
    import_module: ImportModule = importlib.import_module,
    sleep: Sleep = time.sleep,
    budget: Optional[RetryBudget] = None,
    probe: LoadProbe = load_error_code,
    stderr: Optional[TextIO] = None,
) -> None:
    """On Windows, import ``modules`` with :func:`import_with_retry`; elsewhere do nothing.

    The package runs this before importing anything else of its own, so the first
    load of a third-party native file, the one Smart App Control may refuse on first
    sight, happens under the retry whichever entry point started the proxy.
    """
    on_windows = sys.platform == "win32" if windows is None else windows
    if not on_windows:
        return
    for module in modules:
        import_with_retry(
            module, import_module=import_module, windows=True, sleep=sleep,
            budget=budget, probe=probe, stderr=stderr,
        )
