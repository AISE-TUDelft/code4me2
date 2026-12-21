package me.code4me.research.ide

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.AnActionResult
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.actionSystem.ex.AnActionListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import me.code4me.research.fixedClock
import me.code4me.research.fixedWallClock
import me.code4me.research.spool.DurableSpool
import me.code4me.research.spool.ResearchSpoolIpcServer
import me.code4me.research.spool.SpoolEventContext
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.FieldClass
import me.code4me.research.telemetry.FieldClassifier
import me.code4me.research.telemetry.PrivacyFilter
import me.code4me.research.telemetry.PrivacyPolicy
import me.code4me.research.telemetry.canonicalJson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// --------------------------------------------------------------------------
// Decision 09: actor attribution of IDE events (pure parts).
// --------------------------------------------------------------------------

class IdeActorRulesTest {
    private val r1c1 = AgentWriteMatch("run-1", "chat-1")
    private val r1c2 = AgentWriteMatch("run-1", "chat-2")
    private val r1NoChat = AgentWriteMatch("run-1", null)
    private val r2c2 = AgentWriteMatch("run-2", "chat-2")
    private val noRunC1 = AgentWriteMatch(null, "chat-1")

    private data class Row(
        val participant: ParticipantEvidence?,
        val intents: List<AgentWriteMatch>,
        val aiFrame: Boolean,
        val reload: Boolean,
        val expected: IdeActor,
        val anyUserAction: Boolean = false,
    )

    private fun actor(
        kind: IdeActorKind,
        reason: IdeActorReason,
        run: String? = null,
        chat: String? = null,
    ) = IdeActor(kind, reason, run, chat)

    @Test
    fun `decide follows the truth table and fails towards unknown`() {
        val p = IdeActorKind.PARTICIPANT
        val s = IdeActorKind.STUDY_AGENT
        val o = IdeActorKind.OTHER_AGENT
        val u = IdeActorKind.UNKNOWN
        val rows =
            listOf(
                Row(null, emptyList(), aiFrame = false, reload = false, expected = actor(u, IdeActorReason.NONE)),
                Row(ParticipantEvidence.TYPING, emptyList(), false, false, actor(p, IdeActorReason.TYPING)),
                Row(ParticipantEvidence.EDITOR_ACTION, emptyList(), false, false, actor(p, IdeActorReason.EDITOR_ACTION)),
                Row(ParticipantEvidence.USER_ACTION, emptyList(), false, false, actor(p, IdeActorReason.USER_ACTION)),
                // Participant evidence and a matching intent: neither side is credited.
                Row(ParticipantEvidence.TYPING, listOf(r1c1), false, false, actor(u, IdeActorReason.CONFLICT)),
                Row(ParticipantEvidence.USER_ACTION, listOf(r1c1), true, true, actor(u, IdeActorReason.CONFLICT)),
                Row(null, listOf(r1c1), false, false, actor(s, IdeActorReason.AGENT_WRITE, "run-1", "chat-1")),
                // Two chats of one run: the run is known, the chat is not.
                Row(null, listOf(r1c1, r1c2), false, false, actor(s, IdeActorReason.AGENT_WRITE, "run-1", null)),
                Row(null, listOf(r1c1, r1c1), false, false, actor(s, IdeActorReason.AGENT_WRITE, "run-1", "chat-1")),
                Row(null, listOf(r1c1, r1NoChat), false, false, actor(s, IdeActorReason.AGENT_WRITE, "run-1", null)),
                // Two runs: ambiguous, never one of them.
                Row(null, listOf(r1c1, r2c2), false, false, actor(u, IdeActorReason.AMBIGUOUS)),
                Row(null, listOf(r1c1, noRunC1), false, false, actor(u, IdeActorReason.AMBIGUOUS)),
                Row(null, listOf(noRunC1), false, false, actor(s, IdeActorReason.AGENT_WRITE, null, "chat-1")),
                // The intent wins over the AI Assistant frame (AI Assistant applies our writes too)...
                Row(null, listOf(r1c1), true, false, actor(s, IdeActorReason.AGENT_WRITE, "run-1", "chat-1")),
                // ...but never over a reload: AI Assistant applies a study agent's write through the
                // document, so a reload during an intent is VCS, a tool or another agent (issue 22).
                Row(null, listOf(r1c1), true, true, actor(u, IdeActorReason.DISK_RELOAD)),
                Row(null, listOf(r1c1), false, true, actor(u, IdeActorReason.DISK_RELOAD)),
                // Any participant action in progress (Reformat, Rename, a quick fix) during an intent:
                // neither side is credited (issue 22).
                Row(null, listOf(r1c1), false, false, actor(u, IdeActorReason.CONFLICT), anyUserAction = true),
                Row(null, listOf(r1c1, r2c2), true, true, actor(u, IdeActorReason.CONFLICT), anyUserAction = true),
                // Without an intent a user action is no evidence for a change: never the participant's.
                Row(null, emptyList(), false, false, actor(u, IdeActorReason.NONE), anyUserAction = true),
                Row(null, emptyList(), false, true, actor(u, IdeActorReason.DISK_RELOAD), anyUserAction = true),
                Row(null, emptyList(), true, false, actor(o, IdeActorReason.AI_ASSISTANT)),
                Row(ParticipantEvidence.TYPING, emptyList(), true, false, actor(p, IdeActorReason.TYPING)),
                Row(null, emptyList(), true, true, actor(o, IdeActorReason.AI_ASSISTANT)),
                Row(null, emptyList(), false, true, actor(u, IdeActorReason.DISK_RELOAD)),
            )
        rows.forEachIndexed { index, row ->
            assertEquals(
                row.expected,
                IdeActorRules.decide(row.participant, row.intents, row.aiFrame, row.reload, row.anyUserAction),
                "row $index: $row",
            )
        }
    }

    @Test
    fun `run and chat ids travel only with a study agent mark`() {
        assertEquals(
            mapOf("actor_kind" to "participant", "actor_reason" to "typing"),
            IdeActor(IdeActorKind.PARTICIPANT, IdeActorReason.TYPING, "run-1", "chat-1").toMetadata(),
        )
        assertEquals(
            mapOf(
                "actor_kind" to "study_agent",
                "actor_reason" to "agent_write",
                "actor_run_id" to "run-1",
                "actor_session_id" to "chat-1",
            ),
            IdeActor(IdeActorKind.STUDY_AGENT, IdeActorReason.AGENT_WRITE, "run-1", "chat-1").toMetadata(),
        )
    }

    @Test
    fun `ids are short opaque tokens or nothing`() {
        assertEquals("4f2c9a51-e0b8-4d7f-9c1a-2b3c4d5e6f70", IdeActor.sanitizeId("4f2c9a51-e0b8-4d7f-9c1a-2b3c4d5e6f70"))
        assertEquals("20261218_1", IdeActor.sanitizeId("20261218_1"))
        assertNull(IdeActor.sanitizeId("/Users/someone/project/secret.kt"))
        assertNull(IdeActor.sanitizeId("x".repeat(IdeActor.MAX_ID_LENGTH + 1)))
        assertNull(IdeActor.sanitizeId("two words"))
        assertNull(IdeActor.sanitizeId(""))
        assertNull(IdeActor.sanitizeId(7))
        assertNull(IdeActor.sanitizeId("sk-abcdefghijklmnop"), "a secret-shaped id is never carried")
    }
}

class AgentWriteIntentsTest {
    private val now = AtomicLong(1_000_000L)

    private fun intents(maxEntries: Int = AgentWriteIntents.MAX_ENTRIES): AgentWriteIntents =
        AgentWriteIntents(clock = { now.get() }, caseInsensitive = false, realPath = { null }, maxEntries = maxEntries)

    @Test
    fun `a write intent matches its path until one second after the host answered`() {
        val registry = intents()
        assertEquals(AgentWriteIntents.BeginResult.RECORDED, registry.begin("i-1", "/work/src/Main.kt", "chat-1", "run-1"))
        assertEquals(listOf(AgentWriteMatch("run-1", "chat-1")), registry.matching("/work/src/Main.kt"))
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/src/Other.kt"))

        now.addAndGet(60_000)
        assertTrue(registry.matching("/work/src/Main.kt").isNotEmpty(), "an unended intent lives up to 120 s")
        assertTrue(registry.end("i-1"))
        now.addAndGet(AgentWriteIntents.END_GRACE_MS)
        assertTrue(registry.matching("/work/src/Main.kt").isNotEmpty(), "still inside the 1 s grace")
        now.addAndGet(1)
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/src/Main.kt"))
        assertFalse(registry.anyLive())
    }

    @Test
    fun `an intent that never ends expires after 120 seconds`() {
        val registry = intents()
        registry.begin("i-1", "/work/a.kt", "chat-1", "run-1")
        now.addAndGet(AgentWriteIntents.OPEN_TTL_MS - 1)
        assertTrue(registry.anyLive())
        now.addAndGet(1)
        assertFalse(registry.anyLive())
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/a.kt"))
    }

    @Test
    fun `an end that overtakes its begin ends the late begin`() {
        val registry = intents()
        assertFalse(registry.end("i-late"))
        registry.begin("i-late", "/work/a.kt", "chat-1", "run-1")
        assertTrue(registry.matching("/work/a.kt").isNotEmpty())
        now.addAndGet(AgentWriteIntents.END_GRACE_MS + 1)
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/a.kt"), "the begin was recorded as already ended")
    }

    @Test
    fun `forgetting one run's intents keeps another run's (one registry per window, review L5)`() {
        val registry = intents()
        registry.begin("i-1", "/work/a.kt", "chat-1", "run-old")
        registry.begin("i-2", "/work/b.kt", "chat-2", "run-new")

        registry.clearRun("run-old")

        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/a.kt"))
        assertEquals(listOf(AgentWriteMatch("run-new", "chat-2")), registry.matching("/work/b.kt"))
    }

    @Test
    fun `at most 512 intents live and a refused one reads as unknown`() {
        val registry = intents(maxEntries = 3)
        repeat(3) { assertEquals(AgentWriteIntents.BeginResult.RECORDED, registry.begin("i-$it", "/work/$it.kt", "c", "r")) }
        assertEquals(AgentWriteIntents.BeginResult.FULL, registry.begin("i-3", "/work/3.kt", "c", "r"))
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/3.kt"))
        assertEquals(AgentWriteIntents.MAX_ENTRIES, 512)
        registry.clear()
        assertEquals(0, registry.size)
        assertEquals(AgentWriteIntents.BeginResult.RECORDED, registry.begin("i-3", "/work/3.kt", "c", "r"))
    }

    @Test
    fun `invalid notices are refused and an invalid chat id is left out`() {
        val registry = intents()
        assertEquals(AgentWriteIntents.BeginResult.INVALID, registry.begin("i-1", "relative/path.kt", "c", "r"))
        assertEquals(AgentWriteIntents.BeginResult.INVALID, registry.begin("bad id with spaces", "/work/a.kt", "c", "r"))
        assertEquals(AgentWriteIntents.BeginResult.INVALID, registry.begin("i-2", "/work/" + "a".repeat(5_000), "c", "r"))
        assertEquals(AgentWriteIntents.BeginResult.RECORDED, registry.begin("i-3", "/work/a.kt", "not a token", "run-1"))
        assertEquals(listOf(AgentWriteMatch("run-1", null)), registry.matching("/work/a.kt"))
    }

    @Test
    fun `paths compare after normalization, case-folded only on a case-insensitive file system`() {
        val folded = AgentWriteIntents(clock = { now.get() }, caseInsensitive = true, realPath = { null })
        folded.begin("i-1", "C:\\Work\\src\\..\\src\\.\\Main.kt", "c", "r")
        assertTrue(folded.matching("c:/work/src/Main.kt").isNotEmpty())
        folded.begin("i-2", "/Users/P/Project//src/A.kt/", "c", "r")
        assertTrue(folded.matching("/users/p/project/src/a.kt").isNotEmpty())

        val exact = intents()
        exact.begin("i-1", "/work/src/Main.kt", "c", "r")
        assertTrue(exact.matching("/work/src/main.kt").isEmpty())
        assertEquals(null, AgentWriteIntents.normalizePath("", false))
        assertEquals(null, AgentWriteIntents.normalizePath("a\u0000b", false))
        assertEquals("/", AgentWriteIntents.normalizePath("/..", false))
        assertEquals("//server/share/a.kt", AgentWriteIntents.normalizePath("\\\\server\\share\\a.kt", false))
    }

    /** Issue 22, review 3.3: a refused write's intent ends without the grace, also when its end overtakes its begin. */
    @Test
    fun `an immediate end leaves no grace, also when it overtakes its begin`() {
        val registry = intents()
        registry.begin("i-1", "/work/a.kt", "chat-1", "run-1")
        assertTrue(registry.end("i-1", immediate = true))
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/a.kt"))
        assertFalse(registry.anyLive())

        assertFalse(registry.end("i-late", immediate = true))
        registry.begin("i-late", "/work/b.kt", "chat-1", "run-1")
        assertEquals(emptyList<AgentWriteMatch>(), registry.matching("/work/b.kt"), "the late begin of a refused write")
    }

    /** Issue 23 item 8 (Gemini L3, Opus L4): the case probe answers for the file the path resolves to. */
    @Test
    fun `the case probe looks at the resolved file, not at the path the agent named`() {
        val probed = mutableListOf<String>()
        val registry =
            AgentWriteIntents(clock = { now.get() }, realPath = { "/Volumes/CaseSensitive/repo/Foo.kt" }, caseInsensitiveAt = { probed += it; false })

        registry.begin("i-1", "/Users/p/repo/Foo.kt", "c", "r")

        assertEquals(listOf("/Volumes/CaseSensitive/repo/Foo.kt"), probed)
        assertTrue(registry.matching("/Volumes/CaseSensitive/repo/foo.kt").isEmpty(), "a case twin on the resolved volume")

        val unresolved = mutableListOf<String>()
        AgentWriteIntents(clock = { now.get() }, realPath = { null }, caseInsensitiveAt = { unresolved += it; null })
            .begin("i-2", "/Users/p/repo/Bar.kt", "c", "r")
        assertEquals(listOf("/Users/p/repo/Bar.kt"), unresolved, "without a resolved form the named path is probed")
    }

    /** Issue 22, review 3.3: macOS volumes can be case-sensitive; the file system decides, not the OS name. */
    @Test
    fun `case folding follows what the file system of the written file says`() {
        val sensitive = AgentWriteIntents(clock = { now.get() }, realPath = { null }, caseInsensitiveAt = { false })
        sensitive.begin("i-1", "/work/src/Foo.kt", "c", "r")
        assertTrue(sensitive.matching("/work/src/foo.kt").isEmpty(), "two files on a case-sensitive volume")
        assertTrue(sensitive.matching("/work/src/Foo.kt").isNotEmpty())

        val insensitive = AgentWriteIntents(clock = { now.get() }, realPath = { null }, caseInsensitiveAt = { true })
        insensitive.begin("i-1", "/work/src/Foo.kt", "c", "r")
        assertTrue(insensitive.matching("/work/src/foo.kt").isNotEmpty(), "one file on a case-insensitive volume")

        // The real probe agrees with the file system of the temporary directory.
        val directory = Files.createTempDirectory("intent-case")
        val file = Files.writeString(directory.resolve("Probe.kt"), "")
        val folds = Files.exists(directory.resolve("pROBE.KT"))
        assertEquals(folds, AgentWriteIntents.caseInsensitiveAt(file.toString()))
        assertEquals(folds, AgentWriteIntents.caseInsensitiveAt(directory.resolve("New.kt").toString()), "a file still to be created")
        val probed = AgentWriteIntents(clock = { now.get() }, realPath = { null })
        probed.begin("i-1", file.toString(), "c", "r")
        assertEquals(folds, probed.matching(directory.resolve("probe.kt").toString()).isNotEmpty())
    }

    @Test
    fun `a path the agent names through a symlink matches the resolved file`() {
        val root = Files.createTempDirectory("intent-real")
        val real = Files.createDirectories(root.resolve("real"))
        val file = Files.writeString(real.resolve("Main.kt"), "")
        val link =
            try {
                Files.createSymbolicLink(root.resolve("link"), real)
            } catch (exception: java.nio.file.FileSystemException) {
                // Windows needs the symlink privilege (elevation or Developer Mode), as in RuntimeTest.
                org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unsupported: ${exception.message}")
                return
            } catch (exception: UnsupportedOperationException) {
                org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unsupported: ${exception.message}")
                return
            }
        val registry = AgentWriteIntents(clock = { now.get() }, caseInsensitive = false)
        registry.begin("i-1", link.resolve("Main.kt").toString(), "c", "r")
        assertTrue(registry.matching(file.toRealPath().toString()).isNotEmpty())
        // A file the agent creates: its parent is resolved.
        registry.begin("i-2", link.resolve("New.kt").toString(), "c", "r")
        assertTrue(registry.matching(real.toRealPath().resolve("New.kt").toString()).isNotEmpty())
    }

    @Test
    fun `the registry never shows a path`() {
        val registry = intents()
        val canary = "/work/CANARY_PATH_${UUID.randomUUID()}/Secret.kt"
        registry.begin("i-1", canary, "chat-1", "run-1")
        assertFalse(registry.toString().contains("CANARY_PATH"))
        assertFalse(registry.matching(canary).toString().contains("CANARY_PATH"))
    }

    /**
     * Issue 22, review 1.1: `matching()` runs on the EDT for every keystroke. With no intent live
     * it must not normalize the path (about twenty allocations) or scan anything.
     */
    @Test
    fun `a lookup with no intent live allocates nothing`() {
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        org.junit.jupiter.api.Assumptions.assumeTrue(threads != null && threads.isThreadAllocatedMemorySupported, "no allocation counter")
        threads!!.isThreadAllocatedMemoryEnabled = true
        val registry = intents()
        val path = "/Users/participant/IdeaProjects/study-task/src/main/kotlin/org/example/feature/SomeLongFileName.kt"
        repeat(20_000) { registry.matching(path) } // warm up (JIT)
        val thread = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(thread)
        repeat(10_000) { registry.matching(path) }
        val allocated = threads.getThreadAllocatedBytes(thread) - before
        assertTrue(allocated < 64 * 1024, "10 000 lookups on an empty registry allocated $allocated bytes")
    }

    /**
     * R4: parallel chats announce and end their writes from several IPC threads at once while
     * the EDT looks changes up. Every chat's write is attributed to that chat, none is lost or
     * left open.
     */
    @Test
    fun `parallel chats keep their own intents under concurrent begin, lookup and end`() {
        val registry = AgentWriteIntents(caseInsensitive = false, realPath = { null })
        val chats = 8
        val writesPerChat = 50
        val pool = Executors.newFixedThreadPool(chats + 1)
        val start = CountDownLatch(1)
        val mismatches = Collections.synchronizedList(mutableListOf<String>())
        try {
            val futures =
                (0 until chats).map { chat ->
                    pool.submit {
                        start.await()
                        repeat(writesPerChat) { write ->
                            val path = "/work/chat-$chat/file-$write.kt"
                            val id = "c$chat-w$write"
                            check(registry.begin(id, path, "chat-$chat", "run-1") == AgentWriteIntents.BeginResult.RECORDED)
                            val seen = registry.matching(path)
                            if (seen != listOf(AgentWriteMatch("run-1", "chat-$chat"))) mismatches.add("$id saw $seen")
                            registry.end(id)
                        }
                    }
                }
            val reader =
                pool.submit {
                    start.await()
                    repeat(2_000) { registry.matching("/work/chat-${it % chats}/file-${it % writesPerChat}.kt") }
                }
            start.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
            reader.get(30, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }
        assertEquals(emptyList<String>(), mismatches)
        assertTrue(registry.size <= chats * writesPerChat)
    }
}

class IdeActorPayloadTest {
    private fun builder() =
        IdeActivityEventBuilder(
            projectId = "project-local-opaque-1",
            emitterId = "ide-project-emitter",
            clock = fixedClock("clock-ide", 42L),
            wallClock = fixedWallClock(),
        )

    @Test
    fun `an invalid mark fails towards unknown and never drops the event`() {
        val builder = builder()
        val cases =
            listOf(
                mapOf("actor_kind" to "Participant") to mapOf("actor_kind" to "unknown", "actor_reason" to "none"),
                mapOf("actor_kind" to "user", "actor_reason" to "typing") to mapOf("actor_kind" to "unknown", "actor_reason" to "typing"),
                mapOf("actor_kind" to listOf("participant")) to mapOf("actor_kind" to "unknown", "actor_reason" to "none"),
                mapOf("actor_kind" to "participant", "actor_reason" to "because I said so") to
                    mapOf("actor_kind" to "participant", "actor_reason" to "none"),
                mapOf("actor_reason" to "typing") to mapOf("actor_kind" to "unknown", "actor_reason" to "typing"),
                // Ids beside a non-study mark are dropped; invalid ids are left out.
                mapOf("actor_kind" to "participant", "actor_reason" to "typing", "actor_run_id" to "run-1") to
                    mapOf("actor_kind" to "participant", "actor_reason" to "typing"),
                mapOf("actor_kind" to "study_agent", "actor_reason" to "agent_write", "actor_run_id" to "/a/path", "actor_session_id" to 7) to
                    mapOf("actor_kind" to "study_agent", "actor_reason" to "agent_write"),
                mapOf("actor_run_id" to "run-1") to emptyMap(),
            )
        cases.forEach { (raw, expected) ->
            val event = builder.buildFromRawKeys(IdeActivityType.DOCUMENT_CHANGED, linkedMapOf<String, Any?>("count" to 1) + raw)
            assertEquals(mapOf<String, Any?>("count" to 1L) + expected, event.payload, "for $raw")
        }
    }

    @Test
    fun `the collector marks every ide event and leaves unknown kinds alone`() {
        var callback: ((IdeActivitySignal) -> Unit)? = null
        val events = mutableListOf<CanonicalEvent>()
        val collector = IdeActivityCollector({ callback = it }, CanonicalEventSink { events.add(it) })
        collector.start()
        collector.activate(IdeCollectionScope(researchSessionId = "session-1"))

        callback?.invoke(IdeActivitySignal(kind = "changed", projectKey = "p", metadata = mapOf("count" to 2)))
        callback?.invoke(
            IntellijIdeActivityMapper.documentSignal(
                "p",
                "kt",
                "Kotlin",
                3,
                IdeActor(IdeActorKind.STUDY_AGENT, IdeActorReason.AGENT_WRITE, "run-1", "chat-1"),
            ),
        )
        callback?.invoke(IntellijIdeActivityMapper.lifecycleSignal("project.opened", "p"))
        // A mark slot that is present but empty is no mark: still unknown, never unmarked.
        callback?.invoke(IdeActivitySignal(kind = "saved", projectKey = "p", metadata = mapOf("actor_kind" to null)))

        assertEquals("unknown", events[3].payload["actor_kind"])
        assertEquals("none", events[3].payload["actor_reason"])
        assertEquals("unknown", events[0].payload["actor_kind"])
        assertEquals("none", events[0].payload["actor_reason"])
        assertEquals(
            mapOf(
                "file_extension" to "kt",
                "language" to "kotlin",
                "count" to 3L,
                "actor_kind" to "study_agent",
                "actor_reason" to "agent_write",
                "actor_run_id" to "run-1",
                "actor_session_id" to "chat-1",
            ),
            events[1].payload,
        )
        // The envelope run stays null: an IDE event never creates an agent task.
        assertNull(events[1].agentRunId)
        assertEquals(CanonicalEventTypes.UNKNOWN_SOURCE_EVENT, events[2].eventType)
        assertFalse(events[2].payload.containsKey("actor_kind"))
    }

    /**
     * Parity with the server's classifier (`test_ide_actor_marks.py`): the four keys are
     * BEHAVIORAL and survive the plugin's default policy unchanged; a key named just `actor`
     * is unclassifiable and dropped, which is why the mark is not called that.
     */
    @Test
    fun `the plugin privacy filter keeps the four mark keys and would drop a bare actor key`() {
        val mark =
            linkedMapOf<String, Any?>(
                "actor_kind" to "study_agent",
                "actor_reason" to "agent_write",
                "actor_run_id" to "4f2c9a51-e0b8-4d7f-9c1a-2b3c4d5e6f70",
                "actor_session_id" to "0b7e6c1a-3f2d-4c5b-9a8e-7d6c5b4a3f21",
            )
        mark.forEach { (key, value) -> assertEquals(FieldClass.BEHAVIORAL, FieldClassifier.classify(key, value), key) }
        IdePayloadKey.entries.filter { it.key.startsWith("actor_") }.forEach {
            assertEquals(FieldClass.BEHAVIORAL, it.fieldClass, it.key)
            assertEquals(FieldClass.BEHAVIORAL, FieldClassifier.classify(it.key, "x"), it.key)
        }
        assertNull(FieldClassifier.classify("actor", "study_agent"))

        val filtered = PrivacyFilter(PrivacyPolicy.default()).filter(mark + ("actor" to "study_agent"))
        assertFalse(filtered.blocked)
        assertEquals(mark, filtered.sanitizedPayload)
    }
}

/** `POST /write-intent` on the spool IPC server (decision 09). */
class WriteIntentEndpointTest {
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    private fun post(
        server: ResearchSpoolIpcServer,
        body: String,
        capability: String? = server.capability,
        path: String = ResearchSpoolIpcServer.WRITE_INTENT_PATH,
    ): HttpResponse<String> {
        val url = server.endpointUrl.removeSuffix(ResearchSpoolIpcServer.SPOOL_PATH) + path
        val request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
        if (capability != null) request.header(ResearchSpoolIpcServer.CAPABILITY_HEADER, capability)
        return client.send(request.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun begin(
        id: String,
        path: String,
        chat: String? = "chat-1",
        extra: Map<String, Any?> = emptyMap(),
    ): String = canonicalJson(linkedMapOf<String, Any?>("op" to "begin", "intent_id" to id, "acp_session_id" to chat, "path" to path) + extra)

    private fun end(id: String): String = canonicalJson(linkedMapOf("op" to "end", "intent_id" to id))

    private fun withServer(
        intents: AgentWriteIntents?,
        block: (ResearchSpoolIpcServer, DurableSpool) -> Unit,
    ) {
        val spool = DurableSpool(Files.createTempDirectory("write-intent-ipc"))
        val server =
            ResearchSpoolIpcServer(
                spool,
                "cap-test",
                eventContext = SpoolEventContext("study", "enrollment", "session", agentRunId = "run-ctx"),
                writeIntents = intents,
            )
        try {
            block(server, spool)
        } finally {
            server.close()
        }
    }

    private fun registry() = AgentWriteIntents(caseInsensitive = false, realPath = { null })

    /** Issue 22, review 3.3: a write the host refused ends its intent at once, without the grace. */
    @Test
    fun `an end for a refused write ends the intent at once, an ordinary end keeps the grace`() {
        val intents = registry()
        withServer(intents) { server, _ ->
            assertEquals(200, post(server, begin("i-refused", "/work/a.kt")).statusCode())
            assertEquals(200, post(server, begin("i-applied", "/work/b.kt")).statusCode())

            assertEquals(200, post(server, canonicalJson(linkedMapOf("op" to "end", "intent_id" to "i-refused", "immediate" to true))).statusCode())
            assertEquals(200, post(server, end("i-applied")).statusCode())

            assertEquals(emptyList<AgentWriteMatch>(), intents.matching("/work/a.kt"), "a refused write kept its intent")
            assertEquals(listOf(AgentWriteMatch("run-ctx", "chat-1")), intents.matching("/work/b.kt"), "an applied write lost its grace")
        }
    }

    @Test
    fun `a begin is recorded under the endpoint's own run, never a run from the body`() {
        val intents = registry()
        withServer(intents) { server, spool ->
            val response = post(server, begin("i-1", "/work/src/Main.kt", extra = mapOf("agent_run_id" to "run-forged", "run_id" to "run-forged")))
            assertEquals(200, response.statusCode())
            assertEquals(listOf(AgentWriteMatch("run-ctx", "chat-1")), intents.matching("/work/src/Main.kt"))
            assertEquals(200, post(server, end("i-1")).statusCode())
            assertEquals(0, spool.stats().totalCount, "a write intent is never spooled")
        }
    }

    /**
     * Issue 15 repair round 2: the proxy waits at most 1 s for a begin notice before it marks the
     * write unknown. Spool appends (an fsync each) must never hold the threads that answer it.
     */
    @Test
    fun `a write-intent notice is answered at once while every spool request is stuck in its fsync`() {
        val directory = Files.createTempDirectory("write-intent-beside-slow-spool")
        val spool = io.mockk.spyk(DurableSpool(directory))
        val stuck = CountDownLatch(1)
        val entered = java.util.concurrent.atomic.AtomicInteger()
        io.mockk.every { spool.appendUniqueBatch(any()) } answers {
            entered.incrementAndGet()
            stuck.await(20, TimeUnit.SECONDS)
            callOriginal()
        }
        val intents = registry()
        val server =
            ResearchSpoolIpcServer(
                spool,
                "cap-test",
                eventContext = SpoolEventContext("study", "enrollment", "session", agentRunId = "run-ctx"),
                writeIntents = intents,
            )
        val spoolPosts = Executors.newFixedThreadPool(6)
        val outcomes = Collections.synchronizedList(ArrayList<String>())
        try {
            val builder = me.code4me.research.builder(emitterId = "acp-proxy")
            repeat(6) { index ->
                val event = builder.build(eventType = CanonicalEventTypes.TOOL_STARTED, payload = mapOf("tool" to "t$index"))
                val body =
                    canonicalJson(
                        linkedMapOf("schema_version" to ResearchSpoolIpcServer.SCHEMA_VERSION, "events" to listOf(event.toCanonicalMap())),
                    )
                spoolPosts.submit {
                    outcomes += runCatching { post(server, body, path = ResearchSpoolIpcServer.SPOOL_PATH).let { "${it.statusCode()} ${it.body()}" } }
                        .getOrElse { "${it::class.java.simpleName}: ${it.message}" }
                }
            }
            // One request is in its (stuck) append; the others wait for the spool behind it, as
            // they would behind a slow fsync. Precondition, not a pause: every spool-append thread
            // is taken (one stuck in the append, the rest blocked on the spool behind it).
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            var busy = 0
            while (System.nanoTime() < deadline) {
                busy = spoolAppendThreadsTaken()
                if (entered.get() >= 1 && busy >= SPOOL_APPEND_THREADS) break
                Thread.sleep(10)
            }
            assertTrue(entered.get() >= 1, "the spool requests never reached the spool: ${outcomes.take(2)}")
            assertEquals(SPOOL_APPEND_THREADS, busy, "not every spool-append thread is taken: ${outcomes.take(2)}")

            // Ordering, not speed: the stuck append is released only after this answer, so a notice
            // that waited for the spool could never be answered; the timeout is only a bound.
            val url = server.endpointUrl.removeSuffix(ResearchSpoolIpcServer.SPOOL_PATH) + ResearchSpoolIpcServer.WRITE_INTENT_PATH
            val request =
                HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header(ResearchSpoolIpcServer.CAPABILITY_HEADER, server.capability)
                    .POST(HttpRequest.BodyPublishers.ofString(begin("i-1", "/work/src/Main.kt")))
                    .build()
            val response = runCatching { client.send(request, HttpResponse.BodyHandlers.ofString()) }
            assertTrue(response.isSuccess, "the write-intent notice waited behind the spool: ${response.exceptionOrNull()}")
            assertEquals(200, response.getOrThrow().statusCode())
        } finally {
            stuck.countDown()
            spoolPosts.shutdown()
            spoolPosts.awaitTermination(20, TimeUnit.SECONDS)
            server.close()
        }
    }

    /** The IPC server's spool-append threads that are in, or blocked on, a spool append. */
    private fun spoolAppendThreadsTaken(): Int =
        Thread.getAllStackTraces().entries.count { (thread, stack) ->
            thread.name == "code4me-research-spool-append" &&
                (thread.state == Thread.State.BLOCKED || thread.state == Thread.State.WAITING || thread.state == Thread.State.TIMED_WAITING) &&
                stack.any { it.methodName == "appendUniqueBatch" }
        }

    private companion object {
        /** `ResearchSpoolIpcServer`'s spool-append pool size. */
        const val SPOOL_APPEND_THREADS = 4
    }

    @Test
    fun `the endpoint checks the capability, the size, the shape and the session end`() {
        val intents = registry()
        withServer(intents) { server, _ ->
            assertEquals(401, post(server, begin("i-1", "/work/a.kt"), capability = null).statusCode())
            assertEquals(401, post(server, begin("i-1", "/work/a.kt"), capability = "wrong").statusCode())
            assertEquals(413, post(server, begin("i-1", "/work/" + "a".repeat(ResearchSpoolIpcServer.MAX_WRITE_INTENT_BODY_BYTES))).statusCode())
            assertEquals(400, post(server, "not json").statusCode())
            assertEquals(400, post(server, canonicalJson(mapOf("op" to "begin", "intent_id" to "i-1"))).statusCode())
            assertEquals(400, post(server, canonicalJson(mapOf("op" to "rename", "intent_id" to "i-1"))).statusCode())
            assertEquals(400, post(server, begin("i-1", "relative.kt")).statusCode())
            assertEquals(0, intents.size)

            server.refuseDeliveries()
            assertEquals(403, post(server, begin("i-2", "/work/a.kt")).statusCode())
            assertEquals(0, intents.size)
        }
    }

    @Test
    fun `without a registry the endpoint answers 404 and a full registry 503`() {
        withServer(null) { server, _ -> assertEquals(404, post(server, begin("i-1", "/work/a.kt")).statusCode()) }
        val full = AgentWriteIntents(caseInsensitive = false, realPath = { null }, maxEntries = 1)
        withServer(full) { server, _ ->
            assertEquals(200, post(server, begin("i-1", "/work/a.kt")).statusCode())
            assertEquals(503, post(server, begin("i-2", "/work/b.kt")).statusCode())
        }
    }

    @Test
    fun `the path is never echoed in any answer`() {
        val canary = "CANARY_PATH_${UUID.randomUUID()}"
        withServer(registry()) { server, _ ->
            listOf(
                post(server, begin("i-1", "/work/$canary.kt")),
                post(server, begin("bad id", "/work/$canary.kt")),
                post(server, begin("i-2", "$canary/relative.kt")),
                post(server, begin("i-3", "/work/$canary.kt"), capability = "wrong"),
            ).forEach { response -> assertFalse(response.body().contains(canary), response.body()) }
        }
    }

    /** R4: several proxies post at once over the shared IPC pool; every notice lands once. */
    @Test
    fun `parallel proxies announce and end writes concurrently`() {
        val intents = registry()
        withServer(intents) { server, _ ->
            val chats = 6
            val writes = 15
            val pool = Executors.newFixedThreadPool(chats)
            val failures = Collections.synchronizedList(mutableListOf<String>())
            try {
                (0 until chats)
                    .map { chat ->
                        pool.submit {
                            repeat(writes) { write ->
                                val path = "/work/chat-$chat/$write.kt"
                                val status = post(server, begin("c$chat-w$write", path, chat = "chat-$chat")).statusCode()
                                val seen = intents.matching(path)
                                if (status != 200 || seen != listOf(AgentWriteMatch("run-ctx", "chat-$chat"))) {
                                    failures.add("c$chat-w$write: $status $seen")
                                }
                                if (post(server, end("c$chat-w$write")).statusCode() != 200) failures.add("end c$chat-w$write")
                            }
                        }
                    }.forEach { it.get(60, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }
            assertEquals(emptyList<String>(), failures)
        }
    }
}

// --------------------------------------------------------------------------
// Decision 09 on the real platform: listeners, typing, actions, intents.
// --------------------------------------------------------------------------

class IdeActorPlatformTest : BasePlatformTestCase() {
    private class Harness(
        val source: IntellijIdeActivitySource,
        val events: MutableList<CanonicalEvent>,
    ) {
        fun changes(): List<CanonicalEvent> = events.filter { it.eventType == CanonicalEventTypes.IDE_DOCUMENT_CHANGED }

        fun saves(): List<CanonicalEvent> = events.filter { it.eventType == CanonicalEventTypes.IDE_FILE_SAVED }
    }

    private fun withSource(block: (Harness) -> Unit) {
        val source = IntellijIdeActivitySource(project)
        val events = Collections.synchronizedList(mutableListOf<CanonicalEvent>())
        val collector = IdeActivityCollector(source, CanonicalEventSink { events.add(it) })
        try {
            collector.start()
            collector.activate(IdeCollectionScope(researchSessionId = "session-actor"))
            block(Harness(source, events))
        } finally {
            collector.stop()
            Disposer.dispose(source)
        }
    }

    private fun CanonicalEvent.mark(): List<Any?> =
        listOf(payload["actor_kind"], payload["actor_reason"], payload["actor_run_id"], payload["actor_session_id"])

    private fun insertProgrammatically(text: String = "y") {
        WriteCommandAction.runWriteCommandAction(project) { myFixture.editor.document.insertString(0, text) }
    }

    private fun keyEvent(): KeyEvent =
        KeyEvent(myFixture.editor.contentComponent, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), InputEvent.META_DOWN_MASK, KeyEvent.VK_D, 'd')

    private fun performEditorAction(
        actionId: String,
        input: InputEvent?,
    ) {
        val action = ActionManager.getInstance().getAction(actionId)
        val event = AnActionEvent.createFromAnAction(action, input, ActionPlaces.KEYBOARD_SHORTCUT, (myFixture.editor as EditorEx).dataContext)
        ActionUtil.performAction(action, event)
    }

    private fun insideUserAction(block: () -> Unit) {
        val action = object : AnAction() {
            override fun actionPerformed(e: AnActionEvent) = Unit
        }
        val event = AnActionEvent.createFromAnAction(action, keyEvent(), ActionPlaces.KEYBOARD_SHORTCUT, (myFixture.editor as EditorEx).dataContext)
        val publisher = ApplicationManager.getApplication().messageBus.syncPublisher(AnActionListener.TOPIC)
        publisher.beforeActionPerformed(action, event)
        try {
            block()
        } finally {
            publisher.afterActionPerformed(action, event, AnActionResult.PERFORMED)
        }
    }

    fun testTypingIsTheParticipants() =
        withSource { harness ->
            myFixture.configureByText("Typed.txt", "")
            myFixture.type("x")
            assertEquals(listOf("participant", "typing", null, null), harness.changes().last().mark())
        }

    fun testAProgrammaticWriteCommandIsUnknown() =
        withSource { harness ->
            myFixture.configureByText("Programmatic.txt", "")
            insertProgrammatically()
            assertEquals(listOf("unknown", "none", null, null), harness.changes().last().mark())
        }

    fun testAnEditorActionWithARealKeyEventIsTheParticipantsButNotWithout() =
        withSource { harness ->
            myFixture.configureByText("Action.txt", "line<caret>\n")
            performEditorAction("EditorDuplicate", keyEvent())
            assertEquals(listOf("participant", "editor_action", null, null), harness.changes().last().mark())

            val before = harness.changes().size
            performEditorAction("EditorDuplicate", null)
            assertTrue("the action changed the document", harness.changes().size > before)
            assertEquals(listOf("unknown", "none", null, null), harness.changes().last().mark())
        }

    fun testAStudyAgentWriteIsAttributedToItsRunAndChat() =
        withSource { harness ->
            myFixture.configureByText("Agent.txt", "")
            val path = myFixture.file.virtualFile.path
            assertEquals(AgentWriteIntents.BeginResult.RECORDED, harness.source.writeIntents.begin("i-1", path, "chat-1", "run-1"))
            insertProgrammatically()
            assertEquals(listOf("study_agent", "agent_write", "run-1", "chat-1"), harness.changes().last().mark())
            // The envelope run stays null; the mark carries the run.
            assertNull(harness.changes().last().agentRunId)
        }

    fun testTypingIntoAFileTheAgentIsWritingIsAConflict() =
        withSource { harness ->
            myFixture.configureByText("Conflict.txt", "")
            harness.source.writeIntents.begin("i-1", myFixture.file.virtualFile.path, "chat-1", "run-1")
            myFixture.type("z")
            assertEquals(listOf("unknown", "conflict", null, null), harness.changes().last().mark())
        }

    /** R4 / owner decision: two study agents writing at once are each attributed to their own chat. */
    fun testParallelChatsAreEachAttributedToTheirOwnChat() =
        withSource { harness ->
            val first = myFixture.configureByText("ChatOne.txt", "")
            val firstEditor = myFixture.editor
            harness.source.writeIntents.begin("i-a", first.virtualFile.path, "chat-a", "run-1")
            val second = myFixture.configureByText("ChatTwo.txt", "")
            val secondEditor = myFixture.editor
            harness.source.writeIntents.begin("i-b", second.virtualFile.path, "chat-b", "run-1")

            WriteCommandAction.runWriteCommandAction(project) { firstEditor.document.insertString(0, "a") }
            WriteCommandAction.runWriteCommandAction(project) { secondEditor.document.insertString(0, "b") }
            val (changeA, changeB) = harness.changes().takeLast(2)
            assertEquals(listOf("study_agent", "agent_write", "run-1", "chat-a"), changeA.mark())
            assertEquals(listOf("study_agent", "agent_write", "run-1", "chat-b"), changeB.mark())

            // Both chats writing the same file: the run is known, the chat is not.
            harness.source.writeIntents.begin("i-c", first.virtualFile.path, "chat-b", "run-1")
            WriteCommandAction.runWriteCommandAction(project) { firstEditor.document.insertString(0, "c") }
            assertEquals(listOf("study_agent", "agent_write", "run-1", null), harness.changes().last().mark())

            // Another run's intent on the same file: ambiguous, never one of them.
            harness.source.writeIntents.begin("i-d", first.virtualFile.path, "chat-x", "run-2")
            WriteCommandAction.runWriteCommandAction(project) { firstEditor.document.insertString(0, "d") }
            assertEquals(listOf("unknown", "ambiguous", null, null), harness.changes().last().mark())
        }

    fun testASaveInsideAUserActionIsTheParticipantsAndOneTheAgentAnnouncedIsTheAgents() =
        withSource { harness ->
            myFixture.configureByText("Saved.txt", "")
            val document = myFixture.editor.document
            insertProgrammatically("1")
            insideUserAction { FileDocumentManager.getInstance().saveDocument(document) }
            assertEquals(listOf("participant", "user_action", null, null), harness.saves().last().mark())

            insertProgrammatically("2")
            FileDocumentManager.getInstance().saveDocument(document)
            assertEquals(listOf("unknown", "none", null, null), harness.saves().last().mark())

            harness.source.writeIntents.begin("i-1", myFixture.file.virtualFile.path, "chat-1", "run-1")
            insertProgrammatically("3")
            FileDocumentManager.getInstance().saveDocument(document)
            assertEquals(listOf("study_agent", "agent_write", "run-1", "chat-1"), harness.saves().last().mark())
        }

    fun testARunIsTheParticipantsOnlyWhenAUserActionScheduledIt() =
        withSource { harness ->
            myFixture.configureByText("Runner.txt", "")
            // The source's own listener, not the project bus: the stand-in environments below
            // must not reach the platform's run listeners (they would call into the mocks).
            val execution = harness.source.executionListener
            val byUser = io.mockk.mockk<com.intellij.execution.runners.ExecutionEnvironment>(relaxed = true)
            val byTool = io.mockk.mockk<com.intellij.execution.runners.ExecutionEnvironment>(relaxed = true)
            val handler = io.mockk.mockk<com.intellij.execution.process.ProcessHandler>(relaxed = true)

            insideUserAction { execution.processStartScheduled("Run", byUser) }
            execution.processStartScheduled("Run", byTool)
            execution.processStarted("Run", byUser, handler)
            execution.processStarted("Run", byTool, handler)
            execution.processTerminated("Run", byUser, handler, 0)

            val runs = harness.events.filter { it.eventType == CanonicalEventTypes.IDE_RUN_EXECUTED }
            assertEquals(3, runs.size)
            assertEquals(listOf("participant", "user_action", null, null), runs[0].mark())
            assertEquals(listOf("unknown", "none", null, null), runs[1].mark())
            assertEquals(listOf("participant", "user_action", null, null), runs[2].mark())
            assertEquals("finished", runs[2].payload["phase"])
        }

    fun testAReloadFromDiskIsNeverTheParticipants() =
        withSource { harness ->
            myFixture.configureByText("Reloaded.txt", "on disk")
            val document = myFixture.editor.document
            insertProgrammatically("unsaved ")
            val before = harness.changes().size
            insideUserAction { FileDocumentManager.getInstance().reloadFromDisk(document) }
            assertTrue("the reload changed the document", harness.changes().size > before)
            assertEquals(listOf("unknown", "disk_reload", null, null), harness.changes().last().mark())
        }

    fun testTheOtherAgentHeuristicIsOffByDefaultAndYieldsToOurWritesInFlight() =
        withSource { harness ->
            val property = IntellijIdeActivitySource.OTHER_AGENT_HEURISTIC_PROPERTY
            val previous = System.getProperty(property)
            // This test's own frames stand in for AI Assistant's on the stack.
            harness.source.aiAssistantFramePrefixes = listOf(IdeActorPlatformTest::class.java.name)
            try {
                myFixture.configureByText("Other.txt", "")
                System.clearProperty(property)
                insertProgrammatically()
                assertEquals(listOf("unknown", "none", null, null), harness.changes().last().mark())

                System.setProperty(property, "true")
                insertProgrammatically()
                assertEquals(listOf("other_agent", "ai_assistant", null, null), harness.changes().last().mark())

                // A study agent write in flight elsewhere: never guess another agent.
                harness.source.writeIntents.begin("i-1", "/somewhere/else/File.kt", "chat-1", "run-1")
                insertProgrammatically()
                assertEquals(listOf("unknown", "none", null, null), harness.changes().last().mark())

                // Typing is the participant's even with the frame on the stack.
                myFixture.type("t")
                assertEquals(listOf("participant", "typing", null, null), harness.changes().last().mark())
            } finally {
                if (previous == null) System.clearProperty(property) else System.setProperty(property, previous)
            }
        }

    /**
     * End to end through the real IPC endpoint: the proxy's notice reaches the window's
     * registry with the endpoint's own run, the change is attributed to it, and the path is
     * nowhere in the spooled bytes.
     */
    fun testAnIpcWriteIntentMarksTheChangeAndThePathNeverReachesTheSpool() =
        withSource { harness ->
            val canaryName = "CanaryAgentPath${UUID.randomUUID().toString().replace("-", "")}"
            myFixture.configureByText("$canaryName.txt", "")
            val path = myFixture.file.virtualFile.path
            val spool = DurableSpool(Files.createTempDirectory("write-intent-e2e"))
            val server =
                ResearchSpoolIpcServer(
                    spool,
                    "cap-e2e",
                    eventContext = SpoolEventContext("study", "enrollment", "session-actor", agentRunId = "run-ipc"),
                    writeIntents = harness.source.writeIntents,
                )
            try {
                val url = server.endpointUrl.removeSuffix(ResearchSpoolIpcServer.SPOOL_PATH) + ResearchSpoolIpcServer.WRITE_INTENT_PATH
                val notice = canonicalJson(linkedMapOf("op" to "begin", "intent_id" to "i-e2e", "acp_session_id" to "chat-e2e", "path" to path))
                val response =
                    HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(url))
                            .header(ResearchSpoolIpcServer.CAPABILITY_HEADER, server.capability)
                            .POST(HttpRequest.BodyPublishers.ofString(notice))
                            .build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                assertEquals(200, response.statusCode())
                insertProgrammatically()
                val change = harness.changes().last()
                assertEquals(listOf("study_agent", "agent_write", "run-ipc", "chat-e2e"), change.mark())

                harness.events.forEach { spool.append(it) }
                spool.pending().forEach { record ->
                    assertFalse("the path leaked into a spooled event", record.canonicalJson.contains(canaryName))
                }
                assertFalse(harness.source.writeIntents.toString().contains(canaryName))
            } finally {
                server.close()
            }
        }

    /** Issue 22, review 3.1: a participant's non-editor action (Reformat, Rename, a quick fix) during an open intent. */
    fun testANonEditorUserActionOnAFileTheAgentIsWritingIsAConflict() =
        withSource { harness ->
            myFixture.configureByText("Reformatted.txt", "")
            harness.source.writeIntents.begin("i-1", myFixture.file.virtualFile.path, "chat-1", "run-1")
            insideUserAction { insertProgrammatically() }
            assertEquals(listOf("unknown", "conflict", null, null), harness.changes().last().mark())

            // Without the intent the same action is not the participant's edit either (no editor evidence).
            harness.source.writeIntents.clear()
            insideUserAction { insertProgrammatically() }
            assertEquals(listOf("unknown", "none", null, null), harness.changes().last().mark())
        }

    /** Issue 22, review 3.1: AI Assistant applies a study agent's write through the document, never by a reload. */
    fun testAReloadOfAFileTheAgentIsWritingIsNeverTheAgents() =
        withSource { harness ->
            myFixture.configureByText("ReloadedDuringIntent.txt", "on disk")
            val document = myFixture.editor.document
            insertProgrammatically("unsaved ")
            harness.source.writeIntents.begin("i-1", myFixture.file.virtualFile.path, "chat-1", "run-1")
            val before = harness.changes().size
            FileDocumentManager.getInstance().reloadFromDisk(document)
            assertTrue("the reload changed the document", harness.changes().size > before)
            assertEquals(listOf("unknown", "disk_reload", null, null), harness.changes().last().mark())
        }

    /** Issue 22, review 3.2: the action topic is application-wide; another window's action is not this window's. */
    fun testAnActionInAnotherProjectIsNotThisProjectsUserAction() =
        withSource { harness ->
            myFixture.configureByText("OtherWindow.txt", "")
            val document = myFixture.editor.document
            val otherProject = io.mockk.mockk<com.intellij.openapi.project.Project>(relaxed = true)
            val action = object : AnAction() {
                override fun actionPerformed(e: AnActionEvent) = Unit
            }
            val otherContext =
                com.intellij.openapi.actionSystem.DataContext { dataId ->
                    if (dataId == com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT.name) otherProject else null
                }
            val event = AnActionEvent.createFromAnAction(action, keyEvent(), ActionPlaces.KEYBOARD_SHORTCUT, otherContext)
            // The source's own listener, not the application bus: the platform's action listeners
            // would call into the stand-in project.
            val listener = harness.source.actionListener
            insertProgrammatically("1")
            listener.beforeActionPerformed(action, event)
            try {
                FileDocumentManager.getInstance().saveDocument(document)
            } finally {
                listener.afterActionPerformed(action, event, AnActionResult.PERFORMED)
            }
            assertEquals(listOf("unknown", "none", null, null), harness.saves().last().mark())
        }

    /** Issue 22, review 1.1: with nothing subscribed, a keystroke computes no mark and opens no window. */
    fun testWithoutASubscriberAKeystrokeComputesNothing() {
        val source = IntellijIdeActivitySource(project)
        val clockReads = java.util.concurrent.atomic.AtomicInteger()
        source.monotonicMs = {
            clockReads.incrementAndGet()
            System.nanoTime() / 1_000_000L
        }
        try {
            myFixture.configureByText("Unsubscribed.txt", "")
            myFixture.type("abc")
            performEditorAction("EditorDuplicate", keyEvent())
            assertEquals("per-keystroke work with no subscriber", 0, clockReads.get())
        } finally {
            Disposer.dispose(source)
        }
    }

    /**
     * Issue 23 item 7 (Opus L3): an editor action in another window on a document both windows show is
     * still evidence for that document (matched by identity), so it is never credited to a study agent.
     */
    fun testAnEditorActionInAnotherWindowOnASharedDocumentIsStillEvidence() =
        withSource { harness ->
            myFixture.configureByText("Shared.txt", "line\n")
            val otherProject = io.mockk.mockk<com.intellij.openapi.project.Project>(relaxed = true)
            val editor = myFixture.editor
            val action = ActionManager.getInstance().getAction("EditorDuplicate")
            val otherWindow =
                com.intellij.openapi.actionSystem.DataContext { dataId ->
                    when (dataId) {
                        com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT.name -> otherProject
                        com.intellij.openapi.actionSystem.CommonDataKeys.EDITOR.name -> editor
                        com.intellij.openapi.actionSystem.CommonDataKeys.HOST_EDITOR.name -> editor
                        else -> null
                    }
                }
            val listener = harness.source.actionListener
            fun editInOtherWindow() {
                val event = AnActionEvent.createFromAnAction(action, keyEvent(), ActionPlaces.KEYBOARD_SHORTCUT, otherWindow)
                listener.beforeActionPerformed(action, event)
                try {
                    insertProgrammatically()
                } finally {
                    listener.afterActionPerformed(action, event, AnActionResult.PERFORMED)
                }
            }

            harness.source.writeIntents.begin("i-1", myFixture.file.virtualFile.path, "chat-1", "run-1")
            editInOtherWindow()
            assertEquals(listOf("unknown", "conflict", null, null), harness.changes().last().mark())

            harness.source.writeIntents.clear()
            editInOtherWindow()
            assertEquals(listOf("participant", "editor_action", null, null), harness.changes().last().mark())
        }

    /** Issue 23 item 9 (Gemini L4): with nothing subscribed, a save does no project lookup (a ReadAction on the EDT). */
    fun testWithoutASubscriberASaveLooksNothingUp() {
        val source = IntellijIdeActivitySource(project)
        val lookups = java.util.concurrent.atomic.AtomicInteger()
        source.projectContentCheck = {
            lookups.incrementAndGet()
            true
        }
        try {
            myFixture.configureByText("UnsubscribedSave.txt", "")
            insertProgrammatically("x")
            FileDocumentManager.getInstance().saveDocument(myFixture.editor.document)
            assertEquals("project lookups with no subscriber", 0, lookups.get())
        } finally {
            Disposer.dispose(source)
        }
    }

    /**
     * Issue 24 item 5 (Opus L4): a non-editor action in another window (Rename, Reformat) during an intent
     * on the file: the change is never the study agent's, nor the participant's.
     */
    fun testAnotherWindowsActionDuringAnIntentNeverLeavesTheChangeToTheAgent() =
        withSource { harness ->
            myFixture.configureByText("RenamedElsewhere.txt", "")
            val document = myFixture.editor.document
            val otherProject = io.mockk.mockk<com.intellij.openapi.project.Project>(relaxed = true)
            val action = object : AnAction() {
                override fun actionPerformed(e: AnActionEvent) = Unit
            }
            val otherWindow =
                com.intellij.openapi.actionSystem.DataContext { dataId ->
                    if (dataId == com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT.name) otherProject else null
                }
            val listener = harness.source.actionListener
            fun inOtherWindow(block: () -> Unit) {
                val event = AnActionEvent.createFromAnAction(action, keyEvent(), ActionPlaces.KEYBOARD_SHORTCUT, otherWindow)
                listener.beforeActionPerformed(action, event)
                try {
                    block()
                } finally {
                    listener.afterActionPerformed(action, event, AnActionResult.PERFORMED)
                }
            }

            harness.source.writeIntents.begin("i-1", myFixture.file.virtualFile.path, "chat-1", "run-1")
            inOtherWindow { insertProgrammatically("a") }
            assertEquals(listOf("unknown", "conflict", null, null), harness.changes().last().mark())
            inOtherWindow { FileDocumentManager.getInstance().saveDocument(document) }
            assertEquals(listOf("unknown", "conflict", null, null), harness.saves().last().mark())

            harness.source.writeIntents.clear()
            inOtherWindow { insertProgrammatically("b") }
            assertEquals(listOf("unknown", "none", null, null), harness.changes().last().mark())
            inOtherWindow { FileDocumentManager.getInstance().saveDocument(document) }
            assertEquals(listOf("unknown", "none", null, null), harness.saves().last().mark())
        }

    /** Issue 24 item 5: another window's editor action is evidence for its own documents only, never this window's user action. */
    fun testAnotherWindowsEditorActionIsNotThisWindowsUserAction() =
        withSource { harness ->
            myFixture.configureByText("SavedDuringOtherEdit.txt", "")
            val document = myFixture.editor.document
            val otherProject = io.mockk.mockk<com.intellij.openapi.project.Project>(relaxed = true)
            val otherWindow =
                com.intellij.openapi.actionSystem.DataContext { dataId ->
                    if (dataId == com.intellij.openapi.actionSystem.CommonDataKeys.PROJECT.name) otherProject else null
                }
            val listener = harness.source.actionListener
            val editorAction = ActionManager.getInstance().getAction("EditorDuplicate")
            val editorEvent = AnActionEvent.createFromAnAction(editorAction, keyEvent(), ActionPlaces.KEYBOARD_SHORTCUT, otherWindow)
            insertProgrammatically("c")
            listener.beforeActionPerformed(editorAction, editorEvent)
            try {
                FileDocumentManager.getInstance().saveDocument(document)
            } finally {
                listener.afterActionPerformed(editorAction, editorEvent, AnActionResult.PERFORMED)
            }
            assertEquals(listOf("unknown", "none", null, null), harness.saves().last().mark())
        }
}
