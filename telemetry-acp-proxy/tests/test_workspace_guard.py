"""Tests for the #5-lite cross-window workspace guard."""

from __future__ import annotations

import json

from telemetry_acp_proxy.framing import FrameReader, encode_message
from telemetry_acp_proxy.observe import AcpDirection
from telemetry_acp_proxy.workspace_guard import (
    WORKSPACE_MISMATCH_CODE,
    WORKSPACE_MISMATCH_MESSAGE,
    WorkspaceGuard,
)


def _send(guard: WorkspaceGuard, payload: dict):
    raw = encode_message(payload)
    frames = FrameReader().feed(raw)
    return guard.intercept(AcpDirection.HOST_TO_AGENT, raw, frames, 0)


def test_allows_matching_workspace_and_subdirectories(tmp_path):
    root = tmp_path / "project-a"
    sub = root / "src" / "pkg"
    sub.mkdir(parents=True)
    guard = WorkspaceGuard(str(root))

    assert _send(guard, {"jsonrpc": "2.0", "id": 1, "method": "session/new", "params": {"cwd": str(root)}}) is None
    assert _send(guard, {"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": str(sub)}}) is None
    assert guard.refused == 0


def test_allows_absent_or_blank_cwd(tmp_path):
    root = tmp_path / "project-a"
    root.mkdir()
    guard = WorkspaceGuard(str(root))

    assert _send(guard, {"jsonrpc": "2.0", "id": 1, "method": "session/new", "params": {}}) is None
    assert _send(guard, {"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": "  "}}) is None
    assert guard.refused == 0


def test_refuses_mismatched_workspace_without_leaking_paths(tmp_path):
    root_a = tmp_path / "project-a"
    root_b = tmp_path / "project-b"
    root_a.mkdir()
    root_b.mkdir()
    callbacks = []
    guard = WorkspaceGuard(str(root_a), on_mismatch=lambda: callbacks.append(True))

    reply = _send(guard, {"jsonrpc": "2.0", "id": 42, "method": "session/new", "params": {"cwd": str(root_b)}})

    assert reply is not None
    parsed = json.loads(reply.decode("utf-8").strip())
    assert parsed["id"] == 42
    assert parsed["error"]["code"] == WORKSPACE_MISMATCH_CODE
    assert parsed["error"]["message"] == WORKSPACE_MISMATCH_MESSAGE
    assert str(root_a) not in parsed["error"]["message"]
    assert str(root_b) not in parsed["error"]["message"]
    assert guard.refused == 1
    assert callbacks == [True]


def test_ignores_other_methods_and_agent_direction(tmp_path):
    root_a = tmp_path / "project-a"
    root_b = tmp_path / "project-b"
    root_a.mkdir()
    root_b.mkdir()
    guard = WorkspaceGuard(str(root_a))

    assert _send(guard, {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"cwd": str(root_b)}}) is None
    raw = encode_message({"jsonrpc": "2.0", "id": 1, "method": "session/new", "params": {"cwd": str(root_b)}})
    frames = FrameReader().feed(raw)
    assert guard.intercept(AcpDirection.AGENT_TO_HOST, raw, frames, 0) is None
    assert guard.refused == 0


def test_refuses_mismatched_session_new_in_fragmented_and_combined_chunks(tmp_path):
    root_a = tmp_path / "project-a"
    root_b = tmp_path / "project-b"
    root_a.mkdir()
    root_b.mkdir()
    guard = WorkspaceGuard(str(root_a))

    # Fragmented across two pipe reads: completing chunk must still refuse.
    raw = encode_message({"jsonrpc": "2.0", "id": 9, "method": "session/new", "params": {"cwd": str(root_b)}})
    reader = FrameReader()
    part1, part2 = raw[:15], raw[15:]
    f1 = reader.feed(part1)
    assert guard.intercept(AcpDirection.HOST_TO_AGENT, part1, f1, reader.buffered_bytes) is None
    f2 = reader.feed(part2)
    reply = guard.intercept(AcpDirection.HOST_TO_AGENT, part2, f2, reader.buffered_bytes)
    assert reply is not None
    assert json.loads(reply.decode("utf-8").strip())["id"] == 9

    # Combined multi-frame chunk: must still refuse mismatched session/new.
    combined = encode_message({"jsonrpc": "2.0", "id": 10, "method": "ping"}) + encode_message(
        {"jsonrpc": "2.0", "id": 11, "method": "session/new", "params": {"cwd": str(root_b)}}
    )
    frames = FrameReader().feed(combined)
    reply2 = guard.intercept(AcpDirection.HOST_TO_AGENT, combined, frames, 0)
    assert reply2 is not None
    assert json.loads(reply2.decode("utf-8").strip())["id"] == 11
    assert guard.refused == 2
