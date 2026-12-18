package me.code4me.research.spool

import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/** Snapshot of spool state, used for participant-safe status and quota decisions. */
data class SpoolStats(
    val totalCount: Int,
    val pendingCount: Int,
    val ackedCount: Int,
    val oldestPendingAgeMs: Long?,
    val retainedBytes: Long,
    val quotaExceeded: Boolean,
    val indicators: List<String> = emptyList(),
)

/**
 * Append-only, crash-safe local spool of sanitized canonical events (Issue 07).
 *
 * The spool has no JDBC dependency: each event is one line of canonical JSON in
 * `spool.log`, flushed and `fsync`ed on append. Acknowledgements are tracked in
 * a separate `ack.log` cursor, and only acknowledged records are ever removed.
 *
 * Delivery contract:
 * - [append] persists before any transport attempt.
 * - [pending] returns exactly the un-acknowledged records, once each, and never
 *   an already-acknowledged one.
 * - [acknowledge] is only ever called with server-accepted/duplicate ids.
 * - a re-opened [DurableSpool] over the same directory sees the same pending set.
 *
 * Crash safety:
 * - a corrupt line is quarantined to `quarantine-*.bin` while every valid record
 *   (including ones after the bad line) is preserved and the log is rewritten
 *   durably.
 * - quota pressure compacts only acknowledged records and emits the
 *   `spool_quota_exceeded` indicator; un-acknowledged behavioral data is never
 *   silently discarded.
 *
 * The spool is bounded by default ([DEFAULT_MAX_BYTES]); durability comes from
 * that bound plus prompt upload, not from a persistent path (product decision
 * D-4).
 *
 * @property directory local spool directory; created if missing.
 * @property maxBytes retained-byte quota before compaction/diagnostics.
 * @property maxRecords retained-record quota before compaction/diagnostics.
 * @property clock local epoch-millis clock, injectable for deterministic tests.
 */
class DurableSpool(
    val directory: Path,
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxRecords: Int = Int.MAX_VALUE,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val spoolFile: Path = directory.resolve("spool.log")
    private val ackFile: Path = directory.resolve("ack.log")

    /**
     * True when an acknowledgement/discard landed since the last compaction, so
     * compacting on append can actually shrink the log. Over quota with nothing
     * acknowledged, every append would otherwise re-read the whole file.
     */
    @Volatile private var ackedSinceCompaction = true

    private data class FileStamp(val exists: Boolean, val size: Long, val mtimeNanos: Long)

    private data class StatsSnapshot(
        val totalCount: Int,
        val pendingCount: Int,
        val ackedCount: Int,
        val oldestPendingCreatedAt: Long?,
        val retainedBytes: Long,
        val quotaExceeded: Boolean,
    ) {
        fun toSpoolStats(nowEpochMs: Long): SpoolStats =
            SpoolStats(
                totalCount = totalCount,
                pendingCount = pendingCount,
                ackedCount = ackedCount,
                oldestPendingAgeMs = oldestPendingCreatedAt?.let { (nowEpochMs - it).coerceAtLeast(0L) },
                retainedBytes = retainedBytes,
                quotaExceeded = quotaExceeded,
                indicators = if (quotaExceeded) listOf(QUOTA_INDICATOR) else emptyList(),
            )
    }

    private class CachedIndex(
        var spoolStamp: FileStamp,
        var ackStamp: FileStamp,
        var totalCount: Int,
        var ackedRecordCount: Int,
        var minPendingCreatedAt: Long?,
        val pendingById: LinkedHashMap<String, SpoolRecord>,
        val occurrencesById: HashMap<String, Int>,
        val allIds: HashSet<String>,
        val ackedIds: HashSet<String>,
    ) {
        fun recomputeMinPendingCreatedAt(): Long? {
            var oldest: Long? = null
            for (record in pendingById.values) {
                val created = record.createdAtEpochMs
                if (oldest == null || created < oldest) oldest = created
            }
            minPendingCreatedAt = oldest
            return oldest
        }
    }

    private var cachedIndex: CachedIndex? = null

    /**
     * Lock-free snapshot of the most recent spool stats, published after every
     * mutation so UI callers (e.g. the status-bar widget on the EDT) never block
     * on the spool monitor while disk I/O or `fsync` is in flight.
     */
    @Volatile private var latestStatsSnapshot: StatsSnapshot? = null

    init {
        Files.createDirectories(directory)
    }

    private fun stampOf(path: Path): FileStamp =
        try {
            val attrs = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
            FileStamp(true, attrs.size(), attrs.lastModifiedTime().toInstant().let { it.epochSecond * 1_000_000_000L + it.nano })
        } catch (_: Exception) {
            FileStamp(false, 0L, 0L)
        }

    private fun publishSnapshot(index: CachedIndex): StatsSnapshot {
        val retainedBytes = index.spoolStamp.size
        val pendingCount = index.pendingById.size
        val overQuota = retainedBytes > maxBytes || pendingCount > maxRecords
        val snapshot =
            StatsSnapshot(
                totalCount = index.totalCount,
                pendingCount = pendingCount,
                ackedCount = index.ackedRecordCount,
                oldestPendingCreatedAt = index.minPendingCreatedAt,
                retainedBytes = retainedBytes,
                quotaExceeded = overQuota,
            )
        latestStatsSnapshot = snapshot
        return snapshot
    }

    private fun invalidateCache() {
        cachedIndex = null
    }

    private fun currentIndex(): CachedIndex {
        val spoolStamp = stampOf(spoolFile)
        val ackStamp = stampOf(ackFile)
        val cached = cachedIndex
        if (cached != null && cached.spoolStamp == spoolStamp && cached.ackStamp == ackStamp) {
            return cached
        }
        val records = readRecords()
        val acked = HashSet(readAckedIds())
        val pendingById = LinkedHashMap<String, SpoolRecord>(records.size)
        val occurrencesById = HashMap<String, Int>(records.size)
        val allIds = HashSet<String>(records.size + acked.size)
        var ackedRecords = 0
        var minPending: Long? = null
        for (record in records) {
            val id = record.eventId
            allIds.add(id)
            occurrencesById[id] = (occurrencesById[id] ?: 0) + 1
            if (id in acked) {
                ackedRecords++
            } else {
                if (pendingById.putIfAbsent(id, record) == null) {
                    val created = record.createdAtEpochMs
                    if (minPending == null || created < minPending) minPending = created
                }
            }
        }
        allIds.addAll(acked)
        val built =
            CachedIndex(
                spoolStamp = stampOf(spoolFile),
                ackStamp = stampOf(ackFile),
                totalCount = records.size,
                ackedRecordCount = ackedRecords,
                minPendingCreatedAt = minPending,
                pendingById = pendingById,
                occurrencesById = occurrencesById,
                allIds = allIds,
                ackedIds = acked,
            )
        cachedIndex = built
        publishSnapshot(built)
        return built
    }

    private fun recordAppendedInIndex(
        index: CachedIndex,
        records: List<SpoolRecord>,
        expectedSizeAfter: Long,
    ) {
        val afterStamp = stampOf(spoolFile)
        // If another DurableSpool instance wrote concurrently into the same
        // directory, the size won't match beforeSize + bytesWritten: reload
        // from disk so compaction can never lose another writer's records.
        if (afterStamp.size != expectedSizeAfter) {
            invalidateCache()
            currentIndex()
            return
        }
        index.totalCount += records.size
        for (record in records) {
            val id = record.eventId
            index.allIds.add(id)
            index.occurrencesById[id] = (index.occurrencesById[id] ?: 0) + 1
            if (id in index.ackedIds) {
                index.ackedRecordCount++
            } else {
                if (index.pendingById.putIfAbsent(id, record) == null) {
                    val created = record.createdAtEpochMs
                    val currentMin = index.minPendingCreatedAt
                    if (currentMin == null || created < currentMin) {
                        index.minPendingCreatedAt = created
                    }
                }
            }
        }
        index.spoolStamp = afterStamp
        publishSnapshot(index)
    }

    /** Force an `fsync` barrier on `spool.log` (if it exists) before trusting recovered bytes. */
    @Synchronized
    fun syncSpoolFile() {
        invalidateCache()
        if (Files.exists(spoolFile)) {
            forceFile(spoolFile)
        }
    }

    /**
     * Quarantine this spool's directory so its pending records can never be
     * uploaded under a different account (logout/account switch, Issue 03 F13).
     * Best-effort and never throws; the directory is renamed aside atomically
     * where the filesystem allows. [move] renames it; tests stand in Windows,
     * which refuses while a file in it is open.
     */
    @Synchronized
    fun quarantine(move: (Path, Path) -> Unit = SpoolDirectories::moveAside): Path? {
        invalidateCache()
        latestStatsSnapshot = null
        return quarantineDirectory(directory, clock(), move)
    }

    /**
     * Permanently delete this spool's directory with every pending and
     * acknowledged record, so nothing in it can ever be uploaded (privacy
     * erase). Unlike [quarantine] nothing is kept aside, and unlike [discard]
     * it removes the whole spool, not a few rejected ids. Best-effort and never
     * throws; returns `true` once the directory is gone. Symbolic links and
     * Windows junctions are removed, never followed ([SpoolDirectories.deleteTree]).
     */
    @Synchronized
    fun discardAll(): Boolean {
        invalidateCache()
        latestStatsSnapshot = null
        return deleteDirectory(directory)
    }

    /** Append one sanitized event durably. Returns the created record. */
    @Synchronized
    fun append(event: CanonicalEvent): SpoolRecord {
        val index = currentIndex()
        val beforeSize = index.spoolStamp.size
        val record = SpoolRecord.of(event, clock())
        val written =
            try {
                appendLine(spoolFile, record.toCanonicalJson())
            } catch (e: Exception) {
                invalidateCache()
                throw e
            }
        recordAppendedInIndex(index, listOf(record), beforeSize + written)
        enforceQuota()
        return record
    }

    /**
     * Append [events] durably with one write and one `fsync` for all of them (a
     * bulk import), then check the quota once. All or nothing is reported: an
     * exception means the caller must treat every event as not stored (a
     * partial tail is repaired or de-duplicated by event id on the next read).
     */
    @Synchronized
    fun appendAll(events: List<CanonicalEvent>): List<SpoolRecord> {
        if (events.isEmpty()) return emptyList()
        val index = currentIndex()
        val beforeSize = index.spoolStamp.size
        val now = clock()
        val records = events.map { SpoolRecord.of(it, now) }
        val text = StringBuilder(records.size * 256)
        records.forEach { text.append(it.toCanonicalJson()).append('\n') }
        val written =
            try {
                appendText(spoolFile, text.toString())
            } catch (e: Exception) {
                invalidateCache()
                throw e
            }
        recordAppendedInIndex(index, records, beforeSize + written)
        enforceQuota()
        return records
    }

    /**
     * Atomically deduplicate [events] against the spool and append all new
     * events in a single write + `fsync`. Returns `(acceptedIds, duplicateIds)`.
     */
    @Synchronized
    fun appendUniqueBatch(events: List<CanonicalEvent>): Pair<List<String>, List<String>> {
        if (events.isEmpty()) return Pair(emptyList(), emptyList())
        val index = currentIndex()
        val beforeSize = index.spoolStamp.size
        val existing = index.allIds
        val toAppend = ArrayList<CanonicalEvent>(events.size)
        val acceptedIds = ArrayList<String>(events.size)
        val duplicateIds = ArrayList<String>()
        val seenInBatch = HashSet<String>(events.size)
        for (event in events) {
            val id = event.eventId
            if (id in existing || !seenInBatch.add(id)) {
                duplicateIds.add(id)
            } else {
                toAppend.add(event)
                acceptedIds.add(id)
            }
        }
        if (toAppend.isNotEmpty()) {
            val now = clock()
            val records = toAppend.map { SpoolRecord.of(it, now) }
            val text = StringBuilder(records.size * 256)
            records.forEach { text.append(it.toCanonicalJson()).append('\n') }
            val written =
                try {
                    appendText(spoolFile, text.toString())
                } catch (e: Exception) {
                    invalidateCache()
                    throw e
                }
            recordAppendedInIndex(index, records, beforeSize + written)
            enforceQuota()
        }
        return Pair(acceptedIds, duplicateIds)
    }

    /** The first [limit] un-acknowledged records, once each, in append order. */
    @Synchronized
    fun pending(limit: Int = Int.MAX_VALUE): List<SpoolRecord> {
        if (limit <= 0) return emptyList()
        val pending = currentIndex().pendingById.values
        if (pending.isEmpty()) return emptyList()
        val size = minOf(limit, pending.size)
        val result = ArrayList<SpoolRecord>(size)
        for (record in pending) {
            result.add(record)
            if (result.size >= limit) break
        }
        return result
    }

    /**
     * Mark [eventIds] as accepted by the server. Returns the number of newly
     * acknowledged ids. Acknowledgement must only follow a durable server ACK.
     */
    @Synchronized
    fun acknowledge(eventIds: Collection<String>): Int = markProcessed(eventIds)

    /**
     * Which of [eventIds] already exist in the spool (pending, acknowledged, or
     * permanently discarded). Used by the local IPC server to answer `duplicate`
     * without appending the same event twice.
     */
    @Synchronized
    fun existingEventIds(eventIds: Collection<String>): Set<String> {
        val wanted = eventIds.filter { it.isNotBlank() }
        if (wanted.isEmpty()) return emptySet()
        val known = currentIndex().allIds
        val found = LinkedHashSet<String>()
        for (id in wanted) {
            if (id in known) found.add(id)
        }
        return found
    }

    /**
     * Every event id the spool holds (pending, acknowledged, or permanently
     * discarded), read once: a bulk import checks many ids against one read of
     * the log instead of one read per batch.
     */
    @Synchronized
    fun eventIds(): MutableSet<String> = HashSet(currentIndex().allIds)

    /**
     * Remove permanently rejected [eventIds] so they are never retried. Unlike
     * [acknowledge], a rejection is not a durable server acceptance: the caller
     * has already emitted a local diagnostic and decided the event is not worth
     * retrying. Returns the number of newly removed ids.
     */
    @Synchronized
    fun discard(eventIds: Collection<String>): Int = markProcessed(eventIds)

    private fun markProcessed(eventIds: Collection<String>): Int {
        val index = currentIndex()
        val existing = index.ackedIds
        val added = ArrayList<String>()
        val seenInCall = HashSet<String>(eventIds.size)
        for (id in eventIds) {
            if (id.isNotBlank() && id !in existing && seenInCall.add(id)) {
                added.add(id)
            }
        }
        if (added.isNotEmpty()) {
            val beforeAckSize = index.ackStamp.size
            val builder = StringBuilder(added.size * 40)
            added.forEach { builder.append(it).append('\n') }
            val written =
                try {
                    appendText(ackFile, builder.toString())
                } catch (e: Exception) {
                    invalidateCache()
                    throw e
                }
            ackedSinceCompaction = true
            val afterAckStamp = stampOf(ackFile)
            if (afterAckStamp.size != beforeAckSize + written) {
                invalidateCache()
                currentIndex()
            } else {
                var removedOldest = false
                val currentMin = index.minPendingCreatedAt
                for (id in added) {
                    index.ackedIds.add(id)
                    index.allIds.add(id)
                    val removed = index.pendingById.remove(id)
                    if (removed != null && currentMin != null && removed.createdAtEpochMs == currentMin) {
                        removedOldest = true
                    }
                    index.ackedRecordCount += index.occurrencesById[id] ?: 0
                }
                if (removedOldest) {
                    index.recomputeMinPendingCreatedAt()
                }
                index.ackStamp = afterAckStamp
                publishSnapshot(index)
            }
        }
        return added.size
    }

    /**
     * Lock-free snapshot of the last observed spool stats. Safe to call on the
     * IntelliJ EDT: never blocks on the spool monitor or performs disk I/O once
     * the index has been warmed.
     */
    fun cachedStats(): SpoolStats {
        val snapshot = latestStatsSnapshot
        if (snapshot != null) {
            return snapshot.toSpoolStats(clock())
        }
        return stats()
    }

    /**
     * True when acknowledged records or retained bytes justify compacting the
     * append-only log, avoiding a full rewrite + `fsync` after every small upload.
     */
    fun shouldCompact(
        ackedThreshold: Int = DEFAULT_COMPACT_ACKED_THRESHOLD,
        bytesThreshold: Long = DEFAULT_COMPACT_BYTES_THRESHOLD,
    ): Boolean {
        val snapshot = latestStatsSnapshot ?: return ackedSinceCompaction
        if (!ackedSinceCompaction) return false
        return snapshot.quotaExceeded ||
            snapshot.ackedCount >= ackedThreshold ||
            (snapshot.ackedCount > 0 && snapshot.retainedBytes >= bytesThreshold)
    }

    /** Current spool statistics, including pending count/age and quota state. */
    @Synchronized
    fun stats(): SpoolStats = publishSnapshot(currentIndex()).toSpoolStats(clock())

    /** Remove acknowledged records (and only those), then report quota state. */
    @Synchronized
    fun compact(): SpoolStats {
        compactAcknowledged()
        enforceQuota(compactFirst = false)
        return stats()
    }

    private fun enforceQuota(compactFirst: Boolean = true) {
        if (compactFirst && ackedSinceCompaction && isOverQuota()) compactAcknowledged()
        // The indicator is a diagnostic artifact; it is never a reason to drop
        // un-acknowledged behavioral data.
        if (isOverQuota()) writeIndicator() else clearIndicator()
    }

    private fun indicatorFile(): Path = directory.resolve(QUOTA_INDICATOR)

    private fun writeIndicator() {
        val file = indicatorFile()
        if (Files.exists(file)) return
        val state = stats()
        val payload =
            canonicalJson(
                linkedMapOf(
                    "indicator" to QUOTA_INDICATOR,
                    "pending_count" to state.pendingCount,
                    "retained_bytes" to state.retainedBytes,
                ),
            )
        writeTextDurably(file, payload)
    }

    private fun clearIndicator() {
        Files.deleteIfExists(indicatorFile())
    }

    private fun isOverQuota(): Boolean {
        val index = currentIndex()
        if (index.spoolStamp.size > maxBytes) return true
        return if (maxRecords == Int.MAX_VALUE) false else index.pendingById.size > maxRecords
    }

    private fun compactAcknowledged() {
        ackedSinceCompaction = false
        val index = currentIndex()
        if (index.totalCount == 0) {
            if (index.ackedIds.isNotEmpty() || index.ackStamp.size > 0L) {
                truncateFile(ackFile)
                index.ackedIds.clear()
                index.allIds.clear()
                index.ackStamp = stampOf(ackFile)
                publishSnapshot(index)
            }
            return
        }
        val keep = index.pendingById.values.toList()
        if (keep.size == index.totalCount) {
            // Nothing to remove: no acknowledged record is still in the log. Any
            // ack cursor entries refer to already-discarded events and are stale.
            if (index.ackedIds.isNotEmpty()) {
                truncateFile(ackFile)
                index.ackedIds.clear()
                index.allIds.clear()
                for (record in keep) index.allIds.add(record.eventId)
                index.ackStamp = stampOf(ackFile)
                publishSnapshot(index)
            }
            return
        }
        val retained = keep.joinToString(separator = "") { it.toCanonicalJson() + "\n" }
        val temporary = directory.resolve("spool.log.tmp")
        writeTextDurably(temporary, retained)
        moveAtomically(temporary, spoolFile)
        // Every acknowledged record has just been removed, so the cursor can be
        // reset without re-delivering anything.
        truncateFile(ackFile)
        val newPending = LinkedHashMap<String, SpoolRecord>(keep.size)
        val newOccurrences = HashMap<String, Int>(keep.size)
        val newAllIds = HashSet<String>(keep.size)
        var newMinPending: Long? = null
        for (record in keep) {
            newPending[record.eventId] = record
            newOccurrences[record.eventId] = 1
            newAllIds.add(record.eventId)
            if (newMinPending == null || record.createdAtEpochMs < newMinPending) {
                newMinPending = record.createdAtEpochMs
            }
        }
        val rebuilt =
            CachedIndex(
                spoolStamp = stampOf(spoolFile),
                ackStamp = stampOf(ackFile),
                totalCount = keep.size,
                ackedRecordCount = 0,
                minPendingCreatedAt = newMinPending,
                pendingById = newPending,
                occurrencesById = newOccurrences,
                allIds = newAllIds,
                ackedIds = HashSet(),
            )
        cachedIndex = rebuilt
        publishSnapshot(rebuilt)
    }

    private fun readAckedIds(): Set<String> {
        if (!Files.exists(ackFile)) return emptySet()
        return Files.readAllLines(ackFile, StandardCharsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    /**
     * Read every valid record. Unparseable/blank lines are quarantined to
     * `quarantine-*.bin`, but parsing continues so valid records after a corrupt
     * line are still delivered. When anything was quarantined the log is
     * rewritten durably with only the valid lines (temp + atomic move) so the
     * corruption is not re-encountered.
     */
    private fun readRecords(): List<SpoolRecord> {
        if (!Files.exists(spoolFile)) return emptyList()
        val bytes = Files.readAllBytes(spoolFile)
        val records = ArrayList<SpoolRecord>()
        var valid: StringBuilder? = null
        val corrupt = ByteArrayOutputStream()
        var lineStart = 0
        var index = 0
        while (index < bytes.size) {
            if (bytes[index].toInt() == NEWLINE) {
                val line = String(bytes, lineStart, index - lineStart, StandardCharsets.UTF_8)
                val record = parseRecordOrNull(line)
                if (record == null) {
                    if (valid == null) {
                        // Lazily reconstruct prior valid lines only when corruption occurs.
                        valid = StringBuilder(bytes.size)
                        for (prior in records) valid.append(prior.toCanonicalJson()).append('\n')
                    }
                    corrupt.write(bytes, lineStart, index - lineStart)
                    corrupt.write(NEWLINE)
                } else {
                    records.add(record)
                    valid?.append(line)?.append('\n')
                }
                lineStart = index + 1
            }
            index++
        }
        var repairedTail = false
        if (lineStart < bytes.size) {
            // Final line was never terminated: a crash mid-append.
            val line = String(bytes, lineStart, bytes.size - lineStart, StandardCharsets.UTF_8)
            val record = parseRecordOrNull(line)
            if (record == null) {
                if (valid == null) {
                    valid = StringBuilder(bytes.size)
                    for (prior in records) valid.append(prior.toCanonicalJson()).append('\n')
                }
                corrupt.write(bytes, lineStart, bytes.size - lineStart)
            } else {
                if (valid == null) {
                    valid = StringBuilder(bytes.size + 1)
                    for (prior in records) valid.append(prior.toCanonicalJson()).append('\n')
                }
                records.add(record)
                valid.append(line).append('\n')
                // Rewrite once with the terminator, or the next append glues
                // its line onto this one and both become unparseable.
                repairedTail = true
            }
        }
        if (corrupt.size() > 0) quarantineBytes(corrupt.toByteArray())
        if (corrupt.size() > 0 || repairedTail) {
            rewriteSpool(valid?.toString().orEmpty())
            invalidateCache()
        }
        return records
    }

    private fun parseRecordOrNull(line: String): SpoolRecord? {
        if (line.isBlank()) return null
        return try {
            val parsed = parseCanonicalJson(line)
            if (parsed !is Map<*, *>) return null
            @Suppress("UNCHECKED_CAST")
            SpoolRecord.fromCanonicalMap(parsed as Map<String, Any?>)
        } catch (_: Exception) {
            null
        }
    }

    private fun quarantineBytes(bad: ByteArray) {
        if (bad.isEmpty()) return
        val quarantine = uniqueQuarantinePath()
        Files.write(quarantine, bad, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        forceFile(quarantine)
    }

    private fun rewriteSpool(text: String) {
        val temporary = directory.resolve("spool.log.tmp")
        writeTextDurably(temporary, text)
        moveAtomically(temporary, spoolFile)
    }

    private fun uniqueQuarantinePath(): Path {
        val base = directory.resolve("quarantine-${clock()}")
        var candidate = base.resolveSibling("${base.fileName}.bin")
        var counter = 1
        while (Files.exists(candidate)) {
            candidate = base.resolveSibling("${base.fileName}-$counter.bin")
            counter++
        }
        return candidate
    }

    private fun appendLine(
        file: Path,
        line: String,
    ): Int {
        val bytes = line.toByteArray(StandardCharsets.UTF_8)
        FileOutputStream(file.toFile(), true).use { output ->
            output.write(bytes)
            output.write(NEWLINE)
            output.flush()
            output.fd.sync()
        }
        return bytes.size + 1
    }

    private fun appendText(
        file: Path,
        text: String,
    ): Int {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        FileOutputStream(file.toFile(), true).use { output ->
            output.write(bytes)
            output.flush()
            output.fd.sync()
        }
        return bytes.size
    }

    private fun writeTextDurably(
        file: Path,
        text: String,
    ) {
        FileOutputStream(file.toFile(), false).use { output ->
            output.write(text.toByteArray(StandardCharsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
    }

    private fun forceFile(file: Path) {
        FileOutputStream(file.toFile(), true).use { output ->
            output.flush()
            output.fd.sync()
        }
    }

    private fun truncateFile(
        file: Path,
        size: Long = 0L,
    ) {
        if (!Files.exists(file)) {
            Files.createFile(file)
        }
        FileChannel.open(file, StandardOpenOption.WRITE).use { channel ->
            channel.truncate(size)
            channel.force(true)
        }
    }

    private fun moveAtomically(
        source: Path,
        target: Path,
    ) {
        try {
            Files.move(
                source,
                target,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val QUOTA_INDICATOR = "spool_quota_exceeded"
        const val DEFAULT_MAX_BYTES: Long = 128L * 1024 * 1024
        const val DEFAULT_COMPACT_ACKED_THRESHOLD: Int = 500
        const val DEFAULT_COMPACT_BYTES_THRESHOLD: Long = 4L * 1024 * 1024
        private const val NEWLINE: Int = '\n'.code

        /**
         * [quarantine] by path, for a spool this process never opened (a context
         * that was not activated since a restart, a sign-in or an account
         * switch): the directory is moved aside without being created first.
         * `null` when nothing was there or it could not be moved. Never throws.
         */
        fun quarantineDirectory(
            directory: Path,
            stamp: Long = System.currentTimeMillis(),
            move: (Path, Path) -> Unit = SpoolDirectories::moveAside,
        ): Path? = SpoolDirectories.quarantine(directory, stamp, move)

        /**
         * [discardAll] by path: delete [directory] and everything in it, never
         * following a link or junction. `true` once it is gone. Never throws.
         */
        fun deleteDirectory(directory: Path): Boolean = SpoolDirectories.deleteTree(directory)
    }
}
