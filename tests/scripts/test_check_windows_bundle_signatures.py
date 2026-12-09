"""Focused tests for scripts/check-windows-bundle-signatures.py.

The Authenticode statuses come from a ``--signatures`` report here; in CI the
script asks PowerShell on the Windows runner.
"""

from __future__ import annotations

import json
import os
import struct
import subprocess
import sys
import zipfile
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[2] / "scripts" / "check-windows-bundle-signatures.py"
LAUNCHER = "telemetry-acp-proxy.exe"
PYD = "lib/pydantic_core/_pydantic_core.cp313-win_amd64.pyd"
ALLOWED = "lib/pydantic_core/_pydantic_core.*.pyd"
PSF = "CN=Python Software Foundation, O=Python Software Foundation, L=Beaverton, S=Oregon, C=US"


def pe_bytes(tag: bytes) -> bytes:
    header = bytearray(b"MZ" + b"\0" * 62)
    struct.pack_into("<I", header, 0x3C, 64)
    return bytes(header) + b"PE\0\0" + tag


def make_bundle(root: Path, extra: dict[str, bytes] | None = None) -> Path:
    files = {
        LAUNCHER: pe_bytes(b"python.exe"),
        "python313.dll": pe_bytes(b"python313.dll"),
        "vcruntime140.dll": pe_bytes(b"vcruntime"),
        PYD: pe_bytes(b"pydantic core"),
        "lib.zip": b"PK\x03\x04 not a PE",
        "code4me-launch.json": b'{"schema_version": 1}',
        "notes.txt": b"MZ but not an executable at all, just text that is long enough........",
    }
    files.update(extra or {})
    for relative, payload in files.items():
        path = root / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(payload)
    return root


def signatures(**overrides) -> dict:
    report = {
        LAUNCHER: {"status": "Valid", "signer": PSF},
        "python313.dll": {"status": "Valid", "signer": PSF},
        "vcruntime140.dll": {"status": "Valid", "signer": "CN=Microsoft Corporation"},
        PYD: {"status": "NotSigned", "signer": ""},
    }
    report.update(overrides)
    return report


def run(tmp_path: Path, bundle: Path, report: dict, *extra: str) -> subprocess.CompletedProcess:
    report_path = tmp_path / "signatures.json"
    report_path.write_text(json.dumps(report), encoding="utf-8")
    return subprocess.run(
        [
            sys.executable, str(SCRIPT), str(bundle),
            "--launcher", LAUNCHER,
            "--allow-unsigned", ALLOWED,
            "--signatures", str(report_path),
            *extra,
        ],
        capture_output=True,
        text=True,
        timeout=60,
    )


def wheel(path: Path, members: dict[str, bytes]) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w") as archive:
        for name, payload in members.items():
            archive.writestr(name, payload)
    return path


def test_a_psf_launcher_and_only_the_pydantic_core_pyd_unsigned_passes(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    result = run(tmp_path, bundle, signatures())
    assert result.returncode == 0, result.stdout + result.stderr
    assert "4 PE file(s)" in result.stdout  # lib.zip, the JSON and the MZ text file are not PE
    assert f"not validly signed: ['{PYD}']" in result.stdout
    assert "signature check passed" in result.stdout


@pytest.mark.parametrize(
    "launcher_entry",
    [
        {"status": "NotSigned", "signer": ""},
        {"status": "HashMismatch", "signer": PSF},
        {"status": "Valid", "signer": "CN=Someone Else"},
        # Valid certificates whose subject merely contains the name.
        {"status": "Valid", "signer": "CN=Mallory, OU=Python Software Foundation, O=Mallory Ltd, C=US"},
        {"status": "Valid", "signer": "CN=Python Software Foundation Fans, O=Python Software Foundation Fans"},
        {"status": "Valid", "signer": "CN=Python Software Foundation, O=Not The Python Software Foundation"},
        {"status": "Valid", "signer": 'CN="Mallory, Python Software Foundation", O=Mallory'},
    ],
)
def test_a_launcher_that_is_not_the_psf_signed_python_fails(tmp_path: Path, launcher_entry: dict) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    result = run(tmp_path, bundle, signatures(**{LAUNCHER: launcher_entry}))
    assert result.returncode != 0
    assert "is not validly signed by 'Python Software Foundation'" in result.stderr


def test_signer_subjects_are_parsed_field_by_field() -> None:
    module = _load_script()
    assert module.subject_fields(PSF) == {
        "CN": ["Python Software Foundation"], "O": ["Python Software Foundation"],
        "L": ["Beaverton"], "S": ["Oregon"], "C": ["US"],
    }
    assert module.subject_fields('CN="Doe, Jane ""JD""", O=X + OU=Y') == {
        "CN": ['Doe, Jane "JD"'], "O": ["X"], "OU": ["Y"],
    }
    assert module.signed_by(PSF, "Python Software Foundation")
    assert module.signed_by("CN=Python Software Foundation, C=US", "Python Software Foundation")
    assert not module.signed_by(PSF, "python software foundation")


def _load_script():
    import importlib.util

    spec = importlib.util.spec_from_file_location("check_windows_bundle_signatures", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def test_a_missing_launcher_fails(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    (bundle / LAUNCHER).unlink()
    result = run(tmp_path, bundle, signatures())
    assert result.returncode != 0
    assert "missing or is not a PE file" in result.stderr


def test_an_unexpected_unsigned_pe_file_fails_and_is_named(tmp_path: Path) -> None:
    # For example the whole agent lock (pywin32, cryptography) in the proxy bundle.
    extra = {"pywintypes313.dll": pe_bytes(b"pywin32"), "lib/cryptography/_rust.pyd": pe_bytes(b"rust")}
    bundle = make_bundle(tmp_path / "bundle", extra)
    report = signatures(
        **{
            "pywintypes313.dll": {"status": "NotSigned", "signer": ""},
            "lib/cryptography/_rust.pyd": {"status": "NotSigned", "signer": ""},
        }
    )
    result = run(tmp_path, bundle, report)
    assert result.returncode != 0
    assert "'lib/cryptography/_rust.pyd'" in result.stderr and "'pywintypes313.dll'" in result.stderr


def test_a_pe_file_without_any_report_entry_counts_as_unsigned(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle", {"extra.exe": pe_bytes(b"extra")})
    result = run(tmp_path, bundle, signatures())
    assert result.returncode != 0
    assert "'extra.exe'" in result.stderr


def test_an_allowed_unsigned_file_must_match_its_wheel(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    wheels = tmp_path / "wheels"
    member = PYD.removeprefix("lib/")
    wheel(wheels / "pydantic_core-2.46.5-cp313-cp313-win_amd64.whl", {member: pe_bytes(b"pydantic core")})
    wheel(wheels / "pydantic-2.13.5-py3-none-any.whl", {"pydantic/__init__.py": b""})

    result = run(tmp_path, bundle, signatures(), "--wheels", str(wheels))
    assert result.returncode == 0, result.stdout + result.stderr
    assert f"byte-identical to its PyPI wheel: {PYD}" in result.stdout

    wheel(wheels / "pydantic_core-2.46.5-cp313-cp313-win_amd64.whl", {member: pe_bytes(b"patched")})
    changed = run(tmp_path, bundle, signatures(), "--wheels", str(wheels))
    assert changed.returncode != 0
    assert "is not byte-identical" in changed.stderr


def test_a_rebuilt_wheel_of_a_pinned_version_is_refused(tmp_path: Path) -> None:
    # Byte-identical to the rebuild pip chose, but not to the release whose
    # reputation Smart App Control knows: pip ranks a build tag higher.
    bundle = make_bundle(tmp_path / "bundle")
    wheels = tmp_path / "wheels"
    member = PYD.removeprefix("lib/")
    wheel(wheels / "pydantic_core-2.46.5-1-cp313-cp313-win_amd64.whl", {member: pe_bytes(b"pydantic core")})

    result = run(tmp_path, bundle, signatures(), "--wheels", str(wheels))

    assert result.returncode != 0
    assert "pydantic_core-2.46.5-1-cp313-cp313-win_amd64.whl is a rebuild (build tag)" in result.stderr


def test_an_empty_wheel_directory_fails(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    (tmp_path / "wheels").mkdir()
    result = run(tmp_path, bundle, signatures(), "--wheels", str(tmp_path / "wheels"))
    assert result.returncode != 0
    assert "no wheels in" in result.stderr


def test_an_allowed_unsigned_file_missing_from_the_wheels_fails(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    wheels = tmp_path / "wheels"
    wheel(wheels / "pydantic-2.13.5-py3-none-any.whl", {"pydantic/__init__.py": b""})
    result = run(tmp_path, bundle, signatures(), "--wheels", str(wheels))
    assert result.returncode != 0
    assert "is not byte-identical" in result.stderr


@pytest.mark.skipif(os.name == "nt", reason="checks the non-Windows refusal")
def test_without_a_report_it_needs_windows_powershell(tmp_path: Path) -> None:
    bundle = make_bundle(tmp_path / "bundle")
    result = subprocess.run(
        [sys.executable, str(SCRIPT), str(bundle), "--launcher", LAUNCHER],
        capture_output=True,
        text=True,
        timeout=60,
    )
    assert result.returncode != 0
    assert "Get-AuthenticodeSignature" in result.stderr
