package me.code4me.research.spool

import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventBuilder
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Issue 12 (study hardening): the plugin opens the same spool directory from several places
 * (the spill import, the session's IPC server, the uploader, a re-activation while the previous
 * one still drains). Compaction reads the records and rewrites the log; an append by another
 * instance between the read and the rewrite was deleted. Every opener now gets one instance per
 * directory ([DurableSpool.forDirectory]), so the read-modify-write is serialized with every append.
 */
class DurableSpoolSingleInstanceTest {
    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    fun `two writers and an uploader that compacts in a loop never lose a record`() {
        val directory = Files.createTempDirectory("spool-single-instance")
        val appended = Collections.synchronizedSet(HashSet<String>())
        val acknowledged = Collections.synchronizedSet(HashSet<String>())
        val failures = Collections.synchronizedList(ArrayList<Throwable>())
        val writersDone = CountDownLatch(2)
        // All three start together: none can finish before the others run.
        val start = java.util.concurrent.CyclicBarrier(3)
        val writing = AtomicBoolean(true)
        // Compactions that removed acknowledged records while a writer was still appending.
        val compactionsWhileWriting = java.util.concurrent.atomic.AtomicInteger()

        // Each component opens the directory itself, as the plugin's call sites do. A failing call
        // is recorded and the loop goes on, so the loss is measured either way.
        val ipcWriter =
            thread("ipc-writer", failures) {
                val spool = DurableSpool.forDirectory(directory)
                val builder = builder("acp-proxy")
                start.await(30, TimeUnit.SECONDS)
                try {
                    repeat(WRITES_PER_WRITER / 3) {
                        val batch = List(3) { event(builder) }
                        recording(failures) { appended.addAll(spool.appendUniqueBatch(batch).first) }
                    }
                } finally {
                    writersDone.countDown()
                }
            }
        val importWriter =
            thread("spill-import-writer", failures) {
                val spool = DurableSpool.forDirectory(directory)
                val builder = builder("ide")
                start.await(30, TimeUnit.SECONDS)
                try {
                    repeat(WRITES_PER_WRITER) {
                        recording(failures) { appended.add(spool.append(event(builder)).eventId) }
                    }
                } finally {
                    writersDone.countDown()
                }
            }
        val uploader =
            thread("uploader", failures) {
                val spool = DurableSpool.forDirectory(directory)
                start.await(30, TimeUnit.SECONDS)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(150)
                while ((writing.get() || spool.pending(1).isNotEmpty()) && System.nanoTime() < deadline) {
                    recording(failures) {
                        val batch = spool.pending(50)
                        if (batch.isEmpty()) {
                            Thread.onSpinWait()
                        } else {
                            spool.acknowledge(batch.map { it.eventId })
                            acknowledged.addAll(batch.map { it.eventId })
                            val stillWriting = writing.get()
                            // Compact after every upload: the read-modify-write window under test.
                            spool.compact()
                            if (stillWriting) compactionsWhileWriting.incrementAndGet()
                        }
                    }
                }
            }

        assertTrue(writersDone.await(150, TimeUnit.SECONDS), "the writers did not finish")
        writing.set(false)
        ipcWriter.join(30_000)
        importWriter.join(30_000)
        uploader.join(60_000)
        assertTrue(!ipcWriter.isAlive && !importWriter.isAlive && !uploader.isAlive, "a thread is still running")

        // What a restart would see: a new instance reading the files.
        val stillPending = DurableSpool(directory).pending().map { it.eventId }.toSet()
        val lost = appended - acknowledged - stillPending
        val failed = failures.map { "${it::class.java.simpleName}: ${it.message}" }
        assertEquals(
            emptySet<String>(),
            lost,
            "${lost.size} of ${appended.size} appended records were neither uploaded nor still pending " +
                "(${failed.size} spool calls failed, e.g. ${failed.take(2)})",
        )
        assertTrue(failed.isEmpty(), "no spool call may fail: ${failed.take(3)}")
        assertEquals(WRITES_PER_WRITER / 3 * 3 + WRITES_PER_WRITER, appended.size)
        // Not vacuous: the uploader acknowledged and compacted while the writers appended.
        assertTrue(compactionsWhileWriting.get() >= 10, "only ${compactionsWhileWriting.get()} compactions overlapped the writers")
        assertEquals(appended, acknowledged + stillPending, "everything appended was uploaded or is still pending")
        assertTrue(stillPending.isEmpty(), "the uploader drained the spool: ${stillPending.size} left")
    }

    private fun recording(
        failures: MutableList<Throwable>,
        call: () -> Unit,
    ) {
        try {
            call()
        } catch (error: Exception) {
            failures += error
        }
    }

    @Test
    fun `every opener of one directory gets the same spool, also through another spelling of the path`() {
        val directory = Files.createTempDirectory("spool-same-instance")
        val first = DurableSpool.forDirectory(directory)

        assertTrue(first === DurableSpool.forDirectory(directory))
        assertTrue(first === DurableSpool.forDirectory(directory.resolve("..").resolve(directory.fileName)))
        assertEquals(directory, first.directory, "the opener's path is kept")
        val other = Files.createTempDirectory("spool-other-instance")
        assertTrue(first !== DurableSpool.forDirectory(other))
    }

    @Test
    fun `after a quarantine or an erase the directory opens fresh, and the old handle never writes into it`() {
        for (end in listOf("quarantine", "discardAll", "quarantineDirectory", "deleteDirectory")) {
            val directory = Files.createTempDirectory("spool-retired-$end")
            val builder = builder("acp-proxy")
            val old = DurableSpool.forDirectory(directory)
            val before = old.append(event(builder))

            when (end) {
                "quarantine" -> assertTrue(old.quarantine() != null)
                "discardAll" -> assertTrue(old.discardAll())
                "quarantineDirectory" -> assertTrue(DurableSpool.quarantineDirectory(directory) != null)
                "deleteDirectory" -> assertTrue(DurableSpool.deleteDirectory(directory))
            }
            assertTrue(!Files.exists(directory), end)

            // The next activation opens a new, working spool (the directory is created again).
            val fresh = DurableSpool.forDirectory(directory)
            assertTrue(fresh !== old, end)
            val after = fresh.append(event(builder))
            assertEquals(listOf(after.eventId), fresh.pending().map { it.eventId }, end)

            // The old handle fails closed: it sees nothing and cannot write into the new spool.
            assertEquals(emptyList<SpoolRecord>(), old.pending(), end)
            assertEquals(0, old.stats().pendingCount, end)
            val refused = runCatching { old.append(event(builder)) }
            assertTrue(refused.isFailure, "$end: an append through the ended handle must fail")
            assertTrue(runCatching { old.acknowledge(listOf(after.eventId)) }.isFailure, end)
            assertEquals(listOf(after.eventId), DurableSpool(directory).pending().map { it.eventId }, end)
            assertTrue(before.eventId !in fresh.eventIds(), end)
            fresh.discardAll()
        }
    }

    @Test
    fun `a directory removed behind the spool's back opens fresh`() {
        val directory = Files.createTempDirectory("spool-vanished")
        val old = DurableSpool.forDirectory(directory)
        old.append(event(builder("ide")))
        assertTrue(SpoolDirectories.deleteTree(directory))

        val fresh = DurableSpool.forDirectory(directory)

        assertTrue(fresh !== old)
        assertTrue(Files.isDirectory(directory))
        fresh.append(event(builder("ide")))
        assertEquals(1, fresh.pending().size)
        assertTrue(runCatching { old.append(event(builder("ide"))) }.isFailure, "the replaced handle fails closed")
        assertEquals(1, DurableSpool(directory).pending().size)
    }

    /**
     * Repair round 1.1: an activation that opens the directory while a sign-out moves it aside
     * must not append into the directory that is being moved: its events would end up in the
     * quarantined copy of the previous account.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun `a spool opened while its directory is quarantined writes into the new directory, never the quarantined copy`() {
        for (byPath in listOf(false, true)) {
            val directory = Files.createTempDirectory("spool-open-during-quarantine").resolve("spool")
            val builder = builder("ide")
            val old = DurableSpool.forDirectory(directory)
            old.append(event(builder))
            val moving = CountDownLatch(1)
            val release = CountDownLatch(1)
            val blockingMove: (Path, Path) -> Unit = { source, target ->
                moving.countDown()
                assertTrue(release.await(20, TimeUnit.SECONDS))
                SpoolDirectories.moveAside(source, target)
            }
            val quarantined = java.util.concurrent.atomic.AtomicReference<Path?>()
            val quarantine =
                Thread {
                    quarantined.set(
                        if (byPath) DurableSpool.quarantineDirectory(directory, move = blockingMove) else old.quarantine(blockingMove),
                    )
                }.apply { start() }
            assertTrue(moving.await(10, TimeUnit.SECONDS))
            val newEvent = event(builder)
            val opener = Thread { DurableSpool.forDirectory(directory).append(newEvent) }.apply { start() }
            opener.join(300)
            release.countDown()
            quarantine.join(10_000)
            opener.join(10_000)

            val copy = quarantined.get()
            assertTrue(copy != null && Files.isDirectory(copy), "byPath=$byPath: the old directory was moved aside")
            assertTrue(newEvent.eventId !in DurableSpool(copy!!).eventIds(), "byPath=$byPath: the new event went into the quarantined copy")
            assertEquals(listOf(newEvent.eventId), DurableSpool.forDirectory(directory).pending().map { it.eventId }, "byPath=$byPath")
        }
    }

    /**
     * Repair round 1.2: when the directory disappeared under a live spool, [DurableSpool.forDirectory]
     * must not recreate it while an operation of the old spool is still in flight (that operation
     * would then write into the new directory beside the new spool).
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun `reopening a vanished directory waits for an operation in flight on the old spool`() {
        val directory = Files.createTempDirectory("spool-vanished-in-flight").resolve("spool")
        val old = DurableSpool.forDirectory(directory)
        old.append(event(builder("ide")))
        val reopened = java.util.concurrent.atomic.AtomicReference<DurableSpool>()
        val opener: Thread
        synchronized(old) {
            // An append, an acknowledgement or a compaction of the old spool is in flight.
            assertTrue(SpoolDirectories.deleteTree(directory))
            opener = Thread { reopened.set(DurableSpool.forDirectory(directory)) }.apply { start() }
            opener.join(500)
            assertTrue(opener.isAlive, "the directory was reopened while the old spool was still writing")
            assertTrue(!Files.exists(directory), "the directory was recreated under an operation in flight")
        }
        opener.join(10_000)
        assertTrue(reopened.get() !== old)
        assertTrue(runCatching { old.append(event(builder("ide"))) }.isFailure, "the old spool must be ended")
    }

    /**
     * Repair round 1.3: the registry key must always be the real path. On macOS a temp directory
     * is reached through `/var` (a link to `/private/var`); a key taken from the unresolved path
     * when the directory vanished between its creation and its resolution gave a second live
     * spool for the same directory.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    fun `opening and deleting one directory concurrently never yields two live spools for it`() {
        val directory = Files.createTempDirectory("spool-open-delete-race").resolve("spool")
        val stop = AtomicBoolean(false)
        val deleter =
            Thread {
                while (!stop.get()) DurableSpool.deleteDirectory(directory)
            }.apply { start() }
        val opened = ArrayList<DurableSpool>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        try {
            while (System.nanoTime() < deadline) {
                runCatching { DurableSpool.forDirectory(directory) }.getOrNull()?.let { opened += it }
            }
        } finally {
            stop.set(true)
            deleter.join(10_000)
        }
        val current = DurableSpool.forDirectory(directory)
        val viaRealPath = DurableSpool.forDirectory(directory.toRealPath())
        assertTrue(current === viaRealPath, "two live spools for one directory")
        val live = opened.filter { it !== current && runCatching { it.append(event(builder("ide"))) }.isSuccess }
        assertEquals(emptyList<DurableSpool>(), live, "an older spool still writes beside the current one")
    }

    /**
     * Repair round 1.4: a stale holder of an ended spool (a late teardown) calling quarantine or
     * discardAll must not end, move or delete the newer live spool of the same path.
     */
    @Test
    fun `quarantine or discardAll through an ended handle never touches a newer spool of the same path`() {
        for (second in listOf("quarantine", "discardAll")) {
            val directory = Files.createTempDirectory("spool-stale-handle").resolve("spool")
            val builder = builder("ide")
            val old = DurableSpool.forDirectory(directory)
            assertTrue(old.quarantine() != null)
            val fresh = DurableSpool.forDirectory(directory)
            val kept = fresh.append(event(builder))

            when (second) {
                "quarantine" -> assertEquals(null, old.quarantine(), "an ended handle has nothing to quarantine")
                "discardAll" -> old.discardAll()
            }

            assertTrue(Files.isDirectory(directory), "$second: the newer spool's directory was removed")
            assertEquals(listOf(kept.eventId), fresh.pending().map { it.eventId }, second)
            fresh.append(event(builder)) // still open
        }
    }

    /**
     * Repair round 1.6: a link to a live spool's directory is not that directory. Deleting or
     * quarantining the link must leave the live spool working.
     */
    @Test
    fun `deleting or quarantining a link to a live spool leaves the spool working`() {
        for (operation in listOf("delete", "quarantine")) {
            val root = Files.createTempDirectory("spool-link")
            val real = root.resolve("spool")
            val spool = DurableSpool.forDirectory(real)
            val kept = spool.append(event(builder("ide")))
            val link = root.resolve("link")
            val linked = runCatching { Files.createSymbolicLink(link, real) }.isSuccess
            org.junit.jupiter.api.Assumptions.assumeTrue(linked, "symbolic links are not available here")

            when (operation) {
                "delete" -> DurableSpool.deleteDirectory(link)
                "quarantine" -> DurableSpool.quarantineDirectory(link)
            }

            assertTrue(Files.isDirectory(real), operation)
            assertEquals(listOf(kept.eventId), spool.pending().map { it.eventId }, "$operation ended the live spool")
            spool.append(event(builder("ide")))
        }
    }

    /**
     * Issue 17 claim 3: the status bar reads [DurableSpool.cachedStats] on the EDT. With no
     * snapshot yet it fell back to the synchronized, disk-reading `stats()`, so the EDT waited
     * for whatever held the spool (an `fsync`, a compaction) and read the whole log itself.
     */
    @Test
    fun `cachedStats never waits for the spool, and a spool the plugin opens knows its records at once`() {
        val directory = Files.createTempDirectory("spool-cold-stats")
        val builder = builder("ide")
        DurableSpool(directory).apply { repeat(3) { append(event(builder)) } }
        val cold = DurableSpool(directory) // no operation yet: no snapshot
        val result = java.util.concurrent.atomic.AtomicReference<SpoolStats>()
        val reader = Thread { result.set(cold.cachedStats()) }
        synchronized(cold) {
            // Another thread holds the spool (an fsync, a compaction) while the EDT asks.
            reader.start()
            reader.join(1_000)
            assertTrue(!reader.isAlive, "cachedStats() waited for the spool monitor: the EDT would freeze")
        }
        reader.join(5_000)

        val opened = Files.createTempDirectory("spool-warm-stats")
        DurableSpool(opened).apply { repeat(3) { append(event(builder)) } }
        assertEquals(3, DurableSpool.forDirectory(opened).cachedStats().pendingCount)
    }

    /**
     * Repair round 2 (review 5.1): a spool whose stats could not be warmed when it was opened
     * (the log unreadable for a moment) showed `0 pending` to every later opener until the
     * uploader's first pass. The next opener warms it again.
     */
    @Test
    fun `a spool opened again after a failed warm-up knows its records at once`() {
        val directory = Files.createTempDirectory("spool-rewarm").resolve("spool")
        DurableSpool(directory).apply { repeat(3) { append(event(builder("ide"))) } }
        val log = directory.resolve("spool.log")
        val locked = log.toFile().setReadable(false, false)
        org.junit.jupiter.api.Assumptions.assumeTrue(locked && !Files.isReadable(log), "file permissions cannot make the log unreadable here")
        val first =
            try {
                DurableSpool.forDirectory(directory)
            } finally {
                log.toFile().setReadable(true, false)
            }
        assertEquals(0, first.cachedStats().pendingCount, "the warm-up could not read the log")

        val again = DurableSpool.forDirectory(directory)

        assertTrue(again === first)
        assertEquals(3, again.cachedStats().pendingCount)
    }

    private fun thread(
        name: String,
        failures: MutableList<Throwable>,
        body: () -> Unit,
    ): Thread =
        Thread({
            try {
                body()
            } catch (error: Throwable) {
                failures += error
            }
        }, name).apply {
            isDaemon = true
            start()
        }

    private fun builder(emitterId: String): CanonicalEventBuilder =
        CanonicalEventBuilder(
            emitterId = emitterId,
            source = if (emitterId == "ide") EventSource.IDE else EventSource.ACP,
            normalizerVersion = "generic-v1",
            eventIdFactory = { UUID.randomUUID().toString() },
        )

    private fun event(builder: CanonicalEventBuilder): CanonicalEvent =
        builder.build(eventType = CanonicalEventTypes.TOOL_STARTED, payload = mapOf("tool" to "t"))

    private companion object {
        const val WRITES_PER_WRITER = 600

    }
}
