"""Bidirectional, byte-preserving ACP forwarding pump.

Every complete original frame is written to the other side immediately and
verbatim. Diagnostics go to a stderr sink only; **stdout carries protocol frames
and nothing else**.

Forwarding never waits on telemetry: each chunk is written and flushed first,
then handed to a non-blocking delivery sink (by default ``observer.observe``,
whose callback only normalizes and enqueues). The spool POST and its retries run
on the delivery worker thread, so a degraded spool cannot stall ACP streaming.

An optional ``intercept`` compatibility hook is consulted after a chunk is
parsed (and observed through ``on_frame``) but before the forwarding decision:
when it returns bytes for a HOST_TO_AGENT chunk, those bytes are written to the
host stream instead and the chunk never reaches the agent. The intercepted chunk
and the synthesized response both travel the normal telemetry path. With no
interceptor configured the pump is exactly the original byte-preserving forward.

An optional ``before_forward`` hook sees the frames a chunk completes before that
chunk is written (outside every lock); it never changes the bytes. The proxy uses
it to announce a study agent's ``fs/write_text_file`` to the IDE first
(``write_intents``, decision 09).

Closing semantics:

* when the child closes its stdout, the host side is closed (EOF);
* when the host closes its stdin, the child's stdin is closed (after the
  caller's ``before_agent_stdin_close`` callback, which lets the child finish
  its own shutdown even if the proxy is killed), then the caller's
  ``on_host_closed`` callback runs (the host may kill the proxy moments later,
  before the agent has exited), and if the child does not exit on its own the
  caller's ``terminate_agent`` callback is invoked so the child (and its
  process tree) is torn down.

Which side's stream ended first is recorded (``ForwardResult.closed_first``), so
the caller can tell a host that closed the chat from an agent that exited.
"""

from __future__ import annotations

import contextlib
import os
import sys
import threading
from typing import Any, BinaryIO, Callable, Optional

from .framing import Frame, FrameReader
from .observe import AcpDirection, Observer

__all__ = ["AcpForwarder", "BeforeForwardCallback", "ForwardResult", "InterceptCallback"]

DEFAULT_BUFFER_SIZE = 64 * 1024
SELF_EXIT_GRACE_SECONDS = 5.0
#: How long a replayed response waits for the agent to finish a frame it has
#: partly written before it is written regardless.
REPLAY_BOUNDARY_TIMEOUT_SECONDS = 5.0
#: Windows: how often the main thread wakes while it waits for the host to close,
#: so a Ctrl+Break/Ctrl+C handler runs promptly (see ``_join_interruptibly``).
WINDOWS_SIGNAL_POLL_SECONDS = 0.2

FrameCallback = Callable[[AcpDirection, bytes, list[Frame]], None]
#: Handoff for one observed chunk. Must not block: production wires it to
#: ``Observer.observe`` whose callback only normalizes and enqueues. Network
#: I/O and retries happen on the delivery worker thread.
DeliveryCallback = Callable[[AcpDirection, bytes], Any]
#: Optional compatibility hook consulted for every observed chunk. It receives
#: the direction, the raw chunk, the frames decoded from it, and the reader's
#: ``buffered_bytes`` after the feed. Returning bytes for a HOST_TO_AGENT chunk
#: answers the chunk without forwarding it to the agent: the bytes are written
#: to the host instead. ``None`` (or bytes for the other direction) preserves
#: the byte-preserving forward exactly as before. Must be cheap and must not
#: block: it runs on the forwarding pump thread.
InterceptCallback = Callable[[AcpDirection, bytes, list[Frame], int], Optional[bytes]]
#: Optional hook that sees the frames a chunk completes *before* the chunk is
#: written to the other side (decision 09: a study agent's ``fs/write_text_file``
#: is announced to the IDE before the host can apply it). It runs on the pump
#: thread outside every lock, may wait (the write-intent tracker bounds itself to
#: one second) and never changes the bytes; an exception is reported and the
#: chunk is forwarded regardless.
BeforeForwardCallback = Callable[[AcpDirection, list[Frame]], None]


def read_available(stream: BinaryIO, size: int) -> bytes:
    """Read up to ``size`` bytes without waiting for the buffer to fill.

    ACP is interactive: the host writes one small JSON-RPC frame (for example
    ``initialize``) and then waits for the response while keeping the pipe open.
    ``BufferedReader.read(size)`` blocks until *size* bytes are available or EOF,
    so with an open pipe it never returns and the frame is never forwarded: the
    host hangs forever on "starting agent".

    ``read1`` performs at most one raw read, so whatever has arrived is returned
    immediately. Plain/raw streams (which have no ``read1``) fall back to
    ``read``.
    """
    read1 = getattr(stream, "read1", None)
    if callable(read1):
        return read1(size)
    return stream.read(size)


def _join_interruptibly(thread: threading.Thread) -> None:
    """Wait for ``thread``; on Windows wake periodically so signal handlers run.

    Python runs a signal handler only between bytecodes of the main thread. On
    POSIX a signal interrupts ``join``; on Windows only Ctrl+C may wake it, so a
    SIGBREAK handler would wait until the host closed the chat. POSIX is unchanged.
    """
    if os.name != "nt":
        thread.join()
        return
    while thread.is_alive():
        thread.join(WINDOWS_SIGNAL_POLL_SECONDS)


class ForwardResult:
    """Outcome of one forwarding run.

    ``closed_first`` is the direction whose pump stopped first: ``HOST_TO_AGENT``
    when the host's side ended (it closed the proxy's stdin), ``AGENT_TO_HOST``
    when the agent's did (it exited or closed its stdout).
    """

    def __init__(
        self,
        *,
        host_to_agent_frames: int,
        agent_to_host_frames: int,
        host_closed_stdin: bool,
        agent_exited: bool,
        closed_first: Optional[AcpDirection] = None,
    ) -> None:
        self.host_to_agent_frames = host_to_agent_frames
        self.agent_to_host_frames = agent_to_host_frames
        self.host_closed_stdin = host_closed_stdin
        self.agent_exited = agent_exited
        self.closed_first = closed_first


class AcpForwarder:
    """Pumps bytes between the host and the agent while observing frames.

    ``delivery`` is the test-visible seam for the observation sink. It defaults
    to ``observer.observe`` and must be non-blocking; the pump forwards the next
    chunk without waiting for telemetry transport.

    ``intercept`` is the optional compatibility seam (see
    [InterceptCallback]). With no interceptor configured the forwarding path is
    exactly the original byte-preserving pump.
    """

    def __init__(
        self,
        *,
        observer: Observer,
        delivery: Optional[DeliveryCallback] = None,
        diagnostics: Optional[Callable[[str], None]] = None,
        buffer_size: int = DEFAULT_BUFFER_SIZE,
        on_frame: Optional[FrameCallback] = None,
        intercept: Optional[InterceptCallback] = None,
        before_forward: Optional[BeforeForwardCallback] = None,
    ) -> None:
        self.observer = observer
        self.delivery: DeliveryCallback = delivery or observer.observe
        self.buffer_size = buffer_size
        self.on_frame = on_frame
        self.intercept = intercept
        self.before_forward = before_forward
        self._diagnostics = diagnostics or (lambda message: print(message, file=sys.stderr))

    def _emit(self, message: str) -> None:
        self._diagnostics(message)

    def run(
        self,
        host_read: BinaryIO,
        host_write: BinaryIO,
        agent_read: BinaryIO,
        agent_write: BinaryIO,
        *,
        terminate_agent: Optional[Callable[[], None]] = None,
        on_host_closed: Optional[Callable[[], None]] = None,
        grace_seconds: float = SELF_EXIT_GRACE_SECONDS,
        before_agent_stdin_close: Optional[Callable[[], None]] = None,
    ) -> ForwardResult:
        """Forward until either side closes; then apply closing semantics.

        ``before_agent_stdin_close`` runs on the host pump right before it closes
        the agent's stdin, however the host side ended; it must not block.
        """
        counters = {"host_to_agent": 0, "agent_to_host": 0}
        host_eof = threading.Event()
        agent_eof = threading.Event()
        # The host->agent pump can now write the host stream (a replayed
        # response), which the agent->host pump also writes: one lock guards
        # every write+flush to the host so frames can never interleave.
        host_write_lock = threading.Lock()
        # Agent chunks are not frame aligned: a replay must also wait until the
        # agent side is not halfway through a frame it has partly written.
        agent_boundary = threading.Condition(host_write_lock)
        agent_mid_frame = [False]
        # Frame counters are read-modify-written by both pumps; keep them exact.
        counters_lock = threading.Lock()
        # A replayed response is observed as AGENT_TO_HOST traffic from the
        # host pump thread, while the agent pump delivers real agent frames:
        # the observer's per-direction frame reader is not thread-safe.
        agent_observation_lock = threading.Lock()
        # The pump that stops first records its direction before it closes the
        # other side's stream, so that side's reaction can never be first.
        closed_first: list[AcpDirection] = []
        closed_first_lock = threading.Lock()

        def _count(direction: AcpDirection, frames: list[Frame]) -> None:
            with counters_lock:
                counters[direction.value] += len(frames)

        def _deliver_replay(replacement: bytes) -> None:
            """Write a synthesized response to the host and observe it.

            The bytes travel the same telemetry path as a real AGENT_TO_HOST
            chunk (``on_frame`` when set, then ``delivery``), so normalization
            still sees the response the host actually received. It is written
            and observed under the host lock, like an agent chunk, so neither
            the host nor the telemetry framing sees it inside an agent frame.
            An empty replacement (a withheld chunk) writes nothing.
            """
            if not replacement:
                return
            frames = FrameReader().feed(replacement)
            try:
                with agent_boundary:
                    agent_boundary.wait_for(
                        lambda: not agent_mid_frame[0], timeout=REPLAY_BOUNDARY_TIMEOUT_SECONDS
                    )
                    host_write.write(replacement)
                    host_write.flush()
                    if frames:
                        _count(AcpDirection.AGENT_TO_HOST, frames)
                    with agent_observation_lock:
                        if frames and self.on_frame is not None:
                            self.on_frame(AcpDirection.AGENT_TO_HOST, replacement, frames)
                        self.delivery(AcpDirection.AGENT_TO_HOST, replacement)
            except (BrokenPipeError, OSError, ValueError) as error:
                # A dead host stream must not take the forwarding pump down.
                self._emit(f"proxy: {AcpDirection.AGENT_TO_HOST.value} stream closed: {error}")

        # Fast path: when delivery is the default observer.observe bound method,
        # feed already-parsed frames directly to avoid double framing & json.loads().
        _delivery_owner = getattr(self.delivery, "__self__", None)
        _fast_observe_frames = (
            _delivery_owner.observe_frames
            if (
                _delivery_owner is not None
                and getattr(self.delivery, "__name__", None) == "observe"
                and callable(getattr(_delivery_owner, "observe_frames", None))
            )
            else None
        )

        def _deliver_observed(direction: AcpDirection, chunk: bytes, frames: list[Frame]) -> None:
            if _fast_observe_frames is not None:
                if frames:
                    _fast_observe_frames(direction, frames)
            else:
                self.delivery(direction, chunk)

        def _pump(
            reader_stream: BinaryIO,
            writer_stream: BinaryIO,
            direction: AcpDirection,
            closed_event: threading.Event,
        ) -> None:
            reader = FrameReader()
            try:
                while True:
                    chunk = read_available(reader_stream, self.buffer_size)
                    if not chunk:
                        break
                    frames = reader.feed(chunk)
                    observation_guard = (
                        agent_observation_lock
                        if direction is AcpDirection.AGENT_TO_HOST
                        else contextlib.nullcontext()
                    )
                    if frames:
                        _count(direction, frames)
                        if self.on_frame is not None:
                            with observation_guard:
                                self.on_frame(direction, chunk, frames)
                    if frames and self.before_forward is not None:
                        # Outside every lock, before this chunk (which completes the
                        # frames) reaches the other side; the bytes are not touched.
                        try:
                            self.before_forward(direction, frames)
                        except Exception as error:  # noqa: BLE001 - never stop forwarding
                            self._emit(f"proxy: before-forward hook failed: {type(error).__name__}")
                    if self.intercept is not None:
                        replacement = self.intercept(
                            direction, chunk, frames, reader.buffered_bytes
                        )
                        if direction is AcpDirection.HOST_TO_AGENT and replacement is not None:
                            # The intercepted chunk is still observed, but it is
                            # never forwarded: the agent only ever sees the first
                            # handshake, and the host receives the cached answer.
                            _deliver_observed(direction, chunk, frames)
                            _deliver_replay(replacement)
                            continue
                    # Forward first, deliver second: the peer must never wait on
                    # telemetry. Delivery must be non-blocking (normalize +
                    # enqueue); the spool POST + retries happen only on the
                    # delivery worker thread.
                    guard = (
                        agent_boundary
                        if direction is AcpDirection.AGENT_TO_HOST
                        else contextlib.nullcontext()
                    )
                    with guard:
                        writer_stream.write(chunk)
                        writer_stream.flush()
                        if direction is AcpDirection.AGENT_TO_HOST:
                            agent_mid_frame[0] = reader.buffered_bytes > 0
                            agent_boundary.notify_all()
                            # Observed before the lock is released: a replay
                            # woken above cannot reach the telemetry first.
                            with observation_guard:
                                _deliver_observed(direction, chunk, frames)
                    if direction is not AcpDirection.AGENT_TO_HOST:
                        with observation_guard:
                            _deliver_observed(direction, chunk, frames)
            except (BrokenPipeError, OSError, ValueError) as error:
                self._emit(f"proxy: {direction.value} stream closed: {error}")
            finally:
                if _fast_observe_frames is not None:
                    trailing = reader.close()
                    if trailing:
                        with (
                            agent_observation_lock
                            if direction is AcpDirection.AGENT_TO_HOST
                            else contextlib.nullcontext()
                        ):
                            _fast_observe_frames(direction, trailing)
                with closed_first_lock:
                    if not closed_first:
                        closed_first.append(direction)
                if direction is AcpDirection.AGENT_TO_HOST:
                    # A frame the agent never finished will not finish now.
                    with agent_boundary:
                        agent_mid_frame[0] = False
                        agent_boundary.notify_all()
                elif before_agent_stdin_close is not None:
                    try:
                        before_agent_stdin_close()
                    except Exception as error:  # noqa: BLE001 - never stop the close
                        self._emit(f"proxy: preparing the agent's stdin close failed: {error}")
                try:
                    writer_stream.close()
                except OSError:
                    pass
                closed_event.set()

        host_thread = threading.Thread(
            target=_pump,
            args=(host_read, agent_write, AcpDirection.HOST_TO_AGENT, host_eof),
            name="proxy-host-to-agent",
            daemon=True,
        )
        agent_thread = threading.Thread(
            target=_pump,
            args=(agent_read, host_write, AcpDirection.AGENT_TO_HOST, agent_eof),
            name="proxy-agent-to-host",
            daemon=True,
        )

        agent_thread.start()
        host_thread.start()

        _join_interruptibly(host_thread)
        if on_host_closed is not None and closed_first and closed_first[0] is AcpDirection.HOST_TO_AGENT:
            # The host ended the chat: tell the caller before waiting for the agent.
            on_host_closed()
        # Host stdin closed: give the child a chance to exit on its own, then
        # terminate its process tree so the host side sees EOF.
        agent_exited = agent_eof.wait(timeout=grace_seconds)
        if not agent_exited and terminate_agent is not None:
            self._emit("proxy: terminating agent after host stdin closed")
            terminate_agent()
            agent_exited = agent_eof.wait(timeout=grace_seconds)
        agent_thread.join(timeout=grace_seconds)

        # Drain any trailing partial frames from both directions.
        for observation in self.observer.close():
            if not observation.ok:
                self._emit(
                    "proxy: trailing partial frame "
                    f"({observation.parse_error or 'unknown'})"
                )

        return ForwardResult(
            host_to_agent_frames=counters["host_to_agent"],
            agent_to_host_frames=counters["agent_to_host"],
            host_closed_stdin=host_eof.is_set(),
            agent_exited=agent_exited,
            closed_first=closed_first[0] if closed_first else None,
        )
