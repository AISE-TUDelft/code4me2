package me.code4me.research.ide

import me.code4me.research.telemetry.FieldClassifier
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Locale

/**
 * Who made an IDE event (decision 09, `decisions/09-actor-attribution-design.md` of the
 * study-hardening run).
 *
 * Every `ide.*` event carries four payload keys: [IdePayloadKey.ACTOR_KIND],
 * [IdePayloadKey.ACTOR_REASON], [IdePayloadKey.ACTOR_RUN_ID] and
 * [IdePayloadKey.ACTOR_SESSION_ID]. The keys are deliberately not called `actor`:
 * both privacy filters classify a bare `actor` as unclassifiable/content and would drop
 * the field (plugin) or reject the event (server), while the four names read as
 * BEHAVIORAL on both sides.
 *
 * A wrong mark must fail towards [IdeActorKind.UNKNOWN], never towards the participant
 * or a study agent, and a mark problem never drops an event. The mark is computed in the
 * listener, before the collector builds the event and mints its id, and is never
 * rewritten afterwards (exactly-once depends on the stored bytes never changing).
 */
enum class IdeActorKind(val wire: String) {
    PARTICIPANT("participant"),
    STUDY_AGENT("study_agent"),
    OTHER_AGENT("other_agent"),
    UNKNOWN("unknown"),
    ;

    companion object {
        /** The kind a wire value names exactly, or `null` (no case folding: `Participant` is not a kind). */
        fun fromWire(raw: Any?): IdeActorKind? = entries.firstOrNull { it.wire == raw }
    }
}

/** Why an event got its [IdeActorKind]; a closed set so the slot can never carry free text. */
enum class IdeActorReason(val wire: String) {
    /** Between `beforeEditorTyping` and `afterEditorTyping` of the changed document. */
    TYPING("typing"),

    /** An `EditorAction` or `$Undo`/`$Redo`/`$Paste`/`$Cut`/`$Delete` with a real key or mouse event. */
    EDITOR_ACTION("editor_action"),

    /** Any action performed with a real key or mouse event (file and run events). */
    USER_ACTION("user_action"),

    /** A study agent's `fs/write_text_file`, announced by the proxy before the host saw it. */
    AGENT_WRITE("agent_write"),

    /** An AI Assistant frame on the stack and nothing of ours in flight (flag-guarded heuristic). */
    AI_ASSISTANT("ai_assistant"),

    /** The document was reloaded from disk (VCS, an external tool, a local agent write). */
    DISK_RELOAD("disk_reload"),

    /** Participant evidence and a study agent's write intent for the same change. */
    CONFLICT("conflict"),

    /** Write intents of more than one run match the change. */
    AMBIGUOUS("ambiguous"),

    /** No evidence at all. */
    NONE("none"),
    ;

    companion object {
        fun fromWire(raw: Any?): IdeActorReason? = entries.firstOrNull { it.wire == raw }
    }
}

/** Evidence that the participant's own input made a change. */
enum class ParticipantEvidence(val reason: IdeActorReason) {
    TYPING(IdeActorReason.TYPING),
    EDITOR_ACTION(IdeActorReason.EDITOR_ACTION),
    USER_ACTION(IdeActorReason.USER_ACTION),
}

/** A study agent's write intent that matches a change: its run and its chat (ACP session). */
data class AgentWriteMatch(
    val runId: String?,
    val sessionId: String?,
)

/** The actor mark of one IDE event. Run and chat ids are only ever set for a study agent. */
data class IdeActor(
    val kind: IdeActorKind,
    val reason: IdeActorReason,
    val runId: String? = null,
    val sessionId: String? = null,
) {
    /** The mark as signal metadata (the collector sanitizes it again). */
    fun toMetadata(): Map<String, Any?> {
        val metadata =
            linkedMapOf<String, Any?>(
                IdePayloadKey.ACTOR_KIND.key to kind.wire,
                IdePayloadKey.ACTOR_REASON.key to reason.wire,
            )
        if (kind == IdeActorKind.STUDY_AGENT) {
            sanitizeId(runId)?.let { metadata[IdePayloadKey.ACTOR_RUN_ID.key] = it }
            sanitizeId(sessionId)?.let { metadata[IdePayloadKey.ACTOR_SESSION_ID.key] = it }
        }
        return metadata
    }

    companion object {
        val UNKNOWN: IdeActor = IdeActor(IdeActorKind.UNKNOWN, IdeActorReason.NONE)

        /** Matches the server read rule's bound (`ide_actor._MAX_ID_LENGTH`). */
        const val MAX_ID_LENGTH: Int = 256

        private val ID_PATTERN = Regex("^[A-Za-z0-9._:-]{1,$MAX_ID_LENGTH}$")

        /**
         * A run or chat id as it may travel, or `null`: a short opaque token only, never
         * anything shaped like a secret. An invalid id is omitted; the mark itself stays.
         */
        fun sanitizeId(raw: Any?): String? {
            val text = (raw as? String)?.trim() ?: return null
            if (!ID_PATTERN.matches(text)) return null
            if (FieldClassifier.looksSecretValue(text)) return null
            return text
        }
    }
}

/**
 * The pure decision rule (design "Decision for `ide.document.changed`"), shared by every
 * IDE event kind:
 *
 * 1. a matching write intent together with participant evidence, or with any participant
 *    action in progress ([anyUserAction]: Reformat, Rename, a quick fix, which edit without
 *    being an editor action): `unknown/conflict`;
 * 2. a matching write intent together with a disk reload: `unknown/disk_reload` (AI Assistant
 *    applies a study agent's write through the document, never by a reload; issue 22);
 * 3. participant evidence: `participant/<typing|editor_action|user_action>`;
 * 4. matching write intents of exactly one run: `study_agent/agent_write` with that run,
 *    and the chat only when exactly one chat matches; several runs: `unknown/ambiguous`;
 * 5. the flag-guarded AI Assistant frame (the caller checks the flag and that nothing of
 *    ours is in flight): `other_agent/ai_assistant`;
 * 6. a disk reload: `unknown/disk_reload`; otherwise `unknown/none`.
 *
 * [anyUserAction] never makes a change the participant's: it only keeps a study agent from
 * being credited with it. File events pass [ParticipantEvidence.USER_ACTION] or nothing; run
 * events pass the user-action tag taken when the run was scheduled. A reload never carries
 * participant evidence (the caller passes `null`).
 */
object IdeActorRules {
    fun decide(
        participant: ParticipantEvidence?,
        intents: Collection<AgentWriteMatch>,
        aiAssistantFrame: Boolean = false,
        diskReload: Boolean = false,
        anyUserAction: Boolean = false,
    ): IdeActor {
        if (intents.isNotEmpty()) {
            if (participant != null || anyUserAction) return IdeActor(IdeActorKind.UNKNOWN, IdeActorReason.CONFLICT)
            if (diskReload) return IdeActor(IdeActorKind.UNKNOWN, IdeActorReason.DISK_RELOAD)
        }
        if (participant != null) return IdeActor(IdeActorKind.PARTICIPANT, participant.reason)
        if (intents.isNotEmpty()) {
            val runs = intents.map { it.runId }.toSet()
            if (runs.size != 1) return IdeActor(IdeActorKind.UNKNOWN, IdeActorReason.AMBIGUOUS)
            val chats = intents.mapNotNull { it.sessionId }.toSet()
            val chat = chats.singleOrNull()?.takeIf { intents.all { intent -> intent.sessionId != null } }
            return IdeActor(IdeActorKind.STUDY_AGENT, IdeActorReason.AGENT_WRITE, runId = runs.single(), sessionId = chat)
        }
        if (aiAssistantFrame) return IdeActor(IdeActorKind.OTHER_AGENT, IdeActorReason.AI_ASSISTANT)
        if (diskReload) return IdeActor(IdeActorKind.UNKNOWN, IdeActorReason.DISK_RELOAD)
        return IdeActor.UNKNOWN
    }
}

/**
 * The study agents' write intents of one project window, keyed by normalized path.
 *
 * The proxy announces every agent->host `fs/write_text_file` (`begin`) before it forwards
 * the request, and the host's response ends it (`end`); a change to that path inside the
 * window (+ [endGraceMs] after the end) is the study agent's. Intents live **in memory
 * only**: a path is never logged, spooled, put in a status document or a telemetry payload
 * ([toString] carries a count, nothing else). An intent that never ends expires after
 * [openTtlMs]; at most [maxEntries] live at once (a begin beyond that is refused, so its
 * write reads as `unknown`); [clear] runs on deactivation.
 *
 * An `end` that overtakes its `begin` (the proxy gave up waiting on the begin, which the
 * IDE processed later) is remembered for [openTtlMs], so the late begin is recorded as
 * already ended. An `end` of a write the host refused ([end] `immediate`) has no grace.
 *
 * Paths compare case-folded when the file system of the written file ignores case:
 * [caseInsensitive] forces it; `null` asks the file system at [begin] ([caseInsensitiveAt],
 * on the IPC thread) and falls back to [DEFAULT_CASE_INSENSITIVE] when it cannot tell.
 *
 * Thread-safe; every operation is O(entries) under one lock, never I/O except the
 * optional real-path and case resolution in [begin] (the IPC thread, never the EDT). A
 * lookup while no intent is live ([matching]) takes no lock and allocates nothing.
 */
class AgentWriteIntents(
    private val clock: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
    private val caseInsensitive: Boolean? = null,
    private val realPath: (String) -> String? = ::realPathOf,
    private val caseInsensitiveAt: (String) -> Boolean? = ::caseInsensitiveAt,
    private val maxEntries: Int = MAX_ENTRIES,
    private val openTtlMs: Long = OPEN_TTL_MS,
    private val endGraceMs: Long = END_GRACE_MS,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(openTtlMs > 0) { "openTtlMs must be positive" }
        require(endGraceMs >= 0) { "endGraceMs must not be negative" }
    }

    /** Outcome of [begin]. */
    enum class BeginResult {
        RECORDED,

        /** The intent id or the path is not acceptable (relative, too long, malformed). */
        INVALID,

        /** [maxEntries] intents are live: the write will read as `unknown`. */
        FULL,
    }

    private class Entry(
        val keys: Set<String>,
        val folded: Boolean,
        val runId: String?,
        val sessionId: String?,
        val beganAt: Long,
        var endedAt: Long?,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()

    /** `entries.size` as of the last change, read without the lock by [matching] (the EDT fast path). */
    @Volatile private var liveEntries = 0

    /** Intent ids whose `end` arrived before their `begin`, with the time it arrived. */
    private val endedBeforeBegin = LinkedHashMap<String, Long>()

    /** Live (not expired) intents. */
    val size: Int
        get() = synchronized(lock) { purge(clock()); entries.size }

    /**
     * Record that the study agent of [runId] (from the IDE's own IPC context, never a
     * request body) in chat [sessionId] is about to write [path].
     */
    fun begin(
        intentId: String,
        path: String,
        sessionId: String?,
        runId: String?,
    ): BeginResult {
        if (!INTENT_ID_PATTERN.matches(intentId)) return BeginResult.INVALID
        val exact = normalizePath(path, false) ?: return BeginResult.INVALID
        // The agent may name the file through a symlink or in another case than the IDE's
        // VirtualFile path; the resolved form is a second key (resolved here, on the IPC
        // thread, so the EDT lookup never touches the disk).
        val resolved = runCatching { realPath(path) }.getOrNull()
        // Ask the file system of the file the path resolves to whether it ignores case (macOS and
        // Windows volumes can be case-sensitive; a symlink can cross volumes, issue 23); only when
        // it cannot tell, the platform default.
        val folded = caseInsensitive ?: runCatching { caseInsensitiveAt(resolved ?: path) }.getOrNull() ?: DEFAULT_CASE_INSENSITIVE
        val keys = LinkedHashSet<String>()
        keys.add(if (folded) exact.lowercase(Locale.ROOT) else exact)
        resolved?.let { normalizePath(it, folded) }?.let(keys::add)
        val chat = IdeActor.sanitizeId(sessionId)
        val run = IdeActor.sanitizeId(runId)
        synchronized(lock) {
            val now = clock()
            purge(now)
            val endedEarly = endedBeforeBegin.remove(intentId)
            val existing = entries[intentId]
            if (existing == null && entries.size >= maxEntries) return BeginResult.FULL
            entries[intentId] = Entry(keys, folded, run, chat, beganAt = now, endedAt = endedEarly ?: existing?.endedAt)
            liveEntries = entries.size
            return BeginResult.RECORDED
        }
    }

    /**
     * The host answered the write: the intent ends now (+ the grace). [immediate]: the host
     * refused the write (a JSON-RPC error answer), so nothing of it will change the file and the
     * intent ends without the grace (issue 22). False when the id is unknown yet.
     */
    fun end(
        intentId: String,
        immediate: Boolean = false,
    ): Boolean {
        if (!INTENT_ID_PATTERN.matches(intentId)) return false
        synchronized(lock) {
            val now = clock()
            purge(now)
            // An end without grace is an end as long ago as the grace lasts.
            val endedAt = if (immediate) now - endGraceMs - 1 else now
            val entry = entries[intentId]
            if (entry != null) {
                if (entry.endedAt == null || immediate) entry.endedAt = endedAt
                purge(now)
                return true
            }
            if (endedBeforeBegin.size >= maxEntries) endedBeforeBegin.remove(endedBeforeBegin.keys.first())
            endedBeforeBegin[intentId] = endedAt
            return false
        }
    }

    /**
     * The live intents whose path is [path] (a VirtualFile path); empty when none. Runs on the EDT
     * for every document change: with no intent live it returns at once, without normalizing the
     * path, taking the lock or allocating (review 1.1).
     */
    fun matching(path: String): List<AgentWriteMatch> {
        if (liveEntries == 0) return emptyList()
        val exact = normalizePath(path, false) ?: return emptyList()
        var folded: String? = null
        synchronized(lock) {
            if (entries.isEmpty()) return emptyList()
            purge(clock())
            var matches: MutableList<AgentWriteMatch>? = null
            for (entry in entries.values) {
                val key = if (entry.folded) folded ?: exact.lowercase(Locale.ROOT).also { folded = it } else exact
                if (key in entry.keys) {
                    (matches ?: ArrayList<AgentWriteMatch>(2).also { matches = it }).add(AgentWriteMatch(entry.runId, entry.sessionId))
                }
            }
            return matches ?: emptyList()
        }
    }

    /** Whether any study agent write is in flight (for the other-agent heuristic). */
    fun anyLive(): Boolean =
        synchronized(lock) {
            if (entries.isEmpty()) return false
            purge(clock())
            entries.isNotEmpty()
        }

    /**
     * Forget the intents of the study agent run [runId] (its activation ended). The registry is
     * shared by the project window, so another activation's intents stay (review L5).
     */
    fun clearRun(runId: String?) {
        val run = IdeActor.sanitizeId(runId)
        synchronized(lock) {
            entries.values.removeIf { it.runId == run }
            liveEntries = entries.size
        }
    }

    /** Forget every intent (project close). */
    fun clear() {
        synchronized(lock) {
            entries.clear()
            endedBeforeBegin.clear()
            liveEntries = 0
        }
    }

    /** Never a path: only the count. */
    override fun toString(): String = "AgentWriteIntents(live=$size)"

    private fun purge(now: Long) {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val ended = entry.endedAt
            val expired = if (ended != null) now - ended > endGraceMs else now - entry.beganAt >= openTtlMs
            if (expired) iterator.remove()
        }
        liveEntries = entries.size
        val early = endedBeforeBegin.values.iterator()
        while (early.hasNext()) {
            if (now - early.next() >= openTtlMs) early.remove()
        }
    }

    companion object {
        const val MAX_ENTRIES: Int = 512
        const val OPEN_TTL_MS: Long = 120_000L
        const val END_GRACE_MS: Long = 1_000L

        /** Longest path accepted (bytes of a 16 KiB request body are the outer bound). */
        const val MAX_PATH_LENGTH: Int = 4_096

        private const val NANOS_PER_MILLI = 1_000_000L

        private val INTENT_ID_PATTERN = Regex("^[A-Za-z0-9._:-]{1,128}$")
        private val DRIVE_PATTERN = Regex("^[A-Za-z]:/")

        /** macOS (APFS default) and Windows file systems ignore case; Linux does not. */
        val DEFAULT_CASE_INSENSITIVE: Boolean =
            System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT).let { it.startsWith("windows") || it.startsWith("mac") }

        /**
         * A comparable form of an absolute path: `/` separators, no `.`/`..` segments, no
         * repeated or trailing separators, lower case on a case-insensitive file system.
         * `null` for a relative, blank, oversized or NUL-carrying path.
         */
        fun normalizePath(
            raw: String,
            caseInsensitive: Boolean,
        ): String? {
            if (raw.isBlank() || raw.length > MAX_PATH_LENGTH || raw.indexOf('\u0000') >= 0) return null
            val slashed = raw.trim().replace('\\', '/')
            val unc = slashed.startsWith("//")
            val prefix: String
            val rest: String
            when {
                unc -> {
                    prefix = "//"
                    rest = slashed.substring(2)
                }
                slashed.startsWith("/") -> {
                    prefix = "/"
                    rest = slashed.substring(1)
                }
                DRIVE_PATTERN.containsMatchIn(slashed) -> {
                    prefix = slashed.substring(0, 3).uppercase(Locale.ROOT)
                    rest = slashed.substring(3)
                }
                else -> return null
            }
            val segments = ArrayList<String>()
            for (segment in rest.split('/')) {
                when (segment) {
                    "", "." -> Unit
                    ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
                    else -> segments.add(segment)
                }
            }
            val joined = prefix + segments.joinToString("/")
            return if (caseInsensitive) joined.lowercase(Locale.ROOT) else joined
        }

        /**
         * Whether the file system holding [raw] ignores case, or `null` when it cannot tell: the
         * nearest existing element of the path whose name has letters is looked up with its case
         * swapped. Not on the EDT (file system calls).
         */
        fun caseInsensitiveAt(raw: String): Boolean? {
            var current: Path? = runCatching { Path.of(raw) }.getOrNull()?.takeIf { it.isAbsolute } ?: return null
            while (current != null) {
                val name = current.fileName?.toString()
                if (name != null && Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                    val swapped = swapCase(name)
                    if (swapped != name) {
                        val other = current.resolveSibling(swapped)
                        return Files.exists(other, LinkOption.NOFOLLOW_LINKS) && Files.isSameFile(current, other)
                    }
                }
                current = current.parent
            }
            return null
        }

        private fun swapCase(name: String): String =
            buildString(name.length) {
                for (character in name) {
                    append(
                        when {
                            character.isUpperCase() -> character.lowercaseChar()
                            character.isLowerCase() -> character.uppercaseChar()
                            else -> character
                        },
                    )
                }
            }

        /** The path with symlinks resolved (the parent's, for a file that does not exist yet), or `null`. */
        fun realPathOf(raw: String): String? {
            val path = Path.of(raw)
            if (!path.isAbsolute) return null
            if (Files.exists(path)) return path.toRealPath().toString()
            val parent = path.parent ?: return null
            val name = path.fileName ?: return null
            if (!Files.exists(parent)) return null
            return parent.toRealPath().resolve(name).toString()
        }
    }
}
