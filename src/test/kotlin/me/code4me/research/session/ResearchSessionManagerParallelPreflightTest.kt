package me.code4me.research.session

import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.VALID_NOW
import me.code4me.research.bootstrap.compatibility
import me.code4me.research.bootstrap.manifestJson
import me.code4me.research.proxy.AcpHostRegistration
import me.code4me.research.proxy.PackagedAgentInstall
import me.code4me.research.proxy.PackagedAgentInstaller
import me.code4me.research.proxy.ProxyPreflight
import me.code4me.research.proxy.ProxyPreflightResult
import me.code4me.research.proxy.ProxyRuntimeResolution
import me.code4me.research.proxy.ProxyRuntimeResolver
import me.code4me.research.proxy.ResolvedProxyRuntime
import me.code4me.research.spool.DurableSpool
import me.code4me.research.telemetry.canonicalJson
import me.code4me.research.telemetry.parseCanonicalJson
import me.code4me.services.agent.ManagedRuntimeInstaller
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinWorkerThread
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Issue 01 (study hardening): the agent self-check and the proxy preflight run in parallel on
 * first setup. A blocked proxy stops the self-check, and the participant must then see the
 * proxy's reason (e.g. a Windows Smart App Control block), never "Agent preparation cancelled".
 */
class ResearchSessionManagerParallelPreflightTest {
    private lateinit var root: Path
    private lateinit var registry: Path

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("parallel-preflight")
        registry = root.resolve("acp.json")
    }

    @Test
    fun `a proxy blocked while the agent self-check runs is reported with the proxy's reason, not as cancelled`() {
        val cases =
            listOf(
                ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED) to
                    (StudyBlockReason.PREPARATION_FAILED to ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED),
                ProxyPreflightResult.Failed("The research proxy could not start (exit code 1).") to
                    (StudyBlockReason.PREPARATION_FAILED to "The research proxy could not start (exit code 1)."),
                ProxyPreflightResult.Failed("The research proxy did not answer in time.", timedOut = true) to
                    (StudyBlockReason.RUNTIME_UNAVAILABLE to "The research proxy did not answer in time."),
            )
        for ((verdict, expected) in cases) {
            val selfCheckRunning = CountDownLatch(1)
            val selfCheckSawAbort = AtomicReference<Boolean>()
            val manager =
                manager(
                    validate = { isCurrent ->
                        selfCheckRunning.countDown()
                        // The real self-check polls isCurrent and returns SELF_CHECK_CANCELLED once
                        // the blocked proxy aborted it.
                        selfCheckSawAbort.set(awaitFalse(isCurrent))
                        ManagedRuntimeInstaller.SELF_CHECK_CANCELLED
                    },
                    preflight = { _, _ ->
                        assertTrue(selfCheckRunning.await(10, TimeUnit.SECONDS), "the self-check never started")
                        verdict
                    },
                )

            val result = manager.activate("enrollment-1") as ResearchActivationResult.Blocked

            assertEquals(true, selfCheckSawAbort.get(), "the blocked proxy stops the agent self-check")
            assertEquals(expected.first, result.reason, "$verdict")
            assertEquals(expected.second, result.detail, "$verdict")
            assertEquals(expected.first, manager.state().blockReason, "markBlocked is called with the proxy's reason")
            assertEquals(expected.second, manager.state().blockReasonDetail)
            assertFalse(manager.isActive)
            assertFalse(Files.exists(registry), "a proxy that cannot start must not be registered")
            manager.stop()
        }
    }

    @Test
    fun `an agent self-check that fails on its own still wins over the proxy preflight`() {
        val agentError = "The bundled Code4Me runtime could not start (missing library)."
        for (verdict in listOf(
            ProxyPreflightResult.Passed,
            ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED),
        )) {
            val proxyDecided = CountDownLatch(1)
            val manager =
                manager(
                    validate = {
                        // Both checks reach a verdict; the agent's own failure is reported.
                        assertTrue(proxyDecided.await(10, TimeUnit.SECONDS), "the proxy preflight never ran")
                        agentError
                    },
                    preflight = { _, _ -> verdict.also { proxyDecided.countDown() } },
                )

            val result = manager.activate("enrollment-1") as ResearchActivationResult.Blocked

            assertEquals(StudyBlockReason.PREPARATION_FAILED, result.reason, "$verdict")
            assertEquals(agentError, result.detail, "$verdict")
            assertEquals(StudyBlockReason.PREPARATION_FAILED, manager.state().blockReason)
            assertEquals(agentError, manager.state().blockReasonDetail)
            assertFalse(Files.exists(registry))
            manager.stop()
        }
    }

    @Test
    fun `a cancel, a sign-out or stop() during the parallel checks still ends as cancelled`() {
        for (action in listOf("cancel", "sign-out", "stop")) {
            // A proxy that answers Cancelled, and one whose block landed together with the cancel.
            for (lateVerdict in listOf(
                ProxyPreflightResult.Cancelled,
                ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED),
            )) {
                val bothRunning = CountDownLatch(2)
                val signedIn = java.util.concurrent.atomic.AtomicBoolean(true)
                val manager =
                    manager(
                        validate = { isCurrent ->
                            bothRunning.countDown()
                            assertTrue(awaitFalse(isCurrent), "the self-check never saw the $action")
                            ManagedRuntimeInstaller.SELF_CHECK_CANCELLED
                        },
                        preflight = { _, isCurrent ->
                            bothRunning.countDown()
                            assertTrue(awaitFalse(isCurrent), "the proxy preflight never saw the $action")
                            lateVerdict
                        },
                    )
                val result = AtomicReference<ResearchActivationResult>()
                val activation = Thread { result.set(manager.activate("enrollment-1", isCurrent = { signedIn.get() })) }
                activation.start()
                assertTrue(bothRunning.await(10, TimeUnit.SECONDS), "the parallel checks never started")

                when (action) {
                    "cancel" -> manager.cancelPreparation()
                    "sign-out" -> signedIn.set(false)
                    "stop" -> manager.stop(drain = false)
                }
                activation.join(10_000)

                assertFalse(activation.isAlive, "activation did not end after the $action")
                val blocked = result.get() as ResearchActivationResult.Blocked
                assertEquals(StudyBlockReason.PREPARATION_CANCELLED, blocked.reason, "$action / $lateVerdict")
                assertNotEquals(StudyBlockReason.PREPARATION_FAILED, manager.state().blockReason, "$action / $lateVerdict")
                assertFalse(manager.isActive)
                assertFalse(Files.exists(registry))
                manager.stop()
            }
        }
    }

    @Test
    fun `the parallel proxy preflight runs on the given executor, and by default never on the common ForkJoinPool`() {
        // The given executor (the IDE service passes the application's pooled threads).
        val submitted = AtomicInteger()
        val preflightThread = AtomicReference<Thread>()
        val given =
            Executor { task ->
                submitted.incrementAndGet()
                Thread(task, "test-pooled-thread").apply { isDaemon = true }.start()
            }
        val withExecutor =
            manager(
                validate = { isCurrent -> awaitFalse(isCurrent); ManagedRuntimeInstaller.SELF_CHECK_CANCELLED },
                preflight = { _, _ ->
                    preflightThread.set(Thread.currentThread())
                    ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                },
                executor = given,
            )
        withExecutor.activate("enrollment-1")
        assertEquals(1, submitted.get(), "the preflight is submitted to the given executor")
        assertEquals("test-pooled-thread", preflightThread.get().name)
        withExecutor.stop()

        // Without one (pure tests, no application): still never a common-pool worker.
        preflightThread.set(null)
        val byDefault =
            manager(
                validate = { isCurrent -> awaitFalse(isCurrent); ManagedRuntimeInstaller.SELF_CHECK_CANCELLED },
                preflight = { _, _ ->
                    preflightThread.set(Thread.currentThread())
                    ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                },
                executor = null,
            )
        val result = byDefault.activate("enrollment-1") as ResearchActivationResult.Blocked
        assertEquals(StudyBlockReason.PREPARATION_FAILED, result.reason)
        val thread = preflightThread.get()
        assertTrue(thread !is ForkJoinWorkerThread, "the preflight ran on ${thread.name}, a ForkJoinPool worker")
        // Not vacuous on a 1-core host (where supplyAsync uses a thread per task, not the
        // common pool): without an application the default executor's own daemon thread runs it.
        if (com.intellij.openapi.application.ApplicationManager.getApplication() == null) {
            assertEquals("Code4Me proxy preflight", thread.name)
        }
        byDefault.stop()

        // An executor that refuses the task (the IDE shutting down): the preflight runs after the
        // self-check on the activating thread, and its block is still reported.
        val refusing = Executor { throw java.util.concurrent.RejectedExecutionException("shutting down") }
        val activatingThread = AtomicReference<Thread>()
        preflightThread.set(null)
        val sequential =
            manager(
                validate = { activatingThread.set(Thread.currentThread()); null },
                preflight = { _, _ ->
                    preflightThread.set(Thread.currentThread())
                    ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                },
                executor = refusing,
            )
        val refused = sequential.activate("enrollment-1") as ResearchActivationResult.Blocked
        assertEquals(StudyBlockReason.PREPARATION_FAILED, refused.reason)
        assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, refused.detail)
        assertEquals(activatingThread.get(), preflightThread.get())
        sequential.stop()
    }

    /**
     * Repair round 3.1: the agent self-check passed, and a real cancel, sign-out or stop() lands
     * while the proxy preflight finishes with a late block: that is a cancellation, not a
     * preparation failure.
     */
    @Test
    fun `a cancel, a sign-out or stop() after the self-check passed still ends as cancelled`() {
        for (action in listOf("cancel", "sign-out", "stop")) {
            val selfCheckDone = CountDownLatch(1)
            val signedIn = java.util.concurrent.atomic.AtomicBoolean(true)
            val manager =
                manager(
                    validate = { selfCheckDone.countDown(); null },
                    preflight = { _, isCurrent ->
                        assertTrue(awaitFalse(isCurrent), "the proxy preflight never saw the $action")
                        // A verdict that landed together with the cancellation.
                        ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                    },
                )
            val result = AtomicReference<ResearchActivationResult>()
            val activation = Thread { result.set(manager.activate("enrollment-1", isCurrent = { signedIn.get() })) }
            activation.start()
            assertTrue(selfCheckDone.await(10, TimeUnit.SECONDS))
            when (action) {
                "cancel" -> manager.cancelPreparation()
                "sign-out" -> signedIn.set(false)
                "stop" -> manager.stop(drain = false)
            }
            activation.join(10_000)

            val blocked = result.get() as ResearchActivationResult.Blocked
            assertEquals(StudyBlockReason.PREPARATION_CANCELLED, blocked.reason, action)
            assertNotEquals(StudyBlockReason.PREPARATION_FAILED, manager.state().blockReason, action)
            assertFalse(Files.exists(registry))
            manager.stop()
        }
    }

    /**
     * Repair round 3.2: an exception from the agent self-check must stop the proxy preflight
     * running beside it, not leave its subprocess and pooled thread running until its timeout.
     */
    @Test
    fun `an agent self-check that throws stops the proxy preflight beside it`() {
        val preflightRunning = CountDownLatch(1)
        val preflightSawStop = java.util.concurrent.atomic.AtomicBoolean(false)
        val preflightEnded = CountDownLatch(1)
        val manager =
            manager(
                validate = {
                    assertTrue(preflightRunning.await(10, TimeUnit.SECONDS))
                    throw IllegalStateException("the self-check crashed")
                },
                preflight = { _, isCurrent ->
                    preflightRunning.countDown()
                    preflightSawStop.set(awaitFalse(isCurrent))
                    preflightEnded.countDown()
                    ProxyPreflightResult.Cancelled
                },
            )

        val result = manager.activate("enrollment-1")

        assertTrue(preflightEnded.await(2, TimeUnit.SECONDS), "the proxy preflight kept running after the activation ended")
        assertTrue(preflightSawStop.get(), "the proxy preflight was never told to stop")
        assertTrue(result !is ResearchActivationResult.Activated, "$result")
        assertFalse(Files.exists(registry))
        manager.stop()
    }

    /**
     * Repair round 3.3: an application that is being disposed refuses new pooled tasks with an
     * `AlreadyDisposedException`, not a `RejectedExecutionException`. The default executor must
     * still fall back to running the preflight after the self-check, never fail the activation.
     */
    @Test
    fun `while the application is being disposed the preflight still runs, after the self-check`() {
        // Both ways a disposing application refuses: it says so, or the submit itself throws.
        for (disposed in listOf(true, false)) {
            val application = io.mockk.mockk<com.intellij.openapi.application.Application>(relaxed = true)
            io.mockk.every { application.isDisposed } returns disposed
            io.mockk.every { application.executeOnPooledThread(any<Runnable>()) } throws
                com.intellij.serviceContainer.AlreadyDisposedException("the application is disposed")
            io.mockk.mockkStatic(com.intellij.openapi.application.ApplicationManager::class)
            try {
                io.mockk.every { com.intellij.openapi.application.ApplicationManager.getApplication() } returns application
                val manager =
                    manager(
                        validate = { null },
                        preflight = { _, _ -> ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED) },
                        executor = null,
                    )

                val result = manager.activate("enrollment-1") as ResearchActivationResult.Blocked

                assertEquals(StudyBlockReason.PREPARATION_FAILED, result.reason, "disposed=$disposed")
                assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, result.detail, "disposed=$disposed")
                if (!disposed) io.mockk.verify { application.executeOnPooledThread(any<Runnable>()) }
                manager.stop(drain = false)
            } finally {
                io.mockk.unmockkStatic(com.intellij.openapi.application.ApplicationManager::class)
            }
        }
    }

    /** Polls [isCurrent] until it is false; `false` when that did not happen within 10 s. */
    private fun awaitFalse(isCurrent: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (isCurrent()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    private fun runtime(): ResolvedProxyRuntime {
        val proxyExecutable = root.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        return ResolvedProxyRuntime(
            runtimeRoot = root.resolve("runtime"),
            proxyArgv = listOf(proxyExecutable.toString(), "--stdio"),
            proxyDigest = "ab".repeat(32),
        )
    }

    /**
     * A manager whose bootstrap prepares a PACKAGED agent, so the agent self-check ([validate])
     * and the proxy [preflight] run in parallel. [executor] `null` keeps the manager's default.
     */
    private fun manager(
        validate: (() -> Boolean) -> String?,
        preflight: (ResolvedProxyRuntime, () -> Boolean) -> ProxyPreflightResult,
        executor: Executor? = Executor { task -> Thread(task, "test-preflight").apply { isDaemon = true }.start() },
    ): ResearchSessionManager {
        val document = parseCanonicalJson(manifestJson()) as Map<*, *>
        val metadata = canonicalJson(document.filterKeys { it in listOf("enrollment_id", "study_id", "assignment", "agent_release") })
        val transport =
            object : BootstrapTransport {
                override fun prepare(enrollmentId: String, contextId: String) = BootstrapTransportResult.Success(metadata)

                override fun fetch(enrollmentId: String, contextId: String) = BootstrapTransportResult.Success(manifestJson())
            }
        val installer =
            object : PackagedAgentInstaller {
                override fun install(pin: String) =
                    PackagedAgentInstall.Ready(listOf(root.resolve("agent/code4me-agent").toString(), "--managed"), "a".repeat(64))

                override fun validate(ready: PackagedAgentInstall.Ready): String? = error("the activation's cancellation check must be passed")

                override fun validate(
                    ready: PackagedAgentInstall.Ready,
                    isCurrent: () -> Boolean,
                ): String? = validate(isCurrent)
            }
        val proxyPreflight =
            object : ProxyPreflight {
                override fun check(runtime: ResolvedProxyRuntime): ProxyPreflightResult = error("the activation's cancellation check must be passed")

                override fun check(
                    runtime: ResolvedProxyRuntime,
                    isCurrent: () -> Boolean,
                ): ProxyPreflightResult = preflight(runtime, isCurrent)
            }
        val resolved = runtime()
        val spoolRoot = root.resolve("spool")
        return if (executor == null) {
            ResearchSessionManager(
                projectKey = "parallel-preflight",
                transport = transport,
                compatibility = compatibility(),
                spoolProvider = { enrollmentId -> DurableSpool(spoolRoot.resolve(ResearchSessionManager.opaqueSpoolKey(enrollmentId))) },
                proxyRuntimeResolver = ProxyRuntimeResolver { ProxyRuntimeResolution.Resolved(resolved) },
                acpHostRegistration = AcpHostRegistration(registry),
                packagedAgentInstaller = installer,
                proxyPreflight = proxyPreflight,
                clock = { VALID_NOW.toEpochMilli() },
                instantClock = { VALID_NOW },
            )
        } else {
            ResearchSessionManager(
                projectKey = "parallel-preflight",
                transport = transport,
                compatibility = compatibility(),
                spoolProvider = { enrollmentId -> DurableSpool(spoolRoot.resolve(ResearchSessionManager.opaqueSpoolKey(enrollmentId))) },
                proxyRuntimeResolver = ProxyRuntimeResolver { ProxyRuntimeResolution.Resolved(resolved) },
                acpHostRegistration = AcpHostRegistration(registry),
                packagedAgentInstaller = installer,
                proxyPreflight = proxyPreflight,
                clock = { VALID_NOW.toEpochMilli() },
                instantClock = { VALID_NOW },
                preflightExecutor = executor,
            )
        }
    }
}
