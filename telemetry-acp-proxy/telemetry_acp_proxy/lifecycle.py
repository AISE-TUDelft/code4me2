"""Agent artifact verification and child-process lifecycle.

The proxy launches only an exact bootstrap-pinned artifact, using an argument
array (never a shell string) and an explicit environment allowlist. It owns the
child's process tree so a shutdown/revocation tears down the whole tree: on
POSIX the child's process group, on Windows a kill-on-close Job Object
(:mod:`win_job`), which also ends the tree when the proxy itself is killed.
"""

from __future__ import annotations

import hashlib
import os
import signal
import subprocess
import sys
import threading
from enum import Enum
from pathlib import Path
from typing import Any, BinaryIO, Callable, Iterable, Mapping, Optional

from .win_job import CREATE_NEW_PROCESS_GROUP, CREATE_SUSPENDED, AgentJob

__all__ = [
    "ArtifactVerificationError",
    "DEFAULT_ENV_ALLOWLIST",
    "ProxyProcess",
    "ProxyState",
    "TOOLCHAIN_ENV_NAMES",
    "UnsafeAgentPathError",
    "WINDOWS_ENV_ALLOWLIST",
    "build_environment",
    "default_env_allowlist",
    "normalize_digest",
    "sha256_file",
    "verify_artifact",
]

DIGEST_PREFIX = "sha256:"

#: Where the participant's build toolchains are installed, so a command the
#: agent runs (``gradlew``, ``mvn``, ``go``, ``cargo``) finds a JDK or SDK
#: reachable only through these. Only install locations the agent's own command
#: allowlist passes on (code4me2-server ``src/code4me2_agent/command_tools.py``,
#: ``_ENV_EXACT`` and ``_ENV_PREFIXES``); a name the agent would strip is not
#: added here. Never the options variables (``JAVA_TOOL_OPTIONS``,
#: ``GRADLE_OPTS``, ``MAVEN_OPTS``) or the tokens those prefixes also match
#: (``CARGO_REGISTRY_TOKEN``, ``NPM_CONFIG__AUTH``), nor ``*_PROXY``, ``SSH_*``
#: or certificate variables. Activation state (``VIRTUAL_ENV``,
#: ``CONDA_PREFIX``, ``NVM_DIR``) is not an install location: inherited from the
#: IDE (conda's auto-activated ``base``, for example) it would redirect the
#: agent's ``uv``/``conda``/``nvm`` commands, so it stays out.
TOOLCHAIN_ENV_NAMES = (
    "JAVA_HOME",
    "JDK_HOME",
    "KOTLIN_HOME",
    "GRADLE_HOME",
    "GRADLE_USER_HOME",
    "M2_HOME",
    "MAVEN_HOME",
    "ANDROID_HOME",
    "ANDROID_SDK_ROOT",
    "GOROOT",
    "GOPATH",
    "CARGO_HOME",
    "RUSTUP_HOME",
    "DOTNET_ROOT",
)

# The child inherits only these environment variables (plus explicit overrides),
# so provider credentials in the proxy's environment never leak to the agent.
DEFAULT_ENV_ALLOWLIST = (
    "PATH",
    "HOME",
    "LANG",
    "LC_ALL",
    "TMPDIR",
    "TEMP",
    "TMP",
    "SYSTEMROOT",
    "COMSPEC",
    "PATHEXT",
    "USERPROFILE",
    "CODE4ME_BRIDGE_DIR",
    # Research attribution handed to a managed agent running under a study
    # (ISSUE-02). Not credentials: the ids are validated server-side against
    # the authorized account.
    "CODE4ME_RESEARCH_ENROLLMENT_ID",
    "CODE4ME_RESEARCH_SESSION_ID",
) + TOOLCHAIN_ENV_NAMES

#: What Windows programs expect to find (the agent's tools: git, PowerShell,
#: npx-based MCP servers, ``getpass``, the per-user data folders). None of them
#: is a credential. Windows names are case-insensitive (``Path`` is ``PATH``).
WINDOWS_ENV_ADDITIONS = (
    "APPDATA",
    "LOCALAPPDATA",
    "PROGRAMDATA",
    "ALLUSERSPROFILE",
    "SystemRoot",
    "WINDIR",
    "SystemDrive",
    "HOMEDRIVE",
    "HOMEPATH",
    "USERPROFILE",
    "USERNAME",
    "USERDOMAIN",
    "COMPUTERNAME",
    "ProgramFiles",
    "ProgramFiles(x86)",
    "ProgramW6432",
    "CommonProgramFiles",
    "CommonProgramFiles(x86)",
    "PSModulePath",
    "PATHEXT",
    "COMSPEC",
    "TEMP",
    "TMP",
    "PATH",
    "NUMBER_OF_PROCESSORS",
    "PROCESSOR_ARCHITECTURE",
    "OS",
)


def _merge_names(*groups: Iterable[str]) -> tuple[str, ...]:
    """The names in order, each once, compared case-insensitively (first spelling wins)."""
    merged: dict[str, str] = {}
    for group in groups:
        for name in group:
            merged.setdefault(name.upper(), name)
    return tuple(merged.values())


#: The Windows allowlist: the POSIX one plus the Windows additions.
WINDOWS_ENV_ALLOWLIST = _merge_names(DEFAULT_ENV_ALLOWLIST, WINDOWS_ENV_ADDITIONS)


def _on_windows(windows: Optional[bool]) -> bool:
    return os.name == "nt" if windows is None else windows


def default_env_allowlist(windows: Optional[bool] = None) -> tuple[str, ...]:
    """The allowlist for this platform (``windows`` overrides the detection)."""
    return WINDOWS_ENV_ALLOWLIST if _on_windows(windows) else DEFAULT_ENV_ALLOWLIST

#: Provider settings a participant may pass to an agent that runs on their own
#: provider (for example Codex with their own key), named in the
#: ``CODE4ME_AGENT_PROVIDER_ENV`` list. Ambient credentials are otherwise never
#: inherited: release authors must not gain the participant's secrets, and a
#: study-funded (gateway-bound) agent never receives them at all.
PROVIDER_ENV_NAMES = frozenset({
    "GOOSE_PROVIDER", "GOOSE_MODEL", "OPENAI_BASE_URL", "OPENAI_API_KEY",
    "OPENROUTER_API_KEY", "CODEX_UPSTREAM_URL", "CODEX_UPSTREAM_API_KEY",
    "CODEX_MAX_OUTPUT_TOKENS",
})
PROVIDER_ENV_OPT_IN = "CODE4ME_AGENT_PROVIDER_ENV"

DEFAULT_TERMINATE_TIMEOUT_SECONDS = 5.0


class ArtifactVerificationError(RuntimeError):
    """Raised when the pinned agent artifact cannot be verified."""


class UnsafeAgentPathError(ArtifactVerificationError):
    """Raised when the agent path escapes its runtime root or contains ``..``."""


class ProxyState(str, Enum):
    """Lifecycle state of the launched agent process."""

    IDLE = "idle"
    STARTING = "starting"
    RUNNING = "running"
    STOPPING = "stopping"
    STOPPED = "stopped"
    FAILED = "failed"


def normalize_digest(value: str) -> str:
    """Strip an optional ``sha256:`` prefix from a digest."""
    text = (value or "").strip()
    return text[len(DIGEST_PREFIX) :] if text.startswith(DIGEST_PREFIX) else text


def sha256_file(path: Path) -> str:
    """Return the lowercase hex SHA-256 of a file."""
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify_artifact(
    path: str | os.PathLike[str],
    expected_digest: str,
    *,
    root: Optional[str | os.PathLike[str]] = None,
) -> Path:
    """Verify the pinned artifact exists, is safe, and matches its digest.

    Returns the fully resolved path. Raises :class:`UnsafeAgentPathError` for a
    traversal/escape and :class:`ArtifactVerificationError` for a missing file or
    digest mismatch. It never falls back to another agent or version.
    """
    raw = Path(path)
    if ".." in raw.parts:
        raise UnsafeAgentPathError(f"agent path contains '..': {raw}")

    resolved = raw.expanduser().resolve()
    if root is not None:
        root_resolved = Path(root).expanduser().resolve()
        if resolved != root_resolved and not str(resolved).startswith(
            str(root_resolved) + os.sep
        ):
            raise UnsafeAgentPathError(
                f"agent path {resolved} escapes runtime root {root_resolved}"
            )

    if not resolved.is_file():
        raise ArtifactVerificationError(f"agent artifact not found: {resolved}")

    actual = sha256_file(resolved)
    if actual != normalize_digest(expected_digest):
        raise ArtifactVerificationError(
            "agent artifact digest mismatch: expected "
            f"{normalize_digest(expected_digest)} but resolved {actual}"
        )
    return resolved


def build_environment(
    allowlist: Optional[Iterable[str]] = None,
    *,
    source: Optional[Mapping[str, str]] = None,
    overrides: Optional[Mapping[str, str]] = None,
    provider_env: bool = False,
    windows: Optional[bool] = None,
) -> dict[str, str]:
    """Build an explicit, allowlisted child environment.

    ``allowlist`` defaults to :func:`default_env_allowlist` for the platform.
    With ``provider_env`` the provider settings the participant named in
    ``CODE4ME_AGENT_PROVIDER_ENV`` (only ``PROVIDER_ENV_NAMES``) are inherited
    too; ``overrides`` still win over them. The proxy enables it for every launch
    that carries no inference-gateway credential (a participant-provider BYOA
    agent, or the managed runtime, which ignores these variables).

    On Windows (``windows`` overrides the detection) names match
    case-insensitively, as Windows itself treats them, and the result holds each
    name once: an override spelled ``Path`` replaces an inherited ``PATH``.
    """
    windows = _on_windows(windows)
    names = default_env_allowlist(windows) if allowlist is None else allowlist
    origin = source if source is not None else os.environ
    if windows:
        return _build_windows_environment(names, origin, overrides, provider_env)
    environment = {name: origin[name] for name in names if name in origin}
    if provider_env:
        for name in (part.strip() for part in origin.get(PROVIDER_ENV_OPT_IN, "").split(",")):
            if name in PROVIDER_ENV_NAMES and name in origin:
                environment[name] = origin[name]
    if overrides:
        environment.update(overrides)
    return environment


def _build_windows_environment(
    names: Iterable[str],
    origin: Mapping[str, str],
    overrides: Optional[Mapping[str, str]],
    provider_env: bool,
) -> dict[str, str]:
    by_upper: dict[str, tuple[str, str]] = {}
    for key, value in origin.items():
        by_upper.setdefault(key.upper(), (key, value))
    environment: dict[str, str] = {}
    spelled: dict[str, str] = {}  # upper-case name -> the key used in `environment`

    def put(key: str, value: str) -> None:
        previous = spelled.get(key.upper())
        if previous is not None:
            del environment[previous]
        spelled[key.upper()] = key
        environment[key] = value

    for name in names:
        found = by_upper.get(name.upper())
        if found is not None:
            put(*found)
    if provider_env:
        allowed = {name.upper() for name in PROVIDER_ENV_NAMES}
        opted = by_upper.get(PROVIDER_ENV_OPT_IN.upper(), ("", ""))[1]
        for name in (part.strip() for part in opted.split(",")):
            found = by_upper.get(name.upper())
            if name.upper() in allowed and found is not None:
                put(*found)
    for key, value in (overrides or {}).items():
        put(key, value)
    return environment


def _stderr(message: str) -> None:
    print(message, file=sys.stderr)


class ProxyProcess:
    """Owns the pinned agent child process and its process tree.

    POSIX: the child leads its own session; stopping signals the whole group.
    Windows: the child roots its own console process group (so a Ctrl+Break or
    Ctrl+C aimed at the proxy never reaches it, as a POSIX signal to the proxy
    never reaches its own session), is created suspended, put in a kill-on-close
    Job Object (``job_factory``, default :meth:`AgentJob.create`) and resumed, so
    it and everything it starts end with the job: when the proxy stops it, and
    when the proxy process dies for any reason while the chat is live. Once the
    proxy closes the child's stdin, :meth:`hand_tree_to_agent` lets the child
    finish even if the proxy is killed, as on POSIX. ``windows`` overrides the
    platform detection (tests drive the Windows logic with fakes on any
    platform), and ``start_suspended`` whether a job's child is created
    suspended (by default only with the real ``subprocess.Popen``).
    """

    def __init__(
        self,
        argv: Iterable[str],
        *,
        working_directory: Optional[str | os.PathLike[str]] = None,
        env_allowlist: Optional[Iterable[str]] = None,
        env_overrides: Optional[Mapping[str, str]] = None,
        provider_env: bool = False,
        popen_factory: Callable[..., Any] = subprocess.Popen,
        job_factory: Optional[Callable[[Callable[[str], None]], Optional[AgentJob]]] = None,
        diagnostics: Optional[Callable[[str], None]] = None,
        windows: Optional[bool] = None,
        start_suspended: Optional[bool] = None,
    ) -> None:
        self.argv = list(argv)
        if not self.argv:
            raise ValueError("argv must not be empty")
        self._windows = _on_windows(windows)
        self.working_directory = working_directory
        self.env_allowlist = tuple(
            default_env_allowlist(self._windows) if env_allowlist is None else env_allowlist
        )
        self.env_overrides = dict(env_overrides or {})
        self.provider_env = provider_env
        self._popen_factory = popen_factory
        if job_factory is None and self._windows:
            job_factory = AgentJob.create
        self._job_factory = job_factory
        self._start_suspended = start_suspended
        self._diagnostics = diagnostics or _stderr
        self._job: Optional[AgentJob] = None
        self._process: Optional[Any] = None
        self.state = ProxyState.IDLE

    @property
    def pid(self) -> Optional[int]:
        """The child pid, or ``None`` before start."""
        return self._process.pid if self._process is not None else None

    @property
    def stdin(self) -> Optional[BinaryIO]:
        """Writable child stdin pipe, or ``None``."""
        return self._process.stdin if self._process is not None else None

    @property
    def stdout(self) -> Optional[BinaryIO]:
        """Readable child stdout pipe, or ``None``."""
        return self._process.stdout if self._process is not None else None

    @property
    def returncode(self) -> Optional[int]:
        """The child return code, or ``None`` while running."""
        return self._process.poll() if self._process is not None else None

    @property
    def in_job(self) -> bool:
        """Whether the child runs in the proxy's Job Object (Windows only)."""
        return self._job is not None and not self._job.closed

    def start(self) -> Any:
        """Launch the child with an argv array and an allowlisted environment."""
        environment = build_environment(
            self.env_allowlist,
            overrides=self.env_overrides,
            provider_env=self.provider_env,
            windows=self._windows,
        )
        self.state = ProxyState.STARTING
        job = self._create_job()
        # Created suspended and resumed once it is in the job, so nothing it
        # starts can escape. Only a real CreateProcess can be resumed later: a
        # test double just gets the job unless the test asks for more.
        suspended = job is not None and (
            self._popen_factory is subprocess.Popen
            if self._start_suspended is None
            else self._start_suspended
        )
        flags = 0
        if self._windows:
            # The counterpart of start_new_session: a console control event sent
            # to the proxy's process group must not kill the agent before the
            # proxy has stopped it with its grace period.
            flags |= CREATE_NEW_PROCESS_GROUP
        if suspended:
            flags |= CREATE_SUSPENDED
        extra: dict[str, Any] = {"creationflags": flags} if flags else {}
        process = None
        try:
            process = self._popen_factory(
                self.argv,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=None,
                cwd=str(self.working_directory)
                if self.working_directory is not None
                else None,
                env=environment,
                shell=False,
                start_new_session=(os.name == "posix"),
                **extra,
            )
            self._process = process
            if job is not None:
                self._job = self._adopt(job, suspended)
        except BaseException:
            # Anything that stops the start between CreateProcess and the resume (a
            # failed or interrupted adoption, a stop request) must not leave the
            # agent behind: a suspended child has run no code, so it is stopped
            # before the error propagates.
            self.state = ProxyState.FAILED
            if job is not None and self._job is None:
                if process is not None and suspended:
                    self._stop_unstarted_child(job, process)
                job.close()
            raise
        self.state = ProxyState.RUNNING
        return self._process

    def _create_job(self) -> Optional[AgentJob]:
        """A Job Object for the child, or ``None``: without one the agent still runs."""
        if self._job_factory is None:
            return None
        try:
            return self._job_factory(self._diagnostics)
        except Exception as error:  # noqa: BLE001 - a missing job must never stop a chat
            self._diagnostics(
                f"proxy: cannot create a Job Object for the agent ({error}); "
                "the agent can outlive a killed proxy"
            )
            return None

    def _adopt(self, job: AgentJob, suspended: bool) -> Optional[AgentJob]:
        """Put the new child in ``job`` (and resume it); the job, or ``None`` without one.

        A suspended child that cannot be resumed fails the start with ``OSError``
        (it would leave the chat hanging); :meth:`start` then stops it.
        """
        try:
            assigned = job.adopt(self._process.pid, resume=suspended)
        except Exception as error:  # noqa: BLE001 - see below
            if not suspended:
                # The child runs; whatever the job holds keeps its kill-on-close duty.
                self._diagnostics(f"proxy: cannot put the agent in a Job Object ({error})")
                return job
            raise OSError(f"the agent could not be started in its Job Object: {error}") from error
        if not assigned:
            job.close()
            return None
        return job

    def _stop_unstarted_child(self, job: AgentJob, process: Any) -> None:
        """Stop ``process``, created suspended and never resumed, and its job.

        Never raises: it runs while another error propagates.
        """
        try:
            job.terminate()
        except Exception as error:  # noqa: BLE001 - the kill below still runs
            self._diagnostics(f"proxy: cannot end the agent's Job Object ({error})")
        self._discard_failed_child(process)

    @staticmethod
    def _discard_failed_child(process: Any) -> None:
        try:
            process.kill()
            process.wait(timeout=DEFAULT_TERMINATE_TIMEOUT_SECONDS)
        except (OSError, subprocess.TimeoutExpired):
            pass
        for stream in (process.stdin, process.stdout):
            try:
                if stream is not None:
                    stream.close()
            except (OSError, ValueError):
                pass

    def hand_tree_to_agent(self) -> None:
        """Let the agent's process tree live until the agent exits, even if the
        proxy is killed first (Windows; a no-op without a job).

        Called whenever the proxy closes the agent's stdin: the agent may now be
        saving its state (the built-in agent stores chat memory after stdin
        EOF), and the IDE kills the proxy moments after it ends a chat. On POSIX
        the agent already outlives the proxy (its own session); on Windows the
        kill-on-close job would end it mid-save. The proxy keeps its own handle,
        so its stop still terminates the whole tree after the grace period.
        """
        job, process = self._job, self._process
        if job is None or process is None or process.poll() is not None:
            return
        try:
            job.hand_over(process.pid)
        except Exception as error:  # noqa: BLE001 - it must never stop the agent's stop
            self._diagnostics(f"proxy: cannot hand the agent's Job Object to the agent ({error})")

    def _release_job(self, *, terminate: bool = True) -> None:
        """End whatever is left of the child's tree and close the job (Windows).

        Closing alone also ends what is left (kill-on-close); ``terminate`` makes
        it explicit and immediate.
        """
        job, self._job = self._job, None
        if job is None:
            return
        try:
            if terminate:
                job.terminate()
        finally:
            job.close()

    def wait(self, timeout: Optional[float] = None) -> Optional[int]:
        """Wait for the child to exit, returning its return code."""
        if self._process is None:
            return None
        code = self._process.wait(timeout=timeout)
        # The agent is gone; anything it left running in its job goes with it.
        self._release_job()
        self.state = ProxyState.STOPPED
        return code

    def terminate(self, timeout: float = DEFAULT_TERMINATE_TIMEOUT_SECONDS) -> None:
        """Terminate the child process group, escalating to SIGKILL.

        Windows has no SIGTERM for a child: the agent is asked to stop by closing
        its stdin (the end of an ACP chat), gets the same ``timeout`` to exit as a
        POSIX agent gets after SIGTERM, and then its whole Job Object is
        terminated (``TerminateProcess`` when it has no job). The tree is handed
        to the agent first (:meth:`hand_tree_to_agent`), so a proxy killed during
        that wait does not cut the agent's own shutdown short.
        """
        if self._process is None:
            return
        if self._process.poll() is not None:
            self._release_job()
            self.state = ProxyState.STOPPED
            return
        self.state = ProxyState.STOPPING
        if self._windows:
            self._terminate_windows(timeout)
            self.state = ProxyState.STOPPED
            return
        try:
            if os.name == "posix":
                os.killpg(os.getpgid(self._process.pid), signal.SIGTERM)
            else:
                self._process.terminate()
        except (ProcessLookupError, PermissionError, OSError):
            pass
        try:
            self._process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            try:
                if os.name == "posix":
                    os.killpg(os.getpgid(self._process.pid), signal.SIGKILL)
                else:
                    self._process.kill()
            except (ProcessLookupError, PermissionError, OSError):
                pass
            try:
                self._process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                pass
        self.state = ProxyState.STOPPED

    def _terminate_windows(self, timeout: float) -> None:
        self.hand_tree_to_agent()
        self._close_stdin_in_background()
        try:
            self._process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            pass
        # Also when the agent exited in time: tools it left running are orphans.
        job = self._job
        if job is None or not job.terminate():
            try:
                self._process.kill()
            except OSError:
                pass
        try:
            self._process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            pass
        self._release_job(terminate=False)

    def _close_stdin_in_background(self) -> None:
        """Close the child's stdin without waiting: a forwarding thread blocked on
        a full pipe holds the stream's lock until the child dies."""
        stdin = self._process.stdin
        if stdin is None:
            return

        def close() -> None:
            try:
                stdin.close()
            except (OSError, ValueError):
                pass

        threading.Thread(target=close, name="proxy-agent-stdin-close", daemon=True).start()
