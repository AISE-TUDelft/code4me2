"""Issue 15, repair round 2: delivery and status-reporting defects found by review.

* one batch per POST (coalescing was removed again);
* a 5xx that outlives the retries is spilled, a refusal (401/403) is not;
* a drop counted on the delivery worker reaches the status at once;
* a shutdown that leaves an item in flight counts it and keeps the proxy's document;
* the shared status sum never goes down when proxies stop together, nor while an
  older document is being migrated.
"""

from __future__ import annotations

import inspect
import io
import json
import os
import sys
import threading
import time
import urllib.error
from pathlib import Path

from conftest import fixture_path, python_digest  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy import spool_client
from telemetry_acp_proxy.delivery import DeliveryBatch, DeliveryQueue
from telemetry_acp_proxy.spool_client import SpoolSendResult

from test_spill import CAPABILITY, RUN_ID, _policy, _spilled_events  # type: ignore[import-not-found]
from test_status_file import INITIALIZE_FRAME, _HeldHostStream  # type: ignore[import-not-found]


def _wait_until(predicate, timeout: float = 10.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.01)
    return predicate()


def _sidecars(status: Path) -> list[Path]:
    directory = Path(str(status) + proxy_main.STATUS_SIDECAR_SUFFIX)
    return sorted(directory.glob("*.json")) if directory.is_dir() else []


def test_one_batch_per_post_even_with_a_backlog():
    """Coalescing was removed: whatever is queued behind a slow delivery goes out one batch per call."""
    posts: list[int] = []
    release = threading.Event()

    def deliver(batch: DeliveryBatch) -> None:
        posts.append(len(batch.events))
        if len(posts) == 1:
            assert release.wait(5)

    queue = DeliveryQueue(deliver)
    queue.enqueue(DeliveryBatch(events=("e0",)))
    assert _wait_until(lambda: len(posts) == 1)
    for index in range(1, 11):
        queue.enqueue(DeliveryBatch(events=(f"e{index}",)))
    release.set()
    assert _wait_until(lambda: queue.snapshot()["delivered"] == 11)
    queue.close(timeout=1.0)

    assert posts == [1] * 11
    assert "coalesce" not in inspect.signature(DeliveryQueue).parameters


def _run_with_transport(monkeypatch, tmp_path, transport) -> dict:
    """One echo chat whose spool transport is ``transport``; the final status document."""
    real = spool_client.LocalSpoolClient

    def factory(endpoint, capability, **kwargs):
        return real(endpoint, capability, transport=transport, sleep=lambda _seconds: None, **kwargs)

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", factory)
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    status = tmp_path / "status.json"
    policy = _policy()
    code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, str(fixture_path("echo_agent.py"))],
        agent_digest=python_digest(),
        spool_endpoint="http://127.0.0.1:9/spool",
        capability=CAPABILITY,
        policy=policy,
        policy_digest=policy.policy_digest,
        agent_run_id=RUN_ID,
        status_file=str(status),
        spill_dir=str(inbox),
        host_read=io.BytesIO(INITIALIZE_FRAME),
        host_write=io.BytesIO(),
        diagnostics=lambda _message: None,
    )
    assert code == proxy_main.EXIT_OK
    document = json.loads(status.read_text(encoding="utf-8"))
    document["spilled_events"] = len(_spilled_events(inbox))
    return document


def _failing_with(status_code: int):
    def transport(endpoint, capability, payload):
        raise urllib.error.HTTPError(endpoint, status_code, "scripted", {}, None)

    return transport


def test_a_5xx_that_outlives_the_retries_is_spilled_not_dropped(monkeypatch, tmp_path):
    """Review 4.1: the IDE answers 500 when it could not store a batch (a scanner holding
    the spool file, the spool ended during a teardown). That is no answer: the batch was not
    stored, so it must be kept for the next activation (spilled), not counted as dropped."""
    document = _run_with_transport(monkeypatch, tmp_path, _failing_with(500))

    assert document["dropped"] == 0, document
    assert document["spilled"] >= 1 and document["spilled_events"] >= 1, document


def test_a_refusal_is_still_never_spilled(monkeypatch, tmp_path):
    """A 403 (collection ended) is the spool's answer: the batch is dropped and counted, never spilled."""
    document = _run_with_transport(monkeypatch, tmp_path, _failing_with(403))

    assert document["spilled_events"] == 0, document
    assert document["dropped"] >= 1, document


def test_a_drop_on_the_delivery_worker_reaches_the_status_before_the_proxy_ends(monkeypatch, tmp_path):
    """Review 2.1: a proxy killed right after a drop must not take the count with it."""
    status = tmp_path / "status.json"

    class RefusingSpool:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            return SpoolSendResult(sent=0, dropped=len(events), answered=True, error="refused")

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", RefusingSpool)
    release = threading.Event()
    result: list[int] = []
    chat = threading.Thread(
        target=lambda: result.append(
            proxy_main.run_proxy(
                # An agent that answers nothing: no later frame can carry the count to disk.
                agent_cmd=[sys.executable, "-c", "import sys\nfor _ in sys.stdin.buffer: pass"],
                agent_digest=python_digest(),
                spool_endpoint="file:///tmp/repair2-spool.jsonl",
                capability="cap-1",
                status_file=str(status),
                host_read=_HeldHostStream(release),
                host_write=io.BytesIO(),
                diagnostics=lambda _message: None,
            )
        )
    )
    chat.start()
    try:
        # The chat is still open: only the worker's own report can make this visible.
        written = _wait_until(
            lambda: any(json.loads(path.read_text(encoding="utf-8"))["dropped"] >= 1 for path in _sidecars(status))
        )
    finally:
        release.set()
        chat.join(20)
    assert written, "the drop was not written while the proxy ran (a kill now would lose it)"
    assert result == [proxy_main.EXIT_OK]


def test_a_shutdown_that_leaves_an_item_in_flight_counts_it_and_keeps_the_document(tmp_path):
    """Review 1.1 (single-batch part): close() gave up while the one item in flight was
    still being spilled. The process ends right after, so that item is lost unless counted,
    and the proxy's document must stay."""
    status = tmp_path / "status.json"
    reporter = proxy_main.StatusReporter(str(status), lambda _message: None, instance="stalled")
    final = dict(proxy_main._zero_delivery_snapshot(spill=True), enqueued=2, delivered=1, pending=1, closed=True)

    reporter.write(final, publish_sum=True, closing=True)

    sidecars = _sidecars(status)
    assert [path.name for path in sidecars] == ["stalled.json"], "the document of a proxy with an item in flight was removed"
    own = json.loads(sidecars[0].read_text(encoding="utf-8"))
    shared = json.loads(status.read_text(encoding="utf-8"))
    assert own["dropped"] == 1 and own["dropped_shutdown"] == 1 and own["healthy"] is False, own
    assert shared["dropped"] == 1 and shared["healthy"] is False, shared


def test_the_shared_sum_never_goes_down_when_two_proxies_stop_together(monkeypatch, tmp_path):
    """Review 2.3: B computed its sum before A's drop was on disk and replaced the shared
    document after A had published 3; the shared document (the e2e judge reads it) said 0."""
    status = tmp_path / "status.json"
    a = proxy_main.StatusReporter(str(status), lambda _message: None, instance="a")
    b = proxy_main.StatusReporter(str(status), lambda _message: None, instance="b")
    zero = proxy_main._zero_delivery_snapshot()
    b_about_to_publish = threading.Event()
    a_done = threading.Event()
    real_write = proxy_main.write_status_document

    def write(path, snapshot, diagnostics):
        if threading.current_thread().name == "proxy-b" and os.path.abspath(path) == str(status) and not b_about_to_publish.is_set():
            b_about_to_publish.set()
            assert a_done.wait(5)
        real_write(path, snapshot, diagnostics)

    monkeypatch.setattr(proxy_main, "write_status_document", write)
    stopping_b = threading.Thread(target=lambda: b.write(dict(zero), publish_sum=True, closing=True), name="proxy-b")
    stopping_b.start()
    assert b_about_to_publish.wait(5)
    a.write(dict(zero, dropped_error=3, dropped=3, healthy=False), publish_sum=True, closing=True)
    a_done.set()
    stopping_b.join(5)

    shared = json.loads(status.read_text(encoding="utf-8"))
    assert shared["dropped"] == 3 and shared["healthy"] is False, shared


def test_an_older_document_s_loss_survives_a_second_proxy_starting_during_its_migration(monkeypatch, tmp_path):
    """Review 2.3 (migration): the first proxy created `<status>.d/` and had not yet kept the
    older document's loss when a second proxy published its sum without it."""
    status = tmp_path / "status.json"
    legacy = dict(proxy_main._zero_delivery_snapshot(), dropped_error=3, dropped=3, healthy=False)
    status.write_text(json.dumps(legacy), encoding="utf-8")
    first_migrating = threading.Event()
    first_may_go_on = threading.Event()
    real_write = proxy_main.write_status_document

    def write(path, snapshot, diagnostics):
        if threading.current_thread().name == "proxy-a" and path.endswith("legacy.json"):
            first_migrating.set()
            assert first_may_go_on.wait(5)
        real_write(path, snapshot, diagnostics)

    monkeypatch.setattr(proxy_main, "write_status_document", write)
    starting_a = threading.Thread(
        target=lambda: proxy_main.StatusReporter(str(status), lambda _message: None, instance="a"), name="proxy-a"
    )
    starting_a.start()
    assert first_migrating.wait(5)
    b = proxy_main.StatusReporter(str(status), lambda _message: None, instance="b")
    b.write(proxy_main._zero_delivery_snapshot(), publish_sum=True)
    shared_meanwhile = json.loads(status.read_text(encoding="utf-8"))
    reported_meanwhile = sum(json.loads(path.read_text(encoding="utf-8"))["dropped"] for path in _sidecars(status))
    first_may_go_on.set()
    starting_a.join(5)

    assert shared_meanwhile["dropped"] == 3, shared_meanwhile
    assert reported_meanwhile == 3, "the plugin (which sums <status>.d/) lost the older loss"
    assert sum(json.loads(path.read_text(encoding="utf-8"))["dropped"] for path in _sidecars(status)) == 3


def test_each_proxy_document_names_its_process(tmp_path):
    """Review 2.2: the plugin folds the documents of proxies that ended, by process id."""
    status = tmp_path / "status.json"
    reporter = proxy_main.StatusReporter(str(status), lambda _message: None, instance="me")

    reporter.write(proxy_main._zero_delivery_snapshot(), publish_sum=True)

    own = json.loads(_sidecars(status)[0].read_text(encoding="utf-8"))
    assert own["pid"] == os.getpid()
    shared = json.loads(status.read_text(encoding="utf-8"))
    assert "pid" not in shared, "the shared document keeps its exact key set"
