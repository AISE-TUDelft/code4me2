package me.code4me.research.proxy

import me.code4me.services.agent.LockedFileRetry
import me.code4me.services.agent.ManagedRuntimeInstaller
import me.code4me.services.agent.StandInExecutable
import me.code4me.services.agent.WindowsLoadProbe
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * The research proxy is started once with `--help` before its ACP entry is written. The stand-in
 * proxies are POSIX shell scripts, or `.cmd` files on Windows, so every verdict that starts a real
 * process is exercised on the Windows CI runner too. A CreateProcess refusal cannot be produced
 * without a real Application Control policy, so that case injects the exception Java throws.
 */
class ProxyPreflightTest {
    private val proxyArgs = listOf("-I", "-B", "-X", "utf8", "-m", "telemetry_acp_proxy")

    @Test
    fun `a proxy that answers --help passes once and is not started again for the same bundle`() {
        val root = Files.createTempDirectory("preflight-pass")
        val proxy = StandInExecutable.expectingArgs(
            root, "telemetry-acp-proxy", proxyArgs + "--help", "usage: telemetry-acp-proxy [--compat-idempotent-initialize]",
        )
        var starts = 0
        val preflight = ProcessProxyPreflight(10_000) { argv -> starts++; ProcessBuilder(argv).redirectErrorStream(true).start() }
        val runtime = runtime(root, proxy, bundleDigest = "a".repeat(64))

        assertEquals(ProxyPreflightResult.Passed, preflight.check(runtime))
        assertEquals(ProxyPreflightResult.Passed, preflight.check(runtime))
        assertEquals(1, starts, "a passing bundle is checked once per IDE session")

        assertEquals(ProxyPreflightResult.Passed, preflight.check(runtime.copy(bundleDigest = "b".repeat(64))))
        assertEquals(2, starts, "another bundle is checked again")
    }

    @Test
    fun `a CreateProcess application control refusal gives the clear message`() {
        val root = Files.createTempDirectory("preflight-createprocess")
        val preflight =
            ProcessProxyPreflight(10_000, retryDelaysMs = emptyList()) { argv ->
                throw IOException(
                    "Cannot run program \"${argv.first()}\": CreateProcess error=4551, An Application Control policy has blocked this file",
                )
            }

        val verdict = preflight.check(runtime(root, root.resolve("telemetry-acp-proxy.exe")))

        assertEquals(ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED), verdict)
    }

    @Test
    fun `the proxy's own retry notice does not turn another failure into a block`() {
        // The proxy's import retry worked (it printed its one notice), then the start failed for
        // an unrelated reason: that is a failed start, not an Application Control block.
        val root = Files.createTempDirectory("preflight-notice-then-other")
        val notice = "${ProcessProxyPreflight.PROXY_RETRY_NOTICE_PREFIX} a module while importing pydantic_core; importing it again"
        val proxy = StandInExecutable.write(
            root, "telemetry-acp-proxy",
            posix = """
                echo '$notice' >&2
                echo 'usage: telemetry-acp-proxy: error: unrecognized arguments' >&2
                exit 2
            """,
            windows = """
                echo $notice 1>&2
                echo usage: telemetry-acp-proxy: error: unrecognized arguments 1>&2
                exit /b 2
            """,
        )

        val verdict = ProcessProxyPreflight(10_000, retryDelaysMs = emptyList()) { ProcessBuilder(it).redirectErrorStream(true).start() }.check(runtime(root, proxy))

        assertTrue(verdict is ProxyPreflightResult.Failed, verdict.toString())
    }

    @Test
    fun `a native module blocked inside the proxy gives the clear message`() {
        val root = Files.createTempDirectory("preflight-dll-blocked")
        val proxy = StandInExecutable.write(
            root, "telemetry-acp-proxy",
            posix = """
                echo 'Traceback (most recent call last):' >&2
                echo 'ImportError: DLL load failed while importing _pydantic_core: An Application Control policy has blocked this file.' >&2
                exit 1
            """,
            windows = """
                echo Traceback (most recent call last): 1>&2
                echo ImportError: DLL load failed while importing _pydantic_core: An Application Control policy has blocked this file. 1>&2
                exit /b 1
            """,
        )

        val verdict = ProcessProxyPreflight(10_000, retryDelaysMs = emptyList()) { ProcessBuilder(it).redirectErrorStream(true).start() }.check(runtime(root, proxy))

        assertTrue(verdict is ProxyPreflightResult.ApplicationControlBlocked, verdict.toString())
        assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, (verdict as ProxyPreflightResult.ApplicationControlBlocked).detail)
    }

    @Test
    fun `any other failure says the research proxy could not start and keeps the first output lines`() {
        val root = Files.createTempDirectory("preflight-broken")
        val proxy = StandInExecutable.write(
            root, "telemetry-acp-proxy",
            posix = """
                echo 'Traceback (most recent call last):' >&2
                echo "ModuleNotFoundError: No module named 'pydantic'" >&2
                exit 3
            """,
            windows = """
                echo Traceback (most recent call last): 1>&2
                echo ModuleNotFoundError: No module named 'pydantic' 1>&2
                exit /b 3
            """,
        )
        var starts = 0
        val preflight = ProcessProxyPreflight(10_000) { argv -> starts++; ProcessBuilder(argv).redirectErrorStream(true).start() }

        val verdict = preflight.check(runtime(root, proxy))

        assertTrue(verdict is ProxyPreflightResult.Failed, verdict.toString())
        val failed = verdict as ProxyPreflightResult.Failed
        assertTrue(failed.detail.startsWith(ProcessProxyPreflight.COULD_NOT_START), failed.detail)
        assertTrue(failed.detail.contains("exit code 3"), failed.detail)
        assertFalse(failed.timedOut)
        assertTrue(failed.output.contains("No module named 'pydantic'"), failed.output)
        assertFalse(failed.detail == ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)

        preflight.check(runtime(root, proxy))
        assertEquals(2, starts, "a failure is not cached: Prepare agent checks again")
    }

    @Test
    fun `a proxy that does not answer in time is stopped and reported as a timeout`() {
        val root = Files.createTempDirectory("preflight-hang")
        val proxy = StandInExecutable.write(
            root, "telemetry-acp-proxy",
            posix = """
                echo 'starting'
                sleep 30
            """,
            windows = """
                echo starting
                ping -n 30 127.0.0.1 >nul
            """,
        )
        val started = System.nanoTime()

        val verdict = ProcessProxyPreflight(1_500) { ProcessBuilder(it).redirectErrorStream(true).start() }.check(runtime(root, proxy))

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(verdict is ProxyPreflightResult.Failed && verdict.timedOut, verdict.toString())
        assertTrue(elapsedMs < 15_000, "the check must not wait for the hung proxy (took $elapsedMs ms)")
    }

    @Test
    fun `a cancelled preparation stops a running preflight promptly and nothing is cached`() {
        val root = Files.createTempDirectory("preflight-cancel")
        val proxy = StandInExecutable.write(
            root, "telemetry-acp-proxy",
            posix = """
                echo 'starting'
                sleep 30
            """,
            windows = """
                echo starting
                ping -n 30 127.0.0.1 >nul
            """,
        )
        val processes = mutableListOf<Process>()
        var startedAt: Long? = null
        val preflight =
            ProcessProxyPreflight(30_000) { argv ->
                startedAt = System.nanoTime()
                ProcessBuilder(argv).redirectErrorStream(true).start().also { processes += it }
            }
        // Prepare is cancelled (or the participant signs out) shortly after the proxy started.
        val isCurrent = { startedAt.let { it == null || System.nanoTime() - it < 300_000_000L } }
        val started = System.nanoTime()

        val verdict = preflight.check(runtime(root, proxy), isCurrent)

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(ProxyPreflightResult.Cancelled, verdict)
        assertTrue(elapsedMs < 10_000, "the check must stop soon after the cancellation, not at its timeout (took $elapsedMs ms)")
        assertFalse(processes.single().isAlive, "the proxy is stopped")

        // A cancelled check decided nothing: the next one starts the proxy again.
        startedAt = null
        assertEquals(ProxyPreflightResult.Cancelled, preflight.check(runtime(root, proxy), isCurrent))
        assertEquals(2, processes.size)
        processes.forEach { assertFalse(it.isAlive) }

        // Already cancelled before it starts: nothing is started.
        assertEquals(ProxyPreflightResult.Cancelled, preflight.check(runtime(root, proxy)) { false })
        assertEquals(2, processes.size)
    }

    @Test
    fun `a missing proxy executable is a start failure, not an application control block`() {
        val root = Files.createTempDirectory("preflight-missing")
        val verdict =
            ProcessProxyPreflight(10_000) { ProcessBuilder(it).redirectErrorStream(true).start() }
                .check(runtime(root, root.resolve("does-not-exist")))

        assertTrue(verdict is ProxyPreflightResult.Failed, verdict.toString())
        assertTrue((verdict as ProxyPreflightResult.Failed).detail.startsWith(ProcessProxyPreflight.COULD_NOT_START))
    }

    @Test
    fun `a development source runtime is not started`() {
        val root = Files.createTempDirectory("preflight-dev")
        val preflight = ProcessProxyPreflight(10_000) { error("a development runtime must not be started") }

        assertEquals(
            ProxyPreflightResult.Passed,
            preflight.check(runtime(root, root.resolve("run.py")).copy(development = true, selfContained = false)),
        )
    }

    /**
     * End to end on the build host: the staged plugin bundle is extracted through the real
     * resolver (cache, digests, executable bits) and the real proxy answers `--help`. Skipped
     * when the build staged no self-contained bundle for this host (a source-only dev build).
     */
    @Test
    fun `the staged host proxy bundle resolves and passes the real preflight`() {
        val manifest = javaClass.getResourceAsStream(PackagedProxyRuntimeResolver.MANIFEST_RESOURCE)?.use { it.readBytes() }
        Assumptions.assumeTrue(manifest != null, "no staged proxy manifest on the test classpath")
        val document = me.code4me.research.telemetry.parseCanonicalJsonObject(String(manifest!!, Charsets.UTF_8))
        val hostBundle =
            (document["platforms"] as List<*>).map { it as Map<*, *> }.firstOrNull {
                it["os"] == HostPlatform.os() && it["arch"] == HostPlatform.arch() && it["self_contained"] == true
            }
        Assumptions.assumeTrue(hostBundle != null, "no self-contained proxy bundle staged for this host")
        val cache = Files.createTempDirectory("preflight-staged-bundle")
        try {
            val resolved = PackagedProxyRuntimeResolver(explodedRoot = null, cacheRoot = cache).resolve()
            assertTrue(resolved is ProxyRuntimeResolution.Resolved, resolved.toString())
            val runtime = (resolved as ProxyRuntimeResolution.Resolved).runtime

            val preflight = ProcessProxyPreflight()
            val verdict = preflight.check(runtime)

            assertEquals(ProxyPreflightResult.Passed, verdict)

            // An undeclared file (here what Finder leaves behind) makes the cache untrusted: the
            // real bundle is extracted beside it, and that repair copy starts as well.
            Files.writeString(runtime.runtimeRoot.resolve(".DS_Store"), "finder")
            val repaired = PackagedProxyRuntimeResolver(explodedRoot = null, cacheRoot = cache).resolve()
            assertTrue(repaired is ProxyRuntimeResolution.Resolved, repaired.toString())
            val repairedRuntime = (repaired as ProxyRuntimeResolution.Resolved).runtime
            assertFalse(repairedRuntime.runtimeRoot == runtime.runtimeRoot, "the untrusted cache must not be used")
            assertTrue(Files.isRegularFile(Path.of(runtime.proxyArgv.first())), "the untrusted copy is left for a running proxy")
            assertEquals(ProxyPreflightResult.Passed, preflight.check(repairedRuntime))
        } finally {
            deleteBestEffort(cache)
        }
    }

    /**
     * A blocked module whose system text is localized (no "Application Control" words, no code)
     * is re-probed in the proxy's own interpreter, and the Win32 code decides. The `.pyd` lookup
     * and probe command are real; the probe's output is a stand-in, since only Windows has ctypes'
     * WinDLL and an Application Control policy.
     */
    @Test
    fun `a localized native-module block is re-probed and gives the clear message`() {
        val root = Files.createTempDirectory("preflight-localized-block")
        val proxy = localizedDllFailure(root)
        val module = root.resolve("lib/pydantic_core/_pydantic_core.cp313-win_amd64.pyd")
        Files.createDirectories(module.parent)
        Files.writeString(module, "extension")
        val probe = probeStandIn(root.resolve("probe"), "OSError: [WinError 4551] Dit bestand is geblokkeerd door een beleid")
        val probes = mutableListOf<List<String>>()
        // One start and one probe: the retries of a block are covered by the tests below.
        val preflight =
            ProcessProxyPreflight(10_000, windows = true, retryDelaysMs = emptyList()) { argv ->
                if (argv.last() == ProcessProxyPreflight.HELP_FLAG) {
                    ProcessBuilder(argv).redirectErrorStream(true).start()
                } else {
                    probes += argv
                    ProcessBuilder(probe.toString()).redirectErrorStream(true).start()
                }
            }

        val verdict = preflight.check(runtime(root, proxy))

        assertEquals(ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED), verdict)
        assertEquals(listOf(WindowsLoadProbe.argv(proxy.toString(), module)), probes, "the proxy's own interpreter loads that module file")
    }

    @Test
    fun `a localized load failure that is not application control names the module and the possible cause`() {
        val root = Files.createTempDirectory("preflight-localized-missing")
        val proxy = localizedDllFailure(root)
        Files.writeString(root.resolve("_pydantic_core.pyd"), "extension")
        val probe = probeStandIn(root.resolve("probe"), "OSError: [WinError 126] Kan opgegeven module niet vinden")
        val preflight =
            ProcessProxyPreflight(10_000, windows = true) { argv ->
                val command = if (argv.last() == ProcessProxyPreflight.HELP_FLAG) argv else listOf(probe.toString())
                ProcessBuilder(command).redirectErrorStream(true).start()
            }

        val verdict = preflight.check(runtime(root, proxy))

        assertTrue(verdict is ProxyPreflightResult.Failed, verdict.toString())
        val detail = (verdict as ProxyPreflightResult.Failed).detail
        assertTrue(detail.startsWith(ProcessProxyPreflight.COULD_NOT_START), detail)
        assertTrue(detail.contains("_pydantic_core") && detail.contains("Smart App Control"), detail)
        assertTrue(detail.contains("Prepare agent"), detail)
    }

    @Test
    fun `the load probe runs only on Windows and only for an interpreter-launched proxy`() {
        val root = Files.createTempDirectory("preflight-localized-posix")
        val proxy = localizedDllFailure(root)
        Files.writeString(root.resolve("_pydantic_core.pyd"), "extension")
        var probes = 0
        fun preflight(windows: Boolean) =
            ProcessProxyPreflight(10_000, windows = windows) { argv ->
                if (argv.last() != ProcessProxyPreflight.HELP_FLAG) probes++
                ProcessBuilder(argv).redirectErrorStream(true).start()
            }

        val posix = preflight(windows = false).check(runtime(root, proxy))
        assertTrue(posix is ProxyPreflightResult.Failed && !posix.detail.contains("Smart App Control"), posix.toString())

        // A PyInstaller proxy (no launch arguments) is not a Python interpreter: `-c` would reach its CLI.
        val frozen = ResolvedProxyRuntime(root, listOf(proxy.toString()), "d".repeat(64), bundleDigest = "e".repeat(64))
        val windowsFrozen =
            ProcessProxyPreflight(10_000, windows = true) { argv ->
                if (argv.last() != ProcessProxyPreflight.HELP_FLAG) probes++
                ProcessBuilder(argv).redirectErrorStream(true).start()
            }.check(frozen)
        assertTrue(windowsFrozen is ProxyPreflightResult.Failed, windowsFrozen.toString())
        assertEquals(0, probes)
    }

    /** A proxy that fails `--help` like CPython does on a Dutch Windows when a module is refused. */
    private fun localizedDllFailure(root: Path): Path =
        StandInExecutable.write(
            root, "telemetry-acp-proxy",
            posix = """
                echo 'Traceback (most recent call last):' >&2
                echo 'ImportError: DLL load failed while importing _pydantic_core: Dit bestand is geblokkeerd door een beleid voor toepassingsbeheer.' >&2
                exit 1
            """,
            windows = """
                echo Traceback (most recent call last): 1>&2
                echo ImportError: DLL load failed while importing _pydantic_core: Dit bestand is geblokkeerd door een beleid voor toepassingsbeheer. 1>&2
                exit /b 1
            """,
        )

    /** Stands in for `python -c "ctypes.WinDLL(...)"`: prints [line] (as Python's traceback ends) and exits 1. */
    private fun probeStandIn(
        dir: Path,
        line: String,
    ): Path =
        StandInExecutable.write(
            dir, "probe",
            posix = """
                echo '$line' >&2
                exit 1
            """,
            windows = """
                echo $line 1>&2
                exit /b 1
            """,
        )

    /**
     * Deletes a test cache without failing a passing test: on Windows a just-exited proxy's
     * DLLs, `.pyd` files and executable can stay locked for a moment (image unmapping, a
     * Defender scan), so each delete gets the bounded retry, and what is still locked is left.
     */
    private fun deleteBestEffort(root: Path) {
        runCatching {
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).toList() }.forEach { path ->
                runCatching { LockedFileRetry.run(LockedFileRetry.WINDOWS_DELAYS_MS) { Files.deleteIfExists(path) } }
            }
        }
    }

    /**
     * Smart App Control's first evaluation of a shipped native file can refuse it while a new
     * process loads it seconds later, so on Windows an Application Control verdict is retried.
     * The pauses go to [FakeTime], which also moves the preflight's clock: nothing really sleeps.
     */
    @Test
    fun `on Windows an application control block that lifts on a retry passes and is cached`() {
        val root = Files.createTempDirectory("preflight-retry-lifts")
        val proxy = StandInExecutable.expectingArgs(root, "telemetry-acp-proxy", proxyArgs + "--help", "usage: telemetry-acp-proxy")
        val blocked = blockedStandIn(root.resolve("blocked"))
        val time = FakeTime()
        var starts = 0
        val preflight =
            retrying(time) { argv ->
                val command = if (starts++ < 2) listOf(blocked.toString()) else argv
                ProcessBuilder(command).redirectErrorStream(true).start()
            }
        val runtime = runtime(root, proxy)

        assertEquals(ProxyPreflightResult.Passed, preflight.check(runtime))
        assertEquals(3, starts)
        assertEquals(listOf(2_000L, 4_000L), time.pausesMs)
        assertTrue(time.slicesMs.all { it <= ProcessProxyPreflight.CANCEL_POLL_MS }, "a pause polls for cancellation")

        assertEquals(ProxyPreflightResult.Passed, preflight.check(runtime))
        assertEquals(3, starts, "a pass after a retry is cached like any pass")
    }

    @Test
    fun `a lasting application control block is reported as before after retries at 2, 4 and 8 seconds`() {
        assertEquals(listOf(2_000L, 4_000L, 8_000L), ProcessProxyPreflight.APPLICATION_CONTROL_RETRY_DELAYS_MS)
        val root = Files.createTempDirectory("preflight-retry-lasting")
        val blocked = blockedStandIn(root)
        val time = FakeTime()
        var starts = 0
        val preflight = retrying(time) { starts++; ProcessBuilder(blocked.toString()).redirectErrorStream(true).start() }

        val verdict = preflight.check(runtime(root, blocked))

        assertEquals(ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED), verdict)
        assertEquals(4, starts)
        assertEquals(listOf(2_000L, 4_000L, 8_000L), time.pausesMs)

        preflight.check(runtime(root, blocked))
        assertEquals(8, starts, "a block is not cached: Prepare agent checks again")
    }

    @Test
    fun `a CreateProcess application control refusal is retried too`() {
        val root = Files.createTempDirectory("preflight-retry-createprocess")
        val proxy = StandInExecutable.expectingArgs(root, "telemetry-acp-proxy", proxyArgs + "--help", "usage: telemetry-acp-proxy")
        val time = FakeTime()
        var starts = 0
        val preflight =
            retrying(time) { argv ->
                if (starts++ == 0) {
                    throw IOException("Cannot run program \"${argv.first()}\": CreateProcess error=4551, An Application Control policy has blocked this file")
                }
                ProcessBuilder(argv).redirectErrorStream(true).start()
            }

        assertEquals(ProxyPreflightResult.Passed, preflight.check(runtime(root, proxy)))
        assertEquals(2, starts)
        assertEquals(listOf(2_000L), time.pausesMs)
    }

    @Test
    fun `a failure that is not application control is not retried`() {
        val root = Files.createTempDirectory("preflight-retry-other")
        val broken = brokenStandIn(root)
        val time = FakeTime()
        var starts = 0
        val preflight = retrying(time) { argv -> starts++; ProcessBuilder(argv).redirectErrorStream(true).start() }

        val verdict = preflight.check(runtime(root, broken))

        assertTrue(verdict is ProxyPreflightResult.Failed && verdict.detail.startsWith(ProcessProxyPreflight.COULD_NOT_START), verdict.toString())
        assertEquals(1, starts)
        assertEquals(emptyList<Long>(), time.slicesMs)
    }

    @Test
    fun `a retry that fails otherwise leaves the application control block`() {
        val root = Files.createTempDirectory("preflight-retry-then-broken")
        val blocked = blockedStandIn(root.resolve("blocked"))
        val broken = brokenStandIn(root)
        val time = FakeTime()
        var starts = 0
        val preflight =
            retrying(time) {
                val command = if (starts++ == 0) blocked else broken
                ProcessBuilder(command.toString()).redirectErrorStream(true).start()
            }

        val verdict = preflight.check(runtime(root, broken))

        assertEquals(ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED), verdict)
        assertEquals(2, starts)
        assertEquals(listOf(2_000L), time.pausesMs)
    }

    @Test
    fun `the retries end within the preflight's bound`() {
        val root = Files.createTempDirectory("preflight-retry-bound")
        val blocked = blockedStandIn(root)
        val block = ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)

        // The first start took 54 of the 60 s: a 2 s pause and a start no longer fit.
        val late = FakeTime()
        var lateStarts = 0
        val lateVerdict =
            retrying(late) {
                lateStarts++
                late.advance(54_000)
                ProcessBuilder(blocked.toString()).redirectErrorStream(true).start()
            }.check(runtime(root, blocked))
        assertEquals(block, lateVerdict)
        assertEquals(1, lateStarts)
        assertEquals(emptyList<Long>(), late.slicesMs)

        // Every start takes 15 s (the proxy's own import retries): two retries fit, the third does not.
        val slow = FakeTime()
        var slowStarts = 0
        val startedAt = slow.clockMs()
        val slowVerdict =
            retrying(slow) {
                slowStarts++
                slow.advance(15_000)
                ProcessBuilder(blocked.toString()).redirectErrorStream(true).start()
            }.check(runtime(root, blocked))
        assertEquals(block, slowVerdict)
        assertEquals(3, slowStarts)
        assertEquals(listOf(2_000L, 4_000L), slow.pausesMs)
        assertTrue(slow.clockMs() - startedAt <= 60_000L, "took ${slow.clockMs() - startedAt} ms of the 60 s bound")
    }

    @Test
    fun `a cancelled preparation stops a retry pause promptly and nothing is cached`() {
        val root = Files.createTempDirectory("preflight-retry-cancel")
        val blocked = blockedStandIn(root)
        val time = FakeTime()
        var starts = 0
        val preflight = retrying(time) { starts++; ProcessBuilder(blocked.toString()).redirectErrorStream(true).start() }

        // Prepare is cancelled during the first pause.
        val verdict = preflight.check(runtime(root, blocked)) { time.slicesMs.isEmpty() }

        assertEquals(ProxyPreflightResult.Cancelled, verdict)
        assertEquals(1, starts)
        assertEquals(listOf(ProcessProxyPreflight.CANCEL_POLL_MS), time.slicesMs, "it stopped after one poll, not after the 2 s pause")

        preflight.check(runtime(root, blocked))
        assertEquals(5, starts, "a cancelled check decided nothing: the next one starts the proxy again")
    }

    @Test
    fun `off Windows an application control verdict is not retried`() {
        val root = Files.createTempDirectory("preflight-retry-posix")
        val blocked = blockedStandIn(root)
        val time = FakeTime()
        var starts = 0
        val preflight =
            ProcessProxyPreflight(60_000, windows = false, clockMs = time::clockMs, sleep = time::sleep) {
                starts++
                ProcessBuilder(blocked.toString()).redirectErrorStream(true).start()
            }

        val verdict = preflight.check(runtime(root, blocked))

        assertEquals(ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED), verdict)
        assertEquals(1, starts)
        assertEquals(emptyList<Long>(), time.slicesMs)
    }

    /**
     * Smart App Control's first cloud lookup of a native file it has not seen can take about
     * 10 s, so a first start can outlast the bound while the next one, with the verdicts cached,
     * is fast. A timeout is not retried here; on Windows its message says to wait and prepare again.
     */
    @Test
    fun `on Windows a preflight timeout says to wait and prepare again, and is not retried`() {
        val root = Files.createTempDirectory("preflight-slow-windows")
        val proxy = hangingStandIn(root)
        var starts = 0
        val preflight = ProcessProxyPreflight(1_000, windows = true) { argv -> starts++; ProcessBuilder(argv).redirectErrorStream(true).start() }

        val verdict = preflight.check(runtime(root, proxy))

        assertTrue(verdict is ProxyPreflightResult.Failed && verdict.timedOut, verdict.toString())
        val detail = (verdict as ProxyPreflightResult.Failed).detail
        assertTrue(detail.startsWith("${ProcessProxyPreflight.COULD_NOT_START}: it did not answer within 1 seconds."), detail)
        assertTrue(detail.contains("wait a minute, then choose Prepare agent again"), detail)
        assertFalse(detail.contains("Repair") || detail.contains("reinstall"), detail)
        assertEquals(1, starts)
    }

    @Test
    fun `off Windows a preflight timeout keeps its message`() {
        val root = Files.createTempDirectory("preflight-slow-posix")
        val proxy = hangingStandIn(root)
        var starts = 0
        val preflight = ProcessProxyPreflight(1_000, windows = false) { argv -> starts++; ProcessBuilder(argv).redirectErrorStream(true).start() }

        val verdict = preflight.check(runtime(root, proxy))

        assertTrue(verdict is ProxyPreflightResult.Failed && verdict.timedOut, verdict.toString())
        assertEquals(
            "${ProcessProxyPreflight.COULD_NOT_START}: it did not answer within 1 seconds. Details are in idea.log. " +
                "Choose Prepare agent to retry; if it keeps failing, contact the research team.",
            (verdict as ProxyPreflightResult.Failed).detail,
        )
        assertEquals(1, starts)
    }

    /** A proxy that hangs on every start, until it is stopped. */
    private fun hangingStandIn(dir: Path): Path =
        StandInExecutable.write(
            dir, "telemetry-acp-proxy",
            posix = """
                echo 'starting'
                sleep 30
            """,
            windows = """
                echo starting
                ping -n 30 127.0.0.1 >nul
            """,
        )

    /** A Windows preflight (default retry delays) whose clock and pauses are [time]'s. */
    private fun retrying(
        time: FakeTime,
        start: (List<String>) -> Process,
    ): ProcessProxyPreflight =
        ProcessProxyPreflight(60_000, windows = true, clockMs = time::clockMs, sleep = time::sleep) { argv ->
            time.started()
            start(argv)
        }

    /**
     * The real clock plus every recorded pause, so the preflight's bound sees the time it
     * "slept" without anyone waiting. [pausesMs] holds each pause (its [CANCEL_POLL_MS] slices
     * summed), closed by the next start.
     */
    private class FakeTime {
        private var offsetMs = 0L
        private var pausingMs = 0L
        val slicesMs = mutableListOf<Long>()
        val pausesMs = mutableListOf<Long>()

        fun clockMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) + offsetMs

        fun sleep(ms: Long) {
            slicesMs += ms
            pausingMs += ms
            offsetMs += ms
        }

        /** Time that passes inside a start, without a pause. */
        fun advance(ms: Long) {
            offsetMs += ms
        }

        fun started() {
            if (pausingMs > 0) pausesMs += pausingMs
            pausingMs = 0
        }
    }

    /** A proxy that fails `--help` because Application Control refused its native module. */
    private fun blockedStandIn(dir: Path): Path =
        StandInExecutable.write(
            dir, "telemetry-acp-proxy",
            posix = """
                echo 'ImportError: DLL load failed while importing _pydantic_core: An Application Control policy has blocked this file.' >&2
                exit 1
            """,
            windows = """
                echo ImportError: DLL load failed while importing _pydantic_core: An Application Control policy has blocked this file. 1>&2
                exit /b 1
            """,
        )

    /** A proxy that fails `--help` for a reason that is not Application Control. */
    private fun brokenStandIn(dir: Path): Path =
        StandInExecutable.write(
            dir, "telemetry-acp-proxy",
            posix = """
                echo "ModuleNotFoundError: No module named 'pydantic'" >&2
                exit 3
            """,
            windows = """
                echo ModuleNotFoundError: No module named 'pydantic' 1>&2
                exit /b 3
            """,
        )

    @Test
    fun `a cold Windows start gets a longer timeout`() {
        assertEquals(60_000L, ProcessProxyPreflight.defaultTimeoutMs(windows = true))
        assertEquals(30_000L, ProcessProxyPreflight.defaultTimeoutMs(windows = false))
    }

    private fun runtime(
        root: Path,
        proxy: Path,
        bundleDigest: String? = "c".repeat(64),
    ): ResolvedProxyRuntime =
        ResolvedProxyRuntime(
            runtimeRoot = root,
            proxyArgv = listOf(proxy.toString()) + proxyArgs,
            proxyDigest = "d".repeat(64),
            bundleDigest = bundleDigest,
        )
}
