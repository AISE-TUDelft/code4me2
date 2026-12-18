"""CLI entry point for the transparent ACP telemetry proxy.

``stdout`` is reserved exclusively for protocol frames forwarded from the agent;
every diagnostic goes to ``stderr``. Launch the proxy with an argument array and
a digest-pinned agent artifact:

    python -m telemetry_acp_proxy.main \
        --agent-digest sha256:<64 hex> \
        --spool-endpoint file:///tmp/spool.jsonl \
        --capability-file /run/code4me/capability \
        --telemetry-policy /etc/code4me/telemetry-policy.json \
        --telemetry-policy-digest <64 hex> \
        --status-file /run/code4me/status.json \
        --spill-dir /run/code4me/spool/inbox \
        --adapter codex-v1 \
        --agent-cmd /opt/code4me/agents/codex-agent --stdio

``--agent-cmd`` **must be the last proxy option**: it consumes every remaining
argument (``argparse.REMAINDER``) as the agent argv, including vendor flags such
as ``--managed``. All proxy flags must therefore appear *before* ``--agent-cmd``.

``--telemetry-policy`` loads the frozen study policy (the shared server
``PrivacyPolicy`` JSON model). ``--telemetry-policy-digest`` pins the exact
policy: when present it must match both the document's ``policy_digest`` and the
digest recomputed from the loaded fields, otherwise the proxy exits with a usage
error before any frame is forwarded. ``--adapter`` selects an allowlisted
adapter; an unknown id falls back to generic normalization (an adapter only
enriches) and is reported on stderr; nothing is ever imported by name.

``--capability`` is mutually exclusive with ``--capability-file``. The token is
resolved from (in order) ``--capability``, then ``--capability-file`` (read
without deleting it, so repeated launches read the same token), then the
``CODE4ME_RESEARCH_CAPABILITY`` environment variable. The environment variable
lets a launch start while the file cannot be read. When a spool endpoint is
configured but the token is still missing, the proxy retries briefly (a few
seconds) before exiting so a launch racing activation can still succeed.
With ``--capability-file`` the file is also the liveness signal: once it is
removed or holds another token (the study session was torn down or replaced),
the chat is stale and its requests are refused (``stale_session_guard``) instead
of reaching an agent whose telemetry would be lost.

``--status-file`` names a content-free delivery status document the proxy writes
atomically (temp file then replace) at startup, after every dispatch, and once at
shutdown: canonical JSON of the delivery counters (``dropped`` and friends),
never a payload, event id, path, or capability. The path resolves from
``--status-file``, then ``CODE4ME_RESEARCH_STATUS_FILE`` in the entry
environment. Writing is best effort: a failure is logged and never changes the
exit code, and with no path configured nothing is written.

``--spill-dir`` (or ``CODE4ME_RESEARCH_SPILL_DIR`` in the entry environment; the
flag wins) names a plugin-owned directory inside the plugin's spool directory.
With it, a batch the spool endpoint could not be reached for (connection
refused or reset, a timeout: the IDE is gone) and whatever is still queued or in
flight when the shutdown flush window closes, the chat's end report included,
are appended to a per-process ``<random hex>.jsonl`` file there (``spill``)
instead of being dropped; the plugin imports it into its durable spool at its
next activation. A batch a live spool answered for (a 2xx or 4xx status) is
never spilled (a connection it cut while the endpoint still accepts connections
is such an answer: a rejection before it read the body); a 5xx is no answer,
since the spool could not store the batch. After an
unreachable answer each later batch gets one quick attempt (no retry backoff)
until the spool answers again. The directory is never created: when it is gone
nothing is written and the loss is counted as before. A chat whose session the
plugin tore down (with ``--capability-file``: the stale-session guard finds the
file gone, emptied or holding another token) spills nothing either; its loss is
counted the same way. After an IDE crash the file is still there, so spilling
goes on. Spilled delivery units are
counted as ``spilled`` (status document and the final delivery line), never as
dropped. Without the option nothing changes.

When the proxy stops it reports how its chat's process ended: one
``interaction.completed`` with lifecycle ``completed`` whose ``end_reason`` says
whether the host closed the proxy's stdin, the agent exited, the research
session went stale, or a SIGTERM/SIGINT (on Windows also SIGBREAK, a
Ctrl+Break) stopped the proxy (handled by ``main``).
When the host closes stdin or signals the proxy, that report goes to the spool
first, directly and in one attempt, because the host kills the proxy moments
later (IntelliJ closes stdin, then SIGTERM, then SIGKILL within ~70 ms); only
then is the agent stopped and the queued telemetry flushed. A termination signal
that arrives while the report is in flight is held until it is sent. On Windows
the IDE ends the proxy with ``TerminateProcess``, which no handler sees; the
agent's Job Object (``win_job``) then ends the agent and its tools. Once the
proxy has closed the agent's stdin (the host ended the chat, or the proxy is
stopping it), the job is handed to the agent, so, as on POSIX where the agent
leads its own session, a killed proxy no longer cuts the agent's own shutdown
(its chat-memory save) short; whatever the agent leaves running ends with it.

``--compat-idempotent-initialize`` opts into one host compatibility behavior for
which the default is deliberately off: a repeated ``initialize`` request on the
same connection is answered from the cached handshake result instead of being
forwarded to the agent. JetBrains AI Assistant resubmits a failed prompt by
creating a new session on an already-initialized proxy process; a strict agent
rejects the duplicate with JSON-RPC ``-32603`` and the chat wedges. Any other
chunk (multiple frames, a partial tail, another method) is still forwarded
byte-preserving.

Exit codes:
    0   clean shutdown
    2   usage/configuration error
    10  agent artifact missing, unsafe, or digest mismatch
    20  agent process crashed
    21  malformed protocol output observed (acp_parse_failed)
    22  spool endpoint rejected the capability / was unavailable

Research inference gateway (Goose arms): ``--inference-credential-file`` (or the
entry-env ``CODE4ME_RESEARCH_INFERENCE_CREDENTIAL_FILE``) names a plugin-owned
JSON file whose one credential is injected into the agent child's environment
under the release-declared variable (for example ``OPENAI_API_KEY``). The value
never appears in argv or diagnostics; the file is read at launch and left in
place.
"""

from __future__ import annotations

import argparse
import json
from dataclasses import dataclass
import re
import os
import signal
import sys
import tempfile
import threading
import time
from contextlib import contextmanager
from datetime import datetime, timezone
from typing import Any, Callable, Mapping, Optional, Sequence

from ._bootstrap import ensure_research_on_path

ensure_research_on_path()

from research.canonical import canonical_hash  # noqa: E402
from research.telemetry.builder import SequenceAllocator  # noqa: E402
from research.telemetry.chat_lifecycle import (  # noqa: E402
    END_REASON_AGENT_EXITED,
    END_REASON_HOST_CLOSED,
    END_REASON_SESSION_STALE,
    END_REASON_SIGNAL_TERMINATED,
)
from research.telemetry.privacy import PrivacyPolicy  # noqa: E402

from .adapters import get_adapter  # noqa: E402
from .delivery import (  # noqa: E402
    DEFAULT_CAPACITY,
    DEFAULT_CLOSE_TIMEOUT_SECONDS,
    DeliveryBatch,
    DeliveryQueue,
    DeliveryUnreachable,
)
from .forwarder import AcpForwarder, ForwardResult, InterceptCallback  # noqa: E402
from .initialize_replay import InitializeReplay  # noqa: E402
from . import shared_files  # noqa: E402
from .session_mode_guard import SessionModeGuard
from .workspace_guard import WorkspaceGuard  # noqa: E402
from .stale_session_guard import StaleSessionGuard  # noqa: E402
from .lifecycle import (  # noqa: E402
    ArtifactVerificationError,
    ProxyProcess,
    ProxyState,
    UnsafeAgentPathError,
    normalize_digest,
    verify_artifact,
)
from .normalize import SESSION_ID_KEY, ProxyNormalizer  # noqa: E402
from .observe import AcpDirection, ObservedAcpMessageV1, Observer  # noqa: E402
from .privacy_gate import (  # noqa: E402
    PrivacyGate,
    agent_crashed_event,
    interaction_ended_event,
)
from .spool_client import (  # noqa: E402
    EMITTER_ID_PREFIX,
    LocalSpoolClient,
    SpoolSendResult,
    generate_emitter_id,
)
from .spill import SPILL_DIR_ENV_VAR, SpillWriter, resolve_spill_dir  # noqa: E402

EXIT_OK = 0
EXIT_USAGE = 2
EXIT_ARTIFACT = 10
EXIT_AGENT_CRASH = 20
EXIT_PARSE_FAILURE = 21
EXIT_SPOOL_REJECTED = 22

#: How often a running chat re-checks that its research session is still live,
#: and how long a refusal is given to reach the host before the agent is stopped.
STALE_SESSION_POLL_SECONDS = 2.0
STALE_AGENT_STOP_DELAY_SECONDS = 0.5

#: Environment variable carrying the one-time IPC capability. The ACP host entry
#: persists it, so a launch can start while the capability file cannot be read;
#: with ``--capability-file`` a missing file still ends a running chat.
CAPABILITY_ENV_VAR = "CODE4ME_RESEARCH_CAPABILITY"

#: Environment variable carrying the native agent run id. The ACP host entry
#: persists it, so the proxy can stamp ``agent_run_id`` even when the plugin did
#: not pass ``--agent-run-id`` on the command line.
AGENT_RUN_ID_ENV_VAR = "CODE4ME_RESEARCH_RUN_ID"

#: Environment variable carrying the content-free delivery status document path.
#: The ACP host entry persists it, so the proxy still reports local telemetry
#: loss even when the plugin did not pass ``--status-file`` on the command line.
STATUS_FILE_ENV_VAR = "CODE4ME_RESEARCH_STATUS_FILE"

#: Environment variable carrying the path of the plugin-owned inference
#: credential file (research inference gateway). The ACP host entry persists
#: it; the proxy reads the file at launch and injects the credential into the
#: agent child's environment only. The value never appears on a command line
#: or in a diagnostic line.
INFERENCE_CREDENTIAL_FILE_ENV_VAR = "CODE4ME_RESEARCH_INFERENCE_CREDENTIAL_FILE"
INFERENCE_CREDENTIAL_SCHEMA_VERSION = "1"
INFERENCE_CREDENTIAL_MAX_BYTES = 64 * 1024
_ENV_KEY_PATTERN = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")

#: Bounded window the proxy waits for a required capability to appear.
CAPABILITY_RETRY_SECONDS = 5.0
CAPABILITY_RETRY_INTERVAL_SECONDS = 0.1

__all__ = [
    "AGENT_RUN_ID_ENV_VAR",
    "CAPABILITY_ENV_VAR",
    "SPILL_DIR_ENV_VAR",
    "STATUS_FILE_ENV_VAR",
    "ProxyTerminated",
    "build_parser",
    "computed_policy_digest",
    "main",
    "policy_digest_mismatch",
    "resolve_agent_run_id",
    "resolve_capability",
    "resolve_capability_with_retry",
    "resolve_spill_dir",
    "resolve_status_file",
    "run_proxy",
    "write_status_document",
]


def build_parser() -> argparse.ArgumentParser:
    """Build the CLI parser."""
    parser = argparse.ArgumentParser(
        prog="telemetry-acp-proxy",
        description=(
            "Transparent ACP stdio telemetry proxy. stdout carries only protocol "
            "frames; diagnostics go to stderr."
        ),
    )
    parser.add_argument(
        "--agent-cmd",
        nargs=argparse.REMAINDER,
        required=True,
        metavar="ARG",
        help=(
            "Agent argv array (the first element is the digest-pinned executable). "
            "MUST BE LAST: every remaining argument, including vendor flags such as "
            "'--managed', belongs to the agent, so put all proxy flags before it."
        ),
    )
    parser.add_argument(
        "--agent-digest",
        required=True,
        help="Pinned SHA-256 of the agent artifact (with or without 'sha256:').",
    )
    parser.add_argument("--spool-endpoint", default=None, help="Local spool endpoint.")
    parser.add_argument(
        "--proxy-digest",
        default=None,
        help="Digest of this proxy runtime, carried in the spool payload.",
    )
    parser.add_argument(
        "--emitter-id",
        default=None,
        help=(
            "Canonical emitter id carried in the spool payload and on every "
            "event. Overrides the generated per-process default "
            f"('{EMITTER_ID_PREFIX}:<8 hex>')."
        ),
    )
    capability_group = parser.add_mutually_exclusive_group()
    capability_group.add_argument(
        "--capability",
        default=None,
        help="Opaque one-time local IPC capability for the spool.",
    )
    capability_group.add_argument(
        "--capability-file",
        default=None,
        metavar="PATH",
        help=(
            "Read the one-time capability from PATH without deleting it. Fallback "
            "only: the durable token is CODE4ME_RESEARCH_CAPABILITY in the entry "
            "env, used when PATH cannot be read (mutually exclusive with "
            "--capability)."
        ),
    )
    parser.add_argument(
        "--telemetry-policy",
        default=None,
        help="Path to a JSON telemetry policy (defaults to metadata-only).",
    )
    parser.add_argument(
        "--telemetry-policy-digest",
        default=None,
        help=(
            "Expected digest of the loaded --telemetry-policy. A mismatch with the "
            "policy document or its computed digest is a usage error (fail closed)."
        ),
    )
    parser.add_argument(
        "--adapter",
        default=None,
        help="Optional adapter name (for example 'codex-v1').",
    )
    parser.add_argument(
        "--compat-idempotent-initialize",
        action="store_true",
        help=(
            "Opt-in host compatibility: answer a repeated 'initialize' on the "
            "same connection from the cached handshake result instead of "
            "forwarding the duplicate to the agent (an IDE that recreates a "
            "session on a live process would otherwise trigger JSON-RPC -32603). "
            "Default off: the proxy stays byte-preserving."
        ),
    )
    parser.add_argument(
        "--allow-session-mode-changes",
        action="store_true",
        help=(
            "Forward host 'session/set_mode' requests to the agent. By default the "
            "proxy refuses them with a JSON-RPC error: a study arm's approval mode "
            "is fixed, and the IDE's mode picker must not bypass it."
        ),
    )
    parser.add_argument(
        "--workspace",
        default=None,
        metavar="DIR",
        help=(
            "Expected workspace root for this context-scoped ACP entry. When set, "
            "a host 'session/new' whose explicit 'cwd' is outside DIR is refused "
            "with a JSON-RPC error pointing the participant to the matching entry."
        ),
    )
    parser.add_argument(
        "--agent-run-id",
        default=None,
        help=(
            "Native agent run id for this activation, stamped as 'agent_run_id' "
            "on every canonical event. Falls back to CODE4ME_RESEARCH_RUN_ID in "
            "the entry environment."
        ),
    )
    parser.add_argument(
        "--status-file",
        default=None,
        metavar="PATH",
        help=(
            "Write a content-free JSON delivery status document (drop counters) "
            "to PATH. Falls back to CODE4ME_RESEARCH_STATUS_FILE in the entry "
            "environment. Best effort: a write failure never changes the exit "
            "code, and with no path configured nothing is written."
        ),
    )
    parser.add_argument(
        "--spill-dir",
        default=None,
        metavar="PATH",
        help=(
            "Plugin-owned directory (never created by the proxy) where telemetry "
            "the spool endpoint cannot be reached for is appended for a later "
            "import instead of being dropped. Falls back to "
            "CODE4ME_RESEARCH_SPILL_DIR in the entry environment."
        ),
    )
    parser.add_argument(
        "--inference-credential-file",
        default=None,
        metavar="PATH",
        help=(
            "Read the research inference gateway credential from the plugin-owned "
            "JSON file at PATH ({schema_version, credential_env_key, credential}) "
            "and set that one environment variable in the agent child only. Falls "
            "back to CODE4ME_RESEARCH_INFERENCE_CREDENTIAL_FILE in the entry "
            "environment. The credential never appears on a command line; a "
            "missing or malformed file is a usage error before launch."
        ),
    )
    parser.add_argument(
        "--agent-env",
        action="append",
        default=None,
        metavar="KEY=VALUE",
        help=(
            "Explicit environment override for the agent child (repeatable). "
            "Release-declared BYOA configuration reaches the child only through "
            "this flag; the rest of the environment stays allowlisted."
        ),
    )
    parser.add_argument(
        "--runtime-root",
        default=None,
        help="Optional root the agent artifact must stay inside.",
    )
    return parser


def _agent_environment(values: Optional[Sequence[str]]) -> tuple[dict[str, str], Optional[str]]:
    """Parse repeated ``KEY=VALUE`` overrides; a malformed pair is an error."""
    parsed: dict[str, str] = {}
    for item in values or []:
        key, separator, value = str(item).partition("=")
        key = key.strip()
        if not separator or not key:
            return {}, f"--agent-env must be KEY=VALUE, got {item!r}"
        parsed[key] = value
    return parsed, None


def _load_policy(
    path: Optional[str], *, sleep: Callable[[float], None] = time.sleep
) -> PrivacyPolicy:
    if path is None:
        return PrivacyPolicy.default()
    # The launch stops without its policy, so a file another process holds is
    # waited for longer than a read repeated during a chat (``shared_files``).
    text = shared_files.read_text(
        path, sleep=sleep, delays=shared_files.STARTUP_RETRY_DELAYS_SECONDS
    )
    return PrivacyPolicy.model_validate(json.loads(text))


def computed_policy_digest(policy: PrivacyPolicy) -> str:
    """Digest of the resolved policy fields.

    Mirrors the plugin's ``PrivacyPolicy.computedDigest`` (canonical JSON over
    the same five fields), so a registration can pin both the policy document
    and this independently recomputed value.
    """
    return canonical_hash(
        {
            "allowed": sorted(
                field_class.value for field_class in policy.allowed_field_classes
            ),
            "blocked": sorted(
                field_class.value for field_class in policy.blocked_field_classes
            ),
            "content_allowed": policy.content_allowed,
            "consent_active": policy.consent_active,
            "code_metadata_mode": policy.code_metadata_mode,
        }
    )


def policy_digest_mismatch(
    policy: PrivacyPolicy,
    expected_digest: Optional[str],
) -> Optional[str]:
    """Return a fail-closed error when [expected_digest] does not pin [policy].

    ``None`` means the expected digest matches the document and the recomputed
    policy; any other result is a usage error the caller must refuse.
    """
    if expected_digest is None:
        return None
    expected = normalize_digest(expected_digest)
    if not expected:
        return "--telemetry-policy-digest must not be blank"
    stored = policy.policy_digest
    if stored is None:
        return (
            "the telemetry policy document carries no policy_digest, so "
            f"--telemetry-policy-digest {expected_digest} cannot be verified"
        )
    if normalize_digest(stored) != expected:
        return (
            f"--telemetry-policy-digest {expected_digest} does not match the loaded "
            f"policy_digest {stored}"
        )
    computed = computed_policy_digest(policy)
    if computed != expected:
        return (
            f"--telemetry-policy-digest {expected_digest} does not match the computed "
            f"policy digest {computed}"
        )
    return None


def resolve_agent_run_id(
    agent_run_id: Optional[str],
    environment: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Resolve the native agent run id: ``--agent-run-id`` then the entry env.

    The flag wins; ``CODE4ME_RESEARCH_RUN_ID`` is the durable fallback the ACP
    host entry persists. A blank value on either side resolves to ``None`` so the
    proxy never stamps a blank run id.
    """
    if agent_run_id is not None:
        stripped = agent_run_id.strip()
        if stripped:
            return stripped
    source = os.environ if environment is None else environment
    token = source.get(AGENT_RUN_ID_ENV_VAR)
    if token is None:
        return None
    stripped = token.strip()
    return stripped or None


def resolve_status_file(
    status_file: Optional[str],
    environment: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Resolve the delivery status document path: ``--status-file`` then env.

    The flag wins; ``CODE4ME_RESEARCH_STATUS_FILE`` is the durable fallback the
    ACP host entry persists. A blank value on either side resolves to ``None`` so
    the proxy never writes to an empty path.
    """
    if status_file is not None:
        stripped = status_file.strip()
        if stripped:
            return stripped
    source = os.environ if environment is None else environment
    token = source.get(STATUS_FILE_ENV_VAR)
    if token is None:
        return None
    stripped = token.strip()
    return stripped or None


def resolve_inference_credential_file(
    credential_file: Optional[str],
    environment: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Resolve the credential file path: ``--inference-credential-file`` then env."""
    if credential_file is not None:
        stripped = credential_file.strip()
        if stripped:
            return stripped
    source = os.environ if environment is None else environment
    token = source.get(INFERENCE_CREDENTIAL_FILE_ENV_VAR)
    if token is None:
        return None
    stripped = token.strip()
    return stripped or None


@dataclass(frozen=True)
class InferenceCredential:
    """The one environment variable the agent child receives for the gateway."""

    env_key: str
    value: str


def load_inference_credential(
    path: str,
) -> tuple[Optional[InferenceCredential], Optional[str]]:
    """Read and validate the plugin-owned credential file (never deleted).

    The file is a JSON object ``{"schema_version": "1", "credential_env_key":
    <env var name>, "credential": <non-blank string>}``. Anything else is a
    usage error: the proxy fails closed instead of launching an agent that
    would fall back to the participant's own provider configuration.
    """
    try:
        raw = shared_files.read_bytes(path)
    except OSError as error:
        return None, f"proxy: cannot read inference credential file {path}: {error}"
    if len(raw) > INFERENCE_CREDENTIAL_MAX_BYTES:
        return None, "proxy: inference credential file is too large"
    try:
        document = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        return None, f"proxy: inference credential file is not valid JSON: {error}"
    if not isinstance(document, dict):
        return None, "proxy: inference credential file must hold a JSON object"
    if str(document.get("schema_version")) != INFERENCE_CREDENTIAL_SCHEMA_VERSION:
        return None, "proxy: inference credential file has an unsupported schema_version"
    env_key = document.get("credential_env_key")
    if not isinstance(env_key, str) or not _ENV_KEY_PATTERN.match(env_key):
        return None, "proxy: inference credential file names an invalid environment variable"
    value = document.get("credential")
    if not isinstance(value, str) or not value.strip():
        return None, "proxy: inference credential file holds no credential"
    if any(ord(char) < 32 or ord(char) == 127 for char in value):
        return None, "proxy: inference credential contains control characters"
    return InferenceCredential(env_key=env_key, value=value.strip()), None


def load_inference_credential_with_retry(
    path: str,
    *,
    timeout_seconds: float = CAPABILITY_RETRY_SECONDS,
    interval_seconds: float = CAPABILITY_RETRY_INTERVAL_SECONDS,
    sleep: Callable[[float], None] = time.sleep,
    monotonic: Callable[[], float] = time.monotonic,
) -> tuple[Optional[InferenceCredential], Optional[str]]:
    """Load the credential, briefly retrying an unreadable file.

    The plugin replaces the file atomically on every manifest refresh, so a
    launch can race a rewrite; a short bounded window absorbs that without
    ever launching the agent unconfigured.
    """
    credential, error = load_inference_credential(path)
    if credential is not None:
        return credential, None
    deadline = monotonic() + timeout_seconds
    while monotonic() < deadline:
        sleep(interval_seconds)
        credential, error = load_inference_credential(path)
        if credential is not None:
            return credential, None
    return None, error


def _carried_drop_counters(status_file: Optional[str]) -> dict[str, int]:
    """The previous status document's drop counters, or nothing (best effort)."""
    if status_file is None:
        return {}
    try:
        data = json.loads(shared_files.read_text(status_file))
    except Exception:
        return {}
    if not isinstance(data, Mapping):
        return {}
    carried = {}
    for key in ("dropped_full", "dropped_error", "dropped_shutdown", "spilled"):
        value = data.get(key)
        if isinstance(value, int) and not isinstance(value, bool) and value > 0:
            carried[key] = value
    return carried


def _coalesce_delivery_batches(batches: Sequence[DeliveryBatch]) -> DeliveryBatch:
    """Merge already-queued batches into one local-spool HTTP POST."""
    first = batches[0]
    return DeliveryBatch(
        events=tuple(event for batch in batches for event in batch.events),
        direction=first.direction,
        session_id=first.session_id,
        priority=any(batch.priority for batch in batches),
        answered=first.answered,
    )


def _delivery_batch_bytes(batch: DeliveryBatch) -> int:
    """Serialized JSON byte size of ``batch`` for enforcing IPC body limits."""
    total = 64  # envelope overhead
    for event in batch.events:
        body = event.to_dict() if hasattr(event, "to_dict") else event
        total += len(json.dumps(body, separators=(",", ":")).encode("utf-8")) + 1
    return total


def _compose_interceptors(interceptors: Sequence[InterceptCallback]) -> InterceptCallback:
    """Run every interceptor on each chunk; the first replacement wins.

    Each interceptor keeps its own frame-boundary accounting, so all of them
    must see every chunk even when an earlier one already answered it.
    """

    def intercept(direction, chunk, frames, buffered_partial):
        replacement = None
        for candidate in interceptors:
            result = candidate(direction, chunk, frames, buffered_partial)
            if replacement is None and result is not None:
                replacement = result
        return replacement

    return intercept


def _zero_delivery_snapshot(spill: bool = False) -> dict[str, Any]:
    """The startup status document: a fresh, all-zero delivery health snapshot.

    ``spill`` adds the ``spilled`` counter (only with ``--spill-dir``).
    """
    snapshot: dict[str, Any] = {
        "capacity": DEFAULT_CAPACITY,
        "enqueued": 0,
        "delivered": 0,
        "dropped_full": 0,
        "dropped_error": 0,
        "dropped_shutdown": 0,
        "dropped": 0,
        "pending": 0,
        "closed": False,
        "worker_alive": False,
        "healthy": True,
    }
    if spill:
        snapshot["spilled"] = 0
    return snapshot


def write_status_document(
    path: str,
    snapshot: Mapping[str, Any],
    diagnostics: Callable[[str], None],
) -> None:
    """Atomically write the content-free delivery status document (best effort).

    The document is canonical JSON (sorted keys, compact separators) of the
    delivery snapshot: numeric counters and booleans only, never a payload, event
    id, path, or capability. It is staged to a uniquely named temporary file in
    the destination directory and replaced into place, so a reader never observes
    a partial document and concurrent proxies sharing one ``--status-file`` never
    stage through — and delete — each other's temporary file. The temporary file
    is always removed. On Windows a replace that collides with another proxy
    reading or replacing the same file (a sharing violation) is retried briefly
    (``shared_files``). Any write failure is logged and swallowed so it can never
    change the proxy's exit code.
    """
    target = os.path.abspath(path)
    parent = os.path.dirname(target)
    temporary: Optional[str] = None
    try:
        document = json.dumps(dict(snapshot), sort_keys=True, separators=(",", ":"))
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            dir=parent,
            prefix=f"{os.path.basename(target)}.",
            suffix=".tmp",
            delete=False,
        ) as stream:
            temporary = stream.name
            stream.write(document)
        shared_files.replace(temporary, target)
        temporary = None
    except Exception as error:
        diagnostics(f"proxy: cannot write status file {path}: {error}")
    finally:
        if temporary is not None:
            try:
                os.unlink(temporary)
            except OSError:
                pass


def _capability_from_environment(
    environment: Optional[Mapping[str, str]] = None,
) -> Optional[str]:
    """Return the non-blank capability carried by the host entry env, if any."""
    source = os.environ if environment is None else environment
    token = source.get(CAPABILITY_ENV_VAR)
    if token is None:
        return None
    stripped = token.strip()
    return stripped or None


def resolve_capability(
    capability: Optional[str],
    capability_file: Optional[str],
    environment: Optional[Mapping[str, str]] = None,
) -> tuple[Optional[str], Optional[str]]:
    """Resolve the one-time capability.

    Resolution order:

    1. ``--capability`` is returned unchanged;
    2. ``--capability-file`` is read **without deleting it**: the plugin owns the
       file, rewrites it on every activation, and removes it only on teardown, so
       repeated proxy launches read the same valid token;
    3. ``CODE4ME_RESEARCH_CAPABILITY`` from the environment (the ACP host entry
       persists it), so a launch can start while the file cannot be read. With
       ``--capability-file`` the running proxy also treats a removed or rewritten
       file as the end of its session (``stale_session_guard``).

    Returns ``(token, error_message)``; exactly one is ``None`` (both are
    ``None`` when no capability was requested at all).
    """
    if capability is not None:
        return capability, None
    if capability_file is None:
        return _capability_from_environment(environment), None
    try:
        token = shared_files.read_text(capability_file).strip()
    except OSError as error:
        file_error = f"proxy: cannot read capability file {capability_file}: {error}"
    else:
        if token:
            return token, None
        file_error = "proxy: capability file is empty"
    env_token = _capability_from_environment(environment)
    if env_token is not None:
        return env_token, None
    return None, file_error


def resolve_capability_with_retry(
    capability: Optional[str],
    capability_file: Optional[str],
    *,
    required: bool,
    environment: Optional[Mapping[str, str]] = None,
    timeout_seconds: float = CAPABILITY_RETRY_SECONDS,
    interval_seconds: float = CAPABILITY_RETRY_INTERVAL_SECONDS,
    sleep: Callable[[float], None] = time.sleep,
    monotonic: Callable[[], float] = time.monotonic,
) -> tuple[Optional[str], Optional[str]]:
    """Resolve the capability, briefly retrying while a required token is absent.

    A launch can race activation: the plugin persists the ACP entry immediately
    while the capability becomes readable a moment later. When the token is
    required ([required]) but still unresolvable, wait for a short bounded window
    so the launch succeeds instead of exiting non-zero.
    """
    token, error = resolve_capability(capability, capability_file, environment)
    if token is not None or not required:
        return token, error
    deadline = monotonic() + timeout_seconds
    while monotonic() < deadline:
        sleep(interval_seconds)
        token, error = resolve_capability(capability, capability_file, environment)
        if token is not None:
            return token, None
    return token, error


def _deliver(
    events: Sequence,
    spool: Optional[LocalSpoolClient],
    diagnostics,
) -> Optional[SpoolSendResult]:
    if spool is None or not events:
        return None
    result = spool.send(events)
    if not result.ok:
        diagnostics(
            f"proxy: dropped {result.dropped} canonical event(s): {result.error}"
        )
    return result


class SpoolDeliveryLost(RuntimeError):
    """A queued delivery the spool did not store in full."""


def _deliver_queued(events: Sequence, spool: Optional[LocalSpoolClient], diagnostics) -> None:
    """The delivery queue's step. A send that stored only part of the events (the
    spool unreachable, events refused) raises, so the queue counts the loss as
    ``dropped_error`` instead of a delivery."""
    result = _deliver(events, spool, diagnostics)
    if result is not None and not result.ok:
        raise SpoolDeliveryLost(
            f"{result.dropped} event(s) not stored: {result.error or 'refused by the spool'}"
        )


class _SpoolReachability:
    """Whether the spool endpoint was unreachable at its last answer (``--spill-dir`` only).

    Once a send could not reach it, later batches make one quick attempt each
    (no retry backoff) and are spilled on failure; the first send the spool
    answers restores normal delivery.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._unreachable = False

    @property
    def unreachable(self) -> bool:
        with self._lock:
            return self._unreachable

    def observe(self, result: SpoolSendResult, diagnostics) -> None:
        now_unreachable = bool(getattr(result, "unreachable", False))
        with self._lock:
            was = self._unreachable
            self._unreachable = now_unreachable
        if now_unreachable and not was:
            diagnostics(
                "proxy: the spool endpoint is unreachable; telemetry it cannot take "
                "is spilled for recovery, one attempt per batch until it answers"
            )
        elif was and not now_unreachable:
            diagnostics("proxy: the spool endpoint answers again; delivery resumes")


def _deliver_queued_spilling(
    events: Sequence,
    spool: LocalSpoolClient,
    diagnostics,
    reachability: _SpoolReachability,
    on_answer: Optional[Callable[[], None]] = None,
) -> None:
    """The delivery queue's step with ``--spill-dir``.

    Like :func:`_deliver_queued`, except that a send whose endpoint could not be
    reached raises :class:`DeliveryUnreachable` (the queue spills the batch)
    and that, while the endpoint is unreachable, a batch gets a single attempt.
    A send the spool answered (a 2xx or 4xx at any attempt; a 5xx is no answer)
    but did not store in full is a loss, as before, even when a later attempt
    could not reach it. ``on_answer`` (the queue's ``mark_answered``) is called
    for each attempt the spool answered, so a batch it answered for is never
    spilled.
    """
    if not events:
        return
    options: dict[str, Any] = {}
    if reachability.unreachable:
        options["max_attempts"] = 1
    if on_answer is not None:
        options["on_answer"] = on_answer
    result = spool.send(events, **options)
    reachability.observe(result, diagnostics)
    if result.ok:
        return
    if result.unreachable and not result.answered:
        raise DeliveryUnreachable(
            f"{result.dropped} event(s) not delivered: {result.error or 'spool unreachable'}"
        )
    diagnostics(f"proxy: dropped {result.dropped} canonical event(s): {result.error}")
    raise SpoolDeliveryLost(
        f"{result.dropped} event(s) not stored: {result.error or 'refused by the spool'}"
    )


def _send_direct(
    events: Sequence, spool: LocalSpoolClient, diagnostics
) -> Optional[SpoolSendResult]:
    """One attempt, no backoff; the result, or ``None`` when ``send`` itself raised."""
    try:
        return spool.send(events, max_attempts=1)
    except Exception as error:  # noqa: BLE001 - any failure falls back to the queue
        diagnostics(f"proxy: direct spool delivery failed ({error}); queueing instead")
        return None


def _deliver_now(events: Sequence, spool: LocalSpoolClient, diagnostics) -> bool:
    """Send [events] straight to the spool in one attempt; True once acknowledged.

    Neither the delivery queue nor retry backoff stands in the way: this is for
    a report that must land before the host kills the proxy. On any failure the
    caller queues the same events instead (the spool answers a resent event id
    as a ``duplicate``, so it is never stored twice).
    """
    if not events:
        return False
    result = _send_direct(events, spool, diagnostics)
    if result is None:
        return False
    if not result.ok:
        diagnostics("proxy: direct spool delivery failed; queueing instead")
    return result.ok


def _stamp_agent_run_id(event, agent_run_id: Optional[str]):
    """Return [event] carrying [agent_run_id] when it has none.

    Events are frozen: the stamp is an additive copy, never a mutation. An event
    that already names a run is authoritative and is left untouched, so the
    proxy never relabels another producer's attribution.
    """
    if agent_run_id is None or event.agent_run_id is not None:
        return event
    return event.model_copy(update={"agent_run_id": agent_run_id})


def _deliverable(events: Sequence, diagnostics) -> list:
    """Drop events the privacy gate blocked; they never reach the spool.

    The gate marks a blocked event with ``privacy.blocked`` and an empty
    payload. Enforcing the study policy here means a restrictive policy loses
    nothing that a server-side rejection would have discarded anyway, and no
    payload content is ever transported.
    """
    deliverable = [event for event in events if not event.privacy.blocked]
    blocked = len(events) - len(deliverable)
    if blocked:
        diagnostics(
            f"proxy: dropped {blocked} privacy-blocked observation(s) before the spool"
        )
    return deliverable


def _log_delivery(snapshot: Mapping[str, Any], diagnostics) -> None:
    """Emit the delivery queue's coverage/loss metrics to the stderr sink.

    Spilled units (``--spill-dir``) are reported on their own: they wait on disk
    for the plugin's import and are never part of the coverage loss.
    """
    if snapshot.get("dropped"):
        diagnostics(
            "proxy: telemetry coverage loss: "
            f"dropped={snapshot.get('dropped')} "
            f"(full={snapshot.get('dropped_full')}, "
            f"error={snapshot.get('dropped_error')}, "
            f"shutdown={snapshot.get('dropped_shutdown')})"
        )
    if snapshot.get("spilled"):
        diagnostics(
            "proxy: telemetry spilled for recovery (not lost): "
            f"spilled={snapshot.get('spilled')}"
        )
    spilled = f"spilled={snapshot.get('spilled')} " if "spilled" in snapshot else ""
    diagnostics(
        "proxy: telemetry delivery: "
        f"enqueued={snapshot.get('enqueued')} "
        f"delivered={snapshot.get('delivered')} "
        f"dropped={snapshot.get('dropped')} "
        f"{spilled}"
        f"pending={snapshot.get('pending')}"
    )


#: The signals that stop the proxy. SIGBREAK (Ctrl+Break) exists on Windows only.
TERMINATION_SIGNAL_NAMES = ("SIGTERM", "SIGINT", "SIGBREAK")


class ProxyTerminated(Exception):
    """A termination signal reached the proxy (raised by the handlers ``main`` installs)."""


class _MainThreadFlag:
    """A flag only the main thread and its signal handlers touch. Unlike
    ``threading.Event`` it takes no lock: a handler may set it while the main
    thread is setting it, which would deadlock on an Event's lock."""

    __slots__ = ("_value",)

    def __init__(self) -> None:
        self._value = False

    def set(self) -> None:
        self._value = True

    def clear(self) -> None:
        self._value = False

    def is_set(self) -> bool:
        return self._value


#: Set once the proxy's bounded shutdown has begun. From then on a termination
#: signal is ignored, so it cannot cut short the chat's end report or the final
#: flush. ``main`` clears it when it installs its handlers.
_SHUTDOWN_STARTED = _MainThreadFlag()

#: Set while the end report the host's stdin close triggered is in flight. A
#: termination signal arriving meanwhile is held in ``_HELD_SIGNAL`` and raised
#: once the report is sent: IntelliJ signals tens of milliseconds after closing
#: stdin, often before its spool has acknowledged the report.
_SIGNALS_HELD = _MainThreadFlag()
_HELD_SIGNAL: list[int] = []


@contextmanager
def _holding_termination_signals():
    """Hold termination signals for the block, then raise one that arrived meanwhile."""
    _HELD_SIGNAL.clear()
    _SIGNALS_HELD.set()
    try:
        yield
    finally:
        _SIGNALS_HELD.clear()
    if _HELD_SIGNAL and not _SHUTDOWN_STARTED.is_set():
        _SHUTDOWN_STARTED.set()
        raise ProxyTerminated(_HELD_SIGNAL.pop())


def _start_agent(process: Any, *, hold_signals: bool) -> None:
    """``process.start()``; with ``hold_signals``, a termination signal waits until it returns.

    On Windows the agent is created suspended and resumed once it is in its Job
    Object. A Ctrl+C or Ctrl+Break handled in between would raise
    :class:`ProxyTerminated` in the middle of that (``ProxyProcess.start`` then
    stops the suspended agent, and a stop inside the adoption would be reported
    as a failed launch). Held, the signal is raised once the agent runs in its
    job, and stops the proxy as before. A hard kill of the proxy in that
    window (TerminateProcess) cannot be caught; it remains a residual. On POSIX
    nothing is held, so the start behaves exactly as before.
    """
    if not hold_signals:
        process.start()
        return
    with _holding_termination_signals():
        process.start()


def _install_termination_handlers() -> dict[int, Any]:
    """Raise :class:`ProxyTerminated` in the main thread on SIGTERM/SIGINT/SIGBREAK.

    Only the first signal raises; a later one, or one arriving once the
    shutdown has begun, is ignored. Returns the handlers it replaced. Handlers
    can only be set from the main thread, so elsewhere (``run_proxy`` driven
    by tests) nothing is installed.
    """
    if threading.current_thread() is not threading.main_thread():
        return {}
    _SHUTDOWN_STARTED.clear()
    _SIGNALS_HELD.clear()

    def _terminate(signum, _frame) -> None:
        if _SHUTDOWN_STARTED.is_set():
            return
        if _SIGNALS_HELD.is_set():
            _HELD_SIGNAL[:] = [signum]
            return
        _SHUTDOWN_STARTED.set()
        raise ProxyTerminated(signum)

    previous: dict[int, Any] = {}
    for name in TERMINATION_SIGNAL_NAMES:
        signum = getattr(signal, name, None)
        if signum is None:
            continue
        previous[signum] = signal.getsignal(signum)
        signal.signal(signum, _terminate)
    return previous


def _restore_signal_handlers(previous: Mapping[int, Any]) -> None:
    """Put back the handlers :func:`_install_termination_handlers` replaced."""
    for signum, handler in previous.items():
        if handler is not None:
            signal.signal(signum, handler)


def _end_reason(
    *, terminated: bool, stale: bool, forwarded: Optional[ForwardResult]
) -> str:
    """Why the chat's process ended (one of ``chat_lifecycle.PROXY_END_REASONS``)."""
    if terminated:
        return END_REASON_SIGNAL_TERMINATED
    if stale:
        return END_REASON_SESSION_STALE
    if forwarded is not None and forwarded.closed_first is AcpDirection.AGENT_TO_HOST:
        return END_REASON_AGENT_EXITED
    return END_REASON_HOST_CLOSED


def run_proxy(
    *,
    agent_cmd: Sequence[str],
    agent_digest: str,
    spool_endpoint: Optional[str] = None,
    capability: Optional[str] = None,
    capability_file: Optional[str] = None,
    policy: Optional[PrivacyPolicy] = None,
    policy_digest: Optional[str] = None,
    adapter_name: Optional[str] = None,
    runtime_root: Optional[str] = None,
    proxy_digest: str = "",
    emitter_id: Optional[str] = None,
    agent_run_id: Optional[str] = None,
    status_file: Optional[str] = None,
    spill_dir: Optional[str] = None,
    agent_env: Optional[Mapping[str, str]] = None,
    compat_idempotent_initialize: bool = False,
    allow_session_mode_changes: bool = False,
    workspace: Optional[str] = None,
    inference_credential: Optional[InferenceCredential] = None,
    host_read=None,
    host_write=None,
    diagnostics=None,
) -> int:
    """Run one proxy session; returns a documented exit code.

    ``policy`` is the frozen study policy; ``policy_digest`` is the digest the
    registration declared for it. A mismatch between the two (or with the
    policy's own recomputed fields) is a usage error before anything is
    forwarded or spooled.

    ``emitter_id`` is the process's canonical emitter identity. When omitted, a
    fresh ``acp-proxy:<8 hex>`` id is generated once per process: the sequence
    allocator restarts at 1 on every launch, so a constant id would collide on
    the server's ``(research_session_id, emitter_id, emitter_sequence)`` unique
    constraint across the one-process-per-chat proxy fleet.

    ``agent_run_id`` is the native run minted for this activation. When set, it
    is stamped centrally on every canonical event (normalized and proxy-owned
    lifecycle) that does not already carry one, immediately before delivery.

    ``status_file`` is the plugin-owned content-free delivery status document.
    When set, an all-zero snapshot is written at startup, the snapshot is
    refreshed after every dispatch so drops surface promptly, and the final
    snapshot is written after shutdown flushing. Every write is best effort and
    can never change the returned exit code.

    ``spill_dir`` is the plugin-owned spill directory (``spill``): with a spool,
    a batch whose endpoint could not be reached, the chat's end report when it
    cannot be sent directly, and whatever the shutdown flush leaves are written
    there instead of being dropped, and counted as ``spilled``.

    ``compat_idempotent_initialize`` enables the opt-in host compatibility mode:
    a repeated ``initialize`` on the same connection is answered from the cached
    handshake result instead of being forwarded to the agent. The default
    (``False``) keeps the proxy byte-preserving.

    ``allow_session_mode_changes`` forwards host ``session/set_mode`` requests.
    By default they are refused with a JSON-RPC error (see
    :mod:`session_mode_guard`): the study fixes the approval mode.
    """
    # The host's stdin is read unbuffered (one read call, the same bytes): a pump
    # blocked in BufferedReader.read1 holds the reader's lock, and a proxy stopped
    # by a signal exits while that pump still waits, so interpreter shutdown
    # could not close stdin and would abort.
    host_read = (
        host_read
        if host_read is not None
        else getattr(sys.stdin.buffer, "raw", sys.stdin.buffer)
    )
    host_write = host_write if host_write is not None else sys.stdout.buffer
    diag = diagnostics or (lambda message: print(message, file=sys.stderr))
    emitter_id = emitter_id or generate_emitter_id()
    policy = policy or PrivacyPolicy.default()

    if not agent_cmd:
        diag("proxy: agent command is empty")
        return EXIT_USAGE

    digest_error = policy_digest_mismatch(policy, policy_digest)
    if digest_error is not None:
        diag(f"proxy: {digest_error}")
        return EXIT_USAGE

    try:
        artifact = verify_artifact(agent_cmd[0], agent_digest, root=runtime_root)
    except (UnsafeAgentPathError, ArtifactVerificationError) as error:
        diag(f"proxy: refusing to launch: {error}")
        return EXIT_ARTIFACT

    if spool_endpoint is not None and not capability:
        diag("proxy: --capability is required with --spool-endpoint")
        return EXIT_USAGE

    try:
        adapter = get_adapter(adapter_name)
    except KeyError as error:
        # The id is advisory and an adapter only enriches generic events, so
        # an id this proxy does not know (a release typed its own) keeps the
        # chat running on generic normalization rather than refusing it.
        diag(f"proxy: {error}; using generic normalization")
        adapter = None

    # The agent child's environment: the allowlisted inheritance plus the
    # release-declared overrides plus, for a gateway-bound agent, the one
    # credential variable read from the plugin-owned file. The credential is
    # never an --agent-env value (argv is world-readable), so a collision means
    # a misconfigured launch and fails closed.
    child_overrides: dict[str, str] = dict(agent_env or {})
    if inference_credential is not None:
        if inference_credential.env_key in child_overrides:
            diag(
                "proxy: --agent-env must not set the inference credential variable "
                f"{inference_credential.env_key}"
            )
            return EXIT_USAGE
        child_overrides[inference_credential.env_key] = inference_credential.value

    # One startup line records the selected adapter and the policy digest; it
    # never carries payload content. BYOA env keys are non-secret names; the
    # credential variable is logged by name only.
    diag(
        "proxy: telemetry policy active: "
        f"adapter={adapter_name if adapter is not None else 'generic'} "
        f"policy_digest={policy.policy_digest or 'default'} "
        f"agent_env={sorted((agent_env or {}).keys())} "
        f"inference_credential_env={inference_credential.env_key if inference_credential else 'none'}"
    )
    gate = PrivacyGate(policy)
    # One allocator for the whole process: normalized events and proxy-owned
    # lifecycle events (parse failures, agent crashes) must never reuse a
    # sequence for the same emitter.
    allocator = SequenceAllocator()
    normalizer = ProxyNormalizer(
        adapter=adapter, emitter_id=emitter_id, allocator=allocator
    )
    # Production observer: bounded records, no transcript capture. Raw parsed
    # payloads are released after the callback normalizes them.
    observer = Observer()
    spool: Optional[LocalSpoolClient] = None
    if spool_endpoint is not None:
        spool = LocalSpoolClient(
            spool_endpoint,
            capability,
            proxy_digest=proxy_digest,
            emitter_id=emitter_id,
            diagnostics=diag,
        )
    # Telemetry the spool cannot be reached for is spilled to the plugin's
    # inbox instead of dropped: the same privacy-filtered events, never the
    # capability. Only with a spool, and only into an existing directory.
    spiller: Optional[SpillWriter] = None
    if spool is not None and spill_dir is not None:
        spiller = SpillWriter(
            spill_dir,
            emitter_id=emitter_id,
            agent_run_id=agent_run_id,
            policy_digest=policy.policy_digest,
            proxy_digest=proxy_digest,
            diagnostics=diag,
        )
    reachability = _SpoolReachability()

    # One bounded worker performs the spool I/O so the forwarding pump never
    # waits on the network. Its consumer calls the existing `_deliver` path.
    delivery: Optional[DeliveryQueue[DeliveryBatch]] = None

    def current_status() -> Mapping[str, Any]:
        """The live delivery snapshot, or an all-zero one before the queue exists."""
        if delivery is not None:
            return delivery.snapshot()
        return _zero_delivery_snapshot(spill=spiller is not None)

    # One proxy process runs per chat, all writing the same per-enrollment
    # document: carry the previous process's drop counters forward, or every
    # new chat resets the loss the plugin reports to zero.
    carried_drops = _carried_drop_counters(status_file)

    # Throttle non-loss status file writes during streaming bursts so the
    # forwarding pump does not create/rename a temp file on every streamed chunk.
    # Startup, shutdown, and any increase in dropped/spilled counters always write immediately.
    _status_lock = threading.Lock()
    _last_status_write = [0.0]
    _last_loss_sig: list[tuple[int, int]] = [(-1, -1)]

    def write_status(
        snapshot: Optional[Mapping[str, Any]] = None, *, force: bool = True
    ) -> None:
        """Best-effort refresh of the content-free delivery status document."""
        if status_file is None:
            return
        document = dict(current_status() if snapshot is None else snapshot)
        if carried_drops:
            for key, value in carried_drops.items():
                if key == "spilled" and key not in document:
                    continue  # only a spilling proxy reports the counter
                document[key] = int(document.get(key, 0)) + value
            document["dropped"] = (
                document["dropped_full"] + document["dropped_error"] + document["dropped_shutdown"]
            )
            document["healthy"] = document["dropped"] == 0
        loss_sig = (int(document.get("dropped", 0)), int(document.get("spilled", 0)))
        now_mono = time.monotonic()
        with _status_lock:
            if (
                not force
                and loss_sig == _last_loss_sig[0]
                and (now_mono - _last_status_write[0]) < 0.25
            ):
                return
            _last_status_write[0] = now_mono
            _last_loss_sig[0] = loss_sig
        write_status_document(status_file, document, diag)

    def deliverable(events: Sequence) -> list:
        """Stamp the activation's run id, then drop privacy-blocked events.

        This is the single outbound seam for both normalized ACP events and
        proxy-owned lifecycle events (parse failures, agent crashes), so a
        run-scoped activation can never leak an unstamped event.
        """
        return _deliverable(
            [_stamp_agent_run_id(event, agent_run_id) for event in events], diag
        )

    def dispatch(observed: ObservedAcpMessageV1, events: Sequence) -> None:
        """Route normalized, privacy-gated events off the forwarding thread."""
        if not events or delivery is None:
            return
        session_id = next(
            (
                event.payload.get(SESSION_ID_KEY)
                for event in events
                if SESSION_ID_KEY in event.payload
            ),
            None,
        )
        delivery.enqueue(
            DeliveryBatch(
                events=tuple(events),
                direction=observed.direction.value,
                session_id=session_id,
            )
        )
        write_status(force=False)

    def handle(observed: ObservedAcpMessageV1) -> None:
        if not observed.ok:
            error_kind = (observed.parse_error or "unknown").split(":", 1)[0]
            event = gate.parse_failed(
                observed,
                parse_error_kind=error_kind,
                occurred_at=observed.receive_wall_time,
                emitter_id=emitter_id,
                allocator=allocator,
            )
            dispatch(observed, deliverable([event]))
            diag(f"proxy: malformed protocol frame ({observed.error_code})")
            return
        events = [gate.filter(event) for event in normalizer.normalize_observed(observed)]
        dispatch(observed, deliverable(events))

    observer.on_observation = handle

    # The status document exists from startup with dropped=0, so the plugin can
    # read health immediately instead of treating an absent file as a loss.
    write_status()

    process = ProxyProcess(
        [str(artifact), *list(agent_cmd[1:])],
        env_overrides=child_overrides,
        # Only a launch without a gateway credential may inherit the provider
        # settings a participant opted in: a study-funded (gateway-bound) agent
        # never does, since they could point it past the metered gateway.
        provider_env=inference_credential is None,
    )
    try:
        _start_agent(process, hold_signals=os.name == "nt")
    except OSError as error:
        diag(f"proxy: failed to launch agent: {error}")
        return EXIT_ARTIFACT

    # Built below with the interceptors; the spill reads it at each write.
    stale_guard: Optional[StaleSessionGuard] = None
    if spool is not None and spiller is None:
        delivery = DeliveryQueue(
            lambda batch: _deliver_queued(list(batch.events), spool, diag),
            diagnostics=diag,
            coalesce=_coalesce_delivery_batches,
            item_size=_delivery_batch_bytes,
        )
    elif spool is not None and spiller is not None:
        writer = spiller

        def answered() -> None:
            if delivery is not None:
                delivery.mark_answered()

        def spill_batches(batches: list) -> Any:
            # Every spill goes through here: a single batch, the shutdown
            # leftovers, the end and crash reports. A chat whose session the
            # plugin tore down (capability file gone, emptied or replaced)
            # spills nothing: written as none, so the queue counts it dropped as
            # before. After an IDE crash the file is still there and it spills.
            if stale_guard is not None and stale_guard.check_now():
                return [False] * len(batches)
            # The end report first among the leftovers, so the cap cannot drop it.
            return writer.write(
                [batch.events for batch in batches],
                priority=[batch.priority for batch in batches],
            )

        delivery = DeliveryQueue(
            lambda batch: _deliver_queued_spilling(
                list(batch.events), spool, diag, reachability, on_answer=answered
            ),
            diagnostics=diag,
            spill=spill_batches,
            coalesce=_coalesce_delivery_batches,
            item_size=_delivery_batch_bytes,
        )

    # The opt-in compatibility mode answers a repeated `initialize` on this
    # connection from the cached handshake result; the default path constructs
    # no interceptor and stays byte-preserving.
    interceptors: list[InterceptCallback] = []
    stopped_for_stale = threading.Event()
    if capability_file is not None and capability:

        def _stop_stale_agent() -> None:
            diag("proxy: the research session for this chat has ended; its requests are refused and the agent is stopped")

            def _stop() -> None:
                if process.returncode is None:
                    stopped_for_stale.set()
                process.terminate()

            # Shortly after, so the refusal reaches the host before the agent's
            # side closes: nothing the agent does from now on can be observed.
            stopper = threading.Timer(STALE_AGENT_STOP_DELAY_SECONDS, _stop)
            stopper.daemon = True
            stopper.start()

        stale_guard = StaleSessionGuard(capability_file, capability, on_stale=_stop_stale_agent)
        # First: a stale chat is refused even where another interceptor would answer.
        interceptors.append(stale_guard.intercept)
    if compat_idempotent_initialize:
        replay = InitializeReplay(
            on_replay=lambda: diag(
                "proxy: answered repeated initialize from the cached handshake"
            )
        )
        interceptors.append(replay.intercept)
    if not allow_session_mode_changes:
        guard = SessionModeGuard(
            on_refusal=lambda: diag(
                "proxy: refused a session/set_mode request; the study fixes the approval mode"
            )
        )
        interceptors.append(guard.intercept)
    if workspace:
        ws_guard = WorkspaceGuard(
            workspace,
            on_mismatch=lambda: diag(
                "proxy: refused a session/new request whose cwd belongs to another project window"
            ),
        )
        interceptors.append(ws_guard.intercept)
    intercept: Optional[InterceptCallback] = (
        _compose_interceptors(interceptors) if interceptors else None
    )

    forwarder = AcpForwarder(observer=observer, diagnostics=diag, intercept=intercept)
    watch_stop = threading.Event()
    if stale_guard is not None:
        # Between host frames too: a session torn down mid-turn stops the agent.
        guard = stale_guard

        def _watch_session() -> None:
            while not watch_stop.wait(STALE_SESSION_POLL_SECONDS):
                if guard.check_now():
                    return

        threading.Thread(target=_watch_session, name="proxy-stale-session-watch", daemon=True).start()
    forwarded: Optional[ForwardResult] = None
    terminated = False
    # The chat's end report once built; emptied once it has reached the spool.
    end_events: Optional[list] = None
    # The spool answered the end report's direct send (a 2xx or 4xx): queued
    # again at shutdown, it is never spilled.
    end_answered = False

    def report_end_directly(events: list) -> bool:
        """Send the chat's end report straight to the spool in one attempt; True
        once acknowledged. With ``--spill-dir`` a report the spool could not be
        reached for is spilled at once (the proxy may be killed any moment) and
        counts as sent; anything else falls back to the queue as before, and a
        report the spool answered is queued as answered, so it is never
        spilled."""
        nonlocal end_answered
        if spool is None:
            return False
        if spiller is None or delivery is None:
            return _deliver_now(events, spool, diag)
        if not events:
            return False
        result = _send_direct(events, spool, diag)
        if result is None:
            return False
        reachability.observe(result, diag)
        if result.ok:
            return True
        if result.answered:
            end_answered = True
        elif result.unreachable and delivery.spill_now(
            DeliveryBatch(
                events=tuple(events), session_id=normalizer.current_session_id, priority=True
            )
        ):
            diag("proxy: the spool is unreachable; the chat's end report was spilled for recovery")
            return True
        diag("proxy: direct spool delivery failed; queueing instead")
        return False

    def chat_end_events() -> list:
        """How the chat ended, as of now: its privacy-gated end event."""
        ended = interaction_ended_event(
            _end_reason(
                terminated=terminated,
                stale=stale_guard is not None and stale_guard.stale,
                forwarded=forwarded,
            ),
            occurred_at=datetime.now(timezone.utc),
            session_id=normalizer.current_session_id,
            emitter_id=emitter_id,
            allocator=allocator,
        )
        return deliverable([gate.filter(ended)])

    def report_host_closed() -> None:
        """The host closed the chat's stdin: report the end straight away. IntelliJ
        kills the proxy tens of milliseconds later, long before the agent exits;
        its SIGTERM waits until the report is sent."""
        nonlocal end_events
        if spool is None or end_events is not None:
            return
        with _holding_termination_signals():
            end_events = chat_end_events()
            if report_end_directly(end_events):
                end_events = []

    try:
        forwarded = forwarder.run(
            host_read,
            host_write,
            process.stdout,
            process.stdin,
            terminate_agent=process.terminate,
            on_host_closed=report_host_closed,
            # Windows: from the agent's stdin EOF on, a killed proxy must not
            # kill the agent mid-save (POSIX: its own session outlives the proxy).
            before_agent_stdin_close=process.hand_tree_to_agent,
        )
    except ProxyTerminated:
        # The host follows SIGTERM with SIGKILL within milliseconds, while the
        # agent can take seconds to stop: report the chat's end first, straight
        # to the spool rather than behind queued batches. Then stop the agent
        # (the signal never reaches it: its own process group) and shut down
        # like any other run so the rest of the telemetry is flushed.
        terminated = True
        # Unless the host closed the chat first and its end is already reported.
        if spool is not None and end_events is None:
            end_events = chat_end_events()
            if report_end_directly(end_events):
                end_events = []
        diag("proxy: received a termination signal; stopping the agent")
        process.terminate()
    _SHUTDOWN_STARTED.set()
    watch_stop.set()

    # Shutdown: report how the chat ended unless that already reached the spool
    # (a failed direct report is queued as is), flush queued telemetry within a
    # bounded window, then report exactly what was delivered and what was lost.
    final: Optional[Mapping[str, Any]] = None
    if delivery is not None:
        if end_events is None:
            end_events = chat_end_events()
        if end_events:
            delivery.enqueue(
                DeliveryBatch(
                    events=tuple(end_events),
                    session_id=normalizer.current_session_id,
                    priority=True,
                    answered=end_answered,
                )
            )
        final = delivery.close(timeout=DEFAULT_CLOSE_TIMEOUT_SECONDS)
        write_status(final)

    # The delivery summary comes last, so it counts a spilled crash report too
    # (and is still logged when waiting for the agent fails).
    try:
        return_code = (
            process.wait(timeout=5)
            if process.state != ProxyState.STOPPED
            else process.returncode
        )

        malformed = observer.malformed_count > 0
        # Stopping the agent because its session ended, or because the proxy was
        # told to stop, is not a crash; an agent that failed on its own still is.
        crashed = (
            return_code is not None
            and return_code != 0
            and not stopped_for_stale.is_set()
            and not terminated
        )
        if crashed:
            event = agent_crashed_event(
                occurred_at=datetime.now(timezone.utc),
                exit_status=return_code,
                emitter_id=emitter_id,
                allocator=allocator,
            )
            crash_events = deliverable([gate.filter(event)])
            if spiller is not None and spool is not None and delivery is not None and crash_events:
                try:
                    _deliver_queued_spilling(crash_events, spool, diag, reachability)
                except DeliveryUnreachable:
                    if delivery.spill_now(DeliveryBatch(events=tuple(crash_events), priority=True)):
                        diag("proxy: the spool is unreachable; the agent crash report was spilled for recovery")
                        final = delivery.snapshot()
                        write_status(final)
                except SpoolDeliveryLost:
                    pass  # reported as dropped, exactly like _deliver
            else:
                _deliver(crash_events, spool, diag)
    finally:
        if final is not None:
            _log_delivery(final, diag)
    if crashed:
        diag(f"proxy: agent exited unexpectedly with status {return_code}")
        return EXIT_AGENT_CRASH
    if stale_guard is not None and stale_guard.stale:
        return EXIT_SPOOL_REJECTED
    if malformed:
        return EXIT_PARSE_FAILURE
    return EXIT_OK


def main(argv: Optional[Sequence[str]] = None) -> int:
    """Parse ``argv`` and run the proxy.

    For the run, SIGTERM and SIGINT (and SIGBREAK on Windows) raise
    :class:`ProxyTerminated`: during forwarding ``run_proxy`` reports how the
    chat ended, then stops the agent and flushes telemetry. The previous handlers
    are restored afterwards.
    """
    previous = _install_termination_handlers()
    try:
        return _run_cli(argv)
    except ProxyTerminated:
        # A signal outside forwarding (in practice before it began, while the
        # proxy was starting): there is no chat end to report.
        return EXIT_OK
    finally:
        _restore_signal_handlers(previous)


def _run_cli(argv: Optional[Sequence[str]]) -> int:
    """Parse ``argv`` and run the proxy (``main`` without the signal handling)."""
    args = build_parser().parse_args(argv)
    try:
        policy = _load_policy(args.telemetry_policy)
    except (OSError, json.JSONDecodeError, ValueError) as error:
        print(f"proxy: invalid telemetry policy: {error}", file=sys.stderr)
        return EXIT_USAGE
    capability, capability_error = resolve_capability_with_retry(
        args.capability,
        args.capability_file,
        required=args.spool_endpoint is not None,
    )
    if capability_error is not None:
        print(capability_error, file=sys.stderr)
        return EXIT_USAGE
    if not args.agent_cmd:
        print("proxy: --agent-cmd requires at least one agent argument", file=sys.stderr)
        return EXIT_USAGE
    agent_env, agent_env_error = _agent_environment(args.agent_env)
    if agent_env_error is not None:
        print(f"proxy: {agent_env_error}", file=sys.stderr)
        return EXIT_USAGE
    agent_run_id = resolve_agent_run_id(args.agent_run_id)
    status_file = resolve_status_file(args.status_file)
    spill_dir = resolve_spill_dir(args.spill_dir)
    inference_credential: Optional[InferenceCredential] = None
    credential_file = resolve_inference_credential_file(args.inference_credential_file)
    if credential_file is not None:
        inference_credential, credential_error = load_inference_credential_with_retry(
            credential_file
        )
        if credential_error is not None:
            print(credential_error, file=sys.stderr)
            return EXIT_USAGE
    return run_proxy(
        agent_cmd=args.agent_cmd,
        agent_digest=args.agent_digest,
        spool_endpoint=args.spool_endpoint,
        capability=capability,
        capability_file=args.capability_file,
        policy=policy,
        policy_digest=args.telemetry_policy_digest,
        adapter_name=args.adapter,
        runtime_root=args.runtime_root,
        proxy_digest=args.proxy_digest or "",
        # An explicit --emitter-id always wins; otherwise run_proxy mints one.
        emitter_id=args.emitter_id,
        # --agent-run-id wins; CODE4ME_RESEARCH_RUN_ID is the entry-env fallback.
        agent_run_id=agent_run_id,
        # --status-file wins; CODE4ME_RESEARCH_STATUS_FILE is the entry-env fallback.
        status_file=status_file,
        # --spill-dir wins; CODE4ME_RESEARCH_SPILL_DIR is the entry-env fallback.
        spill_dir=spill_dir,
        agent_env=agent_env,
        compat_idempotent_initialize=args.compat_idempotent_initialize,
        allow_session_mode_changes=args.allow_session_mode_changes,
        workspace=args.workspace,
        # --inference-credential-file wins; CODE4ME_RESEARCH_INFERENCE_CREDENTIAL_FILE
        # is the entry-env fallback. The value reaches the agent child only.
        inference_credential=inference_credential,
    )


if __name__ == "__main__":  # pragma: no cover - CLI entry point
    raise SystemExit(main())
