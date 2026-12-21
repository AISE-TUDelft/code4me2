package me.code4me.research.testing

import com.intellij.openapi.diagnostic.Logger
import me.code4me.services.state.AuthState
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/**
 * Test-only switches for the e2e UI layer's fault steps (issue 11,
 * `evidence/11-e2e-plugin-needs.md` of the study-hardening run):
 *
 * - [SPOOL_JOURNAL_ENV] `CODE4ME_UI_SPOOL_JOURNAL=<file>`: every event id a spool appends is also
 *   appended to that file, one id per line, never rewritten or compacted. Event ids only, never a
 *   payload, so the gate can tell which ids the spool recorded after compaction removed them.
 * - [COMPACTION_PAUSE_ENV] `CODE4ME_UI_COMPACTION_PAUSE_MS=<ms>`: a compaction waits that long after
 *   it wrote `spool.log.tmp` and before it replaces `spool.log`, so a kill lands inside it.
 * - [SPOOL_MAX_BYTES_ENV] `CODE4ME_UI_SPOOL_MAX_BYTES=<bytes>`: the quota of the spools the plugin
 *   opens ([me.code4me.research.spool.DurableSpool.forDirectory]) instead of the 128 MiB default.
 *
 * **Inert in a participant's IDE.** The environment is read only when this IDE was started by the
 * IntelliJ Platform Gradle plugin (`runIde`, `runIdeForUiTests`), the same check that scopes the
 * credential item ([AuthState.isSandboxIde]: `idea.required.plugins.id` is set). An installed IDE
 * never has that property, so there every switch stays off even if the variables are set.
 * Resolved once, at first use; afterwards a hook point costs one field read ([INERT] when off).
 */
internal class UiTestHooks private constructor(
    /** The journal file, or `null` (off). */
    val spoolJournal: Path?,
    /** The pause inside a compaction in milliseconds, `0` when off. */
    val compactionPauseMs: Long,
    /** The quota of plugin-opened spools, or `null` (the product default). */
    val spoolMaxBytes: Long?,
) {
    /** Whether any switch is on. */
    val isActive: Boolean
        get() = spoolJournal != null || compactionPauseMs > 0 || spoolMaxBytes != null

    /**
     * Append [eventIds] to the journal, one per line; a no-op when the journal is off. Ids only,
     * never a payload. Never throws: the journal must never change what the spool does.
     */
    fun journal(eventIds: Collection<String>) {
        val target = spoolJournal ?: return
        if (eventIds.isEmpty()) return
        val text = StringBuilder(eventIds.size * 40)
        for (id in eventIds) {
            if (id.isNotBlank() && id.none { it == '\n' || it == '\r' }) text.append(id).append('\n')
        }
        if (text.isEmpty()) return
        runCatching {
            synchronized(JOURNAL_LOCK) {
                FileOutputStream(target.toFile(), true).use { output ->
                    output.write(text.toString().toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                }
            }
        }
    }

    /** Wait [compactionPauseMs] inside a compaction; a no-op when off. */
    fun pauseInsideCompaction() {
        val pause = compactionPauseMs
        if (pause <= 0) return
        try {
            Thread.sleep(pause)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun toString(): String =
        "UiTestHooks(journal=${spoolJournal != null}, compactionPauseMs=$compactionPauseMs, spoolMaxBytes=$spoolMaxBytes)"

    companion object {
        const val SPOOL_JOURNAL_ENV: String = "CODE4ME_UI_SPOOL_JOURNAL"
        const val COMPACTION_PAUSE_ENV: String = "CODE4ME_UI_COMPACTION_PAUSE_MS"
        const val SPOOL_MAX_BYTES_ENV: String = "CODE4ME_UI_SPOOL_MAX_BYTES"

        /** Longest pause honoured (10 minutes): a typo must not hang a compaction for days. */
        const val MAX_COMPACTION_PAUSE_MS: Long = 600_000L

        /** Every switch off: what a participant's IDE always gets. */
        val INERT: UiTestHooks = UiTestHooks(null, 0L, null)

        private val JOURNAL_LOCK = Any()

        @Volatile private var resolved: UiTestHooks? = null

        /** The hooks of this IDE, resolved once ([resolve] with the real system properties and environment). */
        fun current(): UiTestHooks =
            resolved ?: resolve(System::getProperty, System::getenv).also { hooks ->
                resolved = hooks
                if (hooks.isActive) {
                    // Names only: a sandbox log says which switches the gate turned on.
                    runCatching { Logger.getInstance(UiTestHooks::class.java).warn("Code4Me UI-test switches active in this sandbox IDE: $hooks") }
                }
            }

        /**
         * The hooks for a JVM with these system properties and environment: [INERT] unless the
         * sandbox check holds ([AuthState.isSandboxIde]). Invalid values leave their switch off.
         */
        fun resolve(
            property: (String) -> String?,
            env: (String) -> String?,
        ): UiTestHooks {
            if (!AuthState.isSandboxIde(property)) return INERT
            val journal =
                env(SPOOL_JOURNAL_ENV)?.trim()?.takeIf { it.isNotEmpty() }?.let { runCatching { Path.of(it) }.getOrNull() }
            val pause =
                env(COMPACTION_PAUSE_ENV)?.trim()?.toLongOrNull()?.takeIf { it > 0 }?.coerceAtMost(MAX_COMPACTION_PAUSE_MS) ?: 0L
            val maxBytes = env(SPOOL_MAX_BYTES_ENV)?.trim()?.toLongOrNull()?.takeIf { it > 0 }
            val hooks = UiTestHooks(journal, pause, maxBytes)
            return if (hooks.isActive) hooks else INERT
        }

        /** Test seam: switches for one test (a [DurableSpool] can also be given its own). Not for product code. */
        internal fun forTest(
            spoolJournal: Path? = null,
            compactionPauseMs: Long = 0L,
            spoolMaxBytes: Long? = null,
        ): UiTestHooks = UiTestHooks(spoolJournal, compactionPauseMs, spoolMaxBytes)
    }
}
