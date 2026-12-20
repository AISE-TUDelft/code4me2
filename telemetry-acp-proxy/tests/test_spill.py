"""``--spill-dir``: telemetry the IDE's spool cannot be reached for is spilled, not lost.

When the IDE dies mid-chat its loopback spool refuses connections, and the
proxy used to retry every batch three times, drop it, and drop whatever the
shutdown flush window left, the chat's end report included. With a spill
directory the proxy appends exactly the privacy-filtered events it could not
deliver because of a transport failure (never a rejection from a live spool)
and what the shutdown window leaves to ``<dir>/<hex>.jsonl``, for the plugin's
next activation to import. The directory is never created, the file is capped,
and shutdown takes no longer.
"""

from __future__ import annotations

import errno
import http.client
import io
import json
import os
import queue as queue_module
import shutil
import socket
import stat
import sys
import threading
import time
import urllib.error
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

from conftest import fixture_path, python_digest, sha256_digest  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy import spill as spill_module
from telemetry_acp_proxy import spool_client
from telemetry_acp_proxy.delivery import DeliveryBatch, DeliveryQueue, DeliveryUnreachable
from telemetry_acp_proxy.framing import encode_message
from telemetry_acp_proxy.normalize import ProxyNormalizer
from telemetry_acp_proxy.observe import AcpDirection, Observer
from telemetry_acp_proxy.spill import SPILL_DIR_ENV_VAR, SpillWriter, resolve_spill_dir
from telemetry_acp_proxy.spool_client import LocalSpoolClient, is_transport_failure

from research.telemetry.chat_lifecycle import (
    END_REASON_AGENT_EXITED,
    END_REASON_HOST_CLOSED,
    END_REASON_KEY,
)
from research.telemetry.privacy import PrivacyPolicy, filter_event

from test_chat_lifecycle import _prompt, _stub_process, _wait_closed  # type: ignore[import-not-found]
from test_initialize_replay import _MemoryChannel  # type: ignore[import-not-found]
from test_status_file import STATUS_DOCUMENT_KEYS, _agent_argv, _run_via_main  # type: ignore[import-not-found]

CAPABILITY = "cap-SPILL-CANARY-7f3a9c51"
SENTINEL = "spill-sentinel-prompt-text-91b2"
RUN_ID = "run-spill-1"
ENVELOPE_KEYS = {
    "spill_version",
    "schema_version",
    "emitter_id",
    "agent_run_id",
    "policy_digest",
    "proxy_digest",
    "events",
}

FRAMES = b"".join(
    encode_message(message)
    for message in (
        {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}},
        {"jsonrpc": "2.0", "id": 2, "method": "session/new", "params": {"cwd": "/w"}},
        _prompt(3, "chat-1"),
    )
)


def _policy(**overrides) -> PrivacyPolicy:
    fields = {
        "allowed_field_classes": ["SYSTEM", "BEHAVIORAL", "CODE_METADATA"],
        "content_allowed": False,
        "consent_active": True,
        "code_metadata_mode": "hash",
    }
    fields.update(overrides)
    policy = PrivacyPolicy.model_validate(fields)
    return policy.model_copy(update={"policy_digest": proxy_main.computed_policy_digest(policy)})


def _one_event():
    observed = Observer().observe(
        AcpDirection.HOST_TO_AGENT,
        encode_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}),
    )[0]
    return ProxyNormalizer().normalize_observed(observed)[0]


def _wait_until(predicate, timeout: float = 5.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.005)
    return predicate()


class _Endpoint:
    """A scripted spool transport: connection refused until ``up``; records attempts."""

    def __init__(self) -> None:
        self.up = False
        self.payloads: list[dict] = []
        self._lock = threading.Lock()

    @property
    def attempts(self) -> int:
        with self._lock:
            return len(self.payloads)

    def __call__(self, endpoint: str, capability: str, payload: dict) -> dict:
        with self._lock:
            self.payloads.append(json.loads(json.dumps(payload)))
        if not self.up:
            # What urllib raises when the IDE that served the spool is gone.
            raise urllib.error.URLError(ConnectionRefusedError(61, "Connection refused"))
        ids = [event["event_id"] for event in payload["events"]]
        return {"accepted": ids, "duplicate": [], "rejected": []}


def _install_spool(monkeypatch, transport, *, sleep=lambda _seconds: None) -> None:
    """The real client, with a scripted transport instead of the network."""
    real = spool_client.LocalSpoolClient

    def factory(endpoint, capability, **kwargs):
        return real(endpoint, capability, transport=transport, sleep=sleep, **kwargs)

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", factory)


def _record_deliverable(monkeypatch) -> list:
    """Everything that passed the privacy gate (what the spool POST carries)."""
    passed: list = []
    real = proxy_main._deliverable

    def recording(events, diagnostics):
        result = real(events, diagnostics)
        passed.extend(result)
        return result

    monkeypatch.setattr(proxy_main, "_deliverable", recording)
    return passed


def _spilled_lines(directory: Path) -> list[dict]:
    lines: list[dict] = []
    for path in sorted(directory.glob("*.jsonl")):
        data = path.read_bytes()
        # One LF-terminated line per batch, on every platform.
        assert data.endswith(b"\n") and b"\r\n" not in data
        lines.extend(json.loads(line) for line in data.split(b"\n") if line)
    return lines


def _has_spilled_line(directory: Path) -> bool:
    """True once at least one complete LF-terminated batch line is on disk.

    Safe to poll while the proxy is concurrently appending: an in-flight
    append may briefly expose an empty file or a mid-page partial tail before
    its terminating LF is visible, and on Windows a concurrent open may see a
    transient sharing violation. Full format validation belongs after the
    writer thread stops (``_spilled_lines``).
    """
    for path in directory.glob("*.jsonl"):
        try:
            data = path.read_bytes()
        except OSError:
            continue
        if any(line for line in data.split(b"\n")[:-1]):
            return True
    return False


def _spilled_events(directory: Path) -> list[dict]:
    return [event for line in _spilled_lines(directory) for event in line["events"]]


def _by_id(events) -> dict:
    return {event["event_id"]: event for event in events}


def _run_echo(
    *,
    spill_dir=None,
    status=None,
    diagnostics=None,
    policy=None,
    endpoint="http://127.0.0.1:9/spool",
    capability_file=None,
):
    policy = policy or _policy()
    return proxy_main.run_proxy(
        agent_cmd=[sys.executable, str(fixture_path("echo_agent.py"))],
        agent_digest=python_digest(),
        spool_endpoint=endpoint,
        capability=CAPABILITY,
        capability_file=str(capability_file) if capability_file is not None else None,
        policy=policy,
        policy_digest=policy.policy_digest,
        agent_run_id=RUN_ID,
        status_file=str(status) if status is not None else None,
        spill_dir=str(spill_dir) if spill_dir is not None else None,
        host_read=io.BytesIO(FRAMES),
        host_write=io.BytesIO(),
        diagnostics=(diagnostics.append if diagnostics is not None else (lambda _message: None)),
    )


# ---------------------------------------------------------------------------
# The endpoint is gone: spilled, not dropped
# ---------------------------------------------------------------------------


def test_a_refused_endpoint_spills_exactly_the_filtered_events_instead_of_dropping_them(monkeypatch, tmp_path):
    endpoint = _Endpoint()
    _install_spool(monkeypatch, endpoint)
    passed = _record_deliverable(monkeypatch)
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    diagnostics: list[str] = []
    policy = _policy()

    exit_code = _run_echo(spill_dir=inbox, status=status, diagnostics=diagnostics, policy=policy)

    assert exit_code == proxy_main.EXIT_OK
    lines = _spilled_lines(inbox)
    spilled = [event for line in lines for event in line["events"]]
    expected = [event.model_dump(mode="json") for event in passed]
    # Exactly the privacy-filtered events, each once, byte-for-byte what the
    # spool POST carried.
    assert len(spilled) == len(expected) >= 3
    assert _by_id(spilled) == _by_id(expected)
    attempted = _by_id(event for payload in endpoint.payloads for event in payload["events"])
    assert attempted == _by_id(spilled)
    # The chat's end report is among them (spilled at once, not lost).
    ends = [event for event in spilled if event["payload"].get(END_REASON_KEY) == END_REASON_HOST_CLOSED]
    assert len(ends) == 1 and ends[0]["event_type"] == "interaction.completed"
    for line in lines:
        assert set(line) == ENVELOPE_KEYS
        assert line["spill_version"] == "1" and line["schema_version"] == "1"
        assert line["agent_run_id"] == RUN_ID
        assert line["policy_digest"] == policy.policy_digest
        assert line["emitter_id"].startswith("acp-proxy:")
    # Counted as spilled, never as dropped; the coverage-loss line stays quiet.
    document = json.loads(status.read_text(encoding="utf-8"))
    assert set(document) == STATUS_DOCUMENT_KEYS | {"spilled"}
    assert document["dropped"] == 0 and document["healthy"] is True
    assert document["spilled"] == document["enqueued"] >= 3
    assert document["delivered"] == 0 and document["pending"] == 0
    assert not any("coverage loss" in message for message in diagnostics)
    final = [message for message in diagnostics if "telemetry delivery:" in message][-1]
    assert "dropped=0" in final and f"spilled={document['spilled']}" in final


def test_after_an_unreachable_batch_each_batch_gets_one_attempt_until_the_spool_answers(tmp_path):
    endpoint = _Endpoint()
    client = LocalSpoolClient("http://127.0.0.1:9/spool", CAPABILITY, transport=endpoint, sleep=lambda _s: None)
    limits: list = []
    real_send = client.send

    def send(events, *, max_attempts=None):
        limits.append(max_attempts)
        return real_send(events, max_attempts=max_attempts)

    client.send = send  # type: ignore[method-assign]
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", agent_run_id=RUN_ID, policy_digest="digest")
    reachability = proxy_main._SpoolReachability()
    diagnostics: list[str] = []
    queue = DeliveryQueue(
        lambda batch: proxy_main._deliver_queued_spilling(list(batch.events), client, diagnostics.append, reachability),
        spill=lambda batches: writer.write([batch.events for batch in batches]),
    )
    events = [_one_event() for _ in range(5)]

    def attempts_for(index: int) -> int:
        before = endpoint.attempts
        queue.enqueue(DeliveryBatch(events=(events[index],)))
        assert _wait_until(
            lambda: (lambda s: s["delivered"] + s["spilled"] == index + 1 and s["pending"] == 0)(queue.snapshot())
        )
        return endpoint.attempts - before

    assert attempts_for(0) == 3  # the first failure still gets the bounded retry
    assert attempts_for(1) == 1  # then one quick attempt per batch, spilled on failure
    assert attempts_for(2) == 1
    endpoint.up = True
    assert attempts_for(3) == 1  # the quick attempt lands: delivery resumes
    assert attempts_for(4) == 1
    assert limits == [None, 1, 1, 1, None]  # and the normal bound is back
    snapshot = queue.close(timeout=1.0)

    assert (snapshot["spilled"], snapshot["delivered"], snapshot["dropped"]) == (3, 2, 0)
    assert [event["event_id"] for event in _spilled_events(inbox)] == [str(events[i].event_id) for i in range(3)]
    assert any("answers again" in message for message in diagnostics)


def test_what_the_shutdown_window_leaves_is_spilled_end_report_included(monkeypatch, tmp_path):
    """A hung IDE: the first request never returns. Everything queued or in
    flight when the flush window closes, the chat's end report included, is
    spilled in one write, and shutdown waits no longer than the window."""
    release = threading.Event()

    def hung(endpoint, capability, payload):
        release.wait(timeout=30)
        raise TimeoutError("timed out")

    _install_spool(monkeypatch, hung)
    monkeypatch.setattr(proxy_main, "DEFAULT_CLOSE_TIMEOUT_SECONDS", 0.3)
    passed = _record_deliverable(monkeypatch)
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    agent_input, agent_output = _MemoryChannel(), _MemoryChannel()
    _stub_process(monkeypatch, agent_input, agent_output)
    host_input, host_output = _MemoryChannel(), _MemoryChannel()
    fixture = fixture_path("echo_agent.py")
    result: dict = {}

    def run():
        result["exit"] = proxy_main.run_proxy(
            agent_cmd=[str(fixture)],
            agent_digest=sha256_digest(fixture),
            spool_endpoint="http://127.0.0.1:9/spool",
            capability=CAPABILITY,
            spill_dir=str(inbox),
            status_file=str(status),
            host_read=host_input,
            host_write=host_output,
            diagnostics=lambda _message: None,
        )
        result["returned"] = time.monotonic()

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    try:
        host_input.write(encode_message(_prompt(3, "chat-1")))
        agent_input.read_line()
        exited = time.monotonic()
        agent_output.close()  # the agent exits first: its end report is built at shutdown
        assert _wait_closed(host_output)
    finally:
        host_input.close()
        thread.join(timeout=10.0)
        release.set()

    assert result["exit"] == proxy_main.EXIT_OK
    assert result["returned"] - exited < 0.3 + 2.0
    spilled = _spilled_events(inbox)
    assert _by_id(spilled) == _by_id(event.model_dump(mode="json") for event in passed)
    ends = [event for event in spilled if event["payload"].get(END_REASON_KEY) == END_REASON_AGENT_EXITED]
    assert len(ends) == 1
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == document["enqueued"] >= 2
    assert document["dropped"] == 0 and document["pending"] == 0


def test_on_a_signal_the_unsendable_end_report_is_spilled_before_the_agent_is_stopped(monkeypatch, tmp_path):
    """The host kills the proxy moments after its signal: the end report must
    already be on disk when the agent is stopped, not wait for the queue."""
    _install_spool(monkeypatch, _Endpoint())
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    on_disk_at_stop: list = []

    def at_stop():
        on_disk_at_stop.extend(
            event["payload"].get(END_REASON_KEY) for event in _spilled_events(inbox) if END_REASON_KEY in event["payload"]
        )

    class SignalledForwarder:
        def __init__(self, *, observer, **_kwargs):
            self.observer = observer

        def run(self, *_args, **_kwargs):
            self.observer.observe(AcpDirection.HOST_TO_AGENT, encode_message(_prompt(3, "chat-1")))
            raise proxy_main.ProxyTerminated(15)

    monkeypatch.setattr(proxy_main, "AcpForwarder", SignalledForwarder)
    agent_input, agent_output = _MemoryChannel(), _MemoryChannel()
    _stub_process(monkeypatch, agent_input, agent_output, returncode=-15, on_terminate=at_stop)
    fixture = fixture_path("echo_agent.py")

    exit_code = proxy_main.run_proxy(
        agent_cmd=[str(fixture)],
        agent_digest=sha256_digest(fixture),
        spool_endpoint="http://127.0.0.1:9/spool",
        capability=CAPABILITY,
        spill_dir=str(inbox),
        host_read=io.BytesIO(),
        host_write=io.BytesIO(),
        diagnostics=lambda _message: None,
    )

    assert exit_code == proxy_main.EXIT_OK
    assert on_disk_at_stop == ["signal_terminated"]
    ends = [event for event in _spilled_events(inbox) if END_REASON_KEY in event["payload"]]
    assert len(ends) == 1  # spilled once, not queued a second time


def test_spilling_does_not_lengthen_the_shutdown_flush(tmp_path):
    """Leftovers are spilled after the window, in one durable write."""
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", agent_run_id=RUN_ID, policy_digest="digest")
    calls: list[int] = []

    def spill(batches):
        calls.append(len(batches))
        return writer.write([batch.events for batch in batches])

    event = _one_event()
    durations: dict = {}
    snapshots: dict = {}
    for spilling in (False, True):
        release = threading.Event()
        queue = DeliveryQueue(
            lambda _item, release=release: release.wait(timeout=10.0),
            spill=spill if spilling else None,
        )
        for _ in range(200):
            queue.enqueue(DeliveryBatch(events=(event,)))
        started = time.monotonic()
        snapshots[spilling] = queue.close(timeout=0.2)
        durations[spilling] = time.monotonic() - started
        release.set()

    assert durations[True] < durations[False] + 0.5
    assert durations[True] < 0.2 + 1.0
    assert calls == [200]  # 199 queued + the one in flight, one write
    assert snapshots[True]["spilled"] == 200 and snapshots[True]["dropped"] == 0
    assert snapshots[True]["pending"] == 0
    assert snapshots[False]["dropped_shutdown"] == 199 and "spilled" not in snapshots[False]


def test_an_unreachable_spool_does_not_slow_the_proxy_down_with_spilling(monkeypatch, tmp_path):
    """Real retry backoff: without spilling every batch waits through three
    attempts; with it only the first does, so the run is not slower."""
    durations: dict = {}
    for spilling in (False, True):
        _install_spool(monkeypatch, _Endpoint(), sleep=time.sleep)
        inbox = tmp_path / f"inbox-{spilling}"
        inbox.mkdir()
        started = time.monotonic()
        assert _run_echo(spill_dir=inbox if spilling else None) == proxy_main.EXIT_OK
        durations[spilling] = time.monotonic() - started
        assert bool(list(inbox.glob("*.jsonl"))) is spilling

    assert durations[True] <= durations[False] + 0.5


# ---------------------------------------------------------------------------
# A chat whose research session is gone spills nothing; after an IDE crash it does
# ---------------------------------------------------------------------------


@pytest.mark.parametrize("teardown", ["removed", "emptied", "replaced"])
def test_a_chat_whose_session_the_plugin_tore_down_spills_nothing_and_the_loss_is_counted(
    monkeypatch, tmp_path, teardown
):
    """A temporary refusal or a plugin unload removes the capability file while
    the inbox may still be recorded: the stale chat's refused prompts and its
    end report are dropped and counted as before, never spilled."""
    _install_spool(monkeypatch, _Endpoint())
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    capability_file = tmp_path / "capability"
    if teardown == "emptied":
        capability_file.write_text("", encoding="utf-8")
    elif teardown == "replaced":
        capability_file.write_text("cap-of-a-later-activation", encoding="utf-8")

    exit_code = _run_echo(spill_dir=inbox, status=status, capability_file=capability_file)

    assert exit_code == proxy_main.EXIT_SPOOL_REJECTED
    assert list(inbox.iterdir()) == []
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == 0
    assert document["dropped"] == document["enqueued"] >= 1
    assert document["healthy"] is False


def test_a_chat_torn_down_mid_run_spills_what_came_before_but_never_its_end_report(monkeypatch, tmp_path):
    _install_spool(monkeypatch, _Endpoint())
    monkeypatch.setattr(proxy_main, "STALE_SESSION_POLL_SECONDS", 0.05)
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    capability_file = tmp_path / "capability"
    capability_file.write_text(CAPABILITY, encoding="utf-8")
    host_input, host_output = _MemoryChannel(), _MemoryChannel()
    result: dict = {}

    def run():
        result["exit"] = proxy_main.run_proxy(
            agent_cmd=[sys.executable, str(fixture_path("echo_agent.py"))],
            agent_digest=python_digest(),
            spool_endpoint="http://127.0.0.1:9/spool",
            capability=CAPABILITY,
            capability_file=str(capability_file),
            spill_dir=str(inbox),
            status_file=str(status),
            host_read=host_input,
            host_write=host_output,
            diagnostics=lambda _message: None,
        )

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    try:
        frame = encode_message(_prompt(3, "chat-1"))
        host_input.write(frame)
        assert host_output.read_line() == frame  # echoed: the chat is live
        assert _wait_until(lambda: _has_spilled_line(inbox))  # spilled while live
        capability_file.unlink()  # the plugin tore the research session down
        assert _wait_closed(host_output)
    finally:
        host_input.close()
        thread.join(timeout=10.0)

    assert result["exit"] == proxy_main.EXIT_SPOOL_REJECTED
    lines = _spilled_lines(inbox)
    assert lines
    assert not any(END_REASON_KEY in event["payload"] for line in lines for event in line["events"])
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == len(lines)
    assert document["dropped"] >= 1  # the end report, counted


def test_after_an_ide_crash_a_live_chat_still_spills_everything(monkeypatch, tmp_path):
    """An IDE crash leaves the capability file in place: the guard finds the
    chat live, so what the gone spool could not take is spilled as before."""
    _install_spool(monkeypatch, _Endpoint())
    passed = _record_deliverable(monkeypatch)
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    capability_file = tmp_path / "capability"
    capability_file.write_text(CAPABILITY, encoding="utf-8")

    exit_code = _run_echo(spill_dir=inbox, status=status, capability_file=capability_file)

    assert exit_code == proxy_main.EXIT_OK
    spilled = _spilled_events(inbox)
    assert _by_id(spilled) == _by_id(event.model_dump(mode="json") for event in passed)
    ends = [event for event in spilled if event["payload"].get(END_REASON_KEY) == END_REASON_HOST_CLOSED]
    assert len(ends) == 1
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["dropped"] == 0
    assert document["spilled"] == document["enqueued"] >= 3


# ---------------------------------------------------------------------------
# Bounds: never create the directory, cap the bytes, never spill a rejection
# ---------------------------------------------------------------------------


def test_a_missing_spill_directory_is_never_created_and_the_loss_is_counted(monkeypatch, tmp_path):
    _install_spool(monkeypatch, _Endpoint())
    inbox = tmp_path / "erased-inbox"  # the plugin erased or quarantined it
    status = tmp_path / "status.json"
    diagnostics: list[str] = []

    exit_code = _run_echo(spill_dir=inbox, status=status, diagnostics=diagnostics)

    assert exit_code == proxy_main.EXIT_OK
    assert not inbox.exists()
    # Only the status document, its per-chat documents (issue 15) and the publish lock file
    # (an OS lock since issue 22; the file stays): no spill file anywhere.
    sidecars = tmp_path / (status.name + proxy_main.STATUS_SIDECAR_SUFFIX)
    lock = tmp_path / (status.name + ".lock")
    assert sorted(tmp_path.iterdir()) == sorted([status, sidecars, lock])
    assert lock.stat().st_size == 0
    assert all(path.suffix == ".json" for path in sidecars.iterdir())
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == 0
    assert document["dropped"] == document["enqueued"] >= 3
    assert document["healthy"] is False
    assert any("spill directory is gone" in message for message in diagnostics)


def test_a_spill_directory_removed_mid_run_is_not_recreated(tmp_path):
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test")

    assert writer.write([[_one_event()]]) == 1
    shutil.rmtree(inbox)
    assert writer.write([[_one_event()]]) == 0
    assert not inbox.exists()
    inbox.write_text("not a directory", encoding="utf-8")
    assert writer.write([[_one_event()]]) == 0
    assert inbox.read_text(encoding="utf-8") == "not a directory"


def test_the_spill_byte_cap_holds_and_the_rest_is_counted_as_dropped(tmp_path):
    probe_dir = tmp_path / "probe"
    probe_dir.mkdir()
    probe = SpillWriter(str(probe_dir), emitter_id="acp-proxy:test")
    assert probe.write([[_one_event()]]) == 1
    line = probe.bytes_written
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    cap = 3 * line + line // 2
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", max_bytes=cap)

    def unreachable(_batch):
        raise DeliveryUnreachable("connection refused")

    queue = DeliveryQueue(unreachable, spill=lambda batches: writer.write([batch.events for batch in batches]))
    for _ in range(10):
        queue.enqueue(DeliveryBatch(events=(_one_event(),)))
    assert _wait_until(lambda: queue.snapshot()["pending"] == 0)
    snapshot = queue.close(timeout=1.0)

    (path,) = list(inbox.glob("*.jsonl"))
    assert path.stat().st_size == writer.bytes_written == 3 * line <= cap
    assert len(_spilled_lines(inbox)) == 3
    assert snapshot["spilled"] == 3
    assert snapshot["dropped"] == 7 and snapshot["enqueued"] == 10
    assert writer.write([[_one_event()]]) == 0


def test_a_batch_over_the_line_limit_is_never_written(monkeypatch, tmp_path):
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    monkeypatch.setattr(spill_module, "MAX_LINE_BYTES", 64)
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test")

    assert writer.write([[_one_event()]]) == 0
    assert list(inbox.iterdir()) == []

    # Several batches: only the over-long one is skipped, never the ones after it.
    one_line = len(writer._line([_one_event()]))
    monkeypatch.setattr(spill_module, "MAX_LINE_BYTES", one_line + 16)
    small, big, after = [_one_event()], [_one_event() for _ in range(5)], [_one_event()]
    outcome = writer.write([small, big, after, big])
    assert outcome == 2 and outcome.written == (True, False, True, False)
    lines = _spilled_lines(inbox)
    assert [line["events"][0]["event_id"] for line in lines] == [str(small[0].event_id), str(after[0].event_id)]
    (path,) = list(inbox.glob("*.jsonl"))
    assert all(len(line) <= spill_module.MAX_LINE_BYTES for line in path.read_bytes().splitlines(keepends=True))


@pytest.mark.parametrize("answer", ["rejected", "http_401"])
def test_a_batch_the_spool_answered_is_not_spilled(monkeypatch, tmp_path, answer):
    server = None
    endpoint = "http://127.0.0.1:9/spool"
    if answer == "rejected":

        def refusing(_endpoint, _capability, payload):
            return {
                "accepted": [],
                "duplicate": [],
                "rejected": [{"event_id": event["event_id"], "reason": "context_mismatch"} for event in payload["events"]],
            }

        _install_spool(monkeypatch, refusing)
    else:

        class Unauthorized(BaseHTTPRequestHandler):
            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length") or 0))
                self.send_response(401)
                self.send_header("Content-Length", "0")
                self.end_headers()

            def log_message(self, *_args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Unauthorized)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        endpoint = f"http://127.0.0.1:{server.server_address[1]}/spool"
        real = spool_client.LocalSpoolClient
        monkeypatch.setattr(
            proxy_main,
            "LocalSpoolClient",
            lambda endpoint, capability, **kwargs: real(endpoint, capability, sleep=lambda _s: None, **kwargs),
        )
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    try:
        exit_code = _run_echo(spill_dir=inbox, status=status, endpoint=endpoint)
    finally:
        if server is not None:
            server.shutdown()
            server.server_close()

    assert exit_code == proxy_main.EXIT_OK
    assert list(inbox.iterdir()) == []
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == 0
    assert document["dropped_error"] >= 1 and document["healthy"] is False


def test_the_spill_file_holds_no_capability_and_nothing_the_privacy_gate_blocked(monkeypatch, tmp_path):
    blocking = _policy(blocked_field_classes=["CONTENT"])

    class SentinelGate(proxy_main.PrivacyGate):
        """Every chat start carries prompt text; the study policy blocks it."""

        def filter(self, event):
            if event.event_type == "interaction.started":
                event = event.model_copy(update={"payload": {**event.payload, "prompt": SENTINEL}})
                return filter_event(event, blocking).event
            return super().filter(event)

    monkeypatch.setattr(proxy_main, "PrivacyGate", SentinelGate)
    blocked: list = []
    real = proxy_main._deliverable

    def recording(events, diagnostics):
        blocked.extend(event for event in events if event.privacy.blocked)
        return real(events, diagnostics)

    monkeypatch.setattr(proxy_main, "_deliverable", recording)
    _install_spool(monkeypatch, _Endpoint())
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    diagnostics: list[str] = []

    assert _run_echo(spill_dir=inbox, diagnostics=diagnostics) == proxy_main.EXIT_OK

    data = b"".join(path.read_bytes() for path in inbox.iterdir())
    assert _spilled_events(inbox), "the unblocked events were spilled"
    assert blocked, "the gate blocked the chat starts"
    assert CAPABILITY.encode() not in data
    assert SENTINEL.encode() not in data
    for event in blocked:
        assert str(event.event_id).encode() not in data
    assert any("privacy-blocked" in message for message in diagnostics)


# ---------------------------------------------------------------------------
# Transport failure versus an answer
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    "error, unreachable",
    [
        (urllib.error.URLError(ConnectionRefusedError(61, "Connection refused")), True),
        (urllib.error.URLError(ConnectionResetError(54, "Connection reset by peer")), True),
        (urllib.error.URLError(socket.timeout("timed out")), True),
        (TimeoutError("timed out"), True),
        (http.client.RemoteDisconnected("Remote end closed connection without response"), True),
        (ConnectionRefusedError(10061, "actively refused"), True),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 401, "Unauthorized", None, None), False),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 500, "Server Error", None, None), False),
        (OSError("spool endpoint returned malformed json: x"), False),
        (ValueError("spool acknowledgement has no dispositions"), False),
        (urllib.error.URLError("unknown url type: spool"), False),
    ],
)
def test_only_a_failure_to_reach_the_spool_is_a_transport_failure(error, unreachable):
    assert is_transport_failure(error) is unreachable


def test_a_closed_loopback_port_is_unreachable_and_a_401_is_an_answer():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        closed_port = probe.getsockname()[1]
    refused = LocalSpoolClient(f"http://127.0.0.1:{closed_port}/spool", CAPABILITY, sleep=lambda _s: None)
    result = refused.send([_one_event()], max_attempts=1)
    assert not result.ok and result.unreachable

    class Unauthorized(BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers.get("Content-Length") or 0))
            self.send_response(401)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def log_message(self, *_args):
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Unauthorized)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        answered = LocalSpoolClient(
            f"http://127.0.0.1:{server.server_address[1]}/spool", CAPABILITY, sleep=lambda _s: None
        ).send([_one_event()], max_attempts=1)
    finally:
        server.shutdown()
        server.server_close()
    assert not answered.ok and not answered.unreachable


# ---------------------------------------------------------------------------
# Wiring: flag, environment, status document
# ---------------------------------------------------------------------------


def test_the_spill_dir_flag_wins_over_the_environment():
    args = proxy_main.build_parser().parse_args(
        ["--agent-digest", "sha256:" + "0" * 64, "--spill-dir", "/tmp/inbox", "--agent-cmd", "agent"]
    )
    assert args.spill_dir == "/tmp/inbox"
    env = {SPILL_DIR_ENV_VAR: "env-inbox"}
    assert resolve_spill_dir("flag-inbox", env) == "flag-inbox"
    assert resolve_spill_dir(None, env) == "env-inbox"
    assert resolve_spill_dir("   ", env) == "env-inbox"
    assert resolve_spill_dir(None, {}) is None
    assert resolve_spill_dir(None, {SPILL_DIR_ENV_VAR: "  "}) is None


def test_main_spills_into_the_directory_the_entry_environment_names(monkeypatch, tmp_path):
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    monkeypatch.setenv(SPILL_DIR_ENV_VAR, str(inbox))
    _install_spool(monkeypatch, _Endpoint())

    exit_code = _run_via_main(monkeypatch, _agent_argv())

    assert exit_code == proxy_main.EXIT_OK
    assert _spilled_events(inbox)


def test_the_spilled_counter_is_carried_like_the_drop_counters(monkeypatch, tmp_path):
    status = tmp_path / "status.json"
    previous = dict(proxy_main._zero_delivery_snapshot(spill=True), spilled=5)
    status.write_text(json.dumps(previous), encoding="utf-8")
    _install_spool(monkeypatch, _Endpoint())
    inbox = tmp_path / "inbox"
    inbox.mkdir()

    assert _run_echo(spill_dir=inbox, status=status) == proxy_main.EXIT_OK

    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == 5 + document["enqueued"]
    assert document["dropped"] == 0


# ---------------------------------------------------------------------------
# Review fixes: per-batch results, priority, retries, partial lines, races
# ---------------------------------------------------------------------------


def _writer_spill(writer: SpillWriter):
    """The spill callable ``run_proxy`` wires: per-batch results, priority first."""
    return lambda batches: writer.write(
        [batch.events for batch in batches], priority=[batch.priority for batch in batches]
    )


def _first_ids(lines: list[dict]) -> list[str]:
    return [line["events"][0]["event_id"] for line in lines]


def test_a_bad_batch_at_shutdown_skips_only_itself_and_the_end_report_goes_first(monkeypatch, tmp_path):
    """Leftovers [small, over-long, small, end report]: the over-long batch is
    the only one lost, the counters say so exactly, and the end report is the
    first line written."""
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", policy_digest="digest")
    monkeypatch.setattr(spill_module, "MAX_LINE_BYTES", len(writer._line([_one_event()])) + 16)
    release = threading.Event()
    queue = DeliveryQueue(lambda _batch: release.wait(timeout=10.0), spill=_writer_spill(writer))
    small = DeliveryBatch(events=(_one_event(),))
    big = DeliveryBatch(events=tuple(_one_event() for _ in range(5)))
    later = DeliveryBatch(events=(_one_event(),))
    end = DeliveryBatch(events=(_one_event(),), priority=True)
    for batch in (small, big, later, end):
        assert queue.enqueue(batch)
    try:
        snapshot = queue.close(timeout=0.1)
    finally:
        release.set()

    assert (snapshot["spilled"], snapshot["dropped_shutdown"], snapshot["dropped"]) == (3, 1, 1)
    assert snapshot["pending"] == 0 and snapshot["enqueued"] == 4
    ids = [str(batch.events[0].event_id) for batch in (end, small, later)]
    assert _first_ids(_spilled_lines(inbox)) == ids


def test_the_end_report_is_spilled_even_when_the_spill_file_is_full(monkeypatch, tmp_path):
    """The cap drops ordinary batches, never the chat's end report: it goes
    first and has a reserve past the cap. Wired through ``run_proxy``."""
    release = threading.Event()

    def hung(endpoint, capability, payload):
        release.wait(timeout=30)
        raise TimeoutError("timed out")

    _install_spool(monkeypatch, hung)
    monkeypatch.setattr(proxy_main, "DEFAULT_CLOSE_TIMEOUT_SECONDS", 0.3)
    real_writer = proxy_main.SpillWriter
    # No room at all for ordinary batches.
    monkeypatch.setattr(proxy_main, "SpillWriter", lambda directory, **kwargs: real_writer(directory, max_bytes=0, **kwargs))
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    agent_input, agent_output = _MemoryChannel(), _MemoryChannel()
    _stub_process(monkeypatch, agent_input, agent_output)
    host_input, host_output = _MemoryChannel(), _MemoryChannel()
    fixture = fixture_path("echo_agent.py")
    result: dict = {}

    def run():
        result["exit"] = proxy_main.run_proxy(
            agent_cmd=[str(fixture)],
            agent_digest=sha256_digest(fixture),
            spool_endpoint="http://127.0.0.1:9/spool",
            capability=CAPABILITY,
            spill_dir=str(inbox),
            status_file=str(status),
            host_read=host_input,
            host_write=host_output,
            diagnostics=lambda _message: None,
        )

    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    try:
        host_input.write(encode_message(_prompt(3, "chat-1")))
        agent_input.read_line()
        agent_output.close()
        assert _wait_closed(host_output)
    finally:
        host_input.close()
        thread.join(timeout=10.0)
        release.set()

    assert result["exit"] == proxy_main.EXIT_OK
    (line,) = _spilled_lines(inbox)
    assert [event["payload"].get(END_REASON_KEY) for event in line["events"]] == [END_REASON_AGENT_EXITED]
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == 1
    assert document["dropped_shutdown"] == document["enqueued"] - 1 >= 1


def test_a_sharing_violation_on_open_is_ridden_out_within_the_bounded_retry(monkeypatch, tmp_path):
    """Windows: antivirus scanning the file, or the plugin's drainer renaming
    it, refuses the open for a moment (``PermissionError``)."""
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    sleeps: list[float] = []
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", retry_sharing_violations=True, sleep=sleeps.append)
    refusals = {"left": 2}
    real_open = os.open

    def sharing_violation(path, flags, mode=0o777):
        if refusals["left"]:
            refusals["left"] -= 1
            raise PermissionError(errno.EACCES, "The process cannot access the file", path)
        return real_open(path, flags, mode)

    monkeypatch.setattr(spill_module, "_os_open", sharing_violation)
    batch = [_one_event()]

    assert writer.write([batch]) == 1
    assert sleeps == [0.025, 0.025]
    assert _first_ids(_spilled_lines(inbox)) == [str(batch[0].event_id)]

    # A violation that never clears costs at most 7 waits of 25 ms (175 ms), then counts.
    refusals["left"] = 1_000
    sleeps.clear()
    assert writer.write([[_one_event()]]) == 0
    assert len(sleeps) == 7 and sum(sleeps) == pytest.approx(0.175)


def test_a_write_cut_short_never_glues_the_next_line_onto_the_fragment(monkeypatch, tmp_path):
    """Disk full mid-write: the batch whose line was cut is not counted, the
    whole lines before it are, and the next write starts on a fresh line."""
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", policy_digest="digest")
    first, cut, lost, after = ([_one_event()] for _ in range(4))
    cut_at = len(writer._line(first)) + len(writer._line(cut)) // 2
    real_write = os.write
    calls = {"n": 0}

    def disk_full(descriptor, data):
        calls["n"] += 1
        if calls["n"] == 1:
            return real_write(descriptor, bytes(data[:cut_at]))  # a short write
        raise OSError(errno.ENOSPC, "No space left on device")

    monkeypatch.setattr(spill_module, "_os_write", disk_full)
    outcome = writer.write([first, cut, lost])
    assert outcome == 1 and outcome.written == (True, False, False)

    monkeypatch.setattr(spill_module, "_os_write", real_write)
    assert writer.write([after]) == 1

    (path,) = list(inbox.glob("*.jsonl"))
    data = path.read_bytes()
    assert writer.bytes_written == len(data)
    raw_lines = data.split(b"\n")
    assert raw_lines[-1] == b""  # LF-terminated
    parsed, malformed = [], 0
    for raw in raw_lines[:-1]:
        try:
            parsed.append(json.loads(raw))
        except ValueError:
            malformed += 1
    # The fragment is one malformed line of its own; the next batch is intact.
    assert malformed == 1
    assert _first_ids(parsed) == [str(first[0].event_id), str(after[0].event_id)]


def test_a_batch_counts_as_spilled_only_once_it_was_flushed(monkeypatch, tmp_path):
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test")

    def failing_fsync(_descriptor):
        raise OSError(errno.EIO, "Input/output error")

    monkeypatch.setattr(spill_module, "_os_fsync", failing_fsync)
    assert writer.write([[_one_event()], [_one_event()]]).written == (False, False)


@pytest.mark.skipif(os.name == "nt", reason="POSIX permission bits")
def test_the_spill_file_is_readable_by_its_owner_only(tmp_path):
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test")

    assert writer.write([[_one_event()]]) == 1
    assert stat.S_IMODE(os.stat(writer.path).st_mode) == 0o600


@pytest.mark.skipif(not hasattr(os, "O_NOFOLLOW"), reason="the platform cannot refuse a symbolic link on open")
def test_the_spill_file_name_is_never_followed_through_a_symbolic_link(tmp_path):
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    target = tmp_path / "elsewhere.txt"
    target.write_bytes(b"keep")
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test", file_token="0123456789abcdef")
    os.symlink(target, writer.path)

    assert writer.write([[_one_event()]]) == 0
    assert target.read_bytes() == b"keep"
    assert os.path.islink(writer.path)


class _ListeningPort:
    """A loopback port that accepts connections (the kernel's backlog) but never answers."""

    def __init__(self) -> None:
        self.socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.socket.bind(("127.0.0.1", 0))
        self.socket.listen(16)
        self.endpoint = f"http://127.0.0.1:{self.socket.getsockname()[1]}/spool"

    def close(self) -> None:
        self.socket.close()


def _closed_port_endpoint() -> str:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as probe:
        probe.bind(("127.0.0.1", 0))
        return f"http://127.0.0.1:{probe.getsockname()[1]}/spool"


@pytest.mark.parametrize(
    "cut",
    [
        urllib.error.URLError(BrokenPipeError(errno.EPIPE, "Broken pipe")),
        urllib.error.URLError(ConnectionResetError(errno.ECONNRESET, "Connection reset by peer")),
        ConnectionResetError(errno.ECONNRESET, "Connection reset by peer"),
        ConnectionAbortedError(10053, "An established connection was aborted"),
        http.client.RemoteDisconnected("Remote end closed connection without response"),
    ],
)
def test_a_cut_connection_is_an_answer_while_the_endpoint_still_accepts_connections(cut):
    def cutting(_endpoint, _capability, _payload):
        raise cut

    live = _ListeningPort()
    try:
        answered = LocalSpoolClient(live.endpoint, CAPABILITY, transport=cutting, sleep=lambda _s: None)
        result = answered.send([_one_event()], max_attempts=1)
    finally:
        live.close()
    assert not result.ok and not result.unreachable

    gone = LocalSpoolClient(_closed_port_endpoint(), CAPABILITY, transport=cutting, sleep=lambda _s: None)
    result = gone.send([_one_event()], max_attempts=1)
    assert not result.ok and result.unreachable


@pytest.mark.parametrize(
    "failure",
    [
        urllib.error.URLError(ConnectionRefusedError(errno.ECONNREFUSED, "Connection refused")),
        urllib.error.URLError(socket.timeout("timed out")),
        TimeoutError("timed out"),
    ],
)
def test_a_refusal_or_a_timeout_stays_unreachable_without_a_probe(failure):
    """A hung IDE's kernel still accepts connections: only a cut connection is probed."""
    probes: list[int] = []

    def failing(_endpoint, _capability, _payload):
        raise failure

    live = _ListeningPort()
    try:
        client = LocalSpoolClient(
            live.endpoint, CAPABILITY, transport=failing, sleep=lambda _s: None, probe=lambda: probes.append(1) or True
        )
        result = client.send([_one_event()], max_attempts=1)
    finally:
        live.close()
    assert result.unreachable and probes == []


def test_the_liveness_probe_never_leaves_loopback(monkeypatch):
    def no_connect(*_args, **_kwargs):
        raise AssertionError("probed a host that is not loopback")

    monkeypatch.setattr(spool_client.socket, "create_connection", no_connect)
    for endpoint in ("http://192.0.2.10:8080/spool", "http://example.com/spool", "file:///tmp/spool.jsonl", "http://[::ffff:192.0.2.10]:1/x"):
        assert spool_client.endpoint_accepts_connections(endpoint) is False


def test_a_rejection_before_the_body_is_read_is_not_a_transport_failure():
    """The plugin's endpoint answers 401/413 after the headers, without reading
    a large body, and closes the connection: the client sees a broken pipe or a
    reset, yet the spool is alive and answered."""
    listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    listener.bind(("127.0.0.1", 0))
    listener.listen(16)
    stop = threading.Event()

    def serve() -> None:
        while not stop.is_set():
            try:
                connection, _address = listener.accept()
            except OSError:
                return
            with connection:
                connection.settimeout(2.0)
                head = b""
                try:
                    while b"\r\n\r\n" not in head:
                        chunk = connection.recv(65536)
                        if not chunk:
                            break
                        head += chunk
                    if b"\r\n\r\n" in head:
                        connection.sendall(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                except OSError:
                    pass
            # Closing with the body unread resets the connection under the sender.

    server = threading.Thread(target=serve, daemon=True)
    server.start()
    big = _one_event().model_copy(update={"payload": {"blob": "x" * 1_500_000}})
    try:
        client = LocalSpoolClient(
            f"http://127.0.0.1:{listener.getsockname()[1]}/spool", CAPABILITY, sleep=lambda _s: None
        )
        result = client.send([big], max_attempts=1)
    finally:
        stop.set()
        listener.close()
        server.join(timeout=5.0)
    assert not result.ok
    assert not result.unreachable, result.error
    assert CAPABILITY not in (result.error or "")


def _shutdown_takes_over_a_batch_in_backoff(monkeypatch, tmp_path, status_code: int):
    """Every send is answered ``status_code`` and the first batch waits in retry
    backoff when the flush window closes. Returns (ids of that batch, spilled
    ids, status document)."""
    in_backoff = threading.Event()
    release = threading.Event()

    def answering(endpoint, _capability, _payload):
        raise urllib.error.HTTPError(endpoint, status_code, "Answer", None, None)

    def backoff(_seconds):
        in_backoff.set()
        release.wait(timeout=30)

    _install_spool(monkeypatch, answering, sleep=backoff)
    monkeypatch.setattr(proxy_main, "DEFAULT_CLOSE_TIMEOUT_SECONDS", 0.3)
    payloads: list[dict] = []
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    real_send = spool_client.LocalSpoolClient.send

    def recording_send(self, events, **kwargs):
        if kwargs.get("max_attempts") is None:
            payloads.append({"ids": [str(event.event_id) for event in events]})
        return real_send(self, events, **kwargs)

    monkeypatch.setattr(spool_client.LocalSpoolClient, "send", recording_send)
    try:
        assert _run_echo(spill_dir=inbox, status=status) == proxy_main.EXIT_OK
    finally:
        release.set()

    assert in_backoff.is_set()
    spilled = _spilled_events(inbox)
    return set(payloads[0]["ids"]), spilled, json.loads(status.read_text(encoding="utf-8"))


def test_a_batch_the_spool_failed_to_store_with_a_5xx_is_spilled_when_shutdown_takes_it_over(monkeypatch, tmp_path):
    """A 5xx is no answer: the spool could not store the batch (its append
    failed), so the batch shutdown takes over is spilled like the batches
    behind it (the import de-duplicates by event id)."""
    in_flight, spilled, document = _shutdown_takes_over_a_batch_in_backoff(monkeypatch, tmp_path, 503)

    assert in_flight and in_flight <= {event["event_id"] for event in spilled}
    assert [event for event in spilled if END_REASON_KEY in event["payload"]], "the end report too"
    assert document["dropped_shutdown"] == 0
    assert document["spilled"] == document["enqueued"]
    assert document["pending"] == 0


def test_a_batch_the_spool_answered_is_not_spilled_when_shutdown_takes_it_over(monkeypatch, tmp_path):
    """The spool answered 429 (a 4xx: it is alive and refused the batch) and the
    batch waits in retry backoff when the flush window closes: it is dropped and
    counted, never spilled; the batches behind it, never answered, are spilled."""
    answered, spilled, document = _shutdown_takes_over_a_batch_in_backoff(monkeypatch, tmp_path, 429)

    assert spilled and not (answered & {event["event_id"] for event in spilled})
    # The chat's end report got the same answer on its direct send: queued again,
    # it is dropped with the batch in backoff, never spilled.
    assert not [event for event in spilled if END_REASON_KEY in event["payload"]]
    assert document["dropped_shutdown"] == 2
    assert document["spilled"] == document["enqueued"] - 2
    assert document["pending"] == 0


def _answer_then_refuse(tmp_path, first: BaseException):
    """One batch: the first attempt raises ``first``, the next two cannot reach
    the endpoint. Returns (final snapshot, spilled events)."""
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    writer = SpillWriter(str(inbox), emitter_id="acp-proxy:test")
    answers = iter(
        [
            first,
            urllib.error.URLError(ConnectionRefusedError(errno.ECONNREFUSED, "Connection refused")),
            urllib.error.URLError(ConnectionRefusedError(errno.ECONNREFUSED, "Connection refused")),
        ]
    )

    def transport(_endpoint, _capability, _payload):
        raise next(answers)

    client = LocalSpoolClient("http://127.0.0.1:9/spool", CAPABILITY, transport=transport, sleep=lambda _s: None)
    holder: dict = {}
    queue = DeliveryQueue(
        lambda batch: proxy_main._deliver_queued_spilling(
            list(batch.events), client, lambda _m: None, proxy_main._SpoolReachability(),
            on_answer=holder["queue"].mark_answered,
        ),
        spill=_writer_spill(writer),
    )
    holder["queue"] = queue
    queue.enqueue(DeliveryBatch(events=(_one_event(),)))
    assert _wait_until(lambda: queue.snapshot()["pending"] == 0)
    return queue.close(timeout=1.0), _spilled_events(inbox)


def test_a_batch_the_spool_answered_once_is_not_spilled_when_it_then_becomes_unreachable(tmp_path):
    snapshot, spilled = _answer_then_refuse(
        tmp_path, urllib.error.HTTPError("http://127.0.0.1:9/spool", 409, "Conflict", None, None)
    )

    assert (snapshot["spilled"], snapshot["dropped_error"]) == (0, 1)
    assert spilled == []


@pytest.mark.parametrize("status_code", [500, 503])
def test_a_batch_the_spool_failed_to_store_is_spilled_once_the_endpoint_is_gone(tmp_path, status_code):
    """The IDE answered 500 (its spool append failed: a virus scanner held the
    file) and was gone before the retry: the batch is spilled, not dropped."""
    snapshot, spilled = _answer_then_refuse(
        tmp_path, urllib.error.HTTPError("http://127.0.0.1:9/spool", status_code, "Server Error", None, None)
    )

    assert (snapshot["spilled"], snapshot["dropped"]) == (1, 0)
    assert len(spilled) == 1


@pytest.mark.parametrize(
    "error, answered",
    [
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 400, "Bad Request", None, None), True),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 401, "Unauthorized", None, None), True),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 413, "Too Large", None, None), True),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 429, "Too Many", None, None), True),
        (spool_client.SpoolStatusError(200, "spool endpoint returned malformed json: x"), True),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 500, "Server Error", None, None), False),
        (urllib.error.HTTPError("http://127.0.0.1:9/spool", 503, "Unavailable", None, None), False),
        (spool_client.SpoolStatusError(502, "spool endpoint returned status 502"), False),
        (urllib.error.URLError(ConnectionRefusedError(61, "Connection refused")), False),
        (TimeoutError("timed out"), False),
        (RuntimeError("unexpected"), False),
    ],
)
def test_only_a_2xx_or_4xx_answer_marks_a_batch_answered(error, answered):
    calls: list[int] = []

    def transport(_endpoint, _capability, _payload):
        raise error

    client = LocalSpoolClient(
        "http://127.0.0.1:9/spool", CAPABILITY, transport=transport, sleep=lambda _s: None, probe=lambda: False
    )
    result = client.send([_one_event()], on_answer=lambda: calls.append(1))

    assert spool_client.is_answer(error) is answered
    assert result.answered is answered
    assert calls == ([1] * result.attempts if answered else [])
    assert not result.ok


def test_a_cut_connection_on_a_live_endpoint_and_an_acknowledgement_are_answers():
    cut = urllib.error.URLError(ConnectionResetError(54, "Connection reset by peer"))

    def cutting(_endpoint, _capability, _payload):
        raise cut

    alive = LocalSpoolClient("http://127.0.0.1:9/spool", CAPABILITY, transport=cutting, sleep=lambda _s: None, probe=lambda: True)
    gone = LocalSpoolClient("http://127.0.0.1:9/spool", CAPABILITY, transport=cutting, sleep=lambda _s: None, probe=lambda: False)
    acknowledging = LocalSpoolClient(
        "http://127.0.0.1:9/spool",
        CAPABILITY,
        transport=lambda _e, _c, payload: {"accepted": [e["event_id"] for e in payload["events"]], "duplicate": [], "rejected": []},
    )

    assert alive.send([_one_event()], max_attempts=1).answered is True
    assert gone.send([_one_event()], max_attempts=1).answered is False
    assert gone.send([_one_event()], max_attempts=1).unreachable is True
    delivered = acknowledging.send([_one_event()])
    assert delivered.ok and delivered.answered is True


def test_close_never_spills_an_item_the_worker_is_already_spilling(tmp_path):
    """The worker found the receiver unreachable and is writing the item when
    the flush window closes: close() never writes the item a second time, and
    it returns at its bound; the worker counts the item once its write is done."""
    spilling = threading.Event()
    release = threading.Event()
    written: list[str] = []
    lock = threading.Lock()

    def slow_spill(batches):
        with lock:
            first = not written
            written.extend(str(batch.events[0].event_id) for batch in batches)
        if first:
            spilling.set()
            release.wait(timeout=10.0)
        return [True] * len(batches)

    def unreachable(_batch):
        raise DeliveryUnreachable("connection refused")

    queue = DeliveryQueue(unreachable, spill=slow_spill)
    batch = DeliveryBatch(events=(_one_event(),))
    assert queue.enqueue(batch)
    assert spilling.wait(5.0)
    result: dict = {}
    closer = threading.Thread(target=lambda: result.update(queue.close(timeout=0.05)), daemon=True)
    closer.start()
    closer.join(timeout=5.0)
    try:
        assert not closer.is_alive(), "close() returns at its bound, not when the write finishes"
        assert (result["spilled"], result["dropped"], result["pending"]) == (0, 0, 1)
    finally:
        release.set()
    assert _wait_until(lambda: queue.snapshot()["pending"] == 0)

    assert written == [str(batch.events[0].event_id)]
    final = queue.snapshot()
    assert (final["spilled"], final["dropped"], final["pending"]) == (1, 0, 0)


def test_a_stalled_spill_never_holds_up_shutdown_past_its_bound(tmp_path):
    """The worker's spill hangs (an fsync on a stalled disk) when the flush
    window closes: close() returns at its bound instead of waiting for it. The
    items still queued would wait behind the same write, so they are counted as
    dropped, never written a second time; the item being written stays the
    worker's to count."""
    spilling = threading.Event()
    release = threading.Event()
    calls: list[int] = []

    def stalled_spill(batches):
        calls.append(len(batches))
        spilling.set()
        release.wait(timeout=30.0)
        return [True] * len(batches)

    def unreachable(_batch):
        raise DeliveryUnreachable("connection refused")

    queue = DeliveryQueue(unreachable, spill=stalled_spill)
    assert queue.enqueue(DeliveryBatch(events=(_one_event(),)))
    assert spilling.wait(5.0)
    assert queue.enqueue(DeliveryBatch(events=(_one_event(),)))
    assert queue.enqueue(DeliveryBatch(events=(_one_event(),), priority=True))
    # Without a bound close() would wait for this release.
    safety = threading.Timer(3.0, release.set)
    safety.start()
    started = time.monotonic()
    try:
        result = queue.close(timeout=0.2)
        elapsed = time.monotonic() - started
    finally:
        release.set()
        safety.cancel()

    assert elapsed < 2.0, f"close() waited {elapsed:.2f}s for a stalled spill"
    assert calls == [1], "nothing more is written behind the stalled write"
    assert (result["spilled"], result["dropped_shutdown"], result["pending"]) == (0, 2, 1)
    assert _wait_until(lambda: queue.snapshot()["pending"] == 0)
    assert queue.snapshot()["spilled"] == 1


class _GatedQueue(queue_module.Queue):
    """Pauses the worker right after it removed an item, before it can record it."""

    def __init__(self, maxsize: int) -> None:
        super().__init__(maxsize)
        self.armed = False
        self.dequeuing = threading.Event()
        self.release = threading.Event()

    def _get(self):
        item = super()._get()
        if self.armed:
            self.armed = False
            self.dequeuing.set()
            self.release.wait(timeout=10.0)
        return item


def test_an_item_the_worker_takes_while_close_drains_is_spilled_exactly_once(tmp_path):
    """The worker takes the last item off the queue just as close() drains it:
    the item is neither lost between them nor counted twice."""
    hung = threading.Event()
    spilled: list[str] = []
    queue = DeliveryQueue(
        lambda _batch: hung.wait(timeout=10.0),
        spill=lambda batches: spilled.extend(str(b.events[0].event_id) for b in batches) or [True] * len(batches),
    )
    gated = _GatedQueue(queue.capacity)
    queue._queue = gated  # type: ignore[assignment]
    gated.armed = True
    batch = DeliveryBatch(events=(_one_event(),))
    assert queue.enqueue(batch)
    assert gated.dequeuing.wait(5.0)
    result: dict = {}
    closer = threading.Thread(target=lambda: result.update(queue.close(timeout=0.0)), daemon=True)
    closer.start()
    time.sleep(0.2)  # close() reaches its drain while the worker holds the item
    gated.release.set()
    closer.join(timeout=5.0)
    hung.set()

    assert spilled == [str(batch.events[0].event_id)]
    assert (result["spilled"], result["dropped"], result["pending"]) == (1, 0, 0)


def test_an_end_report_the_spool_answered_directly_is_never_spilled_at_shutdown(monkeypatch, tmp_path):
    """The host closes the chat and the end report's direct send is answered
    with a rejection (409); then the IDE is gone. The report is queued again as
    before, but it was answered, so neither the worker nor shutdown spills it;
    the rest of the chat, never answered, is spilled."""
    answered: list[str] = []

    def transport(endpoint, _capability, payload):
        is_end = any(END_REASON_KEY in (event.get("payload") or {}) for event in payload["events"])
        if is_end and not answered:
            answered.extend(event["event_id"] for event in payload["events"])
            raise urllib.error.HTTPError(endpoint, 409, "Conflict", None, None)
        raise urllib.error.URLError(ConnectionRefusedError(61, "Connection refused"))

    _install_spool(monkeypatch, transport)
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"

    assert _run_echo(spill_dir=inbox, status=status) == proxy_main.EXIT_OK

    assert answered, "the end report was sent directly and answered"
    spilled = _spilled_events(inbox)
    assert spilled, "the never-answered batches are spilled"
    assert not [event for event in spilled if END_REASON_KEY in event["payload"]]
    assert not set(answered) & {event["event_id"] for event in spilled}
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["dropped"] == 1
    assert document["spilled"] == document["enqueued"] - 1


def test_a_spilled_agent_crash_report_is_counted_in_the_final_delivery_line(monkeypatch, tmp_path):
    _install_spool(monkeypatch, _Endpoint())
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    diagnostics: list[str] = []
    policy = _policy()

    exit_code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, str(fixture_path("crash_agent.py"))],
        agent_digest=python_digest(),
        spool_endpoint="http://127.0.0.1:9/spool",
        capability=CAPABILITY,
        policy=policy,
        policy_digest=policy.policy_digest,
        agent_run_id=RUN_ID,
        status_file=str(status),
        spill_dir=str(inbox),
        host_read=io.BytesIO(
            encode_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}})
        ),
        host_write=io.BytesIO(),
        diagnostics=diagnostics.append,
    )

    assert exit_code == proxy_main.EXIT_AGENT_CRASH
    lines = _spilled_lines(inbox)
    crashes = [event for line in lines for event in line["events"] if event["event_type"] == "system.agent.crashed"]
    assert len(crashes) == 1
    document = json.loads(status.read_text(encoding="utf-8"))
    assert document["spilled"] == len(lines) == document["enqueued"]
    final = [message for message in diagnostics if "telemetry delivery:" in message][-1]
    assert f"spilled={len(lines)} pending=" in final
    assert diagnostics.index(final) > max(
        index for index, message in enumerate(diagnostics) if "crash report was spilled" in message
    )
