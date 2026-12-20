package me.code4me.research.session

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.VALID_ARTIFACT_DIGEST
import me.code4me.research.bootstrap.VALID_NOW
import me.code4me.research.bootstrap.compatibility
import me.code4me.research.bootstrap.manifestJson
import me.code4me.research.ide.IdeActivitySignal
import me.code4me.research.ide.IdeActivitySource
import me.code4me.research.ide.IntellijIdeActivitySource
import me.code4me.research.proxy.AcpHostRegistration
import me.code4me.research.proxy.PackagedAgentInstall
import me.code4me.research.proxy.PackagedAgentInstaller
import me.code4me.research.proxy.ProxyRuntimeResolution
import me.code4me.research.proxy.ProxyRuntimeResolver
import me.code4me.research.proxy.ResolvedProxyRuntime
import me.code4me.research.spool.DurableSpool
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Issue 15, repair round 2: the participant-visible local telemetry loss read from the proxies'
 * status documents. The status bar reads it on the EDT every few seconds, so the read must never
 * touch the disk on the caller's thread; the per-proxy directory must stay bounded; and per-proxy
 * documents count even when the shared document is missing.
 */
class ResearchProxyStatusTest {
    private lateinit var root: Path
    private lateinit var registry: Path

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("proxy-status")
        registry = root.resolve("acp.json")
    }

    /** A project-scoped IDE activity source the test drives. */
    private class PushedIdeSource : IdeActivitySource {
        private var callback: ((IdeActivitySignal) -> Unit)? = null

        override fun onActivity(callback: (IdeActivitySignal) -> Unit) {
            val first = this.callback == null
            this.callback = callback
            // Like the real source: the open project is reported when it is first observed.
            if (first) runCatching { callback(IdeActivitySignal(IntellijIdeActivitySource.PROJECT_OPENED, "proxy-status")) }
        }

        fun push() {
            callback?.let { runCatching { it(IdeActivitySignal(kind = "opened", projectKey = "proxy-status", metadata = mapOf("file_extension" to "kt"))) } }
        }
    }

    private fun activatedManager(
        source: IdeActivitySource? = null,
        spoolDirectory: Path? = null,
    ): Pair<ResearchSessionManager, Path> {
        val proxyExecutable = root.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val runtime = ResolvedProxyRuntime(root.resolve("runtime"), listOf(proxyExecutable.toString(), "--stdio"), "ab".repeat(32))
        val manager =
            ResearchSessionManager(
                projectKey = "proxy-status",
                transport = BootstrapTransport { _, _ -> BootstrapTransportResult.Success(manifestJson()) },
                compatibility = compatibility(),
                spoolProvider = { key -> DurableSpool(spoolDirectory ?: root.resolve(ResearchSessionManager.opaqueSpoolKey(key))) },
                source = source,
                proxyRuntimeResolver = ProxyRuntimeResolver { ProxyRuntimeResolution.Resolved(runtime) },
                acpHostRegistration = AcpHostRegistration(registry),
                packagedAgentInstaller =
                    PackagedAgentInstaller {
                        PackagedAgentInstall.Ready(listOf(root.resolve("runtime/agents/code4me-agent").toString()), VALID_ARTIFACT_DIGEST)
                    },
                capabilityFilePathProvider = { root.resolve("capability.txt") },
                clock = { VALID_NOW.toEpochMilli() },
                instantClock = { VALID_NOW },
            )
        val result = manager.activate("enrollment-1")
        assertTrue(result is ResearchActivationResult.Activated, "$result")
        val args =
            Json.parseToJsonElement(Files.readString(registry)).jsonObject.getValue("agent_servers").jsonObject
                .getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        val statusFile = Path.of(args[args.indexOf(AcpHostRegistration.STATUS_FILE_FLAG) + 1])
        return manager to statusFile
    }

    private fun sidecars(statusFile: Path): Path = statusFile.resolveSibling(statusFile.fileName.toString() + ".d")

    private fun document(
        path: Path,
        dropped: Int,
        pid: Long? = null,
    ) {
        Files.createDirectories(path.parent)
        val pidField = pid?.let { ",\"pid\":$it" }.orEmpty()
        Files.writeString(path, """{"dropped":$dropped,"dropped_error":$dropped,"dropped_full":0,"dropped_shutdown":0,"healthy":${dropped == 0}$pidField}""")
    }

    private fun eventually(
        manager: ResearchSessionManager,
        expected: Int?,
    ): Int? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var seen = manager.state().droppedTelemetryCount
        while (seen != expected && System.nanoTime() < deadline) {
            Thread.sleep(20)
            seen = manager.state().droppedTelemetryCount
        }
        return seen
    }

    @Test
    fun `the loss is never read from disk on the caller's thread (the EDT)`() {
        val (manager, statusFile) = activatedManager()
        // A status document whose read blocks (a FIFO with no writer): only a read on the
        // caller's thread can hang the caller.
        Files.deleteIfExists(statusFile)
        val made = runCatching { ProcessBuilder("mkfifo", statusFile.toString()).start().waitFor(5, TimeUnit.SECONDS) }.getOrDefault(false)
        assumeTrue(made && Files.exists(statusFile), "mkfifo is not available here")
        try {
            val state = AtomicReference<ParticipantStudyStateV1>()
            val caller = Thread { state.set(manager.state()) }.apply { start() }
            caller.join(1_000)
            assertFalse(caller.isAlive, "state() read the status document on the caller's thread and hung")
        } finally {
            // Release a reader still waiting on the FIFO.
            runCatching { Thread { runCatching { Files.writeString(statusFile, "{}") } }.apply { isDaemon = true; start() } }
            manager.stop()
        }
    }

    @Test
    fun `per-proxy documents count even when the shared document is missing`() {
        val (manager, statusFile) = activatedManager()
        Files.deleteIfExists(statusFile)
        document(sidecars(statusFile).resolve("a.json"), 3)

        assertEquals(3, eventually(manager, 3))
        manager.stop()
    }

    @Test
    fun `an IDE event the spool could not store is a definite count in ide json, beside the proxies' loss`() {
        val source = PushedIdeSource()
        val spoolDirectory = root.resolve("ide-loss-spool")
        val (manager, statusFile) = activatedManager(source, spoolDirectory)
        document(sidecars(statusFile).resolve("a.json"), 2)
        assertEquals(2, eventually(manager, 2))

        assertTrue(DurableSpool.deleteDirectory(spoolDirectory))
        source.push()

        assertEquals(3, eventually(manager, 3), "the proxies' 2 plus the IDE event that could not be stored")
        val ide = sidecars(statusFile).resolve(ProxyDeliveryStatus.IDE)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!Files.exists(ide) && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(Files.readString(ide).contains("\"dropped\":1"), Files.readString(ide))
        manager.stop()
    }

    @Test
    fun `documents of proxies that ended are folded, and one that ended without loss is removed`() {
        val (manager, statusFile) = activatedManager()
        // Portable (the Windows CI job has no `true`): the running JVM's own `java -version`.
        val ended = ProxyDeliveryStatusTest.endedProcessId()
        val directory = sidecars(statusFile)
        document(directory.resolve("ended-with-loss.json"), 2, pid = ended)
        document(directory.resolve("ended-clean.json"), 0, pid = ended)
        document(directory.resolve("running.json"), 1, pid = ProcessHandle.current().pid())

        assertEquals(3, eventually(manager, 3))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        fun names() = Files.list(directory).use { entries -> entries.map { it.fileName.toString() }.filter { it.endsWith(".json") }.sorted().toList() }
        while (names() != listOf("folded.json", "running.json") && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(listOf("folded.json", "running.json"), names(), "the directory keeps only running proxies and one folded total")
        assertEquals(3, ResearchSessionManager.droppedTelemetryCount(statusFile))
        manager.stop()
    }
}
