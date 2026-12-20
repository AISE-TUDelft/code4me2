package me.code4me.research.session

import me.code4me.research.telemetry.parseCanonicalJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Repairs from the independent review of the plugin diff (`evidence/review-plugin-fresh.md`):
 *
 * - M2: a proxy that ended without its shutdown write (a hard kill) lost what it still held;
 * - L1: a lock file a killed holder left is taken over instead of costing every later caller the
 *   whole wait (since issue 22 the lock is an OS lock: the holders here are real processes);
 * - issue 22: nothing is folded or written without the lock, two readers of one status file in
 *   one IDE take turns, a reused process id does not keep an ended proxy's document unfolded, an
 *   IDE loss recorded during a refresh is written at once, and a refresh with nothing to do never
 *   waits for the lock;
 * - M3(b) / L4: IDE events the spool could not store are kept in `ide.json` beside the proxies'
 *   documents, and an unknown count plus an IDE loss stays unknown.
 */
class ProxyDeliveryStatusTest {
    private lateinit var root: Path
    private lateinit var statusFile: Path
    private val direct = Executor { it.run() }

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("proxy-delivery-status")
        statusFile = root.resolve("status.json")
    }

    private fun sidecars(): Path = statusFile.resolveSibling(statusFile.fileName.toString() + ".d")

    private fun lock(): Path = statusFile.resolveSibling(statusFile.fileName.toString() + ".lock")

    private fun write(
        path: Path,
        json: String,
    ) {
        Files.createDirectories(path.parent)
        Files.writeString(path, json)
    }

    private fun read(path: Path): Map<*, *> = parseCanonicalJson(Files.readString(path)) as Map<*, *>

    @Test
    fun `a proxy killed before its shutdown write has what it still held counted as dropped`() {
        val dead = endedProcessId()
        // Killed mid-chat: 4 batches queued or in flight, nothing counted as lost yet.
        write(
            sidecars().resolve("killed.json"),
            """{"closed":false,"delivered":3,"dropped":0,"dropped_error":0,"dropped_full":0,"dropped_shutdown":0,"enqueued":7,"healthy":true,"pending":4,"pid":$dead}""",
        )
        // Stopped normally: its shutdown write already counted the one item it still held.
        write(
            sidecars().resolve("stopped.json"),
            """{"closed":true,"delivered":5,"dropped":1,"dropped_error":0,"dropped_full":0,"dropped_shutdown":1,"enqueued":6,"healthy":false,"pending":0,"pid":$dead}""",
        )

        assertEquals(5, ProxyDeliveryStatus(statusFile).refresh(), "4 lost by the killed proxy + 1 by the stopped one")

        val folded = read(sidecars().resolve(ProxyDeliveryStatus.FOLDED))
        assertEquals(5, (folded["dropped_shutdown"] as Number).toInt())
        assertEquals(5, (folded["dropped"] as Number).toInt())
        assertEquals(false, folded["healthy"])
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED), names())
    }

    @Test
    fun `an older closed document's pending, already counted by its shutdown write, is not counted again`() {
        val dead = endedProcessId()
        write(
            sidecars().resolve("closed.json"),
            """{"closed":true,"dropped":2,"dropped_error":0,"dropped_full":0,"dropped_shutdown":2,"healthy":false,"pending":2,"pid":$dead}""",
        )

        assertEquals(2, ProxyDeliveryStatus(statusFile).refresh())
    }

    @Test
    fun `a lock file left by a killed holder is taken over at once`() {
        // Issue 22: the lock is the operating system's; the holder here is a real process, killed
        // while it holds it. The file it leaves behind is only a file.
        val dead = endedProcessId()
        write(sidecars().resolve("a.json"), """{"dropped":1,"dropped_error":1,"pid":$dead}""")
        val holder = lockHolder()
        holder.destroyForcibly()
        assertTrue(holder.waitFor(30, TimeUnit.SECONDS))
        assertTrue(Files.exists(lock()), "the killed holder left its lock file")
        // A wait of a minute: only a lock the system released lets the refresh finish within the bound.
        val status = ProxyDeliveryStatus(statusFile, publishLockTimeoutNanos = TimeUnit.SECONDS.toNanos(60))

        val read = assertTimeoutPreemptively(Duration.ofSeconds(30), ThrowingSupplier { status.refresh() })

        assertEquals(1, read)
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED), names(), "the fold ran under the lock")
    }

    @Test
    fun `a lock file the earlier protocol left, with or without a process id, never blocks`() {
        // Before issue 22 a lock was a file naming its holder; such a file is only a file now.
        val dead = endedProcessId()
        for (content in listOf("", """{"pid":${ProcessHandle.current().pid()},"token":"running"}""", """{"pid":$dead,"token":"killed"}""")) {
            write(lock(), content)
            write(sidecars().resolve("a.json"), """{"dropped":1,"dropped_error":1,"pid":$dead}""")
            val status = ProxyDeliveryStatus(statusFile, publishLockTimeoutNanos = TimeUnit.SECONDS.toNanos(60))

            assertEquals(1, assertTimeoutPreemptively(Duration.ofSeconds(30), ThrowingSupplier { status.refresh() }), content)
            assertEquals(listOf(ProxyDeliveryStatus.FOLDED), names(), content)
            Files.delete(sidecars().resolve(ProxyDeliveryStatus.FOLDED))
        }
    }

    @Test
    fun `a lock held by a running process is never taken over, and nothing is folded or written without it`() {
        val dead = endedProcessId()
        write(sidecars().resolve("a.json"), """{"dropped":1,"dropped_error":1,"pid":$dead}""")
        val status = ProxyDeliveryStatus(statusFile, publishLockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(200))
        val holder = lockHolder()
        try {
            status.recordIdeLoss(direct)

            assertEquals(2, status.cached(direct), "the proxy's loss and the IDE's, the latter still in memory")
            assertEquals(listOf("a.json"), names(), "folded or wrote ide json without the lock")
            assertFalse(holderLost(), "a running holder's lock was taken")
        } finally {
            holder.outputStream.close()
            assertTrue(holder.waitFor(30, TimeUnit.SECONDS))
        }
        assertEquals(2, status.refresh())
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED, ProxyDeliveryStatus.IDE), names(), "done once the lock was free")
        assertEquals(1, (read(sidecars().resolve(ProxyDeliveryStatus.IDE))["dropped"] as Number).toInt())
    }

    /** Review 2.1 (3): two readers of one status file in one IDE (an old and a new manager). */
    @Test
    fun `two readers of one status file in one IDE never fold or write at once`() {
        val dead = endedProcessId()
        write(sidecars().resolve("a.json"), """{"dropped":1,"dropped_error":1,"pid":$dead}""")
        val insideTheLock = CountDownLatch(1)
        val mayGoOn = CountDownLatch(1)
        val first =
            ProxyDeliveryStatus(statusFile, writerRunning = { _, _ ->
                // With an IDE loss to write, the first call is the fold's, inside the lock.
                if (Thread.currentThread().name == "first-reader" && insideTheLock.count > 0) {
                    insideTheLock.countDown()
                    mayGoOn.await(30, TimeUnit.SECONDS)
                }
                false
            })
        val second = ProxyDeliveryStatus(statusFile, publishLockTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(200))
        first.recordIdeLossWithoutRefresh()
        val reader = Thread({ first.refresh() }, "first-reader").apply { start() }
        try {
            assertTrue(insideTheLock.await(30, TimeUnit.SECONDS), "the first reader never folded")
            second.recordIdeLoss(direct)
            assertFalse(Files.exists(sidecars().resolve(ProxyDeliveryStatus.IDE)), "the second reader wrote while the first held the lock")
        } finally {
            mayGoOn.countDown()
            reader.join(30_000)
        }
        second.refresh()
        assertEquals(2, (read(sidecars().resolve(ProxyDeliveryStatus.IDE))["dropped"] as Number).toInt(), "an increment was clobbered")
        assertEquals(3, second.refresh())
    }

    /** Review 2.3: a reused process id kept a hard-killed proxy's document unfolded for as long as the other process lived. */
    @Test
    fun `a document whose process id now belongs to a process started after its last write is folded`() {
        val jvm = ProcessHandle.current()
        val started = jvm.info().startInstant().orElse(null)
        org.junit.jupiter.api.Assumptions.assumeTrue(started != null, "this system does not report process start times")
        val document = sidecars().resolve("reused.json")
        write(document, """{"closed":false,"dropped":0,"pending":5,"pid":${jvm.pid()}}""")
        Files.setLastModifiedTime(document, FileTime.from(started!!.minus(Duration.ofHours(1))))
        val live = sidecars().resolve("live.json")
        write(live, """{"closed":false,"dropped":0,"pending":2,"pid":${jvm.pid()}}""")

        assertEquals(5, ProxyDeliveryStatus(statusFile).refresh(), "the reused id's document was not folded")
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED, "live.json"), names(), "a document this running process wrote was folded")
    }

    /** Review 2.6: an IDE loss recorded while a refresh ran waited for the status bar's next tick. */
    @Test
    fun `an IDE loss recorded while a refresh runs is written without another tick`() {
        write(sidecars().resolve("live.json"), """{"dropped":0,"pid":${ProcessHandle.current().pid()}}""")
        val refreshing = CountDownLatch(1)
        val mayGoOn = CountDownLatch(1)
        val status =
            ProxyDeliveryStatus(statusFile, writerRunning = { _, _ ->
                refreshing.countDown()
                mayGoOn.await(30, TimeUnit.SECONDS)
                true
            })
        val pool = Executors.newSingleThreadExecutor()
        try {
            status.cached(pool)
            assertTrue(refreshing.await(30, TimeUnit.SECONDS))
            status.recordIdeLoss(pool)
            mayGoOn.countDown()
            val ide = sidecars().resolve(ProxyDeliveryStatus.IDE)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!Files.exists(ide) && System.nanoTime() < deadline) Thread.sleep(10)
            assertTrue(Files.exists(ide), "the loss stayed in memory until the next status bar tick")
        } finally {
            pool.shutdownNow()
        }
    }

    /** Review 1.3: every refresh took the publish lock (and listed the directory three times). */
    @Test
    fun `a refresh with nothing to fold or write never waits for the publish lock`() {
        write(sidecars().resolve("live.json"), """{"dropped":1,"dropped_error":1,"pid":${ProcessHandle.current().pid()}}""")
        val holder = lockHolder()
        try {
            val status = ProxyDeliveryStatus(statusFile, publishLockTimeoutNanos = TimeUnit.SECONDS.toNanos(5))
            val started = System.nanoTime()

            assertEquals(1, status.refresh())

            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue(tookMs < 2_000, "the refresh waited $tookMs ms for a lock it did not need")
        } finally {
            holder.outputStream.close()
            assertTrue(holder.waitFor(30, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `an IDE loss is written to ide json, joins the sum, outlives a restart and is never folded`() {
        val dead = endedProcessId()
        write(sidecars().resolve("proxy.json"), """{"dropped":2,"dropped_error":2,"pid":$dead}""")
        val status = ProxyDeliveryStatus(statusFile)
        assertEquals(2, status.refresh())

        status.recordIdeLoss(direct)
        status.recordIdeLoss(direct)

        assertEquals(4, status.cached(direct))
        val ide = read(sidecars().resolve(ProxyDeliveryStatus.IDE))
        assertEquals(2, (ide["dropped"] as Number).toInt())
        assertEquals(2, (ide["dropped_error"] as Number).toInt())
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED, ProxyDeliveryStatus.IDE), names())

        // The next IDE start: a fresh reader, nothing in memory.
        val restarted = ProxyDeliveryStatus(statusFile)
        assertEquals(4, restarted.refresh())
        restarted.recordIdeLoss(direct)
        assertEquals(5, restarted.cached(direct))
        assertEquals(3, (read(sidecars().resolve(ProxyDeliveryStatus.IDE))["dropped"] as Number).toInt())
    }

    @Test
    fun `creating the directory for ide json keeps the loss of a shared document from before per-proxy documents`() {
        write(statusFile, """{"dropped":3,"dropped_error":1,"dropped_full":2,"dropped_shutdown":0,"healthy":false,"pending":0}""")
        val status = ProxyDeliveryStatus(statusFile)
        assertEquals(3, status.refresh(), "no directory yet: the shared document is the count")

        status.recordIdeLoss(direct)

        assertEquals(4, status.cached(direct), "the older loss is kept as legacy.json, not hidden by the new directory")
        assertEquals(listOf(ProxyDeliveryStatus.IDE, ProxyDeliveryStatus.LEGACY), names())
    }

    @Test
    fun `an unknown count plus an IDE loss stays unknown, and the loss is counted once it is readable`() {
        write(sidecars().resolve("broken.json"), "{not json")
        val status = ProxyDeliveryStatus(statusFile)

        status.recordIdeLoss(direct)

        assertNull(status.cached(direct), "unknown plus one lost IDE event is not a definite 1")
        Files.delete(sidecars().resolve("broken.json"))
        assertEquals(1, status.refresh())
    }

    @Test
    fun `an ide json that cannot be read is never replaced, and the loss stays counted in memory`() {
        write(sidecars().resolve(ProxyDeliveryStatus.IDE), "{half")
        val status = ProxyDeliveryStatus(statusFile)

        status.recordIdeLoss(direct)

        assertEquals("{half", Files.readString(sidecars().resolve(ProxyDeliveryStatus.IDE)))
        assertNull(status.cached(direct))
        Files.writeString(sidecars().resolve(ProxyDeliveryStatus.IDE), """{"dropped":4,"dropped_error":4}""")
        assertEquals(5, status.refresh(), "the earlier 4 and the one held in memory")
        assertTrue(Files.exists(sidecars().resolve(ProxyDeliveryStatus.IDE)))
        assertEquals(5, (read(sidecars().resolve(ProxyDeliveryStatus.IDE))["dropped"] as Number).toInt())
    }

    /**
     * Issue 23 item 1 (Gemini H1, Opus M1): a file system without byte-range locks is not "busy for ever".
     * Issue 24 item 2: on Windows the same file cannot be opened either (access denied, which there may
     * also be a scanner for a moment): unsupported after a bounded number of refreshes; at once elsewhere.
     */
    @Test
    fun `where the lock file cannot be opened for locking, ended proxies are still folded and IDE losses written, within a bounded number of refreshes`() {
        val dead = endedProcessId()
        write(sidecars().resolve("a.json"), """{"closed":false,"dropped":0,"pending":3,"pid":$dead}""")
        // Opening a directory for writing fails as a lock-less mount's I/O error does.
        Files.createDirectories(lock())
        // Each refresh a refresh interval after the last (on Windows each failure then counts, issue 26).
        val clock = AtomicLong()
        val status =
            ProxyDeliveryStatus(
                statusFile,
                publishLockTimeoutNanos = TimeUnit.SECONDS.toNanos(60),
                nanoTime = { clock.addAndGet(ProxyDeliveryStatus.OPEN_FAILURE_INTERVAL_NANOS) },
            )

        var refreshes = 0
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            status.recordIdeLoss(direct)
            refreshes = 1
            while (ProxyDeliveryStatus.FOLDED !in names() && refreshes < ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES) {
                status.refresh()
                refreshes++
            }
        }
        // Issue 26 item 8 (Gemini L5): folded within the bound itself; the read below folds nothing more.
        assertTrue(ProxyDeliveryStatus.FOLDED in names(), "not folded within ${ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES} refreshes")
        val read = status.refresh()

        assertEquals(4, read, "3 still held by the killed proxy + 1 IDE loss")
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED, ProxyDeliveryStatus.IDE), names())
        if (!System.getProperty("os.name").lowercase().startsWith("windows")) assertEquals(1, refreshes, "not at once off Windows")
    }

    /**
     * Issue 24 item 2: the Windows branch, driven by the injected flag (unverified on a real Windows machine).
     * Issue 26 item 8: failures count once per refresh interval, so the tries here are a refresh interval apart.
     */
    @Test
    fun `on Windows a lock file that can never be opened ends as unsupported after a bounded number of tries, each one short`() {
        val outcomes = mutableListOf<PublishLock>()
        var ran = 0
        val clock = AtomicLong()
        assertTimeoutPreemptively(Duration.ofSeconds(10)) {
            repeat(ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES + 1) {
                outcomes +=
                    ProxyDeliveryStatus.withPublishLock(
                        statusFile,
                        TimeUnit.SECONDS.toNanos(60),
                        windows = true,
                        open = { path -> throw java.nio.file.AccessDeniedException(path.toString()) },
                        now = { clock.addAndGet(ProxyDeliveryStatus.OPEN_FAILURE_INTERVAL_NANOS) },
                    ) { ran++ }
            }
        }
        val busy = List(ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES - 1) { PublishLock.BUSY }
        assertEquals(busy + listOf(PublishLock.UNSUPPORTED, PublishLock.UNSUPPORTED), outcomes)
        assertEquals(2, ran)
    }

    /**
     * Issue 26 item 8 (Gemini L3): a scanner holding the lock file through a few quick refreshes (IDE losses
     * recorded back to back) is a busy moment, not a file system that cannot lock: failures within one
     * refresh interval count once.
     */
    @Test
    fun `on Windows failures within one refresh interval count once and stay busy`() {
        var ran = 0
        val outcomes =
            List(ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES + 1) {
                ProxyDeliveryStatus.withPublishLock(
                    statusFile,
                    TimeUnit.SECONDS.toNanos(60),
                    windows = true,
                    open = { path -> throw java.nio.file.AccessDeniedException(path.toString()) },
                    now = { 0L },
                ) { ran++ }
            }

        assertEquals(List(ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES + 1) { PublishLock.BUSY }, outcomes)
        assertEquals(0, ran, "nothing ran without the lock")
    }

    /** Issue 26 item 8 (Gemini L3): an interrupted wait for the lock file is busy, never a failure that counts. */
    @Test
    fun `on Windows an interrupted wait for the lock file is busy and never counted`() {
        var ran = 0
        val clock = AtomicLong()
        val outcomes =
            List(ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES + 1) {
                try {
                    ProxyDeliveryStatus.withPublishLock(
                        statusFile,
                        TimeUnit.SECONDS.toNanos(60),
                        windows = true,
                        open = { path ->
                            Thread.currentThread().interrupt() // the wait that follows is interrupted
                            throw java.nio.file.AccessDeniedException(path.toString())
                        },
                        now = { clock.addAndGet(ProxyDeliveryStatus.OPEN_FAILURE_INTERVAL_NANOS) },
                    ) { ran++ }
                } finally {
                    Thread.interrupted()
                }
            }

        assertEquals(List(ProxyDeliveryStatus.UNSUPPORTED_AFTER_OPEN_FAILURES + 1) { PublishLock.BUSY }, outcomes)
        assertEquals(0, ran, "nothing ran without the lock on an interrupted thread")
    }

    @Test
    fun `a file system whose lock call fails runs the action at once under the in-process lock only`() {
        var ran = 0
        val started = System.nanoTime()

        val outcome =
            ProxyDeliveryStatus.withPublishLock(statusFile, TimeUnit.SECONDS.toNanos(60), open = { NoLocksChannel(ProxyDeliveryStatus.openLockChannelOf(it)) }) { ran++ }

        assertEquals(PublishLock.UNSUPPORTED, outcome)
        assertEquals(1, ran)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2_000, "waited although locking is impossible")
    }

    /** Issue 23 item 9 (Gemini L1): on Windows a sharing violation is a plain FileSystemException; it is waited out. */
    @Test
    fun `on Windows a lock file a scanner holds for a moment is opened once it lets go`() {
        var attempts = 0
        val outcome =
            ProxyDeliveryStatus.withPublishLock(
                statusFile,
                TimeUnit.SECONDS.toNanos(10),
                windows = true,
                open = { path ->
                    if (++attempts < 3) throw java.nio.file.FileSystemException(path.toString(), null, "The process cannot access the file because it is being used by another process")
                    ProxyDeliveryStatus.openLockChannelOf(path)
                },
            ) { }

        assertEquals(PublishLock.HELD, outcome)
        assertEquals(3, attempts)
    }

    /** Issue 23 item 3 (Gemini M3, Opus L1): two paths to one lock file in this IDE. */
    @Test
    fun `two paths to one status file in this IDE take turns and never drop the other's lock`() {
        val alias = root.resolveSibling(root.fileName.toString() + "-alias")
        try {
            Files.createSymbolicLink(alias, root)
        } catch (exception: Exception) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unsupported: ${exception.message}")
        }
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = Thread { ProxyDeliveryStatus.withPublishLock(statusFile, TimeUnit.SECONDS.toNanos(5)) { inside.countDown(); release.await(30, TimeUnit.SECONDS) } }
        first.start()
        try {
            assertTrue(inside.await(30, TimeUnit.SECONDS))
            var secondRan = false
            ProxyDeliveryStatus.withPublishLock(alias.resolve(statusFile.fileName.toString()), TimeUnit.MILLISECONDS.toNanos(300)) { secondRan = true }

            assertFalse(secondRan, "a second path to the same file ran while the first held the lock")
            assertEquals("busy", anotherProcessGets(200), "the second path's close dropped the first holder's lock")
        } finally {
            release.countDown()
            first.join(30_000)
            Files.deleteIfExists(alias)
        }
    }

    /** Issue 23 item 9 (Opus L6): the IDE lets the lock go after it folded. */
    @Test
    fun `after a fold the publish lock is free for a proxy at once`() {
        val dead = endedProcessId()
        write(sidecars().resolve("a.json"), """{"dropped":1,"dropped_error":1,"pid":$dead}""")

        assertEquals(1, ProxyDeliveryStatus(statusFile).refresh())
        assertEquals(listOf(ProxyDeliveryStatus.FOLDED), names())

        assertEquals("held", anotherProcessGets(200))
    }

    /** Issue 23 item 2 (Opus M2, Gemini L2): a wall-clock step must never fold a live proxy's document. */
    @Test
    fun `a live proxy's document is never folded, whatever the wall clock did`() {
        val jvm = ProcessHandle.current()
        val started = jvm.info().startInstant().orElse(null)
        org.junit.jupiter.api.Assumptions.assumeTrue(started != null, "this system does not report process start times")
        val document = sidecars().resolve("live.json")
        // The clock was stepped back 30 s after this process started: its writes are older than its start.
        write(document, """{"closed":false,"dropped":1,"dropped_error":1,"pending":2,"pid":${jvm.pid()}}""")
        Files.setLastModifiedTime(document, FileTime.from(started!!.minus(Duration.ofSeconds(30))))
        val status = ProxyDeliveryStatus(statusFile)

        assertEquals(1, status.refresh())
        assertEquals(listOf("live.json"), names(), "a live proxy's document was folded")

        // A bigger step later: the start seen first is still this process's start.
        Files.setLastModifiedTime(document, FileTime.from(started.minus(Duration.ofHours(2))))
        assertEquals(1, ProxyDeliveryStatus(statusFile).refresh())
        assertEquals(listOf("live.json"), names(), "a live proxy's document was folded after a second step")
    }

    /** Issue 24 item 4 (Opus L2a): a start "in the future" is remembered too, so a later first-sight rule never folds it. */
    @Test
    fun `a start seen in the future is remembered and still the writer once the clock caught up`() {
        val key = "${root.resolve("future.json")}|4242"
        val now = java.time.Instant.parse("2026-12-19T12:00:00Z")
        val started = now.plus(Duration.ofMinutes(5)) // the wall clock was stepped back after the proxy started
        assertTrue(ProxyDeliveryStatus.writerStartedAs(key, started, now.minus(Duration.ofMinutes(20)), now))
        // An hour later the clock is past that start; the idle proxy's last write is still the old one.
        assertTrue(ProxyDeliveryStatus.writerStartedAs(key, started, now.minus(Duration.ofMinutes(20)), now.plus(Duration.ofHours(1))))
    }

    @Test
    fun `a process id whose start changed, or a start in the future, is decided by the start seen first`() {
        val key = "${root.resolve("doc.json")}|4120"
        val now = java.time.Instant.parse("2026-12-19T12:00:00Z")
        val start = now.minus(Duration.ofHours(1))
        // First sight, written after its start: the writer, remembered.
        assertTrue(ProxyDeliveryStatus.writerStartedAs(key, start, now.minusSeconds(5), now))
        // The same start again, the document now written "before" it (a clock step): still the writer.
        assertTrue(ProxyDeliveryStatus.writerStartedAs(key, start, start.minus(Duration.ofHours(3)), now))
        // A start in the future: the clock was stepped back after the process started.
        assertTrue(ProxyDeliveryStatus.writerStartedAs("$key-future", now.plusSeconds(60), now, now))
        // Another process holds the id now: ended.
        assertFalse(ProxyDeliveryStatus.writerStartedAs(key, start.plusSeconds(10), now, now))
        // First sight of a document written long before the holder of its id started: a reused id.
        assertFalse(ProxyDeliveryStatus.writerStartedAs("$key-old", now.minusSeconds(60), now.minus(Duration.ofHours(1)), now))
    }

    /** Another JVM holding the publish lock ([PublishLockHolderMain]); it has printed `held`. */
    private fun lockHolder(): Process {
        val (process, line) = startLockHolder(10_000)
        if (line != "held") {
            process.destroyForcibly()
            throw AssertionError("the holder process did not take the lock: $line")
        }
        return process
    }

    /** What another process sees when it tries the publish lock for [waitMs]: `held` or `busy` (it lets go at once). */
    private fun anotherProcessGets(waitMs: Long): String? {
        val (process, line) = startLockHolder(waitMs)
        process.outputStream.close()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        return line
    }

    private fun startLockHolder(waitMs: Long): Pair<Process, String?> {
        val executable = if (System.getProperty("os.name").lowercase().startsWith("windows")) "java.exe" else "java"
        val launcher = Path.of(System.getProperty("java.home"), "bin", executable)
        val classpath =
            listOf(PublishLockHolderMain::class.java, Unit::class.java)
                .map { classpathRootOf(it) }
                .distinct()
                .joinToString(java.io.File.pathSeparator)
        val process =
            ProcessBuilder(launcher.toString(), "-cp", classpath, PublishLockHolderMain::class.java.name, lock().toString(), waitMs.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        return process to process.inputStream.bufferedReader().readLine()
    }

    /** The directory or jar [type] was loaded from (the test JVM's class loaders do not all report a code source). */
    private fun classpathRootOf(type: Class<*>): String {
        val resource = type.name.replace('.', '/') + ".class"
        val url = requireNotNull(type.classLoader?.getResource(resource) ?: ClassLoader.getSystemResource(resource)) { resource }
        return when (url.protocol) {
            "jar" -> Path.of(java.net.URI(url.path.substringBefore("!/"))).toString()
            else -> Path.of(url.toURI()).toString().removeSuffix(Path.of(resource).toString()).trimEnd('/', '\\')
        }
    }

    /** Whether this JVM can take the publish lock now (it then releases it at once). */
    private fun holderLost(): Boolean =
        java.nio.channels.FileChannel.open(lock(), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE).use { channel ->
            channel.tryLock(0, 1, false)?.also { it.release() } != null
        }

    private fun ProxyDeliveryStatus.recordIdeLossWithoutRefresh() = recordIdeLoss { }

    private fun names(): List<String> =
        Files.list(sidecars()).use { entries -> entries.map { it.fileName.toString() }.filter { it.endsWith(".json") }.sorted().toList() }

    companion object {
        /** The process id of a process that has ended (portable: the running JVM's own `java -version`). */
        fun endedProcessId(): Long {
            val executable = if (System.getProperty("os.name").lowercase().startsWith("windows")) "java.exe" else "java"
            val java = Path.of(System.getProperty("java.home"), "bin", executable)
            val process =
                ProcessBuilder(java.toString(), "-version")
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "java -version did not end")
            val pid = process.pid()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false) && System.nanoTime() < deadline) Thread.sleep(10)
            return pid
        }
    }
}

/** A lock file on a file system without byte-range locks (NFS without lockd): every lock call fails with an I/O error. */
private class NoLocksChannel(
    private val delegate: java.nio.channels.FileChannel,
) : java.nio.channels.FileChannel() {
    override fun tryLock(
        position: Long,
        size: Long,
        shared: Boolean,
    ): java.nio.channels.FileLock = throw java.io.IOException("No locks available")

    override fun lock(
        position: Long,
        size: Long,
        shared: Boolean,
    ): java.nio.channels.FileLock = throw java.io.IOException("No locks available")

    override fun read(dst: java.nio.ByteBuffer): Int = delegate.read(dst)

    override fun read(
        dsts: Array<out java.nio.ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = delegate.read(dsts, offset, length)

    override fun write(src: java.nio.ByteBuffer): Int = delegate.write(src)

    override fun write(
        srcs: Array<out java.nio.ByteBuffer>,
        offset: Int,
        length: Int,
    ): Long = delegate.write(srcs, offset, length)

    override fun position(): Long = delegate.position()

    override fun position(newPosition: Long): java.nio.channels.FileChannel = apply { delegate.position(newPosition) }

    override fun size(): Long = delegate.size()

    override fun truncate(size: Long): java.nio.channels.FileChannel = apply { delegate.truncate(size) }

    override fun force(metaData: Boolean) = delegate.force(metaData)

    override fun transferTo(
        position: Long,
        count: Long,
        target: java.nio.channels.WritableByteChannel,
    ): Long = delegate.transferTo(position, count, target)

    override fun transferFrom(
        src: java.nio.channels.ReadableByteChannel,
        position: Long,
        count: Long,
    ): Long = delegate.transferFrom(src, position, count)

    override fun read(
        dst: java.nio.ByteBuffer,
        position: Long,
    ): Int = delegate.read(dst, position)

    override fun write(
        src: java.nio.ByteBuffer,
        position: Long,
    ): Int = delegate.write(src, position)

    override fun map(
        mode: MapMode,
        position: Long,
        size: Long,
    ): java.nio.MappedByteBuffer = delegate.map(mode, position, size)

    override fun implCloseChannel() = delegate.close()
}
