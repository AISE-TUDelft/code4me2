package me.code4me.services.agent

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Whether [osName] (by default this JVM's `os.name`) names Windows. */
internal fun isWindowsHost(osName: String? = System.getProperty("os.name")): Boolean =
    osName.orEmpty().startsWith("Windows", ignoreCase = true)

/**
 * Windows on Arm runs the x64 agent runtime and research proxy under emulation (decision D5):
 * no arm64 Windows build exists, and the x64 embeddable Python runs there. Every place that
 * derives or reports the runtime platform applies this, so the plugin's artifact choice, the
 * proxy manifest platform and the `(os, arch)` sent to the server agree. macOS and Linux arm64
 * hosts keep their native arm64 builds.
 */
internal fun runsX64Emulated(osName: String?, osArch: String?): Boolean =
    isWindowsHost(osName) && osArch.orEmpty().trim().lowercase() in ARM64_NAMES

private val ARM64_NAMES = setOf("aarch64", "arm64")

/**
 * Bounded retry for the renames and atomic replaces that Windows refuses while another process
 * holds a file: Defender scanning a freshly extracted tree, or a proxy or agent reading a document
 * the plugin replaces. Only those transient refusals are retried: a
 * [java.nio.file.AccessDeniedException], and a bare [java.nio.file.FileSystemException], which is
 * how Java reports a sharing violation. A missing source, an existing target or an unsupported
 * atomic move are subclasses and still fail at once, exactly as before. The last failure is
 * rethrown unchanged, so callers keep their existing error handling ([cleanUp] returns it
 * instead). The success path does not change, and other platforms do not retry by default.
 */
internal object LockedFileRetry {
    /** About 1.5 s in total: long enough for a scan or a reader's open handle, short enough for a UI flow. */
    val WINDOWS_DELAYS_MS: List<Long> = listOf(50L, 100L, 200L, 400L, 800L)

    fun defaultDelays(): List<Long> = if (isWindowsHost()) WINDOWS_DELAYS_MS else emptyList()

    fun isTransient(error: Throwable): Boolean =
        error is java.nio.file.AccessDeniedException ||
            error.javaClass == java.nio.file.FileSystemException::class.java

    fun <T> run(
        delaysMs: List<Long> = defaultDelays(),
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        action: () -> T,
    ): T {
        var attempt = 0
        while (true) {
            try {
                return action()
            } catch (error: java.nio.file.FileSystemException) {
                if (attempt >= delaysMs.size || !isTransient(error)) throw error
                sleep(delaysMs[attempt++])
            }
        }
    }

    /**
     * A best-effort cleanup (removing a temporary file or tree) with the same bounded retry. The
     * last failure is returned for the caller to log instead of thrown, so a cleanup in a `finally`
     * block can never replace the result or the error of the work it follows. An interrupted wait
     * ends the retry: the [InterruptedException] is returned and the thread's interrupt status is
     * restored.
     */
    fun cleanUp(
        delaysMs: List<Long> = defaultDelays(),
        sleep: (Long) -> Unit = { Thread.sleep(it) },
        action: () -> Unit,
    ): Exception? =
        try {
            run(delaysMs, sleep, action)
            null
        } catch (error: Exception) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            error
        }
}

/**
 * Windows refuses to load DLLs and `.pyd` modules, and CreateDirectory fails, at 248 characters
 * unless long paths are enabled, which Python's import machinery and the loader cannot rely on.
 * Java extracts deeper trees without complaint, so the failure would otherwise surface much later
 * as a Python import error. Callers check a freshly installed tree once and fail with a message
 * that names the path, its length and the cause.
 */
internal object WindowsPathLimit {
    const val MAX_PATH_LENGTH: Int = 248

    data class Longest(val path: String, val length: Int)

    /**
     * The longest absolute path any regular file under [tree] has once [tree] sits at
     * [installedAt] (the final directory of a staged tree), or `null` for an empty tree.
     */
    fun longest(tree: Path, installedAt: Path = tree): Longest? {
        val base = installedAt.toAbsolutePath().normalize()
        return Files.walk(tree).use { paths ->
            paths
                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .map { base.resolve(tree.relativize(it)).toString() }
                .max(compareBy<String> { it.length })
                .map { Longest(it, it.length) }
                .orElse(null)
        }
    }

    /**
     * A participant-facing explanation when [tree] at [installedAt] reaches [limit], else `null`.
     *
     * The advice names a short IDE system directory inside the user's profile
     * (`idea.system.path=${user.home}/.jb/<IDE folder>`; the IDE expands `${user.home}` in
     * idea.properties). Never a folder at the root of a drive: on Windows every local user may
     * create and change files below a folder made there, and the agent, the proxy and the study's
     * credential files all live in the system directory. When even that folder would leave the
     * path too long, the message says the profile folder itself is too long instead.
     *
     * The advice to move the directory is preceded by [STUDY_DATA_CAUTION]: the study's unsent
     * telemetry and session state live there too, so a participant in a study contacts the
     * research team before moving it. It is shown for the agent (ordinary and study) and the
     * study's research proxy alike.
     *
     * @param systemDirectory the IDE system directory; `null` when unknown (the advice is then
     * not projected).
     * @param userHome the user's profile folder (`user.home`).
     */
    fun problem(
        tree: Path,
        component: String,
        installedAt: Path = tree,
        limit: Int = MAX_PATH_LENGTH,
        systemDirectory: () -> Path? = ::ideSystemDirectory,
        userHome: String? = System.getProperty("user.home"),
    ): String? {
        val longest = longest(tree, installedAt) ?: return null
        if (longest.length < limit) return null
        val found =
            "Windows cannot start the $component from this folder: the file ${longest.path} has a path of " +
                "${longest.length} characters, and Windows only loads programs from paths shorter than $limit characters."
        val system = runCatching { systemDirectory()?.toAbsolutePath()?.normalize() }.getOrNull()
        val folderName = system?.fileName?.toString()?.takeIf { it.isNotBlank() } ?: "system"
        val advised = "$USER_HOME_MACRO/$PROFILE_SYSTEM_FOLDER/$folderName"
        val home = userHome?.takeIf { it.isNotBlank() }
        val projected = projectedLength(longest.path, system, home, folderName)
        if (home != null && projected != null && projected >= limit) {
            return "$found Your Windows user folder ($home) is itself too long for this: even a short IDE system " +
                "directory inside it ($advised) would leave a path of $projected characters. Contact the research " +
                "team. Do not move the IDE system directory out of your user folder, for example to the root of a " +
                "drive: other users of this computer could then change the study's files."
        }
        return "$found The IDE system directory is too deep. $STUDY_DATA_CAUTION Otherwise, move it to a short " +
            "folder inside your user folder: choose Help > Edit Custom Properties, add the line " +
            "idea.system.path=$advised, restart the IDE, then choose Prepare agent again."
    }

    /**
     * How long [longestPath] (under [system]) would be with the system directory at
     * `<home>/.jb/<folderName>`, or `null` when that cannot be told.
     */
    private fun projectedLength(
        longestPath: String,
        system: Path?,
        home: String?,
        folderName: String,
    ): Int? {
        if (system == null || home == null) return null
        val prefix = system.toString().trimEnd('/', '\\')
        if (!longestPath.startsWith(prefix) || longestPath.length == prefix.length) return null
        val separator = longestPath[prefix.length]
        if (separator != '/' && separator != '\\') return null
        val inside = longestPath.length - prefix.length
        val advisedRoot = home.trimEnd('/', '\\').length + 1 + PROFILE_SYSTEM_FOLDER.length + 1 + folderName.length
        return advisedRoot + inside
    }

    /** The IDE system directory, or `null` outside a running IDE. */
    internal fun ideSystemDirectory(): Path? =
        try {
            Path.of(com.intellij.openapi.application.PathManager.getSystemPath())
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }

    private const val USER_HOME_MACRO = "\${user.home}"

    /**
     * Comes before the advice to move the system directory. The study's telemetry spool, its
     * session store and the runtime caches live in it (`<system>/code4me/...`), and the IDE starts
     * from an empty directory at the new path: unsent records would stay behind, never uploaded.
     */
    internal const val STUDY_DATA_CAUTION: String =
        "If you are taking part in a study, contact the research team before you change it: Code4Me keeps " +
            "the study's unsent records and session in that directory and would not find them after a move."

    /** `<home>\.jb\<IDE folder>` is 20 characters shorter than the default `<home>\AppData\Local\JetBrains\<IDE folder>`. */
    private const val PROFILE_SYSTEM_FOLDER = ".jb"
}

/**
 * How Windows Application Control (Smart App Control or an organisation's App Control or Device
 * Guard policy) refusing a file shows up, in one place for the agent installer's self-check, the
 * proxy preflight and the [WindowsLoadProbe]. The codes and phrases are the agent's own
 * (`code4me2-server` `src/code4me2_agent/self_check.py`, `APPLICATION_CONTROL_ERRORS` and
 * `_APPLICATION_CONTROL_TEXT`), so the agent and proxy paths classify a block the same way; keep
 * them in step.
 *
 * The agent matches its pattern against one exception's text. The plugin reads whole process
 * output, so a code counts only in the forms Windows, Python and Java print it
 * (`[WinError 4551]`, `winerror=4551`, `error=4551`, `error: 4551`, `CreateProcess error=4551`,
 * `DLL load failed with error code 4551`), never as a bare `error 4551` in arbitrary output.
 */
internal object ApplicationControl {
    /**
     * ERROR_SYSTEM_INTEGRITY_POLICY_VIOLATION (4551), the ERROR_SYSTEM_INTEGRITY_REPUTATION_*
     * codes Smart App Control uses (4556-4559), and the reputation codes newer Windows SDKs add
     * (4580-4582: UNFRIENDLY_FILE, UNATTAINABLE, EXPLICIT_DENY_FILE).
     */
    val ERRORS: Set<Int> = setOf(4551, 4556, 4557, 4558, 4559, 4580, 4581, 4582)

    private const val CODE = """(?:4551|455[6-9]|458[0-2])"""

    /**
     * The English system texts of those errors, and the codes as Python and Java print them.
     * Other display languages translate the system text, so callers re-probe a failed native
     * module for its code ([WindowsLoadProbe]).
     */
    private val TEXT =
        Regex(
            """application control|smart app control|device guard""" +
                """|winerror\s*[=:]?\s*$CODE\b|\berror\s*[=:]\s*$CODE\b""" +
                """|DLL load failed with error code $CODE\b""",
            RegexOption.IGNORE_CASE,
        )

    private val CREATE_PROCESS_ERROR = Regex("""CreateProcess error=(\d+)""")

    /** Whether the Win32 [code] is an Application Control (code integrity) refusal. */
    fun isError(code: Int?): Boolean = code in ERRORS

    /** Whether process output reports an Application Control block. */
    fun isText(text: String): Boolean = TEXT.containsMatchIn(text)

    /** Whether Java's process start failed because Application Control refused the executable. */
    fun isStartRefusal(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(8).any { cause ->
            isError(CREATE_PROCESS_ERROR.find(cause.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull())
        }
}

/**
 * Recovers the Win32 error of a native module that an embedded-Python runtime failed to import.
 *
 * CPython reports it as `DLL load failed while importing <name>: <system text>`, where the
 * system text is in the participant's display language and carries no error number, so a Smart
 * App Control block on a Dutch or German Windows matches no English pattern. Loading the same
 * file through `ctypes` in the same signed interpreter, with the same search flags, raises
 * `OSError` whose message starts with `[WinError <code>]` in every language (the agent's
 * self-check re-probes the same way). Windows only, and only for a runtime started through a
 * Python interpreter (a launch descriptor), since the probe passes `-c`.
 */
internal object WindowsLoadProbe {
    private val DLL_LOAD_FAILED = Regex("""DLL load failed while importing ([A-Za-z_][A-Za-z0-9_]*)""")

    /** CPython's wording when FormatMessageW has no text for the code. */
    private val DLL_LOAD_FAILED_WITH_CODE = Regex("""DLL load failed with error code (\d+) while importing ([A-Za-z_][A-Za-z0-9_]*)""")

    private val WIN_ERROR = Regex("""\[WinError (\d+)]""")

    /** Loads `sys.argv[1]` as a DLL; on failure Python prints `OSError: [WinError <code>] ...` and exits 1. */
    const val PROBE_SCRIPT: String = "import ctypes,sys;ctypes.WinDLL(sys.argv[1])"

    /** The most module files probed for one failure. */
    private const val MAX_CANDIDATES = 3

    /** The module (last name component) a failed import names, or `null` when [text] reports none. */
    fun failedModule(text: String): String? =
        DLL_LOAD_FAILED.find(text)?.groupValues?.get(1)
            ?: DLL_LOAD_FAILED_WITH_CODE.find(text)?.groupValues?.get(2)

    /** The Win32 code CPython printed itself (only when the system had no text for it). */
    fun printedCode(text: String): Int? = DLL_LOAD_FAILED_WITH_CODE.find(text)?.groupValues?.get(1)?.toIntOrNull()

    /** The `[WinError <code>]` a probe printed, or `null` when the file loaded or the probe failed otherwise. */
    fun probedCode(output: String): Int? = WIN_ERROR.find(output)?.groupValues?.get(1)?.toIntOrNull()

    /**
     * The extension module files under [runtimeDirectory] that can be [module]: `<module>.pyd`
     * or `<module>.<tag>.pyd` (for example `_pydantic_core.cp313-win_amd64.pyd`), nearest first.
     */
    fun candidates(
        runtimeDirectory: Path,
        module: String,
    ): List<Path> {
        if (!Files.isDirectory(runtimeDirectory)) return emptyList()
        val exact = "${module.lowercase()}.pyd"
        val tagged = Regex("""${Regex.escape(module.lowercase())}\.[a-z0-9_-]+\.pyd""")
        return Files.walk(runtimeDirectory, 8).use { paths ->
            paths
                .filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .filter { path ->
                    val name = path.fileName.toString().lowercase()
                    name == exact || tagged.matches(name)
                }.sorted(compareBy<Path> { it.nameCount }.thenBy { it.toString() })
                .limit(MAX_CANDIDATES.toLong())
                .toList()
        }
    }

    /** The command that loads [file] in the runtime's own [interpreter]. */
    fun argv(
        interpreter: String,
        file: Path,
    ): List<String> = listOf(interpreter, "-I", "-B", "-c", PROBE_SCRIPT, file.toString())
}

/**
 * Drains one stream of a child process on a daemon thread, keeping only its first [limit] bytes.
 * Reading stdout and stderr concurrently keeps a chatty child from blocking on a full pipe (4 KB
 * on Windows), and a separate stderr keeps warnings out of a parsed stdout.
 */
internal class BoundedOutput(
    stream: InputStream,
    private val limit: Int = DEFAULT_LIMIT,
    name: String = "code4me-process-output",
) {
    private val buffer = ByteArrayOutputStream()
    private val reader =
        Thread(
            {
                try {
                    stream.use { input ->
                        val chunk = ByteArray(8192)
                        while (true) {
                            val read = input.read(chunk)
                            if (read < 0) break
                            synchronized(buffer) {
                                val room = limit - buffer.size()
                                if (room > 0) buffer.write(chunk, 0, minOf(room, read))
                            }
                        }
                    }
                } catch (_: IOException) {
                    // The process was destroyed or closed its end; keep what was read.
                }
            },
            name,
        ).apply {
            isDaemon = true
            start()
        }

    /**
     * The text read so far. Waits at most [waitMs] for the stream to end: a killed child's own
     * children can keep the pipe open, and the caller must not wait for them. An interrupted
     * thread does not wait: it gets what was read and keeps its interrupt status.
     */
    fun text(waitMs: Long = 2_000): String {
        try {
            reader.join(waitMs)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return synchronized(buffer) { buffer.toString(Charsets.UTF_8) }
    }

    companion object {
        const val DEFAULT_LIMIT: Int = 64 * 1024
    }
}

/** The first [maxLines] lines of [text], each capped, for a log line that stays readable. */
internal fun firstLines(text: String, maxLines: Int = 20, maxLineLength: Int = 300): String =
    text.lineSequence()
        .map { it.trimEnd() }
        .filter { it.isNotEmpty() }
        .take(maxLines)
        .joinToString("\n") { if (it.length > maxLineLength) it.take(maxLineLength) + "..." else it }

/**
 * Force-stops [process] and every process it had started, then waits up to [waitMs] in all for
 * them to exit; never throws. A process still exiting after that is left to finish on its own.
 * An interrupt ends the wait and the thread keeps its interrupt status.
 */
internal fun destroyProcessTree(
    process: Process,
    waitMs: Long = 2_000,
) {
    val descendants = runCatching { process.descendants().toList() }.getOrDefault(emptyList())
    descendants.forEach { runCatching { it.destroyForcibly() } }
    runCatching { process.destroyForcibly() }
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
    fun leftMs() = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
    try {
        process.waitFor(maxOf(leftMs(), 0), TimeUnit.MILLISECONDS)
        for (descendant in descendants) {
            val left = leftMs()
            if (left <= 0) break
            try {
                descendant.onExit().get(left, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                break
            } catch (_: ExecutionException) {
                // Its exit could not be observed; the next one still is.
            }
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

/** How [awaitProcessExit] ended. */
internal enum class ProcessWait { EXITED, TIMED_OUT, CANCELLED, INTERRUPTED }

/**
 * Waits up to [timeoutMs] for [process] to exit, in [pollMs] slices, so that once [isCurrent]
 * turns false (a cancelled preparation, a sign-out, a stopped session) it is stopped within about
 * [pollMs]. Unless it exited, [process] and its children are stopped ([destroyProcessTree]);
 * after an interrupt the thread keeps its interrupt status.
 */
internal fun awaitProcessExit(
    process: Process,
    timeoutMs: Long,
    isCurrent: () -> Boolean,
    pollMs: Long = 250,
): ProcessWait {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    try {
        while (true) {
            val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remainingMs <= 0) break
            if (process.waitFor(minOf(remainingMs, pollMs), TimeUnit.MILLISECONDS)) return ProcessWait.EXITED
            if (!isCurrent()) {
                destroyProcessTree(process)
                return ProcessWait.CANCELLED
            }
        }
        if (process.waitFor(0, TimeUnit.MILLISECONDS)) return ProcessWait.EXITED
    } catch (_: InterruptedException) {
        destroyProcessTree(process)
        Thread.currentThread().interrupt()
        return ProcessWait.INTERRUPTED
    }
    destroyProcessTree(process)
    return ProcessWait.TIMED_OUT
}
