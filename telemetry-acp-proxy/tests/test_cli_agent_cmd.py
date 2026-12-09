"""``--agent-cmd`` parsing: REMAINDER keeps vendor flags out of the proxy CLI.

The proxy's own flags must precede ``--agent-cmd``; everything after it is the
agent argv verbatim, including flags the proxy does not know (``--managed``).
"""

from __future__ import annotations

import importlib.util
import io
import json
import os
import shutil
import subprocess
import sys
import venv
from pathlib import Path

import pytest

from conftest import IS_WINDOWS, read_line, skip_unless_strict  # type: ignore[import-not-found]

from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.lifecycle import ProxyProcess

DIGEST = "sha256:" + "0" * 64


def _parse(agent_argv):
    return proxy_main.build_parser().parse_args(
        ["--agent-digest", DIGEST, "--agent-cmd", *agent_argv]
    )


def test_single_token_agent_command():
    args = _parse(["/opt/code4me/agents/codex-agent"])
    assert args.agent_cmd == ["/opt/code4me/agents/codex-agent"]


def test_multi_token_agent_command():
    args = _parse(["python", "script.py"])
    assert args.agent_cmd == ["python", "script.py"]


def test_vendor_flag_after_agent_bin_is_not_a_proxy_argument():
    # Regression: the observed ``unrecognized arguments: --managed`` came from
    # ``nargs="+"`` stopping at the unknown flag.
    args = _parse(["code4me-agent", "--managed"])
    assert args.agent_cmd == ["code4me-agent", "--managed"]


def test_vendor_flag_with_value_and_agent_positional():
    args = _parse(["code4me-agent", "--managed", "--profile", "prod", "run"])
    assert args.agent_cmd == ["code4me-agent", "--managed", "--profile", "prod", "run"]


def test_proxy_flags_before_agent_cmd_are_still_parsed():
    args = proxy_main.build_parser().parse_args(
        [
            "--agent-digest",
            DIGEST,
            "--adapter",
            "codex-v1",
            "--spool-endpoint",
            "file:///tmp/spool.jsonl",
            "--capability",
            "token",
            "--agent-cmd",
            "code4me-agent",
            "--managed",
        ]
    )
    assert args.adapter == "codex-v1"
    assert args.spool_endpoint == "file:///tmp/spool.jsonl"
    assert args.capability == "token"
    assert args.agent_cmd == ["code4me-agent", "--managed"]


def test_empty_agent_cmd_is_a_usage_error(capsys):
    exit_code = proxy_main.main(["--agent-digest", DIGEST, "--agent-cmd"])
    assert exit_code == proxy_main.EXIT_USAGE
    assert "agent" in capsys.readouterr().err


def test_agent_cmd_is_required():
    with pytest.raises(SystemExit):
        proxy_main.build_parser().parse_args(["--agent-digest", DIGEST])


# The Windows agent is the PSF-signed python.exe (renamed) started through its
# launch descriptor: [exe, -I, -B, -X, utf8, -m, <module>] + ["--managed"]
# (PackagedAgentInstaller.kt). Its interpreter options look like proxy options,
# so they must all stay in the agent argv.
EMBEDDED_TAIL = ["-I", "-B", "-X", "utf8", "-m", "code4me2_agent", "--managed"]


def test_an_embedded_python_agent_command_stays_intact():
    exe = "C:\\Users\\p\\AppData\\Local\\JetBrains\\code4me\\agent\\code4me2-agent.exe"
    args = _parse([exe, *EMBEDDED_TAIL])
    assert args.agent_cmd == [exe, *EMBEDDED_TAIL]


def test_an_embedded_python_agent_command_after_every_plugin_flag():
    # The order AcpHostRegistration writes: proxy flags first, --agent-cmd last.
    args = proxy_main.build_parser().parse_args(
        [
            "--compat-idempotent-initialize",
            "--agent-digest", DIGEST,
            "--spool-endpoint", "http://127.0.0.1:1234/spool",
            "--capability-file", "C:\\c4m\\capability",
            "--telemetry-policy", "C:\\c4m\\policy.json",
            "--telemetry-policy-digest", "ab" * 32,
            "--status-file", "C:\\c4m\\status.json",
            "--adapter", "code4me2-agent-v1",
            "--agent-run-id", "run-1",
            "--agent-env", "CODE4ME_BRIDGE_DIR=C:\\c4m\\bridge",
            "--inference-credential-file", "C:\\c4m\\credential.json",
            "--agent-cmd", "C:\\c4m\\agent\\code4me2-agent.exe", *EMBEDDED_TAIL,
        ]
    )
    assert args.compat_idempotent_initialize is True
    assert args.capability_file == "C:\\c4m\\capability"
    assert args.agent_env == ["CODE4ME_BRIDGE_DIR=C:\\c4m\\bridge"]
    assert args.agent_cmd == ["C:\\c4m\\agent\\code4me2-agent.exe", *EMBEDDED_TAIL]


class _Sink:
    def __init__(self) -> None:
        self.data = bytearray()

    def write(self, chunk: bytes) -> int:
        self.data.extend(chunk)
        return len(chunk)

    def flush(self) -> None:
        return None

    def close(self) -> None:
        return None


@pytest.mark.skipif(
    importlib.util.find_spec("__hello__") is None, reason="needs the stdlib's __hello__ module"
)
def test_the_agent_child_gets_exactly_the_embedded_python_argv(monkeypatch):
    # A real interpreter, started the way the Windows agent is, through main():
    # -I keeps the environment and working directory out, so the module must be
    # one the interpreter always has (__hello__ prints a greeting and ignores
    # its arguments).
    from conftest import python_digest  # type: ignore[import-not-found]

    tail = ["-I", "-B", "-X", "utf8", "-m", "__hello__", "--managed"]
    launched: list[list[str]] = []
    real_process = proxy_main.ProxyProcess
    real_run_proxy = proxy_main.run_proxy
    host_output = _Sink()

    def recording_popen(argv, **kwargs):
        launched.append(list(argv))
        return subprocess.Popen(argv, **kwargs)

    class RecordingProcess(real_process):
        def __init__(self, argv, **kwargs):
            # On Windows this also exercises the real suspended start and resume.
            super().__init__(argv, popen_factory=recording_popen, start_suspended=True, **kwargs)

    def run_with_pipes(**kwargs):
        return real_run_proxy(
            **kwargs, host_read=io.BytesIO(b""), host_write=host_output, diagnostics=lambda _m: None
        )

    monkeypatch.setattr(proxy_main, "ProxyProcess", RecordingProcess)
    monkeypatch.setattr(proxy_main, "run_proxy", run_with_pipes)

    code = proxy_main.main(["--agent-digest", python_digest(), "--agent-cmd", sys.executable, *tail])

    assert launched == [[str(Path(sys.executable).resolve()), *tail]]
    assert bytes(host_output.data).strip() == b"Hello world!"  # the module really ran
    # Its greeting is not an ACP frame, so the proxy reports a malformed stream.
    assert code == proxy_main.EXIT_PARSE_FAILURE


# What the agent child itself observes: its raw argv (``sys.orig_argv``), the
# argv the module sees, and whether -I, -B and -X utf8 took effect.
PROBE_MODULE = "c4m_argv_probe"
PROBE_SOURCE = """\
import json, sys
flags = sys.flags
sys.stdout.write(json.dumps({
    "orig_argv": sys.orig_argv,
    "argv": sys.argv,
    "isolated": flags.isolated,
    "ignore_environment": flags.ignore_environment,
    "no_user_site": flags.no_user_site,
    "safe_path": getattr(flags, "safe_path", None),
    "dont_write_bytecode": flags.dont_write_bytecode,
    "utf8_mode": flags.utf8_mode,
    "xoptions": sys._xoptions,
    "stdout_encoding": sys.stdout.encoding,
}) + "\\n")
sys.stdout.flush()
"""


def _interpreter_that_imports_the_probe(root: Path) -> tuple[str, Path]:
    """An interpreter that can import the probe under ``-I``: (its path, the probe's folder).

    ``-I`` keeps PYTHONPATH, the working directory and the script folder off
    ``sys.path``, so the probe must sit where the interpreter itself looks.
    Windows: the shipped layout, a renamed ``python.exe`` beside its DLLs with a
    ``._pth`` file naming the standard library and the probe's folder. POSIX: a
    virtual environment (no ``._pth`` support there). Both live under a folder
    whose name has a space, as a Windows user profile can.
    """
    home = root / "agent home"
    home.mkdir()
    if IS_WINDOWS:
        base = Path(sys.base_prefix)
        stem = f"python{sys.version_info.major}{sys.version_info.minor}"
        if not (base / "python.exe").is_file() or not (base / f"{stem}.dll").is_file():
            skip_unless_strict(f"no python.exe and {stem}.dll in {base} to lay out like the shipped agent")
        executable = home / "code4me2-agent.exe"
        shutil.copy2(base / "python.exe", executable)
        for library in (f"{stem}.dll", "python3.dll", "vcruntime140.dll", "vcruntime140_1.dll"):
            if (base / library).is_file():
                shutil.copy2(base / library, home / library)
        entries = [str(base / f"{stem}.zip"), str(base / "DLLs"), str(base / "Lib"), "."]
        (home / f"{stem}._pth").write_text("\n".join(entries) + "\n", encoding="utf-8")
        module_dir = home
    else:
        venv.create(home, with_pip=False, symlinks=True)
        executable = home / "bin" / "python"
        module_dir = next((home / "lib").glob("python*/site-packages"))
    (module_dir / f"{PROBE_MODULE}.py").write_text(PROBE_SOURCE, encoding="utf-8")
    return str(executable), module_dir


def test_the_agent_child_really_receives_the_embedded_python_argv_and_flags(tmp_path):
    executable, module_dir = _interpreter_that_imports_the_probe(tmp_path)
    tail = ["-I", "-B", "-X", "utf8", "-m", PROBE_MODULE, "--managed"]
    agent_cmd = _parse([executable, *tail]).agent_cmd
    assert agent_cmd == [executable, *tail]

    # The real launch path (Windows: its own process group, created suspended
    # in the proxy's Job Object and resumed; the Windows environment allowlist).
    process = ProxyProcess(agent_cmd)
    process.start()
    try:
        seen = json.loads(read_line(process.stdout, timeout=60))
        code = process.wait(timeout=60)
    finally:
        if process.returncode is None:
            process.terminate(timeout=1)
        process.stdin.close()
        process.stdout.close()

    assert code == 0, seen
    # Exactly the argv it was given, the quoted path with a space included
    # (Windows: subprocess's list2cmdline, then the child's own parsing).
    assert seen["orig_argv"] == [executable, *tail], seen
    assert os.path.samefile(seen["argv"][0], module_dir / f"{PROBE_MODULE}.py"), seen
    assert seen["argv"][1:] == ["--managed"], seen
    # -I (which implies -E, -s and, from 3.11, -P), -B and -X utf8 took effect.
    assert seen["isolated"] == 1 and seen["ignore_environment"] == 1 and seen["no_user_site"] == 1, seen
    if seen["safe_path"] is not None:
        assert seen["safe_path"] is True, seen
    assert seen["dont_write_bytecode"], seen
    assert seen["utf8_mode"] == 1 and seen["xoptions"].get("utf8") is True, seen
    assert seen["stdout_encoding"].lower().replace("-", "") == "utf8", seen
    assert not (module_dir / "__pycache__").exists(), "-B did not stop the bytecode write"
