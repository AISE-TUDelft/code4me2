"""Repairs from the fresh review of round 4 (issue 24, `evidence/review-round4-plugin.md`), proxy side.

* 1 (M1): a termination signal that lands while the proxy writes its status when the host closed the
  chat is neither swallowed nor turned into another end reason; no broad ``except Exception`` can
  swallow a termination (``ProxyTerminated`` is a ``BaseException``);
* 6 (L1): only "locking is not supported here" errors make the publish lock unsupported; a
  transient error (too many open files, a stale handle) is busy.
"""

from __future__ import annotations

import errno
import json
import os
import signal
import subprocess
import sys

import pytest

from conftest import COMPONENT_DIR  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main

TESTS_DIR = os.path.dirname(os.path.abspath(__file__))

_SIGNAL_DURING_THE_URGENT_WRITE = r"""
import io, json, os, signal, sys, threading, time
from pathlib import Path

sys.path.insert(0, sys.argv[1])
sys.path.insert(0, sys.argv[2])
from conftest import python_digest
from test_spill import CAPABILITY
from telemetry_acp_proxy import main as m
from telemetry_acp_proxy import shared_files
from telemetry_acp_proxy.framing import encode_message
from telemetry_acp_proxy.spool_client import SpoolSendResult

signum = getattr(signal, sys.argv[3])
status = Path(sys.argv[4]) / "status.json"
diagnostics = []
reasons = []
host_closed = threading.Event()
signalled = threading.Event()


class RecordingSpool:
    def __init__(self, *args, **kwargs):
        pass

    def send(self, events, **_options):
        for event in events:
            if "end_reason" in event.payload:
                reasons.append(event.payload["end_reason"])
        return SpoolSendResult(sent=len(events), dropped=0)


m.LocalSpoolClient = RecordingSpool
real_replace = shared_files.replace


def replace(source, target):
    # The signal lands while the main thread is inside the status write the host's close
    # triggers (a slow disk, a Windows sharing-violation retry).
    if host_closed.is_set() and threading.current_thread() is threading.main_thread() and not signalled.is_set():
        signalled.set()
        os.kill(os.getpid(), signum)
        time.sleep(0.2)
    return real_replace(source, target)


shared_files.replace = replace


class Host:
    sent = False

    def read1(self, _size=-1):
        if not self.sent:
            self.sent = True
            return encode_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}})
        time.sleep(0.3)
        host_closed.set()
        return b""

    read = read1


previous = m._install_termination_handlers()
try:
    code = m.run_proxy(
        agent_cmd=[sys.executable, "-c", "import sys\nfor _ in sys.stdin.buffer: pass"],
        agent_digest=python_digest(),
        spool_endpoint="file:///tmp/round4-spool.jsonl",
        capability=CAPABILITY,
        status_file=str(status),
        host_read=Host(),
        host_write=io.BytesIO(),
        diagnostics=diagnostics.append,
    )
except BaseException as error:
    code = "raised " + type(error).__name__
finally:
    m._restore_signal_handlers(previous)
print(json.dumps({"code": code, "signalled": signalled.is_set(), "diagnostics": diagnostics, "reasons": reasons}))
"""


@pytest.mark.skipif(os.name != "posix", reason="a signal delivered to a Python handler mid-write is POSIX-only")
@pytest.mark.parametrize("name", ["SIGTERM", "SIGINT"])
def test_a_signal_during_the_status_write_at_host_close_is_honoured_and_the_end_reason_stays(tmp_path, name):
    """M1: the signal was swallowed by the status write's ``except Exception`` (the
    termination was lost), or flipped the end reason to ``signal_terminated``."""
    result = subprocess.run(
        [sys.executable, "-c", _SIGNAL_DURING_THE_URGENT_WRITE, str(COMPONENT_DIR), TESTS_DIR, name, str(tmp_path)],
        capture_output=True,
        text=True,
        timeout=60,
        env=dict(os.environ),
    )
    assert result.returncode == 0, result.stderr[-2000:]
    outcome = json.loads(result.stdout.strip().splitlines()[-1])
    assert outcome["signalled"], outcome
    assert not any("cannot write status file" in line for line in outcome["diagnostics"]), outcome["diagnostics"]
    assert any("received a termination signal" in line for line in outcome["diagnostics"]), (
        f"the termination was lost: {outcome['diagnostics']}"
    )
    assert outcome["code"] == proxy_main.EXIT_OK, outcome
    assert outcome["reasons"] == ["host_closed"], outcome
    documents = list((tmp_path / "status.json.d").glob("*.json"))
    assert all(json.loads(path.read_text(encoding="utf-8"))["pending"] == 0 for path in documents), documents


def test_no_broad_exception_handler_can_swallow_a_termination():
    assert not issubclass(proxy_main.ProxyTerminated, Exception)
    assert issubclass(proxy_main.ProxyTerminated, BaseException)
    try:
        try:
            raise proxy_main.ProxyTerminated(signal.SIGTERM)
        except Exception:  # noqa: BLE001 - the pattern every best-effort write uses
            pytest.fail("an except Exception caught the termination")
    except proxy_main.ProxyTerminated:
        pass


# --------------------------------------------------------------------------
# 6. Only "not supported" errors make the lock unsupported
# --------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("error", "expected"),
    [
        (errno.ENOLCK, None),
        (errno.EOPNOTSUPP, None),
        (errno.EMFILE, False),
        (errno.ESTALE, False),
        (errno.EIO, False),
        (errno.EACCES, False),
        (errno.EAGAIN, False),
    ],
)
def test_only_errors_that_mean_no_locking_here_make_the_lock_unsupported(monkeypatch, tmp_path, error, expected):
    if os.name == "nt":
        import msvcrt

        def failing(*_args):
            raise OSError(error, os.strerror(error))

        monkeypatch.setattr(msvcrt, "locking", failing)
    else:
        import fcntl

        def failing(*_args):
            raise OSError(error, os.strerror(error))

        monkeypatch.setattr(fcntl, "lockf", failing)
    descriptor = os.open(str(tmp_path / "status.json.lock"), os.O_RDWR | os.O_CREAT, 0o600)
    try:
        assert proxy_main._try_os_lock(descriptor) is expected
    finally:
        os.close(descriptor)
