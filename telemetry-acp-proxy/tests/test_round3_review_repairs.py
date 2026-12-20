"""Repairs from the two reviews of round 3 (issue 23, `evidence/review-round3-plugin.md`,
`evidence/gemini-round3-plugin-review.md`), proxy side.

* 3 (Gemini M3, Opus L1): two paths to one lock file in one process take turns (the in-process
  guard is keyed by the real path); otherwise the second descriptor's close drops the first
  holder's POSIX record lock;
* 6 (Opus L2): the queue-drained status write is not throttled, and the host closing the chat or
  a termination signal writes the status at once (IntelliJ follows both with SIGKILL);
* 9 (Gemini L4): a failing ``os.close`` of the lock descriptor never leaves the in-process guard
  taken.
"""

from __future__ import annotations

import io
import os
import signal
import subprocess
import sys
import threading
import time
from pathlib import Path

import pytest

from conftest import COMPONENT_DIR, python_digest  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.framing import encode_message
from telemetry_acp_proxy.observe import AcpDirection
from telemetry_acp_proxy.spool_client import SpoolSendResult

from test_spill import CAPABILITY  # type: ignore[import-not-found]

SILENT_AGENT = [sys.executable, "-c", "import sys\nfor _ in sys.stdin.buffer: pass"]

_HOLDER = r"""
import sys
sys.path.insert(0, sys.argv[2])
from telemetry_acp_proxy import main as m

with m._exclusive_file(sys.argv[1], float(sys.argv[3])) as held:
    print("held" if held else "busy", flush=True)
    sys.stdin.read()
"""


def _holder(lock: Path, wait: float) -> subprocess.Popen:
    return subprocess.Popen(
        [sys.executable, "-c", _HOLDER, str(lock), str(COMPONENT_DIR), str(wait)],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        text=True,
    )


def _initialize(request_id: int) -> bytes:
    return encode_message({"jsonrpc": "2.0", "id": request_id, "method": "initialize", "params": {}})


# --------------------------------------------------------------------------
# 3. Two paths to one lock file in one process
# --------------------------------------------------------------------------


@pytest.mark.skipif(os.name != "posix", reason="a directory symlink needs no privilege on POSIX only")
def test_two_paths_to_one_lock_file_take_turns_and_never_drop_the_holders_lock(tmp_path):
    real = tmp_path / "real"
    real.mkdir()
    alias = tmp_path / "alias"
    alias.symlink_to(real, target_is_directory=True)
    lock = real / "status.json.lock"
    inside = threading.Event()
    release = threading.Event()
    first: list[bool] = []

    def hold() -> None:
        with proxy_main._exclusive_file(str(lock), 2.0) as held:
            first.append(held)
            inside.set()
            release.wait(30)

    holder = threading.Thread(target=hold)
    holder.start()
    try:
        assert inside.wait(10) and first == [True]
        with proxy_main._exclusive_file(str(alias / "status.json.lock"), 0.3) as held:
            assert not held, "a second path to the same file held the lock at the same time"
        # The first holder still holds it: another process cannot take it.
        other = _holder(lock, 0.2)
        try:
            assert other.stdout.readline().strip() == "busy", "the second path's close dropped the holder's lock"
        finally:
            other.stdin.close()
            other.wait(10)
    finally:
        release.set()
        holder.join(10)


# --------------------------------------------------------------------------
# 9. A failing close never leaves the in-process guard taken
# --------------------------------------------------------------------------


def test_a_failing_close_of_the_lock_descriptor_never_keeps_the_guard(monkeypatch, tmp_path):
    lock = tmp_path / "status.json.lock"
    real_close = os.close
    failures: list[int] = []

    def failing_close(descriptor):
        if not failures:
            failures.append(descriptor)
            real_close(descriptor)
            raise OSError(5, "Input/output error")
        return real_close(descriptor)

    monkeypatch.setattr(proxy_main.os, "close", failing_close)
    with pytest.raises(OSError):
        with proxy_main._exclusive_file(str(lock), 1.0) as held:
            assert held
    assert failures, "the close was not reached"
    monkeypatch.setattr(proxy_main.os, "close", real_close)

    started = time.monotonic()
    with proxy_main._exclusive_file(str(lock), 1.0) as held:
        assert held, "the in-process guard stayed taken after a failing close"
    assert time.monotonic() - started < 0.5


# --------------------------------------------------------------------------
# 6. Status writes at the end of a chat
# --------------------------------------------------------------------------


def _record_writes(monkeypatch) -> list[tuple]:
    writes: list[tuple] = []
    real = proxy_main.StatusReporter.write

    def write(self, document, *, publish_sum, closing=False):
        writes.append(("write", threading.current_thread().name, publish_sum, closing, document.get("pending")))
        return real(self, document, publish_sum=publish_sum, closing=closing)

    monkeypatch.setattr(proxy_main.StatusReporter, "write", write)
    return writes


class _AcceptingSpool:
    def __init__(self, endpoint, capability, **kwargs):
        pass

    def send(self, events, **_options):
        return SpoolSendResult(sent=len(events), dropped=0)


def _run(status: Path, host, **options) -> int:
    return proxy_main.run_proxy(
        agent_cmd=SILENT_AGENT,
        agent_digest=python_digest(),
        spool_endpoint="file:///tmp/round3-spool.jsonl",
        capability=CAPABILITY,
        status_file=str(status),
        host_read=host,
        host_write=io.BytesIO(),
        diagnostics=lambda _message: None,
        **options,
    )


def test_a_drained_queue_is_written_at_once(monkeypatch, tmp_path):
    """Opus L2(a): a chat killed right after its queue drained left `pending: 1` on disk,
    which the IDE folds as a loss."""
    status = tmp_path / "status.json"
    monkeypatch.setattr(proxy_main, "LocalSpoolClient", _AcceptingSpool)
    writes = _record_writes(monkeypatch)
    drained = threading.Event()

    class Host:
        def __init__(self) -> None:
            self.sent = False

        def read1(self, _size: int = -1) -> bytes:
            if not self.sent:
                self.sent = True
                time.sleep(0.4)
                return _initialize(1)
            assert drained.wait(10)
            return b""

        read = read1

    def watch() -> None:
        deadline = time.monotonic() + 10
        while time.monotonic() < deadline:
            if any(w[1] == "telemetry-delivery" and w[4] == 0 for w in list(writes)):
                break
            if any(w[1] == "proxy-status-write" for w in list(writes)):
                break
            time.sleep(0.005)
        drained.set()

    watcher = threading.Thread(target=watch)
    watcher.start()
    assert _run(status, Host()) == proxy_main.EXIT_OK
    watcher.join(10)
    frame_writes = [w for w in writes if not w[2] and not w[3]]
    assert any(w[1] == "telemetry-delivery" and w[4] == 0 for w in frame_writes), (
        f"the drained queue was not written by the delivery worker at once: {frame_writes}"
    )


def test_the_host_closing_the_chat_writes_the_status_at_once(monkeypatch, tmp_path):
    """Opus L2: IntelliJ kills the proxy tens of milliseconds after it closes the chat."""
    status = tmp_path / "status.json"
    monkeypatch.setattr(proxy_main, "LocalSpoolClient", _AcceptingSpool)
    writes = _record_writes(monkeypatch)

    class Host:
        def __init__(self) -> None:
            self.sent = False

        def read1(self, _size: int = -1) -> bytes:
            if not self.sent:
                self.sent = True
                time.sleep(0.4)
                return _initialize(1)
            time.sleep(0.05)  # within the throttle window of the frame's write
            writes.append(("host-closed",))
            return b""

        read = read1

    result: list[int] = []
    chat = threading.Thread(target=lambda: result.append(_run(status, Host())), name="chat-main")
    chat.start()
    chat.join(30)
    assert result == [proxy_main.EXIT_OK]
    after = writes[writes.index(("host-closed",)) + 1 :]
    before_closing = []
    for entry in after:
        if entry[3]:
            break
        before_closing.append(entry)
    assert any(entry[1] == "chat-main" and not entry[2] for entry in before_closing), (
        f"no status write when the host closed the chat (before the shutdown write): {after}"
    )


def test_a_termination_signal_writes_the_status_before_anything_else(monkeypatch, tmp_path):
    """Opus L2: IntelliJ follows SIGTERM with SIGKILL within milliseconds."""
    status = tmp_path / "status.json"
    monkeypatch.setattr(proxy_main, "LocalSpoolClient", _AcceptingSpool)
    writes = _record_writes(monkeypatch)

    class SignalledForwarder:
        def __init__(self, *, observer, **_kwargs):
            self.observer = observer

        def run(self, *_args, **_kwargs):
            self.observer.observe(AcpDirection.HOST_TO_AGENT, _initialize(1))
            time.sleep(0.05)  # within the throttle window of the frame's write
            writes.append(("signal",))
            raise proxy_main.ProxyTerminated(signal.SIGTERM)

    monkeypatch.setattr(proxy_main, "AcpForwarder", SignalledForwarder)

    assert _run(status, io.BytesIO()) == proxy_main.EXIT_OK
    after = writes[writes.index(("signal",)) + 1 :]
    assert after, writes
    first = after[0]
    assert first[0] == "write" and not first[2] and not first[3] and first[1] != "proxy-status-write", (
        f"the first write after the signal was not an immediate status write: {after}"
    )
