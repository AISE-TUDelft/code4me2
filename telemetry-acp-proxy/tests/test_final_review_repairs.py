"""Repairs from the final review of the plugin and proxy (issue 22, `evidence/gemini-final-plugin-review.md`).

* 1 (review 2.1): the publish lock beside the shared status document is an OS lock that the
  IDE's ``ProxyDeliveryStatus`` takes too (an exclusive byte-range lock on byte 0 of
  ``<status file>.lock``, ``FileChannel.tryLock(0, 1, false)`` in the IDE). Two takers of a
  lock a killed holder left can never both hold it, and a killed holder never blocks anyone;
* 4 (review 3.3): a write the host refused ends its intent at once, without the grace;
* 5 (review 2.2): a batch queued right after the idle write reaches the document within the
  throttle window even when no further frame arrives;
* 8 (review 1.2): only the first loss bypasses the status-write throttle; later drops and
  spills follow it (and still reach the document within the window).
"""

from __future__ import annotations

import io
import json
import os
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Optional

from conftest import COMPONENT_DIR, python_digest, skip_unless_strict  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.framing import encode_message
from telemetry_acp_proxy.observe import AcpDirection
from telemetry_acp_proxy.framing import FrameReader
from telemetry_acp_proxy.spool_client import SpoolSendResult
from telemetry_acp_proxy.write_intents import WriteIntentTracker

from test_spill import CAPABILITY, RUN_ID, _policy  # type: ignore[import-not-found]

SILENT_AGENT = [sys.executable, "-c", "import sys\nfor _ in sys.stdin.buffer: pass"]


def _wait_until(predicate, timeout: float = 10.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return True
        time.sleep(0.01)
    return predicate()


def _own_document(status: Path) -> dict:
    documents = sorted(Path(str(status) + proxy_main.STATUS_SIDECAR_SUFFIX).glob("*.json"))
    assert len(documents) <= 1, documents
    try:
        return json.loads(documents[0].read_text(encoding="utf-8")) if documents else {}
    except (OSError, ValueError):
        return {}


def _initialize(request_id: int) -> bytes:
    return encode_message({"jsonrpc": "2.0", "id": request_id, "method": "initialize", "params": {}})


class _ScriptedHost:
    """Host stdin: ``chunks`` (each after its delay), then EOF once ``release`` is set."""

    def __init__(self, release: threading.Event, chunks: list[tuple[float, bytes]]) -> None:
        self._release = release
        self._chunks = list(chunks)
        self.sent = threading.Event()

    def read1(self, _size: int = -1) -> bytes:
        if self._chunks:
            delay, chunk = self._chunks.pop(0)
            time.sleep(delay)
            if not self._chunks:
                self.sent.set()
            return chunk
        assert self._release.wait(30), "the held proxy was never released"
        return b""

    read = read1


def _run_in_thread(status: Path, host, result: list, **options) -> threading.Thread:
    chat = threading.Thread(
        target=lambda: result.append(
            proxy_main.run_proxy(
                agent_cmd=SILENT_AGENT,
                agent_digest=python_digest(),
                spool_endpoint=options.pop("spool_endpoint", "file:///tmp/final-review-spool.jsonl"),
                capability=CAPABILITY,
                status_file=str(status),
                host_read=host,
                host_write=io.BytesIO(),
                diagnostics=lambda _message: None,
                **options,
            )
        ),
        name="chat-main",
    )
    chat.start()
    return chat


# --------------------------------------------------------------------------
# 1. The publish lock (review 2.1)
# --------------------------------------------------------------------------

_TAKER = r"""
import json, os, sys, time
sys.path.insert(0, sys.argv[4])
from telemetry_acp_proxy import main as m, shared_files

lock, workdir, me = sys.argv[1], sys.argv[2], sys.argv[3]
real_replace = shared_files.replace


def replace(source, target):
    # A deterministic interleaving for a takeover by replace (the protocol before issue 22):
    # both takers passed their check of the stale content; "a" replaces first, "b" only once
    # "a" is inside.
    if os.path.abspath(target) == os.path.abspath(lock):
        open(os.path.join(workdir, "at-replace-" + me), "w").close()
        deadline = time.monotonic() + 3
        while time.monotonic() < deadline and len([n for n in os.listdir(workdir) if n.startswith("at-replace-")]) < 2:
            time.sleep(0.002)
        if me == "b":
            while time.monotonic() < deadline and not os.path.exists(os.path.join(workdir, "inside-a")):
                time.sleep(0.002)
    return real_replace(source, target)


shared_files.replace = replace
while not os.path.exists(os.path.join(workdir, "go")):
    time.sleep(0.002)
with m._exclusive_file(lock, 10.0) as held:
    overlap = []
    if held:
        inside = os.path.join(workdir, "inside-" + me)
        open(inside, "w").close()
        time.sleep(0.6)
        overlap = [n for n in os.listdir(workdir) if n.startswith("inside-") and n != "inside-" + me]
        os.unlink(inside)
print(json.dumps({"held": held, "overlap": overlap}), flush=True)
"""

def _python(script: str, *arguments: str) -> subprocess.Popen:
    return subprocess.Popen(
        [sys.executable, "-c", script, *arguments],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        text=True,
        env=dict(os.environ),
    )


def _dead_pid() -> int:
    process = subprocess.Popen([sys.executable, "-c", "pass"])
    process.wait(10)
    return process.pid


def test_two_takers_of_a_lock_a_killed_holder_left_never_hold_it_at_once(tmp_path):
    """Review 2.1 (1): both takers saw the same stale content; with a takeover by replace the
    second overwrote the first's live lock and both summed into the shared document at once."""
    lock = tmp_path / "status.json.lock"
    lock.write_text(json.dumps({"pid": _dead_pid(), "token": "killed"}), encoding="utf-8")
    workdir = tmp_path / "work"
    workdir.mkdir()
    takers = [_python(_TAKER, str(lock), str(workdir), name, str(COMPONENT_DIR)) for name in ("a", "b")]
    (workdir / "go").write_text("", encoding="utf-8")
    outcomes = []
    for taker in takers:
        out, _ = taker.communicate(timeout=60)
        outcomes.append(json.loads(out.strip().splitlines()[-1]))

    assert [outcome["overlap"] for outcome in outcomes] == [[], []], f"both held the lock at once: {outcomes}"
    assert all(outcome["held"] for outcome in outcomes), f"a taker never got the lock: {outcomes}"


def test_a_lock_file_left_by_the_earlier_protocol_never_blocks(tmp_path):
    """A content lock of the earlier protocol (a pid that still runs, no pid at all) is only a file now."""
    lock = tmp_path / "status.json.lock"
    for content in (json.dumps({"pid": os.getpid(), "token": "running"}), ""):
        lock.write_text(content, encoding="utf-8")
        started = time.monotonic()
        with proxy_main._exclusive_file(str(lock), 5.0) as held:
            assert held
        assert time.monotonic() - started < 1.0


_JAVA_HOLDER = """
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

public class LockHolder {
    public static void main(String[] args) throws Exception {
        long end = System.nanoTime() + Long.parseLong(args[1]) * 1_000_000L;
        try (FileChannel channel = FileChannel.open(Paths.get(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            FileLock lock = channel.tryLock(0, 1, false);
            while (lock == null && System.nanoTime() < end) {
                Thread.sleep(10);
                lock = channel.tryLock(0, 1, false);
            }
            System.out.println(lock != null ? "held" : "busy");
            System.out.flush();
            while (System.in.read() >= 0) { }
        }
    }
}
"""


def _java_tools() -> Optional[tuple[str, str]]:
    homes = [os.environ.get("JAVA_HOME")]
    for home in homes:
        if home:
            suffix = ".exe" if os.name == "nt" else ""
            java = Path(home) / "bin" / f"java{suffix}"
            javac = Path(home) / "bin" / f"javac{suffix}"
            if java.is_file() and javac.is_file():
                return str(java), str(javac)
    java, javac = shutil.which("java"), shutil.which("javac")
    return (java, javac) if java and javac else None


def test_the_proxy_and_the_ide_exclude_each_other(tmp_path):
    """The IDE takes the same lock with `FileChannel.tryLock(0, 1, false)` (`ProxyDeliveryStatus`)."""
    tools = _java_tools()
    if tools is None:
        skip_unless_strict("no JDK (java and javac) to hold the lock the way the IDE does")
        return
    java, javac = tools
    source = tmp_path / "LockHolder.java"
    source.write_text(_JAVA_HOLDER, encoding="utf-8")
    classes = tmp_path / "classes"
    classes.mkdir()
    subprocess.run([javac, "-d", str(classes), str(source)], check=True, timeout=120)
    lock = tmp_path / "status.json.lock"

    def java_holder(wait_ms: int) -> subprocess.Popen:
        return subprocess.Popen(
            [java, "-cp", str(classes), "LockHolder", str(lock), str(wait_ms)],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            text=True,
        )

    ide = java_holder(10_000)
    try:
        assert ide.stdout.readline().strip() == "held"
        with proxy_main._exclusive_file(str(lock), 0.3) as held:
            assert not held, "the proxy published while the IDE held the lock"
        ide.stdin.close()
        ide.wait(30)
    finally:
        if ide.poll() is None:
            ide.kill()
            ide.wait(10)

    with proxy_main._exclusive_file(str(lock), 2.0) as held:
        assert held
        ide = java_holder(300)
        try:
            assert ide.stdout.readline().strip() == "busy", "the IDE took the lock while the proxy held it"
        finally:
            ide.stdin.close()
            ide.wait(30)


# --------------------------------------------------------------------------
# 5. and 8. The status-write throttle (reviews 2.2 and 1.2)
# --------------------------------------------------------------------------


def test_a_batch_queued_right_after_the_idle_write_is_written_without_another_frame(monkeypatch, tmp_path):
    """Review 2.2: the idle write said `pending: 0`; a batch queued within the throttle window
    was not written until the next frame, so a kill meanwhile reported nothing lost."""
    status = tmp_path / "status.json"
    stuck = threading.Event()
    calls: list[int] = []

    class SecondSendHangs:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            calls.append(len(events))
            if len(calls) >= 2:
                assert stuck.wait(30)
            return SpoolSendResult(sent=len(events), dropped=0)

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", SecondSendHangs)
    release = threading.Event()
    host = _ScriptedHost(release, [(0.4, _initialize(1)), (0.1, _initialize(2))])
    result: list = []
    chat = _run_in_thread(status, host, result)
    try:
        assert host.sent.wait(10)
        assert _wait_until(lambda: len(calls) >= 2, 5), "the second batch never reached the spool"
        written = _wait_until(lambda: _own_document(status).get("pending", 0) >= 1, 1.0)
        on_disk = _own_document(status)
    finally:
        stuck.set()
        release.set()
        chat.join(30)
    assert written, f"the queued batch never reached the document: {on_disk}"
    assert result == [proxy_main.EXIT_OK]


def _count_frame_writes(monkeypatch) -> list[str]:
    writes: list[str] = []
    real = proxy_main.StatusReporter.write

    def write(self, document, *, publish_sum, closing=False):
        if not publish_sum:
            writes.append(threading.current_thread().name)
        return real(self, document, publish_sum=publish_sum, closing=closing)

    monkeypatch.setattr(proxy_main.StatusReporter, "write", write)
    return writes


def test_a_burst_of_drops_writes_the_first_at_once_and_the_rest_through_the_throttle(monkeypatch, tmp_path):
    """Review 1.2: every drop bypassed the throttle (one temp file + rename per dropped batch)."""
    status = tmp_path / "status.json"
    burst = 30

    class RefusingSpool:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            return SpoolSendResult(sent=0, dropped=len(events), answered=True, error="refused")

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", RefusingSpool)
    writes = _count_frame_writes(monkeypatch)
    release = threading.Event()
    frames = b"".join(_initialize(index) for index in range(1, burst + 1))
    host = _ScriptedHost(release, [(0.4, frames)])
    result: list = []
    chat = _run_in_thread(status, host, result)
    try:
        assert _wait_until(lambda: _own_document(status).get("dropped", 0) >= 1, 5), "the first drop was not written at once"
        counted = _wait_until(lambda: _own_document(status).get("dropped", 0) == burst, 3)
        on_disk = _own_document(status)
        during = len(writes)
    finally:
        release.set()
        chat.join(30)
    assert counted, f"not every drop reached the document while the proxy ran: {on_disk}"
    assert during <= 8, f"{during} status writes for {burst} drops: {writes}"
    assert result == [proxy_main.EXIT_OK]


def test_a_burst_of_spills_follows_the_throttle_and_every_spill_is_written(monkeypatch, tmp_path):
    status = tmp_path / "status.json"
    inbox = tmp_path / "inbox"
    inbox.mkdir()
    burst = 20

    class UnreachableSpool:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            return SpoolSendResult(sent=0, dropped=len(events), unreachable=True, error="unreachable")

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", UnreachableSpool)
    writes = _count_frame_writes(monkeypatch)
    policy = _policy()
    release = threading.Event()
    frames = b"".join(_initialize(index) for index in range(1, burst + 1))
    host = _ScriptedHost(release, [(0.4, frames)])
    result: list = []
    chat = _run_in_thread(
        status,
        host,
        result,
        spool_endpoint="http://127.0.0.1:9/spool",
        policy=policy,
        policy_digest=policy.policy_digest,
        agent_run_id=RUN_ID,
        spill_dir=str(inbox),
    )
    try:
        counted = _wait_until(lambda: _own_document(status).get("spilled", 0) == burst, 10)
        on_disk = _own_document(status)
        during = len(writes)
    finally:
        release.set()
        chat.join(30)
    assert counted, f"not every spill reached the document while the proxy ran: {on_disk}"
    assert on_disk["dropped"] == 0, on_disk
    assert during <= 8, f"{during} status writes for {burst} spills: {writes}"
    assert result == [proxy_main.EXIT_OK]


# --------------------------------------------------------------------------
# 4. A refused write ends its intent at once (review 3.3)
# --------------------------------------------------------------------------


def _frames(*messages) -> list:
    reader = FrameReader()
    return list(reader.feed(b"".join(encode_message(message) for message in messages)))


def test_a_write_the_host_refused_ends_its_intent_at_once():
    notices: list[dict] = []
    ended = threading.Event()

    def notify(notice):
        notices.append(dict(notice))
        if notice["op"] == "end" and sum(1 for n in notices if n["op"] == "end") == 2:
            ended.set()
        return 200

    tracker = WriteIntentTracker(notify, intent_ids=iter(["i-refused", "i-applied"]).__next__)
    write = {"jsonrpc": "2.0", "id": 7, "method": "fs/write_text_file", "params": {"sessionId": "s", "path": "/w/a.kt", "content": "x"}}
    tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(write))
    tracker.before_forward(AcpDirection.HOST_TO_AGENT, _frames({"jsonrpc": "2.0", "id": 7, "error": {"code": -32000, "message": "refused"}}))
    tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(dict(write, id=8)))
    tracker.before_forward(AcpDirection.HOST_TO_AGENT, _frames({"jsonrpc": "2.0", "id": 8, "result": None}))
    assert ended.wait(5)
    tracker.close()

    ends = {notice["intent_id"]: notice for notice in notices if notice["op"] == "end"}
    assert ends["i-refused"].get("immediate") is True, ends
    assert "immediate" not in ends["i-applied"], "an applied write keeps the grace"


# --------------------------------------------------------------------------
# 9. Lows: an agent crash report the spool refused after shutdown (review 2.5)
# --------------------------------------------------------------------------


def test_a_crash_report_the_spool_refused_after_shutdown_is_counted(monkeypatch, tmp_path):
    """Review 2.5: the crash report is sent after the shutdown write; a refusal was only a
    diagnostic and the status document said nothing was lost."""
    status = tmp_path / "status.json"
    refused: list[str] = []

    class RefusingTheCrashReport:
        def __init__(self, endpoint, capability, **kwargs):
            pass

        def send(self, events, **_options):
            if any(event.event_type == "system.agent.crashed" for event in events):
                refused.append("crash")
                return SpoolSendResult(sent=0, dropped=len(events), answered=True, error="refused")
            return SpoolSendResult(sent=len(events), dropped=0)

    monkeypatch.setattr(proxy_main, "LocalSpoolClient", RefusingTheCrashReport)
    code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, "-c", "import sys\nsys.stdin.buffer.read()\nsys.exit(3)"],
        agent_digest=python_digest(),
        spool_endpoint="file:///tmp/final-review-crash-spool.jsonl",
        capability=CAPABILITY,
        status_file=str(status),
        host_read=io.BytesIO(_initialize(1)),
        host_write=io.BytesIO(),
        diagnostics=lambda _message: None,
    )

    assert code == proxy_main.EXIT_AGENT_CRASH
    assert refused == ["crash"]
    document = _own_document(status)
    assert (document.get("dropped"), document.get("dropped_error")) == (1, 1), document
    assert json.loads(status.read_text(encoding="utf-8"))["dropped"] == 1
