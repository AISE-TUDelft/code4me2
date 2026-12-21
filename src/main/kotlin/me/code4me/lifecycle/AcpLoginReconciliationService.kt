package me.code4me.lifecycle

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.code4me.research.lifecycle.ResearchLogoutHook
import me.code4me.research.session.ResearchReconciliationResult
import me.code4me.research.session.ResearchSessionService
import me.code4me.services.agent.ParticipantSetupStep
import me.code4me.services.agent.getParticipantAgentSetupService
import me.code4me.services.agent.mayPrepareDeveloperAgents
import me.code4me.services.app.getAppService
import me.code4me.services.project.getProjectTokenService
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.LOGIN_EXPIRED_PROPERTY
import me.code4me.services.state.TOKEN_PROPERTY
import me.code4me.services.state.TokenRemovalReason
import me.code4me.services.state.getAuthState
import me.code4me.utils.api.activateOrCreateProject
import me.code4me.utils.notification.AcpPreparationLease
import me.code4me.utils.notification.getAcpPreparationProgress
import java.beans.PropertyChangeEvent
import java.beans.PropertyChangeListener

fun getAcpLoginReconciliationService(project: Project): AcpLoginReconciliationService = project.service()

internal enum class ReconciliationAttemptResult {
    COMPLETE,
    RETRY,
}

internal fun interface ReconciliationTask {
    fun cancel()
}

internal interface ReconciliationScheduler {
    fun execute(task: () -> Unit)

    fun schedule(delayMs: Long, task: () -> Unit): ReconciliationTask

    fun dispose()
}

private class CoroutineReconciliationScheduler : ReconciliationScheduler {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun execute(task: () -> Unit) {
        scope.launch { task() }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): ReconciliationTask {
        val job: Job = scope.launch {
            delay(delayMs)
            task()
        }
        return ReconciliationTask { job.cancel() }
    }

    override fun dispose() {
        scope.cancel()
    }
}

/**
 * Serializes login reconciliation for one project.
 *
 * A generation changes on every login/logout. Work that finishes after its
 * generation became stale is cleaned up before a newer generation may run.
 * Duplicate triggers are folded into one follow-up attempt, and successful
 * generations remain quiet until authentication changes.
 *
 * A cleanup carries the auth token generation a restore of the quarantined
 * spool is bound to, or `null` for none. Transitions folded into one cleanup
 * keep it only while every one of them was restorable; disposal never has one.
 */
internal class AcpLoginReconciliationController(
    private val scheduler: ReconciliationScheduler,
    private val attempt: ((() -> Boolean) -> ReconciliationAttemptResult),
    private val cleanup: (quarantine: Boolean, restoreGeneration: Long?) -> Unit,
    private val retryDelaysMs: List<Long> = DEFAULT_RETRY_DELAYS_MS,
    private val onPreparingChanged: (Boolean) -> Unit = {},
    /** The live state: whether the stored login is marked expired now ([AuthSettings.isLoginExpired]). */
    private val isLoginExpired: () -> Boolean = { false },
) {
    private val lock = Any()

    /**
     * Moves with every change of the login's expiry seen here ([loginExpiryChanged], [loginExpired],
     * [loginConfirmed]); an attempt started before a change never ends its generation (issue 27).
     */
    private var expiryVersion = 0L
    private var disposed = false
    private var started = false
    private var authenticated = false
    private var generation = 0L
    private var completedGeneration = -1L
    private var running = false
    private var rerunRequested = false
    private var cleanupVersion = 0L
    private var cleanupQuarantine = false

    /** The restore generation of the cleanup requested last; `null` once a non-restorable transition joined it. */
    private var cleanupRestoreGeneration: Long? = null

    /** True while a requested cleanup was not yet read by [runCleanupLoop]: a new transition folds into it. */
    private var cleanupRequestUnread = false
    private var retryIndex = 0
    private var retryTask: ReconciliationTask? = null

    fun start(initiallyAuthenticated: Boolean) {
        val runGeneration = synchronized(lock) {
            if (disposed || started) return
            started = true
            authenticated = initiallyAuthenticated
            generation++
            if (authenticated) reportPreparing(true)
            if (authenticated) generation else null
        }
        runGeneration?.let(::requestRun)
    }

    /**
     * @param restoreGeneration for a transition that may let the next sign-in
     * restore the quarantined spool (a token replaced while one was stored, or a
     * stored login the server refused), the token generation of that sign-in;
     * `null` for every other transition (a deliberate sign-out among them).
     */
    fun authenticationChanged(
        isAuthenticated: Boolean,
        restoreGeneration: Long? = null,
    ) {
        var scheduleCleanup = false
        val runGeneration: Long?
        synchronized(lock) {
            if (disposed) return
            if (!started) started = true
            val wasAuthenticated = authenticated
            generation++
            authenticated = isAuthenticated
            reportPreparing(false)
            if (authenticated) reportPreparing(true)
            completedGeneration = -1L
            retryIndex = 0
            retryTask?.cancel()
            retryTask = null
            rerunRequested = isAuthenticated && running
            if (!isAuthenticated || wasAuthenticated) {
                // Folded into a cleanup not yet run: restorable only while every transition was.
                cleanupRestoreGeneration =
                    if (cleanupRequestUnread && cleanupRestoreGeneration == null) null else restoreGeneration
                cleanupRequestUnread = true
                cleanupVersion++
                cleanupQuarantine = true
                if (!running) {
                    running = true
                    scheduleCleanup = true
                }
            }
            runGeneration = if (isAuthenticated && !scheduleCleanup) generation else null
        }
        if (scheduleCleanup) scheduler.execute(::runCleanupLoop)
        runGeneration?.let(::requestRun)
    }

    /**
     * The stored login was marked expired (issue 26): this generation asks the server nothing
     * more. A retry waiting is cancelled, the preparation feedback ends, and session readiness
     * does not start an attempt; an attempt still running ends by itself
     * ([reconcileUnlessLoginExpired]). A new token starts a new generation as before.
     */
    fun loginExpired() {
        synchronized(lock) { stopForExpiredLoginLocked() }
    }

    /** The same login was stored again and its expiry ended (no token event): reconcile again. */
    fun loginConfirmed() {
        val runGeneration = synchronized(lock) { resumeLocked() } ?: return
        requestRun(runGeneration)
    }

    /**
     * The login's expiry changed (`LOGIN_EXPIRED_PROPERTY`, issue 27): acts on the live state read
     * under the controller lock, never on the event's value, which may arrive late (it is fired
     * outside the auth lock) or out of order. Expired: stopped as [loginExpired]; signed in and not
     * expired: one more attempt as [loginConfirmed], also when one is running (its result then
     * does not end the generation).
     */
    fun loginExpiryChanged() {
        val runGeneration =
            synchronized(lock) {
                if (isLoginExpired()) {
                    stopForExpiredLoginLocked()
                    null
                } else {
                    resumeLocked()
                }
            } ?: return
        requestRun(runGeneration)
    }

    private fun stopForExpiredLoginLocked() {
        if (disposed || !started || !authenticated) return
        expiryVersion++
        retryTask?.cancel()
        retryTask = null
        retryIndex = 0
        rerunRequested = false
        if (!running) completedGeneration = generation
        reportPreparing(false)
    }

    /** The generation to run once more, or `null` when there is none. */
    private fun resumeLocked(): Long? {
        if (disposed || !started || !authenticated) return null
        expiryVersion++
        completedGeneration = -1L
        retryIndex = 0
        reportPreparing(true)
        return generation
    }

    /** Session readiness or an explicit retry signal. */
    fun trigger() {
        val currentGeneration = synchronized(lock) {
            if (disposed || !started || !authenticated || completedGeneration == generation) return
            generation
        }
        requestRun(currentGeneration)
    }

    fun dispose() {
        var quarantine = false
        val cleanupNow = synchronized(lock) {
            if (disposed) return
            disposed = true
            generation++
            authenticated = false
            reportPreparing(false)
            cleanupVersion++
            // A disposal never restores: a cleanup still to run carries no restore generation.
            cleanupRestoreGeneration = null
            cleanupRequestUnread = true
            retryTask?.cancel()
            retryTask = null
            rerunRequested = false
            // Disposal is not a logout: only an auth change opts cleanup into
            // quarantining the spool. A plain project close must keep unuploaded
            // events adoptable by a later session.
            quarantine = cleanupQuarantine
            !running
        }
        if (cleanupNow) {
            safeCleanup(quarantine, null)
            scheduler.dispose()
        }
    }

    private fun requestRun(requestedGeneration: Long) {
        synchronized(lock) {
            if (
                disposed || !authenticated || requestedGeneration != generation ||
                completedGeneration == generation
            ) {
                return
            }
            retryTask?.cancel()
            retryTask = null
            if (running) {
                rerunRequested = true
                return
            }
            running = true
            val version = expiryVersion
            scheduler.execute { runAttempt(requestedGeneration, version) }
        }
    }

    private fun runAttempt(
        attemptGeneration: Long,
        attemptExpiryVersion: Long,
    ) {
        val result =
            try {
                attempt { isCurrent(attemptGeneration) }
            } catch (_: Exception) {
                ReconciliationAttemptResult.RETRY
            } catch (_: LinkageError) {
                ReconciliationAttemptResult.RETRY
            } catch (_: Throwable) {
                // A thrown Error (e.g. AssertionError from an injected test runtime)
                // must still re-arm the retry instead of stranding the reconciler.
                ReconciliationAttemptResult.RETRY
            }

        var stale = false
        var runImmediately = false
        var retryDelay: Long? = null
        synchronized(lock) {
            if (!isCurrentLocked(attemptGeneration)) {
                stale = true
            } else if (
                result == ReconciliationAttemptResult.COMPLETE && attemptExpiryVersion != expiryVersion &&
                !runCatching(isLoginExpired).getOrDefault(false)
            ) {
                // The expiry changed while this attempt ran (it may have completed for a login that
                // was expired then) and the login is live now: one more attempt, never the end.
                running = false
                rerunRequested = false
                runImmediately = true
            } else if (result == ReconciliationAttemptResult.COMPLETE || runCatching(isLoginExpired).getOrDefault(false)) {
                // An attempt that failed after the login was marked expired ends the generation too:
                // nothing is retried with a refused login; the next sign-in starts again (issue 28).
                running = false
                completedGeneration = attemptGeneration
                rerunRequested = false
                retryIndex = 0
                reportPreparing(false)
            } else if (rerunRequested) {
                running = false
                rerunRequested = false
                runImmediately = true
            } else {
                running = false
                retryDelay = retryDelaysMs[retryIndex.coerceAtMost(retryDelaysMs.lastIndex)]
                retryIndex = (retryIndex + 1).coerceAtMost(retryDelaysMs.lastIndex)
            }
        }

        if (stale) {
            runCleanupLoop()
        } else if (runImmediately) {
            requestRun(attemptGeneration)
        } else {
            retryDelay?.let { scheduleRetry(attemptGeneration, it) }
        }
    }

    /** Runs transition cleanup on the serial worker before any newer attempt. */
    private fun runCleanupLoop() {
        while (true) {
            // Each invocation uses the latest quarantine intent: an auth-change
            // cleanup quarantines, while the final dispose pass inherits the
            // already-reset flag so a plain project close never quarantines.
            val (version, quarantine, restoreGeneration) =
                synchronized(lock) {
                    cleanupRequestUnread = false
                    Triple(cleanupVersion, cleanupQuarantine, cleanupRestoreGeneration)
                }
            safeCleanup(quarantine, restoreGeneration)
            var runGeneration: Long? = null
            var disposeScheduler = false
            val repeatCleanup = synchronized(lock) {
                if (cleanupVersion != version) {
                    true
                } else {
                    running = false
                    rerunRequested = false
                    cleanupQuarantine = false
                    cleanupRestoreGeneration = null
                    if (disposed) {
                        disposeScheduler = true
                    } else if (authenticated) {
                        runGeneration = generation
                    }
                    false
                }
            }
            if (repeatCleanup) continue
            if (disposeScheduler) scheduler.dispose() else runGeneration?.let(::requestRun)
            return
        }
    }

    private fun safeCleanup(
        quarantine: Boolean,
        restoreGeneration: Long?,
    ) {
        try {
            cleanup(quarantine, restoreGeneration)
        } catch (_: Exception) {
            // Cleanup is best-effort, but controller serialization must always advance.
        } catch (_: LinkageError) {
            // A partially unloaded plugin must not strand the project controller.
        }
    }

    private fun scheduleRetry(attemptGeneration: Long, delayMs: Long) {
        synchronized(lock) {
            if (!isCurrentLocked(attemptGeneration) || completedGeneration == generation || running) return
            retryTask = scheduler.schedule(delayMs) {
                synchronized(lock) { retryTask = null }
                requestRun(attemptGeneration)
            }
        }
    }

    private fun isCurrent(attemptGeneration: Long): Boolean =
        synchronized(lock) { isCurrentLocked(attemptGeneration) }

    private fun isCurrentLocked(attemptGeneration: Long): Boolean =
        !disposed && authenticated && attemptGeneration == generation

    private fun reportPreparing(preparing: Boolean) {
        runCatching { onPreparingChanged(preparing) }
    }

    companion object {
        internal val DEFAULT_RETRY_DELAYS_MS = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L, 60_000L, 300_000L)
    }
}

/**
 * The token generation whose sign-in may restore the research spool a token
 * change quarantines, read inside the synchronous token event, or `null`:
 *
 * - T1, a token replaced while one was stored: the new token's generation,
 *   which [me.code4me.services.state.AuthSettings.setToken] already published;
 * - T2, the stored login removed after the server answered HTTP 401
 *   ([TokenRemovalReason.LOGIN_REFUSED]): the removal's generation plus one,
 *   the generation of the very next sign-in;
 * - anything else (a deliberate sign-out, a first sign-in): `null`.
 */
internal fun restoreGenerationOf(
    replacedToken: String?,
    newToken: String?,
    currentGeneration: Long,
    removalReason: TokenRemovalReason,
): Long? =
    when {
        !newToken.isNullOrBlank() -> if (!replacedToken.isNullOrBlank()) currentGeneration else null
        removalReason == TokenRemovalReason.LOGIN_REFUSED -> currentGeneration + 1
        else -> null
    }

/**
 * [restoreGenerationOf] for one token event of [auth], read inside the event
 * itself (the token change is synchronous and holds [auth]'s lock); `null`
 * when anything about it cannot be read, and while a privacy erase runs
 * ([eraseInFlight]): what the erase deletes is never restored, also when the
 * cleanup of a login refused meanwhile only runs after the erase ended.
 */
internal fun restoreGenerationFor(
    event: PropertyChangeEvent,
    auth: AuthSettings,
    eraseInFlight: () -> Boolean = ResearchLogoutHook::isEraseInFlight,
): Long? =
    runCatching {
        if (eraseInFlight()) return@runCatching null
        restoreGenerationOf(
            replacedToken = event.oldValue as? String,
            newToken = event.newValue as? String,
            currentGeneration = auth.tokenGeneration(),
            removalReason = auth.lastTokenRemovalReason(),
        )
    }.getOrNull()

/**
 * The reconciliation's listener for [me.code4me.services.state.LOGIN_EXPIRED_PROPERTY]: the event
 * only says that the expiry changed; the controller reads the live state (issue 27).
 */
internal fun loginExpiryListenerFor(controller: AcpLoginReconciliationController): PropertyChangeListener =
    PropertyChangeListener { controller.loginExpiryChanged() }

/**
 * One reconciliation attempt that never asks the server with a login it refused (issue 26): an
 * expired login ([me.code4me.services.state.AuthSettings.isLoginExpired]) completes the attempt
 * without a request, and so does a session request that found it expired. The generation then
 * waits for a new sign-in (a token event) or the same login stored again
 * ([AcpLoginReconciliationController.loginConfirmed]). Any other failure is rethrown (a retry).
 */
internal fun reconcileUnlessLoginExpired(
    loginExpired: () -> Boolean,
    acquireSession: () -> Unit,
    reconcile: () -> ReconciliationAttemptResult,
): ReconciliationAttemptResult {
    if (loginExpired()) return ReconciliationAttemptResult.COMPLETE
    try {
        acquireSession()
    } catch (failure: Exception) {
        if (loginExpired()) return ReconciliationAttemptResult.COMPLETE
        throw failure
    }
    return reconcile()
}

/**
 * Activates the project in the current server session, then reconciles research; `null` when
 * the activation is not ready (the attempt retries).
 *
 * Every ACP grant (the research proxy's included) needs the project activated, and the research
 * reconciliation registers the research ACP entry and starts the study session. They used to
 * overlap (the activation on the common ForkJoinPool): when the activation failed, the attempt
 * retried with the entry already registered, and a chat started before the retry had its
 * grants refused with HTTP 401. Serial again, as before the optimization: the activation is one
 * request (none once the project is activated in this server session), small next to the agent
 * preparation it now precedes.
 */
internal fun reconcileProjectThenResearch(
    activateProject: () -> Boolean,
    reconcileResearch: () -> ResearchReconciliationResult,
): ResearchReconciliationResult? {
    if (!activateProject()) return null
    return reconcileResearch()
}

/** Persistent, project-scoped owner for post-login research/direct ACP setup. */
@Service(Service.Level.PROJECT)
class AcpLoginReconciliationService(private val project: Project) : Disposable {
    private val log = thisLogger()
    private val authState = getAuthState()
    private val appService = getAppService()
    private val scheduler = CoroutineReconciliationScheduler()
    private val preparationProgress = getAcpPreparationProgress(project)
    private var automaticPreparation: AcpPreparationLease? = null
    private val controller =
        AcpLoginReconciliationController(
            scheduler = scheduler,
            attempt = ::reconcile,
            cleanup = ::cleanupProject,
            onPreparingChanged = { preparing ->
                if (preparing) {
                    if (automaticPreparation == null) automaticPreparation = preparationProgress.acquire()
                } else {
                    automaticPreparation?.finish()
                    automaticPreparation = null
                }
            },
            isLoginExpired = { authState.isLoginExpired() },
        )
    private val authListener =
        PropertyChangeListener { event ->
            val token = event.newValue as? String
            if (!token.isNullOrBlank()) {
                // A new login is a new server session: the project activation
                // stored from the previous session no longer authorizes grants.
                runCatching { getProjectTokenService(project).setActivated(false) }
            }
            preparationProgress.cancelAll()
            controller.authenticationChanged(!token.isNullOrBlank(), restoreGenerationFor(event, authState))
        }
    private val loginExpiryListener = loginExpiryListenerFor(controller)
    private val sessionReadyListener: () -> Unit = { controller.trigger() }
    private var started = false
    private var disposed = false

    @Synchronized
    fun start() {
        if (disposed || started || project.isDisposed) return
        started = true
        authState.addPropertyChangeListener(TOKEN_PROPERTY, authListener)
        authState.addPropertyChangeListener(LOGIN_EXPIRED_PROPERTY, loginExpiryListener)
        appService.addSessionReadyListener(sessionReadyListener)
        controller.start(authState.isAuthenticated())
    }

    private fun reconcile(isCurrent: () -> Boolean): ReconciliationAttemptResult {
        if (!isCurrent() || project.isDisposed) return ReconciliationAttemptResult.RETRY
        // The token notification is synchronous and precedes session acquisition.
        // Acquire here as part of the retry loop so a failed UI/startup handoff
        // can recover without another login or project reopen. A login the server
        // refused is not asked with again (issue 26).
        val result =
            reconcileUnlessLoginExpired(
                loginExpired = { authState.isLoginExpired() },
                acquireSession = { appService.acquireSessionForReconciliation() },
            ) { reconcileInSession(isCurrent) }
        if (authState.isLoginExpired()) log.info("The stored login has expired; ACP reconciliation waits for a new sign-in")
        return result
    }

    private fun reconcileInSession(isCurrent: () -> Boolean): ReconciliationAttemptResult {
        if (!isCurrent() || project.isDisposed) return ReconciliationAttemptResult.RETRY
        val research =
            reconcileProjectThenResearch(
                activateProject = ::ensureProjectActivated,
                reconcileResearch = { ResearchSessionService.getInstance(project).reconcileFromServer(isCurrent) },
            )
        if (research == null) {
            log.info("Project activation is not ready; ACP reconciliation will retry")
            return ReconciliationAttemptResult.RETRY
        }
        return when (research) {
            is ResearchReconciliationResult.Unavailable -> {
                log.info("Research membership is not ready; ACP reconciliation will retry")
                ReconciliationAttemptResult.RETRY
            }
            is ResearchReconciliationResult.StudyOwned -> {
                if (research.shouldRetry) {
                    log.info("Research ACP setup is not ready; reconciliation will retry")
                    ReconciliationAttemptResult.RETRY
                } else {
                    // Participant setup observes the now-authoritative study
                    // context and registers only its auth bridge, never the
                    // direct managed ACP entry.
                    reconcileOrdinarySetup(isCurrent)
                }
            }
            is ResearchReconciliationResult.NoEnrollment,
            is ResearchReconciliationResult.Terminal,
            -> reconcileOrdinarySetup(isCurrent)
        }
    }

    private fun ensureProjectActivated(): Boolean {
        val tokens = getProjectTokenService(project)
        if (tokens.isActivated() && tokens.hasProjectToken()) return true
        return runCatching { activateOrCreateProject(project, log) }
            .onFailure { log.warn("Managed project activation is not ready", it) }
            .isSuccess && tokens.isActivated() && tokens.hasProjectToken()
    }

    private fun reconcileOrdinarySetup(isCurrent: () -> Boolean): ReconciliationAttemptResult {
        if (!isCurrent() || project.isDisposed) return ReconciliationAttemptResult.RETRY
        val setup = getParticipantAgentSetupService()
        val status = setup.prepare(project)
        if (!isCurrent() || project.isDisposed) {
            // This attempt became stale (logout) or the project closed while setup
            // registered: do not leak the registration into the next generation.
            runCatching { setup.unregister(project) }
            return ReconciliationAttemptResult.RETRY
        }
        return when (status.step) {
            ParticipantSetupStep.READY, ParticipantSetupStep.STUDY_ACTIVE -> {
                if (status.step == ParticipantSetupStep.READY && mayPrepareDeveloperAgents(status)) {
                    setup.prepareDeveloperAgents(project)
                }
                ReconciliationAttemptResult.COMPLETE
            }
            ParticipantSetupStep.SIGN_IN, ParticipantSetupStep.PREPARE_AGENT -> {
                // Needs the user (sign in, install JetBrains AI Assistant, Repair
                // agent): retrying cannot change it, and would keep the
                // "Preparing Code4Me agent" balloon up forever for an ordinary
                // (non-study) setup. The settings page offers Prepare/Repair.
                log.info("Managed participant ACP setup needs the user (${status.step}): ${status.message}")
                ReconciliationAttemptResult.COMPLETE
            }
            ParticipantSetupStep.CHECK_SERVER -> {
                log.info("Managed participant ACP setup is not ready (${status.step}); reconciliation will retry")
                ReconciliationAttemptResult.RETRY
            }
        }
    }

    /**
     * [quarantine] is true only for an auth change (logout/account switch), where
     * stopped research contexts must have their spool quarantined. On a plain
     * project close it is false: the platform disposes the research service
     * separately with quarantine disabled, so unuploaded events stay adoptable.
     * [restoreGeneration] lets the sign-in of that generation restore the
     * quarantined spool once it proved it is the same participant.
     */
    private fun cleanupProject(
        quarantine: Boolean,
        restoreGeneration: Long?,
    ) {
        if (quarantine) {
            runCatching { project.getServiceIfCreated(ResearchSessionService::class.java)?.onLogout(restoreGeneration) }
                .onFailure { log.warn("Research cleanup after auth change failed", it) }
        }
        runCatching { getParticipantAgentSetupService().unregister(project) }
            .onFailure { log.warn("Managed ACP cleanup after auth change failed", it) }
    }

    @Synchronized
    override fun dispose() {
        if (disposed) return
        disposed = true
        if (started) {
            authState.removePropertyChangeListener(TOKEN_PROPERTY, authListener)
            authState.removePropertyChangeListener(LOGIN_EXPIRED_PROPERTY, loginExpiryListener)
            appService.removeSessionReadyListener(sessionReadyListener)
        }
        controller.dispose()
    }
}
