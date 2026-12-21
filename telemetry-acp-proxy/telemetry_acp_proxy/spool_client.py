"""Local authenticated spool client.

The proxy only ever hands **canonical, privacy-filtered events** to the
plugin-owned spool. It never buffers raw ACP frames: if the receiver is
unavailable, bounded retry/backoff is attempted and then the batch is dropped
with explicit accounting (a diagnostic + counts), never queued indefinitely.

Delivery is *acknowledged*: an event id counts as delivered only when the spool
response lists it under ``accepted`` or ``duplicate``. A timeout, a non-2xx
status, or a malformed/missing acknowledgement is retryable and deletes nothing.

A send whose last attempt could not reach the endpoint at all (connection
refused or reset, a timeout: :func:`is_transport_failure`) is marked
``unreachable``. Only such a batch may be spilled to disk for a later import
(``spill``, with ``--spill-dir``); a batch a live spool answered never is.
The plugin's endpoint answers a rejection (401, 413) before it reads a large
body and closes the connection, which the client sees as a reset or a broken
pipe. So after a cut connection one short TCP connect to the same loopback
endpoint decides: if it connects, the spool is alive and the failure counts as
its answer; only a refused or timed-out probe leaves the send ``unreachable``.

What counts as an *answer* (:func:`is_answer`, ``SpoolSendResult.answered``,
``on_answer``) is narrower than "not a transport failure": a 2xx or a 4xx
status, or a cut connection on an endpoint that still accepts connections. A
5xx is not: the plugin answers 500 when it could not append the batch (a
virus scanner locking the spool file), so the batch is not stored, and if the
IDE then goes away before a retry lands, spilling it is the only way to keep
it (the import de-duplicates by event id, so spilling a batch the spool did
store after all is harmless).

The local capability is one-time: :class:`OneTimeCapability` can be consumed
exactly once, so a replayed launch cannot reuse it.

A loopback spool (the plugin's) is always reached directly, never through an
HTTP proxy from the environment (``HTTP_PROXY``) or the system settings: on
Windows a manual proxy whose bypass list is only ``<local>`` does not cover
``127.0.0.1``, so the default opener would send the capability and the batch to
a corporate proxy, which cannot reach the IDE anyway.
"""

from __future__ import annotations

import errno
import http.client
import ipaddress
import json
import random
import secrets
import socket
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Mapping, Optional, Sequence
from urllib import error as urllib_error
from urllib import request as urllib_request
from urllib.parse import urlparse, urlunparse

from research.telemetry.models import CanonicalEventV1

__all__ = [
    "CapabilityAlreadyConsumed",
    "EMITTER_ID_PREFIX",
    "LocalSpoolClient",
    "OneTimeCapability",
    "SpoolSendResult",
    "SpoolStatusError",
    "endpoint_accepts_connections",
    "generate_emitter_id",
    "is_answer",
    "is_connection_cut",
    "is_transport_failure",
    "write_intent_endpoint",
]

#: The plugin's write-intent path (decision 09), on the same loopback server as the spool.
WRITE_INTENT_PATH = "/write-intent"

#: Socket timeout of one write-intent POST. The caller (``write_intents``) bounds the
#: whole notice by the same second, whatever the socket does.
WRITE_INTENT_TIMEOUT_SECONDS = 1.0

SCHEMA_VERSION = "1"

#: Stable emitter-family prefix. Every generated proxy emitter id starts with
#: it, so analytics can still group by family while each proxy process stays
#: uniquely addressable.
EMITTER_ID_PREFIX = "acp-proxy"

#: Historical constant emitter id. Retained for callers that explicitly want it
#: (and for backwards-compatible tests); it is NOT the process default anymore.
DEFAULT_EMITTER_ID = EMITTER_ID_PREFIX


def generate_emitter_id(prefix: str = EMITTER_ID_PREFIX) -> str:
    """Return a process-unique emitter id of the form ``<prefix>:<8 hex>``.

    The IDE collector already mints a per-instance opaque emitter
    (``ide:ide-<hash>``). The proxy mirrors that: it runs one process per ACP
    chat, and its sequence allocator is in-memory (it restarts at 1 every
    launch), so a constant emitter id makes two proxy processes in the same
    research session collide on ``(research_session_id, emitter_id,
    emitter_sequence)``. A per-process id keeps each process's monotonic
    sequence in its own namespace while the shared ``acp-proxy`` prefix
    preserves emitter-family grouping.
    """
    return f"{prefix}:{secrets.token_hex(4)}"
DEFAULT_MAX_ATTEMPTS = 3
DEFAULT_BASE_DELAY_SECONDS = 0.05
DEFAULT_MAX_DELAY_SECONDS = 5.0
DEFAULT_JITTER_RATIO = 0.25

Transport = Callable[[str, str, dict], Optional[dict]]

#: Bound of the one TCP connect that tells a live endpoint that cut the
#: connection (a rejection before it read the body) from one that is gone.
PROBE_TIMEOUT_SECONDS = 0.25

#: OS errors that mean the endpoint could not be reached (beyond the
#: ``ConnectionError``/``TimeoutError`` subclasses Python already maps).
_UNREACHABLE_ERRNOS = frozenset(
    code
    for code in (
        getattr(errno, "ENETUNREACH", None),
        getattr(errno, "EHOSTUNREACH", None),
        getattr(errno, "EADDRNOTAVAIL", None),
        getattr(errno, "ETIMEDOUT", None),
    )
    if code is not None
)


def is_transport_failure(error: BaseException) -> bool:
    """Whether ``error`` means the spool endpoint was not reached at all.

    Connection refused or reset, a timeout, a connection closed before an
    answer: the IDE that serves the spool is gone or hung, and the batch may
    have been stored or not (the import de-duplicates by event id). An HTTP
    status, a malformed acknowledgement or a rejection is an *answer* from a
    live spool and is not a transport failure.
    """
    if isinstance(error, urllib_error.HTTPError):
        return False
    if isinstance(error, urllib_error.URLError):
        reason = error.reason
        return isinstance(reason, BaseException) and is_transport_failure(reason)
    if isinstance(error, (ConnectionError, TimeoutError, http.client.IncompleteRead)):
        return True
    return isinstance(error, OSError) and error.errno in _UNREACHABLE_ERRNOS


def is_connection_cut(error: BaseException) -> bool:
    """Whether ``error`` is the peer cutting the connection under the request.

    A reset, an abort or a broken pipe (``RemoteDisconnected`` included). The
    endpoint may be gone, or it may have answered a rejection before reading
    the body and closed the connection: :func:`endpoint_accepts_connections`
    tells them apart.
    """
    if isinstance(error, urllib_error.HTTPError):
        return False
    if isinstance(error, urllib_error.URLError):
        reason = error.reason
        return isinstance(reason, BaseException) and is_connection_cut(reason)
    return isinstance(error, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError))


class SpoolStatusError(OSError):
    """The spool endpoint answered with ``status`` but not with a usable
    acknowledgement: a status urllib did not raise itself, or a 2xx whose body
    was not a JSON object."""

    def __init__(self, status: int, message: str) -> None:
        super().__init__(message)
        self.status = status


def _http_status(error: BaseException) -> Optional[int]:
    """The HTTP status an error carries, or ``None``."""
    if isinstance(error, urllib_error.HTTPError):
        return error.code
    if isinstance(error, SpoolStatusError):
        return error.status
    return None


def is_answer(error: BaseException) -> bool:
    """Whether a failed attempt was nevertheless *answered* by a live spool.

    A 2xx or 4xx status (a rejection, an unusable acknowledgement), or a cut
    connection (:func:`is_connection_cut`; only meaningful once the liveness
    probe found the endpoint alive). Never a 5xx: the spool did not store the
    batch, so it may still be spilled once the endpoint cannot be reached.
    Anything else (a refusal, a timeout, an unknown error) is no answer.
    """
    status = _http_status(error)
    if status is not None:
        return 200 <= status < 300 or 400 <= status < 500
    return is_connection_cut(error)


def endpoint_accepts_connections(endpoint: str, timeout: float = PROBE_TIMEOUT_SECONDS) -> bool:
    """One fresh TCP connect to a loopback ``http(s)`` endpoint: whether it is alive.

    Never anything but loopback (any other endpoint is reported as not
    accepting), never more than ``timeout``, and nothing is sent: the socket
    is closed as soon as it connects. Refused, timed out or any other error:
    False.
    """
    try:
        parsed = urlparse(endpoint)
        port = parsed.port
    except ValueError:
        return False
    host = parsed.hostname
    if parsed.scheme not in {"http", "https"} or not host or not is_loopback_host(host):
        return False
    if port is None:
        port = 443 if parsed.scheme == "https" else 80
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


class CapabilityAlreadyConsumed(RuntimeError):
    """Raised when a one-time IPC capability is consumed more than once."""


class OneTimeCapability:
    """An opaque, process-local IPC capability consumable exactly once."""

    def __init__(self, value: str) -> None:
        if not value or not value.strip():
            raise ValueError("capability must not be blank")
        self._value = value
        self._consumed = False

    @property
    def consumed(self) -> bool:
        """Whether this capability has already been consumed."""
        return self._consumed

    def consume(self) -> str:
        """Return the capability value once; a second call raises."""
        if self._consumed:
            raise CapabilityAlreadyConsumed("IPC capability has already been consumed")
        self._consumed = True
        return self._value

    def __repr__(self) -> str:
        return f"OneTimeCapability(value=<redacted>, consumed={self._consumed})"


@dataclass
class SpoolSendResult:
    """Outcome of one spool handoff attempt (bounded, explicit, acknowledged)."""

    sent: int = 0
    dropped: int = 0
    attempts: int = 0
    error: Optional[str] = None
    delivered_ids: list[str] = field(default_factory=list)
    dropped_ids: list[str] = field(default_factory=list)
    #: The last attempt could not reach the endpoint (:func:`is_transport_failure`):
    #: nothing answered, so the batch may be spilled instead of dropped.
    unreachable: bool = False
    #: Some attempt was answered (:func:`is_answer`: a 2xx or 4xx status, or a
    #: cut connection on a live endpoint): the batch must never be spilled.
    answered: bool = False

    @property
    def ok(self) -> bool:
        """Whether every event was delivered."""
        return self.dropped == 0 and self.error is None


def _event_ids(payload: Mapping) -> list[str]:
    events = payload.get("events")
    if not isinstance(events, list):
        return []
    return [str(event.get("event_id")) for event in events if isinstance(event, Mapping)]


def _file_transport(endpoint: str, capability: str, payload: dict) -> dict:
    """Append the batch to a ``file://`` sink (test/dev handoff).

    A file sink has no server-side acknowledgement, so every event in the written
    batch is reported as accepted. The HTTP path is the only one the plugin
    actually spools through in production.
    """
    path = endpoint[len("file://") :]
    with open(path, "a", encoding="utf-8") as handle:
        handle.write(json.dumps(payload, sort_keys=True, separators=(",", ":")) + "\n")
    return {"accepted": _event_ids(payload), "duplicate": [], "rejected": []}


def is_loopback_host(host: Optional[str]) -> bool:
    """Whether ``host`` (a URL hostname) names this machine's loopback interface."""
    if not host:
        return False
    name = host.strip("[]").rstrip(".").lower()
    if name == "localhost":
        return True
    try:
        address = ipaddress.ip_address(name.split("%", 1)[0])
    except ValueError:
        return False
    if isinstance(address, ipaddress.IPv6Address) and address.ipv4_mapped is not None:
        return address.ipv4_mapped.is_loopback
    return address.is_loopback


#: Opens loopback URLs without any HTTP proxy (an empty ``ProxyHandler``
#: replaces the default one, which reads the environment and system settings).
#: Built on first use, like ``urlopen``'s own opener (it creates a TLS context).
_DIRECT_OPENER: Optional[urllib_request.OpenerDirector] = None
_DIRECT_OPENER_LOCK = threading.Lock()


def _direct_opener() -> urllib_request.OpenerDirector:
    global _DIRECT_OPENER
    with _DIRECT_OPENER_LOCK:
        if _DIRECT_OPENER is None:
            _DIRECT_OPENER = urllib_request.build_opener(urllib_request.ProxyHandler({}))
        return _DIRECT_OPENER


def _open_url(request: urllib_request.Request, *, timeout: float):
    """``urlopen``, except that a loopback target never goes through a proxy."""
    if is_loopback_host(urlparse(request.full_url).hostname):
        return _direct_opener().open(request, timeout=timeout)
    return urllib_request.urlopen(request, timeout=timeout)  # noqa: S310


def write_intent_endpoint(spool_endpoint: str) -> Optional[str]:
    """The plugin's ``/write-intent`` URL beside ``spool_endpoint``, or ``None``.

    Only a loopback ``http(s)`` spool has one: a write intent names a file, so it
    never leaves this machine (a ``file://`` sink or any other host gets none).
    """
    try:
        parsed = urlparse(spool_endpoint)
        parsed.port  # noqa: B018 - raises ValueError for a malformed port
    except ValueError:
        return None
    if parsed.scheme not in {"http", "https"} or not is_loopback_host(parsed.hostname):
        return None
    return urlunparse(parsed._replace(path=WRITE_INTENT_PATH, params="", query="", fragment=""))


def _http_transport(endpoint: str, capability: str, payload: dict) -> dict:
    body = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    request = urllib_request.Request(
        endpoint,
        data=body,
        headers={
            "Content-Type": "application/json",
            "X-Research-Capability": capability,
        },
        method="POST",
    )
    with _open_url(request, timeout=5.0) as response:
        status = getattr(response, "status", 200)
        raw = response.read()
        if not 200 <= status < 300:
            raise SpoolStatusError(status, f"spool endpoint returned status {status}")
        try:
            parsed = json.loads(raw.decode("utf-8"))
        except (UnicodeDecodeError, ValueError) as error:
            raise SpoolStatusError(status, f"spool endpoint returned malformed json: {error}") from error
        if not isinstance(parsed, dict):
            raise SpoolStatusError(status, "spool endpoint returned a non-object acknowledgement")
        return parsed


def _acknowledged_ids(response: object) -> list[str]:
    """Ids the spool durably holds (``accepted`` + ``duplicate``).

    Raises when the response is not a usable acknowledgement so the caller treats
    it as a retryable outcome instead of a false delivery.
    """
    if not isinstance(response, Mapping):
        raise ValueError("spool acknowledgement must be a json object")
    if not any(key in response for key in ("accepted", "duplicate", "rejected")):
        raise ValueError("spool acknowledgement has no dispositions")
    acknowledged: list[str] = []
    for key in ("accepted", "duplicate"):
        value = response.get(key)
        if value is None:
            continue
        if not isinstance(value, list):
            raise ValueError(f"spool acknowledgement '{key}' must be a list")
        for item in value:
            if isinstance(item, str):
                acknowledged.append(item)
            elif isinstance(item, Mapping) and isinstance(item.get("event_id"), str):
                acknowledged.append(item["event_id"])
            else:
                raise ValueError(f"spool acknowledgement '{key}' has an invalid entry")
    return list(dict.fromkeys(acknowledged))


class LocalSpoolClient:
    """Bounded-retry, acknowledgement-checked client for the plugin-owned spool."""

    def __init__(
        self,
        endpoint: str,
        capability: OneTimeCapability | str,
        *,
        proxy_digest: str = "",
        emitter_id: str = DEFAULT_EMITTER_ID,
        transport: Optional[Transport] = None,
        max_attempts: int = DEFAULT_MAX_ATTEMPTS,
        base_delay_seconds: float = DEFAULT_BASE_DELAY_SECONDS,
        max_delay_seconds: float = DEFAULT_MAX_DELAY_SECONDS,
        jitter: Callable[[], float] = random.random,
        jitter_ratio: float = DEFAULT_JITTER_RATIO,
        sleep: Callable[[float], None] = time.sleep,
        diagnostics: Optional[Callable[[str], None]] = None,
        probe: Optional[Callable[[], bool]] = None,
    ) -> None:
        """``probe()`` says whether the endpoint accepts a new connection after one
        was cut (default: :func:`endpoint_accepts_connections`, loopback only)."""
        if max_attempts < 1:
            raise ValueError("max_attempts must be >= 1")
        if base_delay_seconds < 0 or max_delay_seconds < 0:
            raise ValueError("backoff delays must not be negative")
        if not 0.0 <= jitter_ratio <= 1.0:
            raise ValueError("jitter_ratio must be within [0, 1]")
        self.endpoint = endpoint
        self.proxy_digest = proxy_digest
        self.emitter_id = emitter_id
        self._capability = (
            capability
            if isinstance(capability, OneTimeCapability)
            else OneTimeCapability(capability)
        )
        self._scheme = urlparse(endpoint).scheme
        self.transport = transport or self._default_transport
        self.max_attempts = max_attempts
        self.base_delay_seconds = base_delay_seconds
        self.max_delay_seconds = max_delay_seconds
        self._jitter = jitter
        self._jitter_ratio = jitter_ratio
        self._sleep = sleep
        self._diagnostics = diagnostics
        self._probe = probe or (lambda: endpoint_accepts_connections(self.endpoint))
        self._capability_value: Optional[str] = None
        # The delivery worker and the main thread (a chat's end reported on a
        # termination signal) can send at once: the token is consumed only once.
        self._capability_lock = threading.Lock()

    def _default_transport(self, endpoint: str, capability: str, payload: dict) -> dict:
        if self._scheme == "file":
            return _file_transport(endpoint, capability, payload)
        if self._scheme in {"http", "https"}:
            return _http_transport(endpoint, capability, payload)
        raise ValueError(f"unsupported spool endpoint scheme: {self._scheme!r}")

    def _capability_token(self) -> str:
        with self._capability_lock:
            if self._capability_value is None:
                self._capability_value = self._capability.consume()
            return self._capability_value

    @property
    def write_intent_endpoint(self) -> Optional[str]:
        """The plugin's ``/write-intent`` URL for this spool, or ``None`` (not loopback http)."""
        return write_intent_endpoint(self.endpoint)

    def post_write_intent(
        self,
        notice: Mapping[str, Any],
        *,
        timeout: float = WRITE_INTENT_TIMEOUT_SECONDS,
    ) -> int:
        """POST one write-intent notice (decision 09) and return the HTTP status.

        One attempt, never retried, never through an HTTP proxy, with the spool's
        capability. Raises on a transport failure (refused, reset, timed out) and
        ``ValueError`` when the spool has no loopback write-intent endpoint. The
        notice names a file: it goes to the loopback endpoint only and is never put
        in a diagnostic by this method.
        """
        url = self.write_intent_endpoint
        if url is None:
            raise ValueError("the spool has no loopback write-intent endpoint")
        body = json.dumps(dict(notice), separators=(",", ":")).encode("utf-8")
        request = urllib_request.Request(
            url,
            data=body,
            headers={
                "Content-Type": "application/json",
                "X-Research-Capability": self._capability_token(),
            },
            method="POST",
        )
        try:
            with _open_url(request, timeout=timeout) as response:
                response.read()
                return int(getattr(response, "status", 200))
        except urllib_error.HTTPError as error:
            status = int(error.code)
            error.close()
            return status

    def _emit(self, message: str) -> None:
        if self._diagnostics is not None:
            self._diagnostics(message)

    def _backoff_seconds(self, attempt: int) -> float:
        """Capped exponential backoff with bounded jitter (attempt is 1-based)."""
        full = min(self.max_delay_seconds, self.base_delay_seconds * (2 ** (attempt - 1)))
        jitter = self._jitter()
        jitter = min(1.0, max(0.0, jitter))
        return max(0.0, full * (1.0 + self._jitter_ratio * jitter))

    def _unreachable(self, error: BaseException) -> bool:
        """Whether a failed attempt never reached the endpoint (a transport failure).

        A cut connection (reset, broken pipe) whose endpoint still accepts a new
        connection is an answer: the spool rejected the request before reading
        the body and closed the connection.
        """
        if not is_transport_failure(error):
            return False
        if not is_connection_cut(error):
            return True
        try:
            alive = bool(self._probe())
        except Exception:  # noqa: BLE001 - a failed probe proves nothing is listening
            alive = False
        return not alive

    def send(
        self,
        events: Sequence[CanonicalEventV1],
        *,
        max_attempts: Optional[int] = None,
        on_answer: Optional[Callable[[], None]] = None,
    ) -> SpoolSendResult:
        """Send canonical events with bounded retry and acknowledged accounting.

        ``max_attempts`` overrides the client's bound for this call only: ``1``
        makes a single attempt and never sleeps, for a report that must land
        before the process is killed. ``on_answer()`` is called after each
        attempt the spool answered (:func:`is_answer`: an acknowledgement, a
        rejection, any other 2xx or 4xx status, a cut connection while the
        endpoint still accepts connections), before any backoff: the batch must
        then never be spilled. A 5xx is no answer (the spool did not store the
        batch), so it never calls ``on_answer``; the result's ``answered`` says
        whether any attempt was answered.
        """
        if max_attempts is not None and max_attempts < 1:
            raise ValueError("max_attempts must be >= 1")
        limit = self.max_attempts if max_attempts is None else max_attempts
        batch = list(events)
        if not batch:
            return SpoolSendResult(sent=0, dropped=0, attempts=0)

        ids = [str(event.event_id) for event in batch]
        payload = {
            "schema_version": SCHEMA_VERSION,
            "proxy_digest": self.proxy_digest,
            "emitter_id": self.emitter_id,
            "events": [event.model_dump(mode="json") for event in batch],
        }
        capability = self._capability_token()
        last_error: Optional[str] = None
        unreachable = False
        answered = False
        for attempt in range(1, limit + 1):
            try:
                response = self.transport(self.endpoint, capability, payload)
            except Exception as error:  # noqa: BLE001 - report any transport failure
                last_error = str(error)
                unreachable = self._unreachable(error)
                if not unreachable and is_answer(error):
                    answered = True
                    if on_answer is not None:
                        on_answer()
                self._emit(
                    f"proxy: spool send failed (attempt {attempt}/{limit}): "
                    f"{last_error}"
                )
                if attempt < limit:
                    self._sleep(self._backoff_seconds(attempt))
                continue

            # The transport returned: a 2xx (or a file sink took the batch).
            unreachable = False
            answered = True
            if on_answer is not None:
                on_answer()
            try:
                acknowledged = set(_acknowledged_ids(response))
            except Exception as error:  # noqa: BLE001 - an unusable acknowledgement is retried
                last_error = str(error)
                self._emit(
                    f"proxy: spool send failed (attempt {attempt}/{limit}): "
                    f"{last_error}"
                )
                if attempt < limit:
                    self._sleep(self._backoff_seconds(attempt))
                continue

            delivered = [event_id for event_id in ids if event_id in acknowledged]
            dropped = [event_id for event_id in ids if event_id not in acknowledged]
            if dropped:
                self._emit(
                    f"proxy: spool did not acknowledge {len(dropped)} canonical event(s)"
                )
            return SpoolSendResult(
                sent=len(delivered),
                dropped=len(dropped),
                attempts=attempt,
                delivered_ids=delivered,
                dropped_ids=dropped,
                answered=True,
            )

        self._emit(
            f"proxy: dropping {len(batch)} canonical event(s); spool unavailable"
        )
        return SpoolSendResult(
            sent=0,
            dropped=len(batch),
            attempts=limit,
            delivered_ids=[],
            dropped_ids=ids,
            error=last_error,
            unreachable=unreachable,
            answered=answered,
        )
