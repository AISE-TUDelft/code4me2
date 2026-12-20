package me.code4me.research.session

import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

/**
 * The local telemetry loss for one status file (issue 15): the research proxies' and the IDE's own.
 *
 * Every chat of a window runs its own proxy, which writes its own counters to
 * `<status file>.d/<random>.json` (with its process id); the shared status file is their sum
 * at a proxy's start and end. [cached] never touches the disk: the status bar reads it on the
 * EDT every few seconds. [refresh] (on another thread) reads the documents and keeps the
 * directory bounded: the document of a proxy whose process has ended is folded into one
 * `folded.json` total (counted once more only if the IDE dies between writing the total and
 * deleting the document: an over-count, never a lost drop), or simply deleted when it holds no
 * loss. A proxy that ended without its shutdown write (a hard kill: `closed` is not `true`) lost
 * what it still held, so its `pending` is folded as `dropped_shutdown`.
 *
 * IDE events the spool could not store ([recordIdeLoss]) are kept in `ide.json` in the same
 * directory, so they survive a restart and are part of every sum (the proxies' shared sum too).
 * Folding and that write run only while holding the proxies' publish lock ([withPublishLock]),
 * so a proxy never sums the directory in the middle of them; without the lock they wait for the
 * next refresh (issue 22).
 *
 * Whether a document's proxy still runs is decided by its `pid` and, since a process id is
 * reused, by the start time of the process that holds it ([documentWriterRunning]): the start seen
 * when the document was first seen in this IDE run must not change. A live proxy is never folded;
 * a reused id may keep a dead proxy's document a while longer.
 */
internal class ProxyDeliveryStatus(
    val statusFile: Path,
    /** Replaces [documentWriterRunning] (tests). */
    private val writerRunning: ((pid: Long, lastWrite: Instant) -> Boolean)? = null,
    private val refreshIntervalNanos: Long = TimeUnit.SECONDS.toNanos(2),
    private val nanoTime: () -> Long = System::nanoTime,
    private val publishLockTimeoutNanos: Long = TimeUnit.SECONDS.toNanos(2),
    /** Opens the publish lock file (tests replace it to stand for a file system that cannot lock). */
    private val openLockChannel: (Path) -> FileChannel = { openLockChannelOf(it) },
) {
    /** The loss on disk last read (`null`: unknown). */
    @Volatile private var value: Int? = null

    @Volatile private var refreshedAt: Long? = null

    private val refreshing = AtomicBoolean(false)

    /** IDE losses not yet written to `ide.json`. */
    private val unpersistedIdeLoss = AtomicInteger()

    /** Moves with every [recordIdeLoss], so a refresh knows a loss arrived while it ran. */
    private val ideLossGeneration = AtomicLong()

    /**
     * The loss last read plus the IDE losses not yet on disk (`null`: unknown, also when IDE
     * events were lost: unknown plus a number stays unknown). Never reads the disk; when the value
     * is older than the refresh interval it asks [executor] for a [refresh].
     */
    fun cached(executor: Executor): Int? {
        val last = refreshedAt
        if ((last == null || nanoTime() - last >= refreshIntervalNanos) && refreshing.compareAndSet(false, true)) {
            try {
                executor.execute {
                    try {
                        refresh()
                    } finally {
                        refreshing.set(false)
                    }
                    // An IDE loss recorded while that refresh ran found it running: write it now,
                    // not at the status bar's next tick (review 2.6).
                    if (refreshedAt == null) cached(executor)
                }
            } catch (_: Exception) {
                refreshing.set(false)
            }
        }
        return withUnpersisted(value)
    }

    /** One IDE event the spool could not store: counted at once, written to `ide.json` by a refresh on [executor]. */
    fun recordIdeLoss(executor: Executor) {
        unpersistedIdeLoss.incrementAndGet()
        ideLossGeneration.incrementAndGet()
        refreshedAt = null
        cached(executor)
    }

    /**
     * Folds the documents of ended proxies, writes the IDE's losses, then reads the loss. File I/O.
     * The publish lock is taken only when there is something to fold or to write (review 1.3).
     */
    fun refresh(): Int? {
        val generation = ideLossGeneration.get()
        val persisting = unpersistedIdeLoss.get()
        var persisted = false
        runCatching {
            if (persisting > 0 || endedDocumentPresent()) {
                withPublishLock(statusFile, publishLockTimeoutNanos, open = openLockChannel, now = nanoTime) {
                    runCatching { foldEnded() }
                    if (persisting > 0) persisted = runCatching { persistIdeLoss(persisting) }.getOrDefault(false)
                }
            }
        }
        val read =
            try {
                ResearchSessionManager.droppedTelemetryCount(statusFile)
            } catch (_: Exception) {
                null
            }
        value = read
        // After the new value: a reader in between counts these twice (an over-count), never not at all.
        if (persisted) unpersistedIdeLoss.addAndGet(-persisting)
        // A loss recorded meanwhile keeps the value stale, so the next call writes it at once.
        refreshedAt = if (ideLossGeneration.get() == generation) nanoTime() else null
        return withUnpersisted(read)
    }

    private fun withUnpersisted(onDisk: Int?): Int? = onDisk?.plus(unpersistedIdeLoss.get())

    private fun sidecarDirectory(): Path = statusFile.resolveSibling(statusFile.fileName.toString() + SIDECAR_SUFFIX)

    /** Whether a proxy document whose writer has ended is waiting to be folded (no lock, no write). */
    private fun endedDocumentPresent(): Boolean {
        val sidecars = ResearchSessionManager.statusSidecarsOf(statusFile)
        forgetWritersOtherThan(sidecarDirectory(), sidecars)
        return sidecars.any { sidecar ->
            sidecar.fileName.toString() !in RESERVED && runCatching { endedDocument(sidecar) != null }.getOrDefault(false)
        }
    }

    /** The document at [sidecar] when the proxy that wrote it has ended, else `null`. */
    private fun endedDocument(sidecar: Path): Map<*, *>? {
        val lastWrite = Files.getLastModifiedTime(sidecar).toInstant()
        val document = parseCanonicalJson(Files.readString(sidecar, StandardCharsets.UTF_8)) as? Map<*, *> ?: return null
        // Without a process id (a document from before this scheme) liveness is unknown: keep it.
        val pid = (document["pid"] as? Number)?.toLong() ?: return null
        val running = writerRunning?.invoke(pid, lastWrite) ?: documentWriterRunning(sidecar, pid, lastWrite)
        return if (running) null else document
    }

    private fun foldEnded() {
        for (sidecar in ResearchSessionManager.statusSidecarsOf(statusFile)) {
            if (sidecar.fileName.toString() in RESERVED) continue
            val document = runCatching { endedDocument(sidecar) }.getOrNull() ?: continue
            // Ended without its shutdown write: what it still held is lost (an over-count when an
            // item it was spilling did reach the spill, never an under-count).
            val unsettled = if (document["closed"] == true) 0 else counter(document, "pending")
            if (unsettled > 0 || counter(document, "dropped") > 0 || SUMMED.any { counter(document, it) > 0 }) {
                addToFolded(sidecar.parent.resolve(FOLDED), document, unsettled)
            }
            Files.deleteIfExists(sidecar)
            forgetWriter(sidecar)
        }
    }

    private fun addToFolded(
        folded: Path,
        document: Map<*, *>,
        unsettled: Int,
    ) {
        val total =
            runCatching { parseCanonicalJson(Files.readString(folded, StandardCharsets.UTF_8)) as? Map<*, *> }.getOrNull() ?: emptyMap<Any?, Any?>()
        val merged = LinkedHashMap<String, Any?>()
        for (key in SUMMED) merged[key] = counter(total, key) + counter(document, key)
        // A document that reports a drop without its breakdown still adds the whole drop.
        val unexplained = counter(document, "dropped") - LOSS.sumOf { counter(document, it) }
        if (unexplained > 0) merged["dropped_error"] = (merged["dropped_error"] as Int) + unexplained
        merged["dropped_shutdown"] = (merged["dropped_shutdown"] as Int) + unsettled
        val dropped = LOSS.sumOf { merged[it] as Int }
        merged["dropped"] = dropped
        merged["pending"] = 0
        merged["healthy"] = dropped == 0
        writeDocument(folded, merged)
    }

    /**
     * Adds [added] IDE losses to `ide.json` (counted as `dropped_error`); false when it could not
     * (the count then stays in memory). An `ide.json` that exists but cannot be read is never
     * replaced, so a count it holds is never lost.
     */
    private fun persistIdeLoss(added: Int): Boolean {
        val directory = sidecarDirectory()
        if (!Files.isDirectory(directory)) createDirectory(directory)
        val ide = directory.resolve(IDE)
        val previous =
            if (Files.exists(ide)) {
                parseCanonicalJson(Files.readString(ide, StandardCharsets.UTF_8)) as? Map<*, *> ?: return false
            } else {
                emptyMap<Any?, Any?>()
            }
        val lost = maxOf(counter(previous, "dropped_error"), counter(previous, "dropped")) + added
        writeDocument(
            ide,
            linkedMapOf(
                "dropped" to lost,
                "dropped_error" to lost,
                "dropped_full" to 0,
                "dropped_shutdown" to 0,
                "healthy" to false,
                "pending" to 0,
            ),
        )
        return true
    }

    /**
     * Creates `<status file>.d` the way the proxies do (`StatusReporter._prepare`): built aside with
     * the loss counters of a shared document written before per-proxy documents (`legacy.json`),
     * then renamed into place, so that older loss is never hidden by the new directory.
     */
    private fun createDirectory(directory: Path) {
        val staging = directory.resolveSibling("${directory.fileName}.${randomHex()}.tmp")
        try {
            ownerOnlyDirectory(staging)
            val shared =
                runCatching { parseCanonicalJson(Files.readString(statusFile, StandardCharsets.UTF_8)) as? Map<*, *> }.getOrNull() ?: emptyMap<Any?, Any?>()
            val carried = (LOSS + "spilled").associateWith { counter(shared, it) }.filterValues { it > 0 }
            if (carried.isNotEmpty()) {
                val legacy = LinkedHashMap<String, Any?>()
                for (key in LOSS) legacy[key] = carried[key] ?: 0
                carried["spilled"]?.let { legacy["spilled"] = it }
                val dropped = LOSS.sumOf { legacy[it] as Int }
                legacy["dropped"] = dropped
                legacy["healthy"] = dropped == 0
                legacy["pending"] = 0
                writeDocument(staging.resolve(LEGACY), legacy)
            }
            try {
                Files.move(staging, directory, StandardCopyOption.ATOMIC_MOVE)
            } catch (exception: Exception) {
                // Another writer created it first (with the same older loss).
                if (!Files.isDirectory(directory)) throw exception
            }
        } finally {
            if (Files.exists(staging)) {
                runCatching { Files.list(staging).use { files -> files.forEach { Files.deleteIfExists(it) } } }
                runCatching { Files.deleteIfExists(staging) }
            }
        }
    }

    private fun ownerOnlyDirectory(path: Path) {
        try {
            Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } catch (_: UnsupportedOperationException) {
            Files.createDirectory(path)
        }
    }

    private fun writeDocument(
        target: Path,
        document: Map<String, Any?>,
    ) {
        val staged = Files.createTempFile(target.parent, target.fileName.toString().removeSuffix(".json"), ".json.tmp")
        try {
            Files.writeString(staged, canonicalJson(document), StandardCharsets.UTF_8)
            try {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    private fun counter(
        document: Map<*, *>,
        key: String,
    ): Int = ((document[key] as? Number)?.toInt() ?: 0).coerceAtLeast(0)

    internal companion object {
        const val FOLDED = "folded.json"
        const val LEGACY = "legacy.json"

        /** The IDE's own losses (events the spool could not store), beside the proxies' documents. */
        const val IDE = "ide.json"
        private const val SIDECAR_SUFFIX = ".d"
        private const val LOCK_SUFFIX = ".lock"
        private val RESERVED = setOf(FOLDED, LEGACY, IDE)

        /**
         * A document first seen in this IDE run (no start remembered for its writer yet, e.g. after an IDE
         * restart) counts as a reused process id only when the process holding the id now started this
         * long after the document's last write: process start times and file times come from different
         * clocks, which a wall-clock step pulls apart, and folding a live proxy's document counts its
         * loss twice (issue 23). A reused id inside the window keeps the dead proxy's document until that
         * process ends, an acceptable delay.
         */
        private val FIRST_SIGHT_TOLERANCE: Duration = Duration.ofMinutes(10)
        private val LOSS = listOf("dropped_full", "dropped_error", "dropped_shutdown")
        private val RANDOM = SecureRandom()

        /** What the proxies sum (`_SUMMED_STATUS_COUNTERS`), so the shared sum stays continuous. */
        private val SUMMED =
            listOf(
                "enqueued",
                "delivered",
                "dropped_full",
                "dropped_error",
                "dropped_shutdown",
                "spilled",
                "write_intents_count",
                "write_intents_failed_count",
            )

        private fun randomHex(): String = ByteArray(8).also { RANDOM.nextBytes(it) }.joinToString("") { "%02x".format(it) }

        /** The start of each document writer seen in this IDE run, by `<document path>|<pid>`. */
        private val WRITER_STARTS = ConcurrentHashMap<String, Instant>()

        private fun writerKey(
            document: Path,
            pid: Long,
        ): String = "${document.toAbsolutePath().normalize()}|$pid"

        private fun forgetWriter(document: Path) {
            val prefix = "${document.toAbsolutePath().normalize()}|"
            WRITER_STARTS.keys.removeIf { it.startsWith(prefix) }
        }

        /** Keeps the remembered writers of [directory] to its [present] documents. */
        private fun forgetWritersOtherThan(
            directory: Path,
            present: List<Path>,
        ) {
            val prefix = directory.toAbsolutePath().normalize().toString() + java.io.File.separator
            val keep = present.map { it.toAbsolutePath().normalize().toString() }.toSet()
            WRITER_STARTS.keys.removeIf { key -> key.startsWith(prefix) && key.substringBeforeLast('|') !in keep }
        }

        /**
         * Whether the proxy that last wrote [document] at [lastWrite] still runs as [pid]. A process id
         * that is gone has ended; a start time the system does not report counts as running (kept,
         * never folded early). Otherwise [writerStartedAs] decides.
         */
        internal fun documentWriterRunning(
            document: Path,
            pid: Long,
            lastWrite: Instant,
        ): Boolean {
            val process = ProcessHandle.of(pid).orElse(null) ?: return false
            if (!process.isAlive) return false
            val started = process.info().startInstant().orElse(null) ?: return true
            return writerStartedAs(writerKey(document, pid), started, lastWrite, Instant.now())
        }

        /**
         * Whether the process that holds a document's pid now, [started] at that instant, is the one that
         * wrote the document (issue 23, never fold a live proxy):
         * - the start remembered when the document was first seen in this IDE run: running exactly
         *   while the process holding the id still has that start (both from the same JDK computation,
         *   so a clock step cannot separate them);
         * - first sight: remembered; a start in the future means the wall clock was stepped back after
         *   the process started: running (and remembered, so it stays running once the clock passes
         *   that start, issue 24); otherwise only a process that started more than
         *   [FIRST_SIGHT_TOLERANCE] after the document's last write counts as someone else.
         */
        internal fun writerStartedAs(
            key: String,
            started: Instant,
            lastWrite: Instant,
            now: Instant,
        ): Boolean {
            val remembered = WRITER_STARTS.putIfAbsent(key, started)
            if (remembered != null) return remembered == started
            if (started.isAfter(now)) return true
            if (started.isAfter(lastWrite.plus(FIRST_SIGHT_TOLERANCE))) {
                WRITER_STARTS.remove(key, started)
                return false
            }
            return true
        }

        /** In-process turns per lock file, by its real path: an OS file lock belongs to the whole JVM. */
        private val PROCESS_LOCKS = ConcurrentHashMap<Path, ReentrantLock>()

        private val IS_WINDOWS = System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")

        /** Consecutive attempts whose lock file could not be opened, after which locking counts as unsupported (Windows). */
        internal const val UNSUPPORTED_AFTER_OPEN_FAILURES = 3

        /**
         * Failed opens of one lock file count once per this interval, the status bar's refresh
         * interval: quick refreshes while a scanner holds the file are one busy moment (issue 26).
         */
        internal val OPEN_FAILURE_INTERVAL_NANOS: Long = TimeUnit.SECONDS.toNanos(2)

        /** How long one attempt waits for a lock file a scanner holds (Windows): a sharing violation lasts moments. */
        private val WINDOWS_OPEN_RETRY_NANOS: Long = TimeUnit.MILLISECONDS.toNanos(500)

        /** Failed opens of a lock file, counted at most once per [OPEN_FAILURE_INTERVAL_NANOS] ([now] of the last one counted). */
        private data class OpenFailures(val count: Int, val countedAt: Long)

        /** Consecutive failed opens per lock file (by real path), reset by an open that works. */
        private val OPEN_FAILURES = ConcurrentHashMap<Path, OpenFailures>()

        /** Counts a failed open of [lockFile] at [now] unless one was counted less than an interval ago; the count. */
        private fun countOpenFailure(
            lockFile: Path,
            now: Long,
        ): Int =
            OPEN_FAILURES.compute(lockFile) { _, previous ->
                when {
                    previous == null -> OpenFailures(1, now)
                    previous.count >= UNSUPPORTED_AFTER_OPEN_FAILURES -> previous
                    now - previous.countedAt >= OPEN_FAILURE_INTERVAL_NANOS -> OpenFailures(previous.count + 1, now)
                    else -> previous
                }
            }!!.count

        /** Thrown inside [withPublishLock] when the file system cannot lock. */
        private class LockingUnsupported : Exception()

        /**
         * Runs [action] holding the publish lock of [statusFile]; see [PublishLock] for what is
         * returned and when [action] runs.
         *
         * The lock is the one every research proxy takes (`telemetry_acp_proxy.main._exclusive_file`):
         * an exclusive OS byte-range lock on byte 0 of `<status file>.lock`
         * ([FileChannel.tryLock]`(0, 1, false)`; `fcntl` record locks on macOS and Linux,
         * `LockFileEx` on Windows). The system releases it when its holder ends, however it ends, so
         * a killed holder never blocks and nothing is ever taken over; the file stays and its content
         * means nothing. Threads of this IDE take turns first ([PROCESS_LOCKS], keyed by the file's real
         * path: two paths to one file must never both open it, since on POSIX closing either
         * descriptor drops the process's lock), so two readers of one status file never fold or write
         * at once.
         */
        internal fun withPublishLock(
            statusFile: Path,
            timeoutNanos: Long,
            windows: Boolean = IS_WINDOWS,
            open: (Path) -> FileChannel = { openLockChannelOf(it) },
            now: () -> Long = System::nanoTime,
            action: () -> Unit,
        ): PublishLock {
            val lockFile = realLockPath(statusFile.resolveSibling(statusFile.fileName.toString() + LOCK_SUFFIX))
            val deadline = System.nanoTime() + timeoutNanos
            val inProcess = PROCESS_LOCKS.computeIfAbsent(lockFile) { ReentrantLock() }
            try {
                if (!inProcess.tryLock(timeoutNanos.coerceAtLeast(0), TimeUnit.NANOSECONDS)) return PublishLock.BUSY
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return PublishLock.BUSY
            }
            try {
                var unsupported = false
                try {
                    val channel = openLockFile(lockFile, deadline, windows, open, now) ?: return PublishLock.BUSY
                    channel.use {
                        try {
                            val lock = lockUntil(channel, deadline) ?: return PublishLock.BUSY
                            try {
                                action()
                            } finally {
                                runCatching { lock.release() }
                            }
                            return PublishLock.HELD
                        } catch (_: LockingUnsupported) {
                            unsupported = true
                        }
                    }
                } catch (_: LockingUnsupported) {
                    unsupported = true
                }
                check(unsupported)
                action()
                return PublishLock.UNSUPPORTED
            } finally {
                inProcess.unlock()
            }
        }

        /** The lock file by its real directory (`/var` and `/private/var`, a symlinked root: one key). */
        private fun realLockPath(lockFile: Path): Path {
            val absolute = lockFile.toAbsolutePath().normalize()
            return runCatching { absolute.parent.toRealPath().resolve(absolute.fileName.toString()) }.getOrDefault(absolute)
        }

        /** Opens (creating, owner-only where the file system has POSIX permissions) the publish lock file. */
        internal fun openLockChannelOf(lockFile: Path): FileChannel =
            try {
                FileChannel.open(
                    lockFile,
                    setOf(StandardOpenOption.CREATE, StandardOpenOption.WRITE),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
            } catch (_: UnsupportedOperationException) {
                FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            }

        /**
         * The open lock file, or `null` (busy) when it could not be opened on Windows for a moment: a
         * sharing violation (a scanner) is a plain [FileSystemException] there, an access denial an
         * [java.nio.file.AccessDeniedException]; each attempt retries for [WINDOWS_OPEN_RETRY_NANOS] at
         * most. A file that stays unopenable for [UNSUPPORTED_AFTER_OPEN_FAILURES] consecutive attempts
         * (a read-only attribute, an ACL, a directory) counts as unsupported from then on, at once
         * (issue 24): never busy for ever. Failed attempts count once per [OPEN_FAILURE_INTERVAL_NANOS]
         * by [now], so quick refreshes during one scan stay busy, and an interrupted wait is busy and
         * never counted (issue 26). Any other I/O error, and any open error elsewhere: this file
         * system cannot lock ([LockingUnsupported]).
         */
        private fun openLockFile(
            lockFile: Path,
            deadline: Long,
            windows: Boolean,
            open: (Path) -> FileChannel,
            now: () -> Long,
        ): FileChannel? {
            val failedBefore = OPEN_FAILURES[lockFile]?.count ?: 0
            val retryUntil =
                if (failedBefore >= UNSUPPORTED_AFTER_OPEN_FAILURES) System.nanoTime() else minOf(deadline, System.nanoTime() + WINDOWS_OPEN_RETRY_NANOS)
            while (true) {
                try {
                    return open(lockFile).also { OPEN_FAILURES.remove(lockFile) }
                } catch (e: FileSystemException) {
                    if (!windows || e is java.nio.file.NoSuchFileException) throw LockingUnsupported()
                    if (System.nanoTime() < retryUntil) {
                        if (!pause()) return null
                        continue
                    }
                    if (countOpenFailure(lockFile, now()) >= UNSUPPORTED_AFTER_OPEN_FAILURES) throw LockingUnsupported()
                    return null
                } catch (_: IOException) {
                    throw LockingUnsupported()
                }
            }
        }

        /**
         * The lock once acquired, or `null` when another holder kept it until [deadline]. An I/O error
         * from [FileChannel.tryLock] means this file system cannot lock ([LockingUnsupported]).
         * [OverlappingFileLockException] (this JVM holds it through a path [realLockPath] does not
         * unify, such as a hard link) counts as busy.
         */
        private fun lockUntil(
            channel: FileChannel,
            deadline: Long,
        ): FileLock? {
            while (true) {
                val lock =
                    try {
                        channel.tryLock(0, 1, false)
                    } catch (_: OverlappingFileLockException) {
                        null
                    } catch (_: IOException) {
                        throw LockingUnsupported()
                    }
                if (lock != null) return lock
                if (System.nanoTime() >= deadline || !pause()) return null
            }
        }

        private fun pause(): Boolean =
            try {
                Thread.sleep(10)
                true
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
    }
}

/** Outcome of [ProxyDeliveryStatus.withPublishLock] (issue 23). */
internal enum class PublishLock {
    /** The OS lock was held while the action ran. */
    HELD,

    /** Another process (or thread) held it until the wait ended: the action did not run. */
    BUSY,

    /**
     * This file system cannot lock (an I/O error opening the lock file or taking the lock: NFS
     * without lockd, some FUSE or network mounts): the action ran under the in-process lock
     * only, as the proxies publish there, at once and without a log line.
     */
    UNSUPPORTED,
}
