package me.code4me.research.proxy

import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import me.code4me.research.runtime.ContentHasher
import me.code4me.services.agent.isWindowsHost
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * BYOA ("bring your own agent") resolution (Issue 11 follow-up).
 *
 * When a study condition pins `distribution_mode: BYOA_EXTERNAL`, the agent is
 * participant-installed rather than shipped as a digest-pinned plugin artifact.
 * Resolution is still fail-closed: the agent is only ever an executable that was
 * explicitly configured, explicitly pinned by the release metadata, or discovered
 * through the documented order below. There is **no** silent fallback: a missing
 * agent is a typed [ByoaAgentResolution.NotFound] the manager turns into an
 * `AGENT_NOT_FOUND` block so the participant can install it.
 *
 * Documented discovery order (first match wins):
 *
 * 1. the participant's configured command (settings; an absolute path or a name);
 * 2. the release metadata's explicit command (an absolute path or a name);
 * 3. the release metadata's logical package (for example `goose`/`codex`), whose
 *    candidate executable names are looked up in `PATH` and then known
 *    per-user install locations.
 *
 * A bare name is never treated as a path: it is looked up in `PATH` and then in
 * [DefaultByoaAgentResolver.knownLocations]. Whatever was used is recorded in
 * [ObservedAgentIdentity.source] so provenance can distinguish a BYOA-resolved agent.
 *
 * On Windows a name is looked up with each `PATHEXT` extension (`goose` is `goose.exe`),
 * never in the current directory. The agent must be a Windows program (`.exe` or `.com`): the
 * proxy cannot start a `.cmd`/`.bat` script (an npm shim, for example) directly. Where Windows
 * would run the first such script on `PATH`, a program of the same name in a later directory
 * is used instead; only when there is none does resolution fail, naming the script it found.
 *
 * PATH is consulted **only** here. The PACKAGED path in
 * [PackagedProxyRuntimeResolver] never consults `PATH`, `npm`, or a global install.
 */

/** Where a resolved BYOA agent executable was located. */
enum class AgentDiscoverySource(val wireValue: String) {
    /** The participant's configured command (settings). */
    CONFIGURED("CONFIGURED"),

    /** The explicit command pinned by the release metadata. */
    RELEASE_COMMAND("RELEASE_COMMAND"),

    /** Discovered on the process `PATH`. */
    PATH("PATH"),

    /** Discovered under a documented known install location. */
    KNOWN_LOCATION("KNOWN_LOCATION"),
}

/**
 * The observed identity of a participant-installed agent.
 *
 * [executable] is the absolute path actually resolved. The path is recorded
 * locally for diagnostics only; telemetry provenance reports the path-free
 * [digest] and [version].
 */
data class ObservedAgentIdentity(
    val executable: Path,
    val digest: String,
    val version: String?,
    val source: AgentDiscoverySource,
)

/** One BYOA resolution request, built from release metadata and local settings. */
data class ByoaAgentSpec(
    /** Explicit command pinned by the release metadata (name or path), if any. */
    val command: String? = null,
    /** Argument array appended after the resolved executable. Never a shell string. */
    val commandArgs: List<String> = emptyList(),
    /** Logical participant-installed package used for discovery, if any. */
    val agentPackage: String? = null,
    /** Participant-configured command/path override (settings), if any. */
    val configuredCommand: String? = null,
) {
    init {
        require(commandArgs.none { it.indexOf('\u0000') >= 0 }) { "command args must not contain NUL" }
    }
}

/** Typed BYOA resolution outcome; never throws. */
sealed interface ByoaAgentResolution {
    /** The agent was found; [argv] is the full executable argv array. */
    data class Resolved(
        val identity: ObservedAgentIdentity,
        val argv: List<String>,
    ) : ByoaAgentResolution

    /** No agent could be found; the caller must block with `AGENT_NOT_FOUND`. */
    data class NotFound(val detail: String) : ByoaAgentResolution
}

/** Resolves a participant-installed agent. Injectable so activation is testable. */
fun interface ByoaAgentResolver {
    fun resolve(spec: ByoaAgentSpec): ByoaAgentResolution

    companion object {
        val DEFAULT: ByoaAgentResolver = DefaultByoaAgentResolver()
    }
}

/** Candidate executable names for a documented logical package. */
internal fun byoaPackageExecutables(agentPackage: String?): List<String> {
    val normalized = agentPackage?.trim()?.lowercase().orEmpty()
    return when (normalized) {
        "goose" -> listOf("goose")
        "codex" -> listOf("codex", "codex-acp")
        "claude", "claude-code" -> listOf("claude")
        "" -> emptyList()
        else -> listOf(normalized)
    }
}

/** Documented known install locations, in discovery order. */
internal fun byoaKnownLocations(): List<Path> {
    val home = System.getProperty("user.home")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    val locations = mutableListOf<Path>()
    home?.let {
        locations.add(it.resolve(".local").resolve("bin"))
        locations.add(it.resolve(".cargo").resolve("bin"))
        locations.add(it.resolve(".npm-global").resolve("bin"))
        locations.add(it.resolve("go").resolve("bin"))
        locations.add(it.resolve(".local").resolve("share").resolve("goose").resolve("bin"))
    }
    locations.add(Path.of("/usr/local/bin"))
    locations.add(Path.of("/opt/homebrew/bin"))
    locations.add(Path.of("/usr/bin"))
    return locations
}

/**
 * Default BYOA resolver: pure JVM, injectable environment, bounded `--version`
 * probe. It never mutates the filesystem and never falls back to a packaged
 * artifact.
 *
 * @param windows whether names are looked up the Windows way (`PATHEXT`, absolute
 * directories only) and the agent must be a Windows program.
 * @param pathExt the `PATHEXT` extensions, `;`-separated; Windows' default when unset.
 */
class DefaultByoaAgentResolver(
    private val pathEnv: String? = System.getenv("PATH"),
    private val knownLocations: List<Path> = byoaKnownLocations(),
    private val isExecutable: (Path) -> Boolean = { Files.isRegularFile(it) && Files.isExecutable(it) },
    private val hasher: ContentHasher = ContentHasher.STREAMING,
    private val versionProbe: (Path) -> String? = ::probeVersion,
    private val windows: Boolean = isWindowsHost(),
    private val pathExt: String? = System.getenv("PATHEXT"),
) : ByoaAgentResolver {
    override fun resolve(spec: ByoaAgentSpec): ByoaAgentResolution {
        val configured = spec.configuredCommand?.takeIf { it.isNotBlank() }
        val explicit = configured ?: spec.command?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            val source = if (configured != null) AgentDiscoverySource.CONFIGURED else AgentDiscoverySource.RELEASE_COMMAND
            val located = locate(explicit, source)
                ?: return ByoaAgentResolution.NotFound(
                    if (configured != null) {
                        "the configured BYOA agent command '$explicit' was not found or is not executable"
                    } else {
                        "the BYOA agent command '$explicit' pinned by the release was not found or is not executable"
                    },
                )
            if (!isProgram(located.executable)) return ByoaAgentResolution.NotFound(scriptRefusal(located.executable, searched = false))
            return located.toResolution(spec)
        }

        val candidates = byoaPackageExecutables(spec.agentPackage)
        if (candidates.isEmpty()) {
            return ByoaAgentResolution.NotFound(
                "the BYOA release declares neither a command nor an agent package to discover",
            )
        }
        var script: Path? = null
        for (candidate in candidates) {
            val located = locate(candidate, AgentDiscoverySource.PATH) ?: continue
            if (isProgram(located.executable)) return located.toResolution(spec)
            script = script ?: located.executable
        }
        return ByoaAgentResolution.NotFound(
            script?.let { scriptRefusal(it, searched = true) }
                ?: "the BYOA agent package '${spec.agentPackage}' was not found on PATH or in any known location",
        )
    }

    /**
     * Whether the proxy can start [executable] directly. On Windows only a program (`.exe`,
     * `.com`): CreateProcess hands a `.cmd` or `.bat` to `cmd.exe`, which parses the agent's
     * arguments again by its own rules, and runs no other script at all. Elsewhere any file.
     */
    private fun isProgram(executable: Path): Boolean =
        !windows || extensionOf(executable.fileName?.toString().orEmpty()) in WINDOWS_PROGRAM_EXTENSIONS

    /**
     * Why [script], a file the proxy cannot start ([isProgram]), is refused, and what the
     * participant can do. [searched]: it was found on PATH or in a known location, and no
     * program of the same name was.
     */
    private fun scriptRefusal(
        script: Path,
        searched: Boolean,
    ): String {
        val extension = extensionOf(script.fileName?.toString().orEmpty())
        val kind = if (extension.isEmpty()) "a file without an extension" else "a $extension script"
        val cannot = "$kind that the Code4Me research proxy cannot start (Windows would hand it to cmd.exe or another script host)"
        return if (searched) {
            "the BYOA agent was found only as $script, $cannot, and no .exe of that name is on PATH; install the " +
                "agent's native Windows build (an .exe), or add the folder that holds its .exe to PATH, then choose " +
                "Prepare agent again"
        } else {
            "the BYOA agent command $script is $cannot; point it to the agent's .exe (its native Windows build) instead"
        }
    }

    private data class Located(val executable: Path, val source: AgentDiscoverySource)

    private fun Located.toResolution(spec: ByoaAgentSpec): ByoaAgentResolution {
        val digest =
            try {
                hasher.sha256(executable)
            } catch (exception: Exception) {
                return ByoaAgentResolution.NotFound("the BYOA agent executable could not be hashed: ${exception.message}")
            }
        val version =
            try {
                versionProbe(executable)
            } catch (_: Exception) {
                null
            }
        return ByoaAgentResolution.Resolved(
            identity = ObservedAgentIdentity(executable = executable, digest = digest, version = version, source = source),
            argv = listOf(executable.toString()) + spec.commandArgs,
        )
    }

    /**
     * Locate [candidate]. A value with a path separator (or an absolute path) is
     * used directly; anything else is a bare name looked up in `PATH` and then
     * [knownLocations]. [directSource] labels an explicit path lookup. On Windows
     * a name (or the last part of a path) without a `PATHEXT` extension is tried
     * with each of them, a program before a script ([isProgram]), and nothing is
     * looked up relative to the current directory: a relative path, or a relative
     * `PATH` entry, is skipped. A script found first is returned only when no
     * later directory holds a program of the same name.
     */
    private fun locate(
        candidate: String,
        directSource: AgentDiscoverySource,
    ): Located? {
        val direct =
            try {
                Path.of(candidate)
            } catch (_: Exception) {
                null
            }
        val isPath = candidate.contains('/') || candidate.contains('\\') || (windows && candidate.contains(':'))
        if (direct != null && (direct.isAbsolute || isPath)) {
            if (windows && !direct.isAbsolute) return null
            val name = direct.fileName?.toString() ?: return null
            return pick(commandNames(name).map { direct.resolveSibling(it) })?.let { Located(it, directSource) }
        }
        if (isPath) return null
        var script: Located? = null
        val searched =
            searchable(pathDirectories()).map { it to AgentDiscoverySource.PATH } +
                searchable(knownLocations).map { it to AgentDiscoverySource.KNOWN_LOCATION }
        for ((directory, source) in searched) {
            val found = pick(commandNames(candidate).map { directory.resolve(it) }) ?: continue
            if (isProgram(found)) return Located(found, source)
            script = script ?: Located(found, source)
        }
        return script
    }

    /** The first program among [paths] that is an executable, else the first executable script; normalized. */
    private fun pick(paths: List<Path>): Path? {
        val existing = paths.filter(isExecutable)
        return (existing.firstOrNull(::isProgram) ?: existing.firstOrNull())?.toAbsolutePath()?.normalize()
    }

    /**
     * The file names Windows tries for the command [name]: [name] itself when its extension is
     * one of `PATHEXT`, otherwise [name] with each `PATHEXT` extension in turn. Elsewhere [name].
     */
    private fun commandNames(name: String): List<String> {
        if (!windows) return listOf(name)
        val extensions = windowsCommandExtensions(pathExt)
        return if (extensionOf(name) in extensions) listOf(name) else extensions.map { name + it }
    }

    /** On Windows only absolute directories: a relative one would be searched in the current directory. */
    private fun searchable(directories: List<Path>): List<Path> = if (windows) directories.filter { it.isAbsolute } else directories

    private fun pathDirectories(): List<Path> =
        pathEnv
            .orEmpty()
            .split(File.pathSeparatorChar)
            .map { if (windows) it.trim().removeSurrounding("\"") else it }
            .mapNotNull { it.takeIf { entry -> entry.isNotBlank() } }
            .mapNotNull { entry -> runCatching { Path.of(entry) }.getOrNull() }

    private companion object {
        /** What CreateProcess starts directly; anything else is handed to a shell or not run at all. */
        val WINDOWS_PROGRAM_EXTENSIONS = setOf(".exe", ".com")

        /** The lowercase extension of [name] with its dot, or empty. */
        fun extensionOf(name: String): String {
            val dot = name.lastIndexOf('.')
            return if (dot <= 0) "" else name.substring(dot).lowercase()
        }
    }
}

/** Windows' default `PATHEXT`, used when the variable is unset or empty. */
internal const val WINDOWS_DEFAULT_PATHEXT: String = ".COM;.EXE;.BAT;.CMD;.VBS;.VBE;.JS;.JSE;.WSF;.WSH;.MSC"

/** The `PATHEXT` extensions in order, lowercase, each with its dot. */
internal fun windowsCommandExtensions(pathExt: String?): List<String> =
    (pathExt?.takeIf { it.isNotBlank() } ?: WINDOWS_DEFAULT_PATHEXT)
        .split(';')
        .map { it.trim().lowercase() }
        .filter { it.length > 1 && it.startsWith('.') }
        .distinct()

/**
 * Best-effort `<executable> --version` probe. Returns the first non-blank line,
 * or `null` when the probe fails, times out, or produces nothing usable. It is
 * never allowed to block or throw into resolution. The output is decoded by
 * [decodeProbeOutput].
 */
internal fun probeVersion(
    executable: Path,
    timeout: Duration = Duration.ofSeconds(5),
): String? =
    try {
        val process =
            ProcessBuilder(executable.toString(), "--version")
                .redirectErrorStream(true)
                .start()
        val finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            null
        } else {
            val output = decodeProbeOutput(process.inputStream.use { it.readAllBytes() })
            output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        }
    } catch (_: Exception) {
        null
    }

/**
 * [bytes] as UTF-8 when they are valid UTF-8, otherwise in [fallback]: on Windows the
 * console code page, in which a console program writes to a pipe unless it writes UTF-8
 * ([windowsConsoleCharset]); elsewhere UTF-8 with replacement characters, as before.
 */
internal fun decodeProbeOutput(
    bytes: ByteArray,
    fallback: () -> Charset = { (if (isWindowsHost()) windowsConsoleCharset() else null) ?: Charsets.UTF_8 },
): String =
    try {
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        String(bytes, fallback())
    }

/** `GetOEMCP` from kernel32: the code page a new console starts with. Public for JNA's proxy. */
internal interface OemCodePage : StdCallLibrary {
    @Suppress("FunctionName")
    fun GetOEMCP(): Int
}

/**
 * The code page of the console Windows gives a console program started without one (the
 * OEM code page, for example 437 or 850), or `null` when it cannot be told. The IDE has no
 * console of its own to ask.
 */
internal fun windowsConsoleCharset(): Charset? =
    try {
        codePageCharset(Native.load("kernel32", OemCodePage::class.java).GetOEMCP())
    } catch (_: Exception) {
        null
    } catch (_: LinkageError) {
        null
    }

/** The Java charset for the Windows code page [page] (`65001` is UTF-8), or `null` when Java has none. */
internal fun codePageCharset(page: Int): Charset? {
    if (page <= 0) return null
    if (page == 65001) return Charsets.UTF_8
    return listOf("cp$page", "IBM$page", "x-IBM$page", "windows-$page")
        .firstNotNullOfOrNull { name -> runCatching { Charset.forName(name) }.getOrNull() }
}
