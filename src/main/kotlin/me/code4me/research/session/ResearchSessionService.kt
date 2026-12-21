package me.code4me.research.session

import com.intellij.ide.plugins.PluginDetailsService
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.project.Project
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.wrapper.CookieAwareApiClient
import me.code4me.research.bootstrap.BootstrapEnvironment
import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.EnrollmentDiscovery
import me.code4me.research.bootstrap.HttpBootstrapTransport
import me.code4me.research.bootstrap.PluginCompatibility
import me.code4me.research.bootstrap.ResearchJoinCodeResolver
import me.code4me.research.actions.ResearchEnrollmentSettings
import me.code4me.research.ide.IntellijIdeActivitySource
import me.code4me.research.lifecycle.HostPreflight
import me.code4me.research.lifecycle.HostPreflightResult
import me.code4me.research.lifecycle.ResearchLogoutHook
import me.code4me.research.proxy.AcpHostRegistration
import me.code4me.research.proxy.PackagedProxyRuntimeResolver
import me.code4me.research.proxy.ProxyPreflight
import me.code4me.research.spool.DurableSpool
import me.code4me.research.spool.QuarantineRestoreClaim
import me.code4me.research.spool.RestorableQuarantines
import me.code4me.research.spool.SpoolUploadResult
import me.code4me.research.session.ParticipantStudyStateV1
import me.code4me.services.agent.runsX64Emulated
import me.code4me.services.app.getAppService
import me.code4me.services.state.getAuthState
import me.code4me.utils.notification.getAcpPreparationProgress
import me.code4me.services.config.getConfig
import me.code4me.services.config.models.ServerConfig
import okhttp3.Call
import java.net.URI
import java.nio.file.Path

/**
 * Thin, project-scoped lifecycle owner for [ResearchSessionManager] (Issue 10).
 *
 * The service exists only to bind the manager to the IntelliJ project lifetime
 * and to the public IDE activity source. All research logic stays in the pure
 * manager. Nothing is collected or launched until [activate] succeeds, so a
 * build without an active study never starts research behaviour.
 *
 * The manager is created lazily and stopped in [dispose], which the platform
 * calls when the project closes.
 */
sealed interface ResearchReconciliationResult {
    /** The research proxy owns ACP setup for this project. */
    data class StudyOwned(val activation: ResearchActivationResult?) : ResearchReconciliationResult {
        val shouldRetry: Boolean
            get() =
                when (activation) {
                    is ResearchActivationResult.Retryable, is ResearchActivationResult.Failed -> true
                    // A runtime hiccup and an operator kill switch both lift on
                    // their own; every other block (including a missing or outdated
                    // AI Assistant) needs the participant and must not start a
                    // retry storm.
                    is ResearchActivationResult.Blocked ->
                        activation.reason == StudyBlockReason.RUNTIME_UNAVAILABLE ||
                            activation.reason == StudyBlockReason.KILL_SWITCH_ENGAGED
                    is ResearchActivationResult.Activated, null -> false
                }
    }

    /** The signed-in account has no research enrollment. */
    data object NoEnrollment : ResearchReconciliationResult

    /** A terminal enrollment no longer owns ACP setup. */
    data class Terminal(val status: String) : ResearchReconciliationResult

    /** Membership could not be decided, so ordinary setup must remain fenced. */
    data class Unavailable(val message: String) : ResearchReconciliationResult
}

/**
 * How a failed re-acquire of the backend session with the stored login counts
 * for the refresh retry gate: only an HTTP 401 means the server refused the
 * stored login, which a new sign-in must fix. Anything else (a network error,
 * a 5xx, another 4xx) is [ReauthenticationResult.FAILED] and retried on the
 * next maintenance tick.
 */
internal fun reauthenticationFailureOf(failure: Throwable): ReauthenticationResult =
    if (failure is ClientException && failure.statusCode == 401) {
        ReauthenticationResult.REFUSED
    } else {
        ReauthenticationResult.FAILED
    }

/**
 * Whether a sign-out may upload the queued records first. Not after a server
 * switch: the upload goes to the old server, and the shared HTTP client attaches
 * whatever sign-in is current. Not while a privacy erase runs: it would upload
 * what is being erased. A context without an origin has no uploader to drain.
 */
internal fun signOutMayUpload(managerOrigin: String?, configuredOrigin: String?, eraseInFlight: Boolean): Boolean =
    !eraseInFlight && (managerOrigin == null || managerOrigin == configuredOrigin)

class ResearchSessionService internal constructor(
    private val project: Project,
    private val discoveryOverride: (() -> EnrollmentDiscovery)?,
    private val managerFactoryOverride: (() -> ResearchSessionManager)?,
    private val enrollmentSettingsOverride: ResearchEnrollmentSettings?,
    private val endedStudyCleanup: EndedStudyCleanup? = null,
    /** The configured backend origin; `null` reads the IDE configuration. Tests switch servers here. */
    private val baseUrlOverride: (() -> String?)? = null,
    /**
     * The auth token generation, for a service whose manager a test builds
     * ([managerFactoryOverride]); without it such a service never restores a
     * quarantined spool. `null` reads the IDE's sign-in state.
     */
    private val tokenGenerationOverride: (() -> Long)? = null,
) : Disposable {
    constructor(project: Project) : this(project, null, null, null, EndedStudyCleanup.forProject(project))

    @Volatile private var manager: ResearchSessionManager? = null
    @Volatile private var managerOrigin: String? = null

    /** The context id of the managers this service builds, once one was built ([contextIdOrNull]). */
    @Volatile private var knownContextId: String? = null
    @Volatile private var eventExecutor: java.util.concurrent.ExecutorService? = null
    @Volatile private var disposed = false

    /**
     * Enrollments the server's membership discovery named for the signed-in
     * account (its active and its ended ones) since it signed in: an erase
     * deletes this context's spools of all of them, not only the one the
     * project-local hint names. Cleared on sign-out, when the account has no
     * membership, and when the server changes, so it never names another
     * account's enrollment.
     */
    @Volatile private var accountEnrollmentIds: Set<String> = emptySet()

    /** The lazily created manager (created on first use). */
    fun manager(): ResearchSessionManager =
        managerOrNull() ?: error("research session service has been disposed")

    private fun managerOrNull(): ResearchSessionManager? = synchronized(this) {
        if (disposed) null else manager ?: buildManager().also { manager = it }
    }

    /** Participant-visible state; safe to call before any activation. */
    fun state(): ParticipantStudyStateV1 = manager().state()

    /** Request manifest validation and session start for [enrollmentId]. */
    fun activate(
        enrollmentId: String,
        isCurrent: () -> Boolean = { true },
        prefetchedDiscovery: EnrollmentDiscovery? = null,
    ): ResearchActivationResult {
        val currentManager = managerOrNull()
            ?: return ResearchActivationResult.Blocked(StudyBlockReason.REVOKED, "research session service has been disposed")
        if (managerFactoryOverride != null) {
            val claim = tokenGenerationOverride?.let { generation -> restoreClaim(generation(), generation) }
            return if (claim == null) {
                currentManager.activate(enrollmentId, isCurrent)
            } else {
                currentManager.activate(enrollmentId, isCurrent, { _, _ -> }, claim)
            }
        }
        val auth = getAuthState()
        val generation = auth.tokenGeneration()
        val origin = getAppService().getAcpRuntimeBaseUrl()
        val claim = restoreClaim(generation) { auth.tokenGeneration() }
        val progress = getAcpPreparationProgress(project)
        val lease = progress.acquire()
        var lastPercent = -1
        progress.update("Preparing your study's agent. You can keep working.", currentManager::cancelPreparation)
        return try {
            currentManager.activate(
                enrollmentId,
                isCurrent = { !disposed && !project.isDisposed && isCurrent() && auth.isAuthenticated() &&
                    auth.tokenGeneration() == generation && getAppService().getAcpRuntimeBaseUrl() == origin },
                progress = { downloaded, total ->
                    val percent = if (total > 0) (downloaded * 100 / total).toInt() else 0
                    if (percent != lastPercent) {
                        lastPercent = percent
                        progress.update("Downloading your study's agent: $percent%. You can keep working.", currentManager::cancelPreparation)
                    }
                },
                restoreClaim = claim,
                prefetchedDiscovery = if (claim == null) prefetchedDiscovery else null,
            )
        } finally {
            lease.finish()
        }
    }


    /**
     * What an activation that starts under the token [generation] may claim of
     * the quarantined spools a sign-out that was not deliberate left: grants
     * bound to that generation and to the server configured now, used only
     * while [currentGeneration] and the configured server are still those.
     * `null` without a configured server.
     */
    private fun restoreClaim(
        generation: Long,
        currentGeneration: () -> Long,
    ): QuarantineRestoreClaim? {
        val origin = resolveConfiguredBaseUrl() ?: return null
        return QuarantineRestoreClaim(generation, origin) {
            runCatching { currentGeneration() == generation && resolveConfiguredBaseUrl() == origin }.getOrDefault(false)
        }
    }

    /** This project's research context id, or `null` when it cannot be derived. */
    private fun contextIdOrNull(): String? =
        knownContextId ?: runCatching { ResearchSessionManager.opaqueContextId(projectKeyForSession()) }.getOrNull()

    /**
     * Revoke the restore grants of this context's quarantined spools, except
     * those of [except]; collection ended for them or the account changed.
     * Never throws.
     */
    private fun revokeRestore(except: String? = null) {
        runCatching { contextIdOrNull()?.let { RestorableQuarantines.revokeContext(it, except) } }
    }

    /**
     * Stop this context's live delivery and quarantine its spool so nothing can
     * upload under the next account (logout/account switch, Issue 03 F13).
     */
    fun quarantine(): Path? =
        try {
            manager().quarantineSpool()
        } catch (_: Exception) {
            null
        }

    /** The server's active enrollment id for this account, or `null`. */
    fun activeServerEnrollmentId(): String? {
        val baseUrl = resolveConfiguredBaseUrl() ?: return null
        return (ResearchJoinCodeResolver(baseUrl).discover() as? EnrollmentDiscovery.Active)?.enrollmentId
    }

    /**
     * Whether a research study currently owns this project's participant setup.
     *
     * Reads only the participant state of this service (session, held manifest,
     * typed block, or live collection), so the check is I/O-free and safe on a
     * background thread. Never throws: any failure is reported as `false` so
     * ordinary managed setup is unaffected.
     */
    fun hasStudyContext(): Boolean =
        try {
            manager?.holdsStudyContext() == true
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }

    /**
     * Membership authority for the manager's pre-bootstrap gate: the signed-in
     * account's enrollment state from `GET /api/research/participants/me`.
     * Never throws; an unconfigured backend or a failed check yields
     * [EnrollmentDiscovery.Unavailable] so the bootstrap API stays
     * authoritative.
     */
    private fun discoverEnrollment(): EnrollmentDiscovery {
        discoveryOverride?.let { return it() }
        val baseUrl = resolveConfiguredBaseUrl() ?: return EnrollmentDiscovery.Unavailable("research backend is not configured")
        return try {
            ResearchJoinCodeResolver(baseUrl).discover()
        } catch (_: Exception) {
            EnrollmentDiscovery.Unavailable("enrollment discovery failed")
        }
    }

    /**
     * Discover the account's server-side membership and act on it (Issue 03 E09).
     *
     * The project-local enrollment id is a hint only: the server's active
     * enrollment wins and replaces it; a terminal enrollment clears the hint and
     * returns blocked; no enrollment clears a stale hint and leaves the component
     * inactive without error; an unreachable server keeps the hint and returns
     * a retryable typed result so ordinary ACP setup remains fenced.
     *
     * A decided membership also starts the background sweep of this plugin's
     * ACP entries that outlived their study ([EndedStudyCleanup]); a hint that
     * names an ended enrollment tells the participant the study ended.
     */
    fun reconcileFromServer(isCurrent: () -> Boolean = { true }): ResearchReconciliationResult {
        if (managerOrigin != null && managerOrigin != resolveConfiguredBaseUrl()) {
            // A server switch ends collection for this context like a sign-out.
            accountEnrollmentIds = emptySet()
            revokeRestore()
            resetManager(quarantine = true, enrollmentHint = enrollmentSettings()?.enrollmentId())
            // The hint names an enrollment of the old server (issue 28).
            forgetEnrollmentHint()
        }
        val settings = enrollmentSettings()
        val discovery = discoverEnrollment()
        if (disposed || !isCurrent()) return ResearchReconciliationResult.Unavailable("research session service is no longer current")
        when (discovery) {
            is EnrollmentDiscovery.Active -> {
                accountEnrollmentIds = accountEnrollmentIds + discovery.enrollmentId + discovery.ended.map { it.enrollmentId }
                // This account's active enrollment is another one: no quarantine of another may be restored.
                revokeRestore(except = discovery.enrollmentId)
            }
            is EnrollmentDiscovery.Terminal -> {
                accountEnrollmentIds = accountEnrollmentIds + discovery.ended.map { it.enrollmentId }
                revokeRestore()
            }
            EnrollmentDiscovery.None -> {
                accountEnrollmentIds = emptySet()
                revokeRestore()
            }
            is EnrollmentDiscovery.Unavailable -> Unit
        }
        // Every enrollment the server reports as ended for this account: nothing this
        // context's proxies spilled for it is imported, whichever enrollment is active.
        val ended = discovery.ended.map { it.enrollmentId }
        if (ended.isNotEmpty()) runCatching { managerOrNull()?.endEnrollments(ended) }
        val cleanup = endedStudyCleanup
        if (cleanup != null && discovery !is EnrollmentDiscovery.Unavailable) {
            val previousEnrollmentId = settings?.enrollmentId() ?: manager?.let { runCatching { it.state().enrollmentId }.getOrNull() }
            runCatching { cleanup.afterDiscovery(ownEntryName(), discovery) }
            runCatching { cleanup.ownEnrollmentEnded(previousEnrollmentId, discovery) }
        }
        return when (discovery) {
            is EnrollmentDiscovery.Active -> {
                settings?.setEnrollmentId(discovery.enrollmentId)
                val currentManager = manager
                val currentState = currentManager?.state()
                if (
                    currentState?.enrollmentId == discovery.enrollmentId &&
                    currentManager?.isActive == true
                ) {
                    // A provisioned study can still be NOT_STARTED until the first
                    // qualifying activity. Its participant state then cannot launch,
                    // but reactivating it would tear down a healthy proxy and mint
                    // another agent run on every auth-bridge retry.
                    // Discovery just answered with the current sign-in, so a retry gate
                    // an expired login left must not delay the next capability refresh.
                    currentManager.authenticationRestored()
                    ResearchReconciliationResult.StudyOwned(activation = null)
                } else {
                    ResearchReconciliationResult.StudyOwned(
                        activate(discovery.enrollmentId, isCurrent, prefetchedDiscovery = discovery),
                    )
                }
            }
            is EnrollmentDiscovery.Terminal -> {
                val endedHint = settings?.enrollmentId()
                settings?.clear()
                // The enrollment ended (stopped study, withdrawal, completion): what its
                // proxies spilled is never imported, the rest of its spool is quarantined,
                // also when no manager activated it since the IDE started.
                resetManager(quarantine = true, enrollmentHint = endedHint)
                ResearchReconciliationResult.Terminal(discovery.status)
            }
            EnrollmentDiscovery.None -> {
                // No membership on the server (including a stale hint from a
                // different account): clear the local id and stay inactive. Collection
                // ends for the hinted context and its spool, spill inbox included, is
                // moved aside like on an account switch.
                val stale = settings?.enrollmentId()
                settings?.clear()
                resetManager(quarantine = true, enrollmentHint = stale)
                ResearchReconciliationResult.NoEnrollment
            }
            is EnrollmentDiscovery.Unavailable -> ResearchReconciliationResult.Unavailable(discovery.message)
        }
    }

    /** Compatibility wrapper retained for callers that only need the activation result. */
    fun reactivateFromServer(): ResearchActivationResult? {
        manager?.retryPreparation()
        return (reconcileFromServer() as? ResearchReconciliationResult.StudyOwned)?.activation
    }

    /** Stop any running participant session (idempotent). */
    fun stop(): ResearchStopResult = manager().stop()

    /**
     * Logout/account-switch cleanup; a later login receives a fresh manager. When
     * [signOutMayUpload] allows it, one bounded upload attempt first ships what is
     * still queued: an upload carries this context's own enrollment capability, so
     * nothing is filed under the next account. What is left is quarantined.
     *
     * @param restoreGeneration for a token change that was not a deliberate
     * sign-out (a token replaced while one was stored, or a stored login the
     * server refused), the token generation of the sign-in that may restore the
     * quarantined copy once it proved it is the same participant
     * ([RestorableQuarantines]); `null` (every other sign-out) revokes what this
     * context could still restore and forgets the project's enrollment hint
     * (issue 28: it is what shows someone with an expired login as a participant;
     * a new sign-in's reconciliation sets it again for a member).
     */
    fun onLogout(restoreGeneration: Long? = null) {
        accountEnrollmentIds = emptySet()
        // Read before anything is decided: an erase that starts (and even ends) while this
        // sign-out drains and quarantines makes it register no grant.
        val eraseEpoch = RestorableQuarantines.eraseEpoch()
        val drain = signOutMayUpload(managerOrigin, resolveConfiguredBaseUrl(), ResearchLogoutHook.isEraseInFlight())
        if (restoreGeneration == null) revokeRestore()
        resetManager(
            quarantine = true,
            drainFirst = drain,
            enrollmentHint = enrollmentSettings()?.enrollmentId(),
            restoreGeneration = restoreGeneration,
            restoreEraseEpoch = eraseEpoch,
        )
        if (restoreGeneration == null) forgetEnrollmentHint()
    }

    /**
     * The manager confirmed that the server revoked [enrollmentId]: the project's
     * enrollment hint is forgotten when it names that enrollment (issue 28).
     */
    internal fun enrollmentRevoked(enrollmentId: String) {
        runCatching { enrollmentSettings()?.takeIf { it.enrollmentId() == enrollmentId }?.clear() }
    }

    /** Forget the project's enrollment hint (after it was used to stop and quarantine or erase the context). */
    private fun forgetEnrollmentHint() {
        runCatching { enrollmentSettings()?.clear() }
    }

    /**
     * Privacy-erase cleanup: stop this context like [onLogout], then delete (not
     * quarantine) its spool so records collected before the erase are never
     * uploaded. Also deleted: this context's spools (spill inbox included, and
     * the copies a sign-out moved aside) of every other enrollment attributed
     * to the signed-in account, that is one the server's membership discovery
     * named for it since it signed in or one this context bootstrapped while it
     * was signed in ([ResearchSessionManager.eraseAccountSpools]). Returns
     * `false` when the context did not stop cleanly or a spool could not be
     * moved aside or deleted; the spool then stays on disk, quarantined when it
     * could be moved.
     */
    fun onErase(): Boolean {
        revokeRestore()
        return resetManager(quarantine = true, discard = true, enrollmentHint = enrollmentSettings()?.enrollmentId())
            .also { forgetEnrollmentHint() }
    }

    override fun dispose() {
        resetManager(quarantine = false, terminal = true)
    }

    /** Stable, opaque project/window key used for context + spool scoping. */
    private fun projectKeyForSession(): String = project.locationHash.ifBlank { project.name }

    /** The context-scoped ACP entry this project's manager registers (see [buildManager]). */
    private fun ownEntryName(): String =
        AcpHostRegistration.contextEntryName(
            ResearchSessionManager.opaqueContextId(projectKeyForSession()),
            project.name,
        )

    /**
     * Context-scoped capability file: the configured path plus this window's
     * opaque context suffix, so two windows never overwrite each other's local
     * IPC credential.
     */
    private fun contextScopedCapabilityFile(configured: Path, contextId: String): Path {
        val name = configured.fileName?.toString().orEmpty().ifBlank { "capability" }
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val extension = if (dot > 0) name.substring(dot) else ""
        val scoped = "$stem-${contextId.removePrefix("ctx-").take(12)}$extension"
        return configured.parent?.resolve(scoped) ?: Path.of(scoped)
    }

    private fun buildManager(): ResearchSessionManager {
        managerFactoryOverride?.let { factory ->
            managerOrigin = resolveConfiguredBaseUrl()
            return factory().also { built ->
                runCatching { built.contextId }.getOrNull()?.takeIf { it.isNotBlank() }?.let { knownContextId = it }
            }
        }
        val origin = resolveConfiguredBaseUrl()
        managerOrigin = origin
        val contextId = ResearchSessionManager.opaqueContextId(projectKeyForSession())
        knownContextId = contextId
        // IDE events are processed off the UI thread (see the manager's
        // eventExecutor): one daemon thread keeps their order.
        val executor =
            java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "code4me-research-events").apply { isDaemon = true }
            }
        eventExecutor?.shutdown()
        eventExecutor = executor
        return ResearchSessionManager(
            eventExecutor = executor,
            projectKey = projectKeyForSession(),
            transport = participantTransport(origin, { environment() }),
            compatibility = pluginCompatibility(),
            // One spool per directory in this process (DurableSpool.forDirectory): the spill
            // import, the session's IPC endpoint and uploader, and an earlier manager still
            // draining share it, so a compaction can never delete another opener's append.
            spoolProvider = { enrollmentId -> DurableSpool.forDirectory(spoolDirectory(enrollmentId)) },
            spoolDirectoryProvider = { enrollmentId -> spoolDirectory(enrollmentId) },
            source = project.getService(IntellijIdeActivitySource::class.java),
            proxyRuntimeResolver =
                PackagedProxyRuntimeResolver.forPlugin(
                    allowDevelopmentRuntime = runtimeSettings()?.allowDevelopmentRuntime() ?: false,
                    developmentInterpreter = runtimeSettings()?.developmentInterpreter(),
                ),
            // Context-scoped entry: one window's registration is never removed by
            // another window's close.
            acpHostRegistration =
                AcpHostRegistration(
                    AcpHostRegistration.defaultRegistryPath(),
                    entryName = AcpHostRegistration.contextEntryName(contextId, project.name),
                ),
            workspacePathProvider = {
                project.basePath?.takeIf { it.isNotBlank() }?.let { runCatching { Path.of(it) }.getOrNull() }
            },
            agentEnvProvider = { managedAgentEnv() },
            capabilityFilePathProvider = {
                runtimeSettings()?.capabilityFilePath()?.let { contextScopedCapabilityFile(it, contextId) }
            },
            byoaAgentCommandProvider = { runtimeSettings()?.byoaAgentCommand() },
            serverBaseUrlProvider = { resolveConfiguredBaseUrl() },
            environmentProvider = { environment() },
            enrollmentDiscoveryProvider = { discoverEnrollment() },
            sessionStore = FileResearchSessionStore(),
            httpClient = CookieAwareApiClient.sharedOkHttpClient,
            hostPreflightProvider = { hostPreflight() },
            reauthenticate = { reacquireBackendSession() },
            loginExpired = { runCatching { getAuthState().isLoginExpired() }.getOrDefault(false) },
            onEnrollmentRevoked = { enrollmentId -> enrollmentRevoked(enrollmentId) },
            proxyPreflight = ProxyPreflight.PRODUCTION,
            // The proxy preflight runs beside the agent self-check on an application pooled
            // thread: both wait on subprocesses, which must never block the common ForkJoinPool.
            preflightExecutor = com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService(),
            // Decision 09: the IPC endpoint records the proxy's write intents where the IDE
            // source that marks IDE events reads them (one project service, one registry).
            agentWriteIntents = project.getService(IntellijIdeActivitySource::class.java).writeIntents,
        )
    }

    /**
     * Re-acquire the backend session with the stored login token when a
     * capability refresh is answered `NOT_AUTHENTICATED`/`NOT_PERMITTED`: the
     * session cookie expires long before the login token does, and without this
     * an expired cookie would end collection for the day. Only a login the
     * server refuses (HTTP 401) is [ReauthenticationResult.REFUSED]; see
     * [reauthenticationFailureOf]. Never throws.
     */
    private fun reacquireBackendSession(): ReauthenticationResult =
        try {
            getAppService().acquireSessionForReconciliation()
            ReauthenticationResult.RENEWED
        } catch (exception: Exception) {
            reauthenticationFailureOf(exception)
        } catch (_: LinkageError) {
            ReauthenticationResult.FAILED
        }

    private fun enrollmentSettings(): ResearchEnrollmentSettings? {
        enrollmentSettingsOverride?.let { return it }
        return try {
            project.getService(ResearchEnrollmentSettings::class.java)
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    /**
     * Returns `false` only when [discard] was requested and the spool stayed on
     * disk instead of being deleted.
     *
     * @param quarantine a sign-out, an account or server switch, no membership,
     * an ended enrollment or an erase: collection ends for this context
     * ([ResearchSessionManager.endCollection]) before anything else, then the
     * manager stops and the spool is moved aside (or deleted, [discard]). A
     * plain project close or IDE shutdown (`false`) keeps what proxies spilled
     * importable: collection was allowed when it was produced.
     * @param enrollmentHint the project-local enrollment id. When no manager was
     * built yet (after a restart, a sign-in or an account switch, before any
     * activation) and the spool must be moved aside or deleted, one is built to
     * reach the hinted context's spool and spill inbox by path; otherwise that
     * inbox would be imported the next time the enrollment activates here.
     * @param restoreGeneration a sign-out that may let the sign-in of this token
     * generation restore the quarantined copy ([onLogout]). A grant is
     * registered only when the sign-out could upload first ([drainFirst]),
     * nothing is erased, the manager was activated in this IDE run (so the
     * server origin it recorded under is known; a manager built only to reach
     * a spool by path never grants, see [ResearchSessionManager.restoreTargetOf]),
     * stopped cleanly and its own activated spool was moved aside, and no
     * erase ran since [restoreEraseEpoch] was read.
     */
    private fun resetManager(
        quarantine: Boolean,
        terminal: Boolean = false,
        discard: Boolean = false,
        drainFirst: Boolean = false,
        enrollmentHint: String? = null,
        restoreGeneration: Long? = null,
        restoreEraseEpoch: Long = 0L,
    ): Boolean {
        // The origin of a manager that existed, read before it is cleared; a manager
        // built below only to reach the hinted spool by path has none.
        var origin: String? = null
        val (previous, executor) = synchronized(this) {
            origin = if (manager != null) managerOrigin else null
            val existing = manager
            val current =
                existing
                    ?: if (quarantine && !disposed && !enrollmentHint.isNullOrBlank()) {
                        runCatching { buildManager() }.getOrNull()
                    } else {
                        null
                    }
            managerOrigin = null
            if (terminal) disposed = true
            manager = null
            current to eventExecutor.also { eventExecutor = null }
        }
        if (previous == null) {
            executor?.shutdown()
            return true
        }
        runCatching { previous.adoptSpoolEnrollment(enrollmentHint) }
        // A plain project close keeps the spool endpoint up briefly for the
        // assistant's agent processes to flush; a logout does not.
        val ipcGraceMs = if (terminal && !quarantine) ResearchSessionManager.IPC_CLOSE_GRACE_MS else 0L
        // A plain project close / IDE shutdown and a sign-out ship the tail first.
        // A privacy erase must never upload the records it is about to delete, and
        // a server switch or an ended or missing enrollment only quarantines the spool.
        val drain = (drainFirst || !quarantine) && !discard
        // Project disposal usually runs on the UI thread: keep the one bounded
        // delivery attempt short there so a close never feels like a hang.
        val drainTimeoutMs = if (isDispatchThread()) EDT_DRAIN_TIMEOUT_MS else ResearchSessionManager.STOP_DRAIN_TIMEOUT_MS
        // First, before stop() closes the IPC endpoint: nothing proxies spilled is
        // importable any more, even if the spool cannot be moved or deleted, and the
        // endpoint refuses new deliveries (neither spooled nor spilled).
        if (quarantine) runCatching { previous.endCollection() }
        val stop = runCatching { previous.stop(ipcGraceMs, drain = drain, drainTimeoutMs = drainTimeoutMs) }
        var discarded = true
        if (quarantine) {
            val quarantined = runCatching { previous.quarantineSpool() }.getOrNull()
            val grantOrigin = origin
            if (restoreGeneration != null && drainFirst && !discard && stop.isSuccess && quarantined != null && grantOrigin != null) {
                grantRestore(previous, quarantined, grantOrigin, restoreGeneration, restoreEraseEpoch)
            }
            if (discard) {
                // A privacy erase deletes the spool it just moved aside. Moving first
                // means a late append can no longer reach it; a context that did not
                // stop cleanly keeps it quarantined rather than deleted under it.
                // No moved path while the stopped manager still reported a spool
                // means the move failed and the spool stayed where it was.
                discarded =
                    if (quarantined != null) {
                        stop.isSuccess && DurableSpool.deleteDirectory(quarantined)
                    } else {
                        stop.isSuccess && (stop.getOrNull() as? ResearchStopResult.Stopped)?.spoolStats == null
                    }
                // A context spool this manager never opened but could not move aside.
                if (runCatching { previous.spoolRemainsOnDisk() }.getOrDefault(false)) discarded = false
                // This context's spools of the account's other enrollments (a study it
                // withdrew from, an earlier one), only once the context stopped cleanly.
                if (stop.isSuccess && runCatching { previous.eraseAccountSpools(accountEnrollmentIds) }.getOrNull()?.isEmpty() != true) {
                    discarded = false
                }
            }
        }
        // Queued events still append to the durable spool; the thread ends after them.
        executor?.shutdown()
        return discarded
    }

    /**
     * Register the restore grant of [copy], the quarantined copy of [previous]'s
     * own activated spool, for the sign-in of [generation] on [origin]
     * ([RestorableQuarantines.grant] refuses it while an erase runs or when one
     * started since [eraseEpoch]). Never throws.
     */
    private fun grantRestore(
        previous: ResearchSessionManager,
        copy: Path,
        origin: String,
        generation: Long,
        eraseEpoch: Long,
    ) {
        runCatching {
            val (enrollmentId, liveDirectory) = previous.restoreTargetOf(copy) ?: return
            RestorableQuarantines.grant(copy, liveDirectory, enrollmentId, previous.contextId, origin, generation, eraseEpoch)
        }
    }

    /** True when called on the IDE's event dispatch thread; `false` without an application (headless tests). */
    private fun isDispatchThread(): Boolean =
        try {
            ApplicationManager.getApplication()?.isDispatchThread == true
        } catch (_: Exception) {
            false
        } catch (_: LinkageError) {
            false
        }

    /** Project runtime settings; a research misconfiguration never breaks the service. */
    private fun runtimeSettings(): ResearchRuntimeSettings? =
        try {
            project.getService(ResearchRuntimeSettings::class.java)
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }

    /**
     * Best-effort resolution of the configured backend origin. A missing/partial
     * configuration (or an uninitialised service) yields `null`, which keeps the
     * participant on the retryable stub instead of guessing an endpoint.
     */
    private fun resolveConfiguredBaseUrl(): String? =
        try {
            (baseUrlOverride?.invoke() ?: getAppService().getAcpRuntimeBaseUrl()).trim().trimEnd('/').takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }

    /**
     * Environment the real managed Code4Me agent needs: the same bridge directory
     * [me.code4me.services.agent.ParticipantAgentSetupService] registers it with.
     * Exception-safe: any failure yields an empty map so activation is unaffected.
     */
    private fun managedAgentEnv(): Map<String, String> =
        try {
            mapOf("CODE4ME_BRIDGE_DIR" to Path.of(PathManager.getSystemPath(), "code4me", "bridges").toString())
        } catch (_: Exception) {
            emptyMap()
        }

    private fun spoolDirectory(enrollmentId: String): Path =
        Path.of(
            PathManager.getSystemPath(),
            "code4me",
            "research",
            ResearchSessionManager.opaqueSpoolKey(enrollmentId),
        )

    companion object {
        private const val PLUGIN_ID = "me.code4me"
        private const val PARTICIPANT_AUDIENCE = "research-runtime"
        private const val NOT_CONFIGURED_MESSAGE = "Bootstrap transport is not configured for this build."

        /** The stop-drain budget when a project is disposed on the UI thread. */
        private const val EDT_DRAIN_TIMEOUT_MS: Long = 1_500L

        /** Non-identifying host kind reported to the bootstrap API. */
        const val HOST_KIND: String = "IntelliJ IDEA"

        fun getInstance(project: Project): ResearchSessionService = project.service()

        /**
         * Build the participant bootstrap transport.
         *
         * A non-blank [baseUrl] yields a real [HttpBootstrapTransport]; otherwise
         * the historical retryable stub is returned so activation surfaces as
         * [ResearchActivationResult.Retryable] instead of collecting against an
         * unvalidated manifest. Pure and injectable so it is testable off-IDE.
         */
        fun participantTransport(
            baseUrl: String?,
            environment: () -> BootstrapEnvironment,
            client: Call.Factory = CookieAwareApiClient.sharedOkHttpClient,
        ): BootstrapTransport =
            if (baseUrl.isNullOrBlank()) {
                BootstrapTransport { _, _ ->
                    BootstrapTransportResult.Failure(NOT_CONFIGURED_MESSAGE, retryable = true)
                }
            } else {
                HttpBootstrapTransport(
                    baseUrl = baseUrl,
                    httpClient = client,
                    environment = environment,
                )
            }

        /**
         * Resolve the backend origin from [server].
         *
         * [ServerConfig.acpRuntimeBaseUrl] wins when set (the agent/plugin may need
         * a different reachable host). Otherwise the server `host` is normalised:
         * a scheme is added when missing, the configured port is applied when the
         * host does not already carry one, and the context path is appended when
         * the host has no path of its own.
         */
        fun resolveBaseUrl(server: ServerConfig?): String? {
            if (server == null) return null
            val runtimeBaseUrl = server.acpRuntimeBaseUrl?.trim()
            if (!runtimeBaseUrl.isNullOrBlank()) return runtimeBaseUrl.trimEnd('/')

            val host = server.host.trim()
            if (host.isEmpty()) return null
            val withScheme =
                if (host.startsWith("http://") || host.startsWith("https://")) host else "http://$host"
            val uri =
                try {
                    URI(withScheme)
                } catch (_: Exception) {
                    return null
                }
            val scheme = uri.scheme ?: "http"
            val hostName = uri.host ?: return null
            val port = if (uri.port != -1) uri.port else server.port
            val authority = if (port > 0) "$hostName:$port" else hostName
            val hostPath = uri.path.orEmpty().trimEnd('/')
            val contextPath = server.contextPath.trim().trim('/')
            val path =
                when {
                    hostPath.isNotEmpty() -> hostPath
                    contextPath.isNotEmpty() -> "/$contextPath"
                    else -> ""
                }
            return "$scheme://$authority$path"
        }

        /** Best-effort host tuple; never reads editor/project content. */
        fun environment(): BootstrapEnvironment =
            BootstrapEnvironment(
                os = safeEnvironmentValue { canonicalOs(System.getProperty("os.name")) },
                arch = safeEnvironmentValue { canonicalArch(System.getProperty("os.name"), System.getProperty("os.arch")) },
                ideBuild = safeEnvironmentValue { ApplicationInfo.getInstance().getBuild().asString() },
                pluginVersion =
                    safeEnvironmentValue {
                        PluginDetailsService.getInstance().findDetails(PluginId.getId(PLUGIN_ID))?.version
                    },
                hostKind = HOST_KIND,
                aiAssistantVersion =
                    safeEnvironmentValue {
                        PluginDetailsService.getInstance().findDetails(PluginId.getId(HostPreflight.AI_ASSISTANT_PLUGIN_ID))?.version
                    },
            )

        /**
         * A-03 host preflight: JetBrains AI Assistant (the ACP host) must be
         * installed, enabled and at least [HostPreflight.MIN_AI_ASSISTANT_VERSION],
         * otherwise the research entry can never be launched and the study would
         * report "active" while observing nothing. A descriptor lookup failure is
         * reported as missing (fail closed), never thrown.
         */
        fun hostPreflight(): HostPreflightResult {
            val id = PluginId.getId(HostPreflight.AI_ASSISTANT_PLUGIN_ID)
            val descriptor =
                try {
                    PluginDetailsService.getInstance().findDetails(id)
                } catch (_: Exception) {
                    null
                } catch (_: LinkageError) {
                    null
                }
            val disabled =
                try {
                    PluginDetailsService.getInstance().isDisabled(id)
                } catch (_: Exception) {
                    true
                } catch (_: LinkageError) {
                    true
                }
            return HostPreflight.evaluate(
                installed = descriptor != null,
                enabled = descriptor != null && !disabled,
                version = descriptor?.version,
            )
        }

        /** Local plugin/environment compatibility tuple evaluated against a manifest. */
        fun pluginCompatibility(): PluginCompatibility {
            val version = PluginDetailsService.getInstance().findDetails(PluginId.getId(PLUGIN_ID))?.version ?: "0.0.0"
            return PluginCompatibility(
                pluginVersion = version,
                expectedAudience = PARTICIPANT_AUDIENCE,
            )
        }

        private fun safeEnvironmentValue(read: () -> String?): String? =
            try {
                read()?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }

        /**
         * Canonical OS name matching the backend registry (`macos`/`windows`/
         * `linux`), so a cosmetic `os.name` difference never blocks bootstrap.
         */
        private fun canonicalOs(raw: String?): String? {
            val name = raw?.lowercase() ?: return null
            return when {
                "mac" in name || name == "darwin" -> "macos"
                name.startsWith("win") -> "windows"
                "linux" in name -> "linux"
                else -> name
            }
        }

        /**
         * Canonical architecture matching the backend registry (`aarch64`/`x64`).
         * Windows on Arm reports `x64`, so the server selects (and checks the tests of)
         * the `windows-x64` runtime this host runs under emulation (D5).
         */
        internal fun canonicalArch(
            osName: String?,
            raw: String?,
        ): String? {
            val arch = raw?.lowercase() ?: return null
            if (runsX64Emulated(osName, arch)) return "x64"
            return when (arch) {
                "aarch64", "arm64" -> "aarch64"
                "x86_64", "amd64", "x64" -> "x64"
                else -> arch
            }
        }
    }
}
