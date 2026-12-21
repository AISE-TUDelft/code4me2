"""Refuse host ``session/new`` requests whose ``cwd`` belongs to another window.

When a participant has two project windows open in JetBrains AI Chat, the ACP
picker lists one context-scoped entry per window. Picking Window A's entry
while chatting in Window B would otherwise attribute Window B's chat to Window
A's context and stop Window B's chat when Window A closes.

With ``--workspace <dir>`` configured, this interceptor checks ``params.cwd`` on
``session/new`` requests:
- When ``cwd`` is absent or blank, the request is allowed (hosts that omit
  ``cwd`` continue to work).
- When ``cwd`` resolves to the registered workspace root or any subdirectory
  beneath it (following symlinks and normalizing Windows case), it is allowed.
- When ``cwd`` resolves outside the registered workspace root, the proxy
  answers with a JSON-RPC error instructing the participant to pick the entry
  matching their active project window (never echoing filesystem paths).
"""

from __future__ import annotations

import os
import threading
from typing import Any, Callable, Mapping, Optional

from .framing import Frame, encode_message
from .observe import AcpDirection

__all__ = [
    "SESSION_NEW_METHOD",
    "WORKSPACE_MISMATCH_CODE",
    "WORKSPACE_MISMATCH_MESSAGE",
    "WorkspaceGuard",
]

SESSION_NEW_METHOD = "session/new"
WORKSPACE_MISMATCH_CODE = -32000
WORKSPACE_MISMATCH_MESSAGE = (
    "This Code4Me entry belongs to a different open project window. "
    "Select the Code4Me Research Proxy entry matching this project."
)


def _legal_jsonrpc_id(value: Any) -> bool:
    return isinstance(value, (str, int, float)) and not isinstance(value, bool)


def _canonical_path(path: str) -> Optional[str]:
    text = path.strip()
    if not text:
        return None
    try:
        return os.path.normcase(os.path.realpath(text))
    except OSError:
        return None


def _within_workspace(expected_root: str, candidate: str) -> bool:
    try:
        return os.path.commonpath([expected_root, candidate]) == expected_root
    except ValueError:
        # Different drives on Windows.
        return False


class WorkspaceGuard:
    """Thread-safe interceptor refusing ``session/new`` for mismatched ``cwd``."""

    def __init__(
        self,
        expected_workspace: str,
        *,
        on_mismatch: Optional[Callable[[], None]] = None,
    ) -> None:
        self._expected_root = _canonical_path(expected_workspace)
        self._on_mismatch = on_mismatch
        self._lock = threading.Lock()
        self._pending_host_wire_bytes = 0
        self.refused = 0

    def intercept(
        self,
        direction: AcpDirection,
        chunk: bytes,
        frames: list[Frame],
        buffered_partial: int,
    ) -> Optional[bytes]:
        if direction != AcpDirection.HOST_TO_AGENT or self._expected_root is None:
            return None
        with self._lock:
            self._pending_host_wire_bytes += len(chunk) - sum(len(frame.raw) for frame in frames)
        if not frames:
            return None
        # Evaluate every completed frame in the chunk (including multi-frame
        # bursts and the completing chunk of a fragmented frame) so a mismatched
        # session/new can never slip past the guard.
        replies: list[bytes] = []
        for frame in frames:
            if not frame.ok:
                continue
            payload = frame.payload
            if not isinstance(payload, Mapping) or payload.get("method") != SESSION_NEW_METHOD:
                continue
            message_id = payload.get("id")
            if not _legal_jsonrpc_id(message_id):
                continue
            params = payload.get("params")
            if not isinstance(params, Mapping):
                continue
            raw_cwd = params.get("cwd")
            if not isinstance(raw_cwd, str) or not raw_cwd.strip():
                # Absent cwd: fail open so hosts that omit cwd keep working.
                continue
            resolved_cwd = _canonical_path(raw_cwd)
            if resolved_cwd is None or _within_workspace(self._expected_root, resolved_cwd):
                continue
            replies.append(
                encode_message(
                    {
                        "jsonrpc": "2.0",
                        "id": message_id,
                        "error": {
                            "code": WORKSPACE_MISMATCH_CODE,
                            "message": WORKSPACE_MISMATCH_MESSAGE,
                        },
                    },
                    framing=frame.framing,
                )
            )
        if not replies:
            return None
        with self._lock:
            self.refused += len(replies)
        if self._on_mismatch is not None:
            for _ in replies:
                self._on_mismatch()
        return b"".join(replies)
