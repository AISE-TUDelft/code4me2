package me.code4me.research.proxy

import com.intellij.openapi.diagnostic.Logger
import me.code4me.services.agent.BoundedOutput
import me.code4me.services.agent.ManagedRuntimeInstaller
import me.code4me.services.agent.WindowsLoadProbe
import me.code4me.services.agent.destroyProcessTree
import me.code4me.services.agent.firstLines
import me.code4me.services.agent.isWindowsHost
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** The verdict of starting the resolved research proxy once, with `--help`, before it is registered. */
sealed interface ProxyPreflightResult {
    data object Passed : ProxyPreflightResult

    /**
     * Windows Application Control (Smart App Control or an organisation's policy) refused
     * the proxy or a module it loads. [detail] is [ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED].
     */
    data class ApplicationControlBlocked(val detail: String) : ProxyPreflightResult

    /**
     * The proxy did not start, exited with an error, or did not answer in time ([timedOut]).
     * [detail] is participant-facing; [output] holds the first lines the proxy printed.
     */
    data class Failed(
        val detail: String,
        val output: String = "",
        val timedOut: Boolean = false,
    ) : ProxyPreflightResult
}

/**
 * Starts the resolved proxy before its ACP entry is registered, so a proxy that cannot run
 * (Smart App Control, a missing DLL, a broken bundle) is reported at Prepare time instead of as
 * a generic AI Assistant start failure.
 */
fun interface ProxyPreflight {
    fun check(runtime: ResolvedProxyRuntime): ProxyPreflightResult

    companion object {
        /** One instance per IDE process, so a passing bundle is started only once per session. */
        val PRODUCTION: ProxyPreflight = ProcessProxyPreflight()
    }
}

/**
 * Runs `proxyArgv + --help` with stdin closed and stdout/stderr drained.
 *
 * - A CreateProcess error 4551 or 4556–4559, or output that reports an Application Control block,
 *   gives [ProxyPreflightResult.ApplicationControlBlocked] with the existing clear message.
 * - On Windows, a `DLL load failed while importing <module>` whose (localized) system text names
 *   no code is re-probed: the proxy's own interpreter loads that module file through `ctypes`
 *   ([WindowsLoadProbe]) and an Application Control code gives the same clear message. When the
 *   probe cannot tell, the failure says which module Windows could not load and that Smart App
 *   Control may be the cause.
 * - Any other start failure, a non-zero exit or a timeout gives [ProxyPreflightResult.Failed];
 *   the first lines of output go to idea.log.
 * - A passing verdict is cached per bundle digest and runtime root; failures are not cached, so
 *   Prepare agent re-checks after the participant or their IT changed something.
 * - A development (source) runtime is not checked: it has no packaged bundle.
 *
 * @param timeoutMs how long a cold start may take: 60 s on Windows (Defender and the Smart App
 * Control cloud lookup on first run), 30 s elsewhere.
 * @param windows whether a failed native-module load is re-probed for its Win32 code.
 * @param start starts the process (stderr merged into stdout); tests inject failures here.
 */
class ProcessProxyPreflight internal constructor(
    private val timeoutMs: Long,
    private val windows: Boolean = isWindowsHost(),
    private val start: (List<String>) -> Process,
) : ProxyPreflight {
    constructor() : this(defaultTimeoutMs(isWindowsHost()), isWindowsHost(), { argv -> ProcessBuilder(argv).redirectErrorStream(true).start() })

    private val passed = ConcurrentHashMap.newKeySet<String>()

    override fun check(runtime: ResolvedProxyRuntime): ProxyPreflightResult {
        if (runtime.development || runtime.proxyArgv.isEmpty()) return ProxyPreflightResult.Passed
        val key = cacheKey(runtime)
        if (key in passed) return ProxyPreflightResult.Passed
        val verdict = run(runtime)
        when (verdict) {
            ProxyPreflightResult.Passed -> passed += key
            is ProxyPreflightResult.ApplicationControlBlocked ->
                log.warn("Windows Application Control blocked the research proxy at ${runtime.proxyArgv.first()}")
            is ProxyPreflightResult.Failed ->
                log.warn(
                    "Research proxy preflight failed (${verdict.detail}) for ${runtime.proxyArgv.first()}" +
                        if (verdict.output.isBlank()) "" else "; first lines of its output:\n${verdict.output}",
                )
        }
        return verdict
    }

    private fun run(runtime: ResolvedProxyRuntime): ProxyPreflightResult {
        val process =
            try {
                start(runtime.proxyArgv + HELP_FLAG)
            } catch (exception: Exception) {
                log.warn("The research proxy could not be started", exception)
                return if (ManagedRuntimeInstaller.isApplicationControlBlock(exception)) {
                    ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                } else {
                    ProxyPreflightResult.Failed(
                        "$COULD_NOT_START (${exception.message ?: "unknown error"}). $NEXT_STEP",
                    )
                }
            }
        runCatching { process.outputStream.close() }
        val output = BoundedOutput(process.inputStream, name = "code4me-proxy-preflight")
        val finished =
            try {
                process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                destroyProcessTree(process)
                Thread.currentThread().interrupt()
                return ProxyPreflightResult.Failed("$COULD_NOT_START (interrupted). $NEXT_STEP")
            }
        if (!finished) {
            destroyProcessTree(process)
            return ProxyPreflightResult.Failed(
                "$COULD_NOT_START: it did not answer within ${timeoutMs / 1000} seconds. $NEXT_STEP",
                firstLines(output.text(waitMs = 500)),
                timedOut = true,
            )
        }
        val text = output.text()
        val exitCode = process.exitValue()
        if (exitCode == 0) return ProxyPreflightResult.Passed
        if (ManagedRuntimeInstaller.isApplicationControlText(text)) {
            return ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
        }
        val module = if (windows) WindowsLoadProbe.failedModule(text) else null
        if (module != null) {
            if (isBlockedModule(runtime, module, text)) {
                return ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
            }
            return ProxyPreflightResult.Failed(
                "$COULD_NOT_START (exit code $exitCode): Windows could not load its module $module. If Smart App " +
                    "Control or an application control policy is on, it may have blocked that file. $NEXT_STEP",
                firstLines(text),
            )
        }
        return ProxyPreflightResult.Failed("$COULD_NOT_START (exit code $exitCode). $NEXT_STEP", firstLines(text))
    }

    /**
     * Whether Application Control refused [module]: the code CPython printed, else the code the
     * proxy's own interpreter reports when it loads each candidate file through `ctypes`. A
     * runtime without launch arguments (a PyInstaller proxy) is not a Python interpreter and is
     * not probed.
     */
    private fun isBlockedModule(
        runtime: ResolvedProxyRuntime,
        module: String,
        text: String,
    ): Boolean {
        WindowsLoadProbe.printedCode(text)?.let { return ManagedRuntimeInstaller.isApplicationControlError(it) }
        if (runtime.proxyArgv.size < 2) return false
        val interpreter = runtime.proxyArgv.first()
        val candidates =
            try {
                WindowsLoadProbe.candidates(Path.of(interpreter).toAbsolutePath().parent ?: runtime.runtimeRoot, module)
            } catch (exception: Exception) {
                log.warn("Could not look for the research proxy module $module", exception)
                emptyList()
            }
        return candidates.any { file ->
            val code = probe(WindowsLoadProbe.argv(interpreter, file))
            log.info("Research proxy load probe of $file: ${code?.let { "Win32 error $it" } ?: "no error code"}")
            ManagedRuntimeInstaller.isApplicationControlError(code)
        }
    }

    /** Runs one load probe; the `[WinError <code>]` it printed, or `null`. */
    private fun probe(argv: List<String>): Int? {
        val process =
            try {
                start(argv)
            } catch (exception: Exception) {
                log.warn("The research proxy load probe could not be started", exception)
                return null
            }
        runCatching { process.outputStream.close() }
        val output = BoundedOutput(process.inputStream, name = "code4me-proxy-load-probe")
        val finished =
            try {
                process.waitFor(PROBE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                destroyProcessTree(process)
                Thread.currentThread().interrupt()
                return null
            }
        if (!finished) {
            destroyProcessTree(process)
            return null
        }
        return WindowsLoadProbe.probedCode(output.text())
    }

    private fun cacheKey(runtime: ResolvedProxyRuntime): String =
        listOf(runtime.bundleDigest ?: runtime.proxyDigest, runtime.runtimeRoot.toString(), runtime.proxyArgv.joinToString("\u0000"))
            .joinToString("|")

    companion object {
        const val HELP_FLAG: String = "--help"

        /** The start of every non-Application-Control failure detail. */
        const val COULD_NOT_START: String = "The Code4Me research proxy could not start"

        private const val NEXT_STEP: String =
            "Details are in idea.log. Choose Prepare agent to retry; if it keeps failing, contact the research team."

        private val log = Logger.getInstance(ProcessProxyPreflight::class.java)

        internal fun defaultTimeoutMs(windows: Boolean): Long = if (windows) 60_000L else 30_000L

        /** The interpreter already ran once, so a probe of one file is quick. */
        private const val PROBE_TIMEOUT_MS: Long = 20_000L
    }
}
