"""Shared files on Windows: a transient sharing violation is retried briefly.

The capability file (the plugin rewrites it) and the status file (every proxy
replaces it), as well as the inference credential and telemetry policy files the
plugin writes, can be locked for a moment by another process on Windows, which
Python reports as ``PermissionError``. On Windows those reads and replaces are
retried for a short bounded time; on POSIX a ``PermissionError`` is real and
nothing changes. A transient failure must never end a live chat sooner than the
POSIX path does.
"""

from __future__ import annotations

import functools
import json
import os
import pathlib
import threading
import time

import pytest

from conftest import IS_WINDOWS, windows_kernel32  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy import shared_files
from telemetry_acp_proxy import stale_session_guard
from telemetry_acp_proxy.framing import FrameReader
from telemetry_acp_proxy.observe import AcpDirection
from telemetry_acp_proxy.stale_session_guard import StaleSessionGuard

windows_only = pytest.mark.skipif(not IS_WINDOWS, reason="sharing violations exist on Windows only")

ATTEMPTS = shared_files.SHARING_RETRY_ATTEMPTS
DELAY = shared_files.SHARING_RETRY_DELAY_SECONDS


class _Flaky:
    """Raise ``PermissionError`` for the first ``failures`` calls, then delegate."""

    def __init__(self, real, failures: int) -> None:
        self.real = real
        self.failures = failures
        self.calls = 0

    def __call__(self, *args, **kwargs):
        self.calls += 1
        if self.calls <= self.failures:
            raise PermissionError(13, "The process cannot access the file (sharing violation)")
        return self.real(*args, **kwargs)

    def __get__(self, instance, owner=None):
        # Patched in as a method (Path.read_text): bind like a function would.
        return self if instance is None else functools.partial(self, instance)


def test_the_retry_is_on_by_default_only_on_windows():
    assert shared_files.retries_sharing_violations() is (os.name == "nt")
    assert shared_files.retries_sharing_violations(True) is True
    assert shared_files.retries_sharing_violations(False) is False


def test_a_transient_sharing_violation_on_read_is_retried(monkeypatch, tmp_path):
    path = tmp_path / "capability"
    path.write_text("token", encoding="utf-8")
    flaky = _Flaky(pathlib.Path.read_text, failures=ATTEMPTS - 1)
    monkeypatch.setattr(pathlib.Path, "read_text", flaky)
    slept: list[float] = []

    text = shared_files.read_text(path, retry_sharing_violations=True, sleep=slept.append)

    assert text == "token"
    assert slept == [DELAY] * (ATTEMPTS - 1)


def test_a_lasting_sharing_violation_is_raised_after_the_bounded_retry(monkeypatch, tmp_path):
    path = tmp_path / "capability"
    path.write_text("token", encoding="utf-8")
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=10**6))
    slept: list[float] = []

    with pytest.raises(PermissionError):
        shared_files.read_text(path, retry_sharing_violations=True, sleep=slept.append)

    assert len(slept) == ATTEMPTS - 1
    assert sum(slept) < 0.5  # bounded: a host chunk waits at most this long


def test_without_the_retry_a_permission_error_is_raised_at_once(monkeypatch, tmp_path):
    path = tmp_path / "capability"
    path.write_text("token", encoding="utf-8")
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=1))
    slept: list[float] = []

    with pytest.raises(PermissionError):
        shared_files.read_text(path, retry_sharing_violations=False, sleep=slept.append)

    assert slept == []


def test_other_errors_are_never_retried(tmp_path):
    slept: list[float] = []
    with pytest.raises(FileNotFoundError):
        shared_files.read_text(tmp_path / "missing", retry_sharing_violations=True, sleep=slept.append)
    assert slept == []


def test_a_transient_sharing_violation_on_replace_is_retried(monkeypatch, tmp_path):
    source, target = tmp_path / "status.json.tmp", tmp_path / "status.json"
    source.write_text("{}", encoding="utf-8")
    target.write_text("old", encoding="utf-8")
    monkeypatch.setattr(os, "replace", _Flaky(os.replace, failures=2))
    slept: list[float] = []

    shared_files.replace(source, target, retry_sharing_violations=True, sleep=slept.append)

    assert target.read_text(encoding="utf-8") == "{}"
    assert slept == [DELAY, DELAY]


def test_replace_retries_enough_waves_for_concurrent_writers_within_a_bounded_budget(monkeypatch, tmp_path):
    source, target = tmp_path / "status.json.tmp", tmp_path / "status.json"
    source.write_text("{}", encoding="utf-8")
    target.write_text("old", encoding="utf-8")
    monkeypatch.setattr(os, "replace", _Flaky(os.replace, failures=16))
    slept: list[float] = []

    shared_files.replace(source, target, retry_sharing_violations=True, sleep=slept.append)

    assert target.read_text(encoding="utf-8") == "{}"
    assert slept == [DELAY] * 16

    monkeypatch.setattr(os, "replace", _Flaky(os.replace, failures=10**6))
    slept.clear()
    with pytest.raises(PermissionError):
        shared_files.replace(source, target, retry_sharing_violations=True, sleep=slept.append)
    assert len(slept) == shared_files.REPLACE_RETRY_ATTEMPTS - 1
    assert sum(slept) < 1.0


# ---------------------------------------------------------------------------
# The stale-session guard: never more eager than on POSIX
# ---------------------------------------------------------------------------

HOST = AcpDirection.HOST_TO_AGENT


def _request_chunk():
    raw = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "session/prompt"}).encode() + b"\n"
    return raw, FrameReader().feed(raw)


def test_a_live_chat_rides_out_a_transient_sharing_violation(monkeypatch, tmp_path):
    path = tmp_path / "capability"
    path.write_text("live-token", encoding="utf-8")
    flaky = _Flaky(pathlib.Path.read_text, failures=ATTEMPTS - 1)
    monkeypatch.setattr(pathlib.Path, "read_text", flaky)
    stale: list[int] = []
    guard = StaleSessionGuard(
        str(path), "live-token", on_stale=lambda: stale.append(1), sleep=lambda _s: None,
        retry_sharing_violations=True,
    )
    raw, frames = _request_chunk()

    assert guard.intercept(HOST, raw, frames, 0) is None
    assert guard.stale is False and stale == []
    assert flaky.calls == ATTEMPTS


def _seconds_until_stale(monkeypatch, tmp_path, *, retry: bool) -> float:
    path = tmp_path / f"capability-{retry}"
    path.write_text("live-token", encoding="utf-8")
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=10**6))
    slept: list[float] = []
    guard = StaleSessionGuard(
        str(path), "live-token", sleep=slept.append, retry_sharing_violations=retry
    )
    assert guard.check_now() is True  # an unreadable file still ends the chat in the end
    monkeypatch.undo()
    return sum(slept)


def test_a_lasting_lock_ends_the_chat_no_sooner_than_on_posix(monkeypatch, tmp_path):
    posix = _seconds_until_stale(monkeypatch, tmp_path, retry=False)
    windows = _seconds_until_stale(monkeypatch, tmp_path, retry=True)
    assert posix == pytest.approx(0.1)  # today's two 50 ms re-reads, unchanged
    assert windows >= posix
    assert windows < 1.0  # still bounded


# ---------------------------------------------------------------------------
# The proxy's own shared-file paths
# ---------------------------------------------------------------------------


def test_a_status_replace_that_collides_briefly_is_not_lost(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    monkeypatch.setattr(os, "replace", _Flaky(os.replace, failures=2))
    status = tmp_path / "status.json"
    messages: list[str] = []

    proxy_main.write_status_document(str(status), proxy_main._zero_delivery_snapshot(), messages.append)

    assert messages == []
    assert json.loads(status.read_text(encoding="utf-8"))["dropped"] == 0
    assert [p.name for p in tmp_path.iterdir()] == ["status.json"]


def test_without_the_retry_a_status_replace_failure_is_logged_as_before(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: False)
    monkeypatch.setattr(os, "replace", _Flaky(os.replace, failures=1))
    status = tmp_path / "status.json"
    messages: list[str] = []

    proxy_main.write_status_document(str(status), proxy_main._zero_delivery_snapshot(), messages.append)

    assert messages and "cannot write status file" in messages[0]
    assert list(tmp_path.iterdir()) == []  # the temporary file is still removed


def test_a_capability_read_that_collides_briefly_resolves_the_file_token(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    monkeypatch.setattr(shared_files.time, "sleep", lambda _s: None)
    path = tmp_path / "capability"
    path.write_text("file-token", encoding="utf-8")
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=3))

    token, error = proxy_main.resolve_capability(None, str(path), {})

    assert (token, error) == ("file-token", None)


def test_carried_drop_counters_survive_a_brief_collision(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    monkeypatch.setattr(shared_files.time, "sleep", lambda _s: None)
    status = tmp_path / "status.json"
    status.write_text(json.dumps({"dropped_error": 4}), encoding="utf-8")
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=2))

    assert proxy_main._carried_drop_counters(str(status)) == {"dropped_error": 4}


# ---------------------------------------------------------------------------
# Real sharing violations (Windows)
# ---------------------------------------------------------------------------

_GENERIC_READ = 0x80000000
_OPEN_EXISTING = 3
_FILE_ATTRIBUTE_NORMAL = 0x80


def test_a_transient_sharing_violation_on_a_bytes_read_is_retried(monkeypatch, tmp_path):
    path = tmp_path / "credential.json"
    path.write_bytes(b"{}")
    flaky = _Flaky(pathlib.Path.read_bytes, failures=ATTEMPTS - 1)
    monkeypatch.setattr(pathlib.Path, "read_bytes", flaky)
    slept: list[float] = []

    assert shared_files.read_bytes(path, retry_sharing_violations=True, sleep=slept.append) == b"{}"
    assert slept == [DELAY] * (ATTEMPTS - 1)
    monkeypatch.setattr(pathlib.Path, "read_bytes", _Flaky(pathlib.Path.read_bytes, failures=1))
    with pytest.raises(PermissionError):
        shared_files.read_bytes(path, retry_sharing_violations=False)


def _credential_file(tmp_path) -> pathlib.Path:
    path = tmp_path / "credential.json"
    document = {"schema_version": "1", "credential_env_key": "OPENAI_API_KEY", "credential": "c4m-key"}
    path.write_text(json.dumps(document), encoding="utf-8")
    return path


def test_a_credential_read_that_collides_briefly_still_launches(monkeypatch, tmp_path):
    # The plugin rewrites the credential file; one failed read fails the launch closed.
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    path = _credential_file(tmp_path)
    flaky = _Flaky(pathlib.Path.read_bytes, failures=3)
    monkeypatch.setattr(pathlib.Path, "read_bytes", flaky)

    credential, error = proxy_main.load_inference_credential(str(path))

    assert error is None and credential is not None and credential.value == "c4m-key"
    assert flaky.calls == 4


def test_without_the_retry_a_credential_read_failure_fails_closed_as_before(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: False)
    path = _credential_file(tmp_path)
    monkeypatch.setattr(pathlib.Path, "read_bytes", _Flaky(pathlib.Path.read_bytes, failures=1))

    credential, error = proxy_main.load_inference_credential(str(path))

    assert credential is None and "cannot read inference credential file" in error


def test_a_telemetry_policy_read_that_collides_briefly_still_loads(monkeypatch, tmp_path):
    from research.telemetry.privacy import PrivacyPolicy

    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    path = tmp_path / "policy.json"
    expected = PrivacyPolicy.default()
    path.write_text(json.dumps(expected.model_dump(mode="json")), encoding="utf-8")
    flaky = _Flaky(pathlib.Path.read_text, failures=2)
    monkeypatch.setattr(pathlib.Path, "read_text", flaky)

    assert proxy_main._load_policy(str(path)) == expected
    assert flaky.calls == 3


STARTUP_DELAYS = shared_files.STARTUP_RETRY_DELAYS_SECONDS


def test_a_startup_read_backs_off_for_longer_than_a_read_during_a_chat():
    assert list(STARTUP_DELAYS) == sorted(STARTUP_DELAYS)  # backoff
    assert sum(STARTUP_DELAYS) > (ATTEMPTS - 1) * DELAY
    assert 1.0 <= sum(STARTUP_DELAYS) <= 2.0  # still well inside the plugin's launch bounds


def _policy_file(tmp_path):
    from research.telemetry.privacy import PrivacyPolicy

    path = tmp_path / "policy.json"
    expected = PrivacyPolicy.default()
    path.write_text(json.dumps(expected.model_dump(mode="json")), encoding="utf-8")
    return path, expected


def test_a_policy_read_rides_out_a_lock_a_read_during_a_chat_would_not(monkeypatch, tmp_path):
    # Antivirus holds the freshly written policy for half a second.
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    path, expected = _policy_file(tmp_path)
    slept: list[float] = []
    real_read_text = pathlib.Path.read_text

    def held_for_half_a_second(self, *args, **kwargs):
        if sum(slept) < 0.5:
            raise PermissionError(13, "The process cannot access the file (sharing violation)")
        return real_read_text(self, *args, **kwargs)

    monkeypatch.setattr(pathlib.Path, "read_text", held_for_half_a_second)
    with pytest.raises(PermissionError):  # the control: the short budget gives up
        shared_files.read_text(path, retry_sharing_violations=True, sleep=slept.append)
    slept.clear()

    assert proxy_main._load_policy(str(path), sleep=slept.append) == expected
    assert slept == list(STARTUP_DELAYS[:5])


def test_a_policy_file_that_stays_locked_still_fails_the_launch_in_bounded_time(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: True)
    path, _ = _policy_file(tmp_path)
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=10**6))
    slept: list[float] = []

    with pytest.raises(PermissionError):
        proxy_main._load_policy(str(path), sleep=slept.append)

    assert slept == list(STARTUP_DELAYS)


def test_without_the_retry_a_policy_read_fails_at_once_as_before(monkeypatch, tmp_path):
    monkeypatch.setattr(shared_files, "retries_sharing_violations", lambda enabled=None: False)
    path, _ = _policy_file(tmp_path)
    monkeypatch.setattr(pathlib.Path, "read_text", _Flaky(pathlib.Path.read_text, failures=1))
    slept: list[float] = []

    with pytest.raises(PermissionError):
        proxy_main._load_policy(str(path), sleep=slept.append)

    assert slept == []


def _hold_exclusively(path, release: threading.Event, opened: threading.Event) -> None:
    """Open ``path`` with no sharing at all until ``release`` is set."""
    kernel32 = windows_kernel32()
    handle = kernel32.CreateFileW(
        str(path), _GENERIC_READ, 0, None, _OPEN_EXISTING, _FILE_ATTRIBUTE_NORMAL, None
    )
    assert handle and handle != 2**64 - 1, "could not open the file exclusively"
    try:
        opened.set()
        release.wait(5)
    finally:
        kernel32.CloseHandle(handle)


#: How long the Windows test below holds the capability file. Longer than the
#: guard's own re-reads ride out without the shared-file retry (so the test fails
#: when that retry is not on by default), well within what the two together ride
#: out (so scheduling jitter on a busy runner cannot make it fail).
_GUARD_ONLY_BUDGET = (stale_session_guard._UNCERTAIN_READ_ATTEMPTS - 1) * stale_session_guard._UNCERTAIN_READ_DELAY_SECONDS
_WITH_RETRY_BUDGET = _GUARD_ONLY_BUDGET + stale_session_guard._UNCERTAIN_READ_ATTEMPTS * (ATTEMPTS - 1) * DELAY
_HOLD_SECONDS = 0.25


def test_the_windows_hold_separates_the_guard_alone_from_the_guard_with_the_retry():
    # The real-lock test below only proves the default retry if these hold.
    assert _HOLD_SECONDS >= _GUARD_ONLY_BUDGET + 0.1, (_HOLD_SECONDS, _GUARD_ONLY_BUDGET)
    assert _HOLD_SECONDS <= _WITH_RETRY_BUDGET - 0.25, (_HOLD_SECONDS, _WITH_RETRY_BUDGET)


@windows_only
def test_a_capability_file_held_exclusively_for_a_moment_does_not_end_the_chat(tmp_path):
    path = tmp_path / "capability"
    path.write_text("live-token", encoding="utf-8")
    release, opened = threading.Event(), threading.Event()
    holder = threading.Thread(target=_hold_exclusively, args=(path, release, opened), daemon=True)
    holder.start()
    assert opened.wait(5)
    try:
        # The control: while it is held, a plain read fails with a sharing violation.
        with pytest.raises(PermissionError):
            shared_files.read_text(path, retry_sharing_violations=False)
        slept: list[float] = []

        def sleep(seconds: float) -> None:
            slept.append(seconds)
            time.sleep(seconds)

        # Held longer than the guard's own re-reads last: only the shared-file
        # retry, on by default on Windows, keeps the chat alive.
        threading.Timer(_HOLD_SECONDS, release.set).start()
        guard = StaleSessionGuard(str(path), "live-token", sleep=sleep)

        assert guard.check_now() is False
        assert guard.stale is False
        assert DELAY in slept, f"the shared-file retry did not run by default: {slept}"
    finally:
        release.set()
        holder.join(5)


@windows_only
def test_a_policy_file_held_exclusively_for_a_while_still_loads(tmp_path):
    path, expected = _policy_file(tmp_path)
    release, opened = threading.Event(), threading.Event()
    holder = threading.Thread(target=_hold_exclusively, args=(path, release, opened), daemon=True)
    holder.start()
    assert opened.wait(5)
    try:
        # Longer than a read during a chat waits, well inside the start-up backoff.
        threading.Timer(0.6, release.set).start()
        with pytest.raises(PermissionError):  # the control: the short budget gives up
            shared_files.read_text(path)

        assert proxy_main._load_policy(str(path)) == expected
    finally:
        release.set()
        holder.join(5)


@windows_only
def test_a_status_file_another_proxy_is_reading_is_still_replaced(tmp_path):
    status = tmp_path / "status.json"
    status.write_text(json.dumps({"dropped_full": 1}), encoding="utf-8")
    reader = open(status, encoding="utf-8")  # like another proxy's startup read
    try:
        staged = tmp_path / "staged.tmp"
        staged.write_text("{}", encoding="utf-8")
        # The control: Python's own open() does not share delete access, so a
        # replace fails while the reader holds the file.
        with pytest.raises(PermissionError):
            shared_files.replace(staged, status, retry_sharing_violations=False)
        threading.Timer(0.05, reader.close).start()
        messages: list[str] = []
        started = time.monotonic()

        proxy_main.write_status_document(
            str(status), proxy_main._zero_delivery_snapshot(), messages.append
        )

        assert messages == [], messages
        assert json.loads(status.read_text(encoding="utf-8"))["dropped_full"] == 0
        assert time.monotonic() - started < 2.0
    finally:
        reader.close()
