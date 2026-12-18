package me.code4me.research.session

import com.intellij.openapi.project.Project
import me.code4me.research.IdSequence
import me.code4me.research.actions.ResearchEnrollmentSettings
import me.code4me.research.bootstrap.BootstrapManifest
import me.code4me.research.bootstrap.BootstrapRejection
import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.EnrollmentDiscovery
import me.code4me.research.bootstrap.InMemoryManifestCache
import me.code4me.research.bootstrap.ManifestCache
import me.code4me.research.bootstrap.VALID_NOW
import me.code4me.research.bootstrap.compatibility
import me.code4me.research.bootstrap.manifestJson
import me.code4me.research.builder
import me.code4me.research.ide.IdeActivitySignal
import me.code4me.research.ide.IdeActivitySource
import me.code4me.research.lifecycle.ResearchLogoutHook
import me.code4me.research.spool.DurableSpool
import me.code4me.research.spool.QuarantineRestoreFiles
import me.code4me.research.spool.QuarantineRestorer
import me.code4me.research.spool.RestorableQuarantines
import me.code4me.research.spool.SpillDrainer
import me.code4me.research.spool.SpoolDelivery
import me.code4me.research.spool.SpoolEventContext
import me.code4me.research.spool.SpoolRecord
import me.code4me.research.spool.SpoolIpcServer
import me.code4me.research.spool.SpoolUploader
import me.code4me.research.spool.SpoolUploadResult
import me.code4me.research.spool.SpoolUploaderContext
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
import me.code4me.research.telemetry.PrivacySummary
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.Timeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Restoring what the plugin recorded while an expired login blocked uploads,
 * once the same participant signs in again (run 2026-12-12, R1-R8).
 *
 * Every test drives the real service and real managers (one per sign-in, as
 * the IDE builds them) over real spool directories: a sign-out that was not
 * deliberate quarantines the spool exactly as before and only registers an
 * in-memory grant; the next sign-in's own activation proves the account and
 * imports the copy before its session starts. Anything else keeps today's
 * behaviour: the copy stays quarantined.
 */
class QuarantineRestoreTest {
    private lateinit var root: Path
    private val origin = AtomicReference<String?>(ORIGIN)
    private val generation = AtomicLong(1L)

    /** What membership discovery answers the service's reconciliation. */
    @Volatile private var discovery: EnrollmentDiscovery = EnrollmentDiscovery.Active(ENROLLMENT)

    /** What it answers inside a manager's activation; `null` follows [discovery]. */
    @Volatile private var managerDiscovery: EnrollmentDiscovery? = null

    private lateinit var transport: Transport
    private lateinit var store: FailingStore

    /** Runs in a sign-out's bounded drain. */
    @Volatile private var onDrain: () -> Unit = {}
    private lateinit var source: FakeIdeSource
    private val uploads = CopyOnWriteArrayList<SpoolUploaderContext>()
    private val managers = CopyOnWriteArrayList<ResearchSessionManager>()
    private lateinit var settings: ResearchEnrollmentSettings

    /** File operations of the managers built from now on. */
    @Volatile private var restoreFiles = QuarantineRestoreFiles.SYSTEM

    /** Builds the manifest cache of each manager built from now on; `null` caches nothing. */
    @Volatile private var manifestCaches: (() -> ManifestCache)? = null
    private lateinit var service: ResearchSessionService

    /** A fresh IDE and server (also called again by tests that run several cases). */
    @BeforeEach
    fun setUp() {
        RestorableQuarantines.clearForTests()
        root = Files.createTempDirectory("research-restore")
        origin.set(ORIGIN)
        generation.set(1L)
        discovery = EnrollmentDiscovery.Active(ENROLLMENT)
        managerDiscovery = null
        transport = Transport()
        store = FailingStore()
        onDrain = {}
        source = FakeIdeSource()
        uploads.clear()
        managers.clear()
        settings = ResearchEnrollmentSettings()
        restoreFiles = QuarantineRestoreFiles.SYSTEM
        manifestCaches = null
        service =
            ResearchSessionService(
                mock<Project>(),
                discoveryOverride = { discovery },
                managerFactoryOverride = { newManager().also { managers += it } },
                enrollmentSettingsOverride = settings,
                baseUrlOverride = { origin.get() },
                tokenGenerationOverride = { generation.get() },
            )
    }

    @AfterEach
    fun tearDown() {
        RestorableQuarantines.clearForTests()
    }

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    /** Answers the scripted results in order, then a fresh manifest (`session-<n>`) for every fetch. */
    private class Transport : BootstrapTransport {
        val script = ArrayDeque<BootstrapTransportResult>()
        val fetches = AtomicInteger()

        override fun fetch(
            enrollmentId: String,
            contextId: String,
        ): BootstrapTransportResult {
            val number = fetches.incrementAndGet()
            return script.removeFirstOrNull()
                ?: BootstrapTransportResult.Success(
                    manifestJson(overrides = mapOf("enrollment_id" to enrollmentId), researchSessionId = "session-$number"),
                )
        }
    }

    private class FakeIdeSource : IdeActivitySource {
        private var callback: ((IdeActivitySignal) -> Unit)? = null

        override fun onActivity(callback: (IdeActivitySignal) -> Unit) {
            this.callback = callback
        }

        fun push(signal: IdeActivitySignal) {
            callback?.let { runCatching { it(signal) } }
        }
    }

    private class FakeIpcServer : SpoolIpcServer {
        override val capability: String = "ipc-capability"
        override val endpointUrl: String = "http://127.0.0.1:1/spool"

        override fun rebind(context: SpoolEventContext) = Unit

        override fun refuseDeliveries() = Unit

        override fun close() = Unit
    }

    /** No upload happens on its own: the blocked window's records stay pending, as with an expired login. */
    private class IdleDelivery(
        /** Runs in the one bounded drain a sign-out makes ([ResearchSessionManager.stop]). */
        private val onDrain: () -> Unit = {},
    ) : SpoolDelivery {
        @Volatile private var running = false

        override fun drainOnce(): SpoolUploadResult? {
            onDrain()
            return null
        }

        override fun start() {
            running = true
        }

        override fun close() {
            running = false
        }

        override val isRunning: Boolean
            get() = running
    }

    /** The session store; [failSaves] makes a manager's stop fail as it saves the suspended session. */
    private class FailingStore(
        private val delegate: ResearchSessionStore = InMemoryResearchSessionStore(),
    ) : ResearchSessionStore by delegate {
        @Volatile var failSaves = false

        override fun save(session: ResearchSession) {
            if (failSaves) throw java.io.IOException("disk full")
            delegate.save(session)
        }
    }

    private class RecordingHttp(
        private val responder: (Request) -> Response,
    ) : Call.Factory {
        val requests = CopyOnWriteArrayList<Request>()

        override fun newCall(request: Request): Call =
            object : Call {
                override fun request(): Request = request

                override fun execute(): Response {
                    requests.add(request)
                    return responder(request)
                }

                override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()

                override fun cancel() = Unit

                override fun isExecuted(): Boolean = false

                override fun isCanceled(): Boolean = false

                override fun timeout(): Timeout = Timeout.NONE

                override fun clone(): Call = newCall(request)
            }
    }

    private object NoManifestCache : ManifestCache {
        override fun get(enrollmentId: String): BootstrapManifest? = null

        override fun put(
            enrollmentId: String,
            manifest: BootstrapManifest,
        ) = Unit

        override fun invalidate(enrollmentId: String) = Unit
    }

    private fun jsonResponse(
        request: Request,
        code: Int,
        body: String,
    ): Response =
        Response
            .Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("test")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    /** The research session server: create 201, heartbeat and activity 200. */
    private val sessionHttp =
        RecordingHttp { request ->
            val state = if (request.url.encodedPath.endsWith("/sessions/")) "not_started" else "running"
            jsonResponse(
                request,
                if (request.url.encodedPath.endsWith("/sessions/")) 201 else 200,
                canonicalJson(linkedMapOf("session" to linkedMapOf("state" to state), "heartbeat_seconds" to 30L)),
            )
        }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private fun spoolDirectoryOf(key: String): Path = root.resolve("spool-" + key.substringBefore("::"))

    private fun liveDirectory(enrollmentId: String = ENROLLMENT): Path = root.resolve("spool-$enrollmentId")

    private fun live(enrollmentId: String = ENROLLMENT): DurableSpool = DurableSpool(liveDirectory(enrollmentId))

    private fun copies(enrollmentId: String = ENROLLMENT): List<Path> =
        Files.list(root).use { stream ->
            stream.filter { it.fileName.toString().startsWith("spool-$enrollmentId-quarantine-") }.sorted().toList()
        }

    private fun newManager(): ResearchSessionManager =
        ResearchSessionManager(
            projectKey = PROJECT_KEY,
            transport = transport,
            compatibility = compatibility(),
            spoolProvider = { key -> DurableSpool(spoolDirectoryOf(key)) },
            spoolDirectoryProvider = { key -> spoolDirectoryOf(key) },
            source = source,
            serverBaseUrlProvider = { origin.get() },
            httpClient = sessionHttp,
            ipcServerFactory = { _ -> FakeIpcServer() },
            uploaderFactory = { context ->
                uploads += context
                IdleDelivery { onDrain() }
            },
            sessionStore = store,
            instantClock = { VALID_NOW },
            maintenanceScheduler = MaintenanceScheduler { _, _ -> MaintenanceHandle { } },
            enrollmentDiscoveryProvider = { managerDiscovery ?: discovery },
            manifestCache = manifestCaches?.invoke() ?: NoManifestCache,
            quarantineRestoreFiles = restoreFiles,
        )

    private fun activity(): IdeActivitySignal =
        IdeActivitySignal(kind = "opened", projectKey = PROJECT_KEY, metadata = mapOf("file_extension" to "kt"))

    /** The reconciler's attempt after a sign-in at [atGeneration]: discovery, then activation. */
    private fun signIn(atGeneration: Long): ResearchActivationResult? {
        generation.set(atGeneration)
        return (service.reconcileFromServer() as? ResearchReconciliationResult.StudyOwned)?.activation
    }

    private fun assertActivated(result: ResearchActivationResult?) {
        assertTrue(result is ResearchActivationResult.Activated, result.toString())
    }

    /** The first sign-in (generation 1) records [count] IDE events in `session-1`; their ids in order. */
    private fun recordFirstSession(count: Int = 3): List<String> {
        assertActivated(signIn(1L))
        repeat(count) { source.push(activity()) }
        val records = live().pending()
        assertEquals(count, records.size)
        assertEquals(setOf("session-1"), records.map { it.event.researchSessionId }.toSet())
        return records.map { it.eventId }
    }

    /** A refused login: its removal took generation 2, so the next sign-in is generation 3 (T2). */
    private fun loginRefused() {
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size, "the spool is quarantined exactly as on any sign-out")
        assertFalse(Files.exists(liveDirectory()), "nothing is left where the next activation reads")
    }

    private fun pendingIds(enrollmentId: String = ENROLLMENT): List<String> =
        if (Files.exists(liveDirectory(enrollmentId))) live(enrollmentId).pending().map { it.eventId } else emptyList()

    /** The copy is untouched: still there, with every record it held. */
    private fun assertCopyKept(blocked: List<String>) {
        val copy = copies().single()
        assertEquals(blocked, DurableSpool(copy).pending().map { it.eventId })
    }

    private fun event(
        ids: IdSequence,
        enrollmentId: String? = ENROLLMENT,
        studyId: String? = STUDY,
        sessionId: String? = "session-1",
        policyDigest: String?,
    ): CanonicalEvent =
        builder(emitterId = "acp-proxy", source = EventSource.ACP, eventIds = ids).build(
            eventType = CanonicalEventTypes.TOOL_STARTED,
            studyId = studyId,
            enrollmentId = enrollmentId,
            researchSessionId = sessionId,
            privacy = PrivacySummary(policyDigest = policyDigest),
        )

    // ------------------------------------------------------------------
    // R1: a proven same-account sign-in restores
    // ------------------------------------------------------------------

    @Test
    fun `after a refused login or a replaced token the same participant's sign-in restores the blocked window first`() {
        for (trigger in listOf("T1 token replaced", "T2 login refused")) {
            setUp()
            val blocked = recordFirstSession()
            // T1: the replacement published generation 2, which is the sign-in itself.
            // T2: the removal took generation 2; the sign-in is generation 3.
            val signInGeneration = if (trigger.startsWith("T1")) 2L else 3L
            generation.set(2L)
            service.onLogout(restoreGeneration = signInGeneration)
            assertEquals(1, copies().size, trigger)

            assertActivated(signIn(signInGeneration))
            source.push(activity())

            val records = live().pending()
            assertEquals(blocked, records.take(blocked.size).map { it.eventId }, "$trigger: the blocked window comes first, in order")
            assertEquals(setOf("session-1"), records.take(blocked.size).map { it.event.researchSessionId }.toSet())
            assertEquals(blocked.size + 1, records.size)
            assertTrue(records.last().event.researchSessionId != "session-1", "$trigger: the live event follows, in the new session")
            assertTrue(copies().isEmpty(), "$trigger: the copy is deleted")
            assertEquals(0, RestorableQuarantines.size(), "$trigger: the grant is consumed")

            // The first upload batch is the restored session's group.
            val batches = RecordingHttp { request -> jsonResponse(request, 503, "{}") }
            val context = uploads.last()
            SpoolUploader(
                context.spool,
                context.serverBaseUrl,
                context.sessionCapability,
                context.clientInstanceId,
                batches,
                researchSessionId = context.researchSessionId,
            ).uploadOnce()
            val body = Buffer().also { batches.requests.single().body!!.writeTo(it) }.readUtf8()
            val events = (parseCanonicalJson(body) as Map<*, *>)["events"] as List<*>
            assertEquals(blocked, events.map { (it as Map<*, *>)["event_id"] }, trigger)
        }
    }

    // ------------------------------------------------------------------
    // R2: everything else keeps today's quarantine
    // ------------------------------------------------------------------

    @Test
    fun `a deliberate sign-out and a later sign-in leave the copy untouched`() {
        val blocked = recordFirstSession()
        generation.set(2L)
        service.onLogout()

        assertActivated(signIn(3L))

        assertTrue(pendingIds().none { it in blocked })
        assertCopyKept(blocked)
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `a deliberate sign-out revokes the grant a refused login left`() {
        // With no manager and no hint left to reach a spool: the sign-out itself revokes.
        val blocked = recordFirstSession()
        loginRefused()
        settings.clear()
        service.onLogout()
        assertEquals(0, RestorableQuarantines.size())
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })

        // An end of collection of the context whose copy it is revokes it too.
        setUp()
        val kept = recordFirstSession()
        loginRefused()
        managerDiscovery = EnrollmentDiscovery.Unavailable("offline")
        assertActivated(signIn(3L))
        assertEquals(1, RestorableQuarantines.size(), "not restored yet")
        managers.last().endCollection()
        assertEquals(0, RestorableQuarantines.size())
        managerDiscovery = null
        assertActivated(service.activate(ENROLLMENT))
        assertTrue(pendingIds().none { it in kept })
    }

    @Test
    fun `a refused login's cleanup that runs after a deliberate sign-out began registers nothing`() {
        recordFirstSession()
        // The sign-out began while the token was already gone (generation 2, the removal's).
        RestorableQuarantines.endAll(currentGeneration = 2L)
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size)
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `a privacy erase that starts and ends while a sign-out drains makes it register nothing`() {
        recordFirstSession()
        onDrain = { ResearchLogoutHook.whileErasing { } }
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size)
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `an erase is in flight before its epoch moves`() {
        var inFlightAtBegin: Boolean? = null
        ResearchLogoutHook.whileErasing(beginRestoreErase = {
            inFlightAtBegin = ResearchLogoutHook.isEraseInFlight()
            RestorableQuarantines.beginErase()
        }) { }
        assertEquals(true, inFlightAtBegin, "a sign-out that reads the new epoch already sees the erase")
        assertFalse(ResearchLogoutHook.isEraseInFlight())
    }

    @Test
    fun `a login refused during an erase grants nothing even when its cleanup runs after the erase`() {
        recordFirstSession()
        // The token was removed during the erase (generation 2); its cleanup is still queued.
        ResearchLogoutHook.whileErasing(tokenGeneration = { generation.get() }) { generation.set(2L) }

        service.onLogout(restoreGeneration = 3L)

        assertEquals(1, copies().size)
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `only a manager activated in this IDE run registers a grant`() {
        // A spool a previous IDE run left, and a manager that exists but never activated.
        val ids = IdSequence("previous-run")
        live().appendAll(listOf(event(ids, policyDigest = "sha256:" + "ab".repeat(32))))
        settings.setEnrollmentId(ENROLLMENT)
        service.manager()
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size, "quarantined as before")
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `a context that did not stop cleanly, or has no server origin, registers no grant`() {
        recordFirstSession()
        store.failSaves = true
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size)
        assertEquals(0, RestorableQuarantines.size())

        // Activated with no server configured: the origin it recorded under is unknown.
        setUp()
        origin.set(null)
        assertActivated(signIn(1L))
        repeat(2) { source.push(activity()) }
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size)
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `another account's sign-in never restores, nor does the first account's later sign-in`() {
        val blocked = recordFirstSession()
        loginRefused()

        // Generation 3 is another account: its active enrollment is another one.
        discovery = EnrollmentDiscovery.Active(OTHER_ENROLLMENT)
        assertActivated(signIn(3L))
        assertEquals(0, RestorableQuarantines.size(), "the other enrollment's discovery revoked the grant")
        assertTrue(pendingIds(OTHER_ENROLLMENT).none { it in blocked })

        // Even in the same generation, the first account's enrollment then restores nothing.
        discovery = EnrollmentDiscovery.Active(ENROLLMENT)
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })

        // Nor after the other account signed out and the first one signed in again.
        generation.set(4L)
        service.onLogout()
        assertActivated(signIn(5L))
        assertTrue(pendingIds().none { it in blocked })
        assertTrue(copies().any { copy -> DurableSpool(copy).pending().map { it.eventId } == blocked }, "still quarantined")
    }

    @Test
    fun `a definitive refusal revokes the grant`() {
        val refusals =
            listOf(
                BootstrapTransportResult.Revoked("not yours", BootstrapRejection.ENROLLMENT_NOT_FOUND),
                BootstrapTransportResult.Revoked("study stopped", BootstrapRejection.STUDY_STOPPED),
                BootstrapTransportResult.Revoked("ended", BootstrapRejection.ENROLLMENT_NOT_ACTIVE),
                BootstrapTransportResult.Failure("forbidden", retryable = false, rejection = BootstrapRejection.NOT_PERMITTED),
            )
        for (refusal in refusals) {
            setUp()
            val blocked = recordFirstSession()
            loginRefused()
            transport.script += refusal

            val first = signIn(3L)
            assertTrue(first is ResearchActivationResult.Blocked, "$refusal: $first")
            assertEquals(0, RestorableQuarantines.size(), "$refusal revokes the grant")

            // A later activation in the same generation that succeeds restores nothing.
            assertActivated(service.activate(ENROLLMENT))
            assertTrue(pendingIds().none { it in blocked }, refusal.toString())
            assertCopyKept(blocked)
        }
    }

    @Test
    fun `a terminal membership revokes the grant`() {
        val blocked = recordFirstSession()
        loginRefused()

        discovery = EnrollmentDiscovery.Terminal("WITHDRAWN")
        generation.set(3L)
        assertTrue(service.reconcileFromServer() is ResearchReconciliationResult.Terminal)
        assertEquals(0, RestorableQuarantines.size())

        discovery = EnrollmentDiscovery.Active(ENROLLMENT)
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })
        assertCopyKept(blocked)
    }

    @Test
    fun `a transport failure, a retryable answer and the kill switch keep the grant for a later activation of the same sign-in`() {
        val blocked = recordFirstSession()
        loginRefused()
        transport.script += BootstrapTransportResult.Failure("offline", retryable = true)
        transport.script += BootstrapTransportResult.Revoked("paused", BootstrapRejection.KILL_SWITCH_ENGAGED)

        assertTrue(signIn(3L) is ResearchActivationResult.Retryable)
        assertEquals(1, RestorableQuarantines.size())
        val paused = signIn(3L)
        assertTrue(paused is ResearchActivationResult.Blocked && paused.reason == StudyBlockReason.KILL_SWITCH_ENGAGED, paused.toString())
        assertEquals(1, RestorableQuarantines.size())

        assertActivated(signIn(3L))
        assertEquals(blocked, pendingIds())
        assertTrue(copies().isEmpty())
    }

    @Test
    fun `a sign-in on another server, or a later token change, restores nothing`() {
        // Another origin.
        val blocked = recordFirstSession()
        loginRefused()
        origin.set("https://other.example")
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })
        assertCopyKept(blocked)

        // Another generation than the very next sign-in.
        setUp()
        val again = recordFirstSession()
        loginRefused()
        assertActivated(signIn(4L))
        assertTrue(pendingIds().none { it in again })
        assertCopyKept(again)

        // A refused login after the configured server changed: the sign-out may not
        // upload first, so it registers no grant either.
        setUp()
        recordFirstSession()
        origin.set("https://other.example")
        generation.set(2L)
        service.onLogout(restoreGeneration = 3L)
        assertEquals(1, copies().size)
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `a server switch during the sign-in revokes the grant`() {
        val blocked = recordFirstSession()
        loginRefused()
        transport.script += BootstrapTransportResult.Failure("offline", retryable = true)
        assertTrue(signIn(3L) is ResearchActivationResult.Retryable)

        origin.set("https://other.example")
        assertActivated(signIn(3L))
        assertEquals(0, RestorableQuarantines.size())

        origin.set(ORIGIN)
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })
        assertTrue(copies().any { copy -> DurableSpool(copy).pending().map { it.eventId } == blocked })
    }

    @Test
    fun `a privacy erase before the sign-in revokes the grant and one during the restore appends nothing`() {
        // Before.
        val blocked = recordFirstSession()
        loginRefused()
        ResearchLogoutHook.whileErasing { }
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })
        assertCopyKept(blocked)

        // During: the erase starts after the copy was read and before the append.
        setUp()
        val during = recordFirstSession()
        loginRefused()
        restoreFiles =
            QuarantineRestoreFiles(read = { copy ->
                DurableSpool(copy).pending().also { RestorableQuarantines.beginErase() }
            })
        try {
            signIn(3L)
        } finally {
            RestorableQuarantines.endErase()
        }
        assertTrue(pendingIds().none { it in during })
        assertCopyKept(during)

        // And no sign-out while an erase runs registers a grant.
        setUp()
        recordFirstSession()
        generation.set(2L)
        ResearchLogoutHook.whileErasing { service.onLogout(restoreGeneration = 3L) }
        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `discovery that cannot answer defers the restore`() {
        val blocked = recordFirstSession()
        loginRefused()

        // The reconciliation cannot decide membership: nothing is activated, the grant stays.
        discovery = EnrollmentDiscovery.Unavailable("offline")
        generation.set(3L)
        assertTrue(service.reconcileFromServer() is ResearchReconciliationResult.Unavailable)
        assertEquals(1, RestorableQuarantines.size())

        // The activation's own discovery cannot answer: it activates, but restores nothing yet.
        discovery = EnrollmentDiscovery.Active(ENROLLMENT)
        managerDiscovery = EnrollmentDiscovery.Unavailable("offline")
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })
        assertEquals(1, RestorableQuarantines.size())

        // A later activation of the same sign-in that proves membership restores.
        managerDiscovery = null
        assertActivated(service.activate(ENROLLMENT))
        assertEquals(blocked, pendingIds().filter { it in blocked })
        assertTrue(copies().isEmpty())
    }

    @Test
    fun `a cached manifest is not the activation's own proof`() {
        manifestCaches = { InMemoryManifestCache() }
        val blocked = recordFirstSession()
        loginRefused()
        managerDiscovery = EnrollmentDiscovery.Unavailable("offline")
        assertActivated(signIn(3L))

        // The manifest is now cached: the next activation fetches nothing.
        managerDiscovery = null
        val fetches = transport.fetches.get()
        assertActivated(service.activate(ENROLLMENT))
        assertEquals(fetches, transport.fetches.get())
        assertTrue(pendingIds().none { it in blocked })
        assertEquals(1, RestorableQuarantines.size())
    }

    // ------------------------------------------------------------------
    // R5: only the claimed enrollment's events under the same policy
    // ------------------------------------------------------------------

    @Test
    fun `events of another policy, enrollment, study or without a session are skipped and the copy is kept`() {
        val blocked = recordFirstSession()
        val digest = managers.single().currentPrivacyPolicy.policyDigest
        val ids = IdSequence("planted")
        val foreign =
            listOf(
                event(ids, policyDigest = "sha256:" + "00".repeat(32)),
                event(ids, policyDigest = null),
                event(ids, enrollmentId = OTHER_ENROLLMENT, policyDigest = digest),
                event(ids, studyId = "study-other", policyDigest = digest),
                event(ids, sessionId = null, policyDigest = digest),
            )
        val accepted = event(ids, policyDigest = digest)
        live().appendAll(foreign + accepted)
        loginRefused()

        assertActivated(signIn(3L))

        val restored = pendingIds()
        assertEquals(blocked + accepted.eventId, restored)
        assertTrue(foreign.none { it.eventId in restored })
        assertEquals(1, copies().size, "something was skipped: the copy stays an ordinary quarantine")
        assertEquals(0, RestorableQuarantines.size(), "and is never restored again")
    }

    @Test
    fun `an event the live spool already holds is not appended twice`() {
        val blocked = recordFirstSession()
        val heldTwice = live().pending().first()
        loginRefused()
        // The same event already reached the new live spool (a late delivery).
        live().appendAll(listOf(heldTwice.event))

        assertActivated(signIn(3L))

        assertEquals(blocked.size, live().stats().totalCount, "one record per event, none twice")
        assertEquals(blocked, pendingIds())
    }

    // ------------------------------------------------------------------
    // R5/R6/R7: fences, Windows, links
    // ------------------------------------------------------------------

    @Test
    fun `a teardown during the restore appends nothing`() {
        val blocked = recordFirstSession()
        loginRefused()
        restoreFiles =
            QuarantineRestoreFiles(read = { copy ->
                DurableSpool(copy).pending().also { managers.last().stop(drain = false) }
            })

        assertFalse(signIn(3L) is ResearchActivationResult.Activated)

        assertTrue(pendingIds().none { it in blocked })
        assertCopyKept(blocked)
    }

    @Test
    fun `a copy Windows keeps unreadable is retried by later activations of the sign-in, then given up`() {
        val held = AtomicInteger(Int.MAX_VALUE)
        val reads = AtomicInteger()
        val windows =
            QuarantineRestoreFiles(read = { copy ->
                reads.incrementAndGet()
                if (held.getAndDecrement() > 0) throw FileSystemException(copy.toString(), null, "being used by another process")
                DurableSpool(copy).pending()
            })

        // Held twice, then released: the third activation of the same sign-in restores.
        val blocked = recordFirstSession()
        loginRefused()
        held.set(2)
        restoreFiles = windows
        assertActivated(signIn(3L))
        assertActivated(service.activate(ENROLLMENT))
        assertEquals(1, RestorableQuarantines.size())
        assertActivated(service.activate(ENROLLMENT))
        assertEquals(blocked, pendingIds())
        assertEquals(3, reads.get())

        // Held for good: given up after the bounded number of attempts.
        setUp()
        val kept = recordFirstSession()
        loginRefused()
        held.set(Int.MAX_VALUE)
        reads.set(0)
        restoreFiles = windows
        assertActivated(signIn(3L))
        repeat(RestorableQuarantines.MAX_READ_FAILURES - 1) { assertActivated(service.activate(ENROLLMENT)) }
        assertEquals(0, RestorableQuarantines.size(), "dropped")
        held.set(0)
        assertActivated(service.activate(ENROLLMENT))
        assertEquals(RestorableQuarantines.MAX_READ_FAILURES, reads.get(), "never read again")
        assertTrue(pendingIds().none { it in kept })
        assertCopyKept(kept)
    }

    @Test
    fun `a copy Windows keeps from being deleted stays and is never imported again`() {
        val blocked = recordFirstSession()
        loginRefused()
        restoreFiles = QuarantineRestoreFiles(delete = { false })
        val copy = copies().single()

        assertActivated(signIn(3L))

        assertEquals(blocked, pendingIds())
        assertTrue(Files.exists(copy), "an ordinary quarantine now")
        assertFalse(
            RestorableQuarantines.grant(copy, liveDirectory(), ENROLLMENT, managers.last().contextId, ORIGIN, 3L, RestorableQuarantines.eraseEpoch()),
            "a consumed copy is never granted again in this run",
        )
    }

    @Test
    fun `the copy's spill inbox, import record and ledger are never read`() {
        val blocked = recordFirstSession()
        val digest = managers.single().currentPrivacyPolicy.policyDigest
        loginRefused()
        val copy = copies().single()
        // Planted after the quarantine: an inbox the record names, with a valid spill line.
        val inbox = Files.createDirectory(copy.resolve("inbox-0123456789abcdef"))
        Files.writeString(copy.resolve(SpillDrainer.RECORD_FILE), """{"inbox":"inbox-0123456789abcdef","record_version":"1"}""")
        Files.deleteIfExists(copy.resolve(SpillDrainer.TOMBSTONE_FILE))
        val spilled = event(IdSequence("spilled"), policyDigest = digest)
        Files.writeString(
            inbox.resolve("0123456789abcdef.jsonl"),
            canonicalJson(
                linkedMapOf(
                    "spill_version" to "1",
                    "schema_version" to "1",
                    "emitter_id" to "acp-proxy",
                    "agent_run_id" to "run-old",
                    "policy_digest" to digest,
                    "proxy_digest" to "ab".repeat(32),
                    "events" to listOf(spilled.toCanonicalMap()),
                ),
            ) + "\n",
        )
        Files.writeString(inbox.resolve(SpillDrainer.LEDGER_FILE), "{}")

        assertActivated(signIn(3L))

        assertEquals(blocked, pendingIds())
        assertFalse(spilled.eventId in pendingIds())
    }

    @Test
    fun `a copy replaced by a link, or a path that is not the spool's own copy, is refused`() {
        val blocked = recordFirstSession()
        loginRefused()
        val copy = copies().single()
        val contextId = managers.last().contextId

        // Not granted: a link, a wrong name, another parent, a link inside.
        val elsewhere = Files.createDirectories(root.resolve("elsewhere"))
        DurableSpool(elsewhere).appendAll(DurableSpool(copy).pending().map { it.event })
        val link = Files.createSymbolicLink(root.resolve("spool-$ENROLLMENT-quarantine-1"), elsewhere)
        val wrongName = Files.createDirectories(root.resolve("spool-$ENROLLMENT-copy-1"))
        val otherParent = Files.createDirectories(root.resolve("nested").resolve("spool-$ENROLLMENT-quarantine-2"))
        val linkInside = Files.createDirectories(root.resolve("spool-$ENROLLMENT-quarantine-3"))
        Files.createSymbolicLink(linkInside.resolve("spool.log"), elsewhere.resolve("spool.log"))
        for (path in listOf(link, wrongName, otherParent, linkInside)) {
            assertFalse(
                RestorableQuarantines.grant(path, liveDirectory(), ENROLLMENT, contextId, ORIGIN, 3L, RestorableQuarantines.eraseEpoch()),
                path.toString(),
            )
            assertFalse(QuarantineRestorer.isRestorableCopy(path, liveDirectory()), path.toString())
        }
        assertTrue(QuarantineRestorer.isRestorableCopy(copy, liveDirectory()))
        Files.delete(link)

        // Granted, then swapped for a link before the sign-in: refused at the restore.
        val moved = root.resolve("moved-away")
        Files.move(copy, moved)
        Files.createSymbolicLink(copy, elsewhere)

        assertActivated(signIn(3L))

        assertTrue(pendingIds().none { it in blocked })
        assertEquals(blocked, DurableSpool(elsewhere).pending().map { it.eventId }, "never touched through the link")
    }

    @Test
    fun `a terminal membership with no hint left still revokes the grant`() {
        val blocked = recordFirstSession()
        loginRefused()
        settings.clear()

        discovery = EnrollmentDiscovery.Terminal("WITHDRAWN")
        generation.set(3L)
        assertTrue(service.reconcileFromServer() is ResearchReconciliationResult.Terminal)
        assertEquals(0, RestorableQuarantines.size())

        discovery = EnrollmentDiscovery.Active(ENROLLMENT)
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in blocked })
    }

    @Test
    fun `a server switch revokes the grant even when the context answers for another enrollment`() {
        recordFirstSession()
        loginRefused()
        // The context's manager now answers for another enrollment, whose spool is not the copy's.
        settings.setEnrollmentId(OTHER_ENROLLMENT)
        service.manager()
        origin.set("https://other.example")
        discovery = EnrollmentDiscovery.Unavailable("offline")
        generation.set(3L)

        service.reconcileFromServer()

        assertEquals(0, RestorableQuarantines.size())
    }

    @Test
    fun `a token or server change between the claim and the append appends nothing`() {
        for (change in listOf("token", "server")) {
            setUp()
            val blocked = recordFirstSession()
            loginRefused()
            restoreFiles =
                QuarantineRestoreFiles(read = { copy ->
                    QuarantineRestoreFiles.SYSTEM.read(copy).also {
                        if (change == "token") generation.set(4L) else origin.set("https://other.example")
                    }
                })

            signIn(3L)

            assertTrue(pendingIds().none { it in blocked }, change)
            assertCopyKept(blocked)
        }
    }

    @Test
    fun `discovery naming another active enrollment is no proof`() {
        val blocked = recordFirstSession()
        loginRefused()
        managerDiscovery = EnrollmentDiscovery.Active(OTHER_ENROLLMENT)

        assertActivated(signIn(3L))

        assertTrue(pendingIds().none { it in blocked })
        assertEquals(1, RestorableQuarantines.size(), "deferred, not used")
        managerDiscovery = null
        assertActivated(service.activate(ENROLLMENT))
        assertEquals(blocked, pendingIds())
    }

    @Test
    fun `a copy an erase deleted before the read is never re-created, and one swapped for a link after it is refused`() {
        // Deleted between the check and the read.
        val blocked = recordFirstSession()
        loginRefused()
        val copy = copies().single()
        restoreFiles =
            QuarantineRestoreFiles(
                read = { path ->
                    DurableSpool.deleteDirectory(path)
                    QuarantineRestoreFiles.SYSTEM.read(path)
                },
                // The restore deletes nothing here, so a directory the read created would stay.
                delete = { false },
            )
        assertActivated(signIn(3L))
        assertFalse(Files.exists(copy, java.nio.file.LinkOption.NOFOLLOW_LINKS), "not re-created")
        assertTrue(pendingIds().none { it in blocked })

        // Swapped for a link to the same records after the read.
        setUp()
        val swapped = recordFirstSession()
        loginRefused()
        val moved = root.resolve("moved-away")
        restoreFiles =
            QuarantineRestoreFiles(read = { path ->
                QuarantineRestoreFiles.SYSTEM.read(path).also {
                    Files.move(path, moved)
                    Files.createSymbolicLink(path, moved)
                }
            })
        assertActivated(signIn(3L))
        assertTrue(pendingIds().none { it in swapped })
        assertEquals(swapped, DurableSpool(moved).pending().map { it.eventId }, "never touched through the link")
    }

    @Test
    fun `a copy is read without a spool opened on it`() {
        val copy = Files.createDirectories(root.resolve("spool-$ENROLLMENT-quarantine-7"))
        val ids = IdSequence("read")
        val events = List(3) { event(ids, policyDigest = "d") }
        val lines = events.map { SpoolRecord.of(it, 1L).toCanonicalJson() }
        // A duplicate, a corrupt line, an acknowledged record and an unterminated last line.
        Files.writeString(copy.resolve("spool.log"), lines[0] + "\n" + lines[0] + "\nnot json\n" + lines[1] + "\n" + lines[2])
        Files.writeString(copy.resolve("ack.log"), events[1].eventId + "\n")
        val before = Files.readAllBytes(copy.resolve("spool.log"))

        val pending = QuarantineRestorer.readPending(copy)

        assertEquals(listOf(events[0].eventId, events[2].eventId), pending.map { it.eventId })
        assertTrue(before.contentEquals(Files.readAllBytes(copy.resolve("spool.log"))), "nothing repaired or rewritten")
        assertEquals(setOf("spool.log", "ack.log"), Files.list(copy).use { stream -> stream.map { it.fileName.toString() }.toList().toSet() })

        // Nothing there reads as empty and creates nothing; a link is never read through.
        val gone = root.resolve("spool-$ENROLLMENT-quarantine-8")
        assertTrue(QuarantineRestorer.readPending(gone).isEmpty())
        assertFalse(Files.exists(gone))
        val linked = Files.createDirectories(root.resolve("spool-$ENROLLMENT-quarantine-9"))
        Files.createSymbolicLink(linked.resolve("spool.log"), copy.resolve("spool.log"))
        assertTrue(runCatching { QuarantineRestorer.readPending(linked) }.isFailure)
    }

    @Test
    fun `one content-free log line per restore`() {
        val blocked = recordFirstSession()
        loginRefused()
        val copy = copies().single()
        val grants = RestorableQuarantines.claim(ENROLLMENT, managers.last().contextId, ORIGIN, 3L)
        val lines = mutableListOf<String>()
        val digest = DurableSpool(copy).pending().first().event.privacy.policyDigest

        QuarantineRestorer(diagnostics = { lines += it }).restore(grants, live(), ENROLLMENT, STUDY, digest) { true }

        assertEquals(1, lines.size)
        assertTrue(lines.single().startsWith("research quarantine restore: copies=1 imported=${blocked.size} "), lines.single())
        assertTrue(blocked.none { it in lines.single() } && !lines.single().contains(root.toString()) && !lines.single().contains("session-1"))
    }

    private companion object {
        const val PROJECT_KEY = "project-restore"
        const val ENROLLMENT = "enrollment-1"
        const val OTHER_ENROLLMENT = "enrollment-2"
        const val STUDY = "study-1"
        const val ORIGIN = "http://localhost:8008"
    }
}
