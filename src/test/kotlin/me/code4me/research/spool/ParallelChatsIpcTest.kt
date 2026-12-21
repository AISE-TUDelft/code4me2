package me.code4me.research.spool

import me.code4me.research.fixedClock
import me.code4me.research.fixedWallClock
import me.code4me.research.ide.AgentWriteIntents
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventBuilder
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Issue 10 (R4): several chats, in two project windows, stream into their window's real
 * [ResearchSpoolIpcServer] at the same time, with `/write-intent` notices interleaved, while each
 * window's real [SpoolUploader] uploads and acknowledges, and the spool ([DurableSpool.forDirectory])
 * is compacted again and again, against [FakeIngestionServer] (which also refuses or loses some
 * answers). Every event a chat delivered is stored exactly once, in its own window's session and run
 * and with its own chat's ACP session id; an event of another run is refused, never relabelled.
 */
class ParallelChatsIpcTest {
    private class Window(
        val name: String,
        val chats: Int,
    ) {
        val session = "session-$name-${UUID.randomUUID()}"
        val run = "run-$name-${UUID.randomUUID()}"
        val directory = Files.createTempDirectory("parallel-ipc-$name")
        val spool: DurableSpool = DurableSpool.forDirectory(directory)
        val intents = AgentWriteIntents(realPath = { null })
        val ipc =
            ResearchSpoolIpcServer(
                spool,
                "cap-ipc-$name",
                eventContext = SpoolEventContext("study-1", "enrollment-1", session, agentRunId = run),
                writeIntents = intents,
            )
        lateinit var uploader: SpoolUploader
        val compactionsWhileStreaming = AtomicInteger()
    }

    /** Where each delivered event came from: window and chat. */
    private data class Origin(
        val window: Window,
        val chat: String,
    )

    private val http: HttpClient =
        HttpClient
            .newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build()

    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `parallel chats in two windows are each stored once in their own run while the spool uploads and compacts`() {
        val server = FakeIngestionServer()
        // Some answers are refused or lost, so retries and receipt replays run concurrently too.
        server.fault = { request ->
            when {
                request.index % 11 == 5 -> FakeIngestionServer.Fault.Status(503)
                request.index % 13 == 7 -> FakeIngestionServer.Fault.CommitThenDrop
                else -> FakeIngestionServer.Fault.None
            }
        }
        val windows = listOf(Window("a", chats = 3), Window("b", chats = 2))
        val origins = ConcurrentHashMap<String, Origin>()
        val misdirected = Collections.synchronizedSet(HashSet<String>())
        val failures = Collections.synchronizedList(ArrayList<String>())
        val slowestWriteIntentMs = AtomicLong()
        val streaming = AtomicBoolean(true)
        val chatThreads = ArrayList<Thread>()
        val background = ArrayList<Thread>()
        val totalChats = windows.sumOf { it.chats } + 1
        val start = CyclicBarrier(totalChats)
        try {
            for (window in windows) {
                window.uploader =
                    SpoolUploader(
                        spool = window.spool,
                        serverBaseUrl = server.baseUrl,
                        sessionCapability = linkedMapOf("capability_id" to "cap-${window.name}", "research_session_id" to window.session),
                        clientInstanceId = "client-${window.name}",
                        httpClient = OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build(),
                        maxEventsPerBatch = 40,
                        backoff = RetryBackoff(baseDelayMs = 5, maxDelayMs = 50),
                        pollIntervalMs = 5,
                        researchSessionId = window.session,
                    )
                window.uploader.start()
                background +=
                    Thread {
                        while (streaming.get()) {
                            val acked = window.spool.stats().ackedCount
                            window.spool.compact()
                            if (acked > 0) window.compactionsWhileStreaming.incrementAndGet()
                            Thread.sleep(3)
                        }
                    }.apply {
                        isDaemon = true
                        start()
                    }
                repeat(window.chats) { index ->
                    val chat = "chat-${window.name}-$index"
                    chatThreads +=
                        Thread {
                            runCatching {
                                start.await(30, TimeUnit.SECONDS)
                                streamChat(window, chat, origins, slowestWriteIntentMs)
                            }.onFailure { failures += "$chat: $it" }
                        }.apply { start() }
                }
            }
            // A proxy of window b's run that talks to window a's endpoint: refused, never relabelled.
            chatThreads +=
                Thread {
                    runCatching {
                        start.await(30, TimeUnit.SECONDS)
                        val builder = proxyBuilder()
                        val events = List(10) { proxyEvent(builder, "chat-stray", windows[1].run, it) }
                        val answer = post(windows[0], events)
                        val rejected = idsOf(answer["rejected"])
                        if (rejected.toSet() != events.map { it.eventId }.toSet() ||
                            (answer["rejected"] as List<*>).any { (it as Map<*, *>)["reason"] != "context_mismatch" }
                        ) {
                            failures += "stray events were not refused as context_mismatch: $answer"
                        }
                        misdirected += events.map { it.eventId }
                    }.onFailure { failures += "stray: $it" }
                }.apply { start() }

            chatThreads.forEach { it.join(120_000) }
            assertTrue(chatThreads.none { it.isAlive }, "a chat did not finish")
            assertEquals(emptyList<String>(), failures)

            // Every chat finished: wait until both windows uploaded everything.
            val expected = origins.keys.toSet()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90)
            while (System.nanoTime() < deadline &&
                (server.storedIds().size < expected.size || windows.any { it.spool.pending(1).isNotEmpty() })
            ) {
                Thread.sleep(20)
            }
        } finally {
            streaming.set(false)
            background.forEach { it.join(10_000) }
            windows.forEach { window ->
                window.uploader.close()
                window.ipc.close()
            }
            server.close()
        }

        val expected = origins.keys.toSet()
        assertEquals(600, expected.size, "every chat delivered its 120 events")
        assertEquals(emptyMap<String, Int>(), server.duplicateCommits(), "an event id was committed twice")
        assertEquals(expected, server.storedIds(), "the server stored exactly what the chats delivered")
        assertTrue(misdirected.none { it in server.storedIds() }, "an event of another run was stored")
        val stored = server.stored()
        stored.forEach { event ->
            val origin = origins.getValue(event.eventId)
            assertEquals(origin.window.run, event.agentRunId, "event ${event.eventId} is in the wrong run")
            assertEquals(origin.window.session, event.researchSessionId, "event ${event.eventId} is in the wrong session")
            assertEquals(origin.chat, event.payload["session_id"], "event ${event.eventId} is in the wrong chat")
        }
        val keys = stored.map { it.emitterId to it.emitterSequence }
        assertEquals(keys.size, keys.toSet().size, "an (emitter, sequence) pair was stored twice")
        windows.forEach { window ->
            assertTrue(window.spool.pending().isEmpty(), "window ${window.name}: ${window.spool.pending().size} left pending")
            assertTrue(
                window.compactionsWhileStreaming.get() >= 5,
                "window ${window.name}: only ${window.compactionsWhileStreaming.get()} compactions overlapped the chats",
            )
        }
        assertTrue(server.receiptReplays.get() + server.refusals.get() > 0, "no retry ran: the faults never fired")
        // A latency smoke check with slack for a slow CI machine: no notice sat behind the streaming
        // spool work. That a notice never waits for the spool at all is pinned without a clock by
        // `WriteIntentEndpointTest` ("answered at once while every spool request is stuck").
        assertTrue(slowestWriteIntentMs.get() < 5_000, "a write-intent notice took ${slowestWriteIntentMs.get()} ms (the proxy waits 1 s)")
    }

    /** One chat's proxy: 40 batches of 1–5 events, every fourth batch announced as a file write. */
    private fun streamChat(
        window: Window,
        chat: String,
        origins: MutableMap<String, Origin>,
        slowestWriteIntentMs: AtomicLong,
    ) {
        val builder = proxyBuilder()
        var sent = 0
        for (batchIndex in 0 until 40) {
            val size = 1 + (batchIndex % 5)
            // Half the batches arrive stamped with the run (as the proxy does), half without (bound by the IPC context).
            val run = if (batchIndex % 2 == 0) window.run else null
            val events = List(size) { proxyEvent(builder, chat, run, sent + it) }
            val intentId = "$chat-w$batchIndex"
            if (batchIndex % 4 == 0) {
                writeIntent(window, """{"op":"begin","intent_id":"$intentId","acp_session_id":"$chat","path":"/work/${window.name}/$chat/F$batchIndex.kt"}""", slowestWriteIntentMs)
            }
            val answer = postUntilAnswered(window, events)
            val acknowledged = idsOf(answer["accepted"]) + idsOf(answer["duplicate"])
            check(acknowledged.toSet() == events.map { it.eventId }.toSet()) { "$chat batch $batchIndex not acknowledged: $answer" }
            events.forEach { origins[it.eventId] = Origin(window, chat) }
            if (batchIndex % 4 == 0) {
                writeIntent(window, """{"op":"end","intent_id":"$intentId"}""", slowestWriteIntentMs)
            }
            sent += size
        }
        // 1+2+3+4+5 per five batches: 120 events in 40 batches.
        check(sent == 120) { "$chat sent $sent events" }
    }

    /** Like the proxy: resend the same batch (same event ids) until the spool answers 2xx. */
    private fun postUntilAnswered(
        window: Window,
        events: List<CanonicalEvent>,
    ): Map<*, *> {
        repeat(50) {
            try {
                return post(window, events)
            } catch (_: IOException) {
                Thread.sleep(10)
            }
        }
        throw IllegalStateException("the spool never answered")
    }

    private fun post(
        window: Window,
        events: List<CanonicalEvent>,
    ): Map<*, *> {
        val body =
            canonicalJson(
                linkedMapOf(
                    "schema_version" to ResearchSpoolIpcServer.SCHEMA_VERSION,
                    "proxy_digest" to "ab".repeat(32),
                    "events" to events.map { it.toCanonicalMap() },
                ),
            )
        val response =
            http.send(
                HttpRequest
                    .newBuilder(URI.create(window.ipc.endpointUrl))
                    .header(ResearchSpoolIpcServer.CAPABILITY_HEADER, window.ipc.capability)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        if (response.statusCode() !in 200..299) throw IOException("spool answered ${response.statusCode()}")
        return parseCanonicalJson(response.body()) as Map<*, *>
    }

    private fun writeIntent(
        window: Window,
        notice: String,
        slowest: AtomicLong,
    ) {
        val url = window.ipc.endpointUrl.removeSuffix(ResearchSpoolIpcServer.SPOOL_PATH) + ResearchSpoolIpcServer.WRITE_INTENT_PATH
        val started = System.nanoTime()
        val response =
            http.send(
                HttpRequest
                    .newBuilder(URI.create(url))
                    .header(ResearchSpoolIpcServer.CAPABILITY_HEADER, window.ipc.capability)
                    .POST(HttpRequest.BodyPublishers.ofString(notice))
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        slowest.accumulateAndGet(elapsedMs) { a, b -> maxOf(a, b) }
        check(response.statusCode() == 200) { "write intent answered ${response.statusCode()}: ${response.body()}" }
    }

    private fun idsOf(value: Any?): List<String> =
        (value as? List<*>)?.mapNotNull { item ->
            when (item) {
                is String -> item
                is Map<*, *> -> item["event_id"] as? String
                else -> null
            }
        } ?: emptyList()

    private fun proxyBuilder(): CanonicalEventBuilder =
        CanonicalEventBuilder(
            emitterId = "acp-proxy:${UUID.randomUUID().toString().take(8)}",
            source = EventSource.ACP,
            normalizerVersion = "parallel-v1",
            clock = fixedClock("parallel", 1L),
            eventIdFactory = { UUID.randomUUID().toString() },
            wallClock = fixedWallClock(),
        )

    private fun proxyEvent(
        builder: CanonicalEventBuilder,
        chat: String,
        run: String?,
        index: Int,
    ): CanonicalEvent =
        builder.build(
            eventType = CanonicalEventTypes.TOOL_STARTED,
            payload = mapOf("session_id" to chat, "tool" to "t$index"),
            agentRunId = run,
        )
}
