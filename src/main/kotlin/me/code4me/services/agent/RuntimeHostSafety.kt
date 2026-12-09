package me.code4me.services.agent

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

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
 * rethrown unchanged, so callers keep their existing error handling. The success path does not
 * change, and other platforms do not retry by default.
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

    /** A participant-facing explanation when [tree] at [installedAt] reaches [limit], else `null`. */
    fun problem(
        tree: Path,
        component: String,
        installedAt: Path = tree,
        limit: Int = MAX_PATH_LENGTH,
    ): String? {
        val longest = longest(tree, installedAt) ?: return null
        if (longest.length < limit) return null
        return "Windows cannot start the $component from this folder: the file ${longest.path} has a path of " +
            "${longest.length} characters, and Windows only loads programs from paths shorter than $limit " +
            "characters. The IDE system directory is too deep. Move it to a shorter folder " +
            "(Help > Edit Custom Properties, for example idea.system.path=C:/JetBrains/system), " +
            "restart the IDE, then choose Prepare agent again."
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
     * children can keep the pipe open, and the caller must not wait for them.
     */
    fun text(waitMs: Long = 2_000): String {
        reader.join(waitMs)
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

/** Force-stops [process] and every process it started; never throws. */
internal fun destroyProcessTree(process: Process) {
    runCatching { process.descendants().forEach { it.destroyForcibly() } }
    runCatching { process.destroyForcibly() }
    runCatching { process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }
}
