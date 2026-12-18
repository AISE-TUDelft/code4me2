package me.code4me.research.proxy

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.PluginPathManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.extensions.PluginDescriptor
import me.code4me.research.telemetry.parseCanonicalJsonObject
import me.code4me.research.telemetry.sha256Hex
import me.code4me.research.proxy.ProxyRuntimeErrorCode.ARTIFACT_MISSING
import me.code4me.research.proxy.ProxyRuntimeErrorCode.DIGEST_MISMATCH
import me.code4me.research.proxy.ProxyRuntimeErrorCode.EXTRACTION_FAILED
import me.code4me.research.proxy.ProxyRuntimeErrorCode.MALFORMED_MANIFEST
import me.code4me.research.proxy.ProxyRuntimeErrorCode.NOT_SELF_CONTAINED
import me.code4me.research.proxy.ProxyRuntimeErrorCode.PATH_ESCAPE
import me.code4me.research.proxy.ProxyRuntimeErrorCode.PATH_TOO_LONG
import me.code4me.research.proxy.ProxyRuntimeErrorCode.REPAIR_LIMIT_REACHED
import me.code4me.research.proxy.ProxyRuntimeErrorCode.UNSUPPORTED_PLATFORM
import me.code4me.research.runtime.ContentHasher
import me.code4me.research.runtime.PathResolution
import me.code4me.research.runtime.PlatformTriple
import me.code4me.research.runtime.ResolutionErrorCode
import me.code4me.research.runtime.RuntimeArtifactResolver
import me.code4me.research.runtime.RuntimeComponent
import me.code4me.research.runtime.VerificationResult
import me.code4me.research.runtime.isLowercaseSha256
import me.code4me.research.runtime.pathSafety
import me.code4me.research.runtime.stringKeyedMap
import me.code4me.services.agent.LockedFileRetry
import me.code4me.services.agent.WindowsPathLimit
import me.code4me.services.agent.runsX64Emulated
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolution of the **packaged** research proxy runtime (Issue 11 / Issue 08).
 *
 * Two layouts are supported, in order:
 *
 * 1. **Exploded** — `<pluginPath>/research-runtime/proxy-manifest.json` exists
 *    on disk (dev sandbox / unpacked distribution).
 * 2. **Packaged** — `/research-runtime/proxy-manifest.json` is read from the
 *    plugin classpath (the plugin jar). Every declared file is then streamed out
 *    of the same classpath into a content-addressed cache directory
 *    (`<system>/code4me/research-runtime/<manifest-sha256>/`), verifying size and
 *    SHA-256 while writing, before being used as an argv.
 *
 * Resolution is fail-closed:
 *
 * - the runtime is only ever the plugin's own bundled artifact, never a source
 *   checkout, `PATH`, `npm`, or a globally installed proxy;
 * - only the exact `(os, arch)` triple is selected, never another platform;
 * - every declared file must stay inside the runtime root (no absolute paths,
 *   `..`, or symlink escapes) and match its size/SHA-256;
 * - cache extraction is idempotent (a verified cache is reused) and atomic
 *   (extract to a temp dir, then move into place); a cache with a missing,
 *   resized, changed or undeclared file is not trusted: a verified copy beside it
 *   (`<name>-r-<8 hex>`) is used, extracted when there is none, and the damaged
 *   copy is left in place, because a proxy another project window started from it
 *   may still load files from it. A copy this resolution extracted itself and that
 *   then fails verification is removed (no proxy has started from it), and at most
 *   [PackagedProxyRuntimeResolver.MAX_REPAIR_COPIES] repair copies are ever made:
 *   beyond that resolution fails with [ProxyRuntimeErrorCode.REPAIR_LIMIT_REACHED]
 *   instead of filling the disk;
 * - on Windows the cache directory name is a 16-hex prefix of the manifest
 *   digest (the full digest is in its marker and every file is verified), and
 *   a tree whose longest path reaches [WindowsPathLimit.MAX_PATH_LENGTH] fails
 *   with [ProxyRuntimeErrorCode.PATH_TOO_LONG];
 * - a non-self-contained platform is refused with `NOT_SELF_CONTAINED` unless an
 *   explicit development interpreter is configured *and* dev mode is enabled.
 *
 * Resolution is proxy-only: the real agent is a separate artifact identity, the
 * study's pinned archive installed by [PackagedAgentInstaller]. Every
 * failure is a typed [ProxyRuntimeResolution.Failed]; no method returns a
 * fallback executable.
 */

/** Stable machine-readable reason a packaged proxy runtime could not be used. */
enum class ProxyRuntimeErrorCode {
    /** The manifest itself could not be found in either layout. */
    ARTIFACT_MISSING,

    /** The manifest declares no platform matching the current host. */
    UNSUPPORTED_PLATFORM,

    /** A declared file's size or SHA-256 does not match the manifest. */
    DIGEST_MISMATCH,

    /** A declared path is absolute, non-normalized, or escapes the runtime root. */
    PATH_ESCAPE,

    /** The manifest JSON is missing a required field or is not the supported schema. */
    MALFORMED_MANIFEST,

    /** The platform is declared but not self-contained and dev mode is not enabled. */
    NOT_SELF_CONTAINED,

    /** A bundled file could not be materialized into the runtime cache. */
    EXTRACTION_FAILED,

    /** Windows could not load the extracted proxy from this deep a folder. */
    PATH_TOO_LONG,

    /**
     * Every cached copy failed verification and the cache already holds the most repair
     * copies it may: something keeps changing or removing the extracted files. Retrying
     * cannot help, so it needs the participant (activation does not retry it on its own).
     */
    REPAIR_LIMIT_REACHED,
}

/** One typed resolution failure. */
data class ProxyRuntimeError(
    val code: ProxyRuntimeErrorCode,
    val message: String,
    val path: String? = null,
)

/** Result of resolving the packaged proxy runtime. */
sealed interface ProxyRuntimeResolution {
    /** The exact platform was resolved and fully verified. */
    data class Resolved(val runtime: ResolvedProxyRuntime) : ProxyRuntimeResolution

    /** No fallback is attempted; the caller must block the launch. */
    data class Failed(val error: ProxyRuntimeError) : ProxyRuntimeResolution
}

/**
 * A verified proxy runtime.
 *
 * @property runtimeRoot resolved runtime directory (all argv entries stay inside).
 * @property proxyArgv the proxy argv array; the first element is the resolved
 * absolute executable (or the development interpreter, in dev mode).
 * @property proxyDigest 64-lowercase-hex SHA-256 of the proxy executable.
 * @property selfContained true only when no host interpreter/runtime is needed.
 * @property development true only for an explicitly-enabled dev (source) runtime.
 * @property bundleDigest SHA-256 of the proxy manifest the bundle was resolved
 * from; it identifies the whole bundle (for example a cached preflight verdict).
 */
data class ResolvedProxyRuntime(
    val runtimeRoot: Path,
    val proxyArgv: List<String>,
    val proxyDigest: String,
    val selfContained: Boolean = true,
    val development: Boolean = false,
    val bundleDigest: String? = null,
)

/** Explicit, opt-in development-runtime configuration (never a production fallback). */
data class DevelopmentRuntime(
    val allowed: Boolean,
    val interpreter: String?,
) {
    companion object {
        val DISABLED: DevelopmentRuntime = DevelopmentRuntime(allowed = false, interpreter = null)
    }
}

/** Opens a bundled plugin resource by its absolute resource path. */
fun interface RuntimeResourceSource {
    fun open(resourcePath: String): InputStream?
}

/** The default resource source: the plugin's own classloader. */
object ClasspathRuntimeResources : RuntimeResourceSource {
    override fun open(resourcePath: String): InputStream? = PackagedProxyRuntimeResolver::class.java.getResourceAsStream(resourcePath)
}

/**
 * Injectable runtime resolver so activation can fail closed without a process.
 * It resolves the proxy argv/digest only; the real agent is a separate artifact
 * installed by [PackagedAgentInstaller].
 */
fun interface ProxyRuntimeResolver {
    fun resolve(): ProxyRuntimeResolution
}

/** Host `(os, arch)` detection in the manifest vocabulary. */
object HostPlatform {
    fun os(): String {
        val name = System.getProperty("os.name").orEmpty()
        return when {
            name.startsWith("Windows", ignoreCase = true) -> "windows"
            name.startsWith("Mac", ignoreCase = true) || name.startsWith("Darwin", ignoreCase = true) -> "macos"
            name.startsWith("Linux", ignoreCase = true) -> "linux"
            else -> name.lowercase().replace(' ', '-')
        }
    }

    fun arch(): String = arch(System.getProperty("os.name"), System.getProperty("os.arch"))

    /** Windows on Arm selects the `windows-x64` proxy, which runs under emulation (D5). */
    fun arch(
        osName: String?,
        osArch: String?,
    ): String {
        val raw = osArch.orEmpty().lowercase()
        if (runsX64Emulated(osName, raw)) return "x64"
        return when (raw) {
            "aarch64", "arm64" -> "aarch64"
            "amd64", "x86_64", "x64" -> "x64"
            else -> raw
        }
    }

    fun triple(): PlatformTriple = PlatformTriple(os(), arch())
}

/** Locates the `research-runtime/` directory shipped in the plugin distribution. */
object ResearchRuntimeLocation {
    const val RUNTIME_DIRECTORY: String = "research-runtime"
    const val MANIFEST_FILE: String = "proxy-manifest.json"

    /** The plugin's exploded runtime directory, or `null` when it is not exploded. */
    fun locate(plugin: PluginDescriptor? = null): Path? {
        val base = plugin?.pluginPath ?: pluginDirectory() ?: return null
        val candidates =
            listOf(
                base.resolve(RUNTIME_DIRECTORY),
                base.resolve("lib").resolve(RUNTIME_DIRECTORY),
                base.resolve("classes").resolve(RUNTIME_DIRECTORY),
            )
        return candidates.firstOrNull { Files.isDirectory(it) }
    }

    private fun pluginDirectory(): Path? =
        try {
            PluginPathManager.getPluginResource(ResearchRuntimeLocation::class.java, "")?.toPath()
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
}

/**
 * Reads and verifies the packaged `research-runtime/proxy-manifest.json` from an
 * exploded root, the plugin classpath, or both.
 *
 * A platform entry declares the proxy's self-contained payload only; every
 * declared file is contained, sized and digest-verified. The real agent is not
 * part of the proxy manifest: it is installed by [PackagedAgentInstaller].
 *
 * @param explodedRoot an explicit on-disk runtime root (tests), or `null`.
 * @param cacheRoot destination root for classpath extraction (`null` disables it).
 * @param devRuntime explicit opt-in development-runtime configuration.
 * @param resources classpath resource source (injectable for tests).
 * @param removeExtraction removes an unfinished `.extract-*` directory if it is still present
 * (tests inject a failing one).
 */
class PackagedProxyRuntimeResolver(
    private val explodedRoot: Path?,
    private val os: String = HostPlatform.os(),
    private val arch: String = HostPlatform.arch(),
    private val hasher: ContentHasher = ContentHasher.STREAMING,
    private val cacheRoot: Path? = defaultCacheRoot(),
    private val devRuntime: DevelopmentRuntime = DevelopmentRuntime.DISABLED,
    private val resources: RuntimeResourceSource = ClasspathRuntimeResources,
    private val removeExtraction: (Path) -> Unit = { deleteRecursively(it) },
) : ProxyRuntimeResolver {
    override fun resolve(): ProxyRuntimeResolution {
        val exploded = explodedRoot?.toAbsolutePath()?.normalize()
        if (exploded != null) {
            val manifestPath = exploded.resolve(ResearchRuntimeLocation.MANIFEST_FILE)
            if (Files.isRegularFile(manifestPath)) {
                val bytes =
                    try {
                        Files.readAllBytes(manifestPath)
                    } catch (exception: Exception) {
                        return fail(MALFORMED_MANIFEST, "the exploded proxy manifest could not be read: ${exception.message}")
                    }
                return resolveFrom(bytes, exploded)
            }
        }
        val bytes =
            try {
                resources.open(MANIFEST_RESOURCE)?.use { it.readBytes() }
            } catch (exception: Exception) {
                return fail(MALFORMED_MANIFEST, "the packaged proxy manifest could not be read: ${exception.message}")
            } ?: return fail(
                ARTIFACT_MISSING,
                "the packaged proxy manifest was not found on disk or on the plugin classpath",
            )
        return resolveFrom(bytes, null)
    }

    private fun resolveFrom(
        manifestBytes: ByteArray,
        explodedRuntimeRoot: Path?,
    ): ProxyRuntimeResolution {
        val document =
            try {
                parseCanonicalJsonObject(String(manifestBytes, Charsets.UTF_8))
            } catch (exception: Exception) {
                return fail(MALFORMED_MANIFEST, "the packaged proxy manifest is not valid JSON: ${exception.message}")
            }
        val platform =
            try {
                selectPlatform(document)
            } catch (exception: ManifestParseException) {
                return fail(MALFORMED_MANIFEST, exception.message ?: "malformed proxy manifest")
            } ?: return fail(UNSUPPORTED_PLATFORM, "the packaged proxy does not support platform '$os-$arch'")
        val bundle =
            try {
                parseBundle(platform)
            } catch (exception: ManifestParseException) {
                return fail(MALFORMED_MANIFEST, exception.message ?: "malformed proxy manifest")
            }

        var root: Path
        // Whether this resolution extracted and committed [root] itself.
        var fresh = false
        if (explodedRuntimeRoot != null) {
            root = explodedRuntimeRoot
        } else {
            when (val materialized = materialize(manifestBytes, bundle)) {
                is Materialized.Ready -> {
                    root = materialized.root
                    fresh = materialized.fresh
                }
                is Materialized.Failed -> return ProxyRuntimeResolution.Failed(materialized.error)
            }
        }

        val effective = bundle

        var verification = verifyBundle(root, effective)
        if (verification != null && explodedRuntimeRoot == null) {
            // A cached file kept its size but changed. Use (or extract) a verified copy
            // beside it; the damaged copy stays for any proxy still running from it. A
            // copy this resolution extracted itself has never been started: it is removed.
            val rejected: MutableSet<Path> = mutableSetOf(root)
            var extractions = 0
            var steps = 0
            while (verification != null) {
                if (fresh) discardFreshCopy(root)
                if (extractions >= MAX_REJECTED_CACHES || steps++ >= MAX_RESOLUTION_STEPS) break
                when (val again = materialize(manifestBytes, bundle, rejected)) {
                    is Materialized.Ready -> {
                        root = again.root
                        fresh = again.fresh
                    }
                    is Materialized.Failed -> return ProxyRuntimeResolution.Failed(again.error)
                }
                if (fresh) extractions++
                verification = verifyBundle(root, effective)
                rejected.add(root)
            }
            // Damaged copies left from before (or ones that could not be removed) fill the
            // repair budget: stop here instead of extracting again on every retry.
            if (verification != null) repairLimit(manifestBytes)?.let { return ProxyRuntimeResolution.Failed(it) }
        }
        verification?.let { return ProxyRuntimeResolution.Failed(it) }
        if (explodedRuntimeRoot == null && os == WINDOWS) {
            val tooLong =
                try {
                    WindowsPathLimit.problem(root, PROXY_COMPONENT)
                } catch (exception: Exception) {
                    return fail(EXTRACTION_FAILED, "the extracted runtime cache could not be measured: ${exception.message}")
                }
            if (tooLong != null) return fail(PATH_TOO_LONG, tooLong)
        }

        val development = !effective.selfContained
        val interpreter = devRuntime.interpreter?.takeIf { it.isNotBlank() }
        if (development && (!devRuntime.allowed || interpreter == null)) {
            return fail(
                NOT_SELF_CONTAINED,
                "the packaged proxy for '$os-$arch' is a development source bundle; " +
                    "enable the development runtime and configure an interpreter to use it",
            )
        }

        val proxyEntry =
            effective.files.firstOrNull { it.path == effective.entrypoint.first() }
                ?: return fail(
                    MALFORMED_MANIFEST,
                    "entrypoint '${effective.entrypoint.first()}' is not declared in files",
                )
        val proxyPath =
            containedPath(root, proxyEntry.path)
                ?: return fail(PATH_ESCAPE, "proxy entrypoint escapes the runtime root", proxyEntry.path)
        val proxyArgv =
            if (development) {
                listOf(interpreter!!, proxyPath.toString()) + effective.entrypoint.drop(1)
            } else {
                listOf(proxyPath.toString()) + effective.entrypoint.drop(1)
            }

        return ProxyRuntimeResolution.Resolved(
            ResolvedProxyRuntime(
                runtimeRoot = root,
                proxyArgv = proxyArgv,
                proxyDigest = proxyEntry.sha256,
                selfContained = effective.selfContained,
                development = development,
                bundleDigest = sha256Hex(manifestBytes),
            ),
        )
    }

    private fun selectPlatform(document: Map<String, Any?>): Map<String, Any?>? {
        if (document["schema_version"] != SUPPORTED_SCHEMA_VERSION) {
            throw ManifestParseException("unsupported proxy manifest schema_version")
        }
        val platforms = document["platforms"] as? List<*> ?: throw ManifestParseException("proxy manifest 'platforms' must be an array")
        if (platforms.isEmpty()) throw ManifestParseException("proxy manifest declares no platforms")
        return platforms
            .mapIndexed { index, item ->
                val map = item as? Map<*, *> ?: throw ManifestParseException("platforms[$index] must be an object")
                stringKeyedMap(map)
            }.firstOrNull { it["os"] == os && it["arch"] == arch }
    }

    private fun parseBundle(platform: Map<String, Any?>): BundleSpec {
        val selfContained = platform["self_contained"] as? Boolean ?: false
        val entrypoint = stringList(platform["entrypoint"], "entrypoint").filter { it.isNotEmpty() }
        if (entrypoint.isEmpty()) throw ManifestParseException("platform '$os-$arch' declares no entrypoint")
        val files = parseFiles(platform["files"], "files")
        return BundleSpec(selfContained = selfContained, entrypoint = entrypoint, files = files)
    }

    private fun parseFiles(
        value: Any?,
        field: String,
    ): List<FileSpec> {
        val list = value as? List<*> ?: throw ManifestParseException("$field must be an array")
        if (list.isEmpty()) throw ManifestParseException("$field must not be empty")
        return list.mapIndexed { index, item ->
            val map = item as? Map<*, *> ?: throw ManifestParseException("$field[$index] must be an object")
            val entry = stringKeyedMap(map)
            FileSpec(
                path = entry["path"] as? String ?: throw ManifestParseException("$field[$index].path is required"),
                sha256 = entry["sha256"] as? String ?: throw ManifestParseException("$field[$index].sha256 is required"),
                size = (entry["size"] as? Number)?.toLong() ?: throw ManifestParseException("$field[$index].size is required"),
                executable = entry["executable"] as? Boolean ?: false,
            )
        }
    }

    // ------------------------------------------------------------------
    // Verification (exploded + extracted)
    // ------------------------------------------------------------------

    private fun verifyBundle(
        root: Path,
        bundle: BundleSpec,
    ): ProxyRuntimeError? {
        val files = allFiles(bundle)
        val resolved = ArrayList<Pair<FileSpec, Path>>(files.size)
        for (file in files) {
            val contained =
                containedPath(root, file.path)
                    ?: return ProxyRuntimeError(PATH_ESCAPE, "declared path escapes the runtime root", file.path)
            if (!Files.isRegularFile(contained)) {
                return ProxyRuntimeError(ARTIFACT_MISSING, "declared file is missing", file.path)
            }
            if (!isLowercaseSha256(file.sha256)) {
                return ProxyRuntimeError(MALFORMED_MANIFEST, "declared sha256 is not 64 lowercase hex", file.path)
            }
            if (file.size < 0L) {
                return ProxyRuntimeError(MALFORMED_MANIFEST, "declared size must not be negative", file.path)
            }
            resolved += file to contained
        }
        if (resolved.size > 4 && hasher === ContentHasher.STREAMING) {
            val errors =
                resolved.parallelStream()
                    .map { (file, contained) ->
                        when (val verification = verifyFile(file, contained)) {
                            is FileVerification.Failed -> ProxyRuntimeError(verification.code, verification.message, file.path)
                            FileVerification.Passed -> null
                        }
                    }
                    .toList()
            return errors.firstOrNull { it != null }
        }
        for ((file, contained) in resolved) {
            when (val verification = verifyFile(file, contained)) {
                is FileVerification.Failed -> return ProxyRuntimeError(verification.code, verification.message, file.path)
                FileVerification.Passed -> Unit
            }
        }
        return null
    }

    private fun verifyFile(
        file: FileSpec,
        resolved: Path,
    ): FileVerification {
        val component =
            RuntimeComponent(
                componentId = file.path,
                path = file.path,
                sha256 = file.sha256,
                size = file.size,
                os = os,
                arch = arch,
                executable = file.path,
            )
        return when (val verification = RuntimeArtifactResolver.verifyFile(component, resolved, hasher)) {
            is VerificationResult.Passed -> FileVerification.Passed
            is VerificationResult.Failed ->
                when (verification.error.code) {
                    ResolutionErrorCode.ARTIFACT_MISSING ->
                        FileVerification.Failed(ARTIFACT_MISSING, verification.error.message)
                    else -> FileVerification.Failed(DIGEST_MISMATCH, verification.error.message)
                }
        }
    }

    // ------------------------------------------------------------------
    // Classpath extraction
    // ------------------------------------------------------------------

    /**
     * Extract the bundle into `<cacheRoot>/<name>` and return it once verified.
     *
     * The first verified copy is reused: `<name>` itself, else a repair copy
     * `<name>-r-<8 hex>` beside it, skipping the [rejected] roots (their digests did not
     * match). When none verifies (missing, resized or undeclared files, a wrong marker),
     * a fresh extraction is committed as `<name>`, or as a new repair copy when `<name>`
     * exists and fewer than [MAX_REPAIR_COPIES] repair copies do (otherwise it fails with
     * [ProxyRuntimeErrorCode.REPAIR_LIMIT_REACHED]). An existing copy is never moved or
     * deleted: on macOS and Linux that would succeed even while a proxy another project
     * window started from it is running, and that proxy would lose the files it loads
     * later. Extractions within this IDE are serialized per directory, and a concurrent
     * winner from another IDE process is reused.
     */
    private fun materialize(
        manifestBytes: ByteArray,
        bundle: BundleSpec,
        rejected: Set<Path> = emptySet(),
    ): Materialized {
        val location =
            when (val located = locateCache(manifestBytes)) {
                is CacheLocation.Found -> located
                is CacheLocation.Invalid -> return Materialized.Failed(located.error)
            }
        val normalizedRoot = location.root
        val cacheDir = location.dir
        val manifestDigest = location.manifestDigest
        synchronized(MATERIALIZE_LOCKS.computeIfAbsent(cacheDir.toString()) { Any() }) {
            for (candidate in cacheCandidates(normalizedRoot, cacheDir)) {
                if (candidate !in rejected && isCacheVerified(candidate, manifestDigest, bundle)) {
                    return Materialized.Ready(candidate)
                }
            }
            // A new copy would be one repair copy too many: do not extract it at all.
            repairLimit(normalizedRoot, cacheDir)?.let { return Materialized.Failed(it) }
            return extractAndCommit(normalizedRoot, cacheDir, manifestDigest, bundle)
        }
    }

    /** Where the bundle with [manifestBytes] is cached: `<cacheRoot>/<name>`. */
    private fun locateCache(manifestBytes: ByteArray): CacheLocation {
        val root =
            cacheRoot ?: return CacheLocation.Invalid(
                ProxyRuntimeError(EXTRACTION_FAILED, "no runtime cache root is configured for the packaged proxy"),
            )
        val normalizedRoot =
            try {
                root.toAbsolutePath().normalize()
            } catch (exception: Exception) {
                return CacheLocation.Invalid(
                    ProxyRuntimeError(EXTRACTION_FAILED, "the runtime cache root is not resolvable: ${exception.message}"),
                )
            }
        val manifestDigest = sha256Hex(manifestBytes)
        val cacheDir = normalizedRoot.resolve(cacheDirectoryName(manifestDigest)).normalize()
        if (!cacheDir.startsWith(normalizedRoot) || cacheDir == normalizedRoot) {
            return CacheLocation.Invalid(ProxyRuntimeError(PATH_ESCAPE, "the runtime cache directory escapes the cache root"))
        }
        return CacheLocation.Found(normalizedRoot, cacheDir, manifestDigest)
    }

    /** `<name>` first, then its repair copies `<name>-r-*` in name order. */
    private fun cacheCandidates(
        normalizedRoot: Path,
        cacheDir: Path,
    ): List<Path> = listOf(cacheDir) + repairCopies(normalizedRoot, cacheDir)

    /** The repair copies `<name>-r-*` beside [cacheDir], in name order. */
    private fun repairCopies(
        normalizedRoot: Path,
        cacheDir: Path,
    ): List<Path> {
        val prefix = cacheDir.fileName.toString() + REPAIR_INFIX
        return try {
            Files.list(normalizedRoot).use { entries ->
                entries.filter { it.fileName.toString().startsWith(prefix) }.sorted().toList()
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** [repairLimit] for the cache of [manifestBytes]; `null` when it cannot be located. */
    private fun repairLimit(manifestBytes: ByteArray): ProxyRuntimeError? =
        (locateCache(manifestBytes) as? CacheLocation.Found)?.let { repairLimit(it.root, it.dir) }

    /**
     * The [ProxyRuntimeErrorCode.REPAIR_LIMIT_REACHED] error when the next fresh extraction
     * would be a repair copy (`<name>` exists) and [MAX_REPAIR_COPIES] of them exist already,
     * else `null`. Every copy there failed verification, so another one would only add tens
     * of megabytes on each automatic retry.
     */
    private fun repairLimit(
        normalizedRoot: Path,
        cacheDir: Path,
    ): ProxyRuntimeError? {
        if (!Files.exists(cacheDir, LinkOption.NOFOLLOW_LINKS)) return null
        val repairs = repairCopies(normalizedRoot, cacheDir)
        if (repairs.size < MAX_REPAIR_COPIES) return null
        val name = cacheDir.fileName.toString()
        return ProxyRuntimeError(
            REPAIR_LIMIT_REACHED,
            "Code4Me could not keep a working copy of its research proxy: the ${repairs.size + 1} copies in " +
                "$normalizedRoot were each changed or had files removed after they were written. Security " +
                "software that quarantines new files can cause this. Ask for that folder to be allowed, close " +
                "the IDE, delete the folders named $name and $name$REPAIR_INFIX* there, then choose Prepare " +
                "agent again. Code4Me does not retry this on its own.",
            normalizedRoot.toString(),
        )
    }

    /**
     * Removes [copy], a cache copy this resolution committed itself and that then failed
     * verification. No proxy has started from it, so this is safe on every OS. A failed
     * delete is ignored: on Windows it means something holds a file, and [MAX_REPAIR_COPIES]
     * still bounds what is left behind.
     */
    private fun discardFreshCopy(copy: Path) {
        try {
            LockedFileRetry.run { deleteRecursively(copy) }
        } catch (_: Exception) {
            // Left in place; it fails verification and counts toward the repair limit.
        }
    }

    private fun extractAndCommit(
        normalizedRoot: Path,
        cacheDir: Path,
        manifestDigest: String,
        bundle: BundleSpec,
    ): Materialized {
        val temp =
            try {
                Files.createDirectories(normalizedRoot)
                Files.createTempDirectory(normalizedRoot, ".extract-")
            } catch (exception: Exception) {
                return Materialized.Failed(
                    ProxyRuntimeError(EXTRACTION_FAILED, "the runtime cache directory could not be created: ${exception.message}"),
                )
            }
        try {
            for (file in allFiles(bundle)) {
                val destination =
                    containedPath(temp, file.path)
                        ?: return Materialized.Failed(ProxyRuntimeError(PATH_ESCAPE, "declared path escapes the runtime root", file.path))
                destination.parent?.let {
                    try {
                        Files.createDirectories(it)
                    } catch (exception: Exception) {
                        return Materialized.Failed(
                            ProxyRuntimeError(EXTRACTION_FAILED, "could not create '${file.path}': ${exception.message}", file.path),
                        )
                    }
                }
                val source =
                    try {
                        resources.open(resourcePath(file.path))
                    } catch (exception: Exception) {
                        return Materialized.Failed(
                            ProxyRuntimeError(EXTRACTION_FAILED, "bundled resource could not be opened: ${exception.message}", file.path),
                        )
                    } ?: return Materialized.Failed(
                        ProxyRuntimeError(EXTRACTION_FAILED, "bundled resource is missing", file.path),
                    )
                val failure =
                    source.use { input ->
                        try {
                            Files.newOutputStream(
                                destination,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.TRUNCATE_EXISTING,
                                StandardOpenOption.WRITE,
                            ).use { sink -> copyAndVerify(input, sink, file) }
                        } catch (exception: Exception) {
                            ProxyRuntimeError(EXTRACTION_FAILED, "could not extract '${file.path}': ${exception.message}", file.path)
                        }
                    }
                if (failure != null) return Materialized.Failed(failure)
                if (file.executable) makeExecutable(destination)
            }
            try {
                Files.writeString(temp.resolve(MARKER_FILE), manifestDigest)
            } catch (exception: Exception) {
                return Materialized.Failed(ProxyRuntimeError(EXTRACTION_FAILED, "could not write the cache marker: ${exception.message}"))
            }
            val committed =
                when (val result = commit(temp, cacheDir, normalizedRoot, manifestDigest, bundle)) {
                    is Materialized.Ready -> result
                    is Materialized.Failed -> return result
                }
            if (isCacheVerified(committed.root, manifestDigest, bundle)) return committed
            // Something changed or removed a file right after the commit (antivirus, for
            // example). A copy this call committed has never been started: remove it.
            if (committed.fresh) discardFreshCopy(committed.root)
            return Materialized.Failed(ProxyRuntimeError(EXTRACTION_FAILED, "the extracted runtime cache could not be verified"))
        } finally {
            discardExtraction(temp)
        }
    }

    /**
     * Removes the unfinished extraction [temp] when it is still there (a commit moved it away
     * otherwise). Defender scans freshly written files and holds them open for a moment, so the
     * removal is retried like a locked file; a final failure is only logged and the directory is
     * left in place. Called from a `finally` block: it never replaces the resolution's result.
     */
    private fun discardExtraction(temp: Path) {
        if (!Files.exists(temp)) return
        LockedFileRetry.cleanUp { removeExtraction(temp) }?.let {
            val what = if (it is InterruptedException) "Removing the unfinished research proxy extraction at $temp was interrupted"
                else "Could not remove the unfinished research proxy extraction at $temp"
            log.warn("$what; it is left in place", it)
        }
    }

    /**
     * Move the verified extraction [temp] into place: as [cacheDir] when that does not exist
     * (or as the copy another IDE process committed there first), otherwise as a new repair
     * copy beside it, unless [MAX_REPAIR_COPIES] exist already. Nothing that exists is moved,
     * replaced or deleted. A copy moved into place here is [Materialized.Ready.fresh].
     */
    private fun commit(
        temp: Path,
        cacheDir: Path,
        normalizedRoot: Path,
        manifestDigest: String,
        bundle: BundleSpec,
    ): Materialized {
        if (!Files.exists(cacheDir, LinkOption.NOFOLLOW_LINKS)) {
            try {
                moveDirectory(temp, cacheDir)
                return Materialized.Ready(cacheDir, fresh = true)
            } catch (exception: Exception) {
                if (!Files.exists(cacheDir, LinkOption.NOFOLLOW_LINKS)) {
                    return Materialized.Failed(
                        ProxyRuntimeError(EXTRACTION_FAILED, "the runtime cache could not be committed: ${exception.message}"),
                    )
                }
                // Another IDE process committed the same bundle first; reuse it if it verifies.
                if (isCacheVerified(cacheDir, manifestDigest, bundle)) return Materialized.Ready(cacheDir)
            }
        }
        repairLimit(normalizedRoot, cacheDir)?.let { return Materialized.Failed(it) }
        val repair =
            normalizedRoot.resolve(cacheDir.fileName.toString() + REPAIR_INFIX + UUID.randomUUID().toString().take(REPAIR_SUFFIX_LENGTH))
        return try {
            moveDirectory(temp, repair)
            Materialized.Ready(repair, fresh = true)
        } catch (exception: Exception) {
            Materialized.Failed(ProxyRuntimeError(EXTRACTION_FAILED, "the runtime cache could not be committed: ${exception.message}"))
        }
    }

    /** Rename a directory in the same parent; Windows may refuse while Defender scans it. */
    private fun moveDirectory(
        source: Path,
        target: Path,
    ) {
        LockedFileRetry.run {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, target)
            }
        }
    }

    /**
     * A cache is trusted only when its marker records [manifestDigest], every declared
     * file is a regular file of the declared size, and nothing else is there: no
     * undeclared file (for example a planted `telemetry-acp-proxy._pth`, read before
     * `python313._pth`, or a `lib/<pkg>` folder shadowing `lib.zip`), no link and no
     * directory that holds no declared file (D4, as the agent installer checks).
     * Callers verify every digest afterwards.
     */
    private fun isCacheVerified(
        cacheDir: Path,
        manifestDigest: String,
        bundle: BundleSpec,
    ): Boolean {
        if (Files.isSymbolicLink(cacheDir) || !Files.isDirectory(cacheDir, LinkOption.NOFOLLOW_LINKS)) return false
        val marker = cacheDir.resolve(MARKER_FILE)
        if (!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) return false
        val recorded =
            try {
                Files.readString(marker).trim()
            } catch (_: Exception) {
                return false
            }
        if (recorded != manifestDigest) return false
        for (file in allFiles(bundle)) {
            val path = containedPath(cacheDir, file.path) ?: return false
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return false
            try {
                if (Files.size(path) != file.size) return false
            } catch (_: Exception) {
                return false
            }
        }
        return containsOnlyDeclaredEntries(cacheDir, bundle)
    }

    private fun containsOnlyDeclaredEntries(
        cacheDir: Path,
        bundle: BundleSpec,
    ): Boolean {
        val declaredFiles = allFiles(bundle).mapTo(HashSet()) { it.path } + MARKER_FILE
        val declaredDirectories = HashSet<String>()
        for (path in declaredFiles) {
            var separator = path.lastIndexOf('/')
            while (separator > 0) {
                declaredDirectories += path.substring(0, separator)
                separator = path.lastIndexOf('/', separator - 1)
            }
        }
        return try {
            Files.walk(cacheDir).use { entries ->
                entries.allMatch { entry ->
                    if (entry == cacheDir) return@allMatch true
                    val relative = cacheDir.relativize(entry).toString().replace('\\', '/')
                    when {
                        Files.isSymbolicLink(entry) -> false
                        // A development source runtime is run by a host interpreter, which
                        // writes bytecode caches beside the sources it imports.
                        !bundle.selfContained && relative.split('/').contains("__pycache__") -> true
                        Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) -> relative in declaredDirectories
                        else -> relative in declaredFiles
                    }
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun cacheDirectoryName(manifestDigest: String): String =
        if (os == WINDOWS) manifestDigest.take(WINDOWS_CACHE_NAME_LENGTH) else manifestDigest

    private fun copyAndVerify(
        source: InputStream,
        sink: OutputStream,
        file: FileSpec,
    ): ProxyRuntimeError? {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var count = 0L
        while (true) {
            val read = source.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            sink.write(buffer, 0, read)
            count += read
        }
        if (count != file.size) {
            return ProxyRuntimeError(
                DIGEST_MISMATCH,
                "bundled resource size $count does not match declared ${file.size}",
                file.path,
            )
        }
        val actual = bytesToHex(digest.digest())
        if (actual != file.sha256) {
            return ProxyRuntimeError(DIGEST_MISMATCH, "bundled resource sha256 does not match the manifest", file.path)
        }
        return null
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = HEX_CHARS[v ushr 4]
            hex[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(hex)
    }

    private fun makeExecutable(path: Path) {
        try {
            val permissions = Files.getPosixFilePermissions(path).toMutableSet()
            permissions += PosixFilePermission.OWNER_EXECUTE
            permissions += PosixFilePermission.GROUP_EXECUTE
            permissions += PosixFilePermission.OTHERS_EXECUTE
            Files.setPosixFilePermissions(path, permissions)
        } catch (_: UnsupportedOperationException) {
            path.toFile().setExecutable(true, false)
        } catch (_: Exception) {
            path.toFile().setExecutable(true, false)
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Resolve [relative] under [root] with containment; `null` when it escapes. */
    private fun containedPath(
        root: Path,
        relative: String,
    ): Path? {
        if (pathSafety(relative) != null) return null
        val component =
            RuntimeComponent(
                componentId = relative,
                path = relative,
                sha256 = PLACEHOLDER_DIGEST,
                size = 1L,
                os = os,
                arch = arch,
                executable = relative,
            )
        return when (val resolution = RuntimeArtifactResolver.resolveUnderRoot(root, component)) {
            is PathResolution.Contained -> resolution.path
            is PathResolution.Rejected -> null
        }
    }

    private fun stringList(
        value: Any?,
        field: String,
    ): List<String> =
        (value as? List<*>)?.map { it as? String ?: throw ManifestParseException("$field must contain only strings") }
            ?: throw ManifestParseException("'$field' must be an array")

    private fun resourcePath(relative: String): String = "$RESOURCE_BASE/$relative"

    private fun allFiles(bundle: BundleSpec): List<FileSpec> = bundle.files.distinct()

    private fun fail(
        code: ProxyRuntimeErrorCode,
        message: String,
        path: String? = null,
    ): ProxyRuntimeResolution = ProxyRuntimeResolution.Failed(ProxyRuntimeError(code, message, path))

    private class ManifestParseException(message: String) : IllegalArgumentException(message)

    private data class FileSpec(
        val path: String,
        val sha256: String,
        val size: Long,
        val executable: Boolean,
    )

    private data class BundleSpec(
        val selfContained: Boolean,
        val entrypoint: List<String>,
        val files: List<FileSpec>,
    )

    private sealed interface FileVerification {
        object Passed : FileVerification

        data class Failed(val code: ProxyRuntimeErrorCode, val message: String) : FileVerification
    }

    private sealed interface Materialized {
        /** [fresh]: this call extracted and committed [root] itself, so no proxy has started from it. */
        data class Ready(val root: Path, val fresh: Boolean = false) : Materialized

        data class Failed(val error: ProxyRuntimeError) : Materialized
    }

    private sealed interface CacheLocation {
        /** The bundle's cache directory [dir] under the normalized cache [root]. */
        data class Found(val root: Path, val dir: Path, val manifestDigest: String) : CacheLocation

        data class Invalid(val error: ProxyRuntimeError) : CacheLocation
    }

    companion object {
        private val log = Logger.getInstance(PackagedProxyRuntimeResolver::class.java)

        private fun deleteRecursively(root: Path) {
            if (!Files.exists(root)) return
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }

        const val SUPPORTED_SCHEMA_VERSION: String = "1"

        /** Classpath prefix of the bundled runtime, including the leading slash. */
        const val RESOURCE_BASE: String = "/research-runtime"

        /** Absolute classpath path of the bundled manifest. */
        const val MANIFEST_RESOURCE: String = "$RESOURCE_BASE/${ResearchRuntimeLocation.MANIFEST_FILE}"

        private const val MARKER_FILE = ".code4me-verified"
        private const val PLACEHOLDER_DIGEST = "0000000000000000000000000000000000000000000000000000000000000000"
        private const val WINDOWS = "windows"
        private const val PROXY_COMPONENT = "Code4Me research proxy"

        /**
         * Windows cache directory name length: a 16-hex (64-bit) prefix of the manifest
         * digest. It only has to avoid accidental collisions between this plugin's own
         * bundles; the marker records the full digest and every file is verified.
         */
        internal const val WINDOWS_CACHE_NAME_LENGTH: Int = 16

        /** One extraction at a time per cache directory within this IDE process. */
        private val MATERIALIZE_LOCKS = ConcurrentHashMap<String, Any>()

        /** A repair copy is `<name>-r-<8 hex>`, short enough for the Windows path budget. */
        internal const val REPAIR_INFIX: String = "-r-"
        private const val REPAIR_SUFFIX_LENGTH = 8

        /** How many fresh copies one resolution extracts after a damaged one before it gives up. */
        private const val MAX_REJECTED_CACHES = 3

        /** How many cached copies (damaged or fresh) one resolution steps past at most. */
        private const val MAX_RESOLUTION_STEPS = 16

        /**
         * The most repair copies `<name>-r-*` beside `<name>`. Each holds a whole bundle (tens of
         * megabytes) and the activation retries a runtime failure every few minutes, so a cause
         * that damages every new copy must stop at this many instead of filling the disk.
         */
        internal const val MAX_REPAIR_COPIES: Int = 2

        /** Lookup table for fast lowercase hex encoding without String.format. */
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        /** Default extraction cache: `<system>/code4me/research-runtime`. */
        fun defaultCacheRoot(): Path? =
            try {
                Path.of(PathManager.getSystemPath(), "code4me", "research-runtime")
            } catch (_: Exception) {
                null
            } catch (_: LinkageError) {
                null
            }

        /** A resolver for the plugin's own staged/classpath runtime (or a fail-closed one). */
        fun forPlugin(
            allowDevelopmentRuntime: Boolean = false,
            developmentInterpreter: String? = null,
        ): PackagedProxyRuntimeResolver =
            PackagedProxyRuntimeResolver(
                explodedRoot = ResearchRuntimeLocation.locate(),
                devRuntime = DevelopmentRuntime(allowDevelopmentRuntime, developmentInterpreter),
            )
    }
}
