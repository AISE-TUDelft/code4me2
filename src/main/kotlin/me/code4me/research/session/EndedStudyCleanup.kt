package me.code4me.research.session

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SimplePersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import me.code4me.research.bootstrap.EndedEnrollment
import me.code4me.research.bootstrap.EnrollmentDiscovery
import me.code4me.research.proxy.AcpHostRegistration
import me.code4me.research.proxy.StaleResearchEntrySweep
import me.code4me.research.proxy.sweepStaleResearchEntries
import me.code4me.research.telemetry.sha256Hex
import me.code4me.services.agent.AcpRegistryVfs
import me.code4me.services.agent.AcpRegistryWriter
import me.code4me.utils.notification.AuthNotificationConfig
import java.nio.file.Path

/**
 * The ended enrollments the participant has been told about, application-wide, so the notice
 * shows once per enrollment across projects, windows and restarts. Only a non-reversible key of
 * each enrollment is stored, never the id. Machine-local: the notice is about this machine's AI
 * Chat entries, so Settings Sync must not carry the record to another machine.
 */
@Service
@State(
    name = "ResearchEndedStudyNotices",
    storages = [Storage("code4me-research-notices.xml", roamingType = RoamingType.DISABLED)],
)
class EndedStudyNotices : SimplePersistentStateComponent<EndedStudyNoticeState>(EndedStudyNoticeState()) {
    /** `true` for the first caller for [enrollmentId] only, until [release]d. */
    @Synchronized
    fun claim(enrollmentId: String): Boolean = state.addNotified(keyOf(enrollmentId))

    /** Give a [claim] back when its notice could not be shown, so a later reconciliation shows it. */
    @Synchronized
    fun release(enrollmentId: String) {
        state.removeNotified(keyOf(enrollmentId))
    }

    private fun keyOf(enrollmentId: String): String = sha256Hex("code4me.research.ended-study-notice.v1:$enrollmentId").take(32)
}

/** Persisted state for [EndedStudyNotices]. */
class EndedStudyNoticeState : BaseState() {
    var notified by stringSet()

    /**
     * Adds [key] to [notified]; `true` when it was not there yet. An in-place change of the set is
     * invisible to the platform, so the state is marked modified for the next settings save
     * (through the public, protected [incrementModificationCount], not the internal
     * `intIncrementModificationCount`).
     */
    fun addNotified(key: String): Boolean {
        if (!notified.add(key)) return false
        incrementModificationCount()
        return true
    }

    /** Removes [key] from [notified]; `true` when it was there. Marks the state modified like [addNotified]. */
    fun removeNotified(key: String): Boolean {
        if (!notified.remove(key)) return false
        incrementModificationCount()
        return true
    }
}

/**
 * After a decided membership check, removes this plugin's ACP entries that outlived their study
 * or their IDE ([sweepStaleResearchEntries]) and tells the participant once per ended study, but
 * only about an entry removed just now or this project's own ended enrollment. Only the first
 * notice says an agent was removed from AI Chat, because only there the sweep confirmed it.
 * Best-effort: nothing here affects the reconciliation, and the work runs on [runInBackground],
 * never the calling thread.
 */
internal class EndedStudyCleanup(
    private val registryPath: () -> Path,
    private val researchRoot: () -> Path,
    private val notices: () -> EndedStudyNotices,
    private val announce: (String) -> Unit,
    private val runInBackground: (() -> Unit) -> Unit,
    private val sweep: (AcpRegistryWriter, String, String?, Set<String>, Path) -> Result<StaleResearchEntrySweep> =
        { writer, ownEntryName, active, ended, root -> sweepStaleResearchEntries(writer, ownEntryName, active, ended, root) },
) {
    private val log = thisLogger()

    /** Sweep the registry for [discovery], which must not be [EnrollmentDiscovery.Unavailable]. */
    fun afterDiscovery(
        ownEntryName: String,
        discovery: EnrollmentDiscovery,
    ) {
        val active = (discovery as? EnrollmentDiscovery.Active)?.enrollmentId
        val ended = discovery.ended
        if (active == null && ended.isEmpty()) return
        inBackground {
            val path = registryPath()
            val result = sweep(AcpRegistryWriter(path), ownEntryName, active, ended.map { it.enrollmentId }.toSet(), researchRoot())
            result.onFailure { log.warn("Stale research agent entries could not be removed from the ACP registry: ${it.message}") }
            val swept = result.getOrNull() ?: return@inBackground
            if (swept.removed == 0) return@inBackground
            AcpRegistryVfs.afterWrite(path)
            log.info(
                "Removed ${swept.removed} stale research agent entries from the ACP registry " +
                    "(${swept.removedEnded} of ended studies, ${swept.removedDead} without a live capability, " +
                    "${swept.removedOwnerGone} of IDE processes that are gone; " +
                    "secret files: ${swept.secretFilesLeft} left in place, ${swept.secretFilesOutside} not ours to delete)",
            )
            tellOnce(ended.filter { it.enrollmentId in swept.endedEnrollmentIds }, removedFromAiChat = true)
        }
    }

    /**
     * This project's own enrollment [enrollmentId] turned out to be ended: tell the participant
     * once. Neutral: this project's entry may be replaced (a new enrollment), not removed yet (no
     * manager), or its removal may have failed.
     */
    fun ownEnrollmentEnded(
        enrollmentId: String?,
        discovery: EnrollmentDiscovery,
    ) {
        val ended = discovery.ended.firstOrNull { it.enrollmentId == enrollmentId } ?: return
        inBackground { tellOnce(listOf(ended), removedFromAiChat = false) }
    }

    /**
     * Claim each enrollment before showing, so two projects reconciling at once never both tell;
     * a claim whose notice could not be shown is released for a later reconciliation.
     */
    private fun tellOnce(
        ended: List<EndedEnrollment>,
        removedFromAiChat: Boolean,
    ) {
        val store = notices()
        val claimed = ended.filter { store.claim(it.enrollmentId) }
        val message = endedStudyNotice(claimed, removedFromAiChat) ?: return
        try {
            announce(message)
        } catch (error: Throwable) {
            claimed.forEach { store.release(it.enrollmentId) }
            throw error
        }
    }

    private fun inBackground(task: () -> Unit) {
        runInBackground {
            try {
                task()
            } catch (error: Exception) {
                log.warn("Cleaning up after an ended study failed: ${error.message}")
            } catch (_: LinkageError) {
                // A partially unloaded plugin must not break the reconciliation thread.
            }
        }
    }

    companion object {
        fun forProject(project: Project): EndedStudyCleanup =
            EndedStudyCleanup(
                registryPath = AcpHostRegistration::defaultRegistryPath,
                researchRoot = ::defaultResearchSessionRoot,
                notices = { service<EndedStudyNotices>() },
                announce = { message ->
                    NotificationGroupManager
                        .getInstance()
                        .getNotificationGroup(AuthNotificationConfig.NOTIFICATION_GROUP_ID)
                        .createNotification("Code4Me study ended", message, NotificationType.INFORMATION)
                        .notify(project.takeUnless { it.isDisposed })
                },
                runInBackground = { task -> ApplicationManager.getApplication()?.executeOnPooledThread(Runnable { task() }) },
            )
    }
}

/**
 * The participant notice for [ended] (already claimed), or `null` when there is nothing new to
 * tell. Only [removedFromAiChat] (the sweep confirmed it removed their entries) says so.
 */
internal fun endedStudyNotice(
    ended: List<EndedEnrollment>,
    removedFromAiChat: Boolean,
): String? {
    val one = if (removedFromAiChat) "; its agent was removed from AI Chat." else ". Code4Me no longer collects data for it."
    return when (ended.size) {
        0 -> null
        1 ->
            ended.single().studyName?.let { "The study “${StringUtil.escapeXmlEntities(it.take(120))}” has ended$one" }
                ?: "A study you took part in has ended$one"
        else ->
            "${ended.size} studies you took part in have ended" +
                if (removedFromAiChat) "; their agents were removed from AI Chat." else ". Code4Me no longer collects data for them."
    }
}
