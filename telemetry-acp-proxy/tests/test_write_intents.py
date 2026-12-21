"""Write-intent notices (decision 09): the IDE learns a study agent's write first.

* the ``begin`` notice is posted before the ``fs/write_text_file`` bytes reach
  the host, and the host's answer posts the ``end``;
* a notice that times out, a 404 (a plugin without the endpoint) or any other
  failure still forwards the write, within one second, and is counted;
* no other frame sends anything, the forwarded bytes are unchanged, and the
  path never appears in a diagnostic or the status document.
"""

from __future__ import annotations

import collections
import json
import os
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Optional

from conftest import fixture_path, python_digest  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.forwarder import AcpForwarder
from telemetry_acp_proxy.framing import FrameReader, encode_message
from telemetry_acp_proxy.observe import AcpDirection, Observer
from telemetry_acp_proxy.spool_client import LocalSpoolClient, write_intent_endpoint
from telemetry_acp_proxy.write_intents import MAX_PENDING, WriteIntentTracker

CANARY = "CANARY_WRITE_PATH_7f3a"
PATH = f"/work/project/src/{CANARY}/Main.kt"
CAPABILITY = "cap-write-intent"


def _write_request(request_id: Any = 7, *, path: Any = PATH, session: Any = "sess-1") -> dict:
    return {
        "jsonrpc": "2.0",
        "id": request_id,
        "method": "fs/write_text_file",
        "params": {"sessionId": session, "path": path, "content": "new file content"},
    }


def _response(request_id: Any = 7) -> dict:
    return {"jsonrpc": "2.0", "id": request_id, "result": None}


def _frames(*messages: dict) -> list:
    return FrameReader().feed(b"".join(encode_message(message) for message in messages))


class _Recorder:
    """A notifier that records every notice (in a shared log when given one)."""

    def __init__(
        self,
        *,
        status: int = 200,
        block: Optional[threading.Event] = None,
        raises: Optional[BaseException] = None,
        log: Optional[list] = None,
    ) -> None:
        self.status = status
        self.block = block
        self.raises = raises
        self.log = log if log is not None else []
        self.notices: list[dict] = []
        self.lock = threading.Lock()
        self.ended = threading.Event()

    def __call__(self, notice) -> int:
        with self.lock:
            self.notices.append(dict(notice))
            self.log.append(("notice", notice["op"]))
        if notice["op"] == "end":
            self.ended.set()
        if self.block is not None:
            self.block.wait(30)
        if self.raises is not None:
            raise self.raises
        return self.status

    def ops(self) -> list[str]:
        with self.lock:
            return [notice["op"] for notice in self.notices]


class _Channel:
    """An in-memory pipe with ``read1``: a pump reads it, a test or a pump writes it."""

    def __init__(self, *, log: Optional[list] = None, label: str = "") -> None:
        self._condition = threading.Condition()
        self._chunks: collections.deque[bytes] = collections.deque()
        self._closed = False
        self.written = bytearray()
        self._log = log
        self._label = label

    def write(self, chunk: bytes) -> int:
        with self._condition:
            if self._closed:
                raise ValueError("write to a closed channel")
            if self._log is not None:
                self._log.append((self._label, bytes(chunk)))
            self._chunks.append(bytes(chunk))
            self.written.extend(chunk)
            self._condition.notify_all()
        return len(chunk)

    def flush(self) -> None:
        return None

    def close(self) -> None:
        with self._condition:
            self._closed = True
            self._condition.notify_all()

    def read1(self, size: int) -> bytes:
        with self._condition:
            while not self._chunks and not self._closed:
                self._condition.wait(timeout=0.05)
            if not self._chunks:
                return b""
            chunk = self._chunks.popleft()
            if len(chunk) > size:
                self._chunks.appendleft(chunk[size:])
                return chunk[:size]
            return chunk

    def wait_for(self, needle: bytes, timeout: float = 10.0) -> bool:
        deadline = time.monotonic() + timeout
        with self._condition:
            while needle not in self.written:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                self._condition.wait(timeout=min(remaining, 0.05))
            return True


def _run_forwarder(tracker: WriteIntentTracker, host_in, host_out, agent_out, agent_in):
    forwarder = AcpForwarder(observer=Observer(), before_forward=tracker.before_forward)
    thread = threading.Thread(
        target=lambda: forwarder.run(host_in, host_out, agent_out, agent_in, grace_seconds=2.0),
        name="forwarder-under-test",
        daemon=True,
    )
    thread.start()
    return thread


# -- the forwarder hook -------------------------------------------------------


def test_the_begin_notice_is_posted_before_the_request_reaches_the_host():
    log: list = []
    recorder = _Recorder(log=log)
    tracker = WriteIntentTracker(recorder)
    request = encode_message(_write_request())
    host_in, host_out = _Channel(), _Channel(log=log, label="host")
    agent_out, agent_in = _Channel(), _Channel()
    # The request arrives in two chunks; it completes (and is announced) in the second.
    agent_out.write(request[:25])
    agent_out.write(request[25:])
    agent_out.close()
    host_in.close()

    _run_forwarder(tracker, host_in, host_out, agent_out, agent_in).join(10)

    assert bytes(host_out.written) == request, "the forwarded bytes are unchanged"
    begin = log.index(("notice", "begin"))
    completing = log.index(("host", request[25:]))
    assert begin < completing, log
    [notice] = recorder.notices
    assert notice["op"] == "begin" and notice["path"] == PATH and notice["acp_session_id"] == "sess-1"
    assert len(notice["intent_id"]) >= 16
    assert tracker.counters() == {"write_intents_count": 1, "write_intents_failed_count": 0}


def test_the_hosts_answer_ends_the_intent_and_reaches_the_agent_unchanged():
    recorder = _Recorder()
    tracker = WriteIntentTracker(recorder)
    host_in, host_out = _Channel(), _Channel()
    agent_out, agent_in = _Channel(), _Channel()
    thread = _run_forwarder(tracker, host_in, host_out, agent_out, agent_in)
    try:
        agent_out.write(encode_message(_write_request()))
        assert host_out.wait_for(b"fs/write_text_file")
        assert recorder.ops() == ["begin"], "nothing ends before the host answered"
        host_in.write(encode_message(_response()))
        assert recorder.ended.wait(5), "the host's answer must end the intent"
        assert agent_in.wait_for(b'"result"')
    finally:
        host_in.close()
        agent_out.close()
        thread.join(10)

    begin, end = recorder.notices
    assert end == {"op": "end", "intent_id": begin["intent_id"]}
    assert bytes(agent_in.written) == encode_message(_response())


def test_a_notice_that_times_out_still_forwards_within_one_second_and_is_counted():
    release = threading.Event()
    diagnostics: list[str] = []
    tracker = WriteIntentTracker(_Recorder(block=release), diagnostics=diagnostics.append)
    request = encode_message(_write_request())
    host_in, host_out = _Channel(), _Channel()
    agent_out, agent_in = _Channel(), _Channel()
    thread = _run_forwarder(tracker, host_in, host_out, agent_out, agent_in)
    try:
        started = time.monotonic()
        agent_out.write(request)
        assert host_out.wait_for(b"fs/write_text_file", timeout=5)
        elapsed = time.monotonic() - started
    finally:
        release.set()
        host_in.close()
        agent_out.close()
        thread.join(10)

    # Ordering, not speed: the write went on only once the one-second wait expired (a
    # wait never ends early, so a slow machine cannot fail this) ...
    assert elapsed >= 0.9, f"the write was forwarded before the notice timed out ({elapsed:.2f}s)"
    # ... and the latency bound keeps generous slack for a slow CI machine.
    assert elapsed < 4.0, f"the write waited {elapsed:.2f}s"
    assert bytes(host_out.written) == request
    assert tracker.counters() == {"write_intents_count": 1, "write_intents_failed_count": 1}
    assert len(diagnostics) == 1 and "timeout" in diagnostics[0]


def test_a_failing_notice_is_counted_and_the_path_never_reaches_a_diagnostic():
    diagnostics: list[str] = []
    for recorder in (
        _Recorder(status=404),
        _Recorder(status=403),
        _Recorder(raises=OSError(f"cannot reach the IDE for {PATH}")),
        _Recorder(raises=ValueError(PATH)),
    ):
        tracker = WriteIntentTracker(recorder, timeout=0.5, diagnostics=diagnostics.append)
        tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(_write_request()))
        assert tracker.counters() == {"write_intents_count": 1, "write_intents_failed_count": 1}
    # A path the IDE could not take (too long) is not announced: counted, not posted.
    recorder = _Recorder()
    tracker = WriteIntentTracker(recorder, diagnostics=diagnostics.append)
    tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(_write_request(path="/" + "a" * 5000)))
    assert recorder.notices == []
    assert tracker.counters() == {"write_intents_count": 1, "write_intents_failed_count": 1}

    assert any("status 404" in message for message in diagnostics)
    assert any("OSError" in message for message in diagnostics)
    assert not any(CANARY in message for message in diagnostics), diagnostics


def test_other_frames_send_nothing():
    recorder = _Recorder()
    tracker = WriteIntentTracker(recorder)
    agent_frames = _frames(
        {"jsonrpc": "2.0", "method": "session/update", "params": {"sessionId": "s", "update": {"path": PATH}}},
        {"jsonrpc": "2.0", "id": 3, "method": "fs/read_text_file", "params": {"sessionId": "s", "path": PATH}},
        # A notification has no answer to end it: not a write request.
        {"jsonrpc": "2.0", "method": "fs/write_text_file", "params": {"sessionId": "s", "path": PATH}},
        {"jsonrpc": "2.0", "id": 4, "result": {}},
    )
    host_frames = _frames(
        # The wrong direction for a write request.
        _write_request(9),
        {"jsonrpc": "2.0", "id": 99, "result": None},
        {"jsonrpc": "2.0", "id": 1, "method": "session/prompt", "params": {"sessionId": "s"}},
    )
    malformed = FrameReader().feed(b"{not json}\n")
    tracker.before_forward(AcpDirection.AGENT_TO_HOST, agent_frames + malformed)
    tracker.before_forward(AcpDirection.HOST_TO_AGENT, host_frames + malformed)

    assert recorder.notices == []
    assert tracker.counters() == {"write_intents_count": 0, "write_intents_failed_count": 0}
    assert not tracker.active


def test_a_hook_failure_never_stops_forwarding():
    diagnostics: list[str] = []

    def broken(direction, frames):
        raise RuntimeError(PATH)

    request = encode_message(_write_request())
    host_in, host_out = _Channel(), _Channel()
    agent_out, agent_in = _Channel(), _Channel()
    agent_out.write(request)
    agent_out.close()
    host_in.close()
    forwarder = AcpForwarder(observer=Observer(), before_forward=broken, diagnostics=diagnostics.append)
    forwarder.run(host_in, host_out, agent_out, agent_in, grace_seconds=2.0)

    assert bytes(host_out.written) == request
    assert any("RuntimeError" in message for message in diagnostics)
    assert not any(CANARY in message for message in diagnostics)


def test_close_ends_the_writes_the_host_never_answered():
    recorder = _Recorder()
    tracker = WriteIntentTracker(recorder)
    tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(_write_request(1), _write_request(2)))
    tracker.close()

    begins = {notice["intent_id"] for notice in recorder.notices if notice["op"] == "begin"}
    ends = {notice["intent_id"] for notice in recorder.notices if notice["op"] == "end"}
    assert len(begins) == 2 and ends == begins


def test_pending_writes_are_bounded():
    recorder = _Recorder()
    tracker = WriteIntentTracker(recorder)
    requests = [_write_request(index) for index in range(MAX_PENDING + 5)]
    tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(*requests))
    # The oldest were forgotten (their intents expire in the IDE); the newest still end.
    tracker.before_forward(AcpDirection.HOST_TO_AGENT, _frames(_response(0), _response(MAX_PENDING + 4)))
    tracker.close(timeout=5)

    ends = [notice for notice in recorder.notices if notice["op"] == "end"]
    assert len(ends) == MAX_PENDING  # the newest's answer plus every other pending one at close
    assert tracker.counters()["write_intents_count"] == MAX_PENDING + 5


def test_concurrent_requests_and_answers_pair_every_begin_with_its_end():
    """Both pump threads call the hook at once; every write's end names its own begin."""
    recorder = _Recorder()
    tracker = WriteIntentTracker(recorder)
    writes = 200
    forwarded: "collections.deque[int]" = collections.deque()
    produced = threading.Condition()

    def agent_pump() -> None:
        for index in range(writes):
            tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(_write_request(index, session=f"s{index % 4}")))
            with produced:
                forwarded.append(index)
                produced.notify_all()

    def host_pump() -> None:
        answered = 0
        while answered < writes:
            with produced:
                while not forwarded:
                    produced.wait(0.05)
                index = forwarded.popleft()
            tracker.before_forward(AcpDirection.HOST_TO_AGENT, _frames(_response(index)))
            answered += 1

    threads = [threading.Thread(target=agent_pump), threading.Thread(target=host_pump)]
    for thread in threads:
        thread.start()
    for thread in threads:
        thread.join(30)
    tracker.close(timeout=5)

    begins = [notice for notice in recorder.notices if notice["op"] == "begin"]
    ends = [notice for notice in recorder.notices if notice["op"] == "end"]
    assert len(begins) == writes and len({notice["intent_id"] for notice in begins}) == writes
    assert sorted(notice["intent_id"] for notice in ends) == sorted(notice["intent_id"] for notice in begins)
    assert tracker.counters() == {"write_intents_count": writes, "write_intents_failed_count": 0}


# -- the endpoint -------------------------------------------------------------


def test_the_write_intent_endpoint_is_the_spools_loopback_server_only():
    assert write_intent_endpoint("http://127.0.0.1:4711/spool") == "http://127.0.0.1:4711/write-intent"
    assert write_intent_endpoint("http://[::1]:4711/spool?x=1#f") == "http://[::1]:4711/write-intent"
    assert write_intent_endpoint("https://localhost:4711/spool") == "https://localhost:4711/write-intent"
    assert write_intent_endpoint("http://10.0.0.5:4711/spool") is None
    assert write_intent_endpoint("http://example.com/spool") is None
    assert write_intent_endpoint("file:///tmp/spool.jsonl") is None
    assert write_intent_endpoint("http://127.0.0.1:notaport/spool") is None


class _IdeStub:
    """The plugin's loopback IPC server: ``/spool`` acknowledges, ``/write-intent`` records."""

    def __init__(self, *, write_intent_status: int = 200, log: Optional[list] = None) -> None:
        stub = self
        self.notices: list[dict] = []
        self.headers: list[dict] = []
        self.spooled: list[dict] = []
        self.log = log if log is not None else []
        self.lock = threading.Lock()

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802 - http.server API
                body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
                if self.headers.get("X-Research-Capability") != CAPABILITY:
                    self._answer(401, {"error": "invalid capability"})
                    return
                if self.path == "/write-intent":
                    notice = json.loads(body)
                    with stub.lock:
                        stub.notices.append(notice)
                        stub.headers.append(dict(self.headers))
                        stub.log.append(("notice", notice["op"]))
                    self._answer(write_intent_status, {"status": "recorded"})
                elif self.path == "/spool":
                    events = json.loads(body)["events"]
                    with stub.lock:
                        stub.spooled.extend(events)
                    ids = [event["event_id"] for event in events]
                    self._answer(200, {"accepted": ids, "duplicate": [], "rejected": []})
                else:
                    self._answer(404, {"error": "not found"})

            def _answer(self, status: int, payload: dict) -> None:
                data = json.dumps(payload).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def log_message(self, *_args) -> None:
                return None

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.endpoint = f"http://127.0.0.1:{self.server.server_address[1]}/spool"
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


def test_post_write_intent_reaches_the_ide_directly_with_the_capability(monkeypatch):
    # An HTTP proxy from the environment must never see a notice (it names a file).
    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:1")
    monkeypatch.setenv("http_proxy", "http://127.0.0.1:1")
    monkeypatch.delenv("NO_PROXY", raising=False)
    monkeypatch.delenv("no_proxy", raising=False)
    for status in (200, 404):
        stub = _IdeStub(write_intent_status=status)
        try:
            client = LocalSpoolClient(stub.endpoint, CAPABILITY)
            tracker = WriteIntentTracker(client.post_write_intent)
            tracker.before_forward(AcpDirection.AGENT_TO_HOST, _frames(_write_request()))
            expected_failed = 0 if status == 200 else 1
            assert tracker.counters() == {"write_intents_count": 1, "write_intents_failed_count": expected_failed}
            [notice] = stub.notices
            assert notice == {
                "op": "begin",
                "intent_id": notice["intent_id"],
                "acp_session_id": "sess-1",
                "path": PATH,
            }
            assert stub.spooled == [], "a write intent is never a spool delivery"
        finally:
            stub.close()


# -- end to end through run_proxy --------------------------------------------


class _HostOutput:
    """The host's side of the proxy's stdout: records what arrives, in the shared log."""

    def __init__(self, log: list, lock: threading.Lock) -> None:
        self.buffer = bytearray()
        self._condition = threading.Condition()
        self._log = log
        self._lock = lock

    def write(self, chunk: bytes) -> int:
        with self._lock:
            self._log.append(("host", bytes(chunk)))
        with self._condition:
            self.buffer.extend(chunk)
            self._condition.notify_all()
        return len(chunk)

    def flush(self) -> None:
        return None

    def close(self) -> None:
        return None

    def wait_for(self, needle: bytes, timeout: float = 15.0) -> bool:
        deadline = time.monotonic() + timeout
        with self._condition:
            while needle not in self.buffer:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    return False
                self._condition.wait(min(remaining, 0.05))
            return True


def _run_write_agent(tmp_path, stub: _IdeStub, log: list, lock: threading.Lock):
    target = str(tmp_path / CANARY / "Main.kt")
    status = tmp_path / "status.json"
    diagnostics: list[str] = []
    read_fd, write_fd = os.pipe()
    host_read = os.fdopen(read_fd, "rb", buffering=0)
    host_writer = os.fdopen(write_fd, "wb", buffering=0)
    host_output = _HostOutput(log, lock)
    initialize = {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": 1}}
    failures: list[str] = []

    def drive_host() -> None:
        try:
            host_writer.write(encode_message(initialize))
            if not host_output.wait_for(b"fs/write_text_file"):
                failures.append("the agent's write never reached the host")
                return
            host_writer.write(encode_message(_response("write-1")))
            if not host_output.wait_for(b'"protocolVersion"'):
                failures.append("the agent never answered initialize")
        finally:
            host_writer.close()

    driver = threading.Thread(target=drive_host, daemon=True)
    driver.start()
    exit_code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, str(fixture_path("write_agent.py"))],
        agent_digest=python_digest(),
        spool_endpoint=stub.endpoint,
        capability=CAPABILITY,
        status_file=str(status),
        agent_env={"WRITE_AGENT_PATH": target, "WRITE_AGENT_SESSION": "sess-e2e"},
        host_read=host_read,
        host_write=host_output,
        diagnostics=diagnostics.append,
    )
    driver.join(15)
    host_read.close()
    assert not failures, failures
    return exit_code, target, status, diagnostics, host_output


def test_run_proxy_announces_the_agents_write_first_and_counts_it(tmp_path):
    log: list = []
    lock = threading.Lock()
    stub = _IdeStub(log=log)
    try:
        exit_code, target, status, diagnostics, host_output = _run_write_agent(tmp_path, stub, log, lock)
    finally:
        stub.close()

    assert exit_code == proxy_main.EXIT_OK
    begin, end = stub.notices
    assert begin["op"] == "begin" and begin["path"] == target and begin["acp_session_id"] == "sess-e2e"
    assert end == {"op": "end", "intent_id": begin["intent_id"]}
    first_host_write = next(index for index, entry in enumerate(log) if entry[0] == "host" and b"fs/write_text_file" in entry[1])
    assert log.index(("notice", "begin")) < first_host_write, "the IDE must know before the host sees the write"
    # Byte-preserving: the host got exactly the agent's request, then its initialize answer.
    request = {
        "jsonrpc": "2.0",
        "id": "write-1",
        "method": "fs/write_text_file",
        "params": {"sessionId": "sess-e2e", "path": target, "content": "written by the agent\n"},
    }
    expected = (
        json.dumps(request, separators=(",", ":")) + "\n"
        + json.dumps({"jsonrpc": "2.0", "id": 1, "result": {"protocolVersion": 1}}, separators=(",", ":")) + "\n"
    ).encode("utf-8")
    assert bytes(host_output.buffer) == expected

    raw = status.read_text(encoding="utf-8")
    document = json.loads(raw)
    assert document["write_intents_count"] == 1 and document["write_intents_failed_count"] == 0
    assert CANARY not in raw
    assert any("write intents: writes=1 unannounced=0" in message for message in diagnostics)
    assert not any(CANARY in message for message in diagnostics), diagnostics
    assert stub.spooled, "the chat's telemetry still reached the spool"
    assert CANARY not in json.dumps(stub.spooled), "the path reached a canonical event"


def test_run_proxy_forwards_the_write_when_the_ide_has_no_endpoint(tmp_path):
    log: list = []
    lock = threading.Lock()
    stub = _IdeStub(write_intent_status=404, log=log)
    try:
        exit_code, target, status, diagnostics, host_output = _run_write_agent(tmp_path, stub, log, lock)
    finally:
        stub.close()

    assert exit_code == proxy_main.EXIT_OK
    assert b"fs/write_text_file" in host_output.buffer
    raw = status.read_text(encoding="utf-8")
    document = json.loads(raw)
    assert document["write_intents_count"] == 1 and document["write_intents_failed_count"] == 1
    assert CANARY not in raw
    assert any("status 404" in message for message in diagnostics)
    assert any("write intents: writes=1 unannounced=1" in message for message in diagnostics)
    assert not any(CANARY in message for message in diagnostics), diagnostics
