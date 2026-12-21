package me.code4me.research.spool

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import me.code4me.research.ide.AgentWriteIntents
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.EventSource
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A loopback-only IPC endpoint that accepts already-filtered canonical events
 * from the research proxy and appends them to a [DurableSpool].
 *
 * Implementations must expose the endpoint and the per-session capability and
 * must release the socket in [close] (idempotent).
 */
interface SpoolIpcServer {
    /** The authenticated loopback URL the proxy POSTs to. */
    val endpointUrl: String

    /** The fresh per-session capability the proxy must present. */
    val capability: String

    /**
     * Bind later deliveries to [context] (a rotated research session / new
     * agent run) without changing the endpoint or the capability, which are per
     * activation. Thread-safe; the default is a no-op for servers that do not
     * bind a context.
     */
    fun rebind(context: SpoolEventContext) = Unit

    /**
     * Collection ended: answer every later delivery with a 4xx and append
     * nothing. The proxy counts a 4xx as the spool's answer, so the batch is
     * neither retried nor spilled. One-way, thread-safe and idempotent; a
     * delivery already being appended completes.
     */
    fun refuseDeliveries()

    /** Stop accepting deliveries; safe to call more than once. */
    fun close()
}

/**
 * Authority of one authenticated IPC endpoint, supplied by the active IDE session.
 *
 * [agentRunId] is the native run minted for this activation. It is stamped only
 * on ACP-source events: IDE activity belongs to the session, not to a run, and
 * keeps `agent_run_id = null` (TA-04).
 */
data class SpoolEventContext(
    val studyId: String,
    val enrollmentId: String,
    val researchSessionId: String,
    val agentRunId: String? = null,
) {
    fun bind(event: CanonicalEvent): CanonicalEvent {
        require(event.studyId == null || event.studyId == studyId) { "Study context mismatch" }
        require(event.enrollmentId == null || event.enrollmentId == enrollmentId) { "Enrollment context mismatch" }
        require(event.researchSessionId == null || event.researchSessionId == researchSessionId) { "Session context mismatch" }
        // A run id on the event is authoritative, but it must agree with this
        // activation when both are present: a different run is another window's
        // event and is rejected, never relabelled.
        require(agentRunId == null || event.agentRunId == null || event.agentRunId == agentRunId) {
            "Agent run context mismatch"
        }
        val boundRunId =
            event.agentRunId
                ?: agentRunId?.takeIf { event.source == EventSource.ACP }
        return event.copy(
            studyId = studyId,
            enrollmentId = enrollmentId,
            researchSessionId = researchSessionId,
            agentRunId = boundRunId,
        )
    }
}

/**
 * Local, authenticated spool IPC server (Gap 2).
 *
 * Contract:
 * - binds only [InetAddress.getLoopbackAddress] on an ephemeral port;
 * - every request must carry `X-Research-Capability` equal (constant-time) to
 *   the fresh per-session [capability], otherwise `401` and no append;
 * - `POST /spool` accepts `{schema_version, proxy_digest?, emitter_id?,
 *   events:[<canonical event>...]}` and appends each event durably (the
 *   [DurableSpool] `fsync`s) **before** responding;
 * - an `event_id` already present in the spool is answered as `duplicate` and
 *   is never appended twice;
 * - malformed JSON is `400`, an oversized body is `413`, and a bad schema is
 *   `400`;
 * - a request with an event the spool could not store is `500` (the proxy
 *   retries it, and spills it once the IDE is gone), never a 2xx;
 * - after [refuseDeliveries] every authorized delivery is `403` before its
 *   body is read, and nothing is appended;
 * - `POST /write-intent` (same capability) records a study agent's write intent in
 *   memory only (decision 09, [AgentWriteIntents]) and never appends to the spool;
 * - it never writes protocol frames to stdout.
 *
 * @property spool the durable local spool that remains the delivery authority.
 * @property maxBodyBytes hard limit on an accepted request body.
 * @property maxEventsPerRequest hard limit on events in one request.
 */
class ResearchSpoolIpcServer(
    private val spool: DurableSpool,
    capability: String? = null,
    private val maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
    private val maxEventsPerRequest: Int = DEFAULT_MAX_EVENTS_PER_REQUEST,
    private val bindAddress: InetAddress = InetAddress.getLoopbackAddress(),
    private val onEventAppended: (CanonicalEvent) -> Unit = {},
    eventContext: SpoolEventContext? = null,
    /**
     * The window's study-agent write intents (decision 09), fed by `POST /write-intent`.
     * `null` answers that path with 404, which the proxy counts and forwards anyway.
     */
    private val writeIntents: AgentWriteIntents? = null,
) : SpoolIpcServer {
    init {
        require(maxBodyBytes > 0) { "maxBodyBytes must be positive" }
        require(maxEventsPerRequest > 0) { "maxEventsPerRequest must be positive" }
    }

    /**
     * The session/run authority deliveries are bound to. Replaced atomically by
     * [rebind] when the research session rotates; a request in flight binds
     * against whichever context it read, never a mix.
     */
    @Volatile private var eventContext: SpoolEventContext? = eventContext

    override fun rebind(context: SpoolEventContext) {
        eventContext = context
    }

    override val capability: String =
        capability?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString().replace("-", "")

    private val server: HttpServer = HttpServer.create(InetSocketAddress(bindAddress, 0), 0)

    // Bounded daemon pools: a leaked server never keeps the JVM alive and a burst
    // of proxy POSTs cannot spawn unbounded OS threads. The server's own threads
    // only take requests and answer write-intent notices (memory only); every
    // `/spool` request is handed to its own pool, because its append waits for an
    // fsync and the spool's monitor. A slow fsync therefore never delays a
    // write-intent notice, which the proxy waits for at most 1 s before it marks
    // the write unknown.
    private val executor: ExecutorService =
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, THREAD_NAME).apply { isDaemon = true }
        }

    private val spoolExecutor: ExecutorService =
        Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, SPOOL_THREAD_NAME).apply { isDaemon = true }
        }

    @Volatile private var closed = false

    @Volatile private var refusing = false

    override val endpointUrl: String
        get() = "http://${hostFor(server.address.address)}:${server.address.port}$SPOOL_PATH"

    init {
        server.executor = executor
        server.createContext(SPOOL_PATH) { exchange -> handOffSpoolRequest(exchange) }
        server.createContext(WRITE_INTENT_PATH) { exchange -> handleWriteIntentSafely(exchange) }
        server.start()
    }

    override fun refuseDeliveries() {
        refusing = true
    }

    override fun close() {
        if (closed) return
        closed = true
        server.stop(0)
        executor.shutdownNow()
        spoolExecutor.shutdownNow()
    }

    /**
     * Runs a `/spool` request on [spoolExecutor]; the exchange is answered and closed there.
     * When that pool no longer takes work (the server is closing), the request is answered
     * `503` at once: no answer, so the proxy retries and spills it.
     */
    private fun handOffSpoolRequest(exchange: HttpExchange) {
        try {
            spoolExecutor.execute { handleSafely(exchange) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            runCatching { respond(exchange, HTTP_SERVICE_UNAVAILABLE, mapOf("error" to "spool unavailable")) }
            runCatching { exchange.close() }
        }
    }

    private fun handleSafely(exchange: HttpExchange) {
        try {
            handle(exchange)
        } catch (_: Exception) {
            runCatching { respond(exchange, HTTP_INTERNAL_ERROR, mapOf("error" to "spool unavailable")) }
        } finally {
            runCatching { exchange.close() }
        }
    }

    private fun handle(exchange: HttpExchange) {
        if (exchange.requestMethod != "POST") {
            respond(exchange, HTTP_METHOD_NOT_ALLOWED, mapOf("error" to "method not allowed"))
            return
        }
        if (!authorized(exchange)) {
            respond(exchange, HTTP_UNAUTHORIZED, mapOf("error" to "invalid capability"))
            return
        }
        if (refusing) {
            respond(exchange, HTTP_FORBIDDEN, mapOf("error" to "collection ended"))
            return
        }
        val declaredLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (declaredLength != null && declaredLength > maxBodyBytes) {
            respond(exchange, HTTP_PAYLOAD_TOO_LARGE, mapOf("error" to "body too large"))
            return
        }
        val body = readBounded(exchange.requestBody)
        if (body == null) {
            respond(exchange, HTTP_PAYLOAD_TOO_LARGE, mapOf("error" to "body too large"))
            return
        }
        val parsed =
            try {
                parseCanonicalJson(body)
            } catch (_: Exception) {
                respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "malformed json"))
                return
            }
        if (parsed !is Map<*, *>) {
            respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "body must be a json object"))
            return
        }
        val schemaVersion = parsed["schema_version"] as? String
        if (schemaVersion != SCHEMA_VERSION) {
            respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "unsupported schema_version"))
            return
        }
        val rawEvents = parsed["events"]
        if (rawEvents !is List<*>) {
            respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "events must be a list"))
            return
        }
        if (rawEvents.size > maxEventsPerRequest) {
            respond(exchange, HTTP_PAYLOAD_TOO_LARGE, mapOf("error" to "too many events"))
            return
        }
        val events = ArrayList<CanonicalEvent>(rawEvents.size)
        val invalid = ArrayList<Map<String, Any?>>()
        // One context per request: a rotation racing this request must not bind
        // half the events to the old session and half to the new one.
        val context = eventContext
        for (raw in rawEvents) {
            val parsed = parseEvent(raw)
            val bound = parsed?.let { event -> runCatching { context?.bind(event) ?: event }.getOrNull() }
            when {
                bound != null -> events.add(bound)
                else -> {
                    val id = (raw as? Map<*, *>)?.get("event_id") as? String
                    // Distinguish a well-formed event for another session from a
                    // malformed one: operators need to tell them apart.
                    val reason = if (parsed != null) "context_mismatch" else "invalid_event"
                    invalid.add(linkedMapOf("event_id" to id, "reason" to reason))
                }
            }
        }
        if (refusing) {
            // Refused while the body was read: still nothing is appended.
            respond(exchange, HTTP_FORBIDDEN, mapOf("error" to "collection ended"))
            return
        }
        val outcome = appendAll(events)
        if (outcome.rejected.isNotEmpty()) {
            // An event the spool could not store (its directory gone, the spool ended by a
            // sign-out, a scanner locking the file) is not answered: a 2xx would make the
            // proxy drop it. A 5xx is retried, and spilled once the IDE is gone; what was
            // stored meanwhile comes back as a duplicate (the proxy's contract, spool_client.py).
            respond(exchange, HTTP_INTERNAL_ERROR, mapOf("error" to "spool unavailable"))
            return
        }
        respond(
            exchange,
            HTTP_OK,
            linkedMapOf(
                "accepted" to outcome.accepted,
                "duplicate" to outcome.duplicate,
                "rejected" to (invalid + outcome.rejected),
            ),
        )
    }

    private fun handleWriteIntentSafely(exchange: HttpExchange) {
        try {
            handleWriteIntent(exchange)
        } catch (_: Exception) {
            runCatching { respond(exchange, HTTP_INTERNAL_ERROR, mapOf("error" to "write intent unavailable")) }
        } finally {
            runCatching { exchange.close() }
        }
    }

    /**
     * `POST /write-intent` (decision 09): the proxy announces a study agent's
     * `fs/write_text_file` (`{op:"begin", intent_id, acp_session_id, path}`) before it
     * forwards it, and the host's answer ends it (`{op:"end", intent_id}`; with
     * `"immediate": true` for a write the host refused, which ends without the grace).
     *
     * Same capability as `/spool` (401 without it), 403 once deliveries are refused, 404
     * without an intent registry, 413 above [MAX_WRITE_INTENT_BODY_BYTES], 400 for a
     * malformed notice, 503 when the registry is full. The run is this endpoint's own
     * context, never a request field. Nothing is appended to the spool, and the path is
     * never logged or echoed: it lives only in [AgentWriteIntents], in memory.
     */
    private fun handleWriteIntent(exchange: HttpExchange) {
        if (exchange.requestMethod != "POST") {
            respond(exchange, HTTP_METHOD_NOT_ALLOWED, mapOf("error" to "method not allowed"))
            return
        }
        if (!authorized(exchange)) {
            respond(exchange, HTTP_UNAUTHORIZED, mapOf("error" to "invalid capability"))
            return
        }
        if (refusing) {
            respond(exchange, HTTP_FORBIDDEN, mapOf("error" to "collection ended"))
            return
        }
        val intents = writeIntents
        if (intents == null) {
            respond(exchange, HTTP_NOT_FOUND, mapOf("error" to "write intents not enabled"))
            return
        }
        val declaredLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (declaredLength != null && declaredLength > MAX_WRITE_INTENT_BODY_BYTES) {
            respond(exchange, HTTP_PAYLOAD_TOO_LARGE, mapOf("error" to "body too large"))
            return
        }
        val body = readBoundedTo(exchange.requestBody, MAX_WRITE_INTENT_BODY_BYTES)
        if (body == null) {
            respond(exchange, HTTP_PAYLOAD_TOO_LARGE, mapOf("error" to "body too large"))
            return
        }
        val notice = runCatching { parseCanonicalJson(body) }.getOrNull() as? Map<*, *>
        val intentId = notice?.get("intent_id") as? String
        if (notice == null || intentId == null) {
            respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "malformed write intent"))
            return
        }
        when (notice["op"]) {
            "begin" -> {
                val path = notice["path"] as? String
                val chat = notice["acp_session_id"] as? String
                if (path == null) {
                    respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "malformed write intent"))
                    return
                }
                when (intents.begin(intentId, path, chat, eventContext?.agentRunId)) {
                    AgentWriteIntents.BeginResult.RECORDED -> respond(exchange, HTTP_OK, mapOf("status" to "recorded"))
                    AgentWriteIntents.BeginResult.INVALID ->
                        respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "malformed write intent"))
                    AgentWriteIntents.BeginResult.FULL ->
                        respond(exchange, HTTP_SERVICE_UNAVAILABLE, mapOf("error" to "too many write intents"))
                }
            }
            "end" -> {
                // `immediate`: the host refused the write, so it ends without the grace (issue 22).
                intents.end(intentId, immediate = notice["immediate"] == true)
                respond(exchange, HTTP_OK, mapOf("status" to "ended"))
            }
            else -> respond(exchange, HTTP_BAD_REQUEST, mapOf("error" to "malformed write intent"))
        }
    }

    private fun readBoundedTo(
        input: InputStream,
        limit: Int,
    ): String? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) return null
            output.write(buffer, 0, read)
        }
        return output.toString(StandardCharsets.UTF_8)
    }

    private data class AppendOutcome(
        val accepted: List<String>,
        val duplicate: List<String>,
        val rejected: List<Map<String, Any?>>,
    )

    private fun appendAll(events: List<CanonicalEvent>): AppendOutcome {
        if (events.isEmpty()) return AppendOutcome(emptyList(), emptyList(), emptyList())
        // Fast path: atomically deduplicate and write the entire batch with one
        // disk write + one fsync instead of up to 500 separate opens and fsyncs.
        try {
            val (accepted, duplicate) = spool.appendUniqueBatch(events)
            for (event in events) notifyAppended(event)
            return AppendOutcome(accepted, duplicate, emptyList())
        } catch (_: Exception) {
            // If write succeeded but fsync failed, require an explicit fsync
            // barrier before trusting the spool's known ids so unsynchronized page
            // cache records are never falsely acknowledged as durable duplicates.
            try {
                spool.syncSpoolFile()
            } catch (_: Exception) {
                return AppendOutcome(
                    accepted = emptyList(),
                    duplicate = emptyList(),
                    rejected = events.map { linkedMapOf("event_id" to it.eventId, "reason" to "append_failed") },
                )
            }
        }
        // One event at a time, each deduplicated and appended in one spool call: a lookup
        // and an append in two calls let two IPC threads that deliver the same event id
        // (a proxy resending after a timeout) both find it absent and both append it.
        val accepted = ArrayList<String>()
        val duplicate = ArrayList<String>()
        val rejected = ArrayList<Map<String, Any?>>()
        for (event in events) {
            val id = event.eventId
            try {
                val (stored, known) = spool.appendUniqueBatch(listOf(event))
                accepted.addAll(stored)
                duplicate.addAll(known)
                notifyAppended(event)
            } catch (_: Exception) {
                rejected.add(linkedMapOf("event_id" to id, "reason" to "append_failed"))
            }
        }
        return AppendOutcome(accepted, duplicate, rejected)
    }

    /**
     * Notify the optional observer that [event] is known to the spool. Never
     * throws: an observer failure must not change the delivery response.
     */
    private fun notifyAppended(event: CanonicalEvent) {
        runCatching { onEventAppended(event) }
    }

    private fun parseEvent(raw: Any?): CanonicalEvent? {
        val map = raw as? Map<*, *> ?: return null
        @Suppress("UNCHECKED_CAST")
        val stringKeyed = map as? Map<String, Any?>
        if (stringKeyed == null) {
            val converted = LinkedHashMap<String, Any?>()
            for ((key, value) in map) {
                converted[key?.toString() ?: return null] = value
            }
            return runCatching { CanonicalEvent.fromCanonicalMap(converted) }.getOrNull()
        }
        return runCatching { CanonicalEvent.fromCanonicalMap(stringKeyed) }.getOrNull()
    }

    private fun authorized(exchange: HttpExchange): Boolean {
        val provided = exchange.requestHeaders.getFirst(CAPABILITY_HEADER) ?: return false
        return MessageDigest.isEqual(
            provided.toByteArray(StandardCharsets.UTF_8),
            capability.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun readBounded(input: InputStream): String? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBodyBytes) return null
            output.write(buffer, 0, read)
        }
        return output.toString(StandardCharsets.UTF_8)
    }

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        payload: Map<String, Any?>,
    ) {
        val bytes = canonicalJson(payload).toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun hostFor(address: InetAddress): String =
        if (address.address.size == IPV6_BYTES) "[${address.hostAddress}]" else address.hostAddress

    companion object {
        const val CAPABILITY_HEADER: String = "X-Research-Capability"
        const val SPOOL_PATH: String = "/spool"
        const val SCHEMA_VERSION: String = "1"
        const val DEFAULT_MAX_BODY_BYTES: Int = 2_000_000
        const val DEFAULT_MAX_EVENTS_PER_REQUEST: Int = 500

        /** The proxy's write-intent notices (decision 09), on the same loopback server. */
        const val WRITE_INTENT_PATH: String = "/write-intent"

        /** A write-intent notice is small: a path, two ids and an op. */
        const val MAX_WRITE_INTENT_BODY_BYTES: Int = 16 * 1024

        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_SERVICE_UNAVAILABLE = 503
        private const val HTTP_OK = 200
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private const val HTTP_METHOD_NOT_ALLOWED = 405
        private const val HTTP_PAYLOAD_TOO_LARGE = 413
        private const val HTTP_INTERNAL_ERROR = 500
        private const val READ_BUFFER_BYTES = 8_192
        private const val IPV6_BYTES = 16
        private const val THREAD_NAME = "code4me-research-spool-ipc"
        private const val SPOOL_THREAD_NAME = "code4me-research-spool-append"
    }
}
