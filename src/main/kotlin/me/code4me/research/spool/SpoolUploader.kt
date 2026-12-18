package me.code4me.research.spool

import me.code4me.research.spool.RetryBackoff
import me.code4me.research.spool.TelemetryBatchAckV1
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.UUID

/**
 * A session-owned delivery component whose lifetime the manager owns.
 *
 * [start] begins background delivery (if any); [close] stops it and is
 * idempotent. Implementations must never throw out of either method.
 */
interface SpoolDelivery {
    /** Begin automatic delivery; idempotent. */
    fun start()

    /** Stop automatic delivery and release resources; idempotent. */
    fun close()

    /** Whether automatic delivery is currently running. */
    val isRunning: Boolean

    /**
     * Adopt a refreshed session capability for future deliveries.
     *
     * A capability is short-lived, so a `401`/`403` is usually just an expired
     * credential rather than a revocation. Adopting a freshly bootstrapped
     * capability must therefore clear any prior revoked state so delivery
     * resumes without an IDE restart. Returns `true` when the capability was
     * adopted; the default is a best-effort no-op for deliveries that do not
     * authenticate with a session capability.
     */
    fun updateCapability(capability: Map<String, Any?>): Boolean = false

    /**
     * One bounded best-effort delivery pass used by the pre-withdrawal flush.
     * Returns `null` for deliveries that do not support a manual pass; never
     * throws and never blocks indefinitely (the caller imposes the timeout).
     */
    fun drainOnce(): SpoolUploadResult? = null

    /**
     * Participant-safe snapshot of the current delivery state. Never exposes the
     * upload URL, capability, event ids, or raw server error text.
     */
    fun state(): SpoolUploaderState = SpoolUploaderState()
}

/** Everything the manager must supply to construct a spool uploader. */
data class SpoolUploaderContext(
    val spool: DurableSpool,
    val serverBaseUrl: String,
    val sessionCapability: Map<String, Any?>,
    val clientInstanceId: String,
    val httpClient: Call.Factory,
    /** The research session this activation uploads for (see [SpoolUploader.researchSessionId]). */
    val researchSessionId: String? = null,
    /** Optional hook invoked when HTTP 401/403 hits so the manager can refresh capability promptly. */
    val onCapabilityRefused: (() -> Unit)? = null,
)

/** Participant-safe snapshot of the uploader's delivery state. */
data class SpoolUploaderState(
    val revoked: Boolean = false,
    val spoolFull: Boolean = false,
    val nextAttemptAtEpochMs: Long? = null,
    val lastError: String? = null,
    val pendingCount: Int = 0,
    val lastUploadAtEpochMs: Long? = null,
    /**
     * Cumulative count of records this uploader discarded after a permanent
     * per-event rejection. Nothing is discarded silently: every discard is
     * logged through the diagnostics hook and surfaced here.
     */
    val discardedCount: Int = 0,
)

/** Outcome of one [SpoolUploader.uploadOnce] call. */
data class SpoolUploadResult(
    val attempted: Boolean = false,
    val acknowledged: Int = 0,
    val rejected: Int = 0,
    val discarded: Int = 0,
    val retryable: Int = 0,
    val revoked: Boolean = false,
    val deferred: Boolean = false,
    val retryAtEpochMs: Long? = null,
    val backoffMs: Long? = null,
    val pendingCount: Int = 0,
    val error: String? = null,
)

/**
 * Local spool uploader (Gap 3).
 *
 * It takes up to [maxEventsPerBatch] pending records **of one research
 * session** (the server validates every batch against a single session, so a
 * pass groups the pending window by `research_session_id` and ships the oldest
 * group; other sessions' records wait for the next pass), builds a
 * `TelemetryBatchRequestV1` JSON body (with the signed `session_capability`
 * object from the validated manifest), POSTs it to
 * `{serverBaseUrl}/api/research/telemetry/batches` through the injected OkHttp
 * [Call.Factory], and applies the returned `TelemetryBatchAckV1`:
 *
 * - only `accepted` + `duplicate` ids are acknowledged/deleted from the spool;
 * - permanently `rejected` ids (including `SESSION_TERMINAL`, an event that
 *   missed its ended session's grace window) are dropped after a local
 *   diagnostic and counted in [SpoolUploaderState.discardedCount], so they are
 *   never retried forever and never discarded silently;
 * - `retryable` ids, transport failures, and `5xx` retain everything and retry
 *   with capped exponential backoff + jitter ([RetryBackoff]), honouring a server
 *   `retry_hint` when one is present;
 * - a `401`/`403` or a `REVOKED`/`ENROLLMENT_NOT_ACTIVE`/`STUDY_STOPPED`
 *   disposition stops uploads and deletes nothing unacknowledged. The terminal
 *   state is persisted in the spool directory so it survives a restart until a
 *   capability refresh clears it.
 *
 * Records of another research session are never discarded here: after an idle
 * rotation the previous session's tail is uploaded in its own batch and the
 * server accepts it within the session's grace window.
 *
 * Restart recovery is purely from persisted spool state: there is no in-memory
 * delivery cursor. `batch_id` is derived deterministically from the pending
 * event ids, so a lost-ACK retry of the same pending set reuses the original
 * receipt instead of minting a new one.
 */
class SpoolUploader(
    private val spool: DurableSpool,
    serverBaseUrl: String,
    sessionCapability: Map<String, Any?>,
    private val clientInstanceId: String,
    private val httpClient: Call.Factory,
    private val maxEventsPerBatch: Int = DEFAULT_MAX_EVENTS_PER_BATCH,
    private val backoff: RetryBackoff = RetryBackoff(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val diagnostics: (String) -> Unit = {},
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val batchIdFactory: (List<String>) -> String = { deterministicBatchId(it) },
    private val sleep: (Long) -> Unit = { millis -> Thread.sleep(millis) },
    /**
     * The research session this uploader currently delivers for. The spool
     * directory is per enrollment/context and outlives a session: after an idle
     * rotation the same directory holds the previous session's tail and the new
     * session's records. Every batch carries exactly one session, so a record
     * without a `research_session_id` joins this session's group. Records of
     * other sessions are uploaded in their own batches, never dropped. `null`
     * (tests, legacy callers) treats unlabelled records as one group. The
     * capability's own `research_session_id` wins.
     */
    private val researchSessionId: String? = null,
    /**
     * Optional hook notified when the server (or an edge proxy) returns HTTP
     * 401/403 so the session manager can trigger an immediate debounced
     * capability refresh instead of waiting for the periodic refresh interval.
     */
    private val onCapabilityRefused: (() -> Unit)? = null,
) : SpoolDelivery {
    init {
        require(serverBaseUrl.isNotBlank()) { "serverBaseUrl must not be blank" }
        require(clientInstanceId.isNotBlank()) { "clientInstanceId must not be blank" }
        require(maxEventsPerBatch > 0) { "maxEventsPerBatch must be positive" }
        require(pollIntervalMs > 0) { "pollIntervalMs must be positive" }
    }

    private val endpoint: String = serverBaseUrl.trim().trimEnd('/') + BATCHES_PATH

    private val lock = Any()

    /**
     * The capability used for every future batch. Mutable because a capability
     * expires long before a session does: the manager hands a re-bootstrapped
     * capability to the already-running uploader through [updateCapability]
     * instead of tearing the uploader down and rebuilding it.
     */
    @Volatile private var currentCapability: Map<String, Any?> = sessionCapability

    /** Durable marker recording a terminal/revoked state across restarts (TS-06). */
    private val terminalMarker: Path = spool.directory.resolve(TERMINAL_MARKER)

    /**
     * A marker written for another research session is stale: the session it
     * recorded as terminal is not the one this uploader delivers for.
     */
    private val persistedTerminalReason: String? = loadTerminalReason()

    @Volatile private var revoked: Boolean = persistedTerminalReason != null

    @Volatile private var running = false

    @Volatile private var worker: Thread? = null

    @Volatile private var lastError: String? = persistedTerminalReason

    @Volatile private var nextAttemptAtEpochMs: Long? = null

    @Volatile private var lastBackoffMs: Long? = null

    @Volatile private var spoolFull = false

    @Volatile private var lastUploadAtEpochMs: Long? = null

    /** Cumulative permanent-rejection discards by this uploader (see [SpoolUploaderState.discardedCount]). */
    @Volatile private var discardedTotal: Int = 0

    private var attempts = 0

    override val isRunning: Boolean
        get() = running

    /**
     * Adopt [capability] for future batches and clear a prior revoked state.
     *
     * An expired capability is the common cause of a `401`/`403`, so a refresh
     * must be able to lift the revocation the uploader recorded for it: the
     * worker thread keeps polling and resumes delivery on the next cycle.
     * Never throws; a blank capability is refused without mutating state.
     */
    override fun updateCapability(capability: Map<String, Any?>): Boolean {
        if (capability.isEmpty()) return false
        synchronized(lock) {
            currentCapability = capability
            val wasRevoked = revoked
            revoked = false
            lastError = null
            resetBackoff()
            clearTerminalMarker()
            if (wasRevoked) {
                diagnostics("proxy: telemetry capability refreshed; resuming delivery")
            }
        }
        return true
    }

    /**
     * Participant-safe snapshot of the delivery state. Uses [DurableSpool.cachedStats]
     * so callers on the IntelliJ EDT never block on the spool monitor or disk I/O.
     */
    override fun state(): SpoolUploaderState =
        SpoolUploaderState(
            revoked = revoked,
            spoolFull = spoolFull,
            nextAttemptAtEpochMs = nextAttemptAtEpochMs,
            lastError = lastError,
            pendingCount = cachedPendingCount(),
            lastUploadAtEpochMs = lastUploadAtEpochMs,
            discardedCount = discardedTotal,
        )

    /**
     * Attempt exactly one upload pass for one research session's records. Never
     * throws: every failure is returned as a typed [SpoolUploadResult] and leaves
     * the spool intact for a later retry.
     */
    fun uploadOnce(): SpoolUploadResult =
        synchronized(lock) {
            if (revoked) {
                return@synchronized SpoolUploadResult(attempted = false, revoked = true, pendingCount = pendingCount())
            }
            refreshQuota()
            val now = clock()
            val readyAt = nextAttemptAtEpochMs
            if (readyAt != null && readyAt > now) {
                return@synchronized SpoolUploadResult(
                    attempted = false,
                    deferred = true,
                    retryAtEpochMs = readyAt,
                    pendingCount = pendingCount(),
                )
            }
            val pendingRecords =
                try {
                    spool.pending(maxEventsPerBatch)
                } catch (exception: Exception) {
                    return@synchronized failure("spool read failed: ${exception.message}")
                }
            val records = oldestSessionGroup(pendingRecords)
            if (records.isEmpty()) {
                lastError = null
                return@synchronized SpoolUploadResult(attempted = false, pendingCount = pendingCount())
            }
            val body = canonicalJson(buildBatch(records))
            when (val transport = execute(body)) {
                is Transport.Ack -> applyAck(transport.ack, records)
                is Transport.Revoked -> {
                    markRevoked(transport.detail)
                    if (transport.triggerRefresh) {
                        runCatching { onCapabilityRefused?.invoke() }
                    }
                    SpoolUploadResult(
                        attempted = true,
                        revoked = true,
                        pendingCount = pendingCount(),
                        error = transport.detail,
                    )
                }
                is Transport.Retryable -> {
                    val delay = scheduleBackoff()
                    SpoolUploadResult(
                        attempted = true,
                        retryable = records.size,
                        retryAtEpochMs = nextAttemptAtEpochMs,
                        backoffMs = delay,
                        pendingCount = pendingCount(),
                        error = transport.detail,
                    )
                }
            }
        }

    override fun drainOnce(): SpoolUploadResult? = uploadOnce()

    override fun start() {
        if (running) return
        running = true
        val thread =
            Thread(
                {
                    while (running) {
                        val result =
                            try {
                                uploadOnce()
                            } catch (_: Exception) {
                                null
                            }
                        if (!running) break
                        val delay = delayBeforeNextCycle(result)
                        try {
                            sleep(delay)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                },
                THREAD_NAME,
            )
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    override fun close() {
        running = false
        worker?.interrupt()
        worker = null
    }

    private fun delayBeforeNextCycle(result: SpoolUploadResult?): Long {
        val retryAt = result?.retryAtEpochMs
        val remaining = retryAt?.let { (it - clock()).coerceAtLeast(0L) }
        return when {
            remaining != null && remaining > 0 -> remaining
            else -> pollIntervalMs
        }.coerceAtLeast(1L)
    }

    private fun buildBatch(records: List<SpoolRecord>): Map<String, Any?> =
        linkedMapOf(
            "batch_id" to batchIdFactory(records.map { it.eventId }),
            "protocol_version" to PROTOCOL_VERSION,
            "telemetry_schema_version" to TELEMETRY_SCHEMA_VERSION,
            "session_capability" to currentCapability,
            "client_instance_id" to clientInstanceId,
            "events" to records.map { it.event.toCanonicalMap() },
        )

    private fun applyAck(
        ack: TelemetryBatchAckV1,
        records: List<SpoolRecord>,
    ): SpoolUploadResult {
        val acknowledged = ack.acknowledgedIds()
        val revokedRejected = ack.rejected.filter { ack.reasons[it] in TelemetryBatchAckV1.REVOCATION_REASONS }
        val permanentRejected = ack.rejected.filterNot { it in revokedRejected }
        val acknowledgedCount =
            try {
                spool.acknowledge(acknowledged)
            } catch (exception: Exception) {
                return failure("spool acknowledge failed: ${exception.message}")
            }
        var discarded = 0
        if (permanentRejected.isNotEmpty()) {
            // Never silent: name the typed reasons (never the ids or payloads) so a
            // support log can tell a late tail (SESSION_TERMINAL) from a schema
            // problem, and count the loss for the participant status surface.
            val reasons =
                permanentRejected
                    .map { ack.reasons[it] ?: "UNSPECIFIED" }
                    .groupingBy { it }
                    .eachCount()
                    .entries
                    .joinToString(", ") { (reason, count) -> "$reason x$count" }
            diagnostics("proxy: server permanently rejected ${permanentRejected.size} event(s) ($reasons); dropping them")
            discarded =
                try {
                    spool.discard(permanentRejected)
                } catch (exception: Exception) {
                    return failure("spool discard failed: ${exception.message}")
                }
            discardedTotal += discarded
        }
        if (revokedRejected.isNotEmpty()) {
            // Revocation: never delete the revoked (unacknowledged) data.
            markRevoked("enrollment revoked by the server")
        }
        if (revoked) {
            // A terminal disposition outranks any retry bookkeeping.
            resetBackoff()
        } else if (ack.retryable.isNotEmpty()) {
            val hint = ack.retryHints.values.maxOrNull()
            if (hint != null) scheduleFromHint(hint) else scheduleBackoff()
        } else {
            resetBackoff()
        }
        if (spool.shouldCompact()) {
            runCatching { spool.compact() }
        }
        lastUploadAtEpochMs = clock()
        lastError = null
        refreshQuota()
        return SpoolUploadResult(
            attempted = true,
            acknowledged = acknowledgedCount,
            rejected = permanentRejected.size,
            discarded = discarded,
            retryable = ack.retryable.size,
            revoked = revoked,
            retryAtEpochMs = nextAttemptAtEpochMs,
            backoffMs = lastBackoffMs,
            pendingCount = pendingCount(),
        )
    }

    private sealed interface Transport {
        data class Ack(val ack: TelemetryBatchAckV1) : Transport

        data class Retryable(val detail: String) : Transport

        data class Revoked(
            val detail: String,
            val triggerRefresh: Boolean = false,
        ) : Transport
    }

    private fun execute(body: String): Transport =
        try {
            val request =
                Request
                    .Builder()
                    .url(endpoint)
                    .post(body.toRequestBody(JSON_MEDIA_TYPE))
                    .header("Accept", "application/json")
                    .build()
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                val responseBody = response.body?.string().orEmpty()
                when {
                    code == HTTP_UNAUTHORIZED || code == HTTP_FORBIDDEN ->
                        Transport.Revoked(
                            detail = "server refused the session capability (HTTP $code)",
                            triggerRefresh = true,
                        )
                    response.isSuccessful -> {
                        val ack = runCatching { TelemetryBatchAckV1.fromWireText(responseBody) }.getOrNull()
                        if (ack == null) {
                            Transport.Retryable("telemetry acknowledgement was not parseable (HTTP $code)")
                        } else {
                            Transport.Ack(ack)
                        }
                    }
                    else -> Transport.Retryable("telemetry upload failed with HTTP $code")
                }
            }
        } catch (exception: IOException) {
            Transport.Retryable("telemetry upload failed: ${exception.message ?: "network error"}")
        } catch (exception: Exception) {
            Transport.Retryable("telemetry upload failed: ${exception.message ?: "unexpected error"}")
        }

    private fun markRevoked(detail: String) {
        revoked = true
        lastError = detail
        nextAttemptAtEpochMs = null
        persistTerminalMarker(detail)
        diagnostics("proxy: telemetry upload stopped: $detail")
    }

    /** The research session this uploader delivers for, if known. */
    private fun currentSessionId(): String? =
        (currentCapability["research_session_id"] as? String)?.takeIf { it.isNotBlank() }
            ?: researchSessionId?.takeIf { it.isNotBlank() }

    /**
     * The single-session group this pass uploads: the pending window grouped by
     * the recorded `research_session_id` (a missing id joins the current
     * session's group), choosing the group whose first record is the oldest.
     * Every other group stays pending, untouched, for a later pass, so a batch
     * never mixes sessions and nothing is discarded for belonging to another
     * (ended) session.
     */
    private fun oldestSessionGroup(records: List<SpoolRecord>): List<SpoolRecord> {
        if (records.isEmpty()) return records
        val current = currentSessionId()
        val groups = LinkedHashMap<String?, MutableList<SpoolRecord>>()
        for (record in records) {
            val recorded = record.event.researchSessionId?.takeIf { it.isNotBlank() } ?: current
            groups.getOrPut(recorded) { ArrayList() }.add(record)
        }
        if (groups.size == 1) return records
        // The pending window is in append order, so the first record of each
        // group is its oldest; ties keep the earlier group.
        return groups.values.minByOrNull { it.first().createdAtEpochMs } ?: records
    }

    /**
     * Load a persisted terminal/revoked reason, if any. Existence means terminal,
     * unless the marker names another research session: that one ended, and a
     * marker left behind by its uploader must not silence this session too.
     */
    private fun loadTerminalReason(): String? {
        return try {
            if (!Files.exists(terminalMarker)) {
                null
            } else {
                val parsed = runCatching { parseCanonicalJson(Files.readString(terminalMarker)) }.getOrNull()
                val marker = parsed as? Map<*, *>
                val markedSession = marker?.get("research_session_id") as? String
                val sessionId = currentSessionId()
                if (!markedSession.isNullOrBlank() && sessionId != null && markedSession != sessionId) {
                    clearTerminalMarker()
                    null
                } else {
                    marker?.get("reason") as? String ?: DEFAULT_TERMINAL_REASON
                }
            }
        } catch (_: Exception) {
            DEFAULT_TERMINAL_REASON
        }
    }

    /** Persist the terminal state durably so it survives a restart (TS-06). */
    private fun persistTerminalMarker(reason: String) {
        try {
            val payload =
                canonicalJson(
                    linkedMapOf(
                        "reason" to reason,
                        "revoked_at_ms" to clock(),
                        "research_session_id" to currentSessionId(),
                    ),
                )
            FileOutputStream(terminalMarker.toFile(), false).use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            fsyncDirectory(spool.directory)
        } catch (_: Exception) {
        }
    }

    /** Clear the terminal marker after a capability refresh (server reauthorization). */
    private fun clearTerminalMarker() {
        try {
            Files.deleteIfExists(terminalMarker)
            fsyncDirectory(spool.directory)
        } catch (_: Exception) {
        }
    }

    private fun fsyncDirectory(path: Path) {
        try {
            FileChannel.open(path, StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
        } catch (_: Exception) {
        }
    }

    private fun scheduleBackoff(): Long {
        val delay = backoff.delayForAttempt(attempts + 1)
        attempts += 1
        lastBackoffMs = delay
        lastError = lastError ?: "telemetry upload will be retried"
        nextAttemptAtEpochMs = clock() + delay
        return delay
    }

    /** Schedule the next attempt from a server-provided retry hint (TI-05). */
    private fun scheduleFromHint(hintMs: Long): Long {
        // A zero/short hint is not permission to spin on an unchanged batch.
        // In particular, an expired capability may need a later bootstrap
        // refresh; retrying every millisecond only exhausts the API rate limit.
        val delay = maxOf(hintMs, backoff.delayForAttempt(attempts + 1))
        attempts += 1
        lastBackoffMs = delay
        lastError = lastError ?: "telemetry upload will be retried"
        nextAttemptAtEpochMs = clock() + delay
        return delay
    }

    private fun resetBackoff() {
        attempts = 0
        lastBackoffMs = null
        nextAttemptAtEpochMs = null
    }

    private fun refreshQuota() {
        spoolFull =
            try {
                spool.stats().quotaExceeded
            } catch (_: Exception) {
                spoolFull
            }
    }

    private fun cachedPendingCount(): Int =
        try {
            spool.cachedStats().pendingCount
        } catch (_: Exception) {
            0
        }

    private fun pendingCount(): Int =
        try {
            spool.stats().pendingCount
        } catch (_: Exception) {
            0
        }

    private fun failure(detail: String): SpoolUploadResult {
        lastError = detail
        return SpoolUploadResult(attempted = false, pendingCount = pendingCount(), error = detail)
    }

    companion object {
        const val PROTOCOL_VERSION: String = "1"
        const val TELEMETRY_SCHEMA_VERSION: String = "1"
        const val BATCHES_PATH: String = "/api/research/telemetry/batches"
        const val DEFAULT_MAX_EVENTS_PER_BATCH: Int = 100
        const val DEFAULT_POLL_INTERVAL_MS: Long = 5_000L
        const val TERMINAL_MARKER: String = "terminal.json"

        private const val DEFAULT_TERMINAL_REASON = "session terminal"
        private const val BATCH_ID_DOMAIN = "code4me.batch.v1:"

        /**
         * Deterministic v3 UUID over the sorted pending event ids (TI-01/TI-03).
         * A lost-ACK retry of the same pending set therefore reuses the original
         * `batch_id`, so the server returns the original receipt instead of
         * duplicating the batch.
         */
        fun deterministicBatchId(eventIds: List<String>): String {
            val seed = BATCH_ID_DOMAIN + eventIds.sorted().joinToString("\n")
            return UUID.nameUUIDFromBytes(seed.toByteArray(Charsets.UTF_8)).toString()
        }

        private const val THREAD_NAME = "code4me-research-spool-uploader"
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_FORBIDDEN = 403
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
