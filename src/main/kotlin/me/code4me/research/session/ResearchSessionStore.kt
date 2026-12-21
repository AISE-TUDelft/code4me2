package me.code4me.research.session

import com.intellij.openapi.application.PathManager
import me.code4me.research.bootstrap.BootstrapRejection
import me.code4me.research.spool.SpoolStats
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import me.code4me.services.agent.LockedFileRetry
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Typed result of an activation attempt; never thrown. */
sealed interface ResearchActivationResult {
    data class Activated(
        val sessionId: String,
        val resumedExistingSession: Boolean,
        val manifestDigest: String,
    ) : ResearchActivationResult

    /** A policy/validation block: no collectors and no proxy may run. */
    data class Blocked(
        val reason: StudyBlockReason,
        val detail: String? = null,
        /** Typed server rejection, when the block came from the bootstrap API. */
        val rejection: BootstrapRejection? = null,
    ) : ResearchActivationResult

    /** A transient transport failure; retry later. */
    data class Retryable(val detail: String? = null) : ResearchActivationResult

    /** An unexpected research failure; ordinary plugin behaviour is unaffected. */
    data class Failed(val detail: String? = null) : ResearchActivationResult
}

/** Outcome of renewing the backend sign-in after a refused capability refresh or rotation. */
enum class ReauthenticationResult {
    /** A backend session was acquired: the bootstrap may be retried at once. */
    RENEWED,

    /** The server refused the stored login (HTTP 401), or there is none: only a new sign-in helps. */
    REFUSED,

    /** Anything else (network, server error): retried on the next maintenance tick. */
    FAILED,
}

/** Typed result of a session lifecycle operation; never thrown. */
sealed interface ResearchSessionResult {
    data class Applied(val sessionState: SessionState, val detail: String? = null) : ResearchSessionResult

    data class Rejected(val reason: StudyBlockReason, val detail: String? = null) : ResearchSessionResult
}

/** Typed result of an agent-run operation; never thrown. */
sealed interface AgentRunResult {
    data class Started(val run: AgentRun) : AgentRunResult

    data class Ended(val run: AgentRun) : AgentRunResult

    data class Rejected(val reason: StudyBlockReason, val detail: String? = null) : AgentRunResult
}

/** Typed result of stopping the manager. */
sealed interface ResearchStopResult {
    /**
     * @property finalSessionState the session state after teardown (suspended when
     * a live session may still resume within the revision grace window).
     * @property pendingSpoolRecords bounded count of locally retained events.
     */
    data class Stopped(
        val finalSessionState: SessionState?,
        val pendingSpoolRecords: Int,
        val spoolStats: SpoolStats?,
    ) : ResearchStopResult
}

/** Idle/resume timing derived from a validated manifest, never a compiled constant. */
data class ResearchSessionPolicy(
    val resumeGraceMs: Long,
    val idleTimeoutMs: Long,
) {
    init {
        require(resumeGraceMs > 0) { "resumeGraceMs must be positive" }
        require(idleTimeoutMs > 0) { "idleTimeoutMs must be positive" }
    }
}

/**
 * Resumable, per-enrollment session store. The default implementation is
 * process-local; the durable [FileResearchSessionStore] is what the IDE service
 * injects so a restart inside the resume grace reopens the same session.
 */
interface ResearchSessionStore {
    fun load(enrollmentId: String): ResearchSession?

    fun save(session: ResearchSession)

    fun clear(enrollmentId: String)
}

/** Process-local, thread-safe session store, scoped per execution context. */
class InMemoryResearchSessionStore : ResearchSessionStore {
    private val entries = HashMap<String, ResearchSession>()

    private fun key(enrollmentId: String?, contextId: String?): String? {
        if (enrollmentId == null) return null
        return if (contextId.isNullOrBlank()) enrollmentId else "$enrollmentId::$contextId"
    }

    @Synchronized
    override fun load(enrollmentId: String): ResearchSession? = entries[enrollmentId]

    @Synchronized
    override fun save(session: ResearchSession) {
        val key = key(session.enrollmentId, session.contextId) ?: return
        entries[key] = session
    }

    @Synchronized
    override fun clear(enrollmentId: String) {
        entries.remove(enrollmentId)
    }
}

/** Default durable session directory under the IDE system path. */
fun defaultResearchSessionRoot(): Path = Path.of(PathManager.getSystemPath(), "code4me", "research")

/**
 * File-backed [ResearchSessionStore] used by the IDE service so a research
 * session survives an IDE restart.
 *
 * Each enrollment's session is one canonical-JSON document at
 * `<root>/session-<opaqueKey>.json` (the key is a non-reversible hash, never the
 * raw enrollment id). Saves are atomic: the document is written to a sibling
 * temp file and moved into place, so a crash can never leave a partially
 * written session. Loads are safe: a missing, unreadable, or corrupt document
 * is reported as "no stored session" and never throws, so a damaged store
 * degrades to a fresh session instead of breaking research activation.
 *
 * @property root directory holding the per-enrollment session documents.
 */
class FileResearchSessionStore(
    private val root: Path = defaultResearchSessionRoot(),
) : ResearchSessionStore {
    override fun load(enrollmentId: String): ResearchSession? =
        try {
            val file = fileFor(enrollmentId)
            if (!Files.exists(file)) {
                null
            } else {
                val parsed = parseCanonicalJson(Files.readString(file, StandardCharsets.UTF_8))
                (parsed as? Map<*, *>)?.let { fromCanonicalMap(it) }
            }
        } catch (_: Exception) {
            null
        }

    override fun save(session: ResearchSession) {
        val key = ResearchSessionManager.sessionStoreKey(session.enrollmentId, session.contextId) ?: return
        try {
            Files.createDirectories(root)
            val target = fileFor(key)
            val temporary = Files.createTempFile(root, SESSION_FILE_PREFIX, TEMP_SUFFIX)
            try {
                Files.writeString(temporary, canonicalJson(toCanonicalMap(session)), StandardCharsets.UTF_8)
                // Windows refuses the replace while another reader holds the file open.
                LockedFileRetry.run {
                    try {
                        Files.move(
                            temporary,
                            target,
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: Exception) {
                        Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                }
            } finally {
                Files.deleteIfExists(temporary)
            }
        } catch (_: Exception) {
            // A session-store write failure must never break the research lifecycle.
        }
    }

    override fun clear(enrollmentId: String) {
        try {
            Files.deleteIfExists(fileFor(enrollmentId))
        } catch (_: Exception) {
            // Best effort: a missing file is already cleared.
        }
    }

    private fun fileFor(key: String): Path =
        root.resolve("$SESSION_FILE_PREFIX${ResearchSessionManager.opaqueSessionKey(key)}$SESSION_FILE_EXTENSION")

    private fun toCanonicalMap(session: ResearchSession): Map<String, Any?> =
        linkedMapOf(
            "schema_version" to SESSION_SCHEMA_VERSION,
            "session_id" to session.sessionId,
            "enrollment_id" to session.enrollmentId,
            "study_id" to session.studyId,
            "assignment_id" to session.assignmentId,
            "profile_digest" to session.profileDigest,
            "context_id" to session.contextId,
            "state" to session.state.value,
            "opened_at_epoch_ms" to session.openedAtEpochMs,
            "last_activity_epoch_ms" to session.lastActivityEpochMs,
            "closed_at_epoch_ms" to session.closedAtEpochMs,
            "close_reason" to session.closeReason?.value,
            "resume_generation" to session.resumeGeneration,
        )

    private fun fromCanonicalMap(map: Map<*, *>): ResearchSession? {
        val sessionId = (map["session_id"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val state =
            SessionState.entries.firstOrNull { it.value == map["state"] }
                ?: return null
        val closeReason =
            (map["close_reason"] as? String)?.let { wire ->
                SessionTerminalReason.entries.firstOrNull { it.value == wire }
            }
        return try {
            ResearchSession(
                sessionId = sessionId,
                enrollmentId = map["enrollment_id"] as? String,
                studyId = map["study_id"] as? String,
                assignmentId = map["assignment_id"] as? String,
                profileDigest = map["profile_digest"] as? String,
                contextId = (map["context_id"] as? String) ?: "",
                state = state,
                openedAtEpochMs = (map["opened_at_epoch_ms"] as? Number)?.toLong(),
                lastActivityEpochMs = (map["last_activity_epoch_ms"] as? Number)?.toLong(),
                closedAtEpochMs = (map["closed_at_epoch_ms"] as? Number)?.toLong(),
                closeReason = closeReason,
                resumeGeneration = (map["resume_generation"] as? Number)?.toInt() ?: 0,
            )
        } catch (_: Exception) {
            null
        }
    }

    private companion object {
        const val SESSION_SCHEMA_VERSION = "1"
        const val SESSION_FILE_PREFIX = "session-"
        const val SESSION_FILE_EXTENSION = ".json"
        const val TEMP_SUFFIX = ".tmp"
    }
}
