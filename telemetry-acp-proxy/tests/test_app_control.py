"""``_app_control``: on Windows an import Application Control refused is retried.

No real policy is involved: the refusals are the errors CPython raises (simulated
through an injected importer, or a module that raises them), and the pauses go to
a recording ``sleep``, so nothing here really waits.
"""

from __future__ import annotations

import ast
import importlib.machinery
import importlib.metadata
import io
import os
import runpy
import subprocess
import sys
from types import ModuleType
from typing import Callable, Optional

import pytest

from conftest import COMPONENT_DIR, skip_unless_strict  # type: ignore[import-not-found]

from telemetry_acp_proxy import _app_control
from telemetry_acp_proxy._app_control import (
    RETRY_BUDGET_SECONDS,
    RETRY_DELAYS_SECONDS,
    THIRD_PARTY_NATIVE_MODULES,
    RetryBudget,
    import_with_retry,
    is_application_control_refusal,
    load_native_modules,
)

BLOCKED_TEXT = (
    "DLL load failed while importing _pydantic_core: "
    "An Application Control policy has blocked this file."
)
LOCALIZED_TEXT = (
    "DLL load failed while importing _pydantic_core: "
    "Dit bestand is geblokkeerd door een beleid voor toepassingsbeheer."
)
PYD = r"C:\code4me\proxy\lib\pydantic_core\_pydantic_core.cp313-win_amd64.pyd"


def refusal(text: str = BLOCKED_TEXT) -> ImportError:
    return ImportError(text, name="pydantic_core._pydantic_core", path=PYD)


class Importer:
    """Raises the queued errors, one per call, then returns a module."""

    def __init__(self, *errors: BaseException) -> None:
        self.errors = list(errors)
        self.calls: list[str] = []
        self.module = ModuleType("loaded")

    def __call__(self, name: str) -> ModuleType:
        self.calls.append(name)
        if self.errors:
            raise self.errors.pop(0)
        return self.module


def no_probe(path: str) -> Optional[int]:
    raise AssertionError(f"no probe expected, got {path}")


def retry(
    importer: Callable[[str], ModuleType],
    *,
    windows: bool = True,
    budget: Optional[RetryBudget] = None,
    probe: Callable[[str], Optional[int]] = no_probe,
) -> tuple[Callable[[], ModuleType], list[float], io.StringIO]:
    sleeps: list[float] = []
    stderr = io.StringIO()
    shared = RetryBudget() if budget is None else budget

    def run() -> ModuleType:
        return import_with_retry(
            "telemetry_acp_proxy.main", import_module=importer, windows=windows,
            sleep=sleeps.append, budget=shared, probe=probe, stderr=stderr,
        )

    return run, sleeps, stderr


def test_the_retry_waits_2_4_and_8_seconds_within_14():
    assert RETRY_DELAYS_SECONDS == (2.0, 4.0, 8.0)
    assert RETRY_BUDGET_SECONDS == 14.0 == sum(RETRY_DELAYS_SECONDS)


def test_a_refusal_that_lifts_on_retry_loads_and_says_so_once():
    importer = Importer(refusal(), refusal())
    run, sleeps, stderr = retry(importer)

    assert run() is importer.module
    assert sleeps == [2.0, 4.0]
    assert importer.calls == ["telemetry_acp_proxy.main"] * 3
    lines = stderr.getvalue().splitlines()
    assert len(lines) == 1, lines
    assert "Application Control" in lines[0] and "telemetry_acp_proxy.main" in lines[0]
    assert "14 seconds" in lines[0]


def test_a_lasting_refusal_raises_the_original_error_after_14_seconds():
    first, later = refusal(), refusal()
    importer = Importer(first, later, refusal(), refusal())
    run, sleeps, stderr = retry(importer)

    with pytest.raises(ImportError) as raised:
        run()

    assert raised.value is first
    assert sleeps == [2.0, 4.0, 8.0]
    assert len(importer.calls) == 4
    assert len(stderr.getvalue().splitlines()) == 1


@pytest.mark.parametrize(
    "error",
    [
        ModuleNotFoundError("No module named 'pydantic'", name="pydantic"),
        ImportError("cannot import name 'BaseModel' from 'pydantic'"),
        ImportError(
            "DLL load failed while importing _pydantic_core: "
            "The specified module could not be found."
        ),
        OSError(2, "No such file or directory"),
        PermissionError(13, "Access is denied"),
    ],
)
def test_any_other_import_error_is_raised_at_once(error):
    importer = Importer(error)
    run, sleeps, stderr = retry(importer, probe=lambda _path: 126)

    with pytest.raises(type(error)) as raised:
        run()

    assert raised.value is error
    assert sleeps == [] and importer.calls == ["telemetry_acp_proxy.main"]
    assert stderr.getvalue() == ""


def test_a_value_error_is_not_caught_at_all():
    importer = Importer(ValueError("An Application Control policy has blocked this file."))
    run, sleeps, _stderr = retry(importer)

    with pytest.raises(ValueError):
        run()
    assert sleeps == []


def test_off_windows_a_refusal_is_raised_at_once():
    first = refusal()
    importer = Importer(first)
    run, sleeps, stderr = retry(importer, windows=False)

    with pytest.raises(ImportError) as raised:
        run()

    assert raised.value is first
    assert sleeps == [] and len(importer.calls) == 1 and stderr.getvalue() == ""


def test_a_retry_that_fails_for_another_reason_stops_and_raises_the_original_error():
    first = refusal()
    other = ImportError("cannot import name 'X' from partially initialized module")
    importer = Importer(first, other)
    run, sleeps, _stderr = retry(importer)

    with pytest.raises(ImportError) as raised:
        run()

    assert raised.value is first
    assert sleeps == [2.0]
    assert len(importer.calls) == 2


def test_the_retries_of_one_process_share_one_budget_and_one_message():
    budget = RetryBudget()
    first, sleeps_first, stderr_first = retry(Importer(refusal(), refusal()), budget=budget)
    first()
    assert sleeps_first == [2.0, 4.0]
    assert budget.remaining == 8.0

    second, sleeps_second, stderr_second = retry(
        Importer(refusal(), refusal(), refusal()), budget=budget
    )
    second()
    assert sleeps_second == [2.0, 4.0, 2.0], "the last pause is cut to what is left"
    assert budget.remaining == 0.0
    assert len(stderr_first.getvalue().splitlines()) == 1
    assert stderr_second.getvalue() == "", "stderr is told once per process"

    lasting = refusal()
    third, sleeps_third, _ = retry(Importer(lasting), budget=budget)
    with pytest.raises(ImportError) as raised:
        third()
    assert raised.value is lasting and sleeps_third == []


@pytest.mark.parametrize(
    "error",
    [
        refusal(),
        ImportError(
            "DLL load failed with error code 4551 while importing _pydantic_core", path=PYD
        ),
        ImportError("[WinError 4556] reputation"),
        OSError("CreateProcess error=4551, An Application Control policy has blocked this file"),
        ImportError("Smart App Control blocked part of this app"),
    ],
)
def test_the_english_texts_and_codes_are_a_refusal(error):
    assert is_application_control_refusal(error, probe=no_probe)


def test_a_winerror_attribute_is_a_refusal():
    error = OSError("Dit bestand is geblokkeerd")
    error.winerror = 4551  # type: ignore[attr-defined]
    assert is_application_control_refusal(error, probe=no_probe)
    other = OSError("Kan opgegeven module niet vinden")
    other.winerror = 126  # type: ignore[attr-defined]
    assert not is_application_control_refusal(other, probe=lambda _path: None)


def test_a_cause_that_is_a_refusal_counts():
    try:
        try:
            raise refusal()
        except ImportError as inner:
            raise ImportError("pydantic could not be imported") from inner
    except ImportError as outer:
        assert is_application_control_refusal(outer, probe=no_probe)


def test_a_localized_dll_failure_is_decided_by_probing_the_file():
    probed: list[str] = []

    def probe(code: Optional[int]) -> Callable[[str], Optional[int]]:
        def run(path: str) -> Optional[int]:
            probed.append(path)
            return code

        return run

    assert is_application_control_refusal(refusal(LOCALIZED_TEXT), probe=probe(4551))
    assert not is_application_control_refusal(refusal(LOCALIZED_TEXT), probe=probe(126))
    assert not is_application_control_refusal(refusal(LOCALIZED_TEXT), probe=probe(None))
    assert probed == [PYD] * 3

    importer = Importer(refusal(LOCALIZED_TEXT))
    run, sleeps, _stderr = retry(importer, probe=probe(4558))
    assert run() is importer.module
    assert sleeps == [2.0]


def test_a_localized_failure_without_a_file_is_not_probed():
    assert not is_application_control_refusal(ImportError(LOCALIZED_TEXT), probe=no_probe)


def test_a_real_module_whose_native_import_is_refused_once_loads_on_retry(tmp_path, monkeypatch):
    """The import system drops a module whose import failed, so a retry runs it again.

    ``flaky_native`` mirrors pydantic-core: the package imports its native part,
    which raises the refusal CPython raises on its first import here.
    """
    package = tmp_path / "flaky_native"
    package.mkdir()
    (package / "__init__.py").write_text("from ._native import VALUE\n", encoding="utf-8")
    (package / "_native.py").write_text(
        "from pathlib import Path\n"
        "marker = Path(__file__).with_name('attempts')\n"
        "attempts = int(marker.read_text()) + 1 if marker.exists() else 1\n"
        "marker.write_text(str(attempts))\n"
        "if attempts < 2:\n"
        f"    raise ImportError({BLOCKED_TEXT!r}, name='flaky_native._native', path=__file__)\n"
        "VALUE = 42\n",
        encoding="utf-8",
    )
    monkeypatch.syspath_prepend(str(tmp_path))
    sleeps: list[float] = []
    try:
        module = import_with_retry(
            "flaky_native._native", windows=True, sleep=sleeps.append, budget=RetryBudget(),
            probe=no_probe, stderr=io.StringIO(),
        )
        assert module.VALUE == 42
        assert sys.modules["flaky_native"].VALUE == 42
        assert sleeps == [2.0]
        assert (package / "attempts").read_text() == "2"
    finally:
        for name in ("flaky_native._native", "flaky_native"):
            sys.modules.pop(name, None)


def test_load_native_modules_imports_with_retries_on_windows_only():
    importer = Importer(refusal())
    sleeps: list[float] = []

    load_native_modules(
        ("pydantic_core._pydantic_core", "other._native"), windows=True, import_module=importer,
        sleep=sleeps.append, budget=RetryBudget(), probe=no_probe, stderr=io.StringIO(),
    )

    assert importer.calls == ["pydantic_core._pydantic_core"] * 2 + ["other._native"]
    assert sleeps == [2.0]

    def must_not_import(name: str) -> ModuleType:
        raise AssertionError(f"imported {name} off Windows")

    load_native_modules(windows=False, import_module=must_not_import)


def test_the_package_loads_the_natives_before_any_module_of_its_own():
    """Every entry point imports the package first, so the retry must come before its imports.

    It must also come before ``ensure_research_on_path()``: in the Windows bundle, which
    ships ``research``, that call's ``import research.telemetry`` already loads pydantic.
    """
    source = COMPONENT_DIR / "telemetry_acp_proxy" / "__init__.py"
    tree = ast.parse(source.read_text(encoding="utf-8"))
    order: list[str] = []
    for node in tree.body:
        if isinstance(node, ast.ImportFrom) and node.level == 1:
            order.append(f"import .{node.module}")
        elif isinstance(node, (ast.Import, ast.ImportFrom)):
            if any(alias.name != "annotations" for alias in node.names):
                order.append("import other")
        elif isinstance(node, ast.Expr) and isinstance(node.value, ast.Call):
            func = node.value.func
            if isinstance(func, ast.Name):
                order.append(f"call {func.id}")
    loading = order.index("call load_native_modules")
    own_imports = [
        index for index, step in enumerate(order)
        if step.startswith("import ")
        and step not in ("import ._app_control", "import ._bootstrap")
    ]
    calls = [step for step in order if step.startswith("call ")]
    assert own_imports and loading < min(own_imports), order
    assert calls[0] == "call load_native_modules", order
    assert "call ensure_research_on_path" in calls, order


def _extension_modules(distribution: str) -> set[str]:
    suffixes = sorted(importlib.machinery.EXTENSION_SUFFIXES, key=len, reverse=True)
    try:
        files = importlib.metadata.distribution(distribution).files or []
    except importlib.metadata.PackageNotFoundError:
        skip_unless_strict(f"{distribution} is not installed")
        return set()
    modules = set()
    for file in files:
        name = str(file).replace("\\", "/")
        suffix = next((s for s in suffixes if name.endswith(s)), None)
        if suffix is not None:
            modules.add(name[: -len(suffix)].replace("/", "."))
    return modules


def test_the_native_list_is_every_extension_module_the_bundle_wheels_install():
    """A new native dependency of the Windows bundle must be loaded with retries too."""
    requirements = (COMPONENT_DIR / "requirements-windows-bundle.txt").read_text(encoding="utf-8")
    distributions = [
        line.split("#", 1)[0].split("==", 1)[0].strip()
        for line in requirements.splitlines()
        if line.split("#", 1)[0].strip()
    ]
    assert "pydantic-core" in distributions
    shipped: set[str] = set()
    for distribution in distributions:
        shipped |= _extension_modules(distribution)
    assert shipped == set(THIRD_PARTY_NATIVE_MODULES)


def test_python_dash_m_runs_the_proxy_through_the_package_entry():
    environment = dict(os.environ)
    environment["PYTHONPATH"] = str(COMPONENT_DIR)
    result = subprocess.run(
        [sys.executable, "-B", "-m", "telemetry_acp_proxy", "--help"],
        capture_output=True, text=True, cwd=str(COMPONENT_DIR), env=environment, timeout=120,
    )
    assert result.returncode == 0, result.stderr
    assert result.stdout.startswith("usage: telemetry-acp-proxy"), result.stdout
    assert "Application Control" not in result.stderr


def test_python_dash_m_imports_the_main_module_with_retries(monkeypatch):
    calls: list[str] = []
    entry = ModuleType("telemetry_acp_proxy.main")
    entry.main = lambda: 7  # type: ignore[attr-defined]

    def importing(name: str) -> ModuleType:
        calls.append(name)
        return entry

    monkeypatch.setattr(_app_control, "import_with_retry", importing)
    with pytest.raises(SystemExit) as stopped:
        runpy.run_module("telemetry_acp_proxy", run_name="__main__", alter_sys=False)

    assert calls == ["telemetry_acp_proxy.main"]
    assert stopped.value.code == 7


def test_without_a_budget_the_retries_share_the_process_budget(monkeypatch):
    monkeypatch.setattr(_app_control, "_PROCESS_BUDGET", RetryBudget())
    sleeps: list[float] = []
    stderr = io.StringIO()

    def load(importer: Importer) -> ModuleType:
        return import_with_retry(
            "telemetry_acp_proxy.main", import_module=importer, windows=True,
            sleep=sleeps.append, probe=no_probe, stderr=stderr,
        )

    load(Importer(refusal(), refusal(), refusal()))
    assert sleeps == [2.0, 4.0, 8.0]
    assert _app_control._PROCESS_BUDGET.remaining == 0.0

    lasting = refusal()
    with pytest.raises(ImportError) as raised:
        load(Importer(lasting))
    assert raised.value is lasting
    assert sleeps == [2.0, 4.0, 8.0], "the second import found the 14 seconds spent"
    assert len(stderr.getvalue().splitlines()) == 1
