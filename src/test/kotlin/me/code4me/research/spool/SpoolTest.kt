package me.code4me.research.spool

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import me.code4me.research.IdSequence
import me.code4me.research.builder
import me.code4me.research.fixedClock
import me.code4me.research.spool.DurableSpool
import me.code4me.research.spool.RetryBackoff
import me.code4me.research.spool.SpoolRecord
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventBuilder
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Timeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// --------------------------------------------------------------------------
// BatchAckTest.kt
// --------------------------------------------------------------------------

class BatchAckTest {
    private fun records(
        directory: java.nio.file.Path,
        count: Int,
    ): Pair<DurableSpool, List<SpoolRecord>> {
        val spool = DurableSpool(directory)
        val builder =
            CanonicalEventBuilder(
                emitterId = "acp-proxy",
                source = EventSource.ACP,
                normalizerVersion = "generic-acp-v1",
                clock = fixedClock("clock-acp", 1L),
                eventIdFactory = IdSequence("evt")::next,
            )
        val appended = (1..count).map { spool.append(builder.build(eventType = CanonicalEventTypes.TOOL_STARTED)) }
        return spool to appended
    }

    @Test
    fun `a null acknowledgement is never treated as accepted`() {
        val directory = Files.createTempDirectory("batch-null-ack")
        val (spool, appended) = records(directory, 2)
        val handler = BatchAckHandler(spool)

        val result = handler.apply(null)

        assertEquals(0, result.acknowledgedCount)
        assertTrue(result.acknowledgedIds.isEmpty())
        assertEquals(appended.map { it.eventId }, spool.pending().map { it.eventId })
    }

    @Test
    fun `accepted and duplicate ids are deleted while other dispositions are retained`() {
        val directory = Files.createTempDirectory("batch-ack")
        val (spool, appended) = records(directory, 4)
        val handler = BatchAckHandler(spool)
        val ack =
            TelemetryBatchAckV1(
                receiptId = "receipt-1",
                serverTime = "2026-01-01T00:00:01Z",
                accepted = listOf(appended[0].eventId),
                duplicate = listOf(appended[1].eventId),
                rejected = listOf(appended[3].eventId),
                retryable = listOf(appended[2].eventId),
            )

        val result = handler.apply(ack)

        assertEquals(2, result.acknowledgedCount)
        assertEquals(setOf(appended[0].eventId, appended[1].eventId), result.acknowledgedIds.toSet())
        assertEquals(listOf(appended[3].eventId), result.rejectedIds)
        assertEquals(listOf(appended[2].eventId), result.retryableIds)
        // Accepted/duplicate are removed; retryable and rejected stay spooled.
        assertEquals(
            listOf(appended[2].eventId, appended[3].eventId),
            spool.pending().map { it.eventId },
        )
    }

    @Test
    fun `empty acknowledgement removes nothing`() {
        val directory = Files.createTempDirectory("batch-empty-ack")
        val (spool, appended) = records(directory, 1)
        val handler = BatchAckHandler(spool)

        val result = handler.apply(TelemetryBatchAckV1(receiptId = "receipt-1", serverTime = "now"))

        assertEquals(0, result.acknowledgedCount)
        assertEquals(appended.map { it.eventId }, spool.pending().map { it.eventId })
    }

    @Test
    fun `retryable ids stay spooled and receive capped exponential backoff`() {
        val directory = Files.createTempDirectory("batch-retry")
        val (spool, appended) = records(directory, 1)
        val eventId = appended.first().eventId
        var now = 10_000L
        val handler =
            BatchAckHandler(
                spool = spool,
                backoff = RetryBackoff(baseDelayMs = 1_000L, maxDelayMs = 8_000L, jitterSource = { 1.0 }),
                clock = { now },
            )
        val ack =
            TelemetryBatchAckV1(
                receiptId = "receipt-1",
                serverTime = "now",
                retryable = listOf(eventId),
            )

        val first = handler.apply(ack)
        assertEquals(1_000L, first.retryDelaysMs[eventId])
        assertEquals(1, handler.attemptFor(eventId))
        assertEquals(11_000L, handler.nextAttemptAt(eventId))
        assertEquals(listOf(eventId), spool.pending().map { it.eventId })

        now = 11_000L
        assertTrue(handler.isReady(eventId))
        val second = handler.apply(ack)
        assertEquals(2_000L, second.retryDelaysMs[eventId])
        assertEquals(2, handler.attemptFor(eventId))
        assertEquals(13_000L, handler.nextAttemptAt(eventId))
        assertFalse(handler.isReady(eventId, 12_999L))
        assertTrue(handler.isReady(eventId, 13_000L))
    }

    @Test
    fun `backoff is deterministic for an injected jitter source`() {
        val fullJitter = RetryBackoff(baseDelayMs = 1_000L, maxDelayMs = 8_000L, jitterSource = { 1.0 })
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 8_000L), (1..5).map { fullJitter.delayForAttempt(it) })

        val noJitter = RetryBackoff(baseDelayMs = 1_000L, maxDelayMs = 8_000L, jitterSource = { 0.0 })
        assertEquals(listOf(500L, 1_000L, 2_000L, 4_000L, 4_000L), (1..5).map { noJitter.delayForAttempt(it) })
    }

    @Test
    fun `batch builder groups records into bounded batches`() {
        val directory = Files.createTempDirectory("batch-build")
        val (_, appended) = records(directory, 5)
        val builder = TelemetryBatchBuilder(maxEventsPerBatch = 2, batchIdFactory = IdSequence("batch")::next)

        val single = builder.build(appended, sessionCapability = "capability", clientInstanceId = "client-1")
        assertEquals(2, single.size)
        assertEquals(listOf("batch-1"), listOf(single.batchId))
        assertEquals("1", single.protocolVersion)
        assertEquals("1", single.telemetrySchemaVersion)
        assertEquals("capability", single.sessionCapability)

        val batches = builder.buildBatches(appended, sessionCapability = "capability", clientInstanceId = "client-1")
        assertEquals(listOf(2, 2, 1), batches.map { it.size })
        assertEquals(appended.map { it.eventId }, batches.flatMap { batch -> batch.events.map { it.eventId } })
    }
}

// --------------------------------------------------------------------------
// DurableSpoolTest.kt
// --------------------------------------------------------------------------

class DurableSpoolTest {
    private fun eventBuilder(): CanonicalEventBuilder =
        CanonicalEventBuilder(
            emitterId = "ide-emitter",
            source = EventSource.IDE,
            normalizerVersion = "generic-v1",
            clock = fixedClock("clock-ide", 1L),
            eventIdFactory = IdSequence("evt")::next,
        )

    private fun events(count: Int): List<CanonicalEvent> {
        val builder = eventBuilder()
        return (1..count).map { builder.build(eventType = CanonicalEventTypes.IDE_FILE_OPENED) }
    }

    @Test
    fun `append then pending then acknowledge`() {
        val directory = Files.createTempDirectory("spool-basic")
        val spool = DurableSpool(directory)
        val (first, second, third) = events(3)

        spool.append(first)
        spool.append(second)
        spool.append(third)

        assertEquals(listOf(first.eventId, second.eventId, third.eventId), spool.pending().map { it.eventId })

        assertEquals(1, spool.acknowledge(listOf(second.eventId)))
        assertEquals(0, spool.acknowledge(listOf(second.eventId)))
        assertEquals(listOf(first.eventId, third.eventId), spool.pending().map { it.eventId })
        assertEquals(2, spool.stats().pendingCount)
    }

    @Test
    fun `a duplicate event id is delivered once and acknowledged once`() {
        val directory = Files.createTempDirectory("spool-duplicate")
        val spool = DurableSpool(directory)
        val event = eventBuilder().build(eventType = CanonicalEventTypes.IDE_FILE_OPENED)

        // The same id is durably appended twice (at-least-once producer).
        spool.append(event)
        spool.append(event)

        // Delivery is exactly-once even though the log holds the id twice.
        assertEquals(listOf(event.eventId), spool.pending().map { it.eventId })
        assertEquals(1, spool.acknowledge(listOf(event.eventId)))
        assertEquals(0, spool.acknowledge(listOf(event.eventId)))
        assertTrue(spool.pending().isEmpty())

        // Compaction removes every copy of the acknowledged id and re-delivers none.
        assertEquals(0, spool.compact().pendingCount)
        assertTrue(spool.pending().isEmpty())
    }

    @Test
    fun `reopen after restart returns exactly the un-acknowledged records once each`() {
        val directory = Files.createTempDirectory("spool-restart")
        val (first, second, third) = events(3)
        val spool = DurableSpool(directory)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        spool.acknowledge(listOf(second.eventId))

        val reopened = DurableSpool(directory)
        val pending = reopened.pending()
        assertEquals(setOf(first.eventId, third.eventId), pending.map { it.eventId }.toSet())
        assertEquals(2, pending.size)
        // Re-reading must not duplicate or resurrect acknowledged records.
        assertEquals(2, reopened.pending().size)
    }

    @Test
    fun `truncated or corrupt tail is quarantined and prior records survive`() {
        val directory = Files.createTempDirectory("spool-corrupt")
        val (first, second) = events(2)
        val spool = DurableSpool(directory)
        spool.append(first)
        spool.append(second)
        Files.write(
            directory.resolve("spool.log"),
            """{"record_version":"1","event_id":""".toByteArray(StandardCharsets.UTF_8),
            StandardOpenOption.APPEND,
        )

        val reopened = DurableSpool(directory)
        assertEquals(listOf(first.eventId, second.eventId), reopened.pending().map { it.eventId })
        val quarantined = quarantineFiles(directory)
        assertFalse(quarantined.isEmpty())
        val quarantinedText = Files.readAllBytes(quarantined.first()).toString(StandardCharsets.UTF_8)
        assertTrue(quarantinedText.contains("record_version"))
    }

    @Test
    fun `a corrupt line in the middle keeps the valid records after it`() {
        val directory = Files.createTempDirectory("spool-corrupt-middle")
        val (first, second, third) = events(3)
        val spool = DurableSpool(directory)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        val logFile = directory.resolve("spool.log")
        val lines = Files.readAllLines(logFile, StandardCharsets.UTF_8)
        val corrupted = (listOf(lines[0], "{not a record", lines[1], lines[2]).joinToString("\n") + "\n")
        Files.write(logFile, corrupted.toByteArray(StandardCharsets.UTF_8))

        val reopened = DurableSpool(directory)

        assertEquals(
            listOf(first.eventId, second.eventId, third.eventId),
            reopened.pending().map { it.eventId },
        )
        val quarantined = quarantineFiles(directory)
        assertFalse(quarantined.isEmpty())
        assertTrue(
            Files.readAllBytes(quarantined.first()).toString(StandardCharsets.UTF_8).contains("not a record"),
        )
        // The corrupt line is durably removed from the log without truncating it.
        assertFalse(
            Files.readAllBytes(logFile).toString(StandardCharsets.UTF_8).contains("not a record"),
        )
    }

    @Test
    fun `the default spool quota is bounded`() {
        assertEquals(128L * 1024 * 1024, DurableSpool.DEFAULT_MAX_BYTES)
    }

    @Test
    fun `quota compaction removes only acknowledged records`() {
        val directory = Files.createTempDirectory("spool-quota")
        val (first, second, third) = events(3)
        val spool = DurableSpool(directory, maxRecords = 1)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        spool.acknowledge(listOf(first.eventId))

        val stats = spool.compact()

        assertEquals(listOf(second.eventId, third.eventId), spool.pending().map { it.eventId })
        assertEquals(2, stats.pendingCount)
        assertTrue(stats.quotaExceeded)
        assertTrue(stats.indicators.contains(DurableSpool.QUOTA_INDICATOR))
        assertTrue(Files.exists(directory.resolve(DurableSpool.QUOTA_INDICATOR)))
    }

    @Test
    fun `quota indicator clears once back under the limit`() {
        val directory = Files.createTempDirectory("spool-quota-clear")
        val (first, second) = events(2)
        val spool = DurableSpool(directory, maxRecords = 1)
        spool.append(first)
        spool.append(second)
        assertTrue(spool.stats().quotaExceeded)

        spool.acknowledge(listOf(first.eventId))
        val stats = spool.compact()

        assertFalse(stats.quotaExceeded)
        assertTrue(stats.indicators.isEmpty())
        assertFalse(Files.exists(directory.resolve(DurableSpool.QUOTA_INDICATOR)))
    }

    @Test
    fun `stats report oldest pending age and acked count`() {
        val directory = Files.createTempDirectory("spool-stats")
        val (first, second) = events(2)
        var now = 1_000L
        val spool = DurableSpool(directory, clock = { now })
        spool.append(first)
        now = 1_600L
        spool.append(second)
        spool.acknowledge(listOf(first.eventId))
        now = 2_000L

        val stats = spool.stats()
        assertEquals(1, stats.pendingCount)
        assertEquals(1, stats.ackedCount)
        assertEquals(400L, stats.oldestPendingAgeMs)
    }

    @Test
    fun `discard all deletes the spool directory with every pending record`() {
        val directory = Files.createTempDirectory("spool-discard")
        val (first, second, third) = events(3)
        val spool = DurableSpool(directory)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        spool.acknowledge(listOf(second.eventId))
        assertEquals(2, spool.pending().size)

        assertTrue(spool.discardAll())

        assertFalse(Files.exists(directory))
        // Nothing is left to upload, even for a spool reopened over the same path.
        assertTrue(DurableSpool(directory).pending().isEmpty())
    }

    @Test
    fun `discard all of a missing spool succeeds`() {
        val directory = Files.createTempDirectory("spool-discard-missing")
        val spool = DurableSpool(directory)
        assertTrue(spool.discardAll())

        assertTrue(spool.discardAll())
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `a quarantined spool can be discarded without touching the live path`() {
        val directory = Files.createTempDirectory("spool-quarantine-discard")
        val (first, second) = events(2)
        val spool = DurableSpool(directory)
        spool.append(first)
        spool.append(second)

        val quarantined = spool.quarantine()

        assertNotNull(quarantined)
        assertFalse(Files.exists(directory))
        assertEquals(2, DurableSpool(quarantined!!).pending().size)
        assertTrue(DurableSpool(quarantined).discardAll())
        assertFalse(Files.exists(quarantined))
        assertFalse(Files.exists(directory))
    }

    private fun quarantineFiles(directory: Path): List<Path> =
        Files.list(directory).use { stream ->
            stream.filter { it.fileName.toString().startsWith("quarantine-") }.toList()
        }
}

// --------------------------------------------------------------------------
// ResearchSpoolIpcServerTest.kt
// --------------------------------------------------------------------------

/**
 * Loopback contract tests for [ResearchSpoolIpcServer] (Gap 2).
 *
 * Every case uses a real ephemeral loopback socket and a temp-dir spool so the
 * auth, durability, duplicate, size, and schema semantics are exercised over the
 * wire rather than through an in-process shortcut.
 */
class ResearchSpoolIpcServerTest {
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private fun events(count: Int): List<CanonicalEvent> {
        val builder = builder(emitterId = "acp-proxy")
        return (1..count).map {
            builder.build(eventType = CanonicalEventTypes.TOOL_STARTED, payload = mapOf("tool" to "t$it"))
        }
    }

    private fun body(
        events: List<CanonicalEvent>,
        schemaVersion: String = ResearchSpoolIpcServer.SCHEMA_VERSION,
    ): String =
        canonicalJson(
            linkedMapOf(
                "schema_version" to schemaVersion,
                "proxy_digest" to "ab".repeat(32),
                "emitter_id" to "acp-proxy",
                "events" to events.map { it.toCanonicalMap() },
            ),
        )

    private fun post(
        endpoint: String,
        body: String,
        capability: String? = null,
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create(endpoint))
        if (capability != null) request.header(ResearchSpoolIpcServer.CAPABILITY_HEADER, capability)
        return client.send(
            request
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun json(response: HttpResponse<String>): Map<String, Any?> = parseCanonicalJson(response.body()) as Map<String, Any?>

    private fun stringList(
        map: Map<String, Any?>,
        key: String,
    ): List<String> = (map[key] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()

    private fun withServer(
        spool: DurableSpool,
        maxBodyBytes: Int = ResearchSpoolIpcServer.DEFAULT_MAX_BODY_BYTES,
        capability: String = "cap-test",
        block: (ResearchSpoolIpcServer) -> Unit,
    ) {
        val server = ResearchSpoolIpcServer(spool, capability, maxBodyBytes = maxBodyBytes)
        try {
            block(server)
        } finally {
            server.close()
        }
    }

    private fun tempSpool(): DurableSpool = DurableSpool(Files.createTempDirectory("spool-ipc"))

    /**
     * Issue 15 claim 4: after the one-write batch append failed, the per-event fallback asked
     * which ids exist and appended in two separate spool calls. Two IPC threads delivering the
     * same event id (a proxy resending after a timeout) could both find it absent and both
     * append it.
     */
    @Test
    fun `the per-event fallback never appends one event id twice for two concurrent requests`() {
        val directory = Files.createTempDirectory("spool-ipc-fallback-race")
        val spool = io.mockk.spyk(DurableSpool(directory))
        // The one-write batch append fails (a disk hiccup), so both requests take the fallback.
        io.mockk.every { spool.appendUniqueBatch(match<List<CanonicalEvent>> { it.size > 1 }) } throws java.io.IOException("disk hiccup")
        // Both requests look the ids up before either appends (the window the fallback had).
        val bothLookedUp = java.util.concurrent.CyclicBarrier(2)
        io.mockk.every { spool.existingEventIds(any()) } answers {
            val known = callOriginal()
            runCatching { bothLookedUp.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            known
        }
        val (shared, first, second) = events(3)
        withServer(spool) { server ->
            val responses = java.util.concurrent.ConcurrentHashMap<Int, Map<String, Any?>>()
            val requests =
                listOf(listOf(shared, first), listOf(shared, second)).mapIndexed { index, batch ->
                    Thread { responses[index] = json(post(server.endpointUrl, body(batch), server.capability)) }.apply { start() }
                }
            requests.forEach { it.join(10_000) }

            val acceptedShared = responses.values.count { shared.eventId in stringList(it, "accepted") }
            val duplicateShared = responses.values.count { shared.eventId in stringList(it, "duplicate") }
            assertEquals(1, acceptedShared, "$responses")
            assertEquals(1, duplicateShared, "$responses")
        }
        // Reopened from disk: three events, each stored once.
        assertEquals(3, DurableSpool(directory).stats().totalCount, "an event id was appended twice")
        assertEquals(setOf(shared.eventId, first.eventId, second.eventId), DurableSpool(directory).pending().map { it.eventId }.toSet())
    }

    /**
     * Repair round 1.5: a request none of whose events could be stored (the spool directory is
     * gone, the spool was ended by a sign-out, a scanner locks the file) was answered 200 with
     * every event `append_failed`. The proxy takes any 2xx as an answer: it neither retries nor
     * spills, so the events were dropped. The documented contract (`spool_client.py`) is a 5xx,
     * which the proxy retries and, once the IDE is gone, spills.
     */
    @Test
    fun `events the spool could not store are answered with a 5xx, so the proxy retries or spills them`() {
        for (how in listOf("directory gone", "spool ended")) {
            val directory = Files.createTempDirectory("spool-ipc-unstorable").resolve("spool")
            val spool = DurableSpool.forDirectory(directory)
            withServer(spool) { server ->
                when (how) {
                    "directory gone" -> SpoolDirectories.deleteTree(directory) // as baseline 948e337 saw it
                    "spool ended" -> spool.quarantine()
                }
                val response = post(server.endpointUrl, body(events(2)), server.capability)

                assertEquals(500, response.statusCode(), "$how: ${response.body()}")
            }
        }
    }

    @Test
    fun `proxy events are bound to the IPC session before durable acknowledgement`() {
        val directory = Files.createTempDirectory("spool-ipc-context")
        val context = SpoolEventContext("study", "enrollment", "session")
        val server = ResearchSpoolIpcServer(DurableSpool(directory), eventContext = context)
        try {
            val unscoped = events(1).single().copy(studyId = null, enrollmentId = null, researchSessionId = null)
            val response = post(server.endpointUrl, body(listOf(unscoped)), server.capability)
            assertEquals(listOf(unscoped.eventId), stringList(json(response), "accepted"))
            // Reopen from disk to check the acknowledged, persisted envelope.
            assertEquals(context.bind(unscoped), DurableSpool(directory).pending().single().event)
            val replay = post(server.endpointUrl, body(listOf(context.bind(unscoped))), server.capability)
            assertEquals(listOf(unscoped.eventId), stringList(json(replay), "duplicate"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `bind stamps the run id on ACP events and leaves IDE events null`() {
        val context = SpoolEventContext("study", "enrollment", "session", agentRunId = "run-1")
        val acp = acpEvent(null)
        val ide =
            builder(emitterId = "ide", source = EventSource.IDE, eventIds = IdSequence("ide"))
                .build(eventType = CanonicalEventTypes.TOOL_STARTED)

        val boundAcp = context.bind(acp)
        val boundIde = context.bind(ide)

        // The ACP event inherits the activation's run; the IDE event belongs to
        // the session and keeps a null run id (TA-04).
        assertEquals("run-1", boundAcp.agentRunId)
        assertNull(boundIde.agentRunId)
        // The session context is bound either way.
        assertEquals("study", boundIde.studyId)
        assertEquals("session", boundIde.researchSessionId)
    }

    @Test
    fun `bind rejects an event that names a different run`() {
        val context = SpoolEventContext("study", "enrollment", "session", agentRunId = "run-1")
        val foreign = acpEvent("run-other")

        assertThrows(IllegalArgumentException::class.java) { context.bind(foreign) }
    }

    @Test
    fun `bind leaves the run id null when the context has none`() {
        val context = SpoolEventContext("study", "enrollment", "session")
        val bound = context.bind(acpEvent(null))

        assertNull(bound.agentRunId)
    }

    private fun acpEvent(runId: String?): CanonicalEvent =
        builder(emitterId = "acp-proxy", source = EventSource.ACP, eventIds = IdSequence("acp"))
            .build(eventType = CanonicalEventTypes.TOOL_STARTED, agentRunId = runId)

    @Test
    fun `IPC rejects foreign study enrollment and session even with a valid capability`() {
        val spool = tempSpool()
        val context = SpoolEventContext("study", "enrollment", "session")
        val server = ResearchSpoolIpcServer(spool, eventContext = context)
        try {
            val scoped = events(3).map(context::bind)
            val foreign = listOf(
                scoped[0].copy(studyId = "other-study"),
                scoped[1].copy(enrollmentId = "other-enrollment"),
                scoped[2].copy(researchSessionId = "other-session"),
            )
            val response = post(server.endpointUrl, body(foreign), server.capability)
            assertEquals(200, response.statusCode())
            assertEquals(3, (json(response)["rejected"] as List<*>).size)
            // A well-formed event for another session is a context mismatch, not
            // a malformed payload.
            val reasons = (json(response)["rejected"] as List<*>)
                .mapNotNull { (it as? Map<*, *>)?.get("reason") as? String }
                .toSet()
            assertEquals(setOf("context_mismatch"), reasons)
            assertTrue(stringList(json(response), "accepted").isEmpty())
            assertTrue(spool.pending().isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun `missing capability is rejected with 401 and appends nothing`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val sent = events(1)

            val response = post(server.endpointUrl, body(sent))

            assertEquals(401, response.statusCode())
            assertTrue(spool.pending().isEmpty())
        }
    }

    @Test
    fun `wrong capability is rejected with 401 and appends nothing`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val sent = events(1)

            val response = post(server.endpointUrl, body(sent), capability = "cap-wrong")

            assertEquals(401, response.statusCode())
            assertTrue(spool.pending().isEmpty())
        }
    }

    @Test
    fun `valid capability durably appends and reports accepted`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val sent = events(1)

            val response = post(server.endpointUrl, body(sent), capability = server.capability)

            assertEquals(200, response.statusCode())
            assertEquals(listOf(sent.single().eventId), stringList(json(response), "accepted"))
            assertEquals(listOf(sent.single().eventId), spool.pending().map { it.eventId })
        }
    }

    @Test
    fun `a replayed event id is a duplicate and is stored once`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val sent = events(1)

            val first = post(server.endpointUrl, body(sent), capability = server.capability)
            val second = post(server.endpointUrl, body(sent), capability = server.capability)

            assertEquals(listOf(sent.single().eventId), stringList(json(first), "accepted"))
            assertEquals(listOf(sent.single().eventId), stringList(json(second), "duplicate"))
            assertTrue(stringList(json(second), "accepted").isEmpty())
            assertEquals(1, spool.stats().totalCount, "a duplicate must never be appended twice")
            assertEquals(listOf(sent.single().eventId), spool.pending().map { it.eventId })
        }
    }

    @Test
    fun `malformed json is a 400`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val response = post(server.endpointUrl, "{not json", capability = server.capability)

            assertEquals(400, response.statusCode())
            assertTrue(spool.pending().isEmpty())
        }
    }

    @Test
    fun `an oversized body is a 413 and is not appended`() {
        val spool = tempSpool()
        withServer(spool, maxBodyBytes = 64) { server ->
            val response = post(server.endpointUrl, body(events(1), schemaVersion = "1"), capability = server.capability)

            assertEquals(413, response.statusCode())
            assertTrue(spool.pending().isEmpty())
        }
    }

    @Test
    fun `an unsupported schema version is a 400`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val response = post(server.endpointUrl, body(events(1), schemaVersion = "2"), capability = server.capability)

            assertEquals(400, response.statusCode())
            assertTrue(spool.pending().isEmpty())
        }
    }

    @Test
    fun `a mix of valid and invalid events is accepted and rejected`() {
        val spool = tempSpool()
        withServer(spool) { server ->
            val valid = events(1).single()
            val invalid = linkedMapOf<String, Any?>("event_id" to "broken", "event_type" to "tool.started")
            val payload =
                canonicalJson(
                    linkedMapOf(
                        "schema_version" to ResearchSpoolIpcServer.SCHEMA_VERSION,
                        "events" to listOf(valid.toCanonicalMap(), invalid),
                    ),
                )

            val response = post(server.endpointUrl, payload, capability = server.capability)

            assertEquals(200, response.statusCode())
            val parsed = json(response)
            assertEquals(listOf(valid.eventId), stringList(parsed, "accepted"))
            assertEquals(1, (parsed["rejected"] as? List<*>)?.size)
            assertEquals(listOf(valid.eventId), spool.pending().map { it.eventId })
        }
    }

    @Test
    fun `close is idempotent`() {
        val spool = tempSpool()
        val server = ResearchSpoolIpcServer(spool, "cap-close")

        server.close()
        server.close()
    }
}

// --------------------------------------------------------------------------
// SpoolUploaderTest.kt
// --------------------------------------------------------------------------

/**
 * Delivery-contract tests for [SpoolUploader] (Gap 3).
 *
 * A fake [Call.Factory] returns canned HTTP responses over a real temp-dir
 * [DurableSpool], so acknowledgement, rejection, retention, backoff, revocation,
 * quota, and restart-recovery semantics are exercised without any server.
 */
class SpoolUploaderTest {
    private class FakeCallFactory(
        private val responder: (Request) -> Response,
    ) : Call.Factory {
        val requests = ArrayList<Request>()

        override fun newCall(request: Request): Call = FakeCall(request, responder, requests)

        private class FakeCall(
            private val request: Request,
            private val responder: (Request) -> Response,
            private val requests: MutableList<Request>,
        ) : Call {
            override fun request(): Request = request

            override fun execute(): Response {
                requests.add(request)
                return responder(request)
            }

            override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException("async not used")

            override fun cancel() = Unit

            override fun isExecuted(): Boolean = false

            override fun isCanceled(): Boolean = false

            override fun timeout(): Timeout = Timeout.NONE

            override fun clone(): Call = FakeCall(request, responder, requests)
        }
    }

    private fun events(count: Int): List<CanonicalEvent> {
        val builder = builder(emitterId = "acp-proxy", eventIds = IdSequence("evt"))
        return (1..count).map { builder.build(eventType = CanonicalEventTypes.TOOL_STARTED, payload = mapOf("index" to it)) }
    }

    private fun tempSpool(maxRecords: Int = Int.MAX_VALUE): DurableSpool =
        DurableSpool(Files.createTempDirectory("spool-uploader"), maxRecords = maxRecords)

    private fun bodyOf(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Suppress("UNCHECKED_CAST")
    private fun batchIdOf(request: Request): String =
        (parseCanonicalJson(bodyOf(request)) as Map<String, Any?>)["batch_id"] as String

    private fun ack(
        accepted: List<String> = emptyList(),
        duplicate: List<String> = emptyList(),
        rejected: List<Pair<String, String>> = emptyList(),
        retryable: List<String> = emptyList(),
    ): String =
        canonicalJson(
            linkedMapOf(
                "receipt_id" to "receipt-1",
                "server_time" to "2026-01-01T00:00:00Z",
                "accepted" to accepted,
                "duplicate" to duplicate,
                "rejected" to rejected.map { (id, reason) -> linkedMapOf("event_id" to id, "reason" to reason) },
                "retryable" to retryable,
            ),
        )

    private fun response(
        code: Int,
        body: String,
    ): Response =
        Response
            .Builder()
            .request(Request.Builder().url("http://localhost:8008/api/research/telemetry/batches").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun uploader(
        spool: DurableSpool,
        clock: () -> Long = { 1_000L },
        diagnostics: (String) -> Unit = {},
        retryBackoff: RetryBackoff = RetryBackoff(baseDelayMs = 100, maxDelayMs = 400, jitterSource = { 0.0 }),
        researchSessionId: String? = null,
        responder: (Request) -> Response,
    ): Pair<SpoolUploader, FakeCallFactory> {
        val factory = FakeCallFactory(responder)
        val uploader =
            SpoolUploader(
                spool = spool,
                serverBaseUrl = "http://localhost:8008",
                sessionCapability = linkedMapOf("capability_id" to "cap-1"),
                clientInstanceId = "client-1",
                httpClient = factory,
                backoff = retryBackoff,
                clock = clock,
                diagnostics = diagnostics,
                researchSessionId = researchSessionId,
            )
        return uploader to factory
    }

    @Test
    fun `events of an ended research session are uploaded in their own batch instead of being discarded`() {
        // The spool directory is per enrollment/context and outlives a session:
        // after an idle rotation it holds the previous session's tail and the new
        // session's records. The server accepts the tail within its grace window,
        // so nothing is dropped; every batch carries exactly one session (C-02/D-02).
        val spool = tempSpool()
        val (older, newer) = events(2)
        spool.append(older.copy(researchSessionId = "session-old"))
        spool.append(newer.copy(researchSessionId = "session-new"))
        val sentIds = ArrayList<List<String>>()
        val sentSessions = ArrayList<Set<String?>>()
        val diagnostics = ArrayList<String>()
        val (uploader, factory) =
            uploader(spool, diagnostics = diagnostics::add, researchSessionId = "session-new") { request ->
                val body = parseCanonicalJson(bodyOf(request)) as Map<*, *>
                val events = (body["events"] as List<*>).map { it as Map<*, *> }
                sentIds += events.map { it["event_id"] as String }
                sentSessions += events.map { it["research_session_id"] as? String }.toSet()
                response(200, ack(accepted = events.map { it["event_id"] as String }))
            }

        val first = uploader.uploadOnce()

        assertTrue(first.attempted)
        assertEquals(1, first.acknowledged)
        assertEquals(listOf(listOf(older.eventId)), sentIds, "the oldest session's group ships first, alone")
        assertEquals(1, spool.pending().size, "the other session's record stays pending for the next pass")
        assertEquals(0, first.discarded)
        assertTrue(diagnostics.none { "dropping" in it }, diagnostics.toString())

        val second = uploader.uploadOnce()

        assertTrue(second.attempted)
        assertEquals(listOf(listOf(older.eventId), listOf(newer.eventId)), sentIds)
        assertEquals(listOf(setOf("session-old"), setOf("session-new")), sentSessions, "every batch is single-session")
        assertTrue(spool.pending().isEmpty(), "both sessions' records were acknowledged, none discarded")
        assertEquals(2, factory.requests.size)
        assertFalse(uploader.state().revoked)
        assertEquals(0, uploader.state().discardedCount)
    }

    @Test
    fun `unlabelled records join the current session's group and a batch never mixes sessions`() {
        val spool = tempSpool()
        val (unlabelled, current, other) = events(3)
        spool.append(unlabelled) // no research_session_id: the current session's
        spool.append(current.copy(researchSessionId = "session-new"))
        spool.append(other.copy(researchSessionId = "session-old"))
        val sentIds = ArrayList<List<String>>()
        val (uploader, _) =
            uploader(spool, researchSessionId = "session-new") { request ->
                val body = parseCanonicalJson(bodyOf(request)) as Map<*, *>
                val ids = (body["events"] as List<*>).map { (it as Map<*, *>)["event_id"] as String }
                sentIds += ids
                response(200, ack(accepted = ids))
            }

        uploader.uploadOnce()
        uploader.uploadOnce()

        assertEquals(
            listOf(listOf(unlabelled.eventId, current.eventId), listOf(other.eventId)),
            sentIds,
            "the oldest group (unlabelled + current) ships first as one batch; the other session follows alone",
        )
        assertTrue(spool.pending().isEmpty())
        assertEquals(0, uploader.state().discardedCount)
    }

    /**
     * Repair round 1.5: an uploader whose spool was ended (a sign-out quarantined it) while its
     * request was in flight must not write its terminal marker into the directory a newer spool
     * recreated at the same path: it would silence the next account's delivery.
     */
    @Test
    fun `an uploader whose spool ended mid-request never writes its terminal marker into the new directory`() {
        val directory = Files.createTempDirectory("spool-uploader-ended").resolve("spool")
        val spool = DurableSpool.forDirectory(directory)
        spool.append(events(1).single())
        val inFlight = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val (uploader, _) =
            uploader(spool) {
                inFlight.countDown()
                assertTrue(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                response(401, "")
            }
        val upload = Thread { uploader.uploadOnce() }.apply { start() }
        assertTrue(inFlight.await(10, java.util.concurrent.TimeUnit.SECONDS))

        assertNotNull(spool.quarantine())
        val fresh = DurableSpool.forDirectory(directory)
        release.countDown()
        upload.join(10_000)

        assertFalse(Files.exists(fresh.directory.resolve(SpoolUploader.TERMINAL_MARKER)), "the old session's 401 silenced the new spool")
    }

    /**
     * Repair round 2 (review 3.1): the check that the spool is still open and the marker write
     * were two steps; a sign-out between them let the old session's marker land in the directory
     * a newer spool had recreated. The check and the write are now one step under the spool.
     */
    @Test
    fun `a sign-out between the ended check and the marker write never lets the marker into the new directory`() {
        val directory = Files.createTempDirectory("spool-uploader-marker-race").resolve("spool")
        val real = DurableSpool.forDirectory(directory)
        real.append(events(1).single())
        val spool = io.mockk.spyk(real)
        val signedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        // Right as the uploader goes to write its marker, a sign-out quarantines the spool and
        // the next activation recreates the directory. (Before the fix the hook was on
        // `isEnded`, the separate check the uploader made first: it failed with the marker in
        // the new directory. The check and the write are now one call, so the hook moved here.)
        io.mockk.every { spool.writeSideFile(any(), any()) } answers {
            if (signedOut.compareAndSet(false, true)) {
                spool.quarantine()
                DurableSpool.forDirectory(directory)
            }
            callOriginal()
        }
        val (uploader, _) = uploader(spool) { response(401, "") }

        uploader.uploadOnce()

        assertTrue(signedOut.get(), "the uploader never wrote its marker")
        assertFalse(Files.exists(directory.resolve(SpoolUploader.TERMINAL_MARKER)), "the old session's marker landed in the new directory")
    }

    @Test
    fun `a terminal marker left by another research session does not silence the new one`() {
        val spool = tempSpool()
        spool.append(events(1).single().copy(researchSessionId = "session-new"))
        Files.writeString(
            spool.directory.resolve(SpoolUploader.TERMINAL_MARKER),
            canonicalJson(linkedMapOf("reason" to "session terminal", "research_session_id" to "session-old")),
        )
        val (fresh, _) = uploader(spool, researchSessionId = "session-new") { response(200, ack()) }
        assertFalse(fresh.state().revoked, "the marker belongs to the ended session")
        assertTrue(fresh.uploadOnce().attempted)
        assertFalse(Files.exists(spool.directory.resolve(SpoolUploader.TERMINAL_MARKER)))

        // The same session's marker still means terminal.
        Files.writeString(
            spool.directory.resolve(SpoolUploader.TERMINAL_MARKER),
            canonicalJson(linkedMapOf("reason" to "session terminal", "research_session_id" to "session-new")),
        )
        val (same, _) = uploader(spool, researchSessionId = "session-new") { response(200, ack()) }
        assertTrue(same.state().revoked)
    }

    @Test
    fun `success deletes only accepted and duplicate ids`() {
        val spool = tempSpool()
        val (first, second, third) = events(3)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        val (uploader, _) =
            uploader(spool) { response(200, ack(accepted = listOf(first.eventId), duplicate = listOf(second.eventId))) }

        val result = uploader.uploadOnce()

        assertTrue(result.attempted)
        assertEquals(2, result.acknowledged)
        assertEquals(0, result.rejected)
        assertEquals(0, result.retryable)
        assertEquals(listOf(third.eventId), spool.pending().map { it.eventId })
    }

    @Test
    fun `a partial ack deletes only the acknowledged ids and retains retryable ones`() {
        val spool = tempSpool()
        val (first, second, third) = events(3)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        val (uploader, _) =
            uploader(spool) { response(200, ack(accepted = listOf(first.eventId), retryable = listOf(second.eventId, third.eventId))) }

        val result = uploader.uploadOnce()

        assertEquals(1, result.acknowledged)
        assertEquals(2, result.retryable)
        assertEquals(setOf(second.eventId, third.eventId), spool.pending().map { it.eventId }.toSet())
    }

    @Test
    fun `a permanent rejection is discarded after a diagnostic`() {
        val spool = tempSpool()
        val (first, second) = events(2)
        spool.append(first)
        spool.append(second)
        val diagnostics = ArrayList<String>()
        val (uploader, _) =
            uploader(spool, diagnostics = diagnostics::add) { response(200, ack(rejected = listOf(second.eventId to "SCHEMA_INVALID"))) }

        val result = uploader.uploadOnce()

        assertEquals(1, result.rejected)
        assertEquals(1, result.discarded)
        assertTrue(diagnostics.any { it.contains("permanently rejected") }, diagnostics.toString())
        assertEquals(listOf(first.eventId), spool.pending().map { it.eventId })
    }

    @Test
    fun `a 5xx retains everything and schedules a backoff that defers the next attempt`() {
        val spool = tempSpool()
        val sent = events(2)
        sent.forEach { spool.append(it) }
        var now = 1_000L
        val (uploader, factory) = uploader(spool, clock = { now }) { response(503, "") }

        val result = uploader.uploadOnce()

        assertTrue(result.attempted)
        assertEquals(2, result.retryable)
        assertEquals(50L, result.backoffMs)
        assertEquals(now + result.backoffMs!!, result.retryAtEpochMs)
        assertEquals(result.retryAtEpochMs, uploader.state().nextAttemptAtEpochMs)
        assertEquals(2, spool.pending().size)
        assertEquals(1, factory.requests.size)

        val deferred = uploader.uploadOnce()

        assertTrue(deferred.deferred)
        assertFalse(deferred.attempted)
        assertEquals(1, factory.requests.size, "a deferred attempt must not hit the network")
    }

    @Test
    fun `an IOException retains everything and schedules a backoff`() {
        val spool = tempSpool()
        events(2).forEach { spool.append(it) }
        val (uploader, factory) = uploader(spool) { throw IOException("connection reset") }

        val result = uploader.uploadOnce()

        assertEquals(2, result.retryable)
        assertNotNull(result.retryAtEpochMs)
        assertEquals(2, spool.pending().size)
        assertEquals(1, factory.requests.size)
    }

    @Test
    fun `repeated uploads of the same batch never delete before an ack`() {
        val spool = tempSpool()
        val sent = events(1).single()
        spool.append(sent)
        var now = 1_000L
        val (uploader, _) = uploader(spool, clock = { now }) { response(500, "") }

        repeat(3) {
            val result = uploader.uploadOnce()
            assertEquals(0, result.acknowledged)
            assertEquals(listOf(sent.eventId), spool.pending().map { it.eventId })
            now += 1_000L
        }
    }

    @Test
    fun `401 stops uploads and deletes nothing unacknowledged`() {
        val spool = tempSpool()
        events(2).forEach { spool.append(it) }
        val (uploader, factory) = uploader(spool) { response(401, "") }

        val result = uploader.uploadOnce()

        assertTrue(result.revoked)
        assertEquals(2, spool.pending().size)
        assertTrue(uploader.state().revoked)

        val after = uploader.uploadOnce()

        assertTrue(after.revoked)
        assertFalse(after.attempted)
        assertEquals(1, factory.requests.size, "a revoked uploader must not keep retrying")
        assertEquals(2, spool.pending().size)
    }

    @Test
    fun `403 stops uploads and deletes nothing unacknowledged`() {
        val spool = tempSpool()
        events(2).forEach { spool.append(it) }
        val (uploader, factory) = uploader(spool) { response(403, "") }

        val result = uploader.uploadOnce()

        assertTrue(result.revoked)
        assertEquals(2, spool.pending().size)
        assertEquals(1, factory.requests.size)
    }

    @Test
    fun `an enrollment-not-active rejection stops uploads and deletes nothing unacknowledged`() {
        val spool = tempSpool()
        val (first, second) = events(2)
        spool.append(first)
        spool.append(second)
        val (uploader, factory) =
            uploader(spool) { response(200, ack(rejected = listOf(first.eventId to "ENROLLMENT_NOT_ACTIVE"))) }

        val result = uploader.uploadOnce()

        assertTrue(result.revoked)
        assertEquals(0, result.acknowledged)
        assertEquals(0, result.rejected, "a revocation-class rejection is never discarded as permanent")
        assertEquals(0, result.discarded)
        assertEquals(2, spool.pending().size, "revocation must never delete unacknowledged data")
        assertTrue(uploader.state().revoked)
        val request = factory.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/api/research/telemetry/batches", request.url.encodedPath)
    }

    @Test
    fun `a stopped-study rejection stops polling and is never discarded`() {
        val spool = tempSpool()
        val (first, second) = events(2)
        spool.append(first)
        spool.append(second)
        val (uploader, factory) =
            uploader(spool) { response(200, ack(rejected = listOf(first.eventId to "STUDY_STOPPED"))) }

        val result = uploader.uploadOnce()

        assertTrue(result.attempted)
        assertTrue(result.revoked)
        assertEquals(0, result.acknowledged)
        assertEquals(0, result.rejected, "a terminal-study rejection is never discarded as permanent")
        assertEquals(0, result.discarded)
        assertEquals(2, spool.pending().size, "a stopped study must never delete unacknowledged data")
        assertTrue(uploader.state().revoked)

        val request = factory.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/api/research/telemetry/batches", request.url.encodedPath)

        val after = uploader.uploadOnce()

        assertTrue(after.revoked)
        assertFalse(after.attempted)
        assertEquals(1, factory.requests.size, "a stopped-study uploader must not keep polling")
        assertEquals(2, spool.pending().size)
    }

    @Test
    fun `a revocation reason stops uploads and deletes nothing unacknowledged`() {
        val spool = tempSpool()
        val (first, second) = events(2)
        spool.append(first)
        spool.append(second)
        val (uploader, _) =
            uploader(spool) { response(200, ack(rejected = listOf(first.eventId to "REVOKED"))) }

        val result = uploader.uploadOnce()

        assertTrue(result.revoked)
        assertEquals(0, result.acknowledged)
        assertEquals(2, spool.pending().size, "revocation must never delete unacknowledged data")
        assertTrue(uploader.state().revoked)
    }

    @Test
    fun `state reports spool quota as full`() {
        val spool = tempSpool(maxRecords = 1)
        events(2).forEach { spool.append(it) }
        val (uploader, _) = uploader(spool) { response(500, "") }

        uploader.uploadOnce()

        assertTrue(uploader.state().spoolFull)
        assertEquals(2, uploader.state().pendingCount)
    }

    @Test
    fun `a refreshed capability clears a prior revoked state and delivery resumes with it`() {
        val spool = tempSpool()
        val (first, second) = events(2)
        spool.append(first)
        spool.append(second)
        var now = 1_000L
        val seenCapabilities = ArrayList<String?>()
        val (uploader, factory) =
            uploader(spool, clock = { now }) { request ->
                val body = parseCanonicalJson(bodyOf(request)) as Map<*, *>
                val capability = (body["session_capability"] as? Map<*, *>)?.get("capability_id") as? String
                seenCapabilities.add(capability)
                if (seenCapabilities.size == 1) {
                    response(401, "")
                } else {
                    response(200, ack(accepted = listOf(first.eventId, second.eventId)))
                }
            }

        val refused = uploader.uploadOnce()
        assertTrue(refused.revoked)
        assertTrue(uploader.state().revoked)
        assertEquals(2, spool.pending().size, "a refusal must delete nothing")

        val adopted = uploader.updateCapability(linkedMapOf("capability_id" to "cap-2"))

        assertTrue(adopted)
        assertFalse(uploader.state().revoked, "a refreshed capability must clear the revoked state")

        val resumed = uploader.uploadOnce()

        assertTrue(resumed.acknowledged == 2)
        assertEquals(2, factory.requests.size)
        assertEquals(listOf("cap-1", "cap-2"), seenCapabilities)
        assertTrue(spool.pending().isEmpty())
    }

    @Test
    fun `an empty capability is refused without clearing a revocation`() {
        val spool = tempSpool()
        events(1).forEach { spool.append(it) }
        val (uploader, _) = uploader(spool) { response(403, "") }
        assertTrue(uploader.uploadOnce().revoked)

        val adopted = uploader.updateCapability(emptyMap())

        assertFalse(adopted)
        assertTrue(uploader.state().revoked, "an unusable capability must not lift a revocation")
    }

    @Test
    fun `a new uploader over the same spool directory resumes pending records`() {
        val directory = Files.createTempDirectory("spool-uploader-restart")
        val (first, second) = events(2)
        val firstSpool = DurableSpool(directory)
        firstSpool.append(first)
        firstSpool.append(second)
        val (offline, _) = uploader(firstSpool) { throw IOException("backend down") }
        assertEquals(2, offline.uploadOnce().retryable)

        val reopened = DurableSpool(directory)
        assertEquals(2, reopened.pending().size, "pending records must survive a restart")
        val (recovered, _) = uploader(reopened) { response(200, ack(accepted = listOf(first.eventId, second.eventId))) }

        val result = recovered.uploadOnce()

        assertEquals(2, result.acknowledged)
        assertTrue(reopened.pending().isEmpty())
    }

    @Test
    fun `a session-terminal rejection discards only the named events and never stops delivery`() {
        // SESSION_TERMINAL names one event that missed its ended session's grace
        // window; it is a permanent per-event rejection (counted, logged), not a
        // revocation of the enrollment: the other records keep uploading.
        val spool = tempSpool()
        val (first, second) = events(2)
        spool.append(first)
        spool.append(second)
        val diagnostics = ArrayList<String>()
        val (uploader, factory) =
            uploader(spool, diagnostics = diagnostics::add) {
                response(200, ack(accepted = listOf(second.eventId), rejected = listOf(first.eventId to "SESSION_TERMINAL")))
            }

        val result = uploader.uploadOnce()

        assertTrue(result.attempted)
        assertFalse(result.revoked, "a session-terminal rejection is not a revocation")
        assertEquals(1, result.acknowledged)
        assertEquals(1, result.rejected)
        assertEquals(1, result.discarded, "only the named event is discarded")
        assertTrue(spool.pending().isEmpty(), "the accepted record is acknowledged and the late one discarded")
        assertFalse(uploader.state().revoked)
        assertEquals(1, uploader.state().discardedCount, "discards are counted, never silent")
        assertTrue(diagnostics.any { "SESSION_TERMINAL" in it && "dropping" in it }, diagnostics.toString())
        assertFalse(Files.exists(spool.directory.resolve(SpoolUploader.TERMINAL_MARKER)), "no terminal marker is written")

        // Delivery continues: a later record is uploaded on the next pass.
        spool.append(events(3).last())
        val after = uploader.uploadOnce()

        assertTrue(after.attempted, "a session-terminal rejection must not stop polling")
        assertEquals(2, factory.requests.size)
    }

    @Test
    fun `a terminal state persists across a restart until a capability refresh`() {
        val directory = Files.createTempDirectory("spool-uploader-terminal")
        val (first, second) = events(2)
        val firstSpool = DurableSpool(directory)
        firstSpool.append(first)
        firstSpool.append(second)
        val (refused, _) = uploader(firstSpool) { response(403, "") }
        assertTrue(refused.uploadOnce().revoked)

        val reopened = DurableSpool(directory)
        val (restarted, factory) =
            uploader(reopened) { response(200, ack(accepted = listOf(first.eventId, second.eventId))) }

        val blocked = restarted.uploadOnce()

        assertTrue(blocked.revoked)
        assertFalse(blocked.attempted, "a persisted terminal state must not upload after a restart")
        assertEquals(0, factory.requests.size)
        assertEquals(2, reopened.pending().size)

        assertTrue(restarted.updateCapability(linkedMapOf("capability_id" to "cap-2")))
        assertFalse(restarted.state().revoked)

        val resumed = restarted.uploadOnce()

        assertEquals(2, resumed.acknowledged)
        assertEquals(1, factory.requests.size, "only the resumed upload attempts the network")
        assertTrue(reopened.pending().isEmpty())
    }

    @Test
    fun `a lost-ack retry of the same pending set reuses the batch id`() {
        val spool = tempSpool()
        val (first, second, third) = events(3)
        spool.append(first)
        spool.append(second)
        spool.append(third)
        var now = 1_000L
        val batchIds = ArrayList<String>()
        var acceptedFirst = false
        val (uploader, _) =
            uploader(spool, clock = { now }) { request ->
                batchIds.add(batchIdOf(request))
                when {
                    batchIds.size <= 2 -> response(500, "")
                    !acceptedFirst -> {
                        acceptedFirst = true
                        response(200, ack(accepted = listOf(first.eventId)))
                    }
                    else -> response(500, "")
                }
            }

        uploader.uploadOnce()
        now += 1_000L
        uploader.uploadOnce()
        now += 1_000L
        uploader.uploadOnce()
        now += 1_000L
        uploader.uploadOnce()

        assertEquals(4, batchIds.size)
        assertEquals(batchIds[0], batchIds[1], "a retry of the same pending set must reuse the batch id")
        assertEquals(batchIds[0], batchIds[2], "the ack is applied only after the batch was built")
        assertNotEquals(batchIds[0], batchIds[3], "acking some ids must change the next batch id")
    }

    @Test
    fun `server retry hints schedule the next attempt`() {
        val spool = tempSpool()
        val sent = events(1).single()
        spool.append(sent)
        var now = 1_000L
        val hintedAck =
            canonicalJson(
                linkedMapOf(
                    "receipt_id" to "receipt-1",
                    "server_time" to "2026-01-01T00:00:00Z",
                    // The wire hint is in seconds; the uploader schedules in milliseconds.
                    "retryable" to listOf(linkedMapOf("event_id" to sent.eventId, "retry_hint" to 7L)),
                ),
            )
        val (uploader, _) = uploader(spool, clock = { now }) { response(200, hintedAck) }

        val result = uploader.uploadOnce()

        assertEquals(7_000L, result.backoffMs)
        assertEquals(now + 7_000L, result.retryAtEpochMs)
        assertEquals(now + 7_000L, uploader.state().nextAttemptAtEpochMs)
        assertEquals(listOf(sent.eventId), spool.pending().map { it.eventId })
    }

    @Test
    fun `zero retry hint still uses exponential backoff`() {
        val spool = tempSpool()
        val sent = events(1).single()
        spool.append(sent)
        var now = 1_000L
        val ack =
            canonicalJson(
                linkedMapOf(
                    "receipt_id" to "receipt-1",
                    "server_time" to "2026-01-01T00:00:00Z",
                    "retryable" to listOf(linkedMapOf("event_id" to sent.eventId, "retry_hint" to 0L)),
                ),
            )
        val (uploader, requests) = uploader(spool, clock = { now }) { response(200, ack) }

        val first = uploader.uploadOnce()
        assertEquals(50L, first.backoffMs)
        now += 1L
        assertTrue(uploader.uploadOnce().deferred)
        now += 49L
        assertEquals(100L, uploader.uploadOnce().backoffMs)
        assertEquals(2, requests.requests.size)
    }
}
