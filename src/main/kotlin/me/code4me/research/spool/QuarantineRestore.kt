package me.code4me.research.spool

import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.parseCanonicalJson
import java.io.IOException
import java.nio.channels.Channels
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * One in-memory permission to import a quarantined spool copy back into the
 * live spool it was moved aside from, after the same participant signed in
 * again ([RestorableQuarantines], [QuarantineRestorer]).
 *
 * A sign-out that was not deliberate (a token replaced while one was stored,
 * or a stored login the server refused with HTTP 401) still quarantines the
 * spool as before; the grant only says which copy a *later* activation may
 * import once it has proven, by itself, that the new sign-in is the account
 * that recorded it. Nothing about a grant is ever written to disk.
 *
 * @property copy the directory [DurableSpool.quarantine] moved the spool to.
 * @property liveDirectory the context spool directory it was moved from.
 * @property generation the auth token generation of the very next login; any
 * other generation never claims it.
 */
internal class RestoreGrant(
    val copy: Path,
    val liveDirectory: Path,
    val enrollmentId: String,
    val contextId: String,
    val origin: String,
    val generation: Long,
    val grantedAtMs: Long,
) {
    /** Activations whose read of [copy] failed; guarded by the registry lock. */
    var readFailures: Int = 0
}

/**
 * What one activation may claim: the grants of its enrollment and context
 * bound to [generation] (the token generation captured when the activation
 * started) and [origin] (the configured server then). [stillValid] re-checks,
 * right before the append, that neither changed since.
 */
internal class QuarantineRestoreClaim(
    val generation: Long,
    val origin: String,
    val stillValid: () -> Boolean,
)

/**
 * The JVM-wide registry of [RestoreGrant]s, under one lock. In memory only: an
 * IDE restart or a plugin reload forgets every grant, and the copies stay
 * ordinary quarantines.
 *
 * A grant is revoked by every end of collection ([revoke], [revokeContext],
 * [revokeDirectories]), consumed by the restore that used it ([consume]), and
 * dropped after [MAX_READ_FAILURES] unreadable attempts or [TTL_MS]. A copy that
 * was consumed or dropped is never granted again in this run. A privacy erase
 * revokes every grant first ([beginErase]) and none is granted or used while
 * it runs, nor by a sign-out that started before it ([eraseEpoch]). A
 * deliberate sign-out, an account deletion or a server switch ends every grant
 * and refuses any grant up to the generation of the next sign-in ([endAll]).
 */
internal object RestorableQuarantines {
    /** Backstop: a grant nobody claimed for this long is forgotten. */
    const val TTL_MS: Long = 72L * 60 * 60 * 1000

    /** Activations whose read of a copy may fail before its grant is dropped. */
    const val MAX_READ_FAILURES: Int = 3

    private val lock = Any()
    private val grants = ArrayList<RestoreGrant>()
    private val spent = HashSet<Path>()
    private var erasing = 0

    /** Bumped by every [beginErase]: a sign-out that started before an erase never grants. */
    private var currentEraseEpoch = 0L

    /** No grant bound to this token generation or an earlier one is registered ([endAll]). */
    private var refusedUpToGeneration = Long.MIN_VALUE

    /**
     * Register a grant for [copy]. `false`, with nothing registered, while a
     * privacy erase runs or when one started since the sign-out read the
     * epoch it passes as [eraseEpoch] ([RestorableQuarantines.eraseEpoch]), when [generation] was refused by
     * [endAll], when [copy] was consumed or dropped before in this run, or when
     * it is not a restorable copy of [liveDirectory]
     * ([QuarantineRestorer.isRestorableCopy]). Never throws.
     */
    fun grant(
        copy: Path,
        liveDirectory: Path,
        enrollmentId: String,
        contextId: String,
        origin: String,
        generation: Long,
        eraseEpoch: Long,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (enrollmentId.isBlank() || contextId.isBlank() || origin.isBlank()) return false
        if (!QuarantineRestorer.isRestorableCopy(copy, liveDirectory)) return false
        synchronized(lock) {
            val key = keyOf(copy)
            if (erasing > 0 || eraseEpoch != currentEraseEpoch || generation <= refusedUpToGeneration || key in spent) return false
            grants.removeAll { keyOf(it.copy) == key }
            grants.add(RestoreGrant(copy, liveDirectory, enrollmentId, contextId, origin, generation, now))
            return true
        }
    }

    /**
     * The grants [enrollmentId] in [contextId] may use under [generation] and
     * [origin], oldest first; expired grants are forgotten. Empty while a
     * privacy erase runs.
     */
    fun claim(
        enrollmentId: String,
        contextId: String,
        origin: String,
        generation: Long,
        now: Long = System.currentTimeMillis(),
    ): List<RestoreGrant> =
        synchronized(lock) {
            expire(now)
            if (erasing > 0) return emptyList()
            grants
                .filter {
                    it.enrollmentId == enrollmentId && it.contextId == contextId && it.origin == origin && it.generation == generation
                }.sortedBy { it.grantedAtMs }
        }

    /** True while [grant] is registered and no erase runs. */
    fun isGranted(grant: RestoreGrant): Boolean = synchronized(lock) { erasing == 0 && grants.any { it === grant } }

    /**
     * Run [action] under the registry lock while [grant] is still registered
     * and no privacy erase runs, and consume the grant when [action] returns
     * `true`. `null` when the grant was revoked, consumed or an erase started:
     * [action] did not run.
     */
    fun <T : Any> underGrant(
        grant: RestoreGrant,
        action: () -> Pair<Boolean, T>,
    ): T? =
        synchronized(lock) {
            if (erasing > 0 || grants.none { it === grant }) return null
            val (consumed, result) = action()
            if (consumed) consumeLocked(grant)
            result
        }

    /** Forget [grant]; its copy is never granted again in this run. */
    fun consume(grant: RestoreGrant) {
        synchronized(lock) { consumeLocked(grant) }
    }

    /**
     * Count one failed read of [grant]'s copy. `true` when the grant was dropped
     * (the copy stays an ordinary quarantine); `false` when a later activation in
     * the same generation may try again.
     */
    fun noteReadFailure(grant: RestoreGrant): Boolean =
        synchronized(lock) {
            if (grants.none { it === grant }) return true
            grant.readFailures++
            if (grant.readFailures >= MAX_READ_FAILURES) {
                consumeLocked(grant)
                true
            } else {
                false
            }
        }

    /** Revoke every grant of [enrollmentId] in [contextId]. */
    fun revoke(
        enrollmentId: String,
        contextId: String,
    ) {
        synchronized(lock) { grants.removeAll { it.enrollmentId == enrollmentId && it.contextId == contextId } }
    }

    /** Revoke every grant of [contextId], except those of [except] when given. */
    fun revokeContext(
        contextId: String,
        except: String? = null,
    ) {
        synchronized(lock) { grants.removeAll { it.contextId == contextId && it.enrollmentId != except } }
    }

    /** Revoke every grant whose live spool directory is one of [directories]. */
    fun revokeDirectories(directories: Collection<Path>) {
        if (directories.isEmpty()) return
        val keys = directories.map { keyOf(it) }.toSet()
        synchronized(lock) { grants.removeAll { keyOf(it.liveDirectory) in keys } }
    }

    /** Revoke every grant. */
    fun revokeAll() {
        synchronized(lock) { grants.clear() }
    }

    /**
     * A deliberate sign-out, an account deletion or a server switch begins
     * while the token generation is [currentGeneration]: every grant is
     * revoked, and none bound to [currentGeneration] + 1 or earlier is
     * registered any more, so a cleanup of a refused login that is still to
     * run cannot register one for the next sign-in. Later token changes bind
     * later generations.
     */
    fun endAll(currentGeneration: Long) {
        synchronized(lock) {
            grants.clear()
            if (currentGeneration + 1 > refusedUpToGeneration) refusedUpToGeneration = currentGeneration + 1
        }
    }

    /** The erase epoch now; a sign-out reads it before it decides anything ([grant]). */
    fun eraseEpoch(): Long = synchronized(lock) { currentEraseEpoch }

    /**
     * A privacy erase starts: every grant is revoked, and until [endErase] none
     * is registered, claimed or used, nor afterwards by a sign-out that read
     * [eraseEpoch] before this. A restore append in progress finishes before
     * this returns; the erase then deletes what it appended.
     */
    fun beginErase() {
        synchronized(lock) {
            erasing++
            currentEraseEpoch++
            grants.clear()
        }
    }

    fun endErase() {
        synchronized(lock) { if (erasing > 0) erasing-- }
    }

    /** Number of registered grants; tests only. */
    internal fun size(): Int = synchronized(lock) { grants.size }

    /** Forget everything; tests only. */
    internal fun clearForTests() {
        synchronized(lock) {
            grants.clear()
            spent.clear()
            erasing = 0
            currentEraseEpoch = 0L
            refusedUpToGeneration = Long.MIN_VALUE
        }
    }

    private fun consumeLocked(grant: RestoreGrant) {
        grants.removeAll { it === grant }
        spent.add(keyOf(grant.copy))
    }

    private fun expire(now: Long) {
        grants.removeAll { now - it.grantedAtMs >= TTL_MS || now < it.grantedAtMs - TTL_MS }
    }

    private fun keyOf(path: Path): Path = path.toAbsolutePath().normalize()
}

/**
 * The file operations of a restore; tests simulate Windows, which refuses to
 * read or delete a file another process (a virus scanner) holds open.
 */
class QuarantineRestoreFiles(
    /**
     * The un-acknowledged records of a quarantined copy: only its own log and ack
     * cursor are read, never through a link, and nothing is created or written
     * ([QuarantineRestorer.readPending]).
     */
    val read: (Path) -> List<SpoolRecord> = { copy -> QuarantineRestorer.readPending(copy) },
    /** Deletes a copy, never following a link; `true` once it is gone. */
    val delete: (Path) -> Boolean = { copy -> DurableSpool.deleteDirectory(copy) },
) {
    companion object {
        /** The real file system operations. */
        val SYSTEM: QuarantineRestoreFiles = QuarantineRestoreFiles()
    }
}

/** Content-free counts of one restore pass. */
internal data class QuarantineRestoreResult(
    val copies: Int = 0,
    val imported: Int = 0,
    val duplicates: Int = 0,
    val skipped: Int = 0,
    val deleted: Int = 0,
    val kept: Int = 0,
    val refused: Int = 0,
    val unreadable: Int = 0,
    /** A teardown, an erase or a revocation stopped the pass before an append. */
    val fenced: Boolean = false,
)

/**
 * Imports claimed quarantined copies into the live spool (R1, R5, R6).
 *
 * Per copy, oldest first: the path must still be a plain directory beside the
 * live spool named `<live>-quarantine-<digits>[-<digits>]`, whose log and ack
 * cursor are plain files (never a link); its pending records are read
 * ([QuarantineRestoreFiles.read]: never its spill inbox, import record,
 * tombstone or ledger); only events of the claimed enrollment and the
 * manifest's study, with a session id and the manifest's telemetry policy
 * digest, are kept; events the live spool or the batch already hold are not
 * appended again; then, under the registry lock, while the grant is still
 * registered, no erase runs and [restore]'s fence holds, everything is appended
 * with one [DurableSpool.appendAll] and the grant is consumed. The copy is
 * deleted only when nothing was skipped; one that could not be deleted stays an
 * ordinary quarantine and is never imported again in this run. A read failure
 * keeps the grant for a later activation, at most [RestorableQuarantines.MAX_READ_FAILURES]
 * times. Never throws.
 */
internal class QuarantineRestorer(
    private val files: QuarantineRestoreFiles = QuarantineRestoreFiles.SYSTEM,
    private val diagnostics: (String) -> Unit = {},
) {
    fun restore(
        grants: List<RestoreGrant>,
        live: DurableSpool,
        enrollmentId: String,
        studyId: String,
        policyDigest: String?,
        fence: () -> Boolean,
    ): QuarantineRestoreResult {
        if (grants.isEmpty()) return QuarantineRestoreResult()
        var result = QuarantineRestoreResult()
        val expected = normalizeDigest(policyDigest)
        var known: MutableSet<String>? = null
        var error: String? = null
        try {
            for (grant in grants) {
                if (!fence() || !RestorableQuarantines.isGranted(grant)) {
                    result = result.copy(fenced = true)
                    break
                }
                result = result.copy(copies = result.copies + 1)
                if (grant.enrollmentId != enrollmentId || !isRestorableCopy(grant.copy, live.directory) ||
                    keyOf(grant.liveDirectory) != keyOf(live.directory)
                ) {
                    RestorableQuarantines.consume(grant)
                    result = result.copy(refused = result.refused + 1, kept = result.kept + 1)
                    continue
                }
                val records =
                    try {
                        files.read(grant.copy)
                    } catch (_: Exception) {
                        RestorableQuarantines.noteReadFailure(grant)
                        result = result.copy(unreadable = result.unreadable + 1, kept = result.kept + 1)
                        continue
                    }
                // Still the same plain copy after the read: not deleted meanwhile (an erase), not
                // swapped for a link. Otherwise what was read is not trusted.
                if (!isRestorableCopy(grant.copy, live.directory)) {
                    RestorableQuarantines.consume(grant)
                    result = result.copy(refused = result.refused + 1)
                    continue
                }
                var skipped = 0
                val wanted = ArrayList<CanonicalEvent>()
                for (record in records) {
                    val event = record.event
                    val belongs =
                        expected.isNotEmpty() &&
                            event.enrollmentId == enrollmentId &&
                            event.studyId == studyId &&
                            !event.researchSessionId.isNullOrBlank() &&
                            normalizeDigest(event.privacy.policyDigest) == expected
                    if (belongs) wanted += event else skipped++
                }
                val ids = known ?: live.eventIds().also { known = it }
                val toAppend = ArrayList<CanonicalEvent>()
                val inBatch = HashSet<String>()
                var duplicates = 0
                for (event in wanted) {
                    if (event.eventId in ids || !inBatch.add(event.eventId)) duplicates++ else toAppend += event
                }
                val appended =
                    try {
                        RestorableQuarantines.underGrant(grant) {
                            if (!fence()) {
                                false to false
                            } else {
                                live.appendAll(toAppend)
                                true to true
                            }
                        }
                    } catch (exception: Exception) {
                        // Nothing counts as stored ([DurableSpool.appendAll]); the copy and its grant stay, bounded.
                        RestorableQuarantines.noteReadFailure(grant)
                        error = exception.javaClass.simpleName
                        result = result.copy(unreadable = result.unreadable + 1, kept = result.kept + 1)
                        break
                    }
                if (appended != true) {
                    result = result.copy(fenced = true)
                    break
                }
                ids.addAll(toAppend.map { it.eventId })
                val deleted = skipped == 0 && runCatching { files.delete(grant.copy) }.getOrDefault(false)
                result =
                    result.copy(
                        imported = result.imported + toAppend.size,
                        duplicates = result.duplicates + duplicates,
                        skipped = result.skipped + skipped,
                        deleted = result.deleted + if (deleted) 1 else 0,
                        kept = result.kept + if (deleted) 0 else 1,
                    )
            }
        } catch (exception: Exception) {
            // The live spool could not be read: what was not appended stays in its copy.
            error = exception.javaClass.simpleName
        }
        // One content-free line per restore (R8): counts only, never an event, a path or a credential.
        diagnostics(
            "research quarantine restore: copies=${result.copies} imported=${result.imported} " +
                "duplicates=${result.duplicates} skipped=${result.skipped} deleted=${result.deleted} " +
                "kept=${result.kept} refused=${result.refused} unreadable=${result.unreadable} fenced=${result.fenced}" +
                (error?.let { " error=$it" } ?: ""),
        )
        return result
    }

    companion object {
        private const val SPOOL_LOG = "spool.log"
        private const val ACK_LOG = "ack.log"
        private val SPOOL_FILES = listOf(SPOOL_LOG, ACK_LOG)

        /**
         * The un-acknowledged records of the spool copy [copy], once each, in
         * append order, like [DurableSpool.pending], but read without opening a
         * [DurableSpool] on it: its `spool.log` and `ack.log` only, each read
         * only when it is a plain file and never through a link, nothing
         * created, repaired or written. A copy that is not there reads as empty.
         * A line that is not a record is ignored. Throws when a file cannot be read.
         */
        fun readPending(copy: Path): List<SpoolRecord> {
            val records =
                linesOf(copy.resolve(SPOOL_LOG)).mapNotNull { line ->
                    if (line.isBlank()) {
                        null
                    } else {
                        runCatching {
                            @Suppress("UNCHECKED_CAST")
                            SpoolRecord.fromCanonicalMap(parseCanonicalJson(line) as Map<String, Any?>)
                        }.getOrNull()
                    }
                }
            val acknowledged = linesOf(copy.resolve(ACK_LOG)).map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val seen = HashSet<String>()
            return records.filter { it.eventId !in acknowledged && seen.add(it.eventId) }
        }

        /** The lines of [file]: none when nothing is there; a link or anything but a plain file throws. */
        private fun linesOf(file: Path): List<String> {
            val attributes = SpoolDirectories.attributesOf(file) ?: return emptyList()
            if (!attributes.isRegularFile || SpoolDirectories.isLinkLike(attributes)) throw IOException("not a plain file")
            val bytes =
                try {
                    Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                        Channels.newInputStream(channel).readAllBytes()
                    }
                } catch (_: NoSuchFileException) {
                    return emptyList()
                }
            return String(bytes, StandardCharsets.UTF_8).split('\n')
        }

        /**
         * True when [copy] is what [DurableSpool.quarantine] moved [liveDirectory]
         * to: a plain directory (not a link or junction) in the same parent,
         * named `<live name>-quarantine-<digits>[-<digits>]`, whose log and ack
         * cursor are absent or plain files. Never throws.
         */
        private val QUARANTINE_SUFFIX_REGEX = Regex("-quarantine-\\d+(-\\d+)?")

        fun isRestorableCopy(
            copy: Path,
            liveDirectory: Path,
        ): Boolean =
            try {
                val copyKey = keyOf(copy)
                val liveKey = keyOf(liveDirectory)
                val liveName = liveKey.fileName?.toString()
                val copyName = copyKey.fileName?.toString()
                liveName != null && copyName != null &&
                    copyKey.parent != null && copyKey.parent == liveKey.parent &&
                    copyName.startsWith(liveName) &&
                    QUARANTINE_SUFFIX_REGEX.matches(copyName.substring(liveName.length)) &&
                    SpoolDirectories.isPlainDirectory(copy) &&
                    SPOOL_FILES.all { name ->
                        SpoolDirectories.attributesOf(copy.resolve(name))?.let { it.isRegularFile && !SpoolDirectories.isLinkLike(it) } ?: true
                    }
            } catch (_: Exception) {
                false
            }

        private fun keyOf(path: Path): Path = path.toAbsolutePath().normalize()

        /** The digest comparison the spill import uses ([SpillDrainer]). */
        private fun normalizeDigest(value: String?): String = value?.trim()?.removePrefix("sha256:")?.lowercase().orEmpty()
    }
}
