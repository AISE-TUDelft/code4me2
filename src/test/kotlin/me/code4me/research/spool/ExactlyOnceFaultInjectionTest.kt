package me.code4me.research.spool

import me.code4me.research.fixedClock
import me.code4me.research.fixedWallClock
import me.code4me.research.testing.UiTestHooks
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventBuilder
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.exists
import kotlin.io.path.fileSize

/**
 * Issue 11 (R6, R7): exactly-once delivery under injected faults, with the real [SpoolUploader] and
 * [DurableSpool] against [FakeIngestionServer], which deduplicates by batch id and event id like the
 * server. Every scenario ends the same way: the server's stored set equals the set the spool
 * captured, no event id was committed twice, and nothing is left pending.
 *
 * Related client-side tests in `SpoolTest.kt` (`SpoolUploaderTest`) script single responses and
 * assert what the client does; these drive whole outages against server semantics and assert what
 * the server ends up storing: `a lost-ack retry of the same pending set reuses the batch id` (here:
 * the receipt really was committed), `a 5xx retains everything and schedules a backoff that defers
 * the next attempt` (here: 524/502/503 until recovery), `a new uploader over the same spool
 * directory resumes pending records` (here: the files a kill leaves mid-upload or mid-compaction),
 * `a refreshed capability clears a prior revoked state and delivery resumes with it` (here: an
 * expired capability, a rotation and an expired login with events spooling meanwhile).
 */
class ExactlyOnceFaultInjectionTest {
    private val now = AtomicLong(START_MS)
    private val clock: () -> Long = { now.get() }
    private val server = FakeIngestionServer()
    private val directory: Path = Files.createTempDirectory("exactly-once")

    @AfterEach
    fun closeServer() {
        server.close()
    }

    // ------------------------------------------------------------------
    // Scenario 1: the server committed, the answer was lost; the client retries.
    // ------------------------------------------------------------------

    @Test
    fun `a committed batch whose answer was lost is retried with the same batch id and stored once`() {
        for (transparentRetry in listOf(false, true)) {
            val server = FakeIngestionServer()
            try {
                val spool = DurableSpool(Files.createTempDirectory("lost-answer"), clock = clock)
                val captured = appendEvents(spool, 60, session = SESSION_A)
                // The first three batch requests are stored and their answer dropped.
                server.fault = { request -> if (request.index < 3) FakeIngestionServer.Fault.CommitThenDrop else FakeIngestionServer.Fault.None }
                val uploader = uploader(spool, server, httpClient(retryOnConnectionFailure = transparentRetry))

                drain(uploader, spool)

                assertExactlyOnce(server, captured, spool, "transparentRetry=$transparentRetry")
                assertTrue(server.receiptReplays.get() >= 1, "a retried batch must be answered from its receipt (transparentRetry=$transparentRetry)")
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `events appended between a lost answer and the retry change the batch and are still stored once`() {
        val spool = DurableSpool(directory, clock = clock)
        val captured = appendEvents(spool, 10, session = SESSION_A).toMutableSet()
        server.fault = { request -> if (request.index == 0) FakeIngestionServer.Fault.CommitThenDrop else FakeIngestionServer.Fault.None }
        val uploader = uploader(spool, server, httpClient(retryOnConnectionFailure = false))

        val first = uploader.uploadOnce()
        assertTrue(first.retryable > 0, "the dropped answer is a retryable failure: $first")
        assertEquals(10, server.storedIds().size, "the server committed the batch before the answer was lost")
        captured += appendEvents(spool, 7, session = SESSION_A)

        drain(uploader, spool)

        // The retry was a different batch (17 events): the first 10 came back as duplicates.
        assertEquals(0, server.receiptReplays.get())
        assertExactlyOnce(server, captured, spool)
    }

    // ------------------------------------------------------------------
    // Scenario 2: a proxy in front of the backend answers 524/502/503, then recovers.
    // ------------------------------------------------------------------

    @Test
    fun `524, 502 and 503 answers for several uploads keep everything until the backend recovers`() {
        val spool = DurableSpool(directory, clock = clock)
        val captured = appendEvents(spool, 120, session = SESSION_A)
        val statuses = listOf(524, 502, 503, 524, 503, 502, 524)
        server.fault = { request ->
            if (request.index < statuses.size) FakeIngestionServer.Fault.Status(statuses[request.index]) else FakeIngestionServer.Fault.None
        }
        val uploader = uploader(spool, server)

        drain(uploader, spool)

        assertEquals(statuses.size, server.refusals.get(), "every refused upload stored nothing")
        assertExactlyOnce(server, captured, spool)
    }

    // ------------------------------------------------------------------
    // Scenario 3: the IDE is killed during an upload and during a compaction.
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun `a kill while the server holds a committed upload loses and duplicates nothing after a restart`() {
        val before = DurableSpool(directory, clock = clock)
        val captured = appendEvents(before, 40, session = SESSION_A).toMutableSet()
        val hold = FakeIngestionServer.Fault.CommitThenHold()
        server.fault = { request -> if (request.index == 0) hold else FakeIngestionServer.Fault.None }
        val dying = uploader(before, server, httpClient(retryOnConnectionFailure = false))
        val inFlight = Thread { dying.uploadOnce() }.apply { start() }
        assertTrue(hold.committed.await(20, TimeUnit.SECONDS), "the first batch never reached the server")

        // SIGKILL: what is on disk at this instant is all the restarted IDE gets.
        val afterKill = snapshot(directory, "after-kill-upload")
        val restarted = DurableSpool(afterKill, clock = clock)
        assertEquals(40, restarted.pending().size, "nothing was acknowledged before the kill")
        captured += appendEvents(restarted, 5, session = SESSION_A)
        drain(uploader(restarted, server), restarted)

        assertExactlyOnce(server, captured, restarted)
        hold.release.countDown()
        inFlight.join(10_000)
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun `a kill inside a compaction, before or after the log is replaced, loses and duplicates nothing`() {
        val live = DurableSpool(directory, clock = clock)
        val captured = appendEvents(live, 50, session = SESSION_A).toMutableSet()
        drain(uploader(live, server), live)
        captured += appendEvents(live, 12, session = SESSION_A)
        assertEquals(12, live.pending().size)

        // Hold the compaction after it wrote spool.log.tmp (the UI-test switch, set for this spool only).
        live.uiTestHooks = UiTestHooks.forTest(compactionPauseMs = 30_000)
        val compaction = Thread { runCatching { live.compact() } }.apply { start() }
        val temporary = directory.resolve("spool.log.tmp")
        // Not "the file has bytes" (that can be mid-write): the compaction thread is inside the pause,
        // which it enters only after spool.log.tmp was written and synced in full.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (!compaction.isHeldInsideThePause() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(compaction.isHeldInsideThePause(), "the compaction never reached its pause")
        assertTrue(temporary.exists() && temporary.fileSize() > 0, "the compaction never wrote spool.log.tmp")

        // Kill point 1: the new log is written but not yet moved over spool.log.
        val beforeMove = snapshot(directory, "kill-before-move")
        // Kill point 2: the move happened, the acknowledgement cursor was not yet truncated.
        val afterMove = snapshot(directory, "kill-after-move")
        Files.move(afterMove.resolve("spool.log.tmp"), afterMove.resolve("spool.log"), StandardCopyOption.REPLACE_EXISTING)
        compaction.interrupt()
        compaction.join(10_000)

        for (state in listOf(beforeMove, afterMove)) {
            val stored = server.storedIds()
            val restarted = DurableSpool(state, clock = clock)
            assertEquals(12, restarted.pending().size, "${state.fileName}: exactly the unacknowledged records survive")
            val restartServer = FakeIngestionServer()
            try {
                // Replay what the real server already holds, then drain the restarted spool into it.
                val replay = DurableSpool(Files.createTempDirectory("replay"), clock = clock)
                replay.appendAll(stored.map { id -> eventsById.getValue(id) })
                drain(uploader(replay, restartServer), replay)
                drain(uploader(restarted, restartServer), restarted)
                assertExactlyOnce(restartServer, captured, restarted, state.fileName.toString())
                // The restarted spool compacts cleanly over the stale temporary file.
                restarted.compact()
                assertEquals(0, restarted.stats().totalCount)
            } finally {
                restartServer.close()
            }
        }
    }

    // ------------------------------------------------------------------
    // Scenario 4: the laptop sleeps past the capability lifetime; the session rotates.
    // ------------------------------------------------------------------

    @Test
    fun `a sleep past the capability lifetime and a rotation lose nothing and keep every event in its own session`() {
        val capabilities = CapabilityAuthority()
        server.capabilityValid = capabilities::valid
        server.sessionAllowed = capabilities::sessionAllowed
        val spool = DurableSpool(directory, clock = clock)
        val sessionOf = HashMap<String, String>()
        val capA = capabilities.issue(SESSION_A)
        val uploader = uploader(spool, server, capability = capA, researchSessionId = SESSION_A)
        appendEvents(spool, 30, session = SESSION_A).forEach { sessionOf[it] = SESSION_A }
        drain(uploader, spool)
        appendEvents(spool, 20, session = SESSION_A).forEach { sessionOf[it] = SESSION_A }

        // Sleep: 20 minutes pass, the 15-minute capability is gone.
        now.addAndGet(20 * 60_000L)
        val refused = uploader.uploadOnce()
        assertTrue(refused.revoked, "an expired capability is refused: $refused")
        assertEquals(20, spool.pending().size, "nothing is deleted while refused")
        assertFalse(uploader.uploadOnce().attempted, "a refused uploader waits for a new capability")

        // The manager re-bootstraps: session A ended, session B starts with a new capability.
        capabilities.close(SESSION_A)
        val capB = capabilities.issue(SESSION_B)
        assertTrue(uploader.updateCapability(capB))
        appendEvents(spool, 25, session = SESSION_B).forEach { sessionOf[it] = SESSION_B }

        drain(uploader, spool)

        assertExactlyOnce(server, sessionOf.keys, spool)
        server.stored().forEach { event ->
            assertEquals(sessionOf[event.eventId], event.researchSessionId, "event ${event.eventId} changed session")
        }
    }

    // ------------------------------------------------------------------
    // Scenario 5: the login expires; events keep spooling; after sign-in they upload.
    // ------------------------------------------------------------------

    @Test
    fun `while the login is expired events keep spooling without uploads and all upload after sign-in`() {
        val capabilities = CapabilityAuthority()
        server.capabilityValid = capabilities::valid
        val spool = DurableSpool(directory, clock = clock)
        val uploader = uploader(spool, server, capability = capabilities.issue(SESSION_A), researchSessionId = SESSION_A)
        val captured = appendEvents(spool, 15, session = SESSION_A).toMutableSet()
        drain(uploader, spool)

        // The login expired: the capability runs out and cannot be renewed. The uploader finds out
        // at its next upload, which needs something to send.
        now.addAndGet(16 * 60_000L)
        captured += appendEvents(spool, 10, session = SESSION_A)
        assertTrue(uploader.uploadOnce().revoked)
        val requestsWhileSignedOut = server.requests.get()
        repeat(11) {
            now.addAndGet(5 * 60_000L)
            captured += appendEvents(spool, 10, session = SESSION_A)
            assertFalse(uploader.uploadOnce().attempted, "no upload is attempted while signed out")
        }
        assertEquals(requestsWhileSignedOut, server.requests.get(), "a signed-out IDE sends nothing")
        assertEquals(120, spool.pending().size, "an hour of events waits in the spool")

        // Sign-in: the manager bootstraps again and hands over a fresh capability.
        assertTrue(uploader.updateCapability(capabilities.issue(SESSION_A)))
        drain(uploader, spool)

        assertExactlyOnce(server, captured, spool)
    }

    // ------------------------------------------------------------------
    // Scenario 7: offline for an hour of activity, then online.
    // ------------------------------------------------------------------

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    fun `an hour offline with activity, then online, uploads everything once and compacts`() {
        val spool = DurableSpool(directory, clock = clock)
        val backoff = RetryBackoff(baseDelayMs = 1_000, maxDelayMs = 60_000, jitterSource = { 0.0 })
        val uploader = uploader(spool, server, backoff = backoff)
        val captured = LinkedHashSet<String>()
        server.goOffline()
        var attempts = 0
        repeat(600) {
            now.addAndGet(6_000L)
            captured += appendEvents(spool, 1, session = SESSION_A)
            val result = uploader.uploadOnce()
            if (result.attempted) {
                attempts++
                assertTrue(result.retryable > 0, "offline uploads are retryable: $result")
                assertTrue((result.backoffMs ?: 0L) <= 60_000L, "the backoff is capped: $result")
            }
        }
        // 1 s doubling to the 60 s cap with equal jitter (half to full delay; jitter 0 here = 30 s):
        // about two attempts a minute, never one per event (600).
        assertTrue(attempts in 60..200, "the uploader kept trying, backed off: $attempts attempts in an hour")
        assertEquals(600, spool.pending().size)

        server.goOnline()
        drain(uploader, spool)

        assertExactlyOnce(server, captured, spool)
        // The uploader compacts once 500 acknowledged records accumulated.
        assertTrue(spool.stats().totalCount < 600, "the acknowledged hour was compacted: ${spool.stats()}")
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Issues and checks 15-minute capabilities against the shared fake clock, like the bootstrap signer. */
    private inner class CapabilityAuthority {
        private val issued = HashMap<String, Long>()
        private val closedAt = HashMap<String, Long>()

        fun issue(session: String): Map<String, Any?> {
            val id = UUID.randomUUID().toString()
            val expires = now.get() + CAPABILITY_TTL_MS
            issued[id] = expires
            return linkedMapOf(
                "capability_id" to id,
                "research_session_id" to session,
                "enrollment_id" to ENROLLMENT,
                "expires_at_ms" to expires,
            )
        }

        fun close(session: String) {
            closedAt[session] = now.get()
        }

        fun valid(capability: Map<String, Any?>): Boolean {
            val expires = issued[capability["capability_id"] as? String] ?: return false
            return expires > now.get()
        }

        /** The capability's own session, or an ended session of the same enrollment within its grace. */
        fun sessionAllowed(
            capability: Map<String, Any?>,
            eventSession: String?,
        ): Boolean {
            if (eventSession == null || eventSession == capability["research_session_id"]) return true
            val ended = closedAt[eventSession] ?: return false
            return capability["enrollment_id"] == ENROLLMENT && now.get() <= ended + SESSION_GRACE_MS
        }
    }

    private val eventsById = HashMap<String, CanonicalEvent>()
    private var emitterCounter = 0

    private fun appendEvents(
        spool: DurableSpool,
        count: Int,
        session: String,
    ): Set<String> {
        val builder =
            CanonicalEventBuilder(
                emitterId = "acp-proxy:fault-${emitterCounter++}",
                source = EventSource.ACP,
                normalizerVersion = "fault-v1",
                clock = fixedClock("fault", 1L),
                eventIdFactory = { UUID.randomUUID().toString() },
                wallClock = fixedWallClock(),
            )
        val ids = LinkedHashSet<String>()
        repeat(count) { index ->
            val event =
                builder.build(
                    eventType = CanonicalEventTypes.TOOL_STARTED,
                    payload = mapOf("tool" to "t$index"),
                    studyId = "study-1",
                    enrollmentId = ENROLLMENT,
                    researchSessionId = session,
                    agentRunId = RUN,
                )
            spool.append(event)
            eventsById[event.eventId] = event
            ids += event.eventId
        }
        return ids
    }

    private fun httpClient(retryOnConnectionFailure: Boolean = true): OkHttpClient =
        OkHttpClient
            .Builder()
            .retryOnConnectionFailure(retryOnConnectionFailure)
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

    private fun uploader(
        spool: DurableSpool,
        server: FakeIngestionServer,
        client: OkHttpClient = httpClient(),
        capability: Map<String, Any?> = linkedMapOf("capability_id" to "cap-static"),
        researchSessionId: String? = null,
        backoff: RetryBackoff = RetryBackoff(baseDelayMs = 100, maxDelayMs = 800, jitterSource = { 0.0 }),
    ): SpoolUploader =
        SpoolUploader(
            spool = spool,
            serverBaseUrl = server.baseUrl,
            sessionCapability = capability,
            clientInstanceId = "client-fault",
            httpClient = client,
            maxEventsPerBatch = 25,
            backoff = backoff,
            clock = clock,
            researchSessionId = researchSessionId,
        )

    /** Upload until nothing is pending, advancing the fake clock past every backoff; bounded. */
    private fun drain(
        uploader: SpoolUploader,
        spool: DurableSpool,
    ) {
        repeat(500) {
            if (spool.pending(1).isEmpty()) return
            val result = uploader.uploadOnce()
            assertFalse(result.revoked, "the drain was refused: $result")
            val retryAt = result.retryAtEpochMs
            if (retryAt != null && retryAt > now.get()) now.set(retryAt)
        }
        throw AssertionError("the spool did not drain: ${spool.pending().size} pending")
    }

    private fun assertExactlyOnce(
        server: FakeIngestionServer,
        captured: Set<String>,
        spool: DurableSpool,
        label: String = "",
    ) {
        val stored = server.storedIds()
        assertEquals(emptyMap<String, Int>(), server.duplicateCommits(), "$label: an event id was committed twice")
        assertEquals(captured - stored, emptySet<String>(), "$label: captured events the server never stored")
        assertEquals(stored - captured, emptySet<String>(), "$label: the server stored events nobody captured")
        assertEquals(captured.size, server.stored().size, "$label: stored count")
        assertTrue(spool.pending().isEmpty(), "$label: ${spool.pending().size} events left pending")
    }

    /** Whether this thread sleeps in [UiTestHooks.pauseInsideCompaction]. */
    private fun Thread.isHeldInsideThePause(): Boolean =
        state == Thread.State.TIMED_WAITING && stackTrace.any { it.methodName == "pauseInsideCompaction" }

    /** A copy of [source] as a SIGKILL leaves it on disk: every file at this instant, nothing after. */
    private fun snapshot(
        source: Path,
        name: String,
    ): Path {
        val target = Files.createTempDirectory(name)
        Files.list(source).use { files ->
            files.filter { Files.isRegularFile(it) }.forEach { file ->
                Files.copy(file, target.resolve(file.fileName.toString()), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        return target
    }

    private companion object {
        const val START_MS = 1_766_102_400_000L // 2026-12-19T00:00:00Z
        const val CAPABILITY_TTL_MS = 15 * 60_000L
        const val SESSION_GRACE_MS = 6 * 60 * 60_000L
        const val ENROLLMENT = "enrollment-1"
        const val SESSION_A = "session-a"
        const val SESSION_B = "session-b"
        const val RUN = "run-1"
    }
}
