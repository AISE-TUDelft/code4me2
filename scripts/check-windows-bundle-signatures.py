#!/usr/bin/env python3
"""Check the Authenticode signatures of an embedded-Python Windows bundle.

Windows Smart App Control runs a file that is validly signed by a trusted
publisher, or one Microsoft's cloud reputation knows. The Windows research proxy
therefore ships the PSF-signed embeddable CPython (``python.exe`` renamed to the
launcher) plus third-party wheels left byte-identical to PyPI. This check, run in
CI right after the bundle is built:

1. finds every PE file in the bundle by its header (not by extension);
2. reads each file's Authenticode status with PowerShell's
   ``Get-AuthenticodeSignature`` (or from ``--signatures``, a JSON report);
3. requires the launcher to be validly signed by ``--signer`` (the Python
   Software Foundation): the signing certificate's common name, and its
   organization when it names one, must equal it exactly;
4. lists every PE file that is not validly signed and fails if one is outside
   the ``--allow-unsigned`` patterns (the proxy-only set: pydantic-core's ``.pyd``);
5. with ``--wheels``, requires each allowed unsigned file to be byte-identical
   to the same file inside one of those wheels, and each wheel to be the
   version's original upload (no build tag). PyPI never lets a file name be
   uploaded twice, so these are exactly the files Microsoft's reputation was
   verified for; a later rebuild of a pinned version would carry a build tag,
   and pip would prefer it.

Paths are relative to the bundle root, with ``/`` separators.
"""

from __future__ import annotations

import argparse
import fnmatch
import hashlib
import json
import os
import shutil
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path

VALID = "Valid"
DEFAULT_SIGNER = "Python Software Foundation"
DEFAULT_SITE_PREFIX = "lib/"

# Reads the file list named by C4M_SIGNATURE_LIST and writes one JSON array of
# {path, status, signer} to C4M_SIGNATURE_REPORT (UTF-8 without a BOM, so no
# console code page is involved). Works in Windows PowerShell 5.1 and pwsh 7.
POWERSHELL_SCRIPT = r"""
$ErrorActionPreference = 'Stop'
$paths = Get-Content -LiteralPath $env:C4M_SIGNATURE_LIST -Encoding UTF8
$report = foreach ($path in $paths) {
  $signature = Get-AuthenticodeSignature -LiteralPath $path
  $signer = ''
  if ($signature.SignerCertificate) { $signer = $signature.SignerCertificate.Subject }
  [pscustomobject]@{ path = $path; status = [string]$signature.Status; signer = $signer }
}
$json = ConvertTo-Json -InputObject @($report) -Depth 3 -Compress
[IO.File]::WriteAllText($env:C4M_SIGNATURE_REPORT, $json, (New-Object System.Text.UTF8Encoding($false)))
"""


def subject_fields(subject: str) -> dict[str, list[str]]:
    """The attribute values of a certificate subject as .NET writes it.

    ``CN=Python Software Foundation, O=Python Software Foundation, C=US``:
    attributes separated by ``,`` (``;`` and the multi-valued ``+`` too), a value
    with such a character in double quotes, ``""`` for a quote inside one.
    Attribute names are upper-cased; values are kept exactly.
    """
    fields: dict[str, list[str]] = {}
    index, length = 0, len(subject)
    while index < length:
        while index < length and subject[index] in ",;+ ":
            index += 1
        equals = subject.find("=", index)
        if index >= length or equals < 0:
            break
        name = subject[index:equals].strip().upper()
        index = equals + 1
        while index < length and subject[index] == " ":
            index += 1
        if index < length and subject[index] == '"':
            index += 1
            characters: list[str] = []
            while index < length:
                if subject[index] == '"':
                    if subject[index + 1 : index + 2] == '"':
                        characters.append('"')
                        index += 2
                        continue
                    index += 1
                    break
                characters.append(subject[index])
                index += 1
            value = "".join(characters)
        else:
            end = index
            while end < length and subject[end] not in ",;+":
                end += 1
            value = subject[index:end].strip()
            index = end
        fields.setdefault(name, []).append(value)
    return fields


def signed_by(subject: str, signer: str) -> bool:
    """Whether the certificate subject names exactly ``signer``: one common name
    equal to it, and every organization it names equal to it too."""
    fields = subject_fields(subject)
    return fields.get("CN") == [signer] and all(value == signer for value in fields.get("O", []))


def build_tagged(wheel_name: str) -> bool:
    """Whether a wheel file name carries a build tag (``name-version-build-py-abi-platform``)."""
    return len(wheel_name[: -len(".whl")].split("-")) == 6


def is_pe(path: Path) -> bool:
    """Whether ``path`` is a Portable Executable (``MZ`` header pointing at ``PE\\0\\0``)."""
    try:
        with path.open("rb") as stream:
            header = stream.read(64)
            if len(header) < 64 or header[:2] != b"MZ":
                return False
            (offset,) = struct.unpack_from("<I", header, 0x3C)
            if offset < 64 or offset > path.stat().st_size - 4:
                return False
            stream.seek(offset)
            return stream.read(4) == b"PE\0\0"
    except OSError:
        return False


def pe_files(bundle: Path) -> list[str]:
    return sorted(
        path.relative_to(bundle).as_posix()
        for path in bundle.rglob("*")
        if path.is_file() and is_pe(path)
    )


def powershell_signatures(bundle: Path, relatives: list[str]) -> dict[str, dict[str, str]]:
    shell = shutil.which("pwsh") or shutil.which("powershell")
    if os.name != "nt" or shell is None:
        raise SystemExit(
            "reading Authenticode signatures needs Windows PowerShell (Get-AuthenticodeSignature); "
            "pass --signatures with a report instead"
        )
    absolute = {str((bundle / relative).resolve()): relative for relative in relatives}
    with tempfile.TemporaryDirectory(prefix="c4m-signatures-") as temporary:
        listing = Path(temporary, "files.txt")
        report = Path(temporary, "report.json")
        listing.write_text("\n".join(absolute) + "\n", encoding="utf-8")
        environment = dict(os.environ, C4M_SIGNATURE_LIST=str(listing), C4M_SIGNATURE_REPORT=str(report))
        subprocess.run(
            [shell, "-NoProfile", "-NonInteractive", "-Command", POWERSHELL_SCRIPT],
            env=environment,
            check=True,
            timeout=600,
        )
        entries = json.loads(report.read_text(encoding="utf-8-sig"))
    by_path = {os.path.normcase(path): relative for path, relative in absolute.items()}
    statuses: dict[str, dict[str, str]] = {}
    for entry in entries:
        relative = by_path.get(os.path.normcase(str(entry["path"])))
        if relative is not None:
            statuses[relative] = {"status": str(entry["status"]), "signer": str(entry.get("signer") or "")}
    return statuses


def wheel_digests(wheels: Path) -> dict[str, set[str]]:
    """Member path -> SHA-256 digests of that member across the wheels in ``wheels``."""
    digests: dict[str, set[str]] = {}
    for wheel in sorted(wheels.glob("*.whl")):
        with zipfile.ZipFile(wheel) as archive:
            for member in archive.infolist():
                if member.is_dir():
                    continue
                with archive.open(member) as payload:
                    digest = hashlib.sha256(payload.read()).hexdigest()
                digests.setdefault(member.filename, set()).add(digest)
    return digests


def check(
    bundle: Path,
    *,
    launcher: str,
    signer: str,
    allow_unsigned: list[str],
    signatures: dict[str, dict[str, str]],
    pe: list[str],
    wheels: Path | None,
    site_prefix: str,
) -> list[str]:
    """The problems found (empty when the bundle passes); prints the inventory."""
    problems: list[str] = []
    print(f"{len(pe)} PE file(s) in {bundle}:")
    for relative in pe:
        entry = signatures.get(relative, {"status": "Unknown", "signer": ""})
        print(f"  {entry['status']:<12} {relative}  {entry['signer']}")

    if launcher not in pe:
        problems.append(f"the launcher {launcher} is missing or is not a PE file")
    else:
        entry = signatures.get(launcher, {})
        if entry.get("status") != VALID or not signed_by(entry.get("signer", ""), signer):
            problems.append(
                f"the launcher {launcher} is not validly signed by {signer!r} "
                f"(status {entry.get('status')!r}, signer {entry.get('signer')!r})"
            )

    unsigned = [relative for relative in pe if signatures.get(relative, {}).get("status") != VALID]
    print(f"{len(unsigned)} PE file(s) not validly signed: {unsigned}")
    unexpected = [
        relative
        for relative in unsigned
        if not any(fnmatch.fnmatchcase(relative, pattern) for pattern in allow_unsigned)
    ]
    if unexpected:
        problems.append(
            "PE files outside the expected unsigned set "
            f"{allow_unsigned}: {unexpected} (each must be signed or added deliberately)"
        )
    for pattern in allow_unsigned:
        if not any(fnmatch.fnmatchcase(relative, pattern) for relative in unsigned):
            print(f"note: no unsigned PE file matches the allowed pattern {pattern!r}")

    if wheels is not None:
        names = sorted(path.name for path in wheels.glob("*.whl"))
        print(f"reference wheels: {names}")
        if not names:
            problems.append(f"no wheels in {wheels} to compare the unsigned files with")
        for name in names:
            if build_tagged(name):
                problems.append(
                    f"{name} is a rebuild (build tag) of a pinned version, not the original "
                    "upload whose files Smart App Control's reputation was verified for"
                )
        known = wheel_digests(wheels)
        for relative in unsigned:
            if relative in unexpected:
                continue
            member = relative[len(site_prefix):] if relative.startswith(site_prefix) else relative
            digest = hashlib.sha256((bundle / relative).read_bytes()).hexdigest()
            if digest not in known.get(member, set()):
                problems.append(
                    f"{relative} is not byte-identical to {member} in any wheel in {wheels}"
                )
            else:
                print(f"byte-identical to its PyPI wheel: {relative}")
    return problems


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("bundle", type=Path, help="the bundle root (telemetry-acp-proxy/dist/windows-x64)")
    parser.add_argument("--launcher", required=True, help="the launcher's path in the bundle")
    parser.add_argument(
        "--signer", default=DEFAULT_SIGNER,
        help="the launcher's publisher: its certificate's CN (and any O) must equal this exactly",
    )
    parser.add_argument(
        "--allow-unsigned", action="append", default=[], metavar="GLOB",
        help="path pattern of a PE file that may be unsigned (repeatable)",
    )
    parser.add_argument("--wheels", type=Path, help="directory of the pinned wheels the unsigned files come from")
    parser.add_argument(
        "--site-prefix", default=DEFAULT_SITE_PREFIX,
        help="bundle directory the wheels were installed into (default: lib/)",
    )
    parser.add_argument(
        "--signatures", type=Path,
        help="JSON report {path: {status, signer}} to use instead of asking PowerShell",
    )
    args = parser.parse_args()

    bundle = args.bundle.resolve()
    if not bundle.is_dir():
        raise SystemExit(f"bundle directory not found: {args.bundle}")
    pe = pe_files(bundle)
    if args.signatures is not None:
        signatures = json.loads(args.signatures.read_text(encoding="utf-8"))
    else:
        signatures = powershell_signatures(bundle, pe)
    problems = check(
        bundle,
        launcher=args.launcher,
        signer=args.signer,
        allow_unsigned=args.allow_unsigned,
        signatures=signatures,
        pe=pe,
        wheels=args.wheels,
        site_prefix=args.site_prefix,
    )
    if problems:
        raise SystemExit("Windows bundle signature check failed:\n" + "\n".join(problems))
    print("Windows bundle signature check passed")


if __name__ == "__main__":
    main()
