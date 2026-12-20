package me.code4me.research.session

import com.intellij.openapi.project.Project
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.generated.infrastructure.ServerException
import me.code4me.research.IdSequence
import me.code4me.research.actions.ResearchEnrollmentSettings
import me.code4me.research.bootstrap.BootstrapRejection
import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.EndedEnrollment
import me.code4me.research.bootstrap.EnrollmentDiscovery
import me.code4me.research.bootstrap.VALID_ARTIFACT_DIGEST
import me.code4me.research.bootstrap.VALID_NOW
import me.code4me.research.bootstrap.compatibility
import me.code4me.research.bootstrap.manifestJson
import me.code4me.research.builder
import me.code4me.research.ide.IdeActivitySignal
import me.code4me.research.ide.IdeActivitySource
import me.code4me.research.lifecycle.HostPreflightResult
import me.code4me.research.proxy.AcpHostRegistration
import me.code4me.research.proxy.PackagedAgentInstall
import me.code4me.research.proxy.PackagedAgentInstaller
import me.code4me.research.proxy.ProxyRuntimeResolution
import me.code4me.research.proxy.ProxyRuntimeResolver
import me.code4me.research.proxy.ResolvedProxyRuntime
import me.code4me.research.spool.DurableSpool
import me.code4me.research.spool.ResearchSpoolIpcServer
import me.code4me.research.spool.HeldSpillFile
import me.code4me.research.spool.SpillDrainer
import me.code4me.research.spool.SpillInboxFiles
import me.code4me.research.spool.SpoolDelivery
import me.code4me.research.spool.SpoolEventContext
import me.code4me.research.spool.SpoolIpcServer
import me.code4me.research.spool.SpoolUploadResult
import me.code4me.research.spool.SpoolUploaderState
import me.code4me.research.telemetry.CanonicalEvent
import me.code4me.research.telemetry.CanonicalEventBuilder
import me.code4me.research.telemetry.CanonicalEventTypes
import me.code4me.research.telemetry.EventSource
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.mockito.kotlin.mock
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lifecycle blockers of the 2026-09-26 production-readiness review, D-01..D-04
 * and A-03: a participant never has to act to keep collecting.
 *
 * Every test runs the full runtime seam over recording fakes: a real
 * [DurableSpool], a real ACP registry document, a fake IPC server whose
 * rebinds are observable, a fake delivery whose lifecycle is observable, a
 * scripted bootstrap transport and a recording session HTTP client.
 */
class SessionRotationTest {
    private lateinit var root: Path
    private lateinit var registry: Path
    private lateinit var runtimeRoot: Path
    private val runs = AtomicInteger()

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("research-session-rotation")
        registry = root.resolve("acp.json")
        runtimeRoot = root.resolve("runtime-root")
    }

    // ------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------

    private class FakeScheduler : MaintenanceScheduler {
        val scheduled = ArrayList<Pair<Long, () -> Unit>>()
        val cancelled = ArrayList<Int>()

        override fun schedule(
            periodMs: Long,
            task: () -> Unit,
        ): MaintenanceHandle {
            val index = scheduled.size
            scheduled.add(periodMs to task)
            return MaintenanceHandle { cancelled.add(index) }
        }

        val periods: List<Long>
            get() = scheduled.map { it.first }
    }

    /** A delivery whose adoption, drain and close order are observable. */
    private class FakeDelivery(
        @Volatile var revoked: Boolean = false,
        private val discardedCount: Int = 0,
        /** Runs when the manager starts the delivery (to observe the spool at that moment). */
        private val onStart: () -> Unit = {},
    ) : SpoolDelivery {
        val adoptedCapabilities = CopyOnWriteArrayList<Map<String, Any?>>()
        val lifecycle = CopyOnWriteArrayList<String>()

        @Volatile var started = false

        @Volatile var closed = false

        override fun start() {
            onStart()
            started = true
            lifecycle += "start"
        }

        override fun close() {
            closed = true
            lifecycle += "close"
        }

        override val isRunning: Boolean
            get() = started && !closed

        override fun updateCapability(capability: Map<String, Any?>): Boolean {
            adoptedCapabilities.add(capability)
            if (capability.isEmpty()) return false
            revoked = false
            return true
        }

        override fun drainOnce(): SpoolUploadResult? {
            lifecycle += "drain"
            return SpoolUploadResult(attempted = true)
        }

        override fun state(): SpoolUploaderState = SpoolUploaderState(revoked = revoked, discardedCount = discardedCount)
    }

    private class FakeIpcServer(
        override val capability: String = "ipc-capability",
    ) : SpoolIpcServer {
        override val endpointUrl: String = "http://127.0.0.1:1/spool"
        val rebinds = CopyOnWriteArrayList<SpoolEventContext>()

        @Volatile var closed = false

        @Volatile var refusing = false

        /** Runs when the manager closes the endpoint, before it counts as closed. */
        @Volatile var onClose: () -> Unit = {}

        /** Runs when the manager makes the endpoint refuse deliveries, before it counts as refusing. */
        @Volatile var onRefuse: () -> Unit = {}

        override fun rebind(context: SpoolEventContext) {
            rebinds += context
        }

        override fun refuseDeliveries() {
            if (!refusing) onRefuse()
            refusing = true
        }

        override fun close() {
            if (!closed) onClose()
            closed = true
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

    /** Answers the scripted results in order and then repeats the last one; more steps may be appended. */
    private class ScriptedTransport(vararg script: BootstrapTransportResult) : BootstrapTransport {
        val steps = ArrayDeque(script.toList())
        private var last: BootstrapTransportResult = script.last()
        val fetches = AtomicInteger()

        /** Runs inside the fetch with its 1-based number, before it answers. */
        @Volatile var onFetch: ((Int) -> Unit)? = null

        override fun fetch(
            enrollmentId: String,
            contextId: String,
        ): BootstrapTransportResult {
            val number = fetches.incrementAndGet()
            onFetch?.invoke(number)
            val next = steps.removeFirstOrNull() ?: return last
            last = next
            return next
        }
    }

    private class RecordingHttp(
        private val responder: (Request) -> Response,
    ) : Call.Factory {
        val requests = CopyOnWriteArrayList<Request>()

        override fun newCall(request: Request): Call = RecordingCall(request, responder, requests)

        private class RecordingCall(
            private val request: Request,
            private val responder: (Request) -> Response,
            private val requests: MutableList<Request>,
        ) : Call {
            override fun request(): Request = request

            override fun execute(): Response {
                requests.add(request)
                return responder(request)
            }

            override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException("async not used")

            override fun cancel() = Unit

            override fun isExecuted(): Boolean = false

            override fun isCanceled(): Boolean = false

            override fun timeout(): Timeout = Timeout.NONE

            override fun clone(): Call = RecordingCall(request, responder, requests)
        }
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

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

    private fun createBody(): String =
        canonicalJson(
            linkedMapOf(
                "created" to true,
                "session" to linkedMapOf("state" to "not_started"),
                "next_actions" to listOf("report_activity"),
                "heartbeat_seconds" to 30L,
            ),
        )

    private fun heartbeatBody(state: String = "running"): String =
        canonicalJson(
            linkedMapOf(
                "session" to linkedMapOf("state" to state),
                "next_actions" to listOf("heartbeat"),
                "heartbeat_seconds" to 30L,
            ),
        )

    private fun terminalBody(code: String): String =
        canonicalJson(linkedMapOf("detail" to linkedMapOf("code" to code, "message" to "typed answer")))

    /**
     * The ordinary happy server: create 201 NOT_STARTED, heartbeat/activity 200
     * RUNNING. [override] may answer a request first (a scripted refusal).
     */
    private fun sessionsResponder(override: (Request) -> Response? = { null }): (Request) -> Response =
        { request ->
            override(request)
                ?: when {
                    request.url.encodedPath.endsWith("/heartbeat") -> jsonResponse(request, 200, heartbeatBody())
                    request.url.encodedPath.endsWith("/activity") -> jsonResponse(request, 200, heartbeatBody())
                    else -> jsonResponse(request, 201, createBody())
                }
        }

    private fun manifest(
        capabilityId: String,
        expiresAt: String,
        sessionId: String,
    ): BootstrapTransportResult =
        BootstrapTransportResult.Success(
            manifestJson(
                researchSessionId = sessionId,
                overrides =
                    mapOf(
                        "session_capability" to
                            linkedMapOf<String, Any?>(
                                "capability_id" to capabilityId,
                                "audience" to "research-runtime",
                                "scope" to listOf("telemetry:write", "session:heartbeat", "session:close"),
                                "issued_at" to "2026-01-01T00:00:00Z",
                                "expires_at" to expiresAt,
                            ),
                    ),
            ),
        )

    private fun resolvedRuntime(): ResolvedProxyRuntime {
        val proxyExecutable = root.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        if (!Files.exists(proxyExecutable)) Files.writeString(proxyExecutable, "proxy-binary")
        return ResolvedProxyRuntime(
            runtimeRoot = root.resolve("runtime"),
            proxyArgv = listOf(proxyExecutable.toString(), "--stdio"),
            proxyDigest = "ab".repeat(32),
        )
    }

    private fun fakeAgentInstaller(): PackagedAgentInstaller =
        PackagedAgentInstaller { _ ->
            PackagedAgentInstall.Ready(
                argv = listOf(root.resolve("runtime/agents/macos-aarch64/code4me-agent").toString(), "--managed"),
                digest = VALID_ARTIFACT_DIGEST,
            )
        }

    private fun activity(projectKey: String = PROJECT_KEY): IdeActivitySignal =
        IdeActivitySignal(kind = "opened", projectKey = projectKey, metadata = mapOf("file_extension" to "kt"))

    private fun bodyOf(request: Request): Map<*, *> {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return parseCanonicalJson(buffer.readUtf8()) as Map<*, *>
    }

    private fun capabilityFileFor(manager: ResearchSessionManager): Path =
        runtimeRoot.resolve("capability-${ResearchSessionManager.opaqueSessionKey(storeKey(manager))}.txt")

    private fun storeKey(manager: ResearchSessionManager): String =
        ResearchSessionManager.sessionStoreKey("enrollment-1", manager.contextId)!!

    private fun contextEntryFor(projectKey: String): String =
        AcpHostRegistration.contextEntryName(ResearchSessionManager.opaqueContextId(projectKey))

    /** The registered proxy entry's argv, read back from the real registry document. */
    private fun registryArgs(entryName: String): List<String> {
        val document = parseCanonicalJson(Files.readString(registry)) as Map<*, *>
        val servers = document["agent_servers"] as Map<*, *>
        val entry = servers[entryName] as Map<*, *>
        return (entry["args"] as List<*>).map { it as String }
    }

    private fun argAfter(
        args: List<String>,
        flag: String,
    ): String? {
        val index = args.indexOf(flag)
        return if (index >= 0 && index + 1 < args.size) args[index + 1] else null
    }

    /** POST [events] to a live IPC endpoint the way the proxy does (schema 1, capability header). */
    private fun postToIpc(
        endpoint: String,
        capability: String,
        events: List<CanonicalEvent>,
    ): HttpResponse<String> {
        val body =
            canonicalJson(
                linkedMapOf(
                    "schema_version" to ResearchSpoolIpcServer.SCHEMA_VERSION,
                    "proxy_digest" to "ab".repeat(32),
                    "emitter_id" to "acp-proxy",
                    "events" to events.map { it.toCanonicalMap() },
                ),
            )
        val request =
            HttpRequest
                .newBuilder(URI.create(endpoint))
                .header("Content-Type", "application/json")
                .header(ResearchSpoolIpcServer.CAPABILITY_HEADER, capability)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
        return HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build()
            .send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun acpEvent(
        runId: String?,
        ids: String,
    ): CanonicalEvent =
        builder(emitterId = "acp-proxy", source = EventSource.ACP, eventIds = IdSequence(ids))
            .build(eventType = CanonicalEventTypes.TOOL_STARTED, agentRunId = runId)

    /** A service over one harness's manager, as the IDE would build it. */
    private fun serviceOver(h: Harness): ResearchSessionService =
        ResearchSessionService(
            mock<Project>(),
            discoveryOverride = { EnrollmentDiscovery.Active("enrollment-1") },
            managerFactoryOverride = { h.manager },
            enrollmentSettingsOverride = ResearchEnrollmentSettings(),
        )

    private class Harness(
        val http: RecordingHttp,
        val transport: ScriptedTransport,
        val delivery: FakeDelivery,
        val scheduler: FakeScheduler,
        val source: FakeIdeSource,
        /** The observable IPC fake, or `null` when the production [ResearchSpoolIpcServer] is in use. */
        val ipc: FakeIpcServer?,
        val spool: DurableSpool,
        val store: ResearchSessionStore,
        val epochMs: AtomicLong,
        val instant: AtomicReference<Instant>,
        val manager: ResearchSessionManager,
    ) {
        fun creates(): Int = http.requests.count { it.url.encodedPath == "/api/research/sessions/" }

        fun heartbeats(): List<Request> = http.requests.filter { it.url.encodedPath.endsWith("/heartbeat") }
    }

    private fun harness(
        transport: ScriptedTransport,
        responder: (Request) -> Response = sessionsResponder(),
        delivery: FakeDelivery = FakeDelivery(),
        store: ResearchSessionStore = InMemoryResearchSessionStore(),
        discovery: (() -> EnrollmentDiscovery)? = null,
        reauthenticate: (() -> Boolean)? = null,
        /** The three-way sign-in renewal; overrides [reauthenticate] (`true` renewed, `false` the stored login refused). */
        reauthenticateOutcome: (() -> ReauthenticationResult)? = null,
        authRetryBlockAfterMs: Long = ResearchSessionManager.AUTH_RETRY_BLOCK_AFTER_MS,
        authRetryInitialDelayMs: Long = ResearchSessionManager.AUTH_RETRY_INITIAL_DELAY_MS,
        authRetryMaxDelayMs: Long = ResearchSessionManager.AUTH_RETRY_MAX_DELAY_MS,
        loginExpired: () -> Boolean = { false },
        hostPreflight: (() -> HostPreflightResult)? = null,
        projectKey: String = PROJECT_KEY,
        ipc: FakeIpcServer? = FakeIpcServer(),
        spool: DurableSpool = DurableSpool(root.resolve("spool-$projectKey")),
        registration: AcpHostRegistration = AcpHostRegistration(registry),
        eventExecutor: Executor? = null,
        spillInboxFiles: SpillInboxFiles = SpillInboxFiles.SYSTEM,
        spillDrainerFactory: ((DurableSpool, String?) -> SpillDrainer)? = null,
        spoolDirectoryProvider: ((String) -> Path)? = null,
    ): Harness {
        val http = RecordingHttp(responder)
        val scheduler = FakeScheduler()
        val source = FakeIdeSource()
        val epochMs = AtomicLong(VALID_NOW.toEpochMilli())
        val instant = AtomicReference(VALID_NOW)
        val manager =
            ResearchSessionManager(
                projectKey = projectKey,
                transport = transport,
                compatibility = compatibility(),
                spoolProvider = { spool },
                source = source,
                proxyRuntimeResolver = ProxyRuntimeResolver { ProxyRuntimeResolution.Resolved(resolvedRuntime()) },
                acpHostRegistration = registration,
                packagedAgentInstaller = fakeAgentInstaller(),
                capabilityFilePathProvider = { null },
                capabilityRootProvider = { runtimeRoot },
                serverBaseUrlProvider = { "http://localhost:8008" },
                httpClient = http,
                // A null fake selects the production loopback IPC server.
                ipcServerFactory = ipc?.let { server -> { _: DurableSpool -> server } },
                uploaderFactory = { delivery },
                sessionStore = store,
                clock = { epochMs.get() },
                instantClock = { instant.get() },
                sessionIdFactory = { "local-session" },
                runIdFactory = { "run-${runs.incrementAndGet()}" },
                maintenanceScheduler = scheduler,
                enrollmentDiscoveryProvider = discovery,
                hostPreflightProvider = hostPreflight,
                reauthenticate =
                    reauthenticateOutcome
                        ?: reauthenticate?.let { renew ->
                            { if (renew()) ReauthenticationResult.RENEWED else ReauthenticationResult.REFUSED }
                        },
                authRetryBlockAfterMs = authRetryBlockAfterMs,
                authRetryInitialDelayMs = authRetryInitialDelayMs,
                authRetryMaxDelayMs = authRetryMaxDelayMs,
                loginExpired = loginExpired,
                eventExecutor = eventExecutor,
                spoolDirectoryProvider = spoolDirectoryProvider,
                spillInboxFiles = spillInboxFiles,
                spillDrainerFactory = spillDrainerFactory,
            )
        return Harness(http, transport, delivery, scheduler, source, ipc, spool, store, epochMs, instant, manager)
    }

    /** Activate and start the session with one qualifying activity; returns the first session id. */
    private fun Harness.activateRunning(): String {
        val activation = manager.activate("enrollment-1")
        assertTrue(activation is ResearchActivationResult.Activated, activation.toString())
        source.push(activity())
        assertEquals(SessionState.RUNNING, manager.currentSession?.state)
        return (activation as ResearchActivationResult.Activated).sessionId
    }

    private fun Harness.assertRuntimeAlive(message: String) {
        assertTrue(manager.isActive, "$message: manager active")
        assertTrue(manager.isCollecting, "$message: collector attached")
        assertTrue(AcpHostRegistration(registry).hasEntry(), "$message: ACP entry present")
        assertFalse(ipc?.closed == true, "$message: IPC server open")
        assertFalse(delivery.closed, "$message: uploader open")
        assertTrue(Files.exists(capabilityFileFor(manager)), "$message: capability file present")
        assertTrue(scheduler.cancelled.isEmpty(), "$message: maintenance loop never cancelled")
    }

    // ------------------------------------------------------------------
    // D-01: session rotation instead of runtime teardown
    // ------------------------------------------------------------------

    @Test
    fun `an idle maintenance tick rotates the session and keeps the whole runtime`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val h = harness(transport)
        assertEquals("session-1", h.activateRunning())
        val registryBefore = Files.readString(registry)
        val createsBefore = h.creates()
        val runBefore = h.manager.currentAgentRun
        assertNotNull(runBefore)
        assertEquals("session-1", h.spool.pending().last().event.researchSessionId)

        // Manifest policy: idle_timeout_seconds = 600.
        h.epochMs.addAndGet(600_001L)
        val tick = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

        assertTrue(tick is ResearchMaintenanceResult.Rotated, tick.toString())
        assertEquals("session-2", (tick as ResearchMaintenanceResult.Rotated).sessionId)
        assertEquals(2, transport.fetches.get(), "the idle end re-bootstraps exactly once")
        h.assertRuntimeAlive("after an idle rotation")
        assertEquals(registryBefore, Files.readString(registry), "a rotation never re-registers the ACP entry")
        assertEquals(createsBefore + 1, h.creates(), "the fresh session is opened on the server")
        assertEquals("session-2", bodyOf(h.heartbeats().last())["research_session_id"])
        assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state)
        assertEquals("session-2", h.manager.currentSession?.sessionId)
        assertNull(h.manager.state().blockReason, "a rotated session is not 'ended' for the participant")
        assertTrue(h.manager.state().holdsStudyContext)

        // The IPC context follows the new session but keeps the ACTIVATION run:
        // the frozen ACP entry hands that run id to the proxy, which stamps it
        // on every event, so rebinding to another run would refuse them all.
        val rebind = h.ipc!!.rebinds.single()
        assertEquals("session-2", rebind.researchSessionId)
        assertEquals("enrollment-1", rebind.enrollmentId)
        assertEquals(runBefore!!.runId, rebind.agentRunId, "the IPC keeps the activation run id")
        assertEquals(runBefore, h.manager.currentAgentRun, "the activation run is neither ended nor replaced")
        assertEquals("capability-2", h.delivery.adoptedCapabilities.last()["capability_id"])

        // Later IDE activity is attributed to the NEW session and starts it.
        h.source.push(activity())
        assertEquals("session-2", h.spool.pending().last().event.researchSessionId)
        assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
        assertEquals("session-2", h.store.load(storeKey(h.manager))?.sessionId)
    }

    @Test
    fun `a server session end on heartbeat rotates instead of tearing down`() {
        // Both spellings of a server-side end: the `ended` state on a 200 and a
        // 409 SESSION_TERMINAL.
        val answers =
            listOf<(Request) -> Response>(
                { request -> jsonResponse(request, 200, heartbeatBody(state = "ended")) },
                { request -> jsonResponse(request, 409, terminalBody("SESSION_TERMINAL")) },
            )
        answers.forEachIndexed { index, ended ->
            var serverEnded = false
            val transport =
                ScriptedTransport(
                    manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                    manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
                )
            val h =
                harness(
                    transport,
                    projectKey = "project-ended-$index",
                    responder =
                        sessionsResponder { request ->
                            if (serverEnded && request.url.encodedPath.endsWith("/heartbeat")) ended(request) else null
                        },
                    registration = AcpHostRegistration(registry, entryName = "entry-$index"),
                )
            h.activateRunning()
            val createsBefore = h.creates()
            serverEnded = true

            val tick = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

            // The fresh session's own heartbeat is answered by the same fake, so
            // it is ended too and left pending for the next tick: what matters
            // is that the runtime survived and a fresh session was opened.
            assertTrue(tick is ResearchMaintenanceResult.Rotated, "case $index: $tick")
            assertEquals("session-2", (tick as ResearchMaintenanceResult.Rotated).sessionId, "case $index")
            assertEquals(2, transport.fetches.get(), "case $index: the server end re-bootstraps exactly once")
            assertEquals(createsBefore + 1, h.creates(), "case $index: the fresh session is opened on the server")
            assertTrue(h.manager.isActive, "case $index")
            assertTrue(h.manager.isCollecting, "case $index")
            assertTrue(AcpHostRegistration(registry, entryName = "entry-$index").hasEntry(), "case $index")
            assertFalse(h.delivery.closed, "case $index: the uploader is never closed by a session end")
            assertFalse(h.ipc!!.closed, "case $index")
            assertEquals("session-2", h.ipc!!.rebinds.single().researchSessionId, "case $index")
            assertTrue(h.scheduler.cancelled.isEmpty(), "case $index: the loop keeps running")
            assertEquals("session-2", h.manager.currentSession?.sessionId, "case $index")

            // When the fake also ended the fresh session's first heartbeat (the 409
            // case), the pending rotation must not reopen session-2 under its own
            // id; a real server mints a new one, so the script offers session-3.
            transport.steps.addLast(manifest("capability-3", "2026-01-01T03:00:00Z", "session-3"))
            serverEnded = false
            val next = h.manager.performMaintenance()
            assertTrue(
                next is ResearchMaintenanceResult.Maintained || next is ResearchMaintenanceResult.Rotated,
                "case $index: later ticks keep heartbeating: $next",
            )
            assertNull(h.manager.state().blockReason, "case $index")
            assertTrue(h.manager.isActive, "case $index")
        }
    }

    @Test
    fun `a rotation with a retryable transport keeps the runtime and retries on the next tick`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                BootstrapTransportResult.Failure("backend down", retryable = true),
                BootstrapTransportResult.Failure("backend down", retryable = true),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val h = harness(transport)
        h.activateRunning()
        val createsBefore = h.creates()

        h.epochMs.addAndGet(600_001L)
        val first = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

        assertTrue(first is ResearchMaintenanceResult.Retryable, first.toString())
        assertEquals(2, transport.fetches.get())
        h.assertRuntimeAlive("while a rotation is pending")
        assertEquals(SessionState.ENDED, h.manager.currentSession?.state, "the old session ended locally")
        val pending = h.manager.state()
        assertEquals(StudyBlockReason.SESSION_ROTATING, pending.blockReason, "the participant sees 'reconnecting'")
        assertEquals(StudyComponentState.UNAVAILABLE, pending.sessionState)
        assertTrue(pending.holdsStudyContext, "the study still owns the project while reconnecting")
        assertEquals(createsBefore, h.creates(), "no server session can be opened without a manifest")

        // INV2: events captured meanwhile keep the OLD scope/session id and are
        // spooled (the server accepts them within its grace window), never dropped.
        val spooledBefore = h.spool.pending().size
        h.source.push(activity())
        assertEquals(spooledBefore + 1, h.spool.pending().size, "events during a pending rotation are spooled")
        assertEquals("session-1", h.spool.pending().last().event.researchSessionId)
        assertEquals(SessionState.ENDED, h.manager.currentSession?.state, "an ended session is never advanced")

        val second = h.manager.performMaintenance()
        assertTrue(second is ResearchMaintenanceResult.Retryable, second.toString())
        assertEquals(3, transport.fetches.get(), "every tick retries the rotation")
        h.assertRuntimeAlive("after a second failed rotation")

        val third = h.manager.performMaintenance()
        assertTrue(third is ResearchMaintenanceResult.Rotated, third.toString())
        assertEquals("session-2", (third as ResearchMaintenanceResult.Rotated).sessionId)
        assertEquals(4, transport.fetches.get())
        assertEquals(createsBefore + 1, h.creates())
        assertNull(h.manager.state().blockReason)
        h.assertRuntimeAlive("after the rotation completed")
        assertEquals("session-2", h.ipc!!.rebinds.single().researchSessionId)
    }

    @Test
    fun `a rotation handed the ended session's own id waits for the server to close it`() {
        // The server's activity marker trails the local one by up to one
        // heartbeat, so the first re-bootstrap after a local idle end may still
        // name the session we just ended. It is never reopened under its own id.
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-1b", "2026-01-01T01:30:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val h = harness(transport)
        h.activateRunning()
        val createsBefore = h.creates()
        val run = h.manager.currentAgentRun

        h.epochMs.addAndGet(600_001L)
        val first = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

        assertTrue(first is ResearchMaintenanceResult.Retryable, first.toString())
        assertEquals(2, transport.fetches.get())
        assertEquals("session-1", h.manager.currentSession?.sessionId)
        assertEquals(SessionState.ENDED, h.manager.currentSession?.state, "the ended session is not reopened")
        assertEquals(SessionState.ENDED, h.store.load(storeKey(h.manager))?.state, "the persisted ENDED document is kept")
        assertEquals(StudyBlockReason.SESSION_ROTATING, h.manager.state().blockReason, "the rotation stays pending")
        assertEquals(createsBefore, h.creates(), "no POST /sessions/ for the ended id")
        assertTrue(h.ipc!!.rebinds.isEmpty(), "the IPC context is untouched")
        assertEquals(run, h.manager.currentAgentRun, "the run is untouched")
        assertEquals(listOf("capability-1"), h.delivery.adoptedCapabilities.map { it["capability_id"] })
        h.assertRuntimeAlive("while waiting for the server to close the ended session")

        val second = h.manager.performMaintenance()

        assertTrue(second is ResearchMaintenanceResult.Rotated, second.toString())
        assertEquals("session-2", (second as ResearchMaintenanceResult.Rotated).sessionId)
        assertEquals(3, transport.fetches.get())
        assertEquals(createsBefore + 1, h.creates())
        assertEquals("session-2", h.ipc!!.rebinds.single().researchSessionId)
        assertEquals("capability-2", h.delivery.adoptedCapabilities.last()["capability_id"])
        assertNull(h.manager.state().blockReason)
    }

    @Test
    fun `after a rotation the live IPC still accepts ACP events stamped with the activation run id`() {
        // Production IPC server (no fake): the proxy launched from the frozen ACP
        // entry stamps the ACTIVATION run id on every event it posts, before and
        // after a rotation. Those events must bind to the NEW session.
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val h = harness(transport, ipc = null)
        try {
            h.activateRunning()
            val runId = h.manager.currentAgentRun!!.runId
            val args = registryArgs(AcpHostRegistration.DEFAULT_ENTRY_NAME)
            val endpoint = argAfter(args, AcpHostRegistration.SPOOL_ENDPOINT_FLAG)
            assertNotNull(endpoint)
            assertEquals(runId, argAfter(args, AcpHostRegistration.AGENT_RUN_ID_FLAG), "the entry carries the activation run")
            val ipcCapability = Files.readString(capabilityFileFor(h.manager)).trim()

            h.epochMs.addAndGet(600_001L)
            val tick = h.manager.performMaintenance()

            assertTrue(tick is ResearchMaintenanceResult.Rotated, tick.toString())
            assertEquals("session-2", (tick as ResearchMaintenanceResult.Rotated).sessionId)
            assertEquals(runId, h.manager.currentAgentRun?.runId, "the activation run survives the rotation")

            val acp = acpEvent(runId, "acp-after-rotation")
            val response = postToIpc(endpoint!!, ipcCapability, listOf(acp))

            assertEquals(200, response.statusCode(), response.body())
            val ack = parseCanonicalJson(response.body()) as Map<*, *>
            assertEquals(listOf(acp.eventId), ack["accepted"], response.body())
            assertTrue((ack["rejected"] as List<*>).isEmpty(), response.body())
            val stored = h.spool.pending().single { it.eventId == acp.eventId }.event
            assertEquals("session-2", stored.researchSessionId, "bound to the rotated session")
            assertEquals(runId, stored.agentRunId, "bound to the activation run")
            assertEquals("enrollment-1", stored.enrollmentId)
            assertEquals("study-1", stored.studyId)

            // An IDE-source event through the same endpoint belongs to the session,
            // not to the run (TA-04).
            val ide =
                builder(emitterId = "ide-probe", source = EventSource.IDE, eventIds = IdSequence("ide-after-rotation"))
                    .build(eventType = CanonicalEventTypes.TOOL_STARTED)
            val ideResponse = postToIpc(endpoint, ipcCapability, listOf(ide))

            assertEquals(listOf(ide.eventId), (parseCanonicalJson(ideResponse.body()) as Map<*, *>)["accepted"], ideResponse.body())
            val storedIde = h.spool.pending().single { it.eventId == ide.eventId }.event
            assertNull(storedIde.agentRunId)
            assertEquals("session-2", storedIde.researchSessionId)
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `the public heartbeat and idle checks rotate too`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
                manifest("capability-3", "2026-01-01T03:00:00Z", "session-3"),
            )
        val h = harness(transport)
        h.activateRunning()

        h.epochMs.addAndGet(600_001L)
        val heartbeat = h.manager.heartbeat()

        assertEquals(SessionState.NOT_STARTED, (heartbeat as ResearchSessionResult.Applied).sessionState)
        assertEquals("session-2", h.manager.currentSession?.sessionId)
        h.assertRuntimeAlive("after heartbeat() rotated")

        h.source.push(activity())
        h.epochMs.addAndGet(600_001L)
        val idle = h.manager.checkIdle()

        assertEquals(SessionState.NOT_STARTED, (idle as ResearchSessionResult.Applied).sessionState)
        assertEquals("session-3", h.manager.currentSession?.sessionId)
        assertEquals(3, transport.fetches.get())
        h.assertRuntimeAlive("after checkIdle() rotated")
    }

    // ------------------------------------------------------------------
    // Refresh authentication (D-01): re-acquire the sign-in, stay retryable
    // ------------------------------------------------------------------

    @Test
    fun `a refresh refused as not authenticated re-acquires the sign-in and retries in the same tick`() {
        val reauths = AtomicInteger()
        val transport =
            ScriptedTransport(
                // Inside the 120 s refresh margin at VALID_NOW (00:30).
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Failure("not signed in", retryable = false, rejection = BootstrapRejection.NOT_AUTHENTICATED),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"),
            )
        val h = harness(transport, reauthenticate = { reauths.incrementAndGet() > 0 })
        h.activateRunning()

        val tick = h.manager.performMaintenance()

        assertTrue(tick is ResearchMaintenanceResult.Maintained, tick.toString())
        assertTrue((tick as ResearchMaintenanceResult.Maintained).capabilityRefreshed)
        assertEquals(1, reauths.get(), "the sign-in is renewed once")
        assertEquals(3, transport.fetches.get(), "the acquire is retried in the same tick after renewing")
        assertEquals("capability-2", h.delivery.adoptedCapabilities.last()["capability_id"])
        assertNull(h.manager.state().blockReason)
        h.assertRuntimeAlive("after an in-tick re-authentication")
    }

    @Test
    fun `a refresh that stays unauthenticated is retryable and asks for a sign-in only after the capability expired for long enough`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Failure("not signed in", retryable = false, rejection = BootstrapRejection.NOT_AUTHENTICATED),
            )
        val h = harness(transport, reauthenticate = { false }, authRetryBlockAfterMs = 60_000L)
        h.activateRunning()

        // Held capability still valid: an authentication refusal is just retryable.
        val first = h.manager.performMaintenance()
        assertTrue(first is ResearchMaintenanceResult.Maintained, first.toString())
        assertNull(h.manager.state().blockReason)
        h.assertRuntimeAlive("after the first refused refresh")

        // Capability expired, but the refusal has not lasted long enough yet.
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.epochMs.addAndGet(30_000L)
        assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }
        assertNull(h.manager.state().blockReason, "no sign-in prompt before the retry window elapsed")

        h.epochMs.addAndGet(30_001L)
        assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

        val blocked = h.manager.state()
        assertEquals(StudyBlockReason.AUTHENTICATION_REQUIRED, blocked.blockReason)
        assertEquals(ResearchSessionManager.AUTHENTICATION_REQUIRED_DETAIL, blocked.blockReasonDetail)
        h.assertRuntimeAlive("while a sign-in is required (the runtime stays registered)")

        // A later successful refresh (the participant signed in) clears it.
        h.manager.authenticationRestored() // a sign-in clears the retry gate, so this tick re-bootstraps at once
        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"))
        val recovered = h.manager.performMaintenance()

        assertTrue(recovered is ResearchMaintenanceResult.Maintained, recovered.toString())
        assertNull(h.manager.state().blockReason)
        assertEquals("capability-2", h.delivery.adoptedCapabilities.last()["capability_id"])
    }

    // ------------------------------------------------------------------
    // Expired login: the refresh retry gate
    // ------------------------------------------------------------------

    private fun notAuthenticated(): BootstrapTransportResult =
        BootstrapTransportResult.Failure("not signed in", retryable = false, rejection = BootstrapRejection.NOT_AUTHENTICATED)

    private fun isSessionSignal(request: Request): Boolean =
        request.url.encodedPath.endsWith("/heartbeat") || request.url.encodedPath.endsWith("/activity")

    /**
     * The research server's answers for an expired capability: a heartbeat or
     * activity report carrying one of [expired] is refused with 403
     * `CAPABILITY_INVALID`. [override] answers first, as the server checks the
     * study and the session before the capability.
     */
    private fun expiredCapabilityResponder(
        vararg expired: String,
        override: (Request) -> Response? = { null },
    ): (Request) -> Response =
        sessionsResponder { request ->
            override(request) ?: run {
                val capabilityId = if (isSessionSignal(request)) (bodyOf(request)["capability"] as? Map<*, *>)?.get("capability_id") else null
                if (capabilityId is String && capabilityId in expired) jsonResponse(request, 403, terminalBody("CAPABILITY_INVALID")) else null
            }
        }

    @Test
    fun `an expired login makes one bootstrap and one sign-in request per retry delay instead of two of each every tick`() {
        val reauths = AtomicInteger()
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h =
            harness(transport, responder = expiredCapabilityResponder("capability-1"), reauthenticate = {
                reauths.incrementAndGet()
                false
            })
        h.activateRunning()
        val heartbeatsBefore = h.heartbeats().size
        // The held capability has expired and the stored login is refused too.
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))

        val first = h.manager.performMaintenance()

        assertTrue(first is ResearchMaintenanceResult.Retryable, first.toString())
        assertEquals(2, transport.fetches.get(), "one bootstrap after the activation's")
        assertEquals(1, reauths.get(), "one sign-in renewal")
        assertEquals(heartbeatsBefore + 1, h.heartbeats().size, "the heartbeat is still sent")

        repeat(5) {
            h.epochMs.addAndGet(10_000L)
            val tick = h.manager.performMaintenance()
            assertTrue(tick is ResearchMaintenanceResult.Retryable, tick.toString())
        }

        assertEquals(2, transport.fetches.get(), "no bootstrap while the retry gate is closed, forced refresh included")
        assertEquals(1, reauths.get(), "no sign-in renewal while the retry gate is closed")
        assertEquals(heartbeatsBefore + 6, h.heartbeats().size, "one heartbeat per tick")
        assertTrue(h.activityReports().isEmpty(), "no activity report the server could only refuse")
        h.assertRuntimeAlive("while the login is expired")

        h.epochMs.addAndGet(10_000L)
        h.manager.performMaintenance()

        assertEquals(3, transport.fetches.get(), "the first tick after the 1-minute delay tries again")
        assertEquals(2, reauths.get())
    }

    @Test
    fun `the retry delay doubles on every refusal that survives the sign-in renewal and is capped`() {
        assertEquals(60_000L, ResearchSessionManager.AUTH_RETRY_INITIAL_DELAY_MS)
        assertEquals(600_000L, ResearchSessionManager.AUTH_RETRY_MAX_DELAY_MS)
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h = harness(transport, reauthenticate = { false }, authRetryInitialDelayMs = 1_000L, authRetryMaxDelayMs = 5_000L)
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.manager.performMaintenance()
        assertEquals(2, transport.fetches.get())

        for (expectedDelay in listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L)) {
            val fetches = transport.fetches.get()
            h.epochMs.addAndGet(expectedDelay - 1)
            h.manager.performMaintenance()
            assertEquals(fetches, transport.fetches.get(), "still waiting 1 ms before the $expectedDelay ms delay ran out")
            h.epochMs.addAndGet(1L)
            h.manager.performMaintenance()
            assertEquals(fetches + 1, transport.fetches.get(), "one bootstrap once the $expectedDelay ms delay ran out")
        }
    }

    @Test
    fun `a restored sign-in lets the next tick re-bootstrap at once and changes nothing else`() {
        val reauths = AtomicInteger()
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h =
            harness(transport, reauthenticate = {
                reauths.incrementAndGet()
                false
            })
        // Safe before any activation and without a closed gate.
        assertDoesNotThrow { h.manager.authenticationRestored() }
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.manager.performMaintenance()
        h.epochMs.addAndGet(10_000L)
        h.manager.performMaintenance()
        assertEquals(2, transport.fetches.get(), "the gate is closed")
        val registryBefore = Files.readString(registry)
        val scheduledBefore = h.scheduler.scheduled.size

        repeat(3) { h.manager.authenticationRestored() }

        h.assertRuntimeAlive("after the sign-in was restored")
        assertEquals(registryBefore, Files.readString(registry), "the ACP entry is untouched")
        assertEquals(scheduledBefore, h.scheduler.scheduled.size, "the maintenance loop is not rescheduled")
        assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
        assertEquals(listOf("start"), h.delivery.lifecycle, "the uploader is neither restarted nor closed")
        assertEquals(2, transport.fetches.get(), "restoring makes no request by itself")

        h.manager.performMaintenance()

        assertEquals(3, transport.fetches.get(), "the next tick tries at once, inside the old delay")
        assertEquals(2, reauths.get())
    }

    /**
     * Issue 27 item 8 (Opus L4): while the stored login is marked expired, the capability refresh
     * sends neither a bootstrap nor a sign-in renewal with it, also once a retry delay ran out; the
     * study keeps collecting into its spool. Once the login is live again the next tick refreshes.
     */
    @Test
    fun `while the stored login is marked expired the capability refresh sends nothing with it`() {
        var expired = false
        val reauths = AtomicInteger()
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h =
            harness(transport, reauthenticate = {
                reauths.incrementAndGet()
                false
            }, loginExpired = { expired })
        h.activateRunning()
        val fetchesBefore = transport.fetches.get()

        expired = true
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z")) // inside the refresh margin
        repeat(3) {
            h.manager.performMaintenance()
            h.epochMs.addAndGet(ResearchSessionManager.AUTH_RETRY_INITIAL_DELAY_MS) // past the first retry delay
        }

        assertEquals(fetchesBefore, transport.fetches.get(), "a bootstrap was sent with the refused login")
        assertEquals(0, reauths.get(), "a sign-in renewal was sent with the refused login")
        assertEquals(SessionState.RUNNING, h.manager.currentSession?.state, "collection goes on")

        expired = false
        transport.steps.clear()
        transport.steps.addLast(manifest("capability-2", "2026-01-01T00:40:00Z", "session-1"))
        h.manager.performMaintenance()

        assertEquals(fetchesBefore + 1, transport.fetches.get(), "the live login refreshes at the next tick")
    }

    @Test
    fun `a successful refresh resets the retry delay`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h = harness(transport, reauthenticate = { false }, authRetryInitialDelayMs = 1_000L, authRetryMaxDelayMs = 60_000L)
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.manager.performMaintenance() // refused: waits 1 s
        h.epochMs.addAndGet(1_000L)
        h.manager.performMaintenance() // refused: waits 2 s
        h.epochMs.addAndGet(2_000L)
        h.manager.performMaintenance() // refused: waits 4 s
        assertEquals(4, transport.fetches.get())

        // The login works again; the fresh capability is again inside the refresh margin.
        transport.steps.addLast(manifest("capability-2", "2026-01-01T00:33:00Z", "session-1"))
        h.epochMs.addAndGet(4_000L)
        val refreshed = h.manager.performMaintenance()

        assertTrue(refreshed is ResearchMaintenanceResult.Maintained, refreshed.toString())
        assertTrue((refreshed as ResearchMaintenanceResult.Maintained).capabilityRefreshed)
        assertEquals(5, transport.fetches.get())

        // The next refusal waits the initial 1 s again, not 8 s.
        transport.steps.addLast(notAuthenticated())
        h.manager.performMaintenance()
        assertEquals(6, transport.fetches.get())
        h.epochMs.addAndGet(999L)
        h.manager.performMaintenance()
        assertEquals(6, transport.fetches.get())
        h.epochMs.addAndGet(1L)
        h.manager.performMaintenance()
        assertEquals(7, transport.fetches.get())
    }

    @Test
    fun `the sign-in block still appears while the retry gate is closed and clears on the next successful refresh`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h =
            harness(
                transport,
                responder = expiredCapabilityResponder("capability-1"),
                reauthenticate = { false },
                authRetryBlockAfterMs = 60_000L,
                authRetryInitialDelayMs = 300_000L,
                authRetryMaxDelayMs = 300_000L,
            )
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.manager.performMaintenance() // refused: the gate closes for 5 minutes
        assertNull(h.manager.state().blockReason)

        h.epochMs.addAndGet(59_999L)
        h.manager.performMaintenance()
        assertNull(h.manager.state().blockReason, "no sign-in prompt before the block delay")

        h.epochMs.addAndGet(1L)
        val gated = h.manager.performMaintenance()

        assertTrue(gated is ResearchMaintenanceResult.Retryable, gated.toString())
        val blocked = h.manager.state()
        assertEquals(StudyBlockReason.AUTHENTICATION_REQUIRED, blocked.blockReason)
        assertEquals(ResearchSessionManager.AUTHENTICATION_REQUIRED_DETAIL, blocked.blockReasonDetail)
        assertEquals(2, transport.fetches.get(), "the block comes from a gated answer, without a request")
        h.assertRuntimeAlive("while a sign-in is required behind the retry gate")

        h.manager.authenticationRestored()
        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"))
        val recovered = h.manager.performMaintenance()

        assertTrue(recovered is ResearchMaintenanceResult.Maintained, recovered.toString())
        assertNull(h.manager.state().blockReason)
        assertEquals(3, transport.fetches.get())
        assertEquals("capability-2", h.delivery.adoptedCapabilities.last()["capability_id"])
    }

    @Test
    fun `without a sign-in signal a good manifest is picked up by the first tick after the retry delay and clears the block`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h = harness(transport, responder = expiredCapabilityResponder("capability-1"), reauthenticate = { false }, authRetryBlockAfterMs = 0L)
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.manager.performMaintenance()
        assertEquals(StudyBlockReason.AUTHENTICATION_REQUIRED, h.manager.state().blockReason)
        assertEquals(2, transport.fetches.get())

        // The server would accept again, but nothing told the manager.
        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"))
        h.epochMs.addAndGet(ResearchSessionManager.AUTH_RETRY_INITIAL_DELAY_MS - 1)
        val waiting = h.manager.performMaintenance()

        assertTrue(waiting is ResearchMaintenanceResult.Retryable, waiting.toString())
        assertEquals(2, transport.fetches.get(), "not picked up inside the delay")
        assertEquals(StudyBlockReason.AUTHENTICATION_REQUIRED, h.manager.state().blockReason)

        h.epochMs.addAndGet(1L)
        val recovered = h.manager.performMaintenance()

        assertTrue(recovered is ResearchMaintenanceResult.Maintained, recovered.toString())
        assertTrue((recovered as ResearchMaintenanceResult.Maintained).capabilityRefreshed)
        assertEquals(3, transport.fetches.get())
        assertNull(h.manager.state().blockReason)
        assertEquals("capability-2", h.delivery.adoptedCapabilities.last()["capability_id"])
    }

    @Test
    fun `a transport failure never closes the retry gate`() {
        val reauths = AtomicInteger()
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Failure("connection reset", retryable = true),
            )
        val h =
            harness(transport, reauthenticate = {
                reauths.incrementAndGet()
                false
            })
        h.activateRunning()
        val heartbeatsBefore = h.heartbeats().size
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))

        repeat(3) {
            h.manager.performMaintenance()
            h.epochMs.addAndGet(1_000L)
        }

        assertEquals(4, transport.fetches.get(), "every tick retries the bootstrap")
        assertEquals(0, reauths.get(), "a transport failure is not a sign-in problem")
        assertEquals(heartbeatsBefore + 3, h.heartbeats().size, "the ticks are not kept quiet")
    }

    @Test
    fun `the forced refresh after a refused heartbeat is gated too`() {
        val reauths = AtomicInteger()
        var capabilityRefused = false
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"), notAuthenticated())
        val h =
            harness(
                transport,
                responder =
                    sessionsResponder { request ->
                        if (capabilityRefused && request.url.encodedPath.endsWith("/heartbeat")) {
                            jsonResponse(request, 403, terminalBody("CAPABILITY_INVALID"))
                        } else {
                            null
                        }
                    },
                reauthenticate = {
                    reauths.incrementAndGet()
                    false
                },
            )
        h.activateRunning()
        val heartbeatsBefore = h.heartbeats().size
        capabilityRefused = true

        val first = h.manager.performMaintenance()

        assertTrue(first is ResearchMaintenanceResult.Retryable, first.toString())
        assertEquals(2, transport.fetches.get(), "the expired-capability answer forced one refresh")
        assertEquals(1, reauths.get())
        assertEquals(heartbeatsBefore + 1, h.heartbeats().size)

        repeat(3) {
            h.epochMs.addAndGet(10_000L)
            val tick = h.manager.performMaintenance()
            assertTrue(tick is ResearchMaintenanceResult.Retryable, tick.toString())
        }

        assertEquals(2, transport.fetches.get(), "the forced refresh waits for the gate")
        assertEquals(1, reauths.get())
        assertEquals(heartbeatsBefore + 4, h.heartbeats().size, "one heartbeat per tick; only its forced refresh is gated")
        h.assertRuntimeAlive("while the forced refresh is gated")
    }

    @Test
    fun `a session rotation inside the retry delay is gated too`() {
        val reauths = AtomicInteger()
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h =
            harness(
                transport,
                reauthenticate = {
                    reauths.incrementAndGet()
                    false
                },
                authRetryInitialDelayMs = 900_000L,
                authRetryMaxDelayMs = 900_000L,
            )
        h.activateRunning()
        // The capability refresh is refused: the gate closes for 15 minutes.
        h.manager.performMaintenance()
        assertEquals(2, transport.fetches.get())
        assertEquals(1, reauths.get())

        // Idle past the 600 s timeout: the session ends and must be replaced.
        h.epochMs.addAndGet(600_001L)
        val idle = h.manager.performMaintenance()
        val pending = h.manager.performMaintenance()

        assertTrue(idle is ResearchMaintenanceResult.Retryable, idle.toString())
        assertTrue(pending is ResearchMaintenanceResult.Retryable, pending.toString())
        assertEquals(true, h.manager.currentSession?.isTerminal, "the ended session waits for its replacement")
        assertEquals(2, transport.fetches.get(), "the rotation's bootstrap waits for the gate")
        assertEquals(1, reauths.get())
        assertTrue(h.manager.isActive)

        h.manager.authenticationRestored()
        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"))
        val rotated = h.manager.performMaintenance()

        assertTrue(rotated is ResearchMaintenanceResult.Rotated, rotated.toString())
        assertEquals("session-2", (rotated as ResearchMaintenanceResult.Rotated).sessionId)
        assertEquals(3, transport.fetches.get())
    }

    @Test
    fun `qualifying activity from before and during skipped ticks is reported once the gate opens`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h = harness(transport, responder = expiredCapabilityResponder("capability-1"), reauthenticate = { false })
        h.activateRunning() // the first qualifying activity is pending
        val heartbeatsBefore = h.heartbeats().size
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        repeat(3) {
            h.manager.performMaintenance()
            h.epochMs.addAndGet(10_000L)
        }
        h.source.push(activity())
        h.manager.performMaintenance()
        assertTrue(h.activityReports().isEmpty(), "skipped ticks send no activity report")
        assertEquals(heartbeatsBefore + 4, h.heartbeats().size, "but every tick still heartbeats")

        h.manager.authenticationRestored()
        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"))
        val resumed = h.manager.performMaintenance()

        assertTrue(resumed is ResearchMaintenanceResult.Maintained, resumed.toString())
        val report = h.activityReports().single()
        assertEquals("capability-2", (bodyOf(report)["capability"] as Map<*, *>)["capability_id"], "reported with the fresh capability")
        assertEquals("session-1", bodyOf(report)["research_session_id"])

        h.manager.performMaintenance()
        assertEquals(1, h.activityReports().size, "the pending report was consumed once")
    }

    @Test
    fun `membership discovery that keeps the active manager opens the retry gate`() {
        val reauths = AtomicInteger()
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h =
            harness(transport, reauthenticate = {
                reauths.incrementAndGet()
                false
            })
        val service = serviceOver(h)
        service.manager()
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        h.manager.performMaintenance()
        h.epochMs.addAndGet(10_000L)
        h.manager.performMaintenance()
        assertEquals(2, transport.fetches.get(), "the gate is closed")

        val reconciled = service.reconcileFromServer()

        assertEquals(ResearchReconciliationResult.StudyOwned(activation = null), reconciled, "the active manager is kept")
        h.assertRuntimeAlive("after a reconciliation that kept the manager")
        h.manager.performMaintenance()
        assertEquals(3, transport.fetches.get(), "the next tick re-bootstraps at once")
        assertEquals(2, reauths.get())
    }

    @Test
    fun `a stopped study still ends collection through the heartbeat while the retry gate is closed`() {
        // The server checks the study before the capability, on the heartbeat and
        // the activity report alike: an expired capability never hides STUDY_STOPPED.
        var stopped = false
        val stoppedStudy: (Request) -> Response? = { request ->
            if (stopped && isSessionSignal(request)) jsonResponse(request, 403, terminalBody("STUDY_STOPPED")) else null
        }

        /** One context whose login expired; [gated] decides whether the sign-in renewal is refused (gate) or failed (no gate). */
        fun context(gated: Boolean): Harness {
            val name = if (gated) "gated" else "ungated"
            val h =
                harness(
                    ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated()),
                    responder = expiredCapabilityResponder("capability-1", override = stoppedStudy),
                    reauthenticateOutcome = { if (gated) ReauthenticationResult.REFUSED else ReauthenticationResult.FAILED },
                    projectKey = "project-stop-$name",
                    registration = AcpHostRegistration(registry, entryName = "entry-stop-$name"),
                )
            h.activateRunning()
            h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Retryable, name)
            return h
        }
        val gated = context(gated = true)
        val ungated = context(gated = false)
        assertEquals(2, gated.transport.fetches.get(), "the gate is closed")
        val gatedHeartbeats = gated.heartbeats().size

        stopped = true
        gated.epochMs.addAndGet(10_000L)
        ungated.epochMs.addAndGet(10_000L)
        val gatedEnd = gated.manager.performMaintenance()
        val ungatedEnd = ungated.manager.performMaintenance()

        assertTrue(gatedEnd is ResearchMaintenanceResult.Ended, gatedEnd.toString())
        assertEquals(ungatedEnd, gatedEnd, "the same end as without a gate")
        assertEquals(gatedHeartbeats + 1, gated.heartbeats().size, "seen by the heartbeat")
        assertEquals(2, gated.transport.fetches.get(), "without any bootstrap")
        listOf("gated" to gated, "ungated" to ungated).forEach { (name, h) ->
            assertFalse(h.manager.isActive, name)
            assertFalse(AcpHostRegistration(registry, entryName = "entry-stop-$name").hasEntry(), "$name: the ACP entry is removed")
            assertTrue(h.delivery.closed, "$name: the uploader is closed")
            assertEquals(true, h.ipc?.closed, "$name: the IPC endpoint is closed")
        }
        assertEquals(ungated.manager.state().blockReason, gated.manager.state().blockReason)
        assertEquals(ungated.manager.state().blockReasonDetail, gated.manager.state().blockReasonDetail)
        assertEquals(ungated.manager.currentSession?.state, gated.manager.currentSession?.state)
        assertEquals(ungated.store.load(storeKey(ungated.manager))?.state, gated.store.load(storeKey(gated.manager))?.state)
    }

    @Test
    fun `a sign-in renewal that fails for any other reason never closes the retry gate`() {
        listOf<Pair<String, () -> ReauthenticationResult>>(
            "network error" to { throw java.io.IOException("connection reset") },
            "server error" to { ReauthenticationResult.FAILED },
        ).forEachIndexed { index, (label, outcome) ->
            val renewals = AtomicInteger()
            val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
            val h =
                harness(
                    transport,
                    reauthenticateOutcome = {
                        renewals.incrementAndGet()
                        outcome()
                    },
                    projectKey = "project-renew-$index",
                    registration = AcpHostRegistration(registry, entryName = "entry-renew-$index"),
                )
            h.activateRunning()
            h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))

            repeat(3) {
                h.manager.performMaintenance()
                h.epochMs.addAndGet(1_000L)
            }

            assertEquals(4, transport.fetches.get(), "$label: every tick re-bootstraps, as before the gate")
            assertEquals(3, renewals.get(), "$label: every tick tries the sign-in renewal")
        }

        // The service's classification of a failed stored-login acquire.
        assertEquals(ReauthenticationResult.FAILED, reauthenticationFailureOf(java.io.IOException("connection reset")))
        assertEquals(ReauthenticationResult.FAILED, reauthenticationFailureOf(ServerException("Server error : 500", 500)))
        assertEquals(ReauthenticationResult.FAILED, reauthenticationFailureOf(ClientException("Client error : 403", 403)))
        assertEquals(ReauthenticationResult.REFUSED, reauthenticationFailureOf(ClientException("Client error : 401", 401)))
    }

    @Test
    fun `a not-permitted refusal never closes the retry gate and keeps its sign-in renewal and block timer`() {
        val renewals = AtomicInteger()
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Failure("forbidden", retryable = false, rejection = BootstrapRejection.NOT_PERMITTED),
            )
        val h =
            harness(
                transport,
                reauthenticateOutcome = {
                    renewals.incrementAndGet()
                    ReauthenticationResult.REFUSED
                },
                authRetryBlockAfterMs = 0L,
            )
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))

        repeat(3) {
            h.manager.performMaintenance()
            h.epochMs.addAndGet(1_000L)
        }

        assertEquals(4, transport.fetches.get(), "every tick re-bootstraps")
        assertEquals(3, renewals.get(), "a NOT_PERMITTED answer still tries the sign-in renewal")
        assertEquals(StudyBlockReason.AUTHENTICATION_REQUIRED, h.manager.state().blockReason, "and still counts for the sign-in block")
    }

    @Test
    fun `a sign-in restored while the refused attempt is in flight keeps the gate open`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h = harness(transport, reauthenticate = { false })
        h.activateRunning()
        h.instant.set(Instant.parse("2026-01-01T00:32:00Z"))
        // The participant signs in again while the bootstrap that is refused is on the wire.
        transport.onFetch = { number -> if (number == 2) h.manager.authenticationRestored() }

        h.manager.performMaintenance()
        assertEquals(2, transport.fetches.get())
        h.manager.performMaintenance()

        assertEquals(3, transport.fetches.get(), "a refusal from before the sign-in does not close the gate")

        // The same refusal without a sign-in in flight does close it.
        h.manager.performMaintenance()
        assertEquals(3, transport.fetches.get())
    }

    @Test
    fun `a re-activation forgets the retry gate so the next tick re-bootstraps at once`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                notAuthenticated(),
                manifest("capability-2", "2026-01-01T00:31:00Z", "session-1"),
                notAuthenticated(),
            )
        val h = harness(transport, reauthenticate = { false })
        h.activateRunning()
        h.manager.performMaintenance() // refused: the gate closes for a minute
        h.epochMs.addAndGet(10_000L)
        h.manager.performMaintenance()
        assertEquals(2, transport.fetches.get(), "the gate is closed")

        // A re-activation tears the runtime down first (clearTransientConditions).
        val reactivated = h.manager.activate("enrollment-1")

        assertTrue(reactivated is ResearchActivationResult.Activated, reactivated.toString())
        assertEquals(3, transport.fetches.get(), "the activation's own bootstrap")
        h.manager.performMaintenance()
        assertEquals(4, transport.fetches.get(), "the next refresh is not held by the old gate")
    }

    @Test
    fun `while the held capability is still valid a closed gate never holds back the activity report`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"), notAuthenticated())
        val h = harness(transport, reauthenticate = { false })
        h.activateRunning() // a qualifying activity is pending

        // Inside the refresh margin, not expired: the refresh is refused and closes the gate.
        h.manager.performMaintenance()

        assertEquals(2, transport.fetches.get())
        assertEquals(1, h.activityReports().size, "reported on the tick that closed the gate")

        h.source.push(activity())
        h.epochMs.addAndGet(10_000L)
        val gated = h.manager.performMaintenance()

        assertTrue(gated is ResearchMaintenanceResult.Maintained, gated.toString())
        assertEquals(2, transport.fetches.get(), "the gate is closed")
        assertEquals(2, h.activityReports().size, "reported on a tick that started with the gate closed")
    }

    // ------------------------------------------------------------------
    // D-04: the kill switch is a pause; REVOKED only when confirmed
    // ------------------------------------------------------------------

    @Test
    fun `a kill-switch answer pauses without teardown and resumes on the next accepted heartbeat`() {
        listOf(409, 403).forEachIndexed { index, status ->
            var engaged = false
            val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
            val h =
                harness(
                    transport,
                    projectKey = "project-kill-$index",
                    responder =
                        sessionsResponder { request ->
                            if (engaged && request.url.encodedPath.endsWith("/heartbeat")) {
                                jsonResponse(request, status, terminalBody("KILL_SWITCH_ENGAGED"))
                            } else {
                                null
                            }
                        },
                    registration = AcpHostRegistration(registry, entryName = "entry-kill-$index"),
                )
            h.activateRunning()
            engaged = true

            val paused = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

            assertTrue(paused is ResearchMaintenanceResult.Paused, "HTTP $status: $paused")
            assertEquals(StudyBlockReason.KILL_SWITCH_ENGAGED, (paused as ResearchMaintenanceResult.Paused).reason)
            val state = h.manager.state()
            assertEquals(StudyBlockReason.KILL_SWITCH_ENGAGED, state.blockReason, "HTTP $status")
            assertEquals(StudyComponentState.AVAILABLE, state.sessionState, "HTTP $status: the session state is unchanged")
            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state, "HTTP $status")
            assertTrue(h.manager.isActive, "HTTP $status")
            assertTrue(h.manager.isCollecting, "HTTP $status")
            assertTrue(AcpHostRegistration(registry, entryName = "entry-kill-$index").hasEntry(), "HTTP $status")
            assertFalse(h.delivery.closed, "HTTP $status: a pause never closes the uploader")
            assertTrue(h.scheduler.cancelled.isEmpty(), "HTTP $status: the loop keeps retrying at its cadence")
            assertEquals(1, transport.fetches.get(), "HTTP $status: a pause never re-bootstraps")
            assertEquals(SessionState.RUNNING, h.store.load(storeKey(h.manager))?.state, "HTTP $status: nothing terminal is persisted")

            // Still paused on the next tick, then lifted by the first 2xx.
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Paused, "HTTP $status")
            engaged = false
            val resumed = h.manager.performMaintenance()

            assertTrue(resumed is ResearchMaintenanceResult.Maintained, "HTTP $status: $resumed")
            assertNull(h.manager.state().blockReason, "HTTP $status: the pause clears on the next accepted heartbeat")
        }
    }

    @Test
    fun `a kill-switch bootstrap refusal during refresh pauses instead of revoking`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Revoked("paused by the study team", BootstrapRejection.KILL_SWITCH_ENGAGED),
            )
        val h = harness(transport)
        h.activateRunning()

        val paused = h.manager.performMaintenance()

        assertTrue(paused is ResearchMaintenanceResult.Paused, paused.toString())
        assertEquals(StudyBlockReason.KILL_SWITCH_ENGAGED, h.manager.state().blockReason)
        h.assertRuntimeAlive("while the kill switch refuses bootstrap")
        assertEquals(SessionState.RUNNING, h.store.load(storeKey(h.manager))?.state, "never persisted as REVOKED")

        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"))
        val resumed = h.manager.performMaintenance()

        assertTrue(resumed is ResearchMaintenanceResult.Maintained, resumed.toString())
        assertNull(h.manager.state().blockReason)
    }

    @Test
    fun `a kill-switch refusal on activation is a typed block the reconciler retries`() {
        val transport = ScriptedTransport(BootstrapTransportResult.Revoked("paused", BootstrapRejection.KILL_SWITCH_ENGAGED))
        val h = harness(transport)

        val result = h.manager.activate("enrollment-1")

        assertTrue(result is ResearchActivationResult.Blocked)
        assertEquals(StudyBlockReason.KILL_SWITCH_ENGAGED, (result as ResearchActivationResult.Blocked).reason)
        assertEquals(StudyBlockReason.KILL_SWITCH_ENGAGED, h.manager.state().blockReason)
        assertTrue(ResearchReconciliationResult.StudyOwned(result).shouldRetry, "a pause lifts on its own: retry later")
        assertNull(h.store.load(storeKey(h.manager)), "nothing is persisted for a paused activation")
    }

    @Test
    fun `a revocation is persisted only when discovery confirms the enrollment is over`() {
        // `confirm` is what participants/me answers when the revocation is
        // re-checked; `null` means no discovery is wired (bootstrap authority).
        data class Case(val code: String, val confirm: EnrollmentDiscovery?, val persisted: SessionState)
        val cases =
            listOf(
                Case("REVOKED", EnrollmentDiscovery.Terminal("REVOKED"), SessionState.REVOKED),
                Case("ENROLLMENT_NOT_ACTIVE", EnrollmentDiscovery.None, SessionState.REVOKED),
                Case("REVOKED", null, SessionState.REVOKED),
                // The server contradicts itself (or the answer was an operator
                // action): block in memory, suspend, re-check next time.
                Case("REVOKED", EnrollmentDiscovery.Active("enrollment-1"), SessionState.SUSPENDED),
                Case("REVOKED", EnrollmentDiscovery.Unavailable("down"), SessionState.SUSPENDED),
                Case("STUDY_STOPPED", EnrollmentDiscovery.Terminal("STOPPED"), SessionState.SUSPENDED),
                Case("STUDY_STOPPED", null, SessionState.SUSPENDED),
            )
        cases.forEachIndexed { index, case ->
            var refused = false
            // Discovery says Active while activating; it switches to the case's
            // answer once the server refuses the heartbeat.
            val membership = AtomicReference<EnrollmentDiscovery>(EnrollmentDiscovery.Active("enrollment-1"))
            val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
            val h =
                harness(
                    transport,
                    projectKey = "project-revoke-$index",
                    discovery = case.confirm?.let { { membership.get() } },
                    responder =
                        sessionsResponder { request ->
                            if (refused && request.url.encodedPath.endsWith("/heartbeat")) {
                                jsonResponse(request, 403, terminalBody(case.code))
                            } else {
                                null
                            }
                        },
                    registration = AcpHostRegistration(registry, entryName = "entry-revoke-$index"),
                )
            h.activateRunning()
            case.confirm?.let { membership.set(it) }
            refused = true

            val tick = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

            assertTrue(tick is ResearchMaintenanceResult.Ended, "$case: $tick")
            assertEquals(StudyBlockReason.REVOKED, (tick as ResearchMaintenanceResult.Ended).reason, "$case")
            assertEquals(StudyBlockReason.REVOKED, h.manager.state().blockReason, "$case: blocked in memory")
            assertFalse(h.manager.isActive, "$case: a revocation-class answer stops the runtime")
            assertTrue(h.delivery.closed, "$case")
            assertEquals(case.persisted, h.store.load(storeKey(h.manager))?.state, "$case: persisted state")
        }
    }

    @Test
    fun `a bootstrap refusal other than REVOKED or ENROLLMENT_NOT_ACTIVE never persists REVOKED`() {
        // No discovery wired (bootstrap is the authority): a closed study still
        // maps to the typed REVOKED block, but only the two revocation codes may
        // persist a REVOKED session document.
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Revoked("the study is closed", BootstrapRejection.STUDY_CLOSED),
            )
        val h = harness(transport)
        h.activateRunning()

        val tick = assertDoesNotThrow<ResearchMaintenanceResult> { h.manager.performMaintenance() }

        assertTrue(tick is ResearchMaintenanceResult.Ended, tick.toString())
        assertEquals(StudyBlockReason.REVOKED, (tick as ResearchMaintenanceResult.Ended).reason)
        assertEquals(StudyBlockReason.REVOKED, h.manager.state().blockReason, "blocked in memory")
        assertFalse(h.manager.isActive)
        assertTrue(h.delivery.closed)
        assertEquals(SessionState.SUSPENDED, h.manager.currentSession?.state, "suspended, never REVOKED")
        assertEquals(SessionState.SUSPENDED, h.store.load(storeKey(h.manager))?.state, "the next activation re-checks the server")
    }

    @Test
    fun `a stale REVOKED document is cleared when discovery reports the enrollment active`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
        val store = InMemoryResearchSessionStore()
        val contextId = ResearchSessionManager.opaqueContextId(PROJECT_KEY)
        store.save(
            ResearchSession(
                sessionId = "stale-session",
                enrollmentId = "enrollment-1",
                contextId = contextId,
                state = SessionState.REVOKED,
                closedAtEpochMs = VALID_NOW.toEpochMilli() - 1_000L,
                closeReason = SessionTerminalReason.REVOKED,
            ),
        )

        // Without discovery the stored revocation keeps blocking (bootstrap authority only).
        val blocked = harness(transport, store = store, projectKey = PROJECT_KEY).manager.activate("enrollment-1")
        assertTrue(blocked is ResearchActivationResult.Blocked, blocked.toString())
        assertEquals(StudyBlockReason.REVOKED, (blocked as ResearchActivationResult.Blocked).reason)

        // With the server saying Active, the document is stale: cleared, fresh session.
        val h = harness(transport, store = store, discovery = { EnrollmentDiscovery.Active("enrollment-1") })
        val activation = h.manager.activate("enrollment-1")

        assertTrue(activation is ResearchActivationResult.Activated, activation.toString())
        assertEquals("session-1", (activation as ResearchActivationResult.Activated).sessionId)
        assertEquals("session-1", store.load(storeKey(h.manager))?.sessionId, "the stale document was replaced")
        h.assertRuntimeAlive("after a stale revocation was cleared")
    }

    // ------------------------------------------------------------------
    // D-02: stop() ships the tail; discards are surfaced
    // ------------------------------------------------------------------

    @Test
    fun `stop drains the spool once before closing the uploader`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
        val h = harness(transport)
        h.activateRunning()
        assertTrue(h.spool.pending().isNotEmpty(), "there is a tail to ship")

        val stop = h.manager.stop() as ResearchStopResult.Stopped

        assertEquals(listOf("start", "drain", "close"), h.delivery.lifecycle, "exactly one drain, before close")
        assertEquals(SessionState.SUSPENDED, stop.finalSessionState)
        assertFalse(h.manager.isActive)

        // Idempotent: a second stop never drains or closes again.
        h.manager.stop()
        assertEquals(listOf("start", "drain", "close"), h.delivery.lifecycle)
    }

    @Test
    fun `an erase stops without draining while a sign-out and a plain project close drain once`() {
        // A privacy erase must never upload the records it is about to delete.
        // A sign-out ships the tail under its own capability before it
        // quarantines the rest, like a plain project close / IDE shutdown.
        val erase =
            harness(
                ScriptedTransport(manifest("capability-e", "2026-01-01T01:00:00Z", "session-e")),
                projectKey = "project-erase",
                registration = AcpHostRegistration(registry, entryName = "entry-erase"),
            )
        val eraseService = serviceOver(erase)
        eraseService.manager()
        erase.activateRunning()
        assertTrue(erase.spool.pending().isNotEmpty(), "there is a tail that must NOT be uploaded")

        assertTrue(eraseService.onErase())

        assertEquals(listOf("start", "close"), erase.delivery.lifecycle, "a privacy erase never drains first")
        assertFalse(erase.manager.isActive)

        val logout =
            harness(
                ScriptedTransport(manifest("capability-l", "2026-01-01T01:00:00Z", "session-l")),
                projectKey = "project-logout",
                registration = AcpHostRegistration(registry, entryName = "entry-logout"),
            )
        val logoutService = serviceOver(logout)
        logoutService.manager()
        logout.activateRunning()

        logoutService.onLogout()

        assertEquals(listOf("start", "drain", "close"), logout.delivery.lifecycle, "a sign-out ships the tail once first")

        val close =
            harness(
                ScriptedTransport(manifest("capability-c", "2026-01-01T01:00:00Z", "session-c")),
                projectKey = "project-close",
                registration = AcpHostRegistration(registry, entryName = "entry-close"),
            )
        val closeService = serviceOver(close)
        closeService.manager()
        close.activateRunning()

        closeService.dispose()

        assertEquals(listOf("start", "drain", "close"), close.delivery.lifecycle, "a plain project close ships the tail once")
    }

    @Test
    fun `the participant state surfaces the uploader's discard count`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
        val h = harness(transport, delivery = FakeDelivery(discardedCount = 2))
        h.activateRunning()

        val state = h.manager.state()

        assertEquals(2, state.discardedEventCount)
        assertTrue(state.toCanonicalJson().contains("\"discarded_event_count\":2"), state.toCanonicalJson())
    }

    // ------------------------------------------------------------------
    // D-03: one capability file per (enrollment, context)
    // ------------------------------------------------------------------

    @Test
    fun `two contexts of one enrollment write different capability files`() {
        val a =
            harness(
                ScriptedTransport(manifest("capability-a", "2026-01-01T01:00:00Z", "session-a")),
                projectKey = "project-a",
                ipc = FakeIpcServer("ipc-a"),
                registration = AcpHostRegistration(registry, entryName = contextEntryFor("project-a")),
            )
        val b =
            harness(
                ScriptedTransport(manifest("capability-b", "2026-01-01T01:00:00Z", "session-b")),
                projectKey = "project-b",
                ipc = FakeIpcServer("ipc-b"),
                registration = AcpHostRegistration(registry, entryName = contextEntryFor("project-b")),
            )

        assertTrue(a.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
        assertTrue(b.manager.activate("enrollment-1") is ResearchActivationResult.Activated)

        val fileA = capabilityFileFor(a.manager)
        val fileB = capabilityFileFor(b.manager)
        assertTrue(fileA != fileB, "each window owns its own capability file")
        assertEquals("ipc-a", Files.readString(fileA).trim())
        assertEquals("ipc-b", Files.readString(fileB).trim(), "window B never overwrote window A's token")
        val capabilityFiles =
            Files.list(runtimeRoot).use { stream ->
                stream.map { it.fileName.toString() }.filter { it.startsWith("capability-") && it.endsWith(".txt") }.toList()
            }
        assertEquals(2, capabilityFiles.size, capabilityFiles.toString())

        // Closing one window removes only its own file.
        a.manager.stop()
        assertFalse(Files.exists(fileA))
        assertTrue(Files.exists(fileB), "window B keeps its capability file")
    }

    // ------------------------------------------------------------------
    // A-03: AI Assistant preflight
    // ------------------------------------------------------------------

    @Test
    fun `a failed host preflight blocks activation before any bootstrap request`() {
        listOf(StudyBlockReason.AI_ASSISTANT_MISSING, StudyBlockReason.AI_ASSISTANT_OUTDATED).forEachIndexed { index, reason ->
            val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
            val h =
                harness(
                    transport,
                    projectKey = "project-preflight-$index",
                    hostPreflight = { HostPreflightResult.Blocked(reason, "JetBrains AI Assistant 262.8665.344 or newer is required") },
                    registration = AcpHostRegistration(registry, entryName = "entry-preflight-$index"),
                )

            val result = h.manager.activate("enrollment-1")

            assertTrue(result is ResearchActivationResult.Blocked, "$reason: $result")
            assertEquals(reason, (result as ResearchActivationResult.Blocked).reason)
            assertTrue(result.detail!!.contains("262.8665.344"), "$reason: the detail names the minimum version")
            assertEquals(0, transport.fetches.get(), "$reason: no bootstrap request is made")
            assertEquals(0, h.http.requests.size, "$reason: no session request is made")
            val state = h.manager.state()
            assertEquals(reason, state.blockReason)
            assertEquals(StudyComponentState.BLOCKED, state.compatibilityState, "$reason: an environment block")
            assertFalse(h.manager.isActive)
            assertFalse(AcpHostRegistration(registry, entryName = "entry-preflight-$index").hasEntry(), "$reason: no ACP entry")
            assertFalse(ResearchReconciliationResult.StudyOwned(result).shouldRetry, "$reason: needs the participant, no retry storm")
        }
    }

    @Test
    fun `a passing host preflight activates normally`() {
        val transport = ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))
        val h = harness(transport, hostPreflight = { HostPreflightResult.Ok("262.10315.125") })

        assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
        assertEquals(1, transport.fetches.get())
        h.assertRuntimeAlive("after a passing preflight")
    }

    // ------------------------------------------------------------------
    // Agent-only use: a participant prompt starts the session. These run the
    // production IPC server (ipc = null), whose append hook is the path under test.
    // ------------------------------------------------------------------

    /** The live IPC endpoint and capability, read back the way the proxy reads them. */
    private fun Harness.liveIpc(): Pair<String, String> =
        argAfter(registryArgs(AcpHostRegistration.DEFAULT_ENTRY_NAME), AcpHostRegistration.SPOOL_ENDPOINT_FLAG)!! to
            Files.readString(capabilityFileFor(manager)).trim()

    private fun Harness.activityReports(): List<Request> = http.requests.filter { it.url.encodedPath.endsWith("/activity") }

    private fun deliver(
        ipc: Pair<String, String>,
        event: CanonicalEvent,
    ) {
        val response = postToIpc(ipc.first, ipc.second, listOf(event))
        assertEquals(listOf(event.eventId), (parseCanonicalJson(response.body()) as Map<*, *>)["accepted"], response.body())
    }

    /** Proxy events shaped like the generic ACP normalizer's output. */
    private fun proxyEvents(ids: String): CanonicalEventBuilder =
        builder(emitterId = "acp-proxy", source = EventSource.ACP, eventIds = IdSequence(ids))

    /** The host's `session/prompt` request: the participant sent a prompt. */
    private fun CanonicalEventBuilder.prompt(): CanonicalEvent =
        build(
            eventType = CanonicalEventTypes.AGENT_MESSAGE_STARTED,
            payload = mapOf("acp_method" to "session/prompt", "session_id" to "chat-1"),
        )

    /** One streamed chunk of the agent's reply. */
    private fun CanonicalEventBuilder.agentChunk(): CanonicalEvent =
        build(
            eventType = CanonicalEventTypes.AGENT_MESSAGE_STARTED,
            payload = mapOf("message_kind" to "assistant", "session_id" to "chat-1"),
            lifecycleState = "started",
        )

    private fun singleSessionTransport(): ScriptedTransport =
        ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"))

    @Test
    fun `a participant prompt starts the session and is reported once, like a qualifying IDE event`() {
        val h = harness(singleSessionTransport(), ipc = null)
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state)

            deliver(h.liveIpc(), proxyEvents("prompt").prompt())

            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
            assertEquals(SessionState.RUNNING, h.store.load(storeKey(h.manager))?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(1, h.activityReports().size, "one prompt, one activity report")
            assertEquals("session-1", bodyOf(h.activityReports().single())["research_session_id"])
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `agent start-up traffic, replies and tool events never start the session`() {
        val h = harness(singleSessionTransport(), ipc = null)
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val ipc = h.liveIpc()
            val proxy = proxyEvents("agent")
            val traffic =
                listOf(
                    proxy.build(eventType = CanonicalEventTypes.INTERACTION_STARTED, payload = mapOf("acp_method" to "initialize")),
                    // The initialize answer (capability negotiation) has no canonical concept.
                    proxy.build(
                        eventType = CanonicalEventTypes.UNKNOWN_SOURCE_EVENT,
                        payload = mapOf("param_names" to listOf("agentCapabilities", "authMethods", "protocolVersion")),
                    ),
                    proxy.build(
                        eventType = CanonicalEventTypes.INTERACTION_STARTED,
                        payload = mapOf("acp_method" to "session/new", "session_id" to "chat-1"),
                    ),
                    proxy.agentChunk(),
                    proxy.build(
                        eventType = CanonicalEventTypes.AGENT_MESSAGE_STARTED,
                        payload = mapOf("message_kind" to "thought"),
                        lifecycleState = "started",
                    ),
                    // The prompt's content copy counts with the chunks, never as a second prompt.
                    proxy.build(
                        eventType = CanonicalEventTypes.AGENT_MESSAGE_STARTED,
                        payload = mapOf("acp_method" to "session/prompt", "message_kind" to "user"),
                        lifecycleState = "started",
                    ),
                    proxy.build(eventType = CanonicalEventTypes.TOOL_CREATED, lifecycleState = "pending"),
                    proxy.build(eventType = CanonicalEventTypes.AGENT_MESSAGE_COMPLETED, lifecycleState = "completed"),
                )
            for (event in traffic) {
                // Past the agent-activity throttle each time: only the event's kind may keep the session unstarted.
                h.epochMs.addAndGet(1_001L)
                deliver(ipc, event)
                assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state, event.eventType)
            }
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(0, h.activityReports().size, "agent traffic alone is never reported as activity")

            // Control: the same live hook does start the session on a prompt.
            deliver(ipc, proxy.prompt())
            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a prompt right after an agent chunk is not swallowed by the throttle`() {
        val h = harness(singleSessionTransport(), ipc = null)
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val ipc = h.liveIpc()
            val proxy = proxyEvents("turn")

            // Same clock reading: the chunk arms the one-second agent-activity throttle.
            deliver(ipc, proxy.agentChunk())
            assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state)
            deliver(ipc, proxy.prompt())

            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(1, h.activityReports().size)
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a prompt on a running session records activity without starting it again`() {
        val h = harness(singleSessionTransport(), ipc = null)
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val ipc = h.liveIpc()
            val proxy = proxyEvents("turns")
            val startedAt = h.epochMs.get()
            deliver(ipc, proxy.prompt())
            val started = h.manager.currentSession!!
            assertEquals(SessionState.RUNNING, started.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            val createsBefore = h.creates()

            h.epochMs.addAndGet(30_000L)
            deliver(ipc, proxy.prompt())

            val refreshed = h.manager.currentSession!!
            assertEquals(SessionState.RUNNING, refreshed.state)
            assertEquals(started.sessionId, refreshed.sessionId)
            assertEquals(startedAt, refreshed.openedAtEpochMs, "the session is not started a second time")
            assertEquals(startedAt + 30_000L, refreshed.lastActivityEpochMs)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(2, h.activityReports().size, "each prompt is reported as activity")
            assertEquals(createsBefore, h.creates(), "no new server session")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a prompt is dispatched like an IDE event and never resumes a suspended session`() {
        // A qualifying IDE event leaves a suspended session suspended; a prompt
        // processed after the session was suspended must do the same. The server
        // suspends it with a revocation discovery does not confirm (D-04).
        val queued = ConcurrentLinkedQueue<Runnable>()
        var refused = false
        val h =
            harness(
                singleSessionTransport(),
                responder = refusingHeartbeat("REVOKED") { refused },
                discovery = { EnrollmentDiscovery.Active("enrollment-1") },
                ipc = null,
                eventExecutor = Executor { queued.add(it) },
            )
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val ipc = h.liveIpc()
            val proxy = proxyEvents("queued")

            deliver(ipc, proxy.prompt())
            assertEquals(1, queued.size, "the prompt is handed to the event executor, not applied on the IPC thread")
            assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state)
            queued.runAll()
            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(1, h.activityReports().size)

            deliver(ipc, proxy.prompt())
            h.source.push(activity())
            assertEquals(2, queued.size)
            refused = true
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)
            assertEquals(SessionState.SUSPENDED, h.manager.currentSession?.state)
            queued.runAll()

            assertEquals(SessionState.SUSPENDED, h.manager.currentSession?.state, "neither the prompt nor the IDE event resumes it")
            assertEquals(SessionState.SUSPENDED, h.store.load(storeKey(h.manager))?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Inactive)
            assertEquals(1, h.activityReports().size, "no activity is reported for the suspended session")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a prompt or IDE event queued behind a project close never changes the session stop saved`() {
        val queued = ConcurrentLinkedQueue<Runnable>()
        val h = harness(singleSessionTransport(), ipc = null, eventExecutor = Executor { queued.add(it) })
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            deliver(h.liveIpc(), proxyEvents("closing").prompt())
            h.source.push(activity())
            assertEquals(2, queued.size, "both wait behind earlier IDE events")
            val spooled = h.spool.pending().size

            h.manager.stop(drain = false)
            assertEquals(SessionState.NOT_STARTED, h.store.load(storeKey(h.manager))?.state)
            queued.runAll()

            assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state, "a stopped manager is not started by a late prompt")
            assertEquals(SessionState.NOT_STARTED, h.store.load(storeKey(h.manager))?.state, "stop()'s document is not overwritten")
            assertEquals(spooled + 1, h.spool.pending().size, "the IDE event still reaches the spool for the next activation")
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Inactive)
            assertTrue(h.activityReports().isEmpty())
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a prompt on an explicitly closed session does nothing`() {
        val queued = ConcurrentLinkedQueue<Runnable>()
        val h = harness(singleSessionTransport(), ipc = null, eventExecutor = Executor { queued.add(it) })
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val ipc = h.liveIpc()
            val proxy = proxyEvents("closed")
            deliver(ipc, proxy.prompt())
            queued.runAll()
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            deliver(ipc, proxy.prompt())

            h.manager.close()
            val closed = h.manager.currentSession!!
            queued.runAll()

            assertEquals(SessionState.ENDED, closed.state)
            assertEquals(closed, h.manager.currentSession, "the closed session is neither reopened nor refreshed")
            assertEquals(closed, h.store.load(storeKey(h.manager)))
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Inactive)
            assertEquals(1, h.activityReports().size, "only the prompt before the close was reported")
            assertEquals(1, h.creates(), "no replacement session is opened")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    // A prompt around a session rotation starts the session that replaces the
    // expired one, so an agent-only participant does not stay NOT_STARTED for a turn.

    private fun Harness.reportedSessions(): List<Any?> = activityReports().map { bodyOf(it)["research_session_id"] }

    /** Activate, start session-1 with a prompt and report it; returns the live IPC. */
    private fun Harness.startWithPrompt(proxy: CanonicalEventBuilder): Pair<String, String> {
        assertTrue(manager.activate("enrollment-1") is ResearchActivationResult.Activated)
        val ipc = liveIpc()
        deliver(ipc, proxy.prompt())
        assertEquals(SessionState.RUNNING, manager.currentSession?.state)
        assertTrue(manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
        assertEquals(listOf<Any?>("session-1"), reportedSessions())
        return ipc
    }

    @Test
    fun `a prompt after the idle timeout but before the tick starts the session that replaces the expired one`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val h = harness(transport, ipc = null)
        try {
            val proxy = proxyEvents("wake")
            val ipc = h.startWithPrompt(proxy)

            // Wake from sleep: past the 600 s idle timeout, and no tick has run yet.
            h.epochMs.addAndGet(600_001L)
            deliver(ipc, proxy.prompt())

            val expired = h.manager.currentSession!!
            assertEquals("session-1", expired.sessionId)
            assertEquals(SessionState.ENDED, expired.state, "the prompt does not refresh the expired session")
            assertEquals(SessionTerminalReason.IDLE_TIMEOUT, expired.closeReason)

            val tick = h.manager.performMaintenance()
            assertTrue(tick is ResearchMaintenanceResult.Rotated, tick.toString())
            assertEquals("session-2", h.manager.currentSession?.sessionId)
            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state, "the prompt started the replacement")
            assertEquals(SessionState.RUNNING, h.store.load(storeKey(h.manager))?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(listOf<Any?>("session-1", "session-2"), h.reportedSessions(), "one report for the new session")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `an agent reply processed before its queued prompt does not keep an idle session alive`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val queued = ConcurrentLinkedQueue<Runnable>()
        val h = harness(transport, ipc = null, eventExecutor = Executor { queued.add(it) })
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val ipc = h.liveIpc()
            val proxy = proxyEvents("race")
            deliver(ipc, proxy.prompt())
            queued.runAll()
            val running = h.manager.currentSession!!
            assertEquals(SessionState.RUNNING, running.state)

            h.epochMs.addAndGet(600_001L)
            deliver(ipc, proxy.prompt())
            // The reply's chunks are handled on the IPC thread, ahead of the queued prompt.
            deliver(ipc, proxy.agentChunk())
            assertEquals(running, h.manager.currentSession, "the reply does not refresh a session idle past the timeout")
            queued.runAll()

            assertEquals(SessionState.ENDED, h.manager.currentSession?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Rotated)
            assertEquals("session-2", h.manager.currentSession?.sessionId)
            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a prompt during a pending rotation starts the replacement session, once`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                BootstrapTransportResult.Failure("backend down", retryable = true),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
                manifest("capability-3", "2026-01-01T03:00:00Z", "session-3"),
            )
        val h = harness(transport, ipc = null)
        try {
            val proxy = proxyEvents("pending")
            val ipc = h.startWithPrompt(proxy)
            h.epochMs.addAndGet(600_001L)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Retryable)
            val ended = h.manager.currentSession!!
            assertEquals(SessionState.ENDED, ended.state)

            deliver(ipc, proxy.prompt())

            assertEquals(ended, h.manager.currentSession, "the ended session is neither reopened nor refreshed")
            assertEquals(ended, h.store.load(storeKey(h.manager)))
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Rotated)
            assertEquals("session-2", h.manager.currentSession?.sessionId)
            assertEquals(SessionState.RUNNING, h.manager.currentSession?.state, "the prompt started the replacement")
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(listOf<Any?>("session-1", "session-2"), h.reportedSessions())

            // Applied once: the next idle rotation, with no prompt, leaves its session unstarted.
            h.epochMs.addAndGet(600_001L)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Rotated)
            assertEquals("session-3", h.manager.currentSession?.sessionId)
            assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state)
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
            assertEquals(listOf<Any?>("session-1", "session-2"), h.reportedSessions())
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a start request does not survive a revocation`() {
        var serverEnded = false
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                BootstrapTransportResult.Revoked("the study is closed", BootstrapRejection.STUDY_CLOSED),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
                manifest("capability-3", "2026-01-01T03:00:00Z", "session-3"),
            )
        val h =
            harness(
                transport,
                ipc = null,
                responder =
                    sessionsResponder { request ->
                        if (serverEnded && request.url.encodedPath.endsWith("/heartbeat")) {
                            jsonResponse(request, 200, heartbeatBody(state = "ended"))
                        } else {
                            null
                        }
                    },
            )
        try {
            val proxy = proxyEvents("revoked")
            val ipc = h.startWithPrompt(proxy)
            h.epochMs.addAndGet(600_001L)
            deliver(ipc, proxy.prompt())
            assertEquals(SessionState.ENDED, h.manager.currentSession?.state)

            val refused = h.manager.performMaintenance()
            assertTrue(refused is ResearchMaintenanceResult.Ended, refused.toString())
            assertFalse(h.manager.isActive)
            assertEquals("session-1", h.manager.currentSession?.sessionId)
            assertEquals(SessionState.ENDED, h.manager.currentSession?.state)

            // A later activation, whose session the server then ends: the replacement
            // must not be started by the prompt the revoked runtime saw.
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            assertEquals("session-2", h.manager.currentSession?.sessionId)
            serverEnded = true
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Rotated)
            assertEquals("session-3", h.manager.currentSession?.sessionId)
            assertEquals(SessionState.NOT_STARTED, h.manager.currentSession?.state)
            assertEquals(listOf<Any?>("session-1"), h.reportedSessions())
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a start request is never applied once the manager stopped`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
            )
        val h = harness(transport, ipc = null)
        try {
            val proxy = proxyEvents("stopping")
            val ipc = h.startWithPrompt(proxy)
            h.epochMs.addAndGet(600_001L)
            deliver(ipc, proxy.prompt())
            val ended = h.manager.currentSession!!
            assertEquals(SessionState.ENDED, ended.state)
            val createsBefore = h.creates()
            // The project closes while the rotation's bootstrap is in flight.
            transport.onFetch = { fetch -> if (fetch == 2) h.manager.stop(drain = false) }

            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Inactive)

            assertEquals(ended, h.manager.currentSession, "the replacement is never adopted, let alone started")
            assertEquals(ended, h.store.load(storeKey(h.manager)))
            assertEquals(createsBefore, h.creates())
            assertEquals(listOf<Any?>("session-1"), h.reportedSessions())
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `an IDE event around a rotation starts the replacement session like a prompt`() {
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T01:00:00Z", "session-1"),
                manifest("capability-2", "2026-01-01T02:00:00Z", "session-2"),
                BootstrapTransportResult.Failure("backend down", retryable = true),
                manifest("capability-3", "2026-01-01T03:00:00Z", "session-3"),
            )
        val h = harness(transport)
        h.activateRunning()
        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)

        // Idle past the timeout, before the tick: the event ends session-1 instead of refreshing it.
        h.epochMs.addAndGet(600_001L)
        h.source.push(activity())
        assertEquals(SessionState.ENDED, h.manager.currentSession?.state)
        assertEquals("session-1", h.spool.pending().last().event.researchSessionId, "the event stays with the ended session")
        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Rotated)
        assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
        assertEquals("session-2", h.manager.currentSession?.sessionId)
        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)

        // During a pending rotation.
        h.epochMs.addAndGet(600_001L)
        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Retryable)
        h.source.push(activity())
        assertEquals(SessionState.ENDED, h.manager.currentSession?.state)
        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Rotated)
        assertEquals("session-3", h.manager.currentSession?.sessionId)
        assertEquals(SessionState.RUNNING, h.manager.currentSession?.state)
        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)
        assertEquals(listOf<Any?>("session-1", "session-2", "session-3"), h.reportedSessions())
    }

    // ------------------------------------------------------------------
    // Crash-safe telemetry fallback: the proxy's spill inbox
    // ------------------------------------------------------------------

    /** The registered proxy entry's env, read back from the real registry document. */
    private fun registryEnv(entryName: String): Map<*, *> {
        val document = parseCanonicalJson(Files.readString(registry)) as Map<*, *>
        val servers = document["agent_servers"] as Map<*, *>
        return (servers[entryName] as Map<*, *>)["env"] as Map<*, *>
    }

    private fun hasRegistryEntry(entryName: String): Boolean {
        if (!Files.exists(registry)) return false
        val document = parseCanonicalJson(Files.readString(registry)) as Map<*, *>
        return (document["agent_servers"] as? Map<*, *>)?.containsKey(entryName) == true
    }

    /** One spill record as the proxy writes it (`spill` module, version 1). */
    private fun spillLine(
        events: List<CanonicalEvent>,
        runId: String?,
        policyDigest: String?,
    ): String =
        canonicalJson(
            linkedMapOf(
                "spill_version" to "1",
                "schema_version" to "1",
                "emitter_id" to "acp-proxy:0a1b2c3d",
                "agent_run_id" to runId,
                "policy_digest" to policyDigest,
                "proxy_digest" to "ab".repeat(32),
                "events" to events.map { it.toCanonicalMap() },
            ),
        ) + "\n"

    private fun Harness.registeredArg(flag: String): String? = argAfter(registryArgs(AcpHostRegistration.DEFAULT_ENTRY_NAME), flag)

    /** The frozen policy digest the study's manifest yields, read from a throwaway activation's registration. */
    private fun frozenPolicyDigest(): String {
        val probeEntry = "entry-policy-probe"
        val probe =
            harness(
                singleSessionTransport(),
                projectKey = "project-policy-probe",
                registration = AcpHostRegistration(registry, entryName = probeEntry),
            )
        assertTrue(probe.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
        val digest = argAfter(registryArgs(probeEntry), AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
        probe.manager.stop(drain = false)
        return digest
    }

    /** The inbox the import record of [spool] names, or `null`. */
    private fun importable(spool: DurableSpool): Path? = SpillDrainer.importableInboxOf(spool.directory)

    @Test
    fun `the spill inbox is created inside the context spool directory, recorded, and handed to the proxy at registration`() {
        val h = harness(singleSessionTransport())
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val inbox = importable(h.spool)!!
            val args = registryArgs(AcpHostRegistration.DEFAULT_ENTRY_NAME)

            assertEquals(h.spool.directory, inbox.parent, "inside the context spool directory")
            assertTrue(inbox.fileName.toString().startsWith(SpillDrainer.INBOX_DIRECTORY))
            assertTrue(Files.isDirectory(inbox), "created by the activation")
            assertEquals(inbox.toAbsolutePath().normalize().toString(), argAfter(args, AcpHostRegistration.SPILL_DIR_FLAG))
            assertTrue(
                args.indexOf(AcpHostRegistration.SPILL_DIR_FLAG) < args.indexOf(AcpHostRegistration.AGENT_CMD_FLAG),
                "a proxy flag, before the agent argv",
            )
            assertEquals(
                inbox.toAbsolutePath().normalize().toString(),
                registryEnv(AcpHostRegistration.DEFAULT_ENTRY_NAME)[AcpHostRegistration.SPILL_DIR_ENV_VAR],
            )
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `after a crash the next activation imports the spill into the previous session before the uploader starts`() {
        val store = InMemoryResearchSessionStore()
        val spool = DurableSpool(root.resolve("spool-crash"))
        val crashed = harness(singleSessionTransport(), store = store, spool = spool, projectKey = "project-crash")
        crashed.activateRunning()
        val runId = crashed.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
        val digest = crashed.registeredArg(AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
        val inbox = Path.of(crashed.registeredArg(AcpHostRegistration.SPILL_DIR_FLAG)!!)
        // The IDE died mid-chat (no stop): its proxy spilled the rest of the chat.
        val spilled = listOf(acpEvent(runId, "spilled-a"), acpEvent(runId, "spilled-b"))
        Files.writeString(inbox.resolve("0123456789abcdef.jsonl"), spillLine(spilled, runId, digest))

        // The restarted IDE gets another session from the server.
        val seenByUploader = CopyOnWriteArrayList<String?>()
        val restarted =
            harness(
                ScriptedTransport(manifest("capability-2", "2026-01-01T01:00:00Z", "session-2")),
                store = store,
                spool = spool,
                projectKey = "project-crash",
                delivery = FakeDelivery(onStart = { spool.pending().forEach { seenByUploader += it.eventId } }),
            )
        try {
            val activation = restarted.manager.activate("enrollment-1")
            assertTrue(activation is ResearchActivationResult.Activated, activation.toString())
            assertEquals("session-2", (activation as ResearchActivationResult.Activated).sessionId)

            val imported = spool.pending().filter { record -> spilled.any { it.eventId == record.eventId } }
            assertEquals(spilled.map { it.eventId }, imported.map { it.eventId })
            imported.forEach { record ->
                assertEquals("session-1", record.event.researchSessionId, "the session it belonged to, never the new one")
                assertEquals(runId, record.event.agentRunId)
            }
            assertTrue(seenByUploader.containsAll(spilled.map { it.eventId }), "imported before the uploader started")
            assertFalse(Files.exists(inbox), "the imported inbox is garbage once a fresh one is recorded")
            assertNotEquals(inbox, importable(spool))
            assertNotEquals(runId, restarted.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG))
        } finally {
            restarted.manager.stop(drain = false)
        }
    }

    @Test
    fun `a maintenance tick imports what this run spilled during an endpoint outage into the live session`() {
        val h = harness(singleSessionTransport())
        try {
            h.activateRunning()
            val runId = h.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val digest = h.registeredArg(AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
            val inbox = Path.of(h.registeredArg(AcpHostRegistration.SPILL_DIR_FLAG)!!)
            val spilled = acpEvent(runId, "outage")
            Files.writeString(inbox.resolve("fedcba9876543210.jsonl"), spillLine(listOf(spilled), runId, digest))

            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)

            val record = h.spool.pending().single { it.eventId == spilled.eventId }
            assertEquals("session-1", record.event.researchSessionId)
            assertEquals(runId, record.event.agentRunId)
            assertFalse(Files.list(inbox).use { it.findAny().isPresent })
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a maintenance tick imports nothing before its server call answered OK`() {
        var failing = false
        val h =
            harness(
                singleSessionTransport(),
                responder =
                    sessionsResponder { request ->
                        if (failing && request.url.encodedPath.endsWith("/heartbeat")) jsonResponse(request, 503, "{}") else null
                    },
            )
        try {
            h.activateRunning()
            val runId = h.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val digest = h.registeredArg(AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
            val inbox = Path.of(h.registeredArg(AcpHostRegistration.SPILL_DIR_FLAG)!!)
            val spilled = acpEvent(runId, "unanswered")
            val file = inbox.resolve("fedcba9876543210.jsonl").also { Files.writeString(it, spillLine(listOf(spilled), runId, digest)) }
            failing = true

            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Retryable)

            assertTrue(h.spool.pending().none { it.eventId == spilled.eventId }, "a tick whose heartbeat failed imports nothing")
            assertTrue(Files.exists(file), "left for a later tick")

            failing = false
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained)

            assertEquals("session-1", h.spool.pending().single { it.eventId == spilled.eventId }.event.researchSessionId)
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a definitive end a maintenance tick finds imports nothing spilled before it`() {
        var refused = false
        val h = harness(singleSessionTransport(), responder = refusingHeartbeat("STUDY_STOPPED") { refused })
        try {
            h.activateRunning()
            val runId = h.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val digest = h.registeredArg(AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
            val inbox = Path.of(h.registeredArg(AcpHostRegistration.SPILL_DIR_FLAG)!!)
            val spilled = acpEvent(runId, "before-the-end")
            Files.writeString(inbox.resolve("fedcba9876543210.jsonl"), spillLine(listOf(spilled), runId, digest))
            refused = true

            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)

            assertTrue(h.spool.pending().none { it.eventId == spilled.eventId }, "the end is seen before anything is imported")
            assertNull(importable(h.spool))
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a kill switch on a maintenance tick keeps the inbox, and what was spilled before and during the pause is imported once it lifts`() {
        // D-04: a retryable pause, not an end of collection.
        var engaged = false
        val h = harness(singleSessionTransport(), responder = refusingHeartbeat("KILL_SWITCH_ENGAGED") { engaged })
        try {
            h.activateRunning()
            val runId = h.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val digest = h.registeredArg(AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
            val inbox = Path.of(h.registeredArg(AcpHostRegistration.SPILL_DIR_FLAG)!!)
            val before = acpEvent(runId, "before-pause")
            val first = inbox.resolve("0123456789abcdef.jsonl").also { Files.writeString(it, spillLine(listOf(before), runId, digest)) }
            engaged = true

            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Paused)

            assertEquals(inbox, importable(h.spool), "still the recorded inbox")
            assertTrue(Files.exists(first), "left in place")
            val during = acpEvent(runId, "during-pause")
            Files.writeString(inbox.resolve("fedcba9876543210.jsonl"), spillLine(listOf(during), runId, digest))
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Paused)
            val spilled = setOf(before.eventId, during.eventId)
            assertTrue(h.spool.pending().none { it.eventId in spilled }, "nothing imported while paused")

            engaged = false
            assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Maintained, "lifted")

            val imported = h.spool.pending().filter { it.eventId in spilled }
            assertEquals(spilled, imported.map { it.eventId }.toSet(), "stored once the switch lifts")
            imported.forEach { assertEquals("session-1", it.event.researchSessionId) }
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a kill switch at activation after a crash keeps the crashed run's inbox, imported once the switch lifts`() {
        // D-04 at activation: the pause blocks, but what the crashed run spilled stays importable.
        val store = InMemoryResearchSessionStore()
        val spoolDirectory = root.resolve("spool-kill-crash")
        val entry = "entry-kill-crash"
        fun context(transport: ScriptedTransport) =
            harness(
                transport,
                store = store,
                projectKey = "project-kill-crash",
                spool = DurableSpool(spoolDirectory),
                registration = AcpHostRegistration(registry, entryName = entry),
            )
        val crashed = context(singleSessionTransport())
        crashed.activateRunning()
        val runId = argAfter(registryArgs(entry), AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
        val digest = argAfter(registryArgs(entry), AcpHostRegistration.TELEMETRY_POLICY_DIGEST_FLAG)!!
        val inbox = importable(crashed.spool)!!
        // The IDE died mid-chat (no stop): its proxy spilled the rest of the chat.
        val spilled = acpEvent(runId, "kill-crash")
        Files.writeString(inbox.resolve("0123456789abcdef.jsonl"), spillLine(listOf(spilled), runId, digest))

        val paused = context(ScriptedTransport(BootstrapTransportResult.Revoked("paused", BootstrapRejection.KILL_SWITCH_ENGAGED)))
        val blocked = paused.manager.activate("enrollment-1")

        assertEquals(StudyBlockReason.KILL_SWITCH_ENGAGED, (blocked as ResearchActivationResult.Blocked).reason)
        assertEquals(inbox, SpillDrainer.importableInboxOf(spoolDirectory), "still the recorded inbox")
        assertTrue(paused.spool.pending().none { it.eventId == spilled.eventId }, "not imported while paused")

        val lifted = context(singleSessionTransport())
        try {
            assertTrue(lifted.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            assertEquals("session-1", lifted.spool.pending().single { it.eventId == spilled.eventId }.event.researchSessionId)
        } finally {
            lifted.manager.stop(drain = false)
        }
    }

    @Test
    fun `a revoked previous session's spill is discarded, never uploaded under the new session`() {
        val digest = frozenPolicyDigest()
        val store = InMemoryResearchSessionStore()
        val contextId = ResearchSessionManager.opaqueContextId(PROJECT_KEY)
        store.save(
            ResearchSession(
                sessionId = "session-revoked",
                enrollmentId = "enrollment-1",
                contextId = contextId,
                state = SessionState.REVOKED,
                closedAtEpochMs = VALID_NOW.toEpochMilli(),
                closeReason = SessionTerminalReason.REVOKED,
            ),
        )
        val spool = DurableSpool(root.resolve("spool-revoked"))
        val inbox = SpillDrainer.ensureInbox(spool.directory)!!
        val spilled = acpEvent("run-old", "revoked")
        Files.writeString(inbox.resolve("0a0a0a0a0a0a0a0a.jsonl"), spillLine(listOf(spilled), "run-old", digest))
        val h = harness(singleSessionTransport(), store = store, spool = spool, discovery = { EnrollmentDiscovery.Active("enrollment-1") })
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)

            assertTrue(spool.pending().none { it.eventId == spilled.eventId })
            assertFalse(Files.exists(inbox), "discarded, not kept for later")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a terminal enrollment never imports the inbox and never starts an upload`() {
        val digest = frozenPolicyDigest()
        val spool = DurableSpool(root.resolve("spool-terminal"))
        val inbox = SpillDrainer.ensureInbox(spool.directory)!!
        val spilled = acpEvent("run-old", "terminal")
        val file = inbox.resolve("0d0d0d0d0d0d0d0d.jsonl")
        Files.writeString(file, spillLine(listOf(spilled), "run-old", digest))
        val h = harness(singleSessionTransport(), spool = spool, discovery = { EnrollmentDiscovery.Terminal("STOPPED") })

        assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Blocked)

        assertTrue(spool.pending().isEmpty(), "nothing imported")
        assertFalse(h.delivery.started, "no upload")
        // This manager never activated, so no service quarantine has a spool to
        // move: the ended enrollment's spill is revoked and deleted here, by path.
        assertNull(importable(spool), "no longer importable")
        assertFalse(Files.exists(file), "deleted, never imported")
        assertFalse(Files.exists(inbox), "the inbox is gone")
    }

    @Test
    fun `an erase deletes the spill inbox with the spool and a sign-out revokes it before moving the spool aside`() {
        val erase =
            harness(
                singleSessionTransport(),
                projectKey = "project-inbox-erase",
                registration = AcpHostRegistration(registry, entryName = "entry-inbox-erase"),
            )
        val eraseService = serviceOver(erase)
        eraseService.manager()
        erase.activateRunning()
        val erasedInbox = importable(erase.spool)!!
        Files.writeString(erasedInbox.resolve("0e0e0e0e0e0e0e0e.jsonl"), "spilled\n")

        assertTrue(eraseService.onErase())

        assertFalse(Files.exists(erasedInbox))
        assertFalse(
            Files.list(root).use { stream -> stream.anyMatch { it.fileName.toString().startsWith("spool-project-inbox-erase") } },
            "neither the spool nor a quarantined copy of it is left",
        )

        val logout =
            harness(
                singleSessionTransport(),
                projectKey = "project-inbox-logout",
                registration = AcpHostRegistration(registry, entryName = "entry-inbox-logout"),
            )
        val logoutService = serviceOver(logout)
        logoutService.manager()
        logout.activateRunning()
        val loggedOutInbox = importable(logout.spool)!!
        Files.writeString(loggedOutInbox.resolve("0f0f0f0f0f0f0f0f.jsonl"), "spilled\n")

        logoutService.onLogout()

        assertFalse(Files.exists(loggedOutInbox), "never drained by the next account's activation")
        val quarantined =
            Files.list(root).use { stream ->
                stream.filter { it.fileName.toString().startsWith("spool-project-inbox-logout-quarantine-") }.toList()
            }
        assertEquals(1, quarantined.size, "the spool is moved aside as before")
        assertNull(SpillDrainer.importableInboxOf(quarantined.single()), "with nothing importable in it")
        assertFalse(
            Files.list(quarantined.single()).use { stream -> stream.anyMatch { it.fileName.toString().startsWith("inbox") } },
            "and no spill: the inbox was revoked and deleted before the move",
        )
    }

    /** A spill file in [h]'s recorded inbox (recording one when there is none), as a proxy of an earlier IDE run left it. */
    private fun plantSpill(
        h: Harness,
        name: String = "0123012301230123.jsonl",
        digest: String = "d",
    ): Path {
        val inbox = importable(h.spool) ?: SpillDrainer.ensureInbox(h.spool.directory)!!
        return inbox.resolve(name).also { Files.writeString(it, spillLine(listOf(acpEvent("run-old", name.take(8))), "run-old", digest)) }
    }

    /** The research service after an IDE restart: no manager yet, the project-local hint names enrollment-1. */
    private fun serviceAfterRestart(
        h: Harness,
        discovery: EnrollmentDiscovery,
    ): ResearchSessionService =
        ResearchSessionService(
            mock<Project>(),
            discoveryOverride = { discovery },
            managerFactoryOverride = { h.manager },
            enrollmentSettingsOverride = ResearchEnrollmentSettings().also { it.setEnrollmentId("enrollment-1") },
        )

    private fun quarantinedCopies(projectKey: String): List<Path> =
        Files.list(root).use { stream -> stream.filter { it.fileName.toString().startsWith("spool-$projectKey-quarantine-") }.toList() }

    @Test
    fun `a definitive refusal at activation revokes and deletes the inbox of a manager that never activated`() {
        val definitive: List<Triple<String, BootstrapRejection, (() -> EnrollmentDiscovery)?>> =
            listOf(
                Triple("study stopped", BootstrapRejection.STUDY_STOPPED, null),
                // What the server's bootstrap answers for a stopped study or a closed window.
                Triple("study closed", BootstrapRejection.STUDY_CLOSED, null),
                Triple("consent required", BootstrapRejection.CONSENT_REQUIRED, null),
                Triple("revoked, bootstrap authoritative", BootstrapRejection.REVOKED, null),
                Triple("enrollment not active, discovery agrees", BootstrapRejection.ENROLLMENT_NOT_ACTIVE) { EnrollmentDiscovery.None },
            )
        definitive.forEachIndexed { index, (name, rejection, discovery) ->
            val h =
                harness(
                    ScriptedTransport(BootstrapTransportResult.Revoked("refused", rejection)),
                    projectKey = "project-definitive-$index",
                    discovery = discovery,
                )
            val planted = plantSpill(h)

            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Blocked, name)

            assertNull(importable(h.spool), "$name: no longer importable")
            assertFalse(Files.exists(planted.parent), "$name: the inbox is gone")
            assertTrue(h.spool.pending().isEmpty(), "$name: nothing imported")
            assertFalse(h.delivery.started, name)
        }
    }

    @Test
    fun `a temporary refusal keeps the inbox recorded and in place, undrained`() {
        // D-04: an unknown or missing code, an invalid capability, a revocation
        // discovery contradicts, a study window not open yet, a network failure
        // or the kill switch is not an end of collection.
        val temporary: List<Triple<String, BootstrapTransportResult, (() -> EnrollmentDiscovery)?>> =
            listOf(
                Triple("capability invalid", BootstrapTransportResult.Revoked("refused", BootstrapRejection.CAPABILITY_INVALID), null),
                Triple("unknown code", BootstrapTransportResult.Revoked("refused", BootstrapRejection.UNKNOWN), null),
                Triple("no code", BootstrapTransportResult.Failure("refused", retryable = false, rejection = null), null),
                Triple("revoked, discovery says active", BootstrapTransportResult.Revoked("refused", BootstrapRejection.REVOKED)) {
                    EnrollmentDiscovery.Active("enrollment-1")
                },
                Triple("study not open", BootstrapTransportResult.Revoked("refused", BootstrapRejection.STUDY_NOT_OPEN), null),
                Triple("network failure", BootstrapTransportResult.Failure("offline", retryable = true), null),
                // D-04: the kill switch is a retryable pause, never an end of collection.
                Triple("kill switch", BootstrapTransportResult.Revoked("paused", BootstrapRejection.KILL_SWITCH_ENGAGED), null),
            )
        temporary.forEachIndexed { index, (name, refusal, discovery) ->
            val h = harness(ScriptedTransport(refusal), projectKey = "project-temporary-$index", discovery = discovery)
            val planted = plantSpill(h)

            assertFalse(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated, name)

            assertEquals(planted.parent, importable(h.spool), "$name: still the importable inbox")
            assertTrue(Files.exists(planted), "$name: left in place, unclaimed, for the next activation")
            assertTrue(h.spool.pending().isEmpty(), "$name: not imported either")
        }
    }

    @Test
    fun `a revocation discovery does not confirm on a maintenance tick keeps what proxies spill meanwhile`() {
        var refused = false
        lateinit var h: Harness
        var planted: Path? = null
        h =
            harness(
                singleSessionTransport(),
                projectKey = "project-unconfirmed-revocation",
                registration = AcpHostRegistration(registry, entryName = "entry-unconfirmed-revocation"),
                discovery = { EnrollmentDiscovery.Active("enrollment-1") },
                responder =
                    sessionsResponder { request ->
                        if (refused && request.url.encodedPath.endsWith("/heartbeat")) {
                            // A proxy spills while the tick waits for the server.
                            planted = plantSpill(h)
                            jsonResponse(request, 403, terminalBody("REVOKED"))
                        } else {
                            null
                        }
                    },
            )
        h.activateRunning()
        val registered = importable(h.spool)
        refused = true

        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)

        assertNotNull(planted)
        assertEquals(registered, planted!!.parent, "spilled into the registered inbox")
        assertTrue(Files.exists(planted!!), "temporary (D-04): the inbox is kept for the next activation")
        assertEquals(registered, importable(h.spool), "and stays recorded")
        assertEquals(SessionState.SUSPENDED, h.manager.currentSession?.state, "not persisted as revoked either")
    }

    @Test
    fun `ending collection reaches the inbox of a manager that never activated`() {
        val h = harness(singleSessionTransport(), projectKey = "project-idle-end")
        val planted = plantSpill(h)
        // What the service knows after a restart: this project's enrollment.
        h.manager.adoptSpoolEnrollment("enrollment-1")

        assertTrue(h.manager.endCollection())

        assertNull(importable(h.spool), "revoked by path")
        assertFalse(Files.exists(planted.parent), "the inbox is gone")
    }

    @Test
    fun `ending collection deletes the capability file a previous run left for a manager that never activated`() {
        val projectKey = "project-leftover-sign-out"
        val entry = contextEntryFor(projectKey)
        val spool = DurableSpool(root.resolve("spool-$projectKey"))
        val previousRun =
            harness(singleSessionTransport(), projectKey = projectKey, spool = spool, registration = AcpHostRegistration(registry, entryName = entry))
        previousRun.activateRunning()
        // That IDE was closed without a teardown: the entry and the capability file stay,
        // and the assistant can start a chat from the entry as soon as the IDE is back.
        val capability = capabilityFileFor(previousRun.manager)
        assertTrue(Files.exists(capability))
        assertTrue(hasRegistryEntry(entry))

        // The IDE starts with an expired sign-in and signs out before any activation.
        val signedOut =
            harness(singleSessionTransport(), projectKey = projectKey, spool = spool, registration = AcpHostRegistration(registry, entryName = entry))
        signedOut.manager.adoptSpoolEnrollment("enrollment-1")
        signedOut.manager.endCollection()
        signedOut.manager.stop(drain = false)

        assertFalse(Files.exists(capability), "deleted by path, so the stale-session guard ends the chat the leftover entry started")
        assertFalse(hasRegistryEntry(entry), "and the leftover entry is gone")
    }

    @Test
    fun `an ended or missing enrollment found after a restart revokes the inbox before the spool moves aside`() {
        // Ended: nothing the proxies spilled is imported, the rest of the spool is quarantined.
        val ended = harness(singleSessionTransport(), projectKey = "project-restart-ended")
        val endedSpill = plantSpill(ended)

        assertTrue(serviceAfterRestart(ended, EnrollmentDiscovery.Terminal("STOPPED")).reconcileFromServer() is ResearchReconciliationResult.Terminal)

        assertFalse(Files.exists(endedSpill.parent), "never imported by a later activation of this context")
        val endedCopies = quarantinedCopies("project-restart-ended")
        assertEquals(1, endedCopies.size, "the spool itself is quarantined as before")
        assertNull(SpillDrainer.importableInboxOf(endedCopies.single()), "and holds no importable spill")

        // No membership (another account signed in): collection ends for the hinted context too.
        val missing = harness(singleSessionTransport(), projectKey = "project-restart-missing")
        val missingSpill = plantSpill(missing)

        assertSame(ResearchReconciliationResult.NoEnrollment, serviceAfterRestart(missing, EnrollmentDiscovery.None).reconcileFromServer())

        assertFalse(Files.exists(missingSpill), "never imported by the next account's activation")
        val missingCopies = quarantinedCopies("project-restart-missing")
        assertEquals(1, missingCopies.size, "the spool is moved aside as before")
        assertNull(SpillDrainer.importableInboxOf(missingCopies.single()), "with nothing importable in it")
    }

    @Test
    fun `the activation imports the spill outside the manager lock, so stop never waits for it and appends nothing after it`() {
        val digest = frozenPolicyDigest()
        val store = InMemoryResearchSessionStore()
        store.save(
            ResearchSession(
                sessionId = "session-old",
                enrollmentId = "enrollment-1",
                contextId = ResearchSessionManager.opaqueContextId(PROJECT_KEY),
                state = SessionState.NOT_STARTED,
            ),
        )
        val spool = DurableSpool(root.resolve("spool-unlocked"))
        val inbox = SpillDrainer.ensureInbox(spool.directory)!!
        val spilled = acpEvent("run-old", "unlocked")
        val file = inbox.resolve("1212121212121212.jsonl")
        Files.writeString(file, spillLine(listOf(spilled), "run-old", digest))
        val h = harness(singleSessionTransport(), store = store, spool = spool)
        val drainerClass = SpillDrainer::class.java.name
        var stopper: Thread? = null
        var stopperGotPastTheLock = false
        val isCurrent: () -> Boolean = {
            val inImport = Thread.currentThread().stackTrace.any { it.className == drainerClass }
            if (inImport && stopper == null) {
                // A project close on the UI thread while the import runs.
                val closing = Thread { h.manager.stop(drain = false) }.apply { start() }
                stopper = closing
                val deadline = System.nanoTime() + 10_000_000_000L
                while (System.nanoTime() < deadline) {
                    // Finished, or waiting only for the drainer's append fence.
                    if (!closing.isAlive || closing.stackTrace.any { it.className == drainerClass && it.methodName == "close" }) {
                        stopperGotPastTheLock = true
                        break
                    }
                    Thread.sleep(5)
                }
            }
            true
        }

        val activation = h.manager.activate("enrollment-1", isCurrent = isCurrent)
        stopper?.join(10_000)

        assertNotNull(stopper, "the import re-checks that the activation is current before it appends")
        assertTrue(stopperGotPastTheLock, "stop() is not held up by the manager lock while the import runs")
        assertFalse(stopper!!.isAlive)
        assertTrue(activation is ResearchActivationResult.Blocked, activation.toString())
        assertTrue(spool.pending().none { it.eventId == spilled.eventId }, "nothing is appended once stop() ran")
        assertFalse(h.delivery.started)
        assertEquals(inbox, importable(spool), "a project close keeps it importable for the next activation")
    }

    private fun Harness.registeredInbox(): Path = Path.of(registeredArg(AcpHostRegistration.SPILL_DIR_FLAG)!!)

    /** A heartbeat answered 403 with [code] while [refused] says so; everything else as usual. */
    private fun refusingHeartbeat(
        code: String,
        refused: () -> Boolean,
    ): (Request) -> Response =
        sessionsResponder { request ->
            if (refused() && request.url.encodedPath.endsWith("/heartbeat")) jsonResponse(request, 403, terminalBody(code)) else null
        }

    /** What one way of ending (or pausing) collection needs from a running context. */
    private class Ending(
        val h: Harness,
        /** The heartbeat refusal code the server answers from now on (`null`: none). */
        val refusal: AtomicReference<String?>,
        /** What membership discovery answers. */
        val discovery: AtomicReference<EnrollmentDiscovery>,
        val transport: ScriptedTransport,
    )

    /**
     * Every path that ends or pauses collection while a context runs (C), each
     * with a spill file Windows keeps open: neither the inbox nor (on a
     * sign-out) the spool can be deleted or moved. What was spilled before the
     * end and what the proxies keep spilling afterwards is never imported: not
     * after an IDE restart (a new manager) and not after the same account signs
     * back in (through the service).
     */
    @Test
    fun `nothing spilled around any end of collection is imported after a restart or the same account signing back in`() {
        val digest = frozenPolicyDigest()
        val server = AtomicReference("http://localhost:8008")
        fun service(
            h: Harness,
            discovery: () -> EnrollmentDiscovery,
        ) = ResearchSessionService(
            mock<Project>(),
            discoveryOverride = discovery,
            managerFactoryOverride = { h.manager },
            enrollmentSettingsOverride = ResearchEnrollmentSettings().also { it.setEnrollmentId("enrollment-1") },
            baseUrlOverride = { server.get() },
        )
        val ends: List<Pair<String, (Ending) -> Unit>> =
            listOf(
                "consent required (capability refresh)" to { e ->
                    e.transport.steps.addLast(BootstrapTransportResult.Revoked("consent withdrawn", BootstrapRejection.CONSENT_REQUIRED))
                    assertEquals(StudyBlockReason.CONSENT_REQUIRED, (e.h.manager.performMaintenance() as ResearchMaintenanceResult.Ended).reason)
                },
                "study stopped" to { e ->
                    e.refusal.set("STUDY_STOPPED")
                    assertTrue(e.h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)
                },
                "revoked, discovery confirms" to { e ->
                    e.refusal.set("REVOKED")
                    e.discovery.set(EnrollmentDiscovery.Terminal("REVOKED"))
                    assertTrue(e.h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)
                },
                "withdrawn and joined another study" to { e ->
                    e.refusal.set("ENROLLMENT_NOT_ACTIVE")
                    e.discovery.set(EnrollmentDiscovery.Active("enrollment-2"))
                    assertTrue(e.h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)
                },
                "study closed (capability refresh)" to { e ->
                    e.transport.steps.addLast(BootstrapTransportResult.Revoked("study closed", BootstrapRejection.STUDY_CLOSED))
                    assertTrue(e.h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)
                },
                "erase" to { e -> service(e.h) { EnrollmentDiscovery.Active("enrollment-1") }.also { it.manager() }.onErase() },
                "sign-out (account switch)" to { e -> service(e.h) { EnrollmentDiscovery.Active("enrollment-1") }.also { it.manager() }.onLogout() },
                "server switch" to { e ->
                    val service = service(e.h) { EnrollmentDiscovery.Unavailable("the new server is not reachable yet") }
                    service.manager()
                    server.set("http://localhost:9009")
                    try {
                        service.reconcileFromServer()
                    } finally {
                        server.set("http://localhost:8008")
                    }
                },
                "no membership" to { e -> service(e.h) { EnrollmentDiscovery.None }.also { it.manager() }.reconcileFromServer() },
                "enrollment ended" to { e -> service(e.h) { EnrollmentDiscovery.Terminal("WITHDRAWN") }.also { it.manager() }.reconcileFromServer() },
                "enrollment ended, another active" to { e ->
                    service(e.h) { EnrollmentDiscovery.Active("enrollment-2", listOf(EndedEnrollment("enrollment-1"))) }
                        .also { it.manager() }
                        .reconcileFromServer()
                },
            )
        ends.forEachIndexed { index, (name, end) ->
            val held = HeldSpillFile()
            val store = InMemoryResearchSessionStore()
            val projectKey = "project-end-$index"
            val spoolDirectory = root.resolve("spool-$projectKey")
            val entry = "entry-end-$index"
            fun context(transport: ScriptedTransport, discovery: () -> EnrollmentDiscovery, responder: (Request) -> Response = sessionsResponder()) =
                harness(
                    transport,
                    responder = responder,
                    store = store,
                    discovery = discovery,
                    projectKey = projectKey,
                    spool = DurableSpool(spoolDirectory),
                    registration = AcpHostRegistration(registry, entryName = entry),
                    spillInboxFiles = held.files,
                    spillDrainerFactory = held.drainers,
                    // Each enrollment its own context spool, as in the IDE.
                    spoolDirectoryProvider = { key -> if (key.startsWith("enrollment-1::")) spoolDirectory else root.resolve("spool-$projectKey-other") },
                )
            val refusal = AtomicReference<String?>(null)
            val discovery = AtomicReference<EnrollmentDiscovery>(EnrollmentDiscovery.Active("enrollment-1"))
            // The capability needs refreshing on the first tick (the consent case refuses it).
            val transport =
                ScriptedTransport(
                    manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                    manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"),
                )
            val h =
                context(transport, { discovery.get() }, sessionsResponder { request ->
                    val code = refusal.get()
                    if (code != null && request.url.encodedPath.endsWith("/heartbeat")) jsonResponse(request, 403, terminalBody(code)) else null
                })
            if (name.endsWith("(capability refresh)")) transport.steps.removeLast()
            h.activateRunning()
            val runId = argAfter(registryArgs(entry), AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val inbox = importable(h.spool)!!
            // A proxy is appending the chat to its spill file: Windows refuses to delete or
            // rename it, the inbox holding it and the spool holding that.
            val before = acpEvent(runId, "before-$index")
            held.held = inbox.resolve("0123456789abcdef.jsonl").also { Files.writeString(it, spillLine(listOf(before), runId, digest)) }

            end(Ending(h, refusal, discovery, transport))

            assertNull(SpillDrainer.importableInboxOf(spoolDirectory), "$name: nothing importable any more")
            assertTrue(Files.isDirectory(inbox), "$name: Windows kept the inbox")
            // The proxies keep spilling the ongoing chat into the only inbox they know.
            val during = acpEvent(runId, "during-$index")
            Files.writeString(inbox.resolve("fedcba9876543210.jsonl"), spillLine(listOf(during), runId, digest))
            val spilled = setOf(before.eventId, during.eventId)
            // The file is released, so nothing but the record keeps it out from here on.
            held.held = null
            runCatching { h.manager.stop(drain = false) }

            // An IDE restart: a new manager of the same context activates and ticks.
            val restarted = context(singleSessionTransport(), { EnrollmentDiscovery.Active("enrollment-1") })
            try {
                assertTrue(restarted.manager.activate("enrollment-1") is ResearchActivationResult.Activated, name)
                restarted.manager.performMaintenance()
                assertTrue(restarted.spool.pending().none { it.eventId in spilled }, "$name: nothing imported after a restart")
            } finally {
                restarted.manager.stop(drain = false)
            }
            // The same account signs back in.
            val signedIn = context(singleSessionTransport(), { EnrollmentDiscovery.Active("enrollment-1") })
            try {
                val reconciled = service(signedIn) { EnrollmentDiscovery.Active("enrollment-1") }.reconcileFromServer()
                assertTrue((reconciled as ResearchReconciliationResult.StudyOwned).activation is ResearchActivationResult.Activated, name)
                signedIn.manager.performMaintenance()
                assertTrue(signedIn.spool.pending().none { it.eventId in spilled }, "$name: nothing imported after signing back in")
                assertFalse(Files.exists(inbox), "$name: the old inbox was garbage, deleted")
            } finally {
                signedIn.manager.stop(drain = false)
            }
        }
    }

    @Test
    fun `consent withdrawn while a spill file is held open never imports what was spilled meanwhile, after re-consent on the same manager`() {
        val digest = frozenPolicyDigest()
        val held = HeldSpillFile()
        val spool = DurableSpool(root.resolve("spool-consent-held"))
        // The capability is refreshed on the first tick, and the server then answers CONSENT_REQUIRED.
        val transport =
            ScriptedTransport(
                manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                BootstrapTransportResult.Revoked("consent withdrawn", BootstrapRejection.CONSENT_REQUIRED),
            )
        val h = harness(transport, spool = spool, spillInboxFiles = held.files, spillDrainerFactory = held.drainers)
        h.activateRunning()
        val runId = h.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
        val oldInbox = h.registeredInbox()
        val before = acpEvent(runId, "before-end")
        held.held = oldInbox.resolve("0123456789abcdef.jsonl").also { Files.writeString(it, spillLine(listOf(before), runId, digest)) }

        val ended = h.manager.performMaintenance()

        assertEquals(StudyBlockReason.CONSENT_REQUIRED, (ended as ResearchMaintenanceResult.Ended).reason)
        assertTrue(Files.exists(oldInbox), "Windows kept it")
        assertNull(importable(spool), "but it is no longer importable")
        // During the pause the proxies keep spilling the ongoing chat into the only inbox they know.
        val during = acpEvent(runId, "during-pause")
        Files.writeString(oldInbox.resolve("fedcba9876543210.jsonl"), spillLine(listOf(during), runId, digest))
        val pause = setOf(before.eventId, during.eventId)

        // The participant consents again; the same manager activates.
        held.held = null
        transport.steps.addLast(manifest("capability-2", "2026-01-01T02:00:00Z", "session-1"))
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            assertNotEquals(oldInbox, h.registeredInbox(), "proxies started from now on spill into a fresh inbox")
            h.manager.performMaintenance()
            assertTrue(spool.pending().none { it.eventId in pause }, "nothing of the pause is imported, so none of it is uploaded")
            assertFalse(Files.exists(oldInbox), "the old inbox was garbage, deleted without being imported")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    /**
     * The same for an activation that ends blocked for a definitive reason after a
     * crash: the crashed run's inbox is revoked by path, also while Windows keeps it.
     */
    @Test
    fun `nothing spilled around a definitive refusal at activation after a crash is imported later`() {
        val digest = frozenPolicyDigest()
        val refusals: List<Triple<String, BootstrapTransportResult, () -> EnrollmentDiscovery>> =
            listOf(
                Triple("consent required", BootstrapTransportResult.Revoked("refused", BootstrapRejection.CONSENT_REQUIRED)) { EnrollmentDiscovery.Active("enrollment-1") },
                Triple("study stopped", BootstrapTransportResult.Revoked("refused", BootstrapRejection.STUDY_STOPPED)) { EnrollmentDiscovery.Active("enrollment-1") },
                Triple("revoked, discovery confirms", BootstrapTransportResult.Revoked("refused", BootstrapRejection.REVOKED)) { EnrollmentDiscovery.None },
                Triple("study closed", BootstrapTransportResult.Revoked("refused", BootstrapRejection.STUDY_CLOSED)) { EnrollmentDiscovery.Active("enrollment-1") },
                Triple("terminal enrollment", singleSessionTransport().steps.first()) { EnrollmentDiscovery.Terminal("COMPLETED") },
            )
        refusals.forEachIndexed { index, (name, refusal, discovery) ->
            val held = HeldSpillFile()
            val store = InMemoryResearchSessionStore()
            val projectKey = "project-refused-$index"
            val spoolDirectory = root.resolve("spool-$projectKey")
            val entry = "entry-refused-$index"
            fun context(transport: ScriptedTransport, discovery: () -> EnrollmentDiscovery) =
                harness(
                    transport,
                    store = store,
                    discovery = discovery,
                    projectKey = projectKey,
                    spool = DurableSpool(spoolDirectory),
                    registration = AcpHostRegistration(registry, entryName = entry),
                    spillInboxFiles = held.files,
                    spillDrainerFactory = held.drainers,
                )
            val crashed = context(singleSessionTransport()) { EnrollmentDiscovery.Active("enrollment-1") }
            crashed.activateRunning()
            val runId = argAfter(registryArgs(entry), AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val inbox = importable(crashed.spool)!!
            // The IDE crashed mid-chat (no stop); a proxy still holds its spill file.
            val before = acpEvent(runId, "before-$index")
            held.held = inbox.resolve("0123456789abcdef.jsonl").also { Files.writeString(it, spillLine(listOf(before), runId, digest)) }

            val blocked = context(ScriptedTransport(refusal), discovery)
            assertTrue(blocked.manager.activate("enrollment-1") is ResearchActivationResult.Blocked, name)

            assertNull(SpillDrainer.importableInboxOf(spoolDirectory), "$name: revoked")
            val during = acpEvent(runId, "during-$index")
            Files.writeString(inbox.resolve("fedcba9876543210.jsonl"), spillLine(listOf(during), runId, digest))
            held.held = null
            val restarted = context(singleSessionTransport()) { EnrollmentDiscovery.Active("enrollment-1") }
            try {
                assertTrue(restarted.manager.activate("enrollment-1") is ResearchActivationResult.Activated, name)
                restarted.manager.performMaintenance()
                assertTrue(restarted.spool.pending().none { it.eventId == before.eventId || it.eventId == during.eventId }, "$name: nothing imported")
            } finally {
                restarted.manager.stop(drain = false)
            }
        }
    }

    /**
     * A plain project close, a crash and a temporary refusal that resolves into a
     * successful activation keep what was spilled importable: collection was
     * allowed when it was produced (D).
     */
    @Test
    fun `a project close, a crash and a temporary refusal followed by success import what was spilled`() {
        val digest = frozenPolicyDigest()
        val cases: List<Pair<String, (Harness, () -> Harness) -> Unit>> =
            listOf(
                "project close" to { h, _ -> h.manager.stop() },
                "crash" to { _, _ -> },
                "temporary refusal, then success" to { _, next ->
                    val refused = next()
                    refused.transport.steps.addFirst(BootstrapTransportResult.Failure("offline", retryable = true))
                    assertTrue(refused.manager.activate("enrollment-1") is ResearchActivationResult.Retryable)
                    refused.manager.stop(drain = false)
                },
            )
        cases.forEachIndexed { index, (name, interrupt) ->
            val store = InMemoryResearchSessionStore()
            val projectKey = "project-kept-$index"
            val spoolDirectory = root.resolve("spool-$projectKey")
            fun context() =
                harness(
                    ScriptedTransport(manifest("capability-1", "2026-01-01T01:00:00Z", "session-1")),
                    store = store,
                    projectKey = projectKey,
                    spool = DurableSpool(spoolDirectory),
                    registration = AcpHostRegistration(registry, entryName = "entry-kept-$index"),
                )
            val first = context()
            first.activateRunning()
            val runId = argAfter(registryArgs("entry-kept-$index"), AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val inbox = importable(first.spool)!!
            val spilled = acpEvent(runId, "kept-$index")
            Files.writeString(inbox.resolve("0123456789abcdef.jsonl"), spillLine(listOf(spilled), runId, digest))

            interrupt(first, ::context)

            val next = context()
            try {
                assertTrue(next.manager.activate("enrollment-1") is ResearchActivationResult.Activated, name)
                assertTrue(next.spool.pending().any { it.eventId == spilled.eventId }, "$name: imported")
            } finally {
                next.manager.stop(drain = false)
            }
        }
    }

    @Test
    fun `a temporary refusal followed by a definitive end imports nothing`() {
        val digest = frozenPolicyDigest()
        val store = InMemoryResearchSessionStore()
        val spool = DurableSpool(root.resolve("spool-temporary-then-ended"))
        fun context(transport: ScriptedTransport) =
            harness(transport, store = store, spool = spool, projectKey = "project-temporary-then-ended")
        val crashed = context(singleSessionTransport())
        crashed.activateRunning()
        val runId = crashed.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
        val inbox = crashed.registeredInbox()
        val spilled = acpEvent(runId, "temporary")
        Files.writeString(inbox.resolve("0123456789abcdef.jsonl"), spillLine(listOf(spilled), runId, digest))

        // The study window is closed for now: the record stays.
        assertTrue(context(ScriptedTransport(BootstrapTransportResult.Revoked("closed", BootstrapRejection.STUDY_NOT_OPEN))).manager.activate("enrollment-1") is ResearchActivationResult.Blocked)
        assertEquals(inbox, importable(spool))
        // Then the participant withdraws consent.
        assertTrue(context(ScriptedTransport(BootstrapTransportResult.Revoked("withdrawn", BootstrapRejection.CONSENT_REQUIRED))).manager.activate("enrollment-1") is ResearchActivationResult.Blocked)

        val later = context(singleSessionTransport())
        try {
            assertTrue(later.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            later.manager.performMaintenance()
            assertTrue(spool.pending().none { it.eventId == spilled.eventId })
        } finally {
            later.manager.stop(drain = false)
        }
    }

    @Test
    fun `every definitive end revokes first, then refuses deliveries, deletes the inbox and only then closes the endpoint`() {
        val ends: List<Pair<String, (Harness) -> Unit>> =
            listOf(
                "consent required" to { h ->
                    // The first tick refreshes the capability; the server answers CONSENT_REQUIRED.
                    assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)
                },
                "erased" to { h -> serviceOver(h).also { it.manager() }.onErase() },
                "signed out" to { h -> serviceOver(h).also { it.manager() }.onLogout() },
                "enrollment ended" to { h ->
                    ResearchSessionService(
                        mock<Project>(),
                        discoveryOverride = { EnrollmentDiscovery.Terminal("WITHDRAWN") },
                        managerFactoryOverride = { h.manager },
                        enrollmentSettingsOverride = ResearchEnrollmentSettings().also { it.setEnrollmentId("enrollment-1") },
                    ).also { it.manager() }.reconcileFromServer()
                },
            )
        ends.forEachIndexed { index, (name, end) ->
            val ipc = FakeIpcServer()
            val h =
                harness(
                    ScriptedTransport(
                        manifest("capability-1", "2026-01-01T00:31:00Z", "session-1"),
                        BootstrapTransportResult.Revoked("consent withdrawn", BootstrapRejection.CONSENT_REQUIRED),
                    ),
                    projectKey = "project-order-$index",
                    registration = AcpHostRegistration(registry, entryName = "entry-order-$index"),
                    ipc = ipc,
                )
            h.activateRunning()
            val inbox = importable(h.spool)!!
            Files.writeString(inbox.resolve("0123456789abcdef.jsonl"), "spilled\n")
            val importableAtRefusal = AtomicReference<Path?>(inbox)
            val atClose = AtomicReference<Pair<Boolean, Boolean>?>(null)
            ipc.onRefuse = { importableAtRefusal.set(importable(h.spool)) }
            ipc.onClose = { atClose.set(ipc.refusing to Files.exists(inbox)) }

            end(h)

            assertNull(importableAtRefusal.get(), "$name: importability was revoked before the endpoint refused")
            assertEquals(true to false, atClose.get(), "$name: refusing, and the inbox gone, before the endpoint closed")
        }
    }

    @Test
    fun `the endpoint answers 4xx once collection ended and appends nothing`() {
        val h = harness(singleSessionTransport(), ipc = null)
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val (endpoint, capability) = h.liveIpc()
            val before = proxyEvents("refused").prompt()
            assertEquals(200, postToIpc(endpoint, capability, listOf(before)).statusCode())

            h.manager.endCollection()

            val after = proxyEvents("refused-after").prompt()
            val refused = postToIpc(endpoint, capability, listOf(after))
            assertEquals(403, refused.statusCode(), "a rejection the proxy neither retries nor spills")
            assertTrue(h.spool.pending().none { it.eventId == after.eventId })
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a revocation the account's other active enrollment confirms ends collection and deletes the inbox`() {
        // The participant withdrew from enrollment-1 and joined another study: the
        // account's active enrollment is now enrollment-2.
        var refused = false
        val h =
            harness(
                singleSessionTransport(),
                responder = refusingHeartbeat("ENROLLMENT_NOT_ACTIVE") { refused },
                discovery = { EnrollmentDiscovery.Active(if (refused) "enrollment-2" else "enrollment-1") },
            )
        h.activateRunning()
        val inbox = importable(h.spool)!!
        val spilled = inbox.resolve("0a1b2c3d4e5f6a7b.jsonl").also { Files.writeString(it, "spilled\n") }
        refused = true

        assertTrue(h.manager.performMaintenance() is ResearchMaintenanceResult.Ended)

        assertNull(importable(h.spool))
        assertFalse(Files.exists(spilled), "deleted: this enrollment ended for good")
        assertFalse(Files.exists(inbox))
        assertEquals(SessionState.REVOKED, h.manager.currentSession?.state, "persisted as revoked")
        assertEquals(SessionState.REVOKED, h.store.load(storeKey(h.manager))?.state)
    }

    @Test
    fun `a blocked or refused activation after a crash removes the leftover capability file and the project's own entry`() {
        val refusals: List<Pair<String, BootstrapTransportResult>> =
            listOf(
                "definitive" to BootstrapTransportResult.Revoked("refused", BootstrapRejection.STUDY_STOPPED),
                "temporary" to BootstrapTransportResult.Revoked("refused", BootstrapRejection.UNKNOWN),
                "network failure" to BootstrapTransportResult.Failure("offline", retryable = true),
            )
        refusals.forEachIndexed { index, (name, refusal) ->
            val projectKey = "project-leftover-$index"
            val entry = contextEntryFor(projectKey)
            val spool = DurableSpool(root.resolve("spool-$projectKey"))
            val crashed =
                harness(singleSessionTransport(), projectKey = projectKey, spool = spool, registration = AcpHostRegistration(registry, entryName = entry))
            crashed.activateRunning()
            // The IDE crashed: no teardown ran, so the entry and the capability file stay,
            // and a chat started from that entry passes the stale-session guard.
            val capability = capabilityFileFor(crashed.manager)
            assertTrue(Files.exists(capability))
            assertTrue(hasRegistryEntry(entry))

            val refused = harness(ScriptedTransport(refusal), projectKey = projectKey, spool = spool, registration = AcpHostRegistration(registry, entryName = entry))
            assertFalse(refused.manager.activate("enrollment-1") is ResearchActivationResult.Activated, name)

            assertFalse(Files.exists(capability), "$name: deleted by path, so the guard ends every leftover chat")
            assertFalse(hasRegistryEntry(entry), "$name: and the leftover entry is gone")
        }
    }

    @Test
    fun `a reconciliation revokes and deletes the inboxes of every enrollment the server reports as ended`() {
        val digest = frozenPolicyDigest()
        val held = HeldSpillFile()
        val directories =
            mapOf(
                "enrollment-0" to root.resolve("spool-ended-0"),
                "enrollment-1" to root.resolve("spool-ended-1"),
                "enrollment-2" to root.resolve("spool-active-2"),
            )
        val inboxes = directories.mapValues { (_, directory) -> SpillDrainer.ensureInbox(directory)!! }
        val spills =
            inboxes.mapValues { (enrollmentId, inbox) ->
                acpEvent("run-old", "ended-$enrollmentId").also { event ->
                    Files.writeString(inbox.resolve("0123456789abcdef.jsonl"), spillLine(listOf(event), "run-old", digest))
                }
            }
        // Windows keeps one of them.
        held.held = inboxes.getValue("enrollment-1").resolve("0123456789abcdef.jsonl")
        val h =
            harness(
                singleSessionTransport(),
                projectKey = "project-ended-elsewhere",
                spillInboxFiles = held.files,
                spoolDirectoryProvider = { key -> directories.getValue(key.substringBefore("::")) },
            )
        val service =
            ResearchSessionService(
                mock<Project>(),
                discoveryOverride = {
                    EnrollmentDiscovery.Active(
                        "enrollment-2",
                        listOf(EndedEnrollment("enrollment-0"), EndedEnrollment("enrollment-1")),
                    )
                },
                managerFactoryOverride = { h.manager },
                enrollmentSettingsOverride = ResearchEnrollmentSettings().also { it.setEnrollmentId("enrollment-2") },
            )

        try {
            service.reconcileFromServer()

            assertNull(SpillDrainer.importableInboxOf(directories.getValue("enrollment-0")), "ended: revoked")
            assertNull(SpillDrainer.importableInboxOf(directories.getValue("enrollment-1")), "ended and held: revoked too")
            assertFalse(Files.exists(inboxes.getValue("enrollment-0")), "and deleted")
            assertTrue(Files.exists(inboxes.getValue("enrollment-1")), "Windows kept this one")
            assertEquals(inboxes.getValue("enrollment-2"), SpillDrainer.importableInboxOf(directories.getValue("enrollment-2")), "the active one is untouched")
            assertTrue(h.spool.pending().none { it.eventId == spills.getValue("enrollment-0").eventId || it.eventId == spills.getValue("enrollment-1").eventId })
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a teardown before the activation registers its spill drainer fences that drainer`() {
        val digest = frozenPolicyDigest()
        val store = InMemoryResearchSessionStore()
        store.save(
            ResearchSession(
                sessionId = "session-old",
                enrollmentId = "enrollment-1",
                contextId = ResearchSessionManager.opaqueContextId(PROJECT_KEY),
                state = SessionState.NOT_STARTED,
            ),
        )
        val spool = DurableSpool(root.resolve("spool-unregistered"))
        val inbox = SpillDrainer.ensureInbox(spool.directory)!!
        val spilled = acpEvent("run-old", "unregistered")
        Files.writeString(inbox.resolve("1313131313131313.jsonl"), spillLine(listOf(spilled), "run-old", digest))
        val built = AtomicInteger()
        lateinit var h: Harness
        h =
            harness(
                singleSessionTransport(),
                store = store,
                spool = spool,
                spillDrainerFactory = { drainerSpool, policyDigest ->
                    if (built.incrementAndGet() == 1) {
                        // A teardown that keeps the record (a cancelled and retried preparation)
                        // lands after the activation built this drainer, before it registered it.
                        h.manager.cancelPreparation()
                        h.manager.retryPreparation()
                    }
                    SpillDrainer(drainerSpool, policyDigest)
                },
            )
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)

            assertTrue(spool.pending().none { it.eventId == spilled.eventId }, "the stale drainer appended nothing")
            assertEquals(2, built.get(), "the activation installed a fresh drainer instead of the stale one")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `an activation never installs a spill drainer a teardown closed during its import`() {
        val digest = frozenPolicyDigest()
        val store = InMemoryResearchSessionStore()
        store.save(
            ResearchSession(
                sessionId = "session-old",
                enrollmentId = "enrollment-1",
                contextId = ResearchSessionManager.opaqueContextId(PROJECT_KEY),
                state = SessionState.NOT_STARTED,
            ),
        )
        val spool = DurableSpool(root.resolve("spool-closed-drainer"))
        val inbox = SpillDrainer.ensureInbox(spool.directory)!!
        Files.writeString(inbox.resolve("1414141414141414.jsonl"), spillLine(listOf(acpEvent("run-old", "closed")), "run-old", digest))
        val h = harness(singleSessionTransport(), store = store, spool = spool)
        val drainerClass = SpillDrainer::class.java.name
        var tornDown = false
        val isCurrent: () -> Boolean = {
            if (!tornDown && Thread.currentThread().stackTrace.any { it.className == drainerClass }) {
                tornDown = true
                // A teardown that keeps the record closes the drainer the import registered, mid-import.
                h.manager.cancelPreparation()
                h.manager.retryPreparation()
            }
            true
        }
        try {
            assertTrue(h.manager.activate("enrollment-1", isCurrent = isCurrent) is ResearchActivationResult.Activated)
            assertTrue(tornDown)
            val runId = h.registeredArg(AcpHostRegistration.AGENT_RUN_ID_FLAG)!!
            val live = acpEvent(runId, "after-activation")
            Files.writeString(h.registeredInbox().resolve("1515151515151515.jsonl"), spillLine(listOf(live), runId, digest))

            h.manager.performMaintenance()

            assertTrue(spool.pending().any { it.eventId == live.eventId }, "the maintenance tick still imports")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `an end of collection racing an activation leaves no inbox recorded`() {
        val transport = singleSessionTransport()
        lateinit var h: Harness
        h = harness(transport)
        // A sign-out's revocation lands while the bootstrap is in flight; this manager is not stopped.
        transport.onFetch = { h.manager.endCollection() }
        try {
            assertTrue(h.manager.activate("enrollment-1") is ResearchActivationResult.Activated)

            assertNull(importable(h.spool), "nothing recorded for an activation a revocation overtook")
            assertNull(h.registeredArg(AcpHostRegistration.SPILL_DIR_FLAG), "the proxy gets no inbox: it drops and counts")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    @Test
    fun `a concurrent activation that loses never points the end of collection at its own enrollment`() {
        val otherDirectory = root.resolve("spool-other-enrollment")
        val otherSpill = SpillDrainer.ensureInbox(otherDirectory)!!.resolve("1616161616161616.jsonl")
        Files.writeString(otherSpill, "spilled\n")
        val transport = singleSessionTransport()
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        transport.onFetch = { number ->
            if (number == 1) {
                entered.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        lateinit var h: Harness
        h = harness(transport, spoolDirectoryProvider = { key -> if (key.startsWith("enrollment-2::")) otherDirectory else h.spool.directory })
        val first = AtomicReference<ResearchActivationResult>()
        val activation = Thread { first.set(h.manager.activate("enrollment-1")) }.apply { start() }
        try {
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(h.manager.activate("enrollment-2") is ResearchActivationResult.Retryable, "the second activation loses")
        } finally {
            release.countDown()
            activation.join(10_000)
        }
        try {
            assertTrue(first.get() is ResearchActivationResult.Activated, first.get().toString())
            val inbox = h.registeredInbox()

            assertTrue(h.manager.endCollection())

            assertFalse(Files.exists(inbox), "the winning enrollment's inbox is revoked and deleted")
            assertTrue(Files.exists(otherSpill), "the losing activation's enrollment is never touched")
            assertNotNull(SpillDrainer.importableInboxOf(otherDirectory), "nor revoked")
            // A sign-out or an erase moves this context's spool aside: the activated one, never the other.
            assertNotNull(h.manager.quarantineSpool())
            assertTrue(Files.exists(otherSpill), "the other enrollment's spool stays where it is")
        } finally {
            h.manager.stop(drain = false)
        }
    }

    private fun ConcurrentLinkedQueue<Runnable>.runAll() {
        while (true) {
            val task = poll() ?: return
            task.run()
        }
    }

    private companion object {
        const val PROJECT_KEY = "project-rotation"
    }
}
