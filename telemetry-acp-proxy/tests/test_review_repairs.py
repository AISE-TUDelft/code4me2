"""Repairs from the independent review of the plugin diff (`evidence/review-plugin-fresh.md`).

* M1: a stale snapshot from the forwarding thread must never overwrite a drop the
  delivery worker just persisted;
* M2: the per-proxy document's ``pending`` is current when the queue drains, so the
  plugin can count what a hard-killed proxy still held;
* M3: the chat's end report tells the server how many events this proxy lost;
* L1: a lock file a killed holder left is taken over, not waited for on every start.
"""

from __future__ import annotations

import io
import json
import subprocess
import sys
import threading
import time
from pathlib import Path

from conftest import fixture_path, python_digest  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.delivery import DeliveryBatch, DeliveryQueue
from telemetry_acp_proxy.privacy_gate import PrivacyGate, interaction_ended_event
from telemetry_acp_proxy.spool_client import SpoolSendResult

from test_status_file import INITIALIZE_FRAME  # type: ignore[import-not-found]

SILENT_AGENT = [sys.executable, "-c", "import sys\nfor _ in sys.stdin.buffer: pass"]


def _wait_until(predicate, timeout: float = 10.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.01)
    return predicate()


def _own_document(status: Path) -> dict:
    """This proxy's document (``{}`` before the proxy wrote it)."""
    documents = sorted(Path(str(status) + proxy_main.STATUS_SIDECAR_SUFFIX).glob("*.json"))
    assert len(documents) <= 1, documents
    return json.loads(documents[0].read_text(encoding="utf-8")) if documents else {}


class _LateFrameHost:
    """Host stdin: one ``initialize`` frame after ``delay`` (past the status throttle), then EOF on ``release``."""

    def __init__(self, release: threading.Event, delay: float = 0.4) -> None:
        self._release = release
        self._delay = delay
        self._sent = False

    def read1(self, _size: int = -1) -> bytes:
        if not self._sent:
            self._sent = True
            time.sleep(self._delay)
            return INITIALIZE_FRAME
        assert self._release.wait(20)
        return b""

    read = read1


def _run_in_thread(status: Path, host, result: list) -> threading.Thread:
    chat = threading.Thread(
        target=lambda: result.append(
            proxy_main.run_proxy(
                agent_cmd=SILENT_AGENT,
                agent_digest=python_digest(),
                spool_endpoint="file:///tmp/review-repairs-spool.jsonl",
                capability="cap-1",
                status_file=str(status),
                host_read=host,
                host_write=io.BytesIO(),
                diagnostics=lambda _message: None,
            )
        ),
        name="chat-main",
    )
    chat.start()
    return chat


def test_a_stale_snapshot_never_overwrites_a_drop_the_worker_persisted(monkeypatch, tmp_path):
    """M1: the forwarding thread snapshots dropped=0 for a frame; the delivery worker then
    counts a drop and writes dropped=1; the forwarding thread's write lands last. The
    document on disk must keep the drop."""
    status = tmp_path / "status.json"
    pump_writing = threading.Event()
    worker_wrote = threading.Event()
    real_write = proxy_main.StatusReporter.write

    def write(self, document, *, publish_sum, closing=False):
        thread = threading.current_thread().name
        if publish_sum or thread == "chat-main":
            return real_write(self, document, publish_sum=publish_sum, closing=closing)
        if thread == "telemetry-delivery":
            real_write(self, document, publish_sum=publish_sum, closing=closing)
            worker_wrote.set()
            return None
        # The forwarding thread, with the snapshot it took for its frame.
        pump_writing.set()
        worker_wrote.wait(1.0)
        return real_write(self, document, publish_sum=publish_sum, closing=closing)

    class SpoolRefusingOnceTheFrameIsBeingWritten:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            assert pump_writing.wait(5), "the forwarding thread never wrote its status"
            return SpoolSendResult(sent=0, dropped=len(events), answered=True, error="refused")

    monkeypatch.setattr(proxy_main.StatusReporter, "write", write)
    monkeypatch.setattr(proxy_main, "LocalSpoolClient", SpoolRefusingOnceTheFrameIsBeingWritten)
    release = threading.Event()
    result: list = []
    chat = _run_in_thread(status, _LateFrameHost(release), result)
    try:
        assert _wait_until(worker_wrote.is_set), "the worker never wrote its drop"
        # Both writes are done once the forwarding thread's (held up to 1 s) has landed.
        time.sleep(1.2)
        on_disk = _own_document(status)
    finally:
        release.set()
        chat.join(20)
    assert on_disk["dropped"] >= 1, f"a stale snapshot overwrote the drop: {on_disk}"
    assert result == [proxy_main.EXIT_OK]


def test_the_document_says_nothing_is_pending_once_the_queue_drained(monkeypatch, tmp_path):
    """M2: the plugin counts a hard-killed proxy's last `pending` as lost, so the document
    must not keep an old non-zero `pending` after everything was delivered."""
    status = tmp_path / "status.json"
    delivered = threading.Event()

    class SlowSpool:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            time.sleep(0.3)  # the frame's status write sees the batch still queued
            delivered.set()
            return SpoolSendResult(sent=len(events), dropped=0)

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", SlowSpool)
    release = threading.Event()
    result: list = []
    chat = _run_in_thread(status, _LateFrameHost(release), result)
    try:
        assert delivered.wait(10)
        drained = _wait_until(lambda: _own_document(status).get("pending") == 0 and _own_document(status).get("delivered", 0) >= 1, 5)
        on_disk = _own_document(status)
    finally:
        release.set()
        chat.join(20)
    assert drained, f"the document still reports work in flight after the queue drained: {on_disk}"


def test_the_queue_reports_when_it_drained():
    """M2: the hook the proxy uses to write its status once nothing is in flight any more."""
    drained: list[int] = []
    holder: list[DeliveryQueue] = []
    queue = DeliveryQueue(lambda _batch: None, on_idle=lambda: drained.append(holder[0].snapshot()["pending"]))
    holder.append(queue)
    queue.enqueue(DeliveryBatch(events=("e",)))
    assert _wait_until(lambda: drained)
    queue.close(timeout=1.0)
    assert drained[0] == 0


def test_the_end_report_tells_the_server_how_many_events_this_chat_lost():
    """M3(c): the chat's existing end report carries the proxy's own loss as a numeric
    ``*_count`` key, which both privacy classifiers keep as SYSTEM metadata."""
    event = interaction_ended_event(
        "host_closed", occurred_at=proxy_main.datetime.now(proxy_main.timezone.utc), dropped_telemetry_count=3
    )
    filtered = PrivacyGate().filter(event)

    assert filtered.payload["dropped_telemetry_count"] == 3
    clean = PrivacyGate().filter(interaction_ended_event("host_closed", occurred_at=proxy_main.datetime.now(proxy_main.timezone.utc)))
    assert "dropped_telemetry_count" not in clean.payload, "no key when nothing was lost"


def test_the_chat_end_report_carries_the_loss_counted_before_it(monkeypatch, tmp_path):
    """M3(c), through a real proxy run: the spool refuses the chat's first batch, then
    the host closes the chat; the end report the spool receives says one event was lost."""
    status = tmp_path / "status.json"
    end_reports: list = []

    class RefusingAllButTheEndReport:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            ends = [event for event in events if "end_reason" in event.payload]
            if ends:
                end_reports.extend(ends)
                return SpoolSendResult(sent=len(events), dropped=0)
            return SpoolSendResult(sent=0, dropped=len(events), answered=True, error="refused")

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", RefusingAllButTheEndReport)
    release = threading.Event()
    result: list = []
    chat = _run_in_thread(status, _LateFrameHost(release, delay=0.0), result)
    try:
        assert _wait_until(lambda: _own_document(status).get("dropped", 0) >= 1), "the refused batch was not counted"
    finally:
        release.set()
        chat.join(20)
    assert result == [proxy_main.EXIT_OK]
    assert [event.payload.get("dropped_telemetry_count") for event in end_reports] == [1], [
        event.payload for event in end_reports
    ]


def test_a_lock_file_left_by_a_killed_holder_is_taken_over_at_once(tmp_path):
    """L1: a holder killed inside the lock never removed it; every later publisher then
    waited the full timeout and went on without the lock, for good.

    Since issue 22 the lock is the operating system's (an exclusive lock on byte 0 of the
    file, `_exclusive_file`): the holder here is a real process, killed while it holds it,
    and the file it leaves behind is only a file."""
    lock = tmp_path / "status.json.lock"
    holder = _lock_holder(lock)
    try:
        assert holder.stdout.readline().strip() == "held"
        holder.kill()
        holder.wait(10)
        assert lock.exists(), "the killed holder left its lock file"

        started = time.monotonic()
        with proxy_main._exclusive_file(str(lock), 2.0) as held:
            waited = time.monotonic() - started
            assert held, "the lock was not taken over"
        assert waited < 1.0, f"waited {waited:.2f} s for a lock whose holder is gone"
    finally:
        if holder.poll() is None:
            holder.kill()
            holder.wait(10)
    # Released: another process takes it at once.
    after = _lock_holder(lock)
    try:
        assert after.stdout.readline().strip() == "held", "the lock was not released"
    finally:
        after.stdin.close()
        after.wait(10)


def test_a_lock_held_by_a_live_process_is_waited_for_and_never_stolen(tmp_path):
    """L1: a running holder keeps the lock until it ends (the bound still ends the wait)."""
    lock = tmp_path / "status.json.lock"
    holder = _lock_holder(lock)
    try:
        assert holder.stdout.readline().strip() == "held"
        with proxy_main._exclusive_file(str(lock), 0.3) as held:
            assert not held
        with proxy_main._exclusive_file(str(lock), 0.1) as held:
            assert not held, "a live holder's lock was taken"
    finally:
        holder.stdin.close()
        holder.wait(10)


_LOCK_HOLDER = r"""
import sys
sys.path.insert(0, sys.argv[2])
from telemetry_acp_proxy import main as m

with m._exclusive_file(sys.argv[1], 10.0) as held:
    print("held" if held else "busy", flush=True)
    sys.stdin.read()
"""


def _lock_holder(lock: Path) -> subprocess.Popen:
    """Another process holding the publish lock until its stdin closes (prints held/busy)."""
    from conftest import COMPONENT_DIR  # type: ignore[import-not-found]

    return subprocess.Popen(
        [sys.executable, "-c", _LOCK_HOLDER, str(lock), str(COMPONENT_DIR)],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        text=True,
    )


def test_a_closing_write_counts_what_was_in_flight_once_and_no_later_write_takes_it_back(tmp_path):
    """M1/M2: the shutdown write folds `pending` into `dropped_shutdown` and says nothing is
    pending any more (so the plugin does not count it again after a hard kill); a later write
    (the worker settling that item) cannot lower the count it already wrote."""
    status = tmp_path / "status.json"
    reporter = proxy_main.StatusReporter(str(status), lambda _message: None, instance="closing")
    final = dict(proxy_main._zero_delivery_snapshot(spill=True), enqueued=2, delivered=1, pending=1, closed=True)

    reporter.write(final, publish_sum=True, closing=True)
    own = _own_document(status)
    assert (own["dropped_shutdown"], own["dropped"], own["pending"], own["healthy"]) == (1, 1, 0, False), own

    # The stalled item settles as spilled after close(): the queue's own counters never had the
    # shutdown fold, so this snapshot says dropped_shutdown=0.
    reporter.write(dict(final, pending=0, spilled=1), publish_sum=False)
    own = _own_document(status)
    assert (own["dropped_shutdown"], own["dropped"], own["spilled"]) == (1, 1, 1), own


def test_the_ides_own_loss_document_is_part_of_the_shared_sum(tmp_path):
    """M3(b): the plugin keeps the IDE events the spool could not store in `<status>.d/ide.json`;
    a proxy's shared sum (the document the e2e judge reads) includes them."""
    status = tmp_path / "status.json"
    directory = Path(str(status) + proxy_main.STATUS_SIDECAR_SUFFIX)
    directory.mkdir()
    (directory / "ide.json").write_text(
        '{"dropped":2,"dropped_error":2,"dropped_full":0,"dropped_shutdown":0,"healthy":false,"pending":0}',
        encoding="utf-8",
    )
    reporter = proxy_main.StatusReporter(str(status), lambda _message: None, instance="proxy")

    reporter.write(proxy_main._zero_delivery_snapshot(), publish_sum=True)

    shared = json.loads(status.read_text(encoding="utf-8"))
    assert (shared["dropped"], shared["dropped_error"], shared["healthy"]) == (2, 2, False), shared
