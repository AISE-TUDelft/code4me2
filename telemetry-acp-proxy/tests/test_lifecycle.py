"""Artifact verification, capability one-time use, and process lifecycle."""

from __future__ import annotations

import io
import json
import os
import sys

import pytest

from conftest import (  # type: ignore[import-not-found]
    IS_WINDOWS,
    ProcessWatch,
    fixture_path,
    read_line,
    sha256_digest,
)

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.lifecycle import (
    DEFAULT_ENV_ALLOWLIST,
    WINDOWS_ENV_ADDITIONS,
    WINDOWS_ENV_ALLOWLIST,
    ArtifactVerificationError,
    ProxyProcess,
    ProxyState,
    UnsafeAgentPathError,
    build_environment,
    default_env_allowlist,
    verify_artifact,
)
from telemetry_acp_proxy.spool_client import (
    CapabilityAlreadyConsumed,
    LocalSpoolClient,
    OneTimeCapability,
)


def test_one_time_capability_consumed_once_and_reuse_rejected():
    capability = OneTimeCapability("local-cap-123")
    assert capability.consumed is False
    assert capability.consume() == "local-cap-123"
    assert capability.consumed is True
    with pytest.raises(CapabilityAlreadyConsumed):
        capability.consume()


def test_artifact_digest_mismatch_refuses_launch_and_is_typed():
    agent = fixture_path("echo_agent.py")
    with pytest.raises(ArtifactVerificationError):
        verify_artifact(agent, "sha256:" + "0" * 64)

    diagnostics: list[str] = []
    exit_code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, str(agent)],
        agent_digest="sha256:" + "0" * 64,
        host_read=io.BytesIO(b""),
        host_write=io.BytesIO(),
        diagnostics=diagnostics.append,
    )
    assert exit_code == proxy_main.EXIT_ARTIFACT
    assert any("refusing to launch" in message for message in diagnostics)


def test_artifact_verification_rejects_unsafe_paths():
    with pytest.raises(UnsafeAgentPathError):
        verify_artifact("../agents/codex", sha256_digest(fixture_path("echo_agent.py")))


def test_artifact_verification_accepts_matching_digest():
    agent = fixture_path("echo_agent.py")
    resolved = verify_artifact(agent, sha256_digest(agent))
    assert resolved == agent.resolve()


def test_build_environment_allowlists_and_overrides():
    source = {"PATH": "/bin", "HOME": "/home/x", "SECRET_TOKEN": "nope"}
    environment = build_environment(["PATH", "HOME"], source=source, overrides={"LANG": "C"})
    assert environment == {"PATH": "/bin", "HOME": "/home/x", "LANG": "C"}
    assert "SECRET_TOKEN" not in environment



def test_provider_environment_requires_the_participant_opt_in_and_the_launch_permission():
    source = {"PATH": "/bin", "OPENAI_API_KEY": "local-key", "SECRET_TOKEN": "hidden"}
    assert "OPENAI_API_KEY" not in build_environment(source=source, provider_env=True)
    source["CODE4ME_AGENT_PROVIDER_ENV"] = "OPENAI_API_KEY,SECRET_TOKEN"
    environment = build_environment(source=source, provider_env=True)
    assert environment["OPENAI_API_KEY"] == "local-key"
    assert "SECRET_TOKEN" not in environment
    assert "CODE4ME_AGENT_PROVIDER_ENV" not in environment
    # A launch without the permission (a study-funded agent) ignores the opt-in.
    assert "OPENAI_API_KEY" not in build_environment(source=source)
    # Release overrides still win over an inherited provider setting.
    assert build_environment(source=source, provider_env=True, overrides={"OPENAI_API_KEY": "x"})["OPENAI_API_KEY"] == "x"

def test_proxy_process_terminates_child_process_group():
    process = ProxyProcess([sys.executable, "-c", "import time; time.sleep(30)"])
    process.start()
    assert process.state == ProxyState.RUNNING
    pid = process.pid
    assert pid is not None
    with ProcessWatch(pid) as child:
        assert child.alive()

        process.terminate(timeout=5)

        assert process.state == ProxyState.STOPPED
        assert process.returncode is not None
        assert not child.alive()


def test_terminate_ends_the_agent_and_every_process_it_started():
    # POSIX: the agent leads its own process group; Windows: it runs in the
    # proxy's kill-on-close Job Object. Either way its own child goes too. The
    # agent never reads stdin, so on Windows it ignores the polite stop and the
    # job is terminated after the grace period.
    process = ProxyProcess([sys.executable, str(fixture_path("tree_agent.py"))])
    process.start()
    try:
        assert process.in_job is IS_WINDOWS
        tree = json.loads(read_line(process.stdout))["params"]
        with ProcessWatch(tree["agent"]) as agent, ProcessWatch(tree["grandchild"]) as grandchild:
            assert agent.alive() and grandchild.alive()

            process.terminate(timeout=2)

            assert process.state == ProxyState.STOPPED
            assert process.returncode is not None
            assert agent.wait_gone(10), "the agent outlived terminate()"
            assert grandchild.wait_gone(10), "the agent's child outlived terminate()"
        assert process.in_job is False
    finally:
        if process.returncode is None:
            process.terminate(timeout=1)
        for stream in (process.stdin, process.stdout):
            try:
                stream.close()
            except (OSError, ValueError):
                pass


def test_posix_allowlist_is_unchanged_and_ignores_windows_names():
    assert DEFAULT_ENV_ALLOWLIST == (
        "PATH", "HOME", "LANG", "LC_ALL", "TMPDIR", "TEMP", "TMP", "SYSTEMROOT", "COMSPEC",
        "PATHEXT", "USERPROFILE", "CODE4ME_BRIDGE_DIR", "CODE4ME_RESEARCH_ENROLLMENT_ID",
        "CODE4ME_RESEARCH_SESSION_ID",
    )
    assert default_env_allowlist(windows=False) == DEFAULT_ENV_ALLOWLIST
    source = {"PATH": "/bin", "APPDATA": "/x", "Path": "/other", "home": "/lower"}
    # POSIX names are case-sensitive and the Windows additions are not inherited.
    assert build_environment(source=source, windows=False) == {"PATH": "/bin"}


def test_windows_allowlist_adds_the_windows_names_once_each():
    allowlist = default_env_allowlist(windows=True)
    assert allowlist == WINDOWS_ENV_ALLOWLIST
    upper = [name.upper() for name in allowlist]
    assert len(upper) == len(set(upper))
    assert set(upper) == {name.upper() for name in DEFAULT_ENV_ALLOWLIST + WINDOWS_ENV_ADDITIONS}
    for name in ("APPDATA", "LOCALAPPDATA", "PROGRAMDATA", "SystemDrive", "PSModulePath",
                 "ProgramFiles(x86)", "CommonProgramFiles(x86)", "NUMBER_OF_PROCESSORS", "OS"):
        assert name.upper() in upper


def test_windows_environment_matches_names_case_insensitively():
    source = {
        "Path": "C:\\Windows\\system32",
        "SystemRoot": "C:\\Windows",
        "windir": "C:\\Windows",
        "ProgramFiles(x86)": "C:\\Program Files (x86)",
        "APPDATA": "C:\\Users\\p\\AppData\\Roaming",
        "localappdata": "C:\\Users\\p\\AppData\\Local",
        "PSModulePath": "C:\\ps",
        "OPENAI_API_KEY": "secret",
        "Unrelated": "nope",
    }
    environment = build_environment(source=source, windows=True)
    # Each name keeps the source's spelling (Windows does not care) and appears once.
    assert environment == {
        "Path": "C:\\Windows\\system32",
        "SystemRoot": "C:\\Windows",
        "windir": "C:\\Windows",
        "ProgramFiles(x86)": "C:\\Program Files (x86)",
        "APPDATA": "C:\\Users\\p\\AppData\\Roaming",
        "localappdata": "C:\\Users\\p\\AppData\\Local",
        "PSModulePath": "C:\\ps",
    }


def test_windows_override_replaces_an_inherited_name_spelled_differently():
    source = {"Path": "C:\\inherited", "TEMP": "C:\\t"}
    environment = build_environment(source=source, overrides={"PATH": "C:\\override"}, windows=True)
    assert environment == {"PATH": "C:\\override", "TEMP": "C:\\t"}


def test_windows_provider_opt_in_is_case_insensitive_and_still_allowlisted():
    source = {
        "Path": "C:\\w",
        "code4me_agent_provider_env": "openai_api_key, SECRET_TOKEN",
        "OpenAI_Api_Key": "local-key",
        "SECRET_TOKEN": "hidden",
    }
    environment = build_environment(source=source, provider_env=True, windows=True)
    assert environment == {"Path": "C:\\w", "OpenAI_Api_Key": "local-key"}
    assert "OpenAI_Api_Key" not in build_environment(source=source, windows=True)


@pytest.mark.skipif(not IS_WINDOWS, reason="needs a real Windows environment")
def test_a_windows_agent_inherits_the_windows_environment_names():
    script = (
        "import json, os, sys; "
        "names = ['APPDATA', 'LOCALAPPDATA', 'SystemRoot', 'WINDIR', 'USERNAME', 'ProgramFiles', 'PATH']; "
        "sys.stdout.write(json.dumps({n: os.environ.get(n) for n in names}) + '\\n'); sys.stdout.flush()"
    )
    process = ProxyProcess([sys.executable, "-c", script], env_overrides={"CODE4ME_TEST": "1"})
    process.start()
    try:
        seen = json.loads(read_line(process.stdout))
        process.wait(timeout=30)
    finally:
        if process.returncode is None:
            process.terminate(timeout=1)
        process.stdin.close()
        process.stdout.close()
    assert seen["SystemRoot"] and seen["APPDATA"] and seen["USERNAME"], seen
    for name, value in seen.items():
        if os.environ.get(name) is not None:
            assert value == os.environ[name], name


def test_spool_client_consumes_capability_and_uses_it():
    from telemetry_acp_proxy.framing import encode_message
    from telemetry_acp_proxy.normalize import ProxyNormalizer
    from telemetry_acp_proxy.observe import AcpDirection, Observer

    captured: list[tuple[str, str]] = []

    def transport(endpoint: str, capability: str, payload: dict) -> dict:
        captured.append((endpoint, capability))
        return {
            "accepted": [event["event_id"] for event in payload["events"]],
            "duplicate": [],
            "rejected": [],
        }

    observed = Observer().observe(
        AcpDirection.HOST_TO_AGENT,
        encode_message({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}),
    )[0]
    event = ProxyNormalizer().normalize_observed(observed)[0]

    capability = OneTimeCapability("cap-xyz")
    client = LocalSpoolClient(
        "file:///tmp/unused", capability, transport=transport, max_attempts=2
    )
    result = client.send([event])

    assert result.sent == 1
    assert capability.consumed is True
    assert captured == [("file:///tmp/unused", "cap-xyz")]
    with pytest.raises(CapabilityAlreadyConsumed):
        capability.consume()
