package me.code4me.research.spool

import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import java.io.FileOutputStream
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom
import java.util.UUID

/** Content-free outcome of one [SpillDrainer.drain] pass. */
data class SpillDrainResult(
    /** Spill files claimed and read in this pass. */
    val files: Int = 0,
    /** Files that could not be claimed (a proxy still holds them open); retried on the next pass. */
    val skippedFiles: Int = 0,
    /** Events appended to the durable spool. */
    val imported: Int = 0,
    /** Events the spool already held (delivered before the IPC endpoint went away, or spilled twice). */
    val duplicates: Int = 0,
    /** Events refused: another telemetry policy, no session to attribute them to, or not a valid event. */
    val discarded: Int = 0,
    /** Lines that were not a spill record (unparseable, too long, unknown version). */
    val malformedLines: Int = 0,
    /** An unterminated last line (a write cut short, or one still being written), or bytes past the file cap. */
    val truncatedLines: Int = 0,
    /**
     * Claimed files kept for the next pass after their complete lines were
     * imported: they grew while being read (a proxy wrote through a descriptor
     * it opened before the claim), or they end in an unterminated line a
     * writer may still finish. The next pass reads only what follows.
     */
    val leftoverFiles: Int = 0,
    /**
     * Files given up on: a leftover past its pass or age limit (deleted; an
     * unfinished last line in it is lost), or an imported file that could not
     * be deleted within the same limits (left on disk, never imported again).
     */
    val abandonedFiles: Int = 0,
) {
    val isEmpty: Boolean
        get() = this == SpillDrainResult()
}

/** What [SpillDrainer.revokeImportability] achieved. */
enum class SpillRevocation {
    /** No import record is left: nothing of the spool directory is importable, now or after a restart. */
    REMOVED,

    /** The record could not be deleted; it was overwritten to name no inbox. */
    OVERWRITTEN,

    /**
     * The record could be neither deleted nor overwritten: the spool directory
     * is refused in memory for the rest of this IDE run, and after a restart by
     * the tombstone ([SpillDrainer.TOMBSTONE_FILE]) when that could be created.
     */
    DENIED_IN_MEMORY,
}

/**
 * The file operations of the spill import that Windows refuses while another
 * process holds a file open (a proxy appending a spill file, a virus scanner):
 * such a file can be neither deleted nor renamed, and neither can a directory
 * holding it. Tests stand in that refusal.
 */
class SpillInboxFiles(
    /** Renames a spool directory aside in one step (the quarantine of a sign-out). */
    val move: (Path, Path) -> Unit = SpoolDirectories::moveAside,
    /** Deletes one entry: a file, a link, an empty directory. */
    val delete: (Path) -> Unit = { path -> Files.deleteIfExists(path) },
    /** Replaces a file's content atomically and durably (the import record). */
    val write: (Path, String) -> Unit = SpoolDirectories::writeDurably,
    /** Creates an empty file that must not exist yet (the revocation tombstone); throws when it exists or cannot be created. */
    val createNew: (Path) -> Unit = { path -> Files.createFile(path) },
) {
    companion object {
        /** The real file system operations. */
        val SYSTEM: SpillInboxFiles = SpillInboxFiles()
    }
}

/**
 * Imports what the research proxy spilled (`--spill-dir`) into the [DurableSpool].
 *
 * When the IDE dies mid-chat, the proxy cannot reach this plugin's loopback
 * spool endpoint; instead of dropping what it holds, it appends the
 * privacy-filtered canonical events to `<spool dir>/inbox-<16 hex>/<hex>.jsonl`,
 * one JSON object per line and per batch:
 * `{spill_version, schema_version, emitter_id, agent_run_id, policy_digest,
 * proxy_digest, events:[...]}` (the proxy's `spill` module). The proxy learns
 * the inbox once, at launch, and never creates it.
 *
 * What may be imported is an allow-list of one inbox. The import record
 * ([RECORD_FILE] in the spool directory, `{"inbox":"inbox-<16 hex>",
 * "record_version":"1"}`, replaced atomically and `fsync`ed with its
 * directory) names at most one inbox, and nothing else is ever imported: a
 * missing, unreadable or malformed record, one that names no inbox, a name
 * that is not an inbox name, or an inbox that is not a plain directory imports
 * nothing. Every other entry of the spool directory whose name starts with
 * [INBOX_DIRECTORY] is garbage: each pass deletes it (never through a link) and
 * never reads it.
 *
 * - [ensureInbox] (only an activation that may collect, after it imported the
 *   recorded inbox) creates a fresh `inbox-<16 hex>` and records it; the
 *   previous inbox is garbage from then on.
 * - [revokeImportability] (collection ended) first creates a tombstone
 *   ([TOMBSTONE_FILE], a new empty file beside the record, which a process
 *   holding the record open cannot prevent), then deletes the record, retried
 *   briefly; when it cannot, it overwrites it to name no inbox; when that fails
 *   too, it refuses the spool directory in memory. While the tombstone exists
 *   nothing is importable, also after a restart; [ensureInbox] removes it only
 *   once the record names the fresh inbox it created. Proxies started before
 *   only know an inbox that is no longer recorded, so nothing they spill is
 *   ever imported, also when Windows keeps that inbox because a spill file in
 *   it is open.
 *
 * The record and the tombstone live inside the spool directory, so an erase
 * ([DurableSpool.discardAll]) deletes them and an account switch
 * ([DurableSpool.quarantine]) moves them aside with the spool. A pass:
 *
 * - claims each `*.jsonl` by renaming it (`<name>.<uuid>.draining`); a file
 *   a running proxy holds open cannot be renamed on Windows, so it is skipped
 *   and claimed on a later pass; a claimed file a crashed pass left behind is
 *   read again (the import de-duplicates);
 * - reads at most [maxFileBytes] of it, line by line; a malformed or over-long
 *   line is counted;
 * - accepts only lines whose `policy_digest` equals the study's frozen telemetry
 *   policy ([expectedPolicyDigest]) and attributes their events like the IPC
 *   server would have: a line of the [drain] `current` run binds to the live
 *   session, any other line to the `previous` session (the session record the
 *   activation read before it replaced it). With no session to attribute to,
 *   the events are discarded, never attributed to a new session;
 * - appends the events the spool does not already hold (event-id
 *   de-duplication against one read of the spool per pass) with one `fsync`
 *   per file;
 * - deletes the file only when nothing can still arrive in it: on macOS and
 *   Linux the rename succeeds while a proxy still holds a descriptor it opened
 *   before, so a file that grew while it was read, or that ends in an
 *   unterminated line, is kept as a leftover and read again from where this
 *   pass stopped, for at most [maxLeftoverPasses] passes or [maxLeftoverAgeMs].
 *
 * A small ledger in the inbox ([LEDGER_FILE]) records, per claimed file still
 * on disk, how far it was imported, so a file is imported at most once even
 * after the uploader compacted what it delivered, and an imported file that
 * cannot be deleted (a Windows virus scanner holding it) is never imported
 * again; its deletion is retried within the same limits. The ledger is bounded
 * ([MAX_LEDGER_ENTRIES]), forgets files that are gone, is removed when empty,
 * and goes with the inbox.
 *
 * Concurrency: one lock in this IDE serializes recording, revoking and garbage
 * removal, and holds, per file, the check that the pass's inbox is still the
 * recorded one together with the append: once [revokeImportability] returns,
 * no drainer of any manager appends from the revoked inbox. [close] fences one
 * drainer; [drain] checks that fence and its `isCurrent` guard before each
 * append. Work is bounded ([maxFilesPerPass], [maxFileBytes], [maxLineBytes])
 * and a pass never throws. A file is deleted only once all its events are
 * stored, so a failing append leaves it for the next pass.
 */
class SpillDrainer(
    private val spool: DurableSpool,
    private val expectedPolicyDigest: String?,
    private val maxFileBytes: Long = MAX_FILE_BYTES,
    private val maxLineBytes: Int = MAX_LINE_BYTES,
    private val maxFilesPerPass: Int = MAX_FILES_PER_PASS,
    private val diagnostics: (String) -> Unit = {},
    /** Claims a spill file (an atomic rename); tests inject a failure to simulate a file held open. */
    private val claim: (Path, Path) -> Unit = { source, target -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE) },
    /** Local epoch-millis clock for the leftover age limit. */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Passes a leftover may be kept before it is given up on. */
    private val maxLeftoverPasses: Int = MAX_LEFTOVER_PASSES,
    /** Age (since first kept) after which a leftover is given up on. */
    private val maxLeftoverAgeMs: Long = MAX_LEFTOVER_AGE_MS,
    /** Deletes a claimed file; tests inject a failure to simulate a file another process holds (Windows). */
    private val delete: (Path) -> Unit = { file -> Files.deleteIfExists(file) },
    /** Runs after a file was read and before its events are appended; tests race a teardown or a late write here. */
    private val beforeAppend: (Path) -> Unit = {},
    /** File operations of garbage removal; tests simulate a file Windows keeps open. */
    private val files: SpillInboxFiles = SpillInboxFiles.SYSTEM,
) {
    /** The spool directory whose recorded inbox this drainer imports. */
    val spoolDirectory: Path
        get() = spool.directory

    init {
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
        require(maxLineBytes > 0) { "maxLineBytes must be positive" }
        require(maxFilesPerPass > 0) { "maxFilesPerPass must be positive" }
        require(maxLeftoverPasses > 0) { "maxLeftoverPasses must be positive" }
        require(maxLeftoverAgeMs > 0) { "maxLeftoverAgeMs must be positive" }
    }

    /** Serializes passes; [close] never takes it, so a teardown never waits for a whole pass. */
    private val passLock = Any()

    /** Held only around one file's append and by [close]. */
    private val appendLock = Any()

    @Volatile private var closed = false

    /** True once [close] ran: nothing is appended any more. */
    val isClosed: Boolean
        get() = closed

    /**
     * Fence every later append: waits for an append in progress, and no pass
     * appends anything afterwards. Idempotent; never throws.
     */
    fun close() {
        synchronized(appendLock) { closed = true }
    }

    private class Tally {
        var files = 0
        var skippedFiles = 0
        var imported = 0
        var duplicates = 0
        var discarded = 0
        var malformedLines = 0
        var truncatedLines = 0
        var leftoverFiles = 0
        var abandonedFiles = 0

        fun result() =
            SpillDrainResult(
                files,
                skippedFiles,
                imported,
                duplicates,
                discarded,
                malformedLines,
                truncatedLines,
                leftoverFiles,
                abandonedFiles,
            )
    }

    /** State of one pass: the inbox it reads, the ledger and the spool's ids, read at most once. */
    private inner class Pass(
        val inbox: Path,
        val previous: SpoolEventContext?,
        val current: SpoolEventContext?,
        val isCurrent: () -> Boolean,
        val ledger: Ledger,
        val tally: Tally,
    ) {
        private var known: MutableSet<String>? = null

        fun knownIds(): MutableSet<String> = known ?: spool.eventIds().also { known = it }
    }

    /**
     * One bounded pass over the recorded inbox. [previous] is the session the
     * previous activation left (`null`: none that may receive events);
     * [current] is the live session bound to this activation's run, for lines
     * that run spilled (`null` at activation, before any proxy of this run
     * exists). [isCurrent] is checked with the [close] fence before every
     * append, and the record must still name the pass's inbox at the append
     * itself; once any says stop, the pass appends nothing more. Every inbox
     * the record does not name is deleted, never read. Never throws.
     */
    fun drain(
        previous: SpoolEventContext?,
        current: SpoolEventContext? = null,
        isCurrent: () -> Boolean = { true },
    ): SpillDrainResult {
        synchronized(passLock) {
            val tally = Tally()
            if (closed) return tally.result()
            try {
                val inbox =
                    synchronized(lock) {
                        importableInboxOf(spool.directory).also { recorded -> removeGarbage(spool.directory, recorded, files) }
                    }
                if (inbox != null) {
                    val entries =
                        Files.list(inbox).use { stream ->
                            stream
                                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                                .sorted()
                                .toList()
                        }
                    val ledger = Ledger.load(inbox.resolve(LEDGER_FILE))
                    ledger.retainOnly(entries.map { it.fileName.toString() }.toSet())
                    val pass = Pass(inbox, previous, current, isCurrent, ledger, tally)
                    try {
                        // Leftovers of a pass that stopped mid-file (or kept them) first, then new files.
                        val leftovers =
                            entries.filter { file ->
                                val name = file.fileName.toString()
                                name.endsWith(CLAIMED_SUFFIX) && ledger.entries[name]?.abandoned != true
                            }
                        val fresh = entries.filter { it.fileName.toString().endsWith(SPILL_FILE_SUFFIX) }
                        var budget = maxFilesPerPass
                        var going = true
                        for (file in leftovers) {
                            if (!going || budget-- <= 0) break
                            going = importClaimed(file, pass)
                        }
                        for (file in fresh) {
                            if (!going || budget-- <= 0) break
                            if (closed || !isCurrent() || !isRecorded(spool.directory, inbox)) break
                            val claimed = file.resolveSibling("${file.fileName}.${UUID.randomUUID()}$CLAIMED_SUFFIX")
                            try {
                                claim(file, claimed)
                            } catch (_: Exception) {
                                // Held open by a proxy that is still writing (Windows), or
                                // gone: the next pass tries again.
                                tally.skippedFiles++
                                continue
                            }
                            going = importClaimed(claimed, pass)
                        }
                    } finally {
                        if (!closed) ledger.save()
                    }
                }
            } catch (exception: Exception) {
                diagnostics("research spill import stopped early: ${exception.javaClass.simpleName}")
            }
            val result = tally.result()
            if (!result.isEmpty) {
                diagnostics(
                    "research spill import: files=${result.files} imported=${result.imported} " +
                        "duplicates=${result.duplicates} discarded=${result.discarded} " +
                        "malformed_lines=${result.malformedLines} truncated_lines=${result.truncatedLines} " +
                        "skipped_files=${result.skippedFiles} leftover_files=${result.leftoverFiles} " +
                        "abandoned_files=${result.abandonedFiles}",
                )
            }
            return result
        }
    }

    /**
     * Import one claimed file. `false` stops the pass: the drainer was closed,
     * the caller is no longer current, or the inbox is no longer the recorded one.
     */
    private fun importClaimed(
        file: Path,
        pass: Pass,
    ): Boolean {
        if (closed || !pass.isCurrent() || !isRecorded(spool.directory, pass.inbox)) return false
        val tally = pass.tally
        val ledger = pass.ledger
        val name = file.fileName.toString()
        val entry = ledger.entries[name]
        tally.files++
        val size = sizeOf(file)
        if (size == null) {
            ledger.remove(name)
            return true
        }
        if (entry != null && entry.done) {
            // Imported before but not deleted: never imported again, only the deletion is retried.
            finish(file, entry, size, pass)
            return true
        }
        val start = entry?.offset?.takeIf { it in 0..size } ?: 0L
        val events = ArrayList<CanonicalEvent>()
        val read: Long
        val processed: Long
        val cut: Boolean
        var unterminated = false
        try {
            val (bytes, beyondCap) = readBounded(file, start)
            cut = beyondCap
            read = bytes.size.toLong()
            var lineStart = 0
            for (index in bytes.indices) {
                if (bytes[index] != NEWLINE) continue
                var end = index
                if (end > lineStart && bytes[end - 1] == CARRIAGE_RETURN) end--
                readLine(bytes, lineStart, end, pass.previous, pass.current, tally, events)
                lineStart = index + 1
            }
            processed = lineStart.toLong()
            if (cut) {
                tally.truncatedLines++
            } else if (lineStart < bytes.size) {
                // An unterminated last line: cut short by a crash or kill, or still being written.
                tally.truncatedLines++
                unterminated = true
            }
        } catch (exception: Exception) {
            diagnostics("research spill file could not be read: ${exception.javaClass.simpleName}")
            return true
        }
        if (events.isNotEmpty()) {
            val known =
                try {
                    pass.knownIds()
                } catch (exception: Exception) {
                    diagnostics("research spill import could not read the spool: ${exception.javaClass.simpleName}")
                    return true
                }
            val toAppend = ArrayList<CanonicalEvent>()
            val inFile = HashSet<String>()
            for (event in events) {
                if (event.eventId in known || !inFile.add(event.eventId)) {
                    tally.duplicates++
                } else {
                    toAppend.add(event)
                }
            }
            runCatching { beforeAppend(file) }
            synchronized(appendLock) {
                // After close() (a teardown) or once the activation is no longer
                // current, nothing is appended.
                if (closed || !pass.isCurrent()) return false
                // One lock with revokeImportability: the record still names this
                // inbox at the append itself, so nothing is appended once a
                // revocation returned, whichever manager's drainer this is.
                synchronized(lock) {
                    if (!isRecorded(spool.directory, pass.inbox)) return false
                    try {
                        spool.appendAll(toAppend)
                    } catch (exception: Exception) {
                        // Keep the claimed file: the next pass imports what is missing.
                        diagnostics("research spill import could not append: ${exception.javaClass.simpleName}")
                        return true
                    }
                }
            }
            toAppend.forEach { known.add(it.eventId) }
            tally.imported += toAppend.size
        } else {
            runCatching { beforeAppend(file) }
        }
        if (closed) return false
        val readEnd = start + read
        val now = clock()
        val sizeNow = sizeOf(file)
        when {
            sizeNow == null -> ledger.remove(name)
            // Bytes past the cap are never read; the file is done.
            cut -> finish(file, entry, sizeNow, pass)
            sizeNow > readEnd || unterminated -> {
                // A write landed after the read (a descriptor opened before the
                // claim), or the last line may still be finished: keep the file
                // and read only what follows the complete lines next time.
                val attempts = (entry?.attempts ?: 0) + 1
                val firstSeen = entry?.firstSeenMs ?: now
                if (attempts > maxLeftoverPasses || now - firstSeen >= maxLeftoverAgeMs) {
                    tally.abandonedFiles++
                    diagnostics("research spill file given up after $attempts passes; its unfinished tail is dropped")
                    finish(file, entry, sizeNow, pass, alreadyAbandoned = true)
                } else {
                    ledger.put(name, LedgerEntry(offset = start + processed, firstSeenMs = firstSeen, attempts = attempts))
                    tally.leftoverFiles++
                }
            }
            else -> finish(file, entry, sizeNow, pass)
        }
        if (!closed) ledger.save()
        return true
    }

    /** Delete a file whose import is complete; one that cannot be deleted is recorded so it is never imported again. */
    private fun finish(
        file: Path,
        entry: LedgerEntry?,
        size: Long,
        pass: Pass,
        alreadyAbandoned: Boolean = false,
    ) {
        val name = file.fileName.toString()
        try {
            delete(file)
            pass.ledger.remove(name)
        } catch (_: Exception) {
            val now = clock()
            val attempts = (entry?.attempts ?: 0) + 1
            val firstSeen = entry?.firstSeenMs ?: now
            val giveUp = attempts > maxLeftoverPasses || now - firstSeen >= maxLeftoverAgeMs
            if (giveUp && !alreadyAbandoned) {
                pass.tally.abandonedFiles++
                diagnostics("research spill file could not be deleted; it is left in place and never imported again")
            }
            pass.ledger.put(
                name,
                LedgerEntry(offset = size, firstSeenMs = firstSeen, attempts = attempts, done = true, abandoned = giveUp),
            )
        }
    }

    private fun readLine(
        bytes: ByteArray,
        start: Int,
        end: Int,
        previous: SpoolEventContext?,
        current: SpoolEventContext?,
        tally: Tally,
        into: MutableList<CanonicalEvent>,
    ) {
        val length = end - start
        if (length == 0) return
        if (length > maxLineBytes) {
            tally.malformedLines++
            return
        }
        val record =
            runCatching { parseCanonicalJson(String(bytes, start, length, StandardCharsets.UTF_8)) }.getOrNull() as? Map<*, *>
        val rawEvents = record?.get("events") as? List<*>
        if (record == null || rawEvents == null ||
            record["spill_version"] != SPILL_VERSION || record["schema_version"] != SCHEMA_VERSION
        ) {
            tally.malformedLines++
            return
        }
        val expected = normalizeDigest(expectedPolicyDigest)
        if (expected.isEmpty() || normalizeDigest(record["policy_digest"] as? String) != expected) {
            // Collected under another telemetry policy (or none): never imported.
            tally.discarded += rawEvents.size
            return
        }
        val runId = (record["agent_run_id"] as? String)?.takeIf { it.isNotBlank() }
        val context =
            if (current != null && runId != null && runId == current.agentRunId) current else previous
        if (context == null) {
            tally.discarded += rawEvents.size
            return
        }
        for (raw in rawEvents) {
            val event = parseEvent(raw)?.let { parsed -> runCatching { context.bind(parsed) }.getOrNull() }
            if (event == null) tally.discarded++ else into.add(event)
        }
    }

    private fun parseEvent(raw: Any?): CanonicalEvent? {
        val map = raw as? Map<*, *> ?: return null
        val keyed = LinkedHashMap<String, Any?>()
        for ((key, value) in map) keyed[key as? String ?: return null] = value
        return runCatching { CanonicalEvent.fromCanonicalMap(keyed) }.getOrNull()
    }

    private fun sizeOf(file: Path): Long? =
        SpoolDirectories.attributesOf(file)?.takeIf { it.isRegularFile }?.size()

    /**
     * The bytes of [file] from [start] up to [maxFileBytes] in all; `true` when
     * bytes past the cap were left unread.
     */
    private fun readBounded(
        file: Path,
        start: Long,
    ): Pair<ByteArray, Boolean> =
        Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
            channel.position(start)
            val input = Channels.newInputStream(channel)
            val limit = (maxFileBytes.coerceAtMost(Int.MAX_VALUE.toLong() - 8) - start).coerceAtLeast(0L).toInt()
            val bytes = input.readNBytes(limit)
            val cut = input.read() >= 0
            bytes to cut
        }

    /** One claimed file the ledger remembers. */
    private data class LedgerEntry(
        /** Bytes imported (complete lines); the next read starts here. */
        val offset: Long,
        val firstSeenMs: Long,
        val attempts: Int,
        /** Imported completely; only its deletion is pending. */
        val done: Boolean = false,
        /** Given up on: never read nor deleted again by a pass. */
        val abandoned: Boolean = false,
    )

    /** The persistent, bounded import record of one inbox (see the class documentation). */
    private class Ledger(
        private val file: Path,
    ) {
        val entries = LinkedHashMap<String, LedgerEntry>()
        private var dirty = false

        fun put(
            name: String,
            entry: LedgerEntry,
        ) {
            if (entries[name] == entry) return
            entries.remove(name)
            entries[name] = entry
            dirty = true
            while (entries.size > MAX_LEDGER_ENTRIES) {
                val oldest = entries.entries.minByOrNull { it.value.firstSeenMs }?.key ?: break
                entries.remove(oldest)
            }
        }

        fun remove(name: String) {
            if (entries.remove(name) != null) dirty = true
        }

        /** Forget files that are gone. */
        fun retainOnly(names: Set<String>) {
            if (entries.keys.retainAll(names)) dirty = true
        }

        /** Persist (temp file, `fsync`, atomic rename) when changed; an empty ledger is removed. Never throws. */
        fun save() {
            if (!dirty) return
            try {
                if (entries.isEmpty()) {
                    Files.deleteIfExists(file)
                } else {
                    val document =
                        linkedMapOf<String, Any?>(
                            "ledger_version" to LEDGER_VERSION,
                            "files" to
                                entries.mapValues { (_, entry) ->
                                    linkedMapOf<String, Any?>(
                                        "offset" to entry.offset,
                                        "first_seen_ms" to entry.firstSeenMs,
                                        "attempts" to entry.attempts.toLong(),
                                        "done" to entry.done,
                                        "abandoned" to entry.abandoned,
                                    )
                                },
                        )
                    val temporary = file.resolveSibling("${file.fileName}.tmp")
                    FileOutputStream(temporary.toFile(), false).use { output ->
                        output.write(canonicalJson(document).toByteArray(StandardCharsets.UTF_8))
                        output.flush()
                        output.fd.sync()
                    }
                    try {
                        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    } catch (_: Exception) {
                        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
                dirty = false
            } catch (_: Exception) {
                // The inbox went away (revoked and deleted) or cannot be written: the
                // next pass re-reads from the last saved offsets and de-duplicates.
            }
        }

        companion object {
            /** The ledger at [file]; an unreadable one is treated as empty (the import still de-duplicates). */
            fun load(file: Path): Ledger {
                val ledger = Ledger(file)
                try {
                    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return ledger
                    if (Files.size(file) > MAX_LEDGER_BYTES) return ledger.also { it.dirty = true }
                    val document = parseCanonicalJson(Files.readString(file, StandardCharsets.UTF_8)) as? Map<*, *>
                    val files = document?.get("files") as? Map<*, *>
                    if (document?.get("ledger_version") != LEDGER_VERSION || files == null) return ledger.also { it.dirty = true }
                    for ((key, value) in files) {
                        val name = key as? String ?: continue
                        val fields = value as? Map<*, *> ?: continue
                        val offset = (fields["offset"] as? Number)?.toLong() ?: continue
                        ledger.entries[name] =
                            LedgerEntry(
                                offset = offset,
                                firstSeenMs = (fields["first_seen_ms"] as? Number)?.toLong() ?: 0L,
                                attempts = (fields["attempts"] as? Number)?.toInt() ?: 0,
                                done = fields["done"] == true,
                                abandoned = fields["abandoned"] == true,
                            )
                    }
                } catch (_: Exception) {
                    ledger.entries.clear()
                    ledger.dirty = true
                }
                return ledger
            }
        }
    }

    companion object {
        /**
         * The name every inbox starts with: `inbox-<16 hex>`, fresh for each one
         * [ensureInbox] creates. Every entry of a spool directory whose name
         * starts with it and that the record does not name is garbage.
         */
        const val INBOX_DIRECTORY: String = "inbox"

        /** The import record in the spool directory: the one inbox that may be imported. */
        const val RECORD_FILE: String = "spill-importable.json"

        /**
         * The revocation tombstone beside [RECORD_FILE]: while it exists nothing
         * of the spool directory is importable, whatever the record says.
         */
        const val TOMBSTONE_FILE: String = "spill-importable.revoked"

        /** Spill files the proxy writes. */
        const val SPILL_FILE_SUFFIX: String = ".jsonl"

        /** A spill file this plugin claimed for import. */
        const val CLAIMED_SUFFIX: String = ".draining"

        /** The import ledger inside the inbox (neither a spill nor a claimed file). */
        const val LEDGER_FILE: String = "import-ledger.json"

        /** The spill line format this plugin imports (the proxy's `SPILL_VERSION`). */
        const val SPILL_VERSION: String = "1"

        /** The spool payload schema the spilled events follow. */
        const val SCHEMA_VERSION: String = "1"

        /** Twice what one proxy process ever spills (4 MiB): anything beyond is not read. */
        const val MAX_FILE_BYTES: Long = 8L * 1024 * 1024

        /** The longest line imported: the spool IPC body limit, which the proxy also observes. */
        const val MAX_LINE_BYTES: Int = ResearchSpoolIpcServer.DEFAULT_MAX_BODY_BYTES

        /** Files claimed per pass; the rest wait for the next pass. */
        const val MAX_FILES_PER_PASS: Int = 64

        /** Passes a leftover (or an undeletable imported file) is retried before it is given up on. */
        const val MAX_LEFTOVER_PASSES: Int = 5

        /** Age after which a leftover (or an undeletable imported file) is given up on. */
        const val MAX_LEFTOVER_AGE_MS: Long = 30L * 60_000L

        /** Files the ledger remembers at most; the oldest is forgotten first. */
        const val MAX_LEDGER_ENTRIES: Int = 1024

        /** The waits between attempts to delete a record whose deletion is refused (Windows: another process holds it). */
        val REVOKE_RETRY_DELAYS_MS: List<Long> = listOf(50L, 100L, 200L)

        private const val MAX_LEDGER_BYTES: Long = 1024L * 1024
        private const val LEDGER_VERSION = "1"
        private const val RECORD_VERSION = "1"
        private const val MAX_RECORD_BYTES = 4096
        private val RECORDABLE_INBOX = Regex("inbox-[0-9a-f]{16}")
        private const val NEWLINE: Byte = '\n'.code.toByte()
        private const val CARRIAGE_RETURN: Byte = '\r'.code.toByte()
        private val random = SecureRandom()

        /** Serializes recording, revoking, garbage removal and each check-and-append in this IDE. */
        private val lock = Any()

        /** Spool directories whose record could be neither deleted nor overwritten; guarded by [lock]. */
        private val denied = HashSet<Path>()

        /** Per spool directory, the revocations of this IDE run; guarded by [lock]. */
        private val revocations = HashMap<Path, Long>()

        /**
         * The inbox of [spoolDirectory] an import may read: the one its record
         * names, when the record is a readable, well-formed regular file that
         * names an inbox, that inbox is a plain directory, and the spool
         * directory is refused neither in memory nor by its tombstone. `null`
         * otherwise: nothing is importable. Never throws.
         */
        fun importableInboxOf(spoolDirectory: Path): Path? =
            synchronized(lock) {
                if (isRefused(spoolDirectory)) return null
                val name = readRecord(spoolDirectory) ?: return null
                spoolDirectory.resolve(name).takeIf { SpoolDirectories.isPlainDirectory(it) }
            }

        /**
         * How often importability of [spoolDirectory] was revoked in this IDE
         * run. An activation reads it when it starts and hands it to
         * [ensureInbox], which records nothing once a revocation overtook it.
         */
        fun revocationEpoch(spoolDirectory: Path): Long = synchronized(lock) { revocations[keyOf(spoolDirectory)] ?: 0L }

        /**
         * Create a fresh `inbox-<16 hex>` in [spoolDirectory] and record it as
         * the only importable inbox. Only an activation that may collect calls
         * this, after it imported the inbox recorded before, which is garbage
         * from now on. The tombstone ([TOMBSTONE_FILE]) is removed only after
         * the record was written and read back naming the fresh inbox. `null`,
         * with nothing created, when the spool directory is not a plain
         * directory, the inbox or the record cannot be written, the tombstone
         * cannot be removed (the spool directory stays refused), or a
         * revocation happened since the activation read [revocationEpoch]
         * (`null` skips that check). Never throws.
         */
        fun ensureInbox(
            spoolDirectory: Path,
            files: SpillInboxFiles = SpillInboxFiles.SYSTEM,
            revocationEpoch: Long? = null,
        ): Path? {
            synchronized(lock) {
                try {
                    val key = keyOf(spoolDirectory)
                    if (revocationEpoch != null && revocationEpoch != (revocations[key] ?: 0L)) return null
                    if (SpoolDirectories.attributesOf(spoolDirectory) == null) Files.createDirectories(spoolDirectory)
                    if (!SpoolDirectories.isPlainDirectory(spoolDirectory)) return null
                    val inbox = spoolDirectory.resolve("$INBOX_DIRECTORY-${"%016x".format(random.nextLong())}")
                    Files.createDirectory(inbox)
                    try {
                        files.write(spoolDirectory.resolve(RECORD_FILE), recordOf(inbox.fileName.toString()))
                        // The tombstone goes only once the record names this fresh inbox.
                        check(readRecord(spoolDirectory) == inbox.fileName.toString()) { "the record does not name the fresh inbox" }
                        val tombstone = spoolDirectory.resolve(TOMBSTONE_FILE)
                        files.delete(tombstone)
                        check(Files.notExists(tombstone, LinkOption.NOFOLLOW_LINKS)) { "the tombstone is still there" }
                    } catch (_: Exception) {
                        // Not recorded, or still refused by the tombstone: the proxy gets no inbox.
                        SpoolDirectories.deleteTree(inbox, unlink = files.delete)
                        return null
                    }
                    denied.remove(key)
                    removeGarbage(spoolDirectory, inbox, files)
                    return inbox
                } catch (_: Exception) {
                    return null
                }
            }
        }

        /**
         * Nothing of [spoolDirectory] is importable any more, by any drainer of
         * any manager in this IDE, now or after a restart: the tombstone
         * ([TOMBSTONE_FILE]) is created first (one already there is fine; a
         * spool directory that is not there needs none), then the record is
         * deleted (retried after each of [retryDelaysMs]); when it cannot be, it
         * is overwritten to name no inbox; when that fails too, the spool
         * directory is refused in memory until [ensureInbox] records a fresh
         * inbox, and after a restart by the tombstone. An append in progress is
         * waited for; none follows. The inboxes stay where they are
         * ([removeGarbage] deletes them). Never throws.
         */
        fun revokeImportability(
            spoolDirectory: Path,
            files: SpillInboxFiles = SpillInboxFiles.SYSTEM,
            retryDelaysMs: List<Long> = REVOKE_RETRY_DELAYS_MS,
        ): SpillRevocation =
            synchronized(lock) {
                val key = keyOf(spoolDirectory)
                revocations[key] = (revocations[key] ?: 0L) + 1
                createTombstone(spoolDirectory, files)
                try {
                    val record = spoolDirectory.resolve(RECORD_FILE)
                    when {
                        deleteRecord(record, files, retryDelaysMs) -> SpillRevocation.REMOVED
                        overwriteRecord(spoolDirectory, record, files) -> SpillRevocation.OVERWRITTEN
                        else -> SpillRevocation.DENIED_IN_MEMORY.also { denied.add(key) }
                    }
                } catch (_: Exception) {
                    denied.add(key)
                    SpillRevocation.DENIED_IN_MEMORY
                }
            }

        /**
         * Delete every inbox of [spoolDirectory] its record does not name
         * (after [revokeImportability]: every inbox), never through a link.
         * `true` once none is left; Windows keeps one that holds an open file,
         * which a later pass deletes. Never throws.
         */
        fun removeGarbage(
            spoolDirectory: Path,
            files: SpillInboxFiles = SpillInboxFiles.SYSTEM,
        ): Boolean = synchronized(lock) { removeGarbage(spoolDirectory, importableInboxOf(spoolDirectory), files) }

        /** Delete every inbox entry of [spoolDirectory] except [keep]. Caller holds [lock]. */
        private fun removeGarbage(
            spoolDirectory: Path,
            keep: Path?,
            files: SpillInboxFiles,
        ): Boolean =
            try {
                if (!SpoolDirectories.isPlainDirectory(spoolDirectory)) {
                    true
                } else {
                    val garbage =
                        Files.list(spoolDirectory).use { stream ->
                            stream
                                .filter { entry ->
                                    val name = entry.fileName.toString()
                                    name.startsWith(INBOX_DIRECTORY) && name != keep?.fileName?.toString()
                                }.toList()
                        }
                    garbage.map { SpoolDirectories.deleteTree(it, unlink = files.delete) }.all { it }
                }
            } catch (_: Exception) {
                false
            }

        /** True while the record of [spoolDirectory] names [inbox] and the directory is not refused ([isRefused]). */
        private fun isRecorded(
            spoolDirectory: Path,
            inbox: Path,
        ): Boolean = synchronized(lock) { !isRefused(spoolDirectory) && readRecord(spoolDirectory) == inbox.fileName.toString() }

        /**
         * True when [spoolDirectory] is refused in memory, or its tombstone is
         * there (or cannot be ruled out). Caller holds [lock]. Never throws.
         */
        private fun isRefused(spoolDirectory: Path): Boolean =
            keyOf(spoolDirectory) in denied ||
                !Files.notExists(spoolDirectory.resolve(TOMBSTONE_FILE), LinkOption.NOFOLLOW_LINKS)

        /**
         * Create the tombstone of [spoolDirectory] and `fsync` the directory;
         * one already there is fine. Best effort: when it cannot be created,
         * [revokeImportability] still deletes, overwrites or refuses in memory.
         * Caller holds [lock]. Never throws.
         */
        private fun createTombstone(
            spoolDirectory: Path,
            files: SpillInboxFiles,
        ) {
            if (!SpoolDirectories.isPlainDirectory(spoolDirectory)) return
            try {
                files.createNew(spoolDirectory.resolve(TOMBSTONE_FILE))
            } catch (_: FileAlreadyExistsException) {
            } catch (_: Exception) {
                return
            }
            SpoolDirectories.syncDirectory(spoolDirectory)
        }

        /** The inbox name the record of [spoolDirectory] holds, or `null` for anything else. Never throws. */
        private fun readRecord(spoolDirectory: Path): String? =
            try {
                val record = spoolDirectory.resolve(RECORD_FILE)
                val attributes = SpoolDirectories.attributesOf(record)
                if (attributes == null || !attributes.isRegularFile || attributes.size() > MAX_RECORD_BYTES) {
                    null
                } else {
                    val bytes =
                        Files.newInputStream(record, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use {
                            it.readNBytes(MAX_RECORD_BYTES + 1)
                        }
                    val document = parseCanonicalJson(String(bytes, StandardCharsets.UTF_8)) as? Map<*, *>
                    (document?.get("inbox") as? String)
                        ?.takeIf { document["record_version"] == RECORD_VERSION && RECORDABLE_INBOX.matches(it) }
                }
            } catch (_: Exception) {
                null
            }

        /** The record document naming [inbox] (`null`: none). */
        private fun recordOf(inbox: String?): String =
            canonicalJson(linkedMapOf<String, Any?>("inbox" to inbox, "record_version" to RECORD_VERSION))

        /** `true` once no record is there (deleted now, or never written); retried after each of [delaysMs]. */
        private fun deleteRecord(
            record: Path,
            files: SpillInboxFiles,
            delaysMs: List<Long>,
        ): Boolean {
            for (attempt in 0..delaysMs.size) {
                if (attempt > 0) {
                    try {
                        Thread.sleep(delaysMs[attempt - 1])
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        break
                    }
                }
                try {
                    files.delete(record)
                } catch (_: Exception) {
                }
                if (SpoolDirectories.attributesOf(record) == null) {
                    record.parent?.let { SpoolDirectories.syncDirectory(it) }
                    return true
                }
            }
            return false
        }

        /** Overwrite the record to name no inbox; `true` once a read confirms it names none. */
        private fun overwriteRecord(
            spoolDirectory: Path,
            record: Path,
            files: SpillInboxFiles,
        ): Boolean =
            try {
                files.write(record, recordOf(null))
                SpoolDirectories.attributesOf(record)?.isRegularFile == true && readRecord(spoolDirectory) == null
            } catch (_: Exception) {
                false
            }

        private fun keyOf(spoolDirectory: Path): Path = spoolDirectory.toAbsolutePath().normalize()

        private fun normalizeDigest(value: String?): String =
            value?.trim()?.removePrefix("sha256:")?.lowercase().orEmpty()
    }
}
