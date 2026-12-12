"""Crash-safe spill of telemetry the IDE's spool could not take.

The proxy hands canonical, privacy-filtered events to the plugin's loopback
spool (``spool_client``). When the IDE is gone (crashed, killed, powered off
mid-chat) that endpoint refuses connections, and the in-memory delivery queue
could only drop what it holds. With ``--spill-dir`` the proxy instead appends,
for the plugin to import into its durable spool at its next activation:

* a batch whose delivery failed on the *transport* (connection refused, reset,
  timeout); a batch a live spool answered (a 2xx or 4xx: a rejection) is never
  spilled, one it answered only with a 5xx (it could not store it) is;
* everything still queued or in flight when the shutdown flush window closes,
  the chat's end report included.

File format (``SPILL_VERSION`` "1"): ``<dir>/<16 hex>.jsonl``, one file per
proxy process, one JSON object per line and per delivery batch::

    {"spill_version": "1", "schema_version": "1", "emitter_id": "acp-proxy:...",
     "agent_run_id": "...", "policy_digest": "...", "proxy_digest": "...",
     "events": [<canonical event>, ...]}

``events`` holds exactly what the spool POST would have carried: canonical
events that already passed the privacy gate. The envelope only adds what an
import needs to check and attribute them. The local capability, tokens, raw ACP
frames and anything the privacy gate removed are never written.

Rules:

* the directory is never created: when it is missing (the plugin erased or
  quarantined it) or is not a directory nothing is written, and the caller
  counts the loss exactly as before;
* every write is open (append), write, fsync, close, so a crash or kill
  leaves at most one truncated last line, which the import ignores; the file is
  never held open between writes, so the plugin can claim it (rename) between
  them, and a later write simply starts a new file under the same name. On
  Windows the open rides out a short sharing violation (``shared_files``);
* a write that failed part-way (disk full, I/O error) leaves a partial line:
  the next write starts with a newline, so only that one line is malformed, and
  a batch counts as written only once its whole line was written and flushed;
* the bytes one process writes are capped (``DEFAULT_MAX_SPILL_BYTES``), and a
  line longer than ``MAX_LINE_BYTES`` (the plugin's import limit) is never
  written; such a batch is skipped, never the ones after it. The chat's end
  report and the agent crash report go first and have a small reserve past the
  cap (``PRIORITY_RESERVE_BYTES``).
"""

from __future__ import annotations

import errno
import json
import os
import secrets
import threading
import time
from typing import Any, Callable, Mapping, Optional, Sequence

from . import shared_files

__all__ = [
    "DEFAULT_MAX_SPILL_BYTES",
    "MAX_LINE_BYTES",
    "PRIORITY_RESERVE_BYTES",
    "SPILL_DIR_ENV_VAR",
    "SPILL_FILE_SUFFIX",
    "SPILL_VERSION",
    "SpillOutcome",
    "SpillWriter",
    "resolve_spill_dir",
]

#: Version of the line format above; the plugin imports only versions it knows.
SPILL_VERSION = "1"

#: The spool payload schema the ``events`` follow (``spool_client.SCHEMA_VERSION``).
SCHEMA_VERSION = "1"

SPILL_FILE_SUFFIX = ".jsonl"

#: Environment fallback for ``--spill-dir`` (the ACP host entry persists it).
SPILL_DIR_ENV_VAR = "CODE4ME_RESEARCH_SPILL_DIR"

#: Upper bound of the bytes one proxy process spills; beyond it batches are
#: dropped and counted as before. Hundreds of metadata-only events fit easily.
DEFAULT_MAX_SPILL_BYTES = 4 * 1024 * 1024

#: Longest line the plugin imports (its spool IPC body limit); never exceeded.
MAX_LINE_BYTES = 2_000_000

#: Bytes past the cap that only a priority batch (the chat's end report, the
#: agent crash report: one small line each) may use, so they still land once
#: earlier batches have filled the spill file.
PRIORITY_RESERVE_BYTES = 64 * 1024

#: Append-only, never through a symbolic link where the platform can refuse one,
#: and binary on Windows (no newline translation by the C runtime).
_OPEN_FLAGS = (
    os.O_WRONLY
    | os.O_APPEND
    | os.O_CREAT
    | getattr(os, "O_BINARY", 0)
    | getattr(os, "O_NOFOLLOW", 0)
)

#: The system calls a write makes (seams for tests: a sharing violation on open,
#: a write cut short).
_os_open = os.open
_os_write = os.write
_os_fsync = os.fsync


def resolve_spill_dir(
    spill_dir: Optional[str],
    environment: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Resolve the spill directory: ``--spill-dir`` then the entry environment.

    The flag wins; ``CODE4ME_RESEARCH_SPILL_DIR`` is the durable fallback the
    ACP host entry persists. A blank value on either side resolves to ``None``
    (spilling off, behaviour unchanged).
    """
    if spill_dir is not None:
        stripped = spill_dir.strip()
        if stripped:
            return stripped
    source = os.environ if environment is None else environment
    token = source.get(SPILL_DIR_ENV_VAR)
    if token is None:
        return None
    stripped = token.strip()
    return stripped or None


def _event_json(event: Any) -> Any:
    """The JSON form the spool POST carries (``model_dump(mode="json")``)."""
    dump = getattr(event, "model_dump", None)
    return dump(mode="json") if callable(dump) else event


class SpillOutcome(int):
    """What one :meth:`SpillWriter.write` appended: the number of batches written
    (this ``int``), and ``written``, per batch in the order given, whether its
    whole line was written and flushed."""

    written: tuple[bool, ...]

    def __new__(cls, written: Sequence[bool]) -> "SpillOutcome":
        flags = tuple(bool(flag) for flag in written)
        outcome = super().__new__(cls, sum(flags))
        outcome.written = flags
        return outcome


class SpillWriter:
    """Appends undeliverable batches to this process's spill file (thread-safe)."""

    def __init__(
        self,
        directory: str,
        *,
        emitter_id: str,
        agent_run_id: Optional[str] = None,
        policy_digest: Optional[str] = None,
        proxy_digest: str = "",
        max_bytes: int = DEFAULT_MAX_SPILL_BYTES,
        file_token: Optional[str] = None,
        diagnostics: Optional[Callable[[str], None]] = None,
        retry_sharing_violations: Optional[bool] = None,
        sleep: Callable[[float], None] = time.sleep,
    ) -> None:
        """``retry_sharing_violations`` and ``sleep`` drive the open's retry of a
        sharing violation (``shared_files``; Windows only by default)."""
        if max_bytes < 0:
            raise ValueError("max_bytes must not be negative")
        self.directory = os.path.abspath(directory)
        self.path = os.path.join(
            self.directory, f"{file_token or secrets.token_hex(8)}{SPILL_FILE_SUFFIX}"
        )
        self.max_bytes = max_bytes
        self._envelope = {
            "spill_version": SPILL_VERSION,
            "schema_version": SCHEMA_VERSION,
            "emitter_id": emitter_id,
            "agent_run_id": agent_run_id,
            "policy_digest": policy_digest,
            "proxy_digest": proxy_digest,
        }
        self._diagnostics = diagnostics
        self._retry_sharing_violations = retry_sharing_violations
        self._sleep = sleep
        self._lock = threading.Lock()
        self._written = 0
        # A write failed part-way: the file may end in a partial line.
        self._dirty = False
        self._reported: set[str] = set()

    @property
    def bytes_written(self) -> int:
        """Bytes this process has durably appended so far."""
        with self._lock:
            return self._written

    def _line(self, events: Sequence[Any]) -> bytes:
        document = dict(self._envelope)
        document["events"] = [_event_json(event) for event in events]
        # ASCII escapes, exactly like the spool POST: one physical line per batch.
        return (json.dumps(document, sort_keys=True, separators=(",", ":")) + "\n").encode("utf-8")

    def _report_once(self, kind: str, message: str) -> None:
        if kind in self._reported:
            return
        self._reported.add(kind)
        if self._diagnostics is not None:
            self._diagnostics(message)


    def write(
        self,
        batches: Sequence[Sequence[Any]],
        *,
        priority: Optional[Sequence[bool]] = None,
    ) -> SpillOutcome:
        """Append each batch as one line; return, per batch, whether it was written.

        A batch that cannot be encoded, whose line exceeds ``MAX_LINE_BYTES``, or
        that no longer fits under the byte cap is skipped and the others still go
        out. Batches flagged in ``priority`` (the chat's end report, the agent
        crash report) are written first and may use ``PRIORITY_RESERVE_BYTES``
        past the cap. All the lines go out in one open/write/fsync/close; the
        open rides out a transient Windows sharing violation (the plugin's
        drainer renaming the file, antivirus scanning it), at most
        ``shared_files.SHARING_RETRY_ATTEMPTS - 1`` waits of
        ``SHARING_RETRY_DELAY_SECONDS`` (175 ms), none off Windows. A batch
        counts as written only when its whole line was written and the fsync
        succeeded. Never raises.
        """
        items = [list(events) for events in batches]
        written = [False] * len(items)
        first = [
            bool(priority[index]) if priority is not None and index < len(priority) else False
            for index in range(len(items))
        ]
        encoded: list[tuple[int, bytes]] = []
        # Stable: the priority batches first, each group in the order given.
        for index in sorted(range(len(items)), key=lambda position: not first[position]):
            try:
                line = self._line(items[index])
            except (TypeError, ValueError) as error:
                self._report_once("encode", f"proxy: cannot encode a batch for the spill file: {error}")
                continue
            if len(line) > MAX_LINE_BYTES:
                self._report_once(
                    "line", f"proxy: a batch exceeds the spill line limit ({MAX_LINE_BYTES} bytes); dropping it"
                )
                continue
            encoded.append((index, line))
        if not encoded:
            return SpillOutcome(written)
        with self._lock:
            if not os.path.isdir(self.directory):
                self._report_once(
                    "missing",
                    "proxy: the spill directory is gone; telemetry the spool cannot take is dropped",
                )
                return SpillOutcome(written)
            # A write cut short left a partial line: end it first, so the next
            # line is whole (the import skips the empty and malformed lines).
            prefix = b"\n" if self._dirty else b""
            total = self._written + len(prefix)
            fitting: list[tuple[int, bytes]] = []
            for index, line in encoded:
                limit = self.max_bytes + (PRIORITY_RESERVE_BYTES if first[index] else 0)
                if total + len(line) > limit:
                    self._report_once(
                        "cap",
                        f"proxy: spill limit reached ({self.max_bytes} bytes); "
                        "further telemetry the spool cannot take is dropped",
                    )
                    continue
                fitting.append((index, line))
                total += len(line)
            if not fitting:
                return SpillOutcome(written)
            data = prefix + b"".join(line for _index, line in fitting)
            appended, flushed = self._append(data)
            self._written += appended
            self._dirty = appended < len(data) or not flushed
            if flushed:
                end = len(prefix)
                for index, line in fitting:
                    end += len(line)
                    written[index] = end <= appended
            return SpillOutcome(written)

    def _append(self, data: bytes) -> tuple[int, bool]:
        """Append ``data`` in one open/write/fsync/close (lock held).

        Returns how many bytes reached the file and whether they were flushed
        (fsync succeeded). After a write that failed part-way the bytes written
        so far are still flushed, so the whole lines among them count.
        """
        try:
            descriptor = shared_files.retrying_sharing_violations(
                lambda: _os_open(self.path, _OPEN_FLAGS, 0o600),
                retry_sharing_violations=self._retry_sharing_violations,
                sleep=self._sleep,
            )
        except OSError as error:
            self._report_once("io", f"proxy: cannot write the spill file: {error}")
            return 0, False
        appended = 0
        flushed = False
        try:
            view = memoryview(data)
            try:
                while appended < len(data):
                    count = _os_write(descriptor, view[appended:])
                    if count <= 0:
                        raise OSError(errno.EIO, "the spill file took no bytes")
                    appended += count
            except OSError as error:
                self._report_once("io", f"proxy: cannot write the spill file: {error}")
            if appended:
                try:
                    _os_fsync(descriptor)
                    flushed = True
                except OSError as error:
                    self._report_once("io", f"proxy: cannot write the spill file: {error}")
        finally:
            try:
                os.close(descriptor)
            except OSError as error:
                flushed = False
                self._report_once("io", f"proxy: cannot write the spill file: {error}")
        return appended, flushed
