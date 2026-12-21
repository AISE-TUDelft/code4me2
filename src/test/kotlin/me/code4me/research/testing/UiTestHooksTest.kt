package me.code4me.research.testing

import me.code4me.research.IdSequence
import me.code4me.research.builder
import me.code4me.research.spool.DurableSpool
import me.code4me.research.telemetry.CanonicalEventTypes
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Issue 11: the e2e UI layer's test-only switches. They must be inert in a participant's IDE (no
 * `idea.required.plugins.id`) whatever the environment says, and do exactly their job in a sandbox.
 */
class UiTestHooksTest {
    private val directory: Path = Files.createTempDirectory("ui-test-hooks")
    private val journal: Path = directory.resolve("journal.txt")

    private val everySwitchSet: (String) -> String? = { name ->
        when (name) {
            UiTestHooks.SPOOL_JOURNAL_ENV -> journal.toString()
            UiTestHooks.COMPACTION_PAUSE_ENV -> "1500"
            UiTestHooks.SPOOL_MAX_BYTES_ENV -> "4096"
            else -> null
        }
    }

    /** An installed IDE: the Gradle plugin's property is absent (or blank). */
    private val installedIde: (String) -> String? = { null }
    private val blankSandboxProperty: (String) -> String? = { if (it == "idea.required.plugins.id") "  " else null }
    private val sandboxIde: (String) -> String? = { if (it == "idea.required.plugins.id") "me.code4me" else null }

    @Test
    fun `in an installed IDE every switch is ignored even when its variable is set`() {
        for (property in listOf(installedIde, blankSandboxProperty)) {
            val hooks = UiTestHooks.resolve(property, everySwitchSet)
            assertSame(UiTestHooks.INERT, hooks)
            assertFalse(hooks.isActive)
            assertNull(hooks.spoolJournal, "journal")
            assertEquals(0L, hooks.compactionPauseMs, "compaction pause")
            assertNull(hooks.spoolMaxBytes, "spool quota")
        }
    }

    @Test
    fun `in an installed IDE a spool writes no journal and never pauses a compaction`() {
        val spool = DurableSpool(directory.resolve("spool"))
        spool.uiTestHooks = UiTestHooks.resolve(installedIde, everySwitchSet)
        val builder = builder("acp-proxy", eventIds = IdSequence("inert"))
        val events = List(30) { builder.build(eventType = CanonicalEventTypes.TOOL_STARTED) }
        events.take(10).forEach { spool.append(it) }
        spool.appendAll(events.subList(10, 20))
        spool.appendUniqueBatch(events.subList(20, 30))
        spool.acknowledge(events.map { it.eventId })

        // The longest pause the switch allows (10 minutes) is set: a compaction that honoured it
        // could not finish within the generous bound, however slow the machine.
        val longestPause: (String) -> String? = { name ->
            if (name == UiTestHooks.COMPACTION_PAUSE_ENV) UiTestHooks.MAX_COMPACTION_PAUSE_MS.toString() else everySwitchSet(name)
        }
        spool.uiTestHooks = UiTestHooks.resolve(installedIde, longestPause)
        assertEquals(0L, spool.uiTestHooks.compactionPauseMs)
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
            java.time.Duration.ofSeconds(60),
            org.junit.jupiter.api.function.Executable { spool.compact() },
        ) { "an installed IDE must never pause a compaction" }

        assertFalse(Files.exists(journal), "an installed IDE must never write the journal")
    }

    @Test
    fun `in a sandbox IDE the switches are read, and invalid values leave a switch off`() {
        val hooks = UiTestHooks.resolve(sandboxIde, everySwitchSet)
        assertEquals(journal, hooks.spoolJournal)
        assertEquals(1_500L, hooks.compactionPauseMs)
        assertEquals(4_096L, hooks.spoolMaxBytes)

        assertSame(UiTestHooks.INERT, UiTestHooks.resolve(sandboxIde) { null }, "no variable set: off")
        val invalid =
            UiTestHooks.resolve(sandboxIde) { name ->
                when (name) {
                    UiTestHooks.SPOOL_JOURNAL_ENV -> "   "
                    UiTestHooks.COMPACTION_PAUSE_ENV -> "-5"
                    UiTestHooks.SPOOL_MAX_BYTES_ENV -> "lots"
                    else -> null
                }
            }
        assertSame(UiTestHooks.INERT, invalid)
        val clamped = UiTestHooks.resolve(sandboxIde) { if (it == UiTestHooks.COMPACTION_PAUSE_ENV) "86400000" else null }
        assertEquals(UiTestHooks.MAX_COMPACTION_PAUSE_MS, clamped.compactionPauseMs)
    }

    @Test
    fun `the journal holds every appended event id once, ids only, and outlives compaction`() {
        val spool = DurableSpool(directory.resolve("spool"))
        spool.uiTestHooks = UiTestHooks.resolve(sandboxIde, everySwitchSet)
        val canary = "CANARY_PAYLOAD_7c1e"
        val builder = builder("acp-proxy", eventIds = IdSequence("journal"))
        val events = List(30) { builder.build(eventType = CanonicalEventTypes.TOOL_STARTED, payload = mapOf("text" to canary)) }
        events.take(10).forEach { spool.append(it) }
        spool.appendAll(events.subList(10, 20))
        // A batch with two ids the spool already holds: only the new ones are recorded.
        spool.appendUniqueBatch(events.subList(20, 30) + events.take(2))
        spool.acknowledge(events.map { it.eventId })
        spool.compact()
        assertEquals(0, spool.stats().totalCount, "the compaction removed every record")

        val lines = Files.readAllLines(journal)
        assertEquals(events.map { it.eventId }, lines, "every appended id once, in append order")
        assertFalse(Files.readString(journal).contains(canary), "the journal never holds a payload")
    }

    @Test
    fun `the compaction pause holds a compaction after it wrote spool log tmp and before it replaces the log`() {
        val spoolDirectory = directory.resolve("spool")
        val spool = DurableSpool(spoolDirectory)
        spool.uiTestHooks = UiTestHooks.forTest(compactionPauseMs = 800)
        val builder = builder("acp-proxy", eventIds = IdSequence("pause"))
        val events = List(4) { builder.build(eventType = CanonicalEventTypes.TOOL_STARTED) }
        events.forEach { spool.append(it) }
        spool.acknowledge(events.take(2).map { it.eventId })
        var sawTemporaryWhilePaused = false
        val watcher =
            Thread {
                val deadline = System.nanoTime() + 2_000_000_000L
                while (System.nanoTime() < deadline && !sawTemporaryWhilePaused) {
                    if (Files.exists(spoolDirectory.resolve("spool.log.tmp"))) sawTemporaryWhilePaused = true
                    Thread.sleep(5)
                }
            }.apply { start() }

        val started = System.nanoTime()
        spool.compact()
        val compactionMs = (System.nanoTime() - started) / 1_000_000
        watcher.join(5_000)

        assertTrue(compactionMs >= 800, "the compaction was not held ($compactionMs ms)")
        assertTrue(sawTemporaryWhilePaused, "spool.log.tmp must exist while the compaction is held")
        assertFalse(Files.exists(spoolDirectory.resolve("spool.log.tmp")), "the compaction completed afterwards")
        assertEquals(2, spool.pending().size)
    }

    @Test
    fun `a spool quota from the sandbox applies, and the default otherwise`() {
        assertEquals(4_096L, UiTestHooks.resolve(sandboxIde, everySwitchSet).spoolMaxBytes)
        assertNull(UiTestHooks.resolve(installedIde, everySwitchSet).spoolMaxBytes)
        // DurableSpool.forDirectory uses `spoolMaxBytes ?: DEFAULT_MAX_BYTES`; a small quota behaves like one.
        val small = DurableSpool(directory.resolve("quota"), maxBytes = 4_096L)
        val builder = builder("acp-proxy", eventIds = IdSequence("quota"))
        repeat(40) { small.append(builder.build(eventType = CanonicalEventTypes.TOOL_STARTED)) }
        assertTrue(small.stats().quotaExceeded)
        assertTrue(Files.exists(directory.resolve("quota").resolve(DurableSpool.QUOTA_INDICATOR)))
        assertEquals(40, small.pending().size, "over quota nothing unacknowledged is dropped")
    }
}
