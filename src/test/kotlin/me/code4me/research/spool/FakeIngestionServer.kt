package me.code4me.research.spool

import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * An in-process stand-in for the server's telemetry ingestion (`POST /api/research/telemetry/batches`)
 * that deduplicates like `code4me2-server/src/research/telemetry/ingestion` (service.py, store.py):
 *
 * - a `batch_id` that already has a receipt gets that receipt back, unchanged, and stores nothing
 *   (`store.get_receipt` before anything else);
 * - an `event_id` already stored with the same content is `duplicate` (acknowledged), with other
 *   content `rejected` (`INTEGRITY_CONFLICT`), otherwise `accepted` and stored;
 * - the events and the receipt of one batch are committed together, under one lock.
 *
 * A raw loopback HTTP/1.1 server (one request per connection, `Connection: close`), so a fault can
 * really drop a connection before or after the commit. [fault] decides per request; the capability
 * and session rules are plug-ins for the expiry and rotation scenarios.
 */
internal class FakeIngestionServer : AutoCloseable {
    /** What the server does with one batch request. */
    sealed interface Fault {
        /** Process and answer normally. */
        object None : Fault

        /** Answer [status] before anything is stored (a proxy's 502/503/524, an overloaded server). */
        data class Status(val status: Int) : Fault

        /** Close the connection before anything is stored (the request never arrived). */
        object DropBeforeCommit : Fault

        /** Store the batch, then close the connection without an answer (the receipt is lost on the way back). */
        object CommitThenDrop : Fault

        /** Store the batch, open [committed], then hold the answer until [release] opens, then drop it. */
        class CommitThenHold(
            val committed: CountDownLatch = CountDownLatch(1),
            val release: CountDownLatch = CountDownLatch(1),
        ) : Fault
    }

    /** One batch request as the fault plug-in sees it; [index] counts every batch request from 0. */
    data class BatchRequest(
        val index: Int,
        val batchId: String,
        val eventIds: List<String>,
    )

    /** One stored event: the fields the scenarios assert on. */
    data class StoredEvent(
        val eventId: String,
        val researchSessionId: String?,
        val agentRunId: String?,
        val emitterId: String?,
        val emitterSequence: Long?,
        val payload: Map<String, Any?>,
    )

    @Volatile var fault: (BatchRequest) -> Fault = { Fault.None }

    /** Whether the batch's `session_capability` is accepted now; `false` answers 401 before anything is stored. */
    @Volatile var capabilityValid: (Map<String, Any?>) -> Boolean = { true }

    /**
     * Whether an event of research session `eventSessionId` may be stored under this capability
     * (the server's relaxed binding: a closed session's tail within its grace). `false` rejects that
     * event with `SESSION_TERMINAL`, which the client discards (counted) and never retries.
     */
    @Volatile var sessionAllowed: (capability: Map<String, Any?>, eventSessionId: String?) -> Boolean = { _, _ -> true }

    private val lock = Any()
    private val stored = LinkedHashMap<String, StoredEvent>()
    private val digests = HashMap<String, String>()
    private val commits = HashMap<String, Int>()
    private val receipts = HashMap<String, String>()

    /** Batch requests received (any outcome). */
    val requests = AtomicInteger()

    /** Batch requests answered from an existing receipt. */
    val receiptReplays = AtomicInteger()

    /** Batch requests refused before anything was stored (a fault status or a 401). */
    val refusals = AtomicInteger()

    private val handlers: ExecutorService =
        Executors.newCachedThreadPool { runnable -> Thread(runnable, "fake-ingestion").apply { isDaemon = true } }

    @Volatile private var listener: ServerSocket = bind(0)
    private val port: Int = listener.localPort

    @Volatile private var closed = false

    /** The server base URL the uploader is configured with. */
    val baseUrl: String = "http://127.0.0.1:$port"

    init {
        startAccepting(listener)
    }

    /** Stop listening: every connection is refused, like a machine without a network. */
    fun goOffline() {
        runCatching { listener.close() }
    }

    /** Listen again on the same port. */
    fun goOnline() {
        if (!listener.isClosed) return
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var last: IOException? = null
        while (System.nanoTime() < deadline) {
            try {
                listener = bind(port)
                startAccepting(listener)
                return
            } catch (error: IOException) {
                last = error
                Thread.sleep(50)
            }
        }
        throw IllegalStateException("could not listen on port $port again", last)
    }

    fun storedIds(): Set<String> = synchronized(lock) { LinkedHashSet(stored.keys) }

    fun stored(): List<StoredEvent> = synchronized(lock) { ArrayList(stored.values) }

    /** Event ids committed more than once (must stay empty: the server's unique constraint). */
    fun duplicateCommits(): Map<String, Int> = synchronized(lock) { commits.filterValues { it > 1 } }

    override fun close() {
        closed = true
        runCatching { listener.close() }
        handlers.shutdownNow()
    }

    private fun bind(port: Int): ServerSocket =
        ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port), 64)
        }

    private fun startAccepting(socket: ServerSocket) {
        Thread(
            {
                while (!closed && !socket.isClosed) {
                    val connection =
                        try {
                            socket.accept()
                        } catch (_: IOException) {
                            break
                        }
                    try {
                        handlers.execute { serve(connection) }
                    } catch (_: Exception) {
                        runCatching { connection.close() }
                    }
                }
            },
            "fake-ingestion-accept",
        ).apply { isDaemon = true }.start()
    }

    private fun serve(connection: Socket) {
        connection.use { socket ->
            try {
                socket.soTimeout = 30_000
                val request = readRequest(socket.getInputStream()) ?: return
                if (request.method != "POST" || !request.path.endsWith(SpoolUploader.BATCHES_PATH)) {
                    respond(socket, 404, """{"detail":"not found"}""")
                    return
                }
                handleBatch(socket, request.body)
            } catch (_: SocketException) {
                // The client went away: nothing to answer.
            } catch (_: IOException) {
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun handleBatch(
        socket: Socket,
        body: String,
    ) {
        val batch = parseCanonicalJson(body) as Map<String, Any?>
        val batchId = batch["batch_id"] as String
        val capability = (batch["session_capability"] as? Map<String, Any?>) ?: emptyMap()
        val events = (batch["events"] as List<*>).map { it as Map<String, Any?> }
        val index = requests.getAndIncrement()
        val decided = fault(BatchRequest(index, batchId, events.map { it["event_id"] as String }))
        when (decided) {
            is Fault.Status -> {
                refusals.incrementAndGet()
                respond(socket, decided.status, "<html><body>error code: ${decided.status}</body></html>", "text/html")
                return
            }
            Fault.DropBeforeCommit -> return
            else -> Unit
        }
        if (!capabilityValid(capability)) {
            refusals.incrementAndGet()
            respond(socket, 401, """{"detail":"NOT_AUTHENTICATED"}""")
            return
        }
        val ack = commit(batchId, capability, events)
        when (decided) {
            Fault.CommitThenDrop -> return
            is Fault.CommitThenHold -> {
                decided.committed.countDown()
                decided.release.await(60, TimeUnit.SECONDS)
                return
            }
            else -> respond(socket, 200, ack)
        }
    }

    /** The server's ingestion transaction: a known batch replays its receipt, otherwise events + receipt commit together. */
    @Suppress("UNCHECKED_CAST")
    private fun commit(
        batchId: String,
        capability: Map<String, Any?>,
        events: List<Map<String, Any?>>,
    ): String =
        synchronized(lock) {
            receipts[batchId]?.let { receipt ->
                receiptReplays.incrementAndGet()
                return@synchronized receipt
            }
            val accepted = ArrayList<String>()
            val duplicate = ArrayList<String>()
            val rejected = ArrayList<Map<String, Any?>>()
            val seenInBatch = HashSet<String>()
            for (event in events) {
                val id = event["event_id"] as String
                val digest = canonicalJson(event)
                val known = digests[id]
                when {
                    known != null || !seenInBatch.add(id) ->
                        if (known == null || known == digest) {
                            duplicate.add(id)
                        } else {
                            rejected.add(linkedMapOf("event_id" to id, "reason" to "INTEGRITY_CONFLICT"))
                        }
                    !sessionAllowed(capability, event["research_session_id"] as? String) ->
                        rejected.add(linkedMapOf("event_id" to id, "reason" to "SESSION_TERMINAL"))
                    else -> {
                        digests[id] = digest
                        commits[id] = (commits[id] ?: 0) + 1
                        stored[id] =
                            StoredEvent(
                                eventId = id,
                                researchSessionId = event["research_session_id"] as? String,
                                agentRunId = event["agent_run_id"] as? String,
                                emitterId = event["emitter_id"] as? String,
                                emitterSequence = (event["emitter_sequence"] as? Number)?.toLong(),
                                payload = (event["payload"] as? Map<String, Any?>) ?: emptyMap(),
                            )
                        accepted.add(id)
                    }
                }
            }
            val receipt =
                canonicalJson(
                    linkedMapOf(
                        "receipt_id" to UUID.randomUUID().toString(),
                        "batch_id" to batchId,
                        "server_time" to "2026-12-19T00:00:00Z",
                        "accepted" to accepted,
                        "duplicate" to duplicate,
                        "rejected" to rejected,
                        "retryable" to emptyList<String>(),
                    ),
                )
            receipts[batchId] = receipt
            receipt
        }

    private class HttpRequest(
        val method: String,
        val path: String,
        val body: String,
    )

    private fun readRequest(input: InputStream): HttpRequest? {
        val head = ByteArrayOutputStream()
        var matched = 0
        while (matched < 4) {
            val next = input.read()
            if (next < 0) return null
            head.write(next)
            matched =
                when {
                    (matched == 0 || matched == 2) && next == '\r'.code -> matched + 1
                    (matched == 1 || matched == 3) && next == '\n'.code -> matched + 1
                    next == '\r'.code -> 1
                    else -> 0
                }
        }
        val lines = head.toString(StandardCharsets.ISO_8859_1).split("\r\n")
        val requestLine = lines.first().split(" ")
        if (requestLine.size < 2) return null
        val length =
            lines
                .drop(1)
                .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
                ?.toIntOrNull() ?: 0
        val body = input.readNBytes(length)
        if (body.size < length) return null
        return HttpRequest(requestLine[0], requestLine[1], String(body, StandardCharsets.UTF_8))
    }

    private fun respond(
        socket: Socket,
        status: Int,
        body: String,
        contentType: String = "application/json",
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val head =
            "HTTP/1.1 $status ${reasonOf(status)}\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(head.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }

    private fun reasonOf(status: Int): String =
        when (status) {
            200 -> "OK"
            401 -> "Unauthorized"
            404 -> "Not Found"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            524 -> "A Timeout Occurred"
            else -> "Status"
        }
}
