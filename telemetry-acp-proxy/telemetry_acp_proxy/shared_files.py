"""Files the plugin and other proxies replace while this proxy reads them.

The capability file and the delivery status file are shared: the plugin rewrites
the capability file (temp file, then an atomic move) and every chat's proxy reads
and replaces the same status file. The plugin also writes the inference
credential file and the telemetry policy file that a proxy reads at start-up,
where one failed read fails the launch closed. On Windows a file that another process has
open cannot be replaced, and a file that is being replaced or scanned by
antivirus can briefly refuse to open; both surface as ``PermissionError`` (a
sharing violation). Such a failure is transient, so on Windows it is retried for
a short bounded time before it counts. A read the launch cannot do without (the
frozen telemetry policy) waits longer, with backoff
(``STARTUP_RETRY_DELAYS_SECONDS``).

POSIX has no sharing violations: a ``PermissionError`` there is real and is
raised at once, exactly as before.
"""

from __future__ import annotations

import os
import time
from pathlib import Path
from typing import Callable, Optional, Sequence, TypeVar

__all__ = [
    "REPLACE_RETRY_ATTEMPTS",
    "SHARING_RETRY_ATTEMPTS",
    "SHARING_RETRY_DELAY_SECONDS",
    "STARTUP_RETRY_DELAYS_SECONDS",
    "read_bytes",
    "read_text",
    "replace",
    "retries_sharing_violations",
    "retrying_sharing_violations",
]

#: At most ``(attempts - 1) * delay`` (175 ms) of waiting per operation.
SHARING_RETRY_ATTEMPTS = 8
SHARING_RETRY_DELAY_SECONDS = 0.025

#: More attempts for atomic file replacement: when many writers or antivirus
#: collide on the same target on Windows, each wave of ``MoveFileExW`` lets
#: only one or two succeed, so 8 synchronized attempts can be exhausted even
#: when every collision is transient. Still bounded (~0.6 s at 25 ms).
REPLACE_RETRY_ATTEMPTS = 24

#: The waits between attempts of a start-up read whose failure stops the launch:
#: doubling from 25 ms, about 1.6 s in all. Third-party antivirus can hold a
#: freshly written file longer than the 175 ms above; the plugin gives a launch
#: far longer (60 s on Windows). Reads repeated during a chat keep the short budget.
STARTUP_RETRY_DELAYS_SECONDS = (0.025, 0.05, 0.1, 0.2, 0.4, 0.8)

_T = TypeVar("_T")


def retries_sharing_violations(enabled: Optional[bool] = None) -> bool:
    """Whether ``PermissionError`` is retried: on Windows unless overridden."""
    return os.name == "nt" if enabled is None else enabled


def _retrying(
    operation: Callable[[], _T],
    *,
    enabled: Optional[bool],
    sleep: Callable[[float], None],
    attempts: int,
    delay: float,
    delays: Optional[Sequence[float]],
) -> _T:
    """Run ``operation``; on ``PermissionError`` wait each of ``delays`` and try again.

    ``delays`` defaults to ``attempts - 1`` waits of ``delay``. The last failure is raised.
    """
    if not retries_sharing_violations(enabled):
        return operation()
    waits = tuple(delays) if delays is not None else (delay,) * max(attempts - 1, 0)
    for wait in waits:
        try:
            return operation()
        except PermissionError:
            sleep(wait)
    return operation()


def retrying_sharing_violations(
    operation: Callable[[], _T],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = SHARING_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
) -> _T:
    """Run ``operation``, retrying a transient sharing violation like the reads here.

    For an operation on a shared file that is not a plain read or replace (the
    proxy's spill file, which the plugin renames to claim it). At most
    ``(attempts - 1) * delay`` of waiting, and none off Windows.
    """
    return _retrying(
        operation,
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
        delays=None,
    )


def read_text(
    path: str | os.PathLike[str],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = SHARING_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
    delays: Optional[Sequence[float]] = None,
) -> str:
    """``Path(path).read_text(encoding="utf-8")``, retrying a transient sharing violation."""
    return _retrying(
        lambda: Path(path).read_text(encoding="utf-8"),
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
        delays=delays,
    )


def read_bytes(
    path: str | os.PathLike[str],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = SHARING_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
    delays: Optional[Sequence[float]] = None,
) -> bytes:
    """``Path(path).read_bytes()``, retrying a transient sharing violation."""
    return _retrying(
        lambda: Path(path).read_bytes(),
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
        delays=delays,
    )


def replace(
    source: str | os.PathLike[str],
    target: str | os.PathLike[str],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = REPLACE_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
) -> None:
    """``os.replace(source, target)``, retrying a transient sharing violation."""
    _retrying(
        lambda: os.replace(source, target),
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
        delays=None,
    )
