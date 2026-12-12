"""``requirements-windows-bundle.txt``: the proxy-only wheels of the Windows bundle.

The Windows proxy runs on the embeddable CPython with only these wheels next to
it, so two things must hold: the proxy imports nothing else from outside the
standard library, and the pins equal the agent runtime lock (the wheels whose
native files Smart App Control was verified to trust).
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys

from conftest import COMPONENT_DIR, fixture_path, skip_unless_strict  # type: ignore[import-not-found]

from telemetry_acp_proxy._bootstrap import server_src_candidates

BUNDLE_REQUIREMENTS = COMPONENT_DIR / "requirements-windows-bundle.txt"
EXPECTED = {
    "annotated-types": "annotated_types",
    "pydantic": "pydantic",
    "pydantic-core": "pydantic_core",
    "typing-extensions": "typing_extensions",
    "typing-inspection": "typing_inspection",
}
PIN = re.compile(r"^([A-Za-z0-9][A-Za-z0-9._-]*)==([0-9][0-9A-Za-z.+!-]*)$")


def _normalize(name: str) -> str:
    return re.sub(r"[-_.]+", "-", name).lower()


def _pins(text: str, *, markers: bool = False) -> dict[str, str]:
    """``name==version`` lines of a requirements file or a uv lock (comments skipped;
    with ``markers``, environment markers such as ``; sys_platform == "win32"`` too)."""
    pins: dict[str, str] = {}
    for raw in text.splitlines():
        line = raw.split("#", 1)[0].strip()
        if markers:
            line = line.split(";", 1)[0].strip()
        if not line:
            continue
        match = PIN.match(line)
        if match is None:
            raise AssertionError(f"not an exact pin: {raw!r}")
        pins[_normalize(match.group(1))] = match.group(2)
    return pins


def test_the_bundle_pins_exactly_the_proxy_dependencies():
    pins = _pins(BUNDLE_REQUIREMENTS.read_text(encoding="utf-8"))
    assert set(pins) == set(EXPECTED)


def test_the_bundle_pins_equal_the_agent_runtime_lock():
    locks = [
        candidate.parent / "packaging" / "requirements-runtime.lock"
        for candidate in server_src_candidates()
    ]
    lock = next((path for path in locks if path.is_file()), None)
    if lock is None:
        skip_unless_strict("no code4me2-server checkout with packaging/requirements-runtime.lock")
    pins = _pins(BUNDLE_REQUIREMENTS.read_text(encoding="utf-8"))
    locked = _pins(lock.read_text(encoding="utf-8"), markers=True)
    assert {name: locked.get(name) for name in pins} == pins, f"compare with {lock}"


# Only modules imported after start-up count: site hooks of the test environment
# (a venv's _virtualenv, conda's sitecustomize) are not the proxy's.
_PROBE = r"""
import sys
before = set(sys.modules)
import importlib, json, os, pkgutil, site, sysconfig
import telemetry_acp_proxy
from telemetry_acp_proxy._bootstrap import ensure_research_on_path
ensure_research_on_path()
for module in pkgutil.walk_packages(telemetry_acp_proxy.__path__, "telemetry_acp_proxy."):
    importlib.import_module(module.name)
# One real session too (normalization, privacy gate, file spool), so a dependency
# imported lazily on the main path is seen as well.
import hashlib, io, tempfile
from telemetry_acp_proxy import main as proxy_main
from telemetry_acp_proxy.framing import encode_message
agent, transcript = sys.argv[1], sys.argv[2]
payload = b"".join(encode_message(entry["message"]) for entry in json.load(open(transcript, encoding="utf-8")))
digest = hashlib.sha256(open(sys.executable, "rb").read()).hexdigest()
with tempfile.TemporaryDirectory() as directory:
    code = proxy_main.run_proxy(
        agent_cmd=[sys.executable, agent], agent_digest=digest,
        spool_endpoint="file://" + os.path.join(directory, "spool.jsonl"), capability="probe",
        host_read=io.BytesIO(payload), host_write=io.BytesIO(), diagnostics=lambda _m: None,
    )
    assert code == 0, code
paths = sysconfig.get_paths()
roots = {paths["purelib"], paths["platlib"], *getattr(site, "getsitepackages", lambda: [])()}
roots = {os.path.normcase(os.path.realpath(root)) for root in roots}
own = {"telemetry_acp_proxy", "research"}
# The embeddable CPython ships the standard library except these (CPython PC/layout).
not_embedded = {"_tkinter", "ensurepip", "idlelib", "tkinter", "turtle", "turtledemo", "venv"}
found = set()
for name, module in list(sys.modules.items()):
    top = name.split(".")[0]
    origin = getattr(module, "__file__", None)
    if name in before or top in own or not origin:
        continue
    # Standard modules are recognised by name, not by path: on Windows
    # site.getsitepackages() includes sys.prefix itself, which holds Lib\ and DLLs\.
    # (_sysconfigdata_* is the build-specific stdlib module sysconfig loads on POSIX.)
    if top in sys.stdlib_module_names or top.startswith("_sysconfigdata_"):
        if top in not_embedded:
            found.add(top)
        continue
    origin = os.path.normcase(os.path.realpath(origin))
    if any(origin.startswith(root + os.sep) for root in roots):
        found.add(top)
print(json.dumps(sorted(found)))
"""


def test_the_proxy_imports_nothing_the_bundle_lacks():
    environment = dict(os.environ)
    environment["PYTHONPATH"] = str(COMPONENT_DIR)
    result = subprocess.run(
        [
            sys.executable, "-s", "-c", _PROBE,
            str(fixture_path("echo_agent.py")), str(fixture_path("acp_transcript.json")),
        ],
        capture_output=True,
        text=True,
        cwd=str(COMPONENT_DIR),
        env=environment,
        timeout=120,
    )
    assert result.returncode == 0, result.stderr
    imported = set(json.loads(result.stdout.strip().splitlines()[-1]))
    assert "pydantic" in imported
    assert imported <= set(EXPECTED.values()), f"the Windows bundle lacks {imported - set(EXPECTED.values())}"
