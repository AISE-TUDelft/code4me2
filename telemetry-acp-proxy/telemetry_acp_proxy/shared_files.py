"""Files the plugin and other proxies replace while this proxy reads them.

The capability file and the delivery status file are shared: the plugin rewrites
the capability file (temp file, then an atomic move) and every chat's proxy reads
and replaces the same status file. The plugin also writes the inference
credential file and the telemetry policy file that a proxy reads at start-up,
where one failed read fails the launch closed. On Windows a file that another process has
open cannot be replaced, and a file that is being replaced or scanned by
antivirus can briefly refuse to open; both surface as ``PermissionError`` (a
sharing violation). Such a failure is transient, so on Windows it is retried for
a short bounded time before it counts.

POSIX has no sharing violations: a ``PermissionError`` there is real and is
raised at once, exactly as before.
"""

from __future__ import annotations

import os
import time
from pathlib import Path
from typing import Callable, Optional, TypeVar

__all__ = [
    "SHARING_RETRY_ATTEMPTS",
    "SHARING_RETRY_DELAY_SECONDS",
    "read_bytes",
    "read_text",
    "replace",
    "retries_sharing_violations",
]

#: At most ``(attempts - 1) * delay`` (175 ms) of waiting per operation.
SHARING_RETRY_ATTEMPTS = 8
SHARING_RETRY_DELAY_SECONDS = 0.025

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
) -> _T:
    if not retries_sharing_violations(enabled):
        return operation()
    for attempt in range(1, attempts + 1):
        try:
            return operation()
        except PermissionError:
            if attempt >= attempts:
                raise
            sleep(delay)
    raise AssertionError("unreachable")  # pragma: no cover - the loop returns or raises


def read_text(
    path: str | os.PathLike[str],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = SHARING_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
) -> str:
    """``Path(path).read_text(encoding="utf-8")``, retrying a transient sharing violation."""
    return _retrying(
        lambda: Path(path).read_text(encoding="utf-8"),
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
    )


def read_bytes(
    path: str | os.PathLike[str],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = SHARING_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
) -> bytes:
    """``Path(path).read_bytes()``, retrying a transient sharing violation."""
    return _retrying(
        lambda: Path(path).read_bytes(),
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
    )


def replace(
    source: str | os.PathLike[str],
    target: str | os.PathLike[str],
    *,
    retry_sharing_violations: Optional[bool] = None,
    sleep: Callable[[float], None] = time.sleep,
    attempts: int = SHARING_RETRY_ATTEMPTS,
    delay: float = SHARING_RETRY_DELAY_SECONDS,
) -> None:
    """``os.replace(source, target)``, retrying a transient sharing violation."""
    _retrying(
        lambda: os.replace(source, target),
        enabled=retry_sharing_violations,
        sleep=sleep,
        attempts=attempts,
        delay=delay,
    )
