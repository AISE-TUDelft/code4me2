"""Bounded, non-blocking telemetry delivery for the ACP proxy.

The forwarding pumps must never wait on telemetry transport: a slow or
unavailable spool would otherwise stall agent streaming and contaminate the
latency measurements the study is collecting. Producers normalize and
privacy-filter an observation and hand only the resulting envelope to
:meth:`DeliveryQueue.enqueue`, which never blocks (``put_nowait``). A single
daemon consumer thread performs the network I/O and the client's bounded
retries.

Queue policies are explicit and measurable:

* **capacity** - ``queue.Queue(maxsize=capacity)``; a full queue drops the item
  and increments ``dropped_full`` (forwarding never blocks and memory stays
  bounded);
* **delivery errors** - an exception from the deliver callable increments
  ``dropped_error`` and the worker keeps going;
* **shutdown** - :meth:`DeliveryQueue.close` flushes within a bounded timeout
  and counts anything not delivered as ``dropped_shutdown``;
* **spill** (optional, ``--spill-dir``) - with a ``spill`` callable, an item
  whose delivery raised :class:`DeliveryUnreachable` (the receiver could not be
  reached) and everything still queued or in flight when the shutdown bound
  expires are handed to it instead, in one call at shutdown, and counted as
  ``spilled``; whatever it could not write is counted as dropped, as before.
  An item the receiver answered for (:meth:`DeliveryQueue.mark_answered`: a
  2xx or 4xx status, a cut connection on a live endpoint; never a 5xx), or one
  enqueued as already answered (``DeliveryBatch.answered``: the chat's end
  report a direct send got an answer for), is never spilled. Every item is
  spilled or counted exactly once: the worker claims an item before it spills
  it, and once ``close()`` has abandoned the worker it takes nothing more from
  the queue. ``close()`` never waits past its bound, not even for a spill the
  worker is writing (a stalled disk): that item stays the worker's to count.
  Spilled is not lost: the plugin imports the spill file later. Without a
  ``spill`` callable the snapshot has no ``spilled`` key and nothing changes.

Raw ACP chunks and unbounded event batches must never reach this queue: only
normalized, privacy-filtered envelopes (:class:`DeliveryBatch`) are enqueued.
"""

from __future__ import annotations

import queue
import threading
import time
from dataclasses import dataclass
from typing import Any, Callable, Generic, Optional, Sequence, TypeVar

__all__ = [
    "DEFAULT_CAPACITY",
    "DEFAULT_CLOSE_TIMEOUT_SECONDS",
    "DeliveryBatch",
    "DeliveryQueue",
    "DeliveryUnreachable",
]

#: Default number of delivery units the queue holds before dropping.
DEFAULT_CAPACITY = 256

#: Default upper bound for flushing queued telemetry during shutdown.
DEFAULT_CLOSE_TIMEOUT_SECONDS = 5.0

#: How often the consumer wakes to notice a close request while idle.
_CONSUMER_POLL_SECONDS = 0.05

ItemT = TypeVar("ItemT")

# Who settles the item the worker took from the queue.
_DELIVERING = "delivering"  # the worker delivers it; close() may take it over
_SPILLING = "spilling"  # the worker claimed it for the spill; close() waits for that
_TAKEN = "taken"  # close() took it over and counts it; the worker does not
_SETTLED = "settled"  # the worker counted it


class _Claim(Generic[ItemT]):
    """The item(s) in flight, who settles them, and whether the receiver answered."""

    __slots__ = ("items", "state", "answered")

    def __init__(self, items: list[ItemT]) -> None:
        self.items = items
        self.state = _DELIVERING
        # An item enqueued as already answered (DeliveryBatch.answered) stays so.
        self.answered = _answered_item(items[0])


def _answered_item(item: Any) -> bool:
    """Whether ``item`` was enqueued as already answered by the receiver."""
    return bool(getattr(item, "answered", False))


def _written_flags(result: Any, count: int) -> list[bool]:
    """Per item, whether a ``spill`` callable wrote it.

    A result with a ``written`` sequence (``spill.SpillOutcome``) or a list or
    tuple of booleans is per item; a plain integer counts the leading items.
    """
    flags = getattr(result, "written", None)
    if flags is None and isinstance(result, (list, tuple)):
        flags = result
    if flags is not None:
        written = [bool(flag) for flag in list(flags)[:count]]
        return written + [False] * (count - len(written))
    try:
        leading = max(0, min(int(result), count))
    except (TypeError, ValueError):
        leading = 0
    return [True] * leading + [False] * (count - leading)


class DeliveryUnreachable(Exception):
    """Raised by a deliver callable when the receiver could not be reached at all.

    With a ``spill`` callable the item is spilled instead of dropped; without
    one it counts as ``dropped_error`` like any other failure.
    """


@dataclass(frozen=True)
class DeliveryBatch:
    """One normalized, privacy-filtered unit of telemetry delivery.

    ``events`` are canonical events that already passed the privacy gate - raw
    ACP chunks are never represented here. ``direction`` and ``session_id`` are
    attribution metadata carried alongside the events so entries stay
    attributable after leaving the forwarding thread.
    """

    events: tuple[Any, ...]
    direction: Optional[str] = None
    session_id: Optional[str] = None
    #: The chat's end report or the agent crash report: spilled ahead of the
    #: other batches, with a small reserve past the spill cap.
    priority: bool = False
    #: The receiver already answered for these events (a direct send of the
    #: chat's end report got a 2xx or 4xx): delivered again, never spilled.
    answered: bool = False

    def __len__(self) -> int:
        return len(self.events)


class DeliveryQueue(Generic[ItemT]):
    """Bounded handoff to one daemon delivery worker.

    ``deliver`` runs on the worker thread and may block (network I/O, retries);
    :meth:`enqueue` runs on the forwarding thread and never blocks.
    """

    def __init__(
        self,
        deliver: Callable[[ItemT], Any],
        *,
        capacity: int = DEFAULT_CAPACITY,
        diagnostics: Optional[Callable[[str], None]] = None,
        name: str = "telemetry-delivery",
        spill: Optional[Callable[[list[ItemT]], Any]] = None,
        coalesce: Optional[Callable[[Sequence[ItemT]], ItemT]] = None,
        max_coalesce_events: int = 64,
        max_coalesce_bytes: int = 512 * 1024,
        item_size: Optional[Callable[[ItemT], int]] = None,
    ) -> None:
        """``spill(items)`` writes items durably and returns, per item, whether
        it wrote it (a ``spill.SpillOutcome`` or a list of booleans; a plain
        integer counts the leading items written); it must not raise (a raise
        counts as none written).

        When ``coalesce`` is provided, the consumer drains already-queued
        compatible items up to ``max_coalesce_events`` and ``max_coalesce_bytes``
        into a single delivery call without adding any timer delay when idle.
        """
        if capacity < 1:
            raise ValueError("capacity must be >= 1")
        self.capacity = capacity
        self._deliver = deliver
        self._diagnostics = diagnostics
        self._spill = spill
        self._coalesce = coalesce
        self._max_coalesce_events = max(1, int(max_coalesce_events))
        self._max_coalesce_bytes = max(1024, int(max_coalesce_bytes))
        self._item_size = item_size
        self._queue: queue.Queue[ItemT] = queue.Queue(maxsize=capacity)
        self._pending_next: Optional[ItemT] = None
        self._lock = threading.Lock()
        # Wakes the idle worker (an item queued, a close) and close() (a spill
        # the worker claimed is settled). Both share the one lock.
        self._wakeup = threading.Condition(self._lock)
        self._settled = threading.Condition(self._lock)
        self._closed = False
        # Set by close() once its bound expired: the worker takes nothing more.
        self._abandoned = False
        self._in_flight = 0
        self._claim: Optional[_Claim[ItemT]] = None
        self._last_delivered_ok = False
        self.enqueued = 0
        self.delivered = 0
        self.dropped_full = 0
        self.dropped_error = 0
        self.dropped_shutdown = 0
        self.spilled = 0
        self._thread = threading.Thread(target=self._consume, name=name, daemon=True)
        self._thread.start()

    # -- producer side ------------------------------------------------------

    def enqueue(self, item: ItemT) -> bool:
        """Hand off ``item`` without blocking; returns False when dropped."""
        # Under the lock, so close() never drains the queue between the check
        # and the put (an item queued after its drain would be counted nowhere).
        with self._lock:
            if self._closed:
                self.dropped_shutdown += 1
                return False
            try:
                self._queue.put_nowait(item)
            except queue.Full:
                self.dropped_full += 1
                first_drop = self.dropped_full == 1
            else:
                self.enqueued += 1
                self._wakeup.notify()
                return True
        if first_drop:
            self._diagnose(
                "proxy: delivery queue saturated "
                f"(capacity={self.capacity}); dropping telemetry, forwarding continues"
            )
        return False

    # -- worker side --------------------------------------------------------

    def _item_weight(self, item: ItemT) -> int:
        try:
            return max(1, len(item))  # type: ignore[arg-type]
        except TypeError:
            return 1

    def _item_bytes(self, item: ItemT) -> int:
        if self._item_size is None:
            return 0
        try:
            return max(0, int(self._item_size(item)))
        except Exception:  # noqa: BLE001 - conservative fallback avoids over-merging
            return self._max_coalesce_bytes

    def _consume(self) -> None:
        while True:
            # Take an item (plus any already-queued compatible items when
            # coalescing is enabled) and claim them in one step under the lock,
            # so close() either takes them over or never sees them leave.
            with self._lock:
                if self._abandoned:
                    return
                if self._pending_next is not None:
                    first = self._pending_next
                    self._pending_next = None
                    from_queue = 1  # still needs task_done on self._queue
                else:
                    try:
                        first = self._queue.get_nowait()
                    except queue.Empty:
                        # Drain what is already queued before honoring the stop request.
                        if self._closed:
                            return
                        self._wakeup.wait()
                        continue
                    from_queue = 1
                items: list[ItemT] = [first]
                if (
                    self._coalesce is not None
                    and self._max_coalesce_events > 1
                    and self._last_delivered_ok
                ):
                    first_answered = _answered_item(first)
                    weight = self._item_weight(first)
                    total_bytes = self._item_bytes(first)
                    while (
                        weight < self._max_coalesce_events
                        and total_bytes < self._max_coalesce_bytes
                    ):
                        try:
                            nxt = self._queue.get_nowait()
                        except queue.Empty:
                            break
                        nxt_weight = self._item_weight(nxt)
                        nxt_bytes = self._item_bytes(nxt)
                        if (
                            _answered_item(nxt) == first_answered
                            and weight + nxt_weight <= self._max_coalesce_events
                            and total_bytes + nxt_bytes <= self._max_coalesce_bytes
                        ):
                            items.append(nxt)
                            from_queue += 1
                            weight += nxt_weight
                            total_bytes += nxt_bytes
                        else:
                            self._pending_next = nxt
                            break
                claim: _Claim[ItemT] = _Claim(items)
                self._claim = claim
                self._in_flight += len(items)
            delivered_n = 0
            spilled_n = 0
            error_n = len(items)
            try:
                delivered_n, spilled_n, error_n = self._attempt(claim)
            finally:
                with self._lock:
                    # Items close() took over are counted there, not here.
                    if claim.state != _TAKEN:
                        claim.state = _SETTLED
                        if self._claim is claim:
                            self._claim = None
                        self._in_flight -= len(claim.items)
                        self.delivered += delivered_n
                        self.spilled += spilled_n
                        self.dropped_error += error_n
                        self._last_delivered_ok = delivered_n > 0 and spilled_n == 0 and error_n == 0
                        self._settled.notify_all()
                for _ in range(from_queue):
                    self._queue.task_done()

    def _attempt(self, claim: _Claim[ItemT]) -> tuple[int, int, int]:
        """Deliver claimed item(s); returns ``(delivered, spilled, error)``."""
        count = len(claim.items)
        payload = (
            claim.items[0]
            if count == 1 or self._coalesce is None
            else self._coalesce(claim.items)
        )
        try:
            self._deliver(payload)
            return (count, 0, 0)
        except DeliveryUnreachable as error:
            if self._spill is not None:
                with self._lock:
                    # Not once close() took it over (it spills it), nor when the
                    # receiver answered for it at an earlier attempt.
                    mine = claim.state == _DELIVERING and not claim.answered
                    if mine:
                        claim.state = _SPILLING
                if mine:
                    written = self._spill_items(claim.items)
                    spilled_n = sum(written)
                    if spilled_n == count:
                        return (0, spilled_n, 0)
                    if spilled_n > 0:
                        self._diagnose(f"proxy: telemetry delivery failed: {error}")
                        return (0, spilled_n, count - spilled_n)
            self._diagnose(f"proxy: telemetry delivery failed: {error}")
            return (0, 0, count)
        except Exception as error:  # noqa: BLE001 - a failure must not kill the worker
            if count > 1:
                # A coalesced POST may have failed due to combined size (413) or
                # one bad sibling; isolate each original batch (deduped by event_id).
                return self._deliver_individually(claim)
            self._diagnose(f"proxy: telemetry delivery failed: {error}")
            return (0, 0, count)

    def _deliver_individually(self, claim: _Claim[ItemT]) -> tuple[int, int, int]:
        delivered_n = 0
        spilled_n = 0
        error_n = 0
        for item in claim.items:
            with self._lock:
                if claim.state == _TAKEN:
                    break
            try:
                self._deliver(item)
                delivered_n += 1
            except DeliveryUnreachable as error:
                spilled = False
                if self._spill is not None:
                    with self._lock:
                        mine = claim.state == _DELIVERING and not claim.answered
                    if mine and self._spill_items([item])[0]:
                        spilled = True
                        spilled_n += 1
                if not spilled:
                    self._diagnose(f"proxy: telemetry delivery failed: {error}")
                    error_n += 1
            except Exception as error:  # noqa: BLE001
                self._diagnose(f"proxy: telemetry delivery failed: {error}")
                error_n += 1
        return (delivered_n, spilled_n, error_n)

    def mark_answered(self) -> None:
        """Record that the receiver answered for the item being delivered.

        For the ``deliver`` callable, on the worker thread (a call from any
        other thread does nothing): an attempt the receiver answered (a 2xx or
        4xx status, a cut connection on a live endpoint; not a 5xx, which left
        the item unstored) makes the item final, so it is never spilled,
        neither when a later attempt cannot reach the receiver nor when
        ``close()`` takes it over; there it is counted as dropped.
        """
        if threading.current_thread() is not self._thread:
            return
        with self._lock:
            if self._claim is not None:
                self._claim.answered = True

    def _spill_items(self, items: Sequence[ItemT]) -> list[bool]:
        """Per item, whether the spill callable wrote it (none on any failure)."""
        if self._spill is None or not items:
            return [False] * len(items)
        try:
            result = self._spill(list(items))
        except Exception as error:  # noqa: BLE001 - a spill failure is a counted drop
            self._diagnose(f"proxy: telemetry spill failed: {error}")
            return [False] * len(items)
        return _written_flags(result, len(items))

    def spill_now(self, item: ItemT) -> bool:
        """Spill an item that never entered the queue (a direct report whose
        receiver was unreachable). Counted as enqueued and spilled when written;
        when not, nothing is counted and the caller keeps the item."""
        if not self._spill_items([item])[0]:
            return False
        with self._lock:
            self.enqueued += 1
            self.spilled += 1
        return True

    # -- lifecycle / health -------------------------------------------------

    def close(self, timeout: float = DEFAULT_CLOSE_TIMEOUT_SECONDS) -> dict[str, Any]:
        """Stop the worker, flushing what can be delivered within ``timeout``.

        Items still queued when the bound expires are released and counted as
        ``dropped_shutdown``. An item already being delivered when the bound
        expires is not interrupted (it may still complete and count as
        delivered); it is visible as ``pending`` in the returned snapshot.

        With a ``spill`` callable, the items still queued and the one in flight
        are spilled instead, in a single call after the bound (one durable
        write, so shutdown takes no longer), and counted as ``spilled``; the
        worker no longer counts the in-flight one. An item the receiver already
        answered for (in flight, or enqueued as ``answered``) is not spilled but
        counted as ``dropped_shutdown``, like what the spill could not write.
        When the worker is spilling its item at that moment, close() waits for
        that write, but only until the bound expires, and leaves the count to
        the worker. A write still running then (a stalled disk: an ``fsync``
        that does not return) would hold up any other spill too, so the queued
        items are counted as ``dropped_shutdown`` instead, and close() returns
        on time; the item the worker writes stays ``pending`` until it is done.
        """
        with self._lock:
            self._closed = True
            self._wakeup.notify_all()
        deadline = time.monotonic() + max(0.0, timeout)
        self._thread.join(timeout=max(0.0, deadline - time.monotonic()))
        left: list[ItemT] = []
        answered = 0
        drained = 0
        stalled = False
        with self._lock:
            # From here on the worker takes nothing more from the queue.
            self._abandoned = True
            claim = self._claim
            if self._spill is not None and claim is not None:
                while claim.state == _SPILLING:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        break
                    self._settled.wait(remaining)
                if claim.state == _SPILLING:
                    # The worker still writes it and counts it when done.
                    stalled = True
                elif claim.state == _DELIVERING:
                    claim.state = _TAKEN
                    self._claim = None
                    self._in_flight -= len(claim.items)
                    if claim.answered:
                        answered += len(claim.items)
                    else:
                        left.extend(claim.items)
            if self._pending_next is not None:
                item = self._pending_next
                self._pending_next = None
                drained += 1
                if self._spill is not None:
                    if _answered_item(item):
                        answered += 1
                    else:
                        left.append(item)
                self._queue.task_done()
            while True:
                try:
                    item = self._queue.get_nowait()
                except queue.Empty:
                    break
                drained += 1
                if self._spill is not None:
                    if _answered_item(item):
                        answered += 1
                    else:
                        left.append(item)
                self._queue.task_done()
        if self._spill is None:
            spilled = 0
            lost = drained
        elif stalled:
            spilled = 0
            lost = len(left) + answered
            if left:
                self._diagnose(
                    "proxy: a telemetry spill did not finish within the shutdown window; "
                    f"{len(left)} queued item(s) are dropped instead of waiting for it"
                )
        else:
            spilled = sum(self._spill_items(left))
            lost = len(left) - spilled + answered
        if spilled or lost:
            with self._lock:
                self.spilled += spilled
                self.dropped_shutdown += lost
        return self.snapshot()

    def snapshot(self) -> dict[str, Any]:
        """Return a consistent health/coverage dict for logging."""
        with self._lock:
            enqueued = self.enqueued
            delivered = self.delivered
            dropped_full = self.dropped_full
            dropped_error = self.dropped_error
            dropped_shutdown = self.dropped_shutdown
            spilled = self.spilled
            in_flight = self._in_flight
            pending_next = 1 if self._pending_next is not None else 0
            closed = self._closed
        dropped = dropped_full + dropped_error + dropped_shutdown
        snapshot = {
            "capacity": self.capacity,
            "enqueued": enqueued,
            "delivered": delivered,
            "dropped_full": dropped_full,
            "dropped_error": dropped_error,
            "dropped_shutdown": dropped_shutdown,
            "dropped": dropped,
            "pending": self._queue.qsize() + pending_next + in_flight,
            "closed": closed,
            "worker_alive": self._thread.is_alive(),
            # Spilled items are recoverable, not lost: they never make it unhealthy.
            "healthy": dropped == 0,
        }
        if self._spill is not None:
            snapshot["spilled"] = spilled
        return snapshot

    # -- internals ----------------------------------------------------------

    def _diagnose(self, message: str) -> None:
        if self._diagnostics is not None:
            self._diagnostics(message)
