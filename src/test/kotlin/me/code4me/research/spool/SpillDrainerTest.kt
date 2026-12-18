package me.code4me.research.spool

import com.intellij.openapi.project.Project
import com.sun.nio.file.ExtendedOpenOption
import me.code4me.research.IdSequence
import me.code4me.research.actions.ResearchEnrollmentSettings
import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.EndedEnrollment
import me.code4me.research.bootstrap.EnrollmentDiscovery
import me.code4me.research.bootstrap.compatibility
import me.code4me.research.builder
import me.code4me.research.session.ResearchSessionManager
import me.code4me.research.session.ResearchSessionService
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.mockito.kotlin.mock
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * A file another process holds open on Windows (the proxy writing a spill file,
 * a virus scanner, the drainer's own read): it can be neither deleted, renamed
 * nor replaced, and neither can a directory holding it be deleted or renamed,
 * so the inbox survives a teardown and the spool survives a sign-out's
 * quarantine. [files] are the spill file operations with that refusal.
 */
internal class HeldSpillFile {
    @Volatile var held: Path? = null

    private fun holds(path: Path): Boolean = held?.let { file -> file == path || file.startsWith(path) } == true

    private fun refuse(path: Path): Nothing = throw FileSystemException(path.toString(), null, "being used by another process")

    val files =
        SpillInboxFiles(
            move = { source, target -> if (holds(source)) refuse(source) else Files.move(source, target, StandardCopyOption.ATOMIC_MOVE) },
            delete = { path -> if (holds(path)) refuse(path) else Files.deleteIfExists(path) },
            write = { path, content -> if (holds(path)) refuse(path) else SpoolDirectories.writeDurably(path, content) },
        )

    /** A drainer's claim (a rename) of a spill file, refused like [files] refuse it. */
    val claim: (Path, Path) -> Unit = { source, target -> files.move(source, target) }

    /** The drainers a manager builds, with the claim and the inbox operations Windows refuses here. */
    val drainers: (DurableSpool, String?) -> SpillDrainer = { spool, policyDigest ->
        SpillDrainer(spool, policyDigest, claim = claim, files = files)
    }
}

/**
 * The plugin side of the crash-safe telemetry fallback: what the proxy spilled
 * to `<spool>/inbox-<hex>/<hex>.jsonl` while the IDE could not take it is
 * imported into the durable spool under the frozen policy, attributed to the
 * session it belonged to, de-duplicated by event id, and the file is removed;
 * only the inbox the import record names is ever imported.
 */
class SpillDrainerTest {
    private lateinit var root: Path
    private lateinit var spool: DurableSpool
    private lateinit var inbox: Path
    private val ids = IdSequence("spilled")

    private val previous = SpoolEventContext("study-1", "enrollment-1", "session-old")
    private val live = SpoolEventContext("study-1", "enrollment-1", "session-live", agentRunId = "run-live")

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("research-spill")
        spool = DurableSpool(root.resolve("spool"))
        inbox = SpillDrainer.ensureInbox(spool.directory)!!
    }

    private fun event(runId: String? = "run-old"): CanonicalEvent =
        builder(emitterId = "acp-proxy:0a1b2c3d", source = EventSource.ACP, eventIds = ids)
            .build(eventType = CanonicalEventTypes.TOOL_STARTED, agentRunId = runId, payload = mapOf("session_id" to "chat-1"))

    /** One spill record, shaped like the proxy's `spill` module writes it. */
    private fun line(
        events: List<CanonicalEvent>,
        policyDigest: String? = POLICY,
        runId: String? = "run-old",
        version: String = "1",
    ): String =
        canonicalJson(
            linkedMapOf(
                "spill_version" to version,
                "schema_version" to "1",
                "emitter_id" to "acp-proxy:0a1b2c3d",
                "agent_run_id" to runId,
                "policy_digest" to policyDigest,
                "proxy_digest" to "ab".repeat(32),
                "events" to events.map { it.toCanonicalMap() },
            ),
        )

    private fun spillFile(
        name: String,
        content: String,
    ): Path = inbox.resolve(name).also { Files.writeString(it, content) }

    private fun drainer(
        claim: (Path, Path) -> Unit = { source, target -> Files.move(source, target) },
        maxFileBytes: Long = SpillDrainer.MAX_FILE_BYTES,
        maxLineBytes: Int = SpillDrainer.MAX_LINE_BYTES,
        policyDigest: String? = POLICY,
        clock: () -> Long = { System.currentTimeMillis() },
        maxLeftoverPasses: Int = SpillDrainer.MAX_LEFTOVER_PASSES,
        maxLeftoverAgeMs: Long = SpillDrainer.MAX_LEFTOVER_AGE_MS,
        delete: (Path) -> Unit = { file -> Files.deleteIfExists(file) },
        beforeAppend: (Path) -> Unit = {},
        files: SpillInboxFiles = SpillInboxFiles.SYSTEM,
    ) = SpillDrainer(
        spool,
        policyDigest,
        maxFileBytes = maxFileBytes,
        maxLineBytes = maxLineBytes,
        claim = claim,
        clock = clock,
        maxLeftoverPasses = maxLeftoverPasses,
        maxLeftoverAgeMs = maxLeftoverAgeMs,
        delete = delete,
        beforeAppend = beforeAppend,
        files = files,
    )

    private fun inboxFiles(): List<Path> = Files.list(inbox).use { it.toList() }

    private fun claimedFiles(): List<Path> = inboxFiles().filter { it.fileName.toString().endsWith(SpillDrainer.CLAIMED_SUFFIX) }

    private fun pendingSessions(): Map<String, String?> = spool.pending().associate { it.eventId to it.event.researchSessionId }

    @Test
    fun `spilled events are imported into the spool for the previous session and the file is deleted`() {
        val events = listOf(event(), event(), event())
        spillFile("0123456789abcdef.jsonl", line(events.take(2)) + "\n" + line(events.drop(2)) + "\n")

        val result = drainer().drain(previous)

        assertEquals(SpillDrainResult(files = 1, imported = 3), result)
        val pending = spool.pending()
        assertEquals(events.map { it.eventId }, pending.map { it.eventId })
        pending.forEach { record ->
            assertEquals("session-old", record.event.researchSessionId)
            assertEquals("study-1", record.event.studyId)
            assertEquals("enrollment-1", record.event.enrollmentId)
            assertEquals("run-old", record.event.agentRunId, "the event keeps the run that produced it")
        }
        assertEquals(emptyList<Path>(), Files.list(inbox).use { it.toList() }, "the imported file is removed")
    }

    @Test
    fun `an event the spool already holds is not stored twice`() {
        val delivered = event()
        val spilledOnly = event()
        // Delivered through the IPC endpoint before it went away, then spilled too.
        spool.append(previous.bind(delivered))
        spillFile("a.jsonl", line(listOf(delivered, spilledOnly)) + "\n" + line(listOf(spilledOnly)) + "\n")

        val result = drainer().drain(previous)

        assertEquals(1, result.imported)
        assertEquals(2, result.duplicates)
        assertEquals(listOf(delivered.eventId, spilledOnly.eventId), spool.pending().map { it.eventId })
        assertEquals(0, drainer().drain(previous).imported, "nothing is left to import")
    }

    @Test
    fun `a truncated last line is ignored and malformed lines are counted`() {
        val first = event()
        val crlf = event()
        val afterGarbage = event()
        val cutShort = event()
        val content =
            line(listOf(first)) + "\n" +
                "not json at all\n" +
                line(listOf(event()), version = "9") + "\n" +
                "{\"events\":[]}\n" +
                line(listOf(crlf)) + "\r\n" +
                "\n" +
                line(listOf(afterGarbage)) + "\n" +
                line(listOf(cutShort)).dropLast(7)
        spillFile("b.jsonl", content)

        val result = drainer().drain(previous)

        assertEquals(3, result.imported)
        assertEquals(3, result.malformedLines)
        assertEquals(1, result.truncatedLines)
        assertEquals(listOf(first.eventId, crlf.eventId, afterGarbage.eventId), spool.pending().map { it.eventId })
    }

    @Test
    fun `a line longer than the limit is refused`() {
        val small = event()
        val large = event()
        val smallLine = line(listOf(small))
        spillFile("c.jsonl", smallLine + "\n" + line(listOf(large, event(), event())) + "\n")

        val result = drainer(maxLineBytes = smallLine.length + 1).drain(previous)

        assertEquals(1, result.imported)
        assertEquals(1, result.malformedLines)
        assertEquals(listOf(small.eventId), spool.pending().map { it.eventId })
    }

    @Test
    fun `only the bytes up to the file cap are read`() {
        val kept = event()
        val keptLine = line(listOf(kept)) + "\n"
        spillFile("d.jsonl", keptLine + line(listOf(event())) + "\n")

        val result = drainer(maxFileBytes = keptLine.length + 10L).drain(previous)

        assertEquals(1, result.imported)
        assertEquals(1, result.truncatedLines)
        assertEquals(listOf(kept.eventId), spool.pending().map { it.eventId })
    }

    @Test
    fun `events collected under another telemetry policy are discarded`() {
        val other = event()
        val none = event()
        val prefixed = event()
        spillFile(
            "e.jsonl",
            line(listOf(other), policyDigest = "f".repeat(64)) + "\n" +
                line(listOf(none), policyDigest = null) + "\n" +
                line(listOf(prefixed), policyDigest = "sha256:$POLICY") + "\n",
        )

        val result = drainer().drain(previous)

        assertEquals(2, result.discarded)
        assertEquals(listOf(prefixed.eventId), spool.pending().map { it.eventId })
        assertFalse(Files.list(inbox).use { it.findAny().isPresent }, "a discarded file is removed too")
    }

    @Test
    fun `without a frozen policy digest nothing is imported`() {
        spillFile("f.jsonl", line(listOf(event())) + "\n")

        val result = drainer(policyDigest = null).drain(previous)

        assertEquals(1, result.discarded)
        assertTrue(spool.pending().isEmpty())
    }

    @Test
    fun `without a session to attribute them to, spilled events are discarded rather than given to a new session`() {
        spillFile("g.jsonl", line(listOf(event())) + "\n")

        val result = drainer().drain(previous = null, current = live)

        assertEquals(1, result.discarded)
        assertTrue(spool.pending().isEmpty())
    }

    @Test
    fun `a line of the live run joins the live session and other runs keep the previous session`() {
        val ofLiveRun = event(runId = "run-live")
        val ofOldRun = event(runId = "run-old")
        spillFile("h.jsonl", line(listOf(ofLiveRun), runId = "run-live") + "\n" + line(listOf(ofOldRun), runId = "run-old") + "\n")

        val result = drainer().drain(previous, current = live)

        assertEquals(2, result.imported)
        assertEquals(mapOf(ofLiveRun.eventId to "session-live", ofOldRun.eventId to "session-old"), pendingSessions())
        assertEquals("run-live", spool.pending().first { it.eventId == ofLiveRun.eventId }.event.agentRunId)
    }

    @Test
    fun `a file a running proxy holds open is skipped and imported on a later pass`() {
        val held = spillFile("i.jsonl", line(listOf(event())) + "\n")
        var locked = true
        val claim: (Path, Path) -> Unit = { source, target ->
            // Windows: a file another process has open without delete sharing cannot be renamed.
            if (locked) throw java.nio.file.FileSystemException(source.toString(), null, "being used by another process")
            Files.move(source, target)
        }
        val drainer = drainer(claim = claim)

        val first = drainer.drain(previous)

        assertEquals(SpillDrainResult(skippedFiles = 1), first)
        assertTrue(Files.exists(held), "left in place for the next pass")
        assertTrue(spool.pending().isEmpty())

        locked = false
        val second = drainer.drain(previous)

        assertEquals(1, second.imported)
        assertFalse(Files.exists(held))
    }

    @Test
    fun `a claimed file a crashed pass left behind is imported again without duplicates`() {
        val stored = event()
        val missing = event()
        spool.append(previous.bind(stored))
        spillFile("j.jsonl.0f0f0f0f-0000-0000-0000-000000000000${SpillDrainer.CLAIMED_SUFFIX}", line(listOf(stored, missing)) + "\n")

        val result = drainer().drain(previous)

        assertEquals(1, result.imported)
        assertEquals(1, result.duplicates)
        assertEquals(listOf(stored.eventId, missing.eventId), spool.pending().map { it.eventId })
        assertFalse(Files.list(inbox).use { it.findAny().isPresent })
    }

    @Test
    fun `a failing append keeps the claimed file for the next pass`() {
        spillFile("k.jsonl", line(listOf(event())) + "\n")
        // The spool cannot take appends: its log path is a directory.
        Files.createDirectories(spool.directory.resolve("spool.log"))

        val result = drainer().drain(previous)

        assertEquals(0, result.imported)
        val left = Files.list(inbox).use { it.toList() }
        assertEquals(1, left.size)
        assertTrue(left.single().fileName.toString().endsWith(SpillDrainer.CLAIMED_SUFFIX))
    }

    @Test
    fun `a pass over a missing inbox or other files does nothing and never throws`() {
        Files.writeString(inbox.resolve("notes.txt"), "not a spill file")
        assertTrue(drainer().drain(previous).isEmpty)
        assertTrue(Files.exists(inbox.resolve("notes.txt")))

        SpillDrainer.revokeImportability(spool.directory)
        SpillDrainer.removeGarbage(spool.directory)
        assertTrue(drainer().drain(previous).isEmpty)
    }

    /** The inbox name the import record holds, read the way a reader outside the drainer would. */
    private fun recordedName(): Any? =
        (parseCanonicalJson(Files.readString(spool.directory.resolve(SpillDrainer.RECORD_FILE))) as Map<*, *>)["inbox"]

    private fun inboxEntries(): List<String> =
        Files.list(spool.directory).use { stream -> stream.map { it.fileName.toString() }.filter { it.startsWith("inbox") }.sorted().toList() }

    @Test
    fun `the inbox is created inside the spool directory and recorded, and revoking makes it garbage`() {
        // A fresh name per inbox (`inbox-<16 hex>`), directly inside the spool directory.
        assertEquals(spool.directory, inbox.parent)
        assertTrue(Regex("inbox-[0-9a-f]{16}").matches(inbox.fileName.toString()), inbox.fileName.toString())
        assertEquals(inbox.fileName.toString(), recordedName(), "the record names it")
        assertEquals(inbox, SpillDrainer.importableInboxOf(spool.directory), "the one importable inbox")
        assertTrue(Files.isDirectory(inbox))

        // The next activation that may collect: a fresh inbox is recorded, the previous one is garbage.
        val next = SpillDrainer.ensureInbox(spool.directory)!!
        assertNotEquals(inbox, next, "under a fresh name, which no proxy started before knows")
        assertEquals(next.fileName.toString(), recordedName())
        assertEquals(listOf(next.fileName.toString()), inboxEntries(), "the previous inbox was deleted")
        Files.writeString(next.resolve("l.jsonl"), line(listOf(event())) + "\n")

        assertEquals(SpillRevocation.REMOVED, SpillDrainer.revokeImportability(spool.directory))

        assertFalse(Files.exists(spool.directory.resolve(SpillDrainer.RECORD_FILE)), "no record is left")
        assertNull(SpillDrainer.importableInboxOf(spool.directory))
        assertTrue(SpillDrainer.removeGarbage(spool.directory))
        assertEquals(emptyList<String>(), inboxEntries(), "nothing of the inbox is left")
    }

    @Test
    fun `an inbox entry that is not a plain directory is garbage, and a record naming one imports nothing`() {
        SpillDrainer.revokeImportability(spool.directory)
        val file = Files.writeString(spool.directory.resolve(SpillDrainer.INBOX_DIRECTORY), "x", StandardOpenOption.CREATE)

        val fresh = SpillDrainer.ensureInbox(spool.directory)
        assertNotNull(fresh, "a fresh inbox is created beside it")
        assertFalse(Files.exists(file), "and the entry that is not one is deleted as garbage")

        // A record naming an inbox that is a file, not a directory.
        SpillDrainer.removeGarbage(spool.directory)
        Files.delete(fresh!!)
        Files.writeString(fresh, line(listOf(event())) + "\n")
        assertNull(SpillDrainer.importableInboxOf(spool.directory))
        assertTrue(drainer().drain(previous).isEmpty)
        assertTrue(spool.pending().isEmpty())
    }

    /**
     * A research manager of this project that never activated (the IDE just
     * restarted), whose context spool for `enrollment-1` is [spoolDirectory].
     */
    private fun idleManager(spoolDirectory: Path): ResearchSessionManager =
        ResearchSessionManager(
            projectKey = "project-spill",
            transport = BootstrapTransport { _, _ -> BootstrapTransportResult.Failure("offline", retryable = true) },
            compatibility = compatibility(),
            spoolProvider = { key -> DurableSpool(root.resolve("unexpected-open-$key".replace(':', '-'))) },
            spoolDirectoryProvider = { key ->
                if (key.startsWith("enrollment-1::")) spoolDirectory else root.resolve("other-enrollment")
            },
        )

    /** The research service of that project, as the IDE builds it after a restart (no manager yet). */
    private fun serviceAfterRestart(manager: ResearchSessionManager): ResearchSessionService =
        ResearchSessionService(
            mock<Project>(),
            discoveryOverride = { EnrollmentDiscovery.Active("enrollment-1") },
            managerFactoryOverride = { manager },
            enrollmentSettingsOverride = ResearchEnrollmentSettings().also { it.setEnrollmentId("enrollment-1") },
        )

    @Test
    fun `an erase deletes the inbox with the spool and an account switch revokes it before moving the spool aside`() {
        // Through the real service and manager paths, for a context no manager
        // activated since the IDE restarted: the paths that used to leave the inbox.
        spillFile("m.jsonl", line(listOf(event())) + "\n")

        serviceAfterRestart(idleManager(spool.directory)).onLogout()

        assertFalse(Files.exists(inbox), "gone from where the next activation drains")
        val quarantined =
            Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().startsWith("spool-quarantine-") }.toList()
            }
        assertEquals(1, quarantined.size, "the spool is moved aside, like the spool of an activated context")
        assertNull(SpillDrainer.importableInboxOf(quarantined.single()), "with no importable inbox")
        assertFalse(
            Files.list(quarantined.single()).use { stream -> stream.anyMatch { it.fileName.toString().startsWith("inbox") } },
            "the inbox was deleted before the move",
        )
        assertTrue(Files.exists(quarantined.single().resolve(SpillDrainer.TOMBSTONE_FILE)), "the tombstone moved aside with the spool")
        assertFalse(Files.exists(spool.directory.resolve(SpillDrainer.TOMBSTONE_FILE)), "and is not left where the next activation reads")

        val erased = DurableSpool(root.resolve("spool-erased"))
        val erasedInbox = SpillDrainer.ensureInbox(erased.directory)!!
        Files.writeString(erasedInbox.resolve("n.jsonl"), line(listOf(event())) + "\n")

        assertTrue(serviceAfterRestart(idleManager(erased.directory)).onErase())

        assertFalse(Files.exists(erasedInbox))
        assertFalse(
            Files.list(root).use { stream -> stream.anyMatch { it.fileName.toString().startsWith("spool-erased") } },
            "neither the spool nor a quarantined copy of it is left",
        )
        assertFalse(Files.exists(root.resolve("other-enrollment")), "no other context is touched or created")
        assertFalse(
            Files.list(root).use { stream -> stream.anyMatch { it.fileName.toString().startsWith("unexpected-open") } },
            "the spool is reached by path, never opened (and so created) for a teardown",
        )
    }

    @Test
    fun `an erase deletes this context's spools of every enrollment the server attributes to the account, never another's`() {
        // The participant withdrew from enrollment-1 and joined enrollment-2; enrollment-x
        // is another account's, left in this project's context.
        val directories =
            mapOf(
                "enrollment-1" to root.resolve("spool-withdrawn"),
                "enrollment-2" to root.resolve("spool-current"),
                "enrollment-x" to root.resolve("spool-another-account"),
            )
        val spills =
            directories.mapValues { (_, directory) ->
                Files.createDirectories(directory)
                Files.writeString(directory.resolve("spool.log"), "{}\n")
                SpillDrainer.ensureInbox(directory)!!.resolve("0123456789abcdef.jsonl").also { Files.writeString(it, "spilled\n") }
            }
        val movedAside = Files.createDirectories(root.resolve("spool-withdrawn-quarantine-5"))
        Files.writeString(movedAside.resolve("spool.log"), "{}\n")
        val manager =
            ResearchSessionManager(
                projectKey = "project-spill",
                transport = BootstrapTransport { _, _ -> BootstrapTransportResult.Failure("offline", retryable = true) },
                compatibility = compatibility(),
                spoolProvider = { key -> DurableSpool(root.resolve("unexpected-open-$key".replace(':', '-'))) },
                spoolDirectoryProvider = { key -> directories.getValue(key.substringBefore("::")) },
            )
        val settings = ResearchEnrollmentSettings().also { it.setEnrollmentId("enrollment-1") }
        val service =
            ResearchSessionService(
                mock<Project>(),
                discoveryOverride = {
                    EnrollmentDiscovery.Active("enrollment-2", listOf(EndedEnrollment("enrollment-1", "Earlier study")))
                },
                managerFactoryOverride = { manager },
                enrollmentSettingsOverride = settings,
            )
        service.reconcileFromServer()
        assertEquals("enrollment-2", settings.enrollmentId(), "the hint now names only the active enrollment")

        assertTrue(service.onErase())

        assertFalse(Files.exists(directories.getValue("enrollment-2")), "the named enrollment's spool, as before")
        assertFalse(Files.exists(directories.getValue("enrollment-1")), "the withdrawn enrollment's spool and inbox too")
        assertFalse(Files.exists(spills.getValue("enrollment-1")))
        assertFalse(Files.exists(movedAside), "and the copy a sign-out moved aside")
        assertTrue(Files.exists(spills.getValue("enrollment-x")), "never another account's")
        assertTrue(Files.exists(directories.getValue("enrollment-x").resolve("spool.log")))
    }

    // ------------------------------------------------------------------
    // A claimed file that is still being written (macOS/Linux: the rename
    // succeeds while a proxy holds a descriptor it opened before the claim)
    // ------------------------------------------------------------------

    @Test
    fun `a write that lands after the read keeps the claimed file and the next pass imports only it`() {
        val first = event()
        val late = event()
        spillFile("o.jsonl", line(listOf(first)) + "\n")
        var wrote = false
        val drainer =
            drainer(beforeAppend = { claimed ->
                if (!wrote) {
                    wrote = true
                    // The proxy opened the file before the claim; its write lands after the read.
                    Files.writeString(claimed, line(listOf(late)) + "\n", StandardOpenOption.APPEND)
                }
            })

        val firstPass = drainer.drain(previous)

        assertEquals(1, firstPass.imported)
        assertEquals(1, firstPass.leftoverFiles)
        assertEquals(1, claimedFiles().size, "kept: deleting it would lose the late write")

        // The uploader delivers and compacts after every upload, so the spool no
        // longer holds the first event: only the ledger prevents a re-import. A
        // new drainer (the next activation) reads the persisted ledger.
        spool.acknowledge(listOf(first.eventId))
        spool.compact()
        val secondPass = drainer().drain(previous)

        assertEquals(1, secondPass.imported)
        assertEquals(0, secondPass.duplicates, "only what follows the imported lines is read")
        assertEquals(listOf(late.eventId), spool.pending().map { it.eventId })
        assertEquals(emptyList<Path>(), inboxFiles(), "the file and the emptied ledger are removed")
    }

    @Test
    fun `an unterminated last line is kept until its writer finishes it`() {
        val complete = event()
        val unfinished = event()
        val unfinishedLine = line(listOf(unfinished)) + "\n"
        spillFile("p.jsonl", line(listOf(complete)) + "\n" + unfinishedLine.take(40))
        val drainer = drainer()

        val firstPass = drainer.drain(previous)

        assertEquals(1, firstPass.imported)
        assertEquals(1, firstPass.truncatedLines)
        assertEquals(1, firstPass.leftoverFiles)
        Files.writeString(claimedFiles().single(), unfinishedLine.drop(40), StandardOpenOption.APPEND)

        val secondPass = drainer.drain(previous)

        assertEquals(1, secondPass.imported)
        assertEquals(0, secondPass.duplicates)
        assertEquals(listOf(complete.eventId, unfinished.eventId), spool.pending().map { it.eventId })
        assertEquals(emptyList<Path>(), inboxFiles())
    }

    @Test
    fun `a leftover is kept for a bounded number of passes, then deleted and counted`() {
        spillFile("q.jsonl", line(listOf(event())) + "\n" + "{\"spill_version\":\"1\"")
        val drainer = drainer(maxLeftoverPasses = 2)

        repeat(2) { pass -> assertEquals(1, drainer.drain(previous).leftoverFiles, "pass ${pass + 1}") }
        val last = drainer.drain(previous)

        assertEquals(0, last.leftoverFiles)
        assertEquals(1, last.abandonedFiles)
        assertEquals(emptyList<Path>(), inboxFiles())
        assertEquals(1, spool.pending().size, "the complete line was imported once")
    }

    @Test
    fun `a leftover older than the age limit is deleted and counted`() {
        val now = AtomicLong(1_000L)
        spillFile("r.jsonl", line(listOf(event())) + "\n" + "{\"spill_version\":")
        val drainer = drainer(clock = { now.get() }, maxLeftoverAgeMs = 60_000L)

        assertEquals(1, drainer.drain(previous).leftoverFiles)
        now.addAndGet(60_000L)
        val late = drainer.drain(previous)

        assertEquals(1, late.abandonedFiles)
        assertEquals(emptyList<Path>(), inboxFiles())
    }

    // ------------------------------------------------------------------
    // Import at most once
    // ------------------------------------------------------------------

    @Test
    fun `an imported file that cannot be deleted is never imported again, even after the spool was compacted`() {
        val spilled = event()
        spillFile("s.jsonl", line(listOf(spilled)) + "\n")
        val held: (Path) -> Unit = { file -> throw FileSystemException(file.toString(), null, "being used by another process") }
        val drainer = drainer(delete = held, maxLeftoverPasses = 3)

        assertEquals(1, drainer.drain(previous).imported)
        // Uploaded, acknowledged and compacted away: the spool no longer knows the id.
        spool.acknowledge(listOf(spilled.eventId))
        spool.compact()
        val later = (1..4).map { drainer.drain(previous) }

        assertEquals(listOf(0, 0, 0, 0), later.map { it.imported }, "never imported (and so never uploaded) again")
        assertEquals(1, later.sumOf { it.abandonedFiles }, "the deletion is given up after its limit, once")
        assertTrue(later.last().isEmpty, "an abandoned file is no longer touched")
        assertEquals(0, drainer(delete = held).drain(previous).imported, "the next activation reads the same ledger")
        assertTrue(spool.pending().isEmpty())

        // The ledger goes with the inbox.
        SpillDrainer.revokeImportability(spool.directory)
        assertTrue(SpillDrainer.removeGarbage(spool.directory))
        assertFalse(Files.exists(inbox.resolve(SpillDrainer.LEDGER_FILE)))
    }

    // ------------------------------------------------------------------
    // Teardown racing a drain
    // ------------------------------------------------------------------

    @Test
    fun `a teardown during a pass waits for no pass and fences the append of a file it already read`() {
        spillFile("t.jsonl", line(listOf(event(), event())) + "\n")
        val read = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drainer =
            drainer(beforeAppend = {
                read.countDown()
                release.await(10, TimeUnit.SECONDS)
            })
        val result = AtomicReference<SpillDrainResult>()
        val pass = Thread { result.set(drainer.drain(previous)) }.apply { start() }
        assertTrue(read.await(10, TimeUnit.SECONDS), "the pass read the file")

        // A teardown (a stop, a block) lands while the pass holds what it read.
        val teardown = Thread { drainer.close() }.apply { start() }
        teardown.join(10_000)
        assertFalse(teardown.isAlive, "the close does not wait for the pass")
        release.countDown()
        pass.join(10_000)

        assertEquals(0, result.get().imported)
        assertTrue(spool.pending().isEmpty(), "nothing is appended after the close")
        assertTrue(drainer.drain(previous).isEmpty, "a closed drainer never imports again")
    }

    // ------------------------------------------------------------------
    // The import record: an allow-list of one inbox
    // ------------------------------------------------------------------

    /** A drainer that fails the test if it ever claims (and so reads) a spill file. */
    private fun neverReadingDrainer(files: SpillInboxFiles = SpillInboxFiles.SYSTEM): SpillDrainer =
        drainer(claim = { source, _ -> throw AssertionError("read a spill file it may not import: ${source.fileName}") }, files = files)

    @Test
    fun `without a record nothing is imported and every inbox is garbage, deleted without being read`() {
        val spilled = spillFile("0101010101010101.jsonl", line(listOf(event())) + "\n")
        Files.delete(spool.directory.resolve(SpillDrainer.RECORD_FILE))

        val result = neverReadingDrainer().drain(previous)

        assertTrue(result.isEmpty, result.toString())
        assertTrue(spool.pending().isEmpty())
        assertFalse(Files.exists(spilled))
        assertEquals(emptyList<String>(), inboxEntries())
    }

    @Test
    fun `a corrupt or mismatching record imports nothing`() {
        val records =
            listOf(
                "not json at all",
                "{\"record_version\":\"1\"",
                canonicalJson(linkedMapOf("inbox" to inbox.fileName.toString(), "record_version" to "2")),
                canonicalJson(linkedMapOf("inbox" to inbox.fileName.toString())),
                canonicalJson(linkedMapOf("inbox" to null, "record_version" to "1")),
                canonicalJson(linkedMapOf("inbox" to 7L, "record_version" to "1")),
                canonicalJson(linkedMapOf("inbox" to "../${inbox.fileName}", "record_version" to "1")),
                canonicalJson(linkedMapOf("inbox" to "inbox", "record_version" to "1")),
                canonicalJson(linkedMapOf("inbox" to "inbox-0000000000000000", "record_version" to "1")),
                canonicalJson(listOf(inbox.fileName.toString())),
            )
        records.forEachIndexed { index, record ->
            val live = SpillDrainer.ensureInbox(spool.directory)!!
            val spilled = live.resolve("0202020202020202.jsonl").also { Files.writeString(it, line(listOf(event())) + "\n") }
            Files.writeString(spool.directory.resolve(SpillDrainer.RECORD_FILE), record)

            assertNull(SpillDrainer.importableInboxOf(spool.directory), "record $index")
            assertTrue(neverReadingDrainer().drain(previous).isEmpty, "record $index")
            assertFalse(Files.exists(spilled), "record $index: the unrecorded inbox is garbage")
        }
        // A record that is a directory, not a file.
        val live = SpillDrainer.ensureInbox(spool.directory)!!
        Files.writeString(live.resolve("0303030303030303.jsonl"), line(listOf(event())) + "\n")
        Files.delete(spool.directory.resolve(SpillDrainer.RECORD_FILE))
        Files.createDirectory(spool.directory.resolve(SpillDrainer.RECORD_FILE))
        assertTrue(neverReadingDrainer().drain(previous).isEmpty, "a record that is a directory")
        assertTrue(spool.pending().isEmpty(), "nothing of any of them was imported")
    }

    @Test
    fun `a record that cannot be deleted is overwritten to name no inbox, which a restart honours`() {
        spillFile("0404040404040404.jsonl", line(listOf(event())) + "\n")
        // Windows refuses to delete the record while another process (a virus scanner) reads it.
        val record = spool.directory.resolve(SpillDrainer.RECORD_FILE)
        val refusingDelete =
            SpillInboxFiles(delete = { path ->
                if (path == record) throw FileSystemException(path.toString(), null, "being used by another process")
                Files.deleteIfExists(path)
            })

        assertEquals(SpillRevocation.OVERWRITTEN, SpillDrainer.revokeImportability(spool.directory, refusingDelete, retryDelaysMs = listOf(1L, 1L)))

        assertTrue(Files.exists(record), "still there")
        assertNull(recordedName(), "but it names no inbox")
        // A new drainer (an IDE restart reads only what is on disk) imports nothing.
        assertTrue(neverReadingDrainer().drain(previous).isEmpty)
        assertTrue(spool.pending().isEmpty())
        assertEquals(emptyList<String>(), inboxEntries())
    }

    @Test
    fun `a record that can be neither deleted nor overwritten is refused for the rest of this IDE run`() {
        val held = HeldSpillFile()
        val before = event()
        spillFile("0505050505050505.jsonl", line(listOf(before)) + "\n")
        val record = spool.directory.resolve(SpillDrainer.RECORD_FILE)
        held.held = record

        assertEquals(SpillRevocation.DENIED_IN_MEMORY, SpillDrainer.revokeImportability(spool.directory, held.files, retryDelaysMs = listOf(1L)))

        assertEquals(inbox.fileName.toString(), recordedName(), "on disk the record still names the inbox")
        assertNull(SpillDrainer.importableInboxOf(spool.directory), "refused in memory")
        assertTrue(neverReadingDrainer(held.files).drain(previous).isEmpty, "a new drainer in this run imports nothing")
        assertTrue(spool.pending().isEmpty())
        assertFalse(Files.exists(inbox), "and the inbox is garbage")

        // Collection is allowed again: a fresh inbox is recorded and only that one is imported.
        held.held = null
        val fresh = SpillDrainer.ensureInbox(spool.directory)!!
        val after = event()
        Files.writeString(fresh.resolve("0606060606060606.jsonl"), line(listOf(after)) + "\n")
        assertEquals(1, drainer().drain(previous).imported)
        assertEquals(listOf(after.eventId), spool.pending().map { it.eventId })
    }

    /**
     * What an IDE restart sees of the spool directory: only the files on disk.
     * The in-memory refusal is per spool directory and this process, so a copy
     * of the directory under another path stands in for the restarted IDE.
     */
    private fun afterRestart(): DurableSpool {
        val copy = root.resolve("restarted-${System.nanoTime()}")
        Files.walk(spool.directory).use { paths ->
            paths.forEach { path -> Files.copy(path, copy.resolve(spool.directory.relativize(path).toString())) }
        }
        return DurableSpool(copy)
    }

    private fun tombstone(): Path = spool.directory.resolve(SpillDrainer.TOMBSTONE_FILE)

    @Test
    fun `a record that can be neither deleted nor overwritten imports nothing after a restart either`() {
        val held = HeldSpillFile()
        spillFile("0707070707070707.jsonl", line(listOf(event())) + "\n")
        held.held = spool.directory.resolve(SpillDrainer.RECORD_FILE)

        assertEquals(SpillRevocation.DENIED_IN_MEMORY, SpillDrainer.revokeImportability(spool.directory, held.files, retryDelaysMs = listOf(1L)))

        assertEquals(inbox.fileName.toString(), recordedName(), "on disk the record still names the inbox")
        assertTrue(Files.isRegularFile(tombstone()), "a tombstone, which the held record cannot prevent")
        val restarted = afterRestart()
        assertNull(SpillDrainer.importableInboxOf(restarted.directory), "refused by the tombstone alone")
        val never = SpillDrainer(restarted, POLICY, claim = { source, _ -> throw AssertionError("read ${source.fileName}") })
        assertTrue(never.drain(previous).isEmpty)
        assertTrue(restarted.pending().isEmpty(), "nothing imported after the restart")
    }

    /**
     * A real sharing violation instead of an injected one: another handle holds the import record
     * open the way CPython or a virus scanner does (without delete sharing, then without write
     * sharing either) while importability is revoked. Whatever the revocation manages on this
     * machine, nothing is importable, in this IDE run or after a restart.
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `a record another handle really holds open is never importable after a revocation on Windows`() {
        val sharings =
            listOf(
                setOf(StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE),
                setOf(StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_DELETE, ExtendedOpenOption.NOSHARE_WRITE),
            )
        for (sharing in sharings) {
            val live = SpillDrainer.ensureInbox(spool.directory)
            assertNotNull(live, "$sharing: a fresh inbox is recorded once nothing holds the record")
            Files.writeString(live!!.resolve("0909090909090909.jsonl"), line(listOf(event())) + "\n")
            val record = spool.directory.resolve(SpillDrainer.RECORD_FILE)

            val outcome =
                Files.newByteChannel(record, sharing).use {
                    val revoked = SpillDrainer.revokeImportability(spool.directory, retryDelaysMs = listOf(1L, 1L))
                    assertNull(SpillDrainer.importableInboxOf(spool.directory), "$sharing: refused while held ($revoked)")
                    assertNull(SpillDrainer.importableInboxOf(afterRestart().directory), "$sharing: refused after a restart ($revoked)")
                    revoked
                }

            assertNotEquals(SpillRevocation.REMOVED, outcome, "$sharing: Windows refuses to delete a held record")
            assertTrue(neverReadingDrainer().drain(previous).isEmpty, "$sharing: nothing is imported once it is released")
            assertTrue(spool.pending().isEmpty())
        }
    }

    @Test
    fun `the tombstone is removed only after a fresh inbox is recorded`() {
        val held = HeldSpillFile()
        held.held = spool.directory.resolve(SpillDrainer.RECORD_FILE)
        SpillDrainer.revokeImportability(spool.directory, held.files, retryDelaysMs = listOf(1L))

        // The record still cannot be written: no fresh inbox, and the tombstone stays.
        assertNull(SpillDrainer.ensureInbox(spool.directory, held.files))
        assertTrue(Files.exists(tombstone()))
        assertEquals(inbox.fileName.toString(), recordedName())
        assertNull(SpillDrainer.importableInboxOf(afterRestart().directory), "still refused after a restart")

        // The record is written but the tombstone cannot be removed: still no inbox, still refused.
        held.held = null
        val keepingTombstone =
            SpillInboxFiles(delete = { path ->
                if (path == tombstone()) throw FileSystemException(path.toString(), null, "being used by another process")
                Files.deleteIfExists(path)
            })
        assertNull(SpillDrainer.ensureInbox(spool.directory, keepingTombstone))
        assertTrue(Files.exists(tombstone()))
        assertNull(SpillDrainer.importableInboxOf(spool.directory))
        assertNull(SpillDrainer.importableInboxOf(afterRestart().directory))

        // Recorded and the tombstone removed: the fresh inbox, and only it, is importable, after a restart too.
        val fresh = SpillDrainer.ensureInbox(spool.directory)!!
        assertNotEquals(inbox, fresh)
        assertEquals(fresh.fileName.toString(), recordedName())
        assertFalse(Files.exists(tombstone()))
        assertEquals(fresh, SpillDrainer.importableInboxOf(spool.directory))
        val restarted = afterRestart()
        assertEquals(restarted.directory.resolve(fresh.fileName.toString()), SpillDrainer.importableInboxOf(restarted.directory))
    }

    @Test
    fun `a tombstone that cannot be created still leaves the in-memory refusal`() {
        val held = HeldSpillFile()
        spillFile("0808080808080808.jsonl", line(listOf(event())) + "\n")
        held.held = spool.directory.resolve(SpillDrainer.RECORD_FILE)
        val noTombstone =
            SpillInboxFiles(
                move = held.files.move,
                delete = held.files.delete,
                write = held.files.write,
                createNew = { path -> throw FileSystemException(path.toString(), null, "access denied") },
            )

        assertEquals(SpillRevocation.DENIED_IN_MEMORY, SpillDrainer.revokeImportability(spool.directory, noTombstone, retryDelaysMs = listOf(1L)))

        assertFalse(Files.exists(tombstone()))
        assertNull(SpillDrainer.importableInboxOf(spool.directory), "refused in memory")
        assertTrue(neverReadingDrainer(noTombstone).drain(previous).isEmpty)
        assertTrue(spool.pending().isEmpty())
    }

    @Test
    fun `an activation a revocation overtook records no inbox`() {
        val epoch = SpillDrainer.revocationEpoch(spool.directory)
        SpillDrainer.revokeImportability(spool.directory)

        assertNull(SpillDrainer.ensureInbox(spool.directory, revocationEpoch = epoch))
        assertNull(SpillDrainer.importableInboxOf(spool.directory), "nothing recorded")
        assertNotNull(SpillDrainer.ensureInbox(spool.directory, revocationEpoch = SpillDrainer.revocationEpoch(spool.directory)))
    }

    // ------------------------------------------------------------------
    // A teardown Windows cannot complete (a file held open)
    // ------------------------------------------------------------------

    @Test
    fun `an inbox a revocation cannot delete is never imported nor read, after a restart too, and deleted once released`() {
        val held = HeldSpillFile()
        val before = event()
        val chat = spillFile("0123456789abcdef.jsonl", line(listOf(before)) + "\n")
        held.held = chat

        assertEquals(SpillRevocation.REMOVED, SpillDrainer.revokeImportability(spool.directory, held.files))
        assertFalse(SpillDrainer.removeGarbage(spool.directory, held.files), "the held file keeps the inbox")
        assertTrue(Files.exists(chat))
        assertNull(SpillDrainer.importableInboxOf(spool.directory), "no longer importable")

        // Proxies started before the end only know this inbox and keep spilling into it.
        val during = event()
        val late = spillFile("fedcba9876543210.jsonl", line(listOf(during)) + "\n")
        // An IDE restart: a new drainer, nothing kept in memory, only the files on disk.
        val afterRestart = neverReadingDrainer(held.files).drain(previous)

        assertEquals(0, afterRestart.imported)
        assertTrue(spool.pending().isEmpty(), "nothing spilled before or after the end is imported")
        assertFalse(Files.exists(late), "what later appears in it is deleted, never read")
        assertTrue(Files.exists(chat), "still held")

        // Collection is allowed again while the old inbox is still held.
        val fresh = SpillDrainer.ensureInbox(spool.directory, held.files)
        assertNotNull(fresh)
        assertNotEquals(inbox, fresh, "a fresh inbox the old proxies do not know")
        assertEquals(fresh, SpillDrainer.importableInboxOf(spool.directory))

        // Released: the next pass deletes it, and still imports nothing of it.
        held.held = null
        drainer(files = held.files).drain(previous)
        assertFalse(Files.exists(inbox))
        assertTrue(spool.pending().isEmpty())
    }

    @Test
    fun `a drainer of a rebuilt manager appends nothing once importability was revoked between its read and its append`() {
        // A manager the service replaced is not closed by the one that ends collection;
        // only the record, checked under the revocation's lock, keeps it out.
        spillFile("v.jsonl", line(listOf(event(), event())) + "\n")
        val stale =
            drainer(beforeAppend = {
                assertEquals(SpillRevocation.REMOVED, SpillDrainer.revokeImportability(spool.directory))
            })

        val result = stale.drain(previous)

        assertEquals(0, result.imported)
        assertFalse(stale.isClosed, "nobody closed it")
        assertTrue(spool.pending().isEmpty(), "the record stops the append, not close()")
    }

    @Test
    fun `an append waits for a revocation in progress and then appends nothing`() {
        spillFile("x.jsonl", line(listOf(event(), event())) + "\n")
        val record = spool.directory.resolve(SpillDrainer.RECORD_FILE)
        val read = CountDownLatch(1)
        val deleting = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The record's deletion is slow (Windows retrying a refused delete).
        val slowDelete =
            SpillInboxFiles(delete = { path ->
                if (path == record) {
                    deleting.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }
                Files.deleteIfExists(path)
            })
        val drainer =
            drainer(beforeAppend = {
                read.countDown()
                // Proceed to the append only once the revocation is under way.
                deleting.await(10, TimeUnit.SECONDS)
            })
        val result = AtomicReference<SpillDrainResult>()
        val pass = Thread { result.set(drainer.drain(previous)) }.apply { start() }
        assertTrue(read.await(10, TimeUnit.SECONDS))
        val revocation = Thread { SpillDrainer.revokeImportability(spool.directory, slowDelete) }.apply { start() }
        assertTrue(deleting.await(10, TimeUnit.SECONDS))

        // The record is still on disk, but the append waits for the revocation.
        Thread.sleep(200)
        assertTrue(pass.isAlive, "the append waits for the revocation")
        assertTrue(spool.pending().isEmpty())
        release.countDown()
        revocation.join(10_000)
        pass.join(10_000)

        assertEquals(0, result.get().imported)
        assertTrue(spool.pending().isEmpty(), "nothing is appended after the revocation")
    }

    @Test
    fun `ending collection of a context that never activated revokes it by path, and a held inbox goes once released`() {
        val held = HeldSpillFile()
        val chat = spillFile("w.jsonl", line(listOf(event())) + "\n")
        held.held = chat
        val manager =
            ResearchSessionManager(
                projectKey = "project-spill",
                transport = BootstrapTransport { _, _ -> BootstrapTransportResult.Failure("offline", retryable = true) },
                compatibility = compatibility(),
                spoolProvider = { key -> DurableSpool(root.resolve("unexpected-open-$key".replace(':', '-'))) },
                spoolDirectoryProvider = { spool.directory },
                spillInboxFiles = held.files,
            )
        manager.adoptSpoolEnrollment("enrollment-1")

        val started = System.nanoTime()
        assertFalse(manager.endCollection(), "not complete while the file is held")
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000, "the caller never waits for the held file")
        assertNull(SpillDrainer.importableInboxOf(spool.directory), "revoked by path")
        assertTrue(Files.exists(chat))

        held.held = null
        assertTrue(neverReadingDrainer().drain(previous).isEmpty)
        assertFalse(Files.exists(inbox), "deleted by a later pass once released, never read")
        assertTrue(spool.pending().isEmpty())
    }

    // ------------------------------------------------------------------
    // Deletion never follows a link or a junction
    // ------------------------------------------------------------------

    @Test
    fun `removing the inbox or erasing the spool removes a planted link, never what it points at`() {
        val outside = Files.createDirectories(root.resolve("outside"))
        val precious = Files.writeString(outside.resolve("precious.txt"), "not the spool's")
        val linked =
            runCatching {
                Files.createSymbolicLink(inbox.resolve("x"), outside)
                Files.createSymbolicLink(inbox.resolve("y.jsonl"), precious)
                Files.createSymbolicLink(spool.directory.resolve("z"), outside)
            }.isSuccess
        assumeTrue(linked, "symbolic links are not available here")

        SpillDrainer.revokeImportability(spool.directory)
        assertTrue(SpillDrainer.removeGarbage(spool.directory))
        assertFalse(Files.exists(inbox))
        assertTrue(Files.exists(precious))

        assertTrue(spool.discardAll())
        assertFalse(Files.exists(spool.directory))
        assertTrue(Files.exists(precious))
        assertEquals(listOf(precious), Files.list(outside).use { it.toList() })
    }

    /**
     * A real junction, which any Windows user can create (`mklink /J` needs no privilege, unlike
     * the symbolic links of the test above, which is skipped on most Windows machines).
     */
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `removing the inbox or erasing the spool unlinks a real junction, never what it points at`() {
        val outside = Files.createDirectories(root.resolve("outside"))
        val precious = Files.writeString(outside.resolve("precious.txt"), "not the spool's")
        createJunction(inbox.resolve("x"), outside)
        createJunction(spool.directory.resolve("z"), outside)
        assertTrue(Files.exists(inbox.resolve("x").resolve("precious.txt")), "the junction leads to the outside directory")
        assertFalse(SpoolDirectories.isPlainDirectory(inbox.resolve("x")), "a junction is never taken for a plain directory")

        SpillDrainer.revokeImportability(spool.directory)
        assertTrue(SpillDrainer.removeGarbage(spool.directory))
        assertFalse(Files.exists(inbox))
        assertTrue(Files.exists(precious))

        assertTrue(spool.discardAll())
        assertFalse(Files.exists(spool.directory))
        assertTrue(Files.exists(precious))
        assertEquals(listOf(precious), Files.list(outside).use { it.toList() })
    }

    private fun createJunction(
        link: Path,
        target: Path,
    ) {
        val mklink = ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start()
        val output = String(mklink.inputStream.readAllBytes())
        check(mklink.waitFor() == 0) { "mklink /J failed: $output" }
    }

    @Test
    fun `a directory that reports itself as a junction is unlinked, never entered`() {
        // Only Windows can create a junction (Files.walk enters it as a plain
        // directory). A real directory classified like one stands in for it.
        val junction = Files.createDirectories(inbox.resolve("junction"))
        val target = Files.writeString(junction.resolve("target-of-the-junction.txt"), "elsewhere")
        val spilled = spillFile("u.jsonl", line(listOf(event())) + "\n")

        SpoolDirectories.deleteTree(inbox, linkLike = { path, attributes -> path == junction || SpoolDirectories.isLinkLike(attributes) })

        assertTrue(Files.exists(target), "never entered")
        assertFalse(Files.exists(spilled), "what is really inside the inbox is deleted")
    }

    private companion object {
        const val POLICY = "c8a07e0b35fed432330e6e91d6a58f36ee8c2eaa93693277fddcd0aa5515c797"
    }
}
