package me.code4me.research.proxy

import com.intellij.openapi.diagnostic.Logger
import me.code4me.services.agent.ApplicationControl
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

    /** The preparation was cancelled (or the session stopped) while the check ran; nothing was decided. */
    data object Cancelled : ProxyPreflightResult
}

/**
 * Starts the resolved proxy before its ACP entry is registered, so a proxy that cannot run
 * (Smart App Control, a missing DLL, a broken bundle) is reported at Prepare time instead of as
 * a generic AI Assistant start failure.
 */
fun interface ProxyPreflight {
    fun check(runtime: ResolvedProxyRuntime): ProxyPreflightResult

    /**
     * [check], stopping early with [ProxyPreflightResult.Cancelled] once [isCurrent] turns false
     * (Prepare cancelled, sign-out, the session stopped). By default the check runs to the end.
     */
    fun check(
        runtime: ResolvedProxyRuntime,
        isCurrent: () -> Boolean,
    ): ProxyPreflightResult = check(runtime)

    companion object {
        /**
         * One instance per IDE process, so a passing bundle is started only once per session.
         * Lazy: initializing [ProcessProxyPreflight] initializes this interface (it has a default
         * method), which must not construct a [ProcessProxyPreflight] while that is in progress.
         */
        val PRODUCTION: ProxyPreflight by lazy { ProcessProxyPreflight() }
    }
}

/**
 * Runs `proxyArgv + --help` with stdin closed and stdout/stderr drained.
 *
 * - A CreateProcess Application Control error ([ApplicationControl.ERRORS]), or output that reports
 *   an Application Control block, gives [ProxyPreflightResult.ApplicationControlBlocked] with the
 *   existing clear message.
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
 * - With an `isCurrent` check, the waits poll it every [CANCEL_POLL_MS]: once it turns false the
 *   proxy (or load probe) and its children are stopped and the verdict is
 *   [ProxyPreflightResult.Cancelled], which is not cached.
 * - On Windows an Application Control verdict, and only that, is retried: Smart App Control's
 *   first evaluation of a shipped native file can refuse it while a new process loads the same
 *   file seconds later (code4me2-server Windows chain run 48436407464). The proxy is started
 *   again after each pause in [retryDelaysMs] (2, 4 and 8 s), all within [timeoutMs] of the first
 *   start; a pause polls `isCurrent` like the other waits. A retry can only turn the block into a
 *   pass (logged with how long it took, and cached) or a cancellation: when the block persists,
 *   a retry fails otherwise or no time is left, the first verdict is reported as before.
 * - A timeout is not retried here. On Windows its message says that the first start after
 *   installing can be slow while Windows checks the files, and to choose Prepare agent again
 *   after a minute: Smart App Control can spend about 10 s on its cloud lookup of each native
 *   file it has not seen, and the next start finds the verdicts cached.
 *
 * @param timeoutMs how long a cold start may take: 60 s on Windows (Defender and the Smart App
 * Control cloud lookup on first run), 30 s elsewhere. Retries end within this bound too.
 * @param windows whether a failed native-module load is re-probed for its Win32 code, and a
 * timeout names a slow first start.
 * @param retryDelaysMs the pauses before each new start after an Application Control verdict;
 * none off Windows.
 * @param clockMs a monotonic clock in milliseconds, for the retries' bound.
 * @param sleep pauses the calling thread; tests record the pauses instead.
 * @param start starts the process (stderr merged into stdout); tests inject failures here.
 */
class ProcessProxyPreflight internal constructor(
    private val timeoutMs: Long,
    private val windows: Boolean = isWindowsHost(),
    private val retryDelaysMs: List<Long> = if (windows) APPLICATION_CONTROL_RETRY_DELAYS_MS else emptyList(),
    private val clockMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val start: (List<String>) -> Process,
) : ProxyPreflight {
    constructor() : this(
        timeoutMs = defaultTimeoutMs(isWindowsHost()),
        windows = isWindowsHost(),
        start = { argv -> ProcessBuilder(argv).redirectErrorStream(true).start() },
    )

    private val passed = ConcurrentHashMap.newKeySet<String>()

    override fun check(runtime: ResolvedProxyRuntime): ProxyPreflightResult = check(runtime) { true }

    override fun check(
        runtime: ResolvedProxyRuntime,
        isCurrent: () -> Boolean,
    ): ProxyPreflightResult {
        if (runtime.development || runtime.proxyArgv.isEmpty()) return ProxyPreflightResult.Passed
        val key = cacheKey(runtime)
        if (key in passed) return ProxyPreflightResult.Passed
        val verdict = run(runtime, isCurrent)
        when (verdict) {
            ProxyPreflightResult.Passed -> passed += key
            ProxyPreflightResult.Cancelled ->
                log.info("Research proxy preflight cancelled for ${runtime.proxyArgv.first()}")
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

    /** The first start, then the retries of an Application Control verdict (see the class comment). */
    private fun run(
        runtime: ResolvedProxyRuntime,
        isCurrent: () -> Boolean,
    ): ProxyPreflightResult {
        val startedAt = clockMs()
        val first = attempt(runtime, isCurrent, timeoutMs) { PROBE_TIMEOUT_MS }
        if (first !is ProxyPreflightResult.ApplicationControlBlocked) return first
        val deadline = startedAt + timeoutMs
        val proxy = runtime.proxyArgv.first()
        for ((index, pauseMs) in retryDelaysMs.withIndex()) {
            val retry = "retry ${index + 1} of ${retryDelaysMs.size}"
            if (deadline - clockMs() < pauseMs + MIN_RETRY_START_MS) {
                log.info(
                    "Research proxy preflight: no $retry after Windows Application Control refused $proxy; " +
                        "its ${timeoutMs / 1000} s bound is nearly spent",
                )
                break
            }
            log.info("Windows Application Control refused the research proxy at $proxy; $retry in ${pauseMs / 1000.0} s")
            when (pause(pauseMs, isCurrent)) {
                Pause.CANCELLED -> return ProxyPreflightResult.Cancelled
                Pause.INTERRUPTED -> return first
                Pause.DONE -> Unit
            }
            val again = attempt(runtime, isCurrent, deadline - clockMs()) { minOf(PROBE_TIMEOUT_MS, deadline - clockMs()) }
            when (again) {
                ProxyPreflightResult.Passed -> {
                    log.info(
                        "Research proxy preflight passed on $retry, ${clockMs() - startedAt} ms after the first start, " +
                            "after Windows Application Control had refused $proxy",
                    )
                    return again
                }
                ProxyPreflightResult.Cancelled -> return again
                is ProxyPreflightResult.ApplicationControlBlocked -> Unit
                is ProxyPreflightResult.Failed -> {
                    log.info(
                        "Research proxy preflight $retry failed otherwise (${again.detail}); " +
                            "the Application Control block stands" +
                            if (again.output.isBlank()) "" else "; first lines of its output:\n${again.output}",
                    )
                    break
                }
            }
        }
        return first
    }

    /** Waits [pauseMs] in [CANCEL_POLL_MS] slices, so a cancelled preparation stops waiting promptly. */
    private fun pause(
        pauseMs: Long,
        isCurrent: () -> Boolean,
    ): Pause {
        var leftMs = pauseMs
        try {
            while (leftMs > 0) {
                if (!isCurrent()) return Pause.CANCELLED
                val sliceMs = minOf(leftMs, CANCEL_POLL_MS)
                sleep(sliceMs)
                leftMs -= sliceMs
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return Pause.INTERRUPTED
        }
        return Pause.DONE
    }

    private enum class Pause { DONE, CANCELLED, INTERRUPTED }

    /**
     * Starts the proxy once with `--help` and waits up to [waitMs] for it; a failed native-module
     * load is probed with up to [probeWaitMs] per probe.
     */
    private fun attempt(
        runtime: ResolvedProxyRuntime,
        isCurrent: () -> Boolean,
        waitMs: Long,
        probeWaitMs: () -> Long,
    ): ProxyPreflightResult {
        if (!isCurrent()) return ProxyPreflightResult.Cancelled
        val process =
            try {
                start(runtime.proxyArgv + HELP_FLAG)
            } catch (exception: Exception) {
                log.warn("The research proxy could not be started", exception)
                return if (ApplicationControl.isStartRefusal(exception)) {
                    ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                } else {
                    ProxyPreflightResult.Failed(
                        "$COULD_NOT_START (${exception.message ?: "unknown error"}). $NEXT_STEP",
                    )
                }
            }
        runCatching { process.outputStream.close() }
        val output = BoundedOutput(process.inputStream, name = "code4me-proxy-preflight")
        when (awaitExit(process, waitMs, isCurrent)) {
            Wait.EXITED -> Unit
            Wait.CANCELLED -> return ProxyPreflightResult.Cancelled
            Wait.INTERRUPTED -> return ProxyPreflightResult.Failed("$COULD_NOT_START (interrupted). $NEXT_STEP")
            Wait.TIMED_OUT ->
                return ProxyPreflightResult.Failed(
                    "$COULD_NOT_START: it did not answer within ${timeoutMs / 1000} seconds. " +
                        if (windows) SLOW_START_NEXT_STEP else NEXT_STEP,
                    firstLines(output.text(waitMs = 500)),
                    timedOut = true,
                )
        }
        val text = output.text()
        val exitCode = process.exitValue()
        if (exitCode == 0) {
            // The proxy itself re-imports a module Application Control refused (telemetry_acp_proxy._app_control).
            if (ApplicationControl.isText(text)) log.info("The research proxy started after its own retry; its output:\n${firstLines(text)}")
            return ProxyPreflightResult.Passed
        }
        // The proxy announces its own retry on one line that names Application Control. If that retry
        // loaded the module and the start then failed for another reason, that line must not turn the
        // other failure into a block; a block that lasts still shows in the final error's own text.
        val failureText = text.lineSequence().filterNot { it.startsWith(PROXY_RETRY_NOTICE_PREFIX) }.joinToString("\n")
        if (ApplicationControl.isText(failureText)) {
            return ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
        }
        val module = if (windows) WindowsLoadProbe.failedModule(text) else null
        if (module != null) {
            when (isBlockedModule(runtime, module, text, isCurrent, probeWaitMs)) {
                true -> return ProxyPreflightResult.ApplicationControlBlocked(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
                null -> return ProxyPreflightResult.Cancelled
                false -> Unit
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
     * not probed. `null` when the check was cancelled.
     */
    private fun isBlockedModule(
        runtime: ResolvedProxyRuntime,
        module: String,
        text: String,
        isCurrent: () -> Boolean,
        probeWaitMs: () -> Long,
    ): Boolean? {
        WindowsLoadProbe.printedCode(text)?.let { return ApplicationControl.isError(it) }
        if (runtime.proxyArgv.size < 2) return false
        val interpreter = runtime.proxyArgv.first()
        val candidates =
            try {
                WindowsLoadProbe.candidates(Path.of(interpreter).toAbsolutePath().parent ?: runtime.runtimeRoot, module)
            } catch (exception: Exception) {
                log.warn("Could not look for the research proxy module $module", exception)
                emptyList()
            }
        for (file in candidates) {
            val code =
                when (val probed = probe(WindowsLoadProbe.argv(interpreter, file), isCurrent, probeWaitMs())) {
                    is Probe.Cancelled -> return null
                    is Probe.Done -> probed.code
                }
            log.info("Research proxy load probe of $file: ${code?.let { "Win32 error $it" } ?: "no error code"}")
            if (ApplicationControl.isError(code)) return true
        }
        return false
    }

    /** Runs one load probe for up to [waitMs]: the `[WinError <code>]` it printed (or no code), or cancelled. */
    private fun probe(
        argv: List<String>,
        isCurrent: () -> Boolean,
        waitMs: Long,
    ): Probe {
        if (!isCurrent()) return Probe.Cancelled
        if (waitMs <= 0) return Probe.Done(null)
        val process =
            try {
                start(argv)
            } catch (exception: Exception) {
                log.warn("The research proxy load probe could not be started", exception)
                return Probe.Done(null)
            }
        runCatching { process.outputStream.close() }
        val output = BoundedOutput(process.inputStream, name = "code4me-proxy-load-probe")
        return when (awaitExit(process, waitMs, isCurrent)) {
            Wait.EXITED -> Probe.Done(WindowsLoadProbe.probedCode(output.text()))
            Wait.CANCELLED -> Probe.Cancelled
            Wait.TIMED_OUT, Wait.INTERRUPTED -> Probe.Done(null)
        }
    }

    /**
     * Waits up to [timeoutMs] for [process] to exit, in [CANCEL_POLL_MS] slices so a cancelled
     * preparation stops it promptly. Unless it exited, [process] and its children are stopped.
     */
    private fun awaitExit(
        process: Process,
        timeoutMs: Long,
        isCurrent: () -> Boolean,
    ): Wait {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        try {
            while (true) {
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remainingMs <= 0) break
                if (process.waitFor(minOf(remainingMs, CANCEL_POLL_MS), TimeUnit.MILLISECONDS)) return Wait.EXITED
                if (!isCurrent()) {
                    destroyProcessTree(process)
                    return Wait.CANCELLED
                }
            }
            if (process.waitFor(0, TimeUnit.MILLISECONDS)) return Wait.EXITED
        } catch (_: InterruptedException) {
            destroyProcessTree(process)
            Thread.currentThread().interrupt()
            return Wait.INTERRUPTED
        }
        destroyProcessTree(process)
        return Wait.TIMED_OUT
    }

    private enum class Wait { EXITED, TIMED_OUT, CANCELLED, INTERRUPTED }

    private sealed interface Probe {
        data class Done(val code: Int?) : Probe

        data object Cancelled : Probe
    }

    private fun cacheKey(runtime: ResolvedProxyRuntime): String =
        listOf(runtime.bundleDigest ?: runtime.proxyDigest, runtime.runtimeRoot.toString(), runtime.proxyArgv.joinToString("\u0000"))
            .joinToString("|")

    companion object {
        const val HELP_FLAG: String = "--help"
        /** How the proxy starts the one line that announces its own import retry (telemetry_acp_proxy/_app_control.py). */
        internal const val PROXY_RETRY_NOTICE_PREFIX = "telemetry-acp-proxy: Windows Application Control refused"

        /** The start of every non-Application-Control failure detail. */
        const val COULD_NOT_START: String = "The Code4Me research proxy could not start"

        private const val NEXT_STEP: String =
            "Details are in idea.log. Choose Prepare agent to retry; if it keeps failing, contact the research team."

        /** After a timeout on Windows: the first start of new files can be slow while Windows checks them. */
        private const val SLOW_START_NEXT_STEP: String =
            "The first start after installing can be slow while Windows checks its files: wait a minute, then " +
                "choose Prepare agent again. If it keeps failing, contact the research team. Details are in idea.log."

        private val log = Logger.getInstance(ProcessProxyPreflight::class.java)

        internal fun defaultTimeoutMs(windows: Boolean): Long = if (windows) 60_000L else 30_000L

        /** The interpreter already ran once, so a probe of one file is quick. */
        private const val PROBE_TIMEOUT_MS: Long = 20_000L

        /** How often a running check looks whether the preparation was cancelled. */
        internal const val CANCEL_POLL_MS: Long = 250L

        /**
         * The pauses before starting the proxy again after an Application Control verdict on
         * Windows, as the agent's self-check retries a refused module (2, 4 and 8 s).
         */
        internal val APPLICATION_CONTROL_RETRY_DELAYS_MS: List<Long> = listOf(2_000L, 4_000L, 8_000L)

        /** A retry is started only when this much of the bound is left after its pause. */
        internal const val MIN_RETRY_START_MS: Long = 5_000L
    }
}
