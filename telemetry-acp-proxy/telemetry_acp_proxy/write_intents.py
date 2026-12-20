"""Write-intent notices: tell the IDE which file a study agent is about to write (decision 09).

A study agent writes a file through ACP ``fs/write_text_file`` (an agent->host
request). Before the proxy forwards that request, :class:`WriteIntentTracker`
posts ``{"op": "begin", "intent_id", "acp_session_id", "path"}`` to the
plugin's loopback IPC endpoint (``/write-intent``, the spool's capability), so
the IDE knows the change is the study agent's before AI Assistant can apply it.
The host's response to that request ends the window (``{"op": "end",
"intent_id"}``; the IDE keeps it one more second). A JSON-RPC error answer (the
host refused the write) ends it at once: ``{"op": "end", "intent_id",
"immediate": true}`` (issue 22).

Guarantees:

* a write is never held back for more than ``timeout`` (one second): on a
  timeout, an HTTP error (404 from a plugin without the endpoint, 403 once the
  session ended) or any other failure the request is forwarded anyway and the
  notice is counted as failed (the IDE then marks that change ``unknown``).
  There is no retry;
* the forwarded bytes are never touched: the hook only reads parsed frames;
* an ``end`` never holds back the host->agent direction: one background worker
  posts it;
* the path goes to the loopback endpoint only, never into a diagnostic, a status
  document, a canonical event or the spill. Diagnostics name a failure by its
  kind (``timeout``, ``status 404``, an exception class), never by its message.
"""

from __future__ import annotations

import json
import queue
import secrets
import threading
import time
from collections import OrderedDict
from typing import Any, Callable, Mapping, Optional, Sequence

from .framing import Frame
from .observe import AcpDirection

__all__ = [
    "DEFAULT_TIMEOUT_SECONDS",
    "WRITE_TEXT_FILE_METHOD",
    "WriteIntentTracker",
]

#: The ACP method an agent writes a file with.
WRITE_TEXT_FILE_METHOD = "fs/write_text_file"

#: The longest a write waits for its ``begin`` notice before it is forwarded anyway.
DEFAULT_TIMEOUT_SECONDS = 1.0

#: Writes awaiting the host's answer that are remembered (the oldest is forgotten
#: first; its intent then expires in the IDE after 120 s).
MAX_PENDING = 512

#: The plugin refuses a longer path (its notice body is capped at 16 KiB).
MAX_PATH_LENGTH = 4096

#: How long the proxy's shutdown waits for the ends of writes the host never answered.
CLOSE_TIMEOUT_SECONDS = 0.5

#: Posts one notice and returns the HTTP status (2xx: recorded); raises on a transport
#: failure. Production: ``LocalSpoolClient.post_write_intent``.
Notifier = Callable[[Mapping[str, Any]], int]

_STOP = object()


def _request_key(request_id: Any) -> Optional[str]:
    """A hashable form of a JSON-RPC id (``1`` and ``"1"`` stay distinct)."""
    try:
        return json.dumps(request_id, sort_keys=True)
    except (TypeError, ValueError):
        return None


class WriteIntentTracker:
    """Announces a study agent's ``fs/write_text_file`` to the IDE before it is forwarded.

    :meth:`before_forward` is the forwarder's hook (``AcpForwarder(before_forward=...)``):
    it runs on the pump threads, outside every lock, before a chunk is written to
    the other side. Thread-safe.
    """

    def __init__(
        self,
        notify: Notifier,
        *,
        timeout: float = DEFAULT_TIMEOUT_SECONDS,
        diagnostics: Optional[Callable[[str], None]] = None,
        intent_ids: Optional[Callable[[], str]] = None,
    ) -> None:
        if timeout <= 0:
            raise ValueError("timeout must be positive")
        self._notify = notify
        self._timeout = timeout
        self._diagnostics = diagnostics
        self._intent_ids = intent_ids or (lambda: secrets.token_hex(8))
        self._lock = threading.Lock()
        self._pending: "OrderedDict[str, str]" = OrderedDict()
        self._count = 0
        self._failed = 0
        self._failure_reported = False
        # Room for every pending write's end plus as many answered ones in flight.
        self._ends: "queue.Queue[Any]" = queue.Queue(maxsize=2 * MAX_PENDING)
        self._end_worker: Optional[threading.Thread] = None
        self._closed = False

    # -- the forwarder hook ---------------------------------------------------

    def before_forward(self, direction: AcpDirection, frames: Sequence[Frame]) -> None:
        """Announce writes in an agent->host chunk; end them on the host's answer."""
        for frame in frames:
            if not frame.ok or not isinstance(frame.payload, dict):
                continue
            message = frame.payload
            if direction is AcpDirection.AGENT_TO_HOST:
                if message.get("method") == WRITE_TEXT_FILE_METHOD and "id" in message:
                    self._on_write_request(message)
            elif "method" not in message and "id" in message and (
                "result" in message or "error" in message
            ):
                self._on_response(message)

    # -- counters ---------------------------------------------------------------

    def counters(self) -> dict[str, int]:
        """``write_intents_count`` (writes seen) and ``write_intents_failed_count``
        (writes forwarded without an acknowledged notice): counts only, never a path."""
        with self._lock:
            return {
                "write_intents_count": self._count,
                "write_intents_failed_count": self._failed,
            }

    @property
    def active(self) -> bool:
        """Whether this chat wrote anything yet (the counters are reported from then on)."""
        with self._lock:
            return self._count > 0

    def close(self, timeout: float = CLOSE_TIMEOUT_SECONDS) -> None:
        """End the writes the host never answered and stop the worker (bounded, best effort)."""
        deadline = time.monotonic() + timeout
        with self._lock:
            if self._closed:
                return
            self._closed = True
            leftovers = list(self._pending.values())
            self._pending.clear()
        for intent_id in leftovers:
            self._enqueue_end(intent_id)
        worker = self._end_worker
        if worker is None:
            return
        try:
            self._ends.put(_STOP, timeout=max(0.0, deadline - time.monotonic()))
        except queue.Full:
            return
        worker.join(max(0.0, deadline - time.monotonic()))

    # -- internals -------------------------------------------------------------

    def _on_write_request(self, message: Mapping[str, Any]) -> None:
        params = message.get("params")
        path = params.get("path") if isinstance(params, Mapping) else None
        session = params.get("sessionId") if isinstance(params, Mapping) else None
        key = _request_key(message.get("id"))
        with self._lock:
            self._count += 1
        if not isinstance(path, str) or not path or len(path) > MAX_PATH_LENGTH or key is None:
            self._failed_notice("unannounceable")
            return
        intent_id = self._intent_ids()
        with self._lock:
            self._pending[key] = intent_id
            self._pending.move_to_end(key)
            while len(self._pending) > MAX_PENDING:
                self._pending.popitem(last=False)
        notice = {
            "op": "begin",
            "intent_id": intent_id,
            "acp_session_id": session if isinstance(session, str) else None,
            "path": path,
        }
        failure = self._begin(notice)
        if failure is not None:
            self._failed_notice(failure)

    def _on_response(self, message: Mapping[str, Any]) -> None:
        key = _request_key(message.get("id"))
        if key is None:
            return
        with self._lock:
            intent_id = self._pending.pop(key, None)
        if intent_id is not None:
            # A refused write (a JSON-RPC error answer) changed nothing: its intent ends
            # without the IDE's grace, so another chat's write to the file meanwhile is
            # never credited to this chat (issue 22, review 3.3).
            self._enqueue_end(intent_id, immediate="error" in message)

    def _begin(self, notice: Mapping[str, Any]) -> Optional[str]:
        """Post ``notice`` and wait at most ``timeout``; ``None`` when acknowledged,
        otherwise the failure's kind (never its message, which could name the file)."""
        done = threading.Event()
        outcome: list[Optional[str]] = ["timeout"]

        def post() -> None:
            try:
                status = int(self._notify(notice))
                outcome[0] = None if 200 <= status < 300 else f"status {status}"
            except Exception as error:  # noqa: BLE001 - any failure forwards anyway
                outcome[0] = type(error).__name__
            finally:
                done.set()

        try:
            threading.Thread(target=post, name="proxy-write-intent", daemon=True).start()
        except RuntimeError as error:  # no thread for the notice: forward anyway
            return type(error).__name__
        if not done.wait(self._timeout):
            return "timeout"
        return outcome[0]

    def _enqueue_end(self, intent_id: str, *, immediate: bool = False) -> None:
        self._ensure_end_worker()
        notice: dict[str, Any] = {"op": "end", "intent_id": intent_id}
        if immediate:
            notice["immediate"] = True
        try:
            self._ends.put_nowait(notice)
        except queue.Full:
            pass  # the IDE lets the intent expire on its own

    def _ensure_end_worker(self) -> None:
        with self._lock:
            if self._end_worker is not None:
                return
            worker = threading.Thread(target=self._post_ends, name="proxy-write-intent-end", daemon=True)
            self._end_worker = worker
        worker.start()

    def _post_ends(self) -> None:
        while True:
            notice = self._ends.get()
            if notice is _STOP:
                return
            try:
                self._notify(notice)
            except Exception:  # noqa: BLE001 - an unended intent expires in the IDE
                pass

    def _failed_notice(self, kind: str) -> None:
        with self._lock:
            self._failed += 1
            first = not self._failure_reported
            self._failure_reported = True
        if first and self._diagnostics is not None:
            self._diagnostics(
                "proxy: a write-intent notice was not acknowledged "
                f"({kind}); the write was forwarded and the IDE marks it unknown "
                "(further failures are counted only)"
            )
