package me.code4me.services.agent

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.diagnostic.thisLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.InputStream
import java.io.FileNotFoundException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream
import java.util.zip.ZipFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl

data class RuntimeArtifact(
    val runtimeId: String,
    val version: String,
    val platform: String,
    val architecture: String,
    val archive: String,
    val sha256: String,
    val executable: String,
    val managedProtocol: String,
    /** Optional `adapter.digest` the recipe declares; `null` when it declares none. */
    val adapterDigest: String? = null,
    val downloadUrl: String? = null,
    val size: Long = 0,
)

sealed interface RuntimeInstallResult {
    data class Ready(val executable: Path, val artifact: RuntimeArtifact) : RuntimeInstallResult
    data class Unavailable(val message: String) : RuntimeInstallResult

    /**
     * @property repairable `false` when Repair cannot help (for example a Windows install path
     * that is too long), so the participant is not told the runtime is corrupted.
     */
    data class Failed(val message: String, val retryable: Boolean = false, val repairable: Boolean = true) : RuntimeInstallResult
}

/**
 * Verifies and installs the exact platform archive without executing it.
 *
 * @param windows Windows-specific safeguards: a short repair directory name and the
 * [WindowsPathLimit] guard. Defaults to the host; tests pass it explicitly.
 * @param removeTemporary removes a temporary download or staging tree if it is still present
 * ([discardTemporary]); tests inject a failing one.
 */
class ManagedRuntimeInstaller(
    private val installRoot: Path = Path.of(PathManager.getSystemPath(), "code4me", "runtimes"),
    private val downloadClient: Call.Factory = DOWNLOAD_CLIENT,
    private val windows: Boolean = platformId() == "windows",
    private val removeTemporary: (Path) -> Unit = { deleteTreeIfPresent(it) },
    private val resourceLoader: (String) -> InputStream? = { ManagedRuntimeInstaller::class.java.getResourceAsStream(it) },
) {
    private val log = thisLogger()
    private val json = Json { ignoreUnknownKeys = true }

    fun ensureInstalled(repair: Boolean = false): RuntimeInstallResult {
        val artifact = try {
            selectArtifact()
        } catch (e: Exception) {
            return RuntimeInstallResult.Failed("The bundled Code4Me runtime manifest is invalid: ${e.message}")
        } ?: return RuntimeInstallResult.Unavailable("No runtime is bundled for ${platformId()}/${architectureId()}.")
        return ensureInstalled(artifact, repair)
    }

    /**
     * With [requirePublicRelease] (the study path) a verified cache entry is used as is, and a
     * cache miss is filled only from the artifact's exact canonical GitHub Release URL, never
     * from an archive bundled in the plugin.
     */
    fun ensureInstalled(
        artifact: RuntimeArtifact,
        repair: Boolean = false,
        progress: (Long, Long) -> Unit = { _, _ -> },
        isCurrent: () -> Boolean = { true },
        requirePublicRelease: Boolean = false,
    ): RuntimeInstallResult {
        if (artifact.runtimeId != SUPPORTED_RUNTIME_ID || artifact.managedProtocol != SUPPORTED_MANAGED_PROTOCOL) {
            return RuntimeInstallResult.Failed("This study's agent requires a newer Code4Me plugin.")
        }
        if (artifact.platform != platformId() || artifact.architecture != architectureId()) {
            return RuntimeInstallResult.Unavailable("This study has no agent for ${platformId()}/${architectureId()}.")
        }
        if (!artifact.sha256.matches(Regex("[0-9a-fA-F]{64}")) || !artifact.version.matches(Regex("[A-Za-z0-9][A-Za-z0-9.+_-]{0,127}")) || artifact.size < 0 || artifact.executable.isBlank() || Path.of(artifact.executable).isAbsolute) {
            return RuntimeInstallResult.Failed("The study's runtime identity is invalid.")
        }
        val lock = INSTALL_LOCKS.computeIfAbsent(installRoot.toAbsolutePath().normalize().toString() + artifact.sha256.lowercase()) { ReentrantLock() }
        var locked = false
        return try {
            while (!locked) {
                if (!isCurrent()) throw CancellationException("Agent preparation cancelled.")
                locked = lock.tryLock(100, TimeUnit.MILLISECONDS)
            }
            val archive = prepareArchive(artifact, progress, isCurrent, requirePublicRelease)
            val actualChecksum = artifact.sha256.lowercase()
            val artifactRoot = installRoot.resolve(artifact.runtimeId)
            val baseDestination = artifactRoot.resolve("${artifact.version}-${actualChecksum.take(12)}")
            // Windows counts every character of the install path against its 248-character
            // load limit, so a repaired install there gets a short random suffix.
            val repairPrefix = "${baseDestination.fileName}${if (windows) WINDOWS_REPAIR_INFIX else REPAIR_INFIX}"
            val valid = !repair && isValidInstall(baseDestination, artifact, actualChecksum, archive)
            if (valid) return readyUnlessPathTooLong(baseDestination, artifact)
            if (!repair && Files.isDirectory(artifactRoot)) {
                val repaired = Files.list(artifactRoot).use { paths ->
                    paths.filter { it.fileName.toString().startsWith(repairPrefix) &&
                        isValidInstall(it, artifact, actualChecksum, archive) }.findFirst().orElse(null)
                }
                if (repaired != null) return readyUnlessPathTooLong(repaired, artifact)
            }
            val repairSuffix = UUID.randomUUID().toString().let { if (windows) it.take(8) else it }
            val destination = if (!Files.exists(baseDestination)) baseDestination
                else artifactRoot.resolve(repairPrefix + repairSuffix)
            val executable = destination.resolve(artifact.executable).normalize()
            require(executable.startsWith(destination) && !Path.of(artifact.executable).isAbsolute) { "Unsafe runtime executable path." }
            Files.createDirectories(destination.parent)
            val staging = Files.createTempDirectory(destination.parent, ".${artifact.version}-install-")
            try {
                val extraction = Files.newInputStream(archive).use {
                    extractZip(it, staging, artifact.executable, isCurrent)
                }
                var stagedExecutable = staging.resolve(artifact.executable).normalize()
                if (!stagedExecutable.startsWith(staging) || !Files.isRegularFile(stagedExecutable)) {
                    // Tolerate non-flat archives (bundle dir as top-level entry,
                    // possibly alongside flat entries): relocate the directory
                    // holding the executable to the staging root so the installed
                    // layout stays flat (executable beside _internal/).
                    stagedExecutable = relocateExecutableRoot(staging, artifact.executable)
                }
                if (!stagedExecutable.startsWith(staging) || !Files.isRegularFile(stagedExecutable)) {
                    val detail =
                        describeStaging(
                            staging,
                            artifact.executable,
                            extraction.entryCount,
                            extraction.extractedBytes,
                            extraction.sawExecutableEntry,
                        )
                    log.warn("Managed runtime archive layout unexpected: $detail")
                    require(false) {
                        "Runtime archive does not contain ${artifact.executable} $detail. " +
                            "Full detail is in idea.log; use Repair agent after updating the plugin."
                    }
                }
                require(stagedExecutable.toFile().setExecutable(true, true) || Files.isExecutable(stagedExecutable)) {
                    "The runtime executable could not be marked executable."
                }
                check(isCurrent()) { "Agent preparation cancelled." }
                Files.writeString(staging.resolve(INSTALL_MARKER), actualChecksum)
                if (windows) {
                    WindowsPathLimit.problem(staging, AGENT_COMPONENT, installedAt = destination)?.let {
                        log.warn("Managed runtime install path is too long: $it")
                        return RuntimeInstallResult.Failed(it, retryable = false, repairable = false)
                    }
                }
                // Defender scans a freshly extracted tree and holds its files open for a moment.
                LockedFileRetry.run {
                    try { Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE) }
                    catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(staging, destination) }
                }
                RuntimeInstallResult.Ready(executable, artifact)
            } finally {
                discardTemporary(staging)
            }
        } catch (e: Exception) {
            if (e !is CancellationException) log.warn("Managed runtime installation failed", e)
            if (e is FileNotFoundException) RuntimeInstallResult.Unavailable(e.message.orEmpty())
            else RuntimeInstallResult.Failed(e.message ?: "The study's agent could not be prepared.",
                retryable = e is java.io.IOException && e !is java.util.zip.ZipException)
        } finally {
            if (locked) lock.unlock()
        }
    }

    /** A verified install, unless Windows could not load it from this deep a folder. */
    private fun readyUnlessPathTooLong(installation: Path, artifact: RuntimeArtifact): RuntimeInstallResult {
        if (windows) {
            WindowsPathLimit.problem(installation, AGENT_COMPONENT)?.let {
                log.warn("Managed runtime install path is too long: $it")
                return RuntimeInstallResult.Failed(it, retryable = false, repairable = false)
            }
        }
        return RuntimeInstallResult.Ready(installation.resolve(artifact.executable), artifact)
    }

    private fun prepareArchive(
        artifact: RuntimeArtifact,
        progress: (Long, Long) -> Unit,
        isCurrent: () -> Boolean,
        requirePublicRelease: Boolean,
    ): Path {
        val archives = installRoot.resolve(artifact.runtimeId).resolve("archives")
        Files.createDirectories(archives)
        val archive = archives.resolve("${artifact.sha256.lowercase()}.zip")
        if (Files.isRegularFile(archive) && (artifact.size == 0L || Files.size(archive) == artifact.size) &&
            Files.newInputStream(archive).use(::sha256) == artifact.sha256.lowercase()) return archive
        val temporary = Files.createTempFile(archives, ".download-", ".part")
        try {
            val bundled = if (requirePublicRelease) null else
                runCatching { selectArtifact() }.getOrNull()?.takeIf { it.sha256.equals(artifact.sha256, ignoreCase = true) }
            val input = bundled?.let { resourceLoader("/${it.archive}") }
            val computedDigest =
                if (input != null) input.use { copyArchive(it, temporary, artifact, progress, isCurrent) }
                else downloadArchive(artifact, temporary, progress, isCurrent)
            require(artifact.size == 0L || Files.size(temporary) == artifact.size) { "The agent archive size does not match the study release." }
            require(computedDigest == artifact.sha256.lowercase()) { "The agent archive failed checksum verification." }
            LockedFileRetry.run { Files.move(temporary, archive, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE) }
            return archive
        } finally {
            discardTemporary(temporary)
        }
    }

    /**
     * Removes a temporary download or staging tree when it is still there. Defender scans freshly
     * written files and holds them open for a moment, so the removal is retried like a locked file;
     * a final failure is only logged. Called from `finally` blocks: a failed cleanup must never
     * replace the install's result or error (for example a path-too-long failure that Repair
     * cannot fix).
     */
    private fun discardTemporary(path: Path) {
        LockedFileRetry.cleanUp { removeTemporary(path) }?.let {
            val what = if (it is InterruptedException) "Removing the temporary agent files at $path was interrupted"
                else "Could not remove the temporary agent files at $path"
            log.warn("$what; they are left in place", it)
        }
    }

    private fun publicReleaseUrl(artifact: RuntimeArtifact): okhttp3.HttpUrl {
        val url = artifact.downloadUrl?.toHttpUrl()
            ?: throw FileNotFoundException("The study's agent has no public GitHub Release URL. Contact the research team.")
        require(url.scheme == "https" && url.host == "github.com" && url.username.isEmpty() && url.password.isEmpty() &&
            url.query == null && url.fragment == null && url.pathSegments.size == 6 &&
            url.pathSegments[0].equals(RELEASE_OWNER, ignoreCase = true) && url.pathSegments[1].equals(RELEASE_REPOSITORY, ignoreCase = true) &&
            url.pathSegments.subList(2, 4) == listOf("releases", "download") && url.pathSegments[4] != "latest" &&
            url.pathSegments.all { it.isNotEmpty() && it != "." && it != ".." && '/' !in it } && url.pathSegments.last() == Path.of(artifact.archive).fileName.toString()) {
            "The study's agent must come from an exact public GitHub release asset of $RELEASE_OWNER/$RELEASE_REPOSITORY."
        }
        return url
    }

    private fun downloadArchive(artifact: RuntimeArtifact, destination: Path, progress: (Long, Long) -> Unit, isCurrent: () -> Boolean): String {
        var url = publicReleaseUrl(artifact)
        repeat(6) {
            if (!isCurrent()) throw CancellationException("Agent preparation cancelled.")
            require(url.scheme == "https" && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() && url.host in DOWNLOAD_HOSTS) { "Untrusted agent download redirect." }
            downloadClient.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (response.isRedirect) {
                    url = url.resolve(response.header("Location") ?: error("Agent download redirect has no location."))
                        ?: error("Agent download redirect is invalid.")
                } else {
                    if (response.code == 429 || response.code >= 500) throw java.io.IOException("Agent download failed (HTTP ${response.code}). Please retry.")
                    require(response.isSuccessful) { "Agent download failed (HTTP ${response.code}). Choose Retry to try again." }
                    val body = response.body ?: error("The agent download is empty.")
                    return body.byteStream().use { copyArchive(it, destination, artifact, progress, isCurrent) }
                }
            }
        }
        error("Too many agent download redirects.")
    }

    private fun copyArchive(input: InputStream, destination: Path, artifact: RuntimeArtifact, progress: (Long, Long) -> Unit, isCurrent: () -> Boolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newOutputStream(destination).use { output ->
            val buffer = ByteArray(65_536)
            var written = 0L
            var lastReported = 0L
            while (true) {
                if (!isCurrent()) throw CancellationException("Agent preparation cancelled.")
                val read = input.read(buffer)
                if (read < 0) break
                written += read
                require(written <= MAX_ARCHIVE_BYTES && (artifact.size == 0L || written <= artifact.size)) { "The agent archive exceeds its declared size." }
                output.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                if (written - lastReported >= 262_144L || written == artifact.size) {
                    progress(written, artifact.size)
                    lastReported = written
                }
            }
            if (written > lastReported) progress(written, artifact.size)
        }
        return toHex(digest.digest())
    }

    internal fun selectArtifact(): RuntimeArtifact? {
        val manifest = resourceLoader(MANIFEST_RESOURCE)?.bufferedReader()?.use { it.readText() } ?: return null
        val root = json.parseToJsonElement(manifest).jsonObject
        require(root.getValue("manifest_version").jsonPrimitive.content == SUPPORTED_MANIFEST_VERSION) {
            "Unsupported runtime manifest version."
        }
        require(root.getValue("managed_protocol_version").jsonPrimitive.content == SUPPORTED_MANAGED_PROTOCOL) {
            "Unsupported managed protocol version."
        }
        // The server recipe declares the adapter once at the top level; the
        // per-artifact block (when present) wins.
        val recipeAdapterDigest = root["adapter"]?.jsonObject?.get("digest")?.jsonPrimitive?.content
        return root["artifacts"]?.jsonArray?.map { element ->
            val item = element.jsonObject
            RuntimeArtifact(
                runtimeId = item.getValue("runtime_id").jsonPrimitive.content,
                version = item.getValue("version").jsonPrimitive.content,
                platform = item.getValue("platform").jsonPrimitive.content,
                architecture = item.getValue("architecture").jsonPrimitive.content,
                archive = item.getValue("archive").jsonPrimitive.content,
                sha256 = item.getValue("sha256").jsonPrimitive.content,
                executable = item.getValue("executable").jsonPrimitive.content,
                managedProtocol = item.getValue("managed_protocol").jsonPrimitive.content,
                size = item["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                downloadUrl = item["download_url"]?.jsonPrimitive?.content,
                adapterDigest = item["adapter"]?.jsonObject?.get("digest")?.jsonPrimitive?.content
                    ?: recipeAdapterDigest,
            )
        }?.firstOrNull { it.platform == platformId() && it.architecture == architectureId() }
            ?.also { artifact ->
                require(artifact.runtimeId == SUPPORTED_RUNTIME_ID) { "Unsupported managed runtime ID." }
                require(artifact.managedProtocol == SUPPORTED_MANAGED_PROTOCOL) {
                    "Runtime artifact uses an unsupported managed protocol."
                }
            }
    }

    private fun isValidInstall(destination: Path, artifact: RuntimeArtifact, checksum: String, archive: Path): Boolean = runCatching {
        val marker = destination.resolve(INSTALL_MARKER)
        if (!Files.isDirectory(destination) || Files.readString(marker).trim() != checksum) return false
        if (!Files.isExecutable(destination.resolve(artifact.executable))) return false
        // Single directory walk checks for symlinks and collects all installed files.
        val installedFiles = HashSet<Path>()
        var sawSymlink = false
        Files.walk(destination).use { paths ->
            val iterator = paths.iterator()
            while (iterator.hasNext()) {
                val p = iterator.next()
                if (Files.isSymbolicLink(p)) {
                    sawSymlink = true
                    break
                }
                if (!Files.isDirectory(p) && p != marker) {
                    installedFiles.add(p)
                }
            }
        }
        if (sawSymlink) return false
        ZipFile(archive.toFile()).use { zip ->
            val entries = zip.entries().asSequence().filterNot { it.isDirectory }.toList()
            if (entries.size != installedFiles.size) return false
            val executableEntry = entries.firstOrNull { it.name == artifact.executable }
                ?: entries.filter { it.name.endsWith("/${artifact.executable}") && Path.of(it.name).nameCount <= 3 }.singleOrNull()
                ?: return false
            val prefix = executableEntry.name.removeSuffix(artifact.executable)
            val expected = HashSet<Path>(entries.size)
            val buffer = ByteArray(65_536)
            for (entry in entries) {
                val relative = if (prefix.isNotEmpty() && entry.name.startsWith(prefix)) entry.name.removePrefix(prefix) else entry.name
                val file = destination.resolve(relative).normalize()
                if (!file.startsWith(destination) || file !in installedFiles || !Files.isRegularFile(file)) return false
                if (entry.size >= 0L && Files.size(file) != entry.size) return false
                if (zip.getInputStream(entry).use { sha256(it, buffer) } != Files.newInputStream(file).use { sha256(it, buffer) }) return false
                expected.add(file)
            }
            expected.size == installedFiles.size
        }
    }.getOrDefault(false)

    private data class Extraction(
        val entryCount: Int,
        val extractedBytes: Long,
        val sawExecutableEntry: Boolean,
    )

    private fun extractZip(input: InputStream, destination: Path, executable: String, isCurrent: () -> Boolean): Extraction {
        var count = 0
        var extractedBytes = 0L
        var sawExecutableEntry = false
        val written = mutableSetOf<Path>()
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                if (!isCurrent()) throw CancellationException("Agent preparation cancelled.")
                val entry = zip.nextEntry ?: break
                count++
                require(count <= MAX_ARCHIVE_ENTRIES) { "Runtime archive contains too many entries." }
                // Normalize the entry name the same way the lookup does, so a
                // "./" prefix or stray separators can't hide the executable.
                val cleanName = entry.name.trim().trimStart('.', '/')
                if (cleanName == executable) sawExecutableEntry = true
                val output = destination.resolve(entry.name).normalize()
                require(output.startsWith(destination)) { "Runtime archive contains an unsafe path: ${entry.name}" }
                if (entry.isDirectory) Files.createDirectories(output)
                else {
                    require(written.add(output)) { "Runtime archive contains duplicate file paths: ${entry.name}" }
                    Files.createDirectories(output.parent)
                    Files.newOutputStream(output).use { target ->
                        extractedBytes = copyBounded(zip, target, extractedBytes, isCurrent)
                    }
                }
                zip.closeEntry()
            }
        }
        return Extraction(count, extractedBytes, sawExecutableEntry)
    }

    private fun copyBounded(input: InputStream, output: OutputStream, alreadyWritten: Long, isCurrent: () -> Boolean): Long {
        var total = alreadyWritten
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            if (!isCurrent()) throw CancellationException("Agent preparation cancelled.")
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= MAX_EXTRACTED_BYTES) { "Runtime archive expands beyond the installation limit." }
            output.write(buffer, 0, read)
        }
        return total
    }

    private fun relocateExecutableRoot(staging: Path, executable: String): Path {
        val matches = findExecutable(staging, executable, maxDepth = 3)
        if (matches.size != 1) return staging.resolve(executable).normalize()
        val holder = matches.single().parent
        if (holder == staging) return staging.resolve(executable).normalize()
        Files.list(holder).use { stream ->
            stream.forEach { child ->
                Files.move(
                    child,
                    staging.resolve(child.fileName.toString()),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }
        deleteTreeIfPresent(holder)
        return staging.resolve(executable).normalize()
    }

    private fun findExecutable(staging: Path, executable: String, maxDepth: Int): List<Path> =
        runCatching {
            Files.walk(staging, maxDepth).use { stream ->
                stream.filter { it.fileName.toString() == executable && Files.isRegularFile(it) }.toList()
            }
        }.getOrDefault(emptyList())

    private fun describeStaging(
        staging: Path,
        executable: String,
        entryCount: Int,
        byteSize: Long,
        sawExecutableEntry: Boolean,
    ): String {
        // Type markers (no-follow for links): "/" directory, "@" symlink,
        // "*" regular file, "?" anything else (fifo/socket/device).
        val top =
            runCatching {
                Files.list(staging).use { stream ->
                    stream.map { child ->
                        val name = child.fileName.toString()
                        val marker =
                            when {
                                Files.isDirectory(child) -> "/"
                                Files.isSymbolicLink(child) -> "@"
                                Files.isRegularFile(child) -> "*"
                                else -> "?"
                            }
                        name + marker
                    }.sorted().toList()
                }
            }.getOrDefault(emptyList()).take(8).joinToString(",")
        val walkError = findExecutableError(staging, executable)
        val found = findExecutable(staging, executable, maxDepth = 4).size
        val self = probeInfo(staging.resolve(executable))
        return "(entries: $entryCount, bytes: $byteSize, top: $top, found: $found, " +
            "sawEntry: $sawExecutableEntry, self: $self, walkError: $walkError)"
    }

    private fun findExecutableError(staging: Path, executable: String): String =
        try {
            Files.walk(staging, 4).use { stream ->
                stream.filter { it.fileName.toString() == executable }.forEach { _ -> }
            }
            "none"
        } catch (e: Exception) {
            "${e::class.simpleName}: ${e.message?.take(120)}"
        }

    private fun probeInfo(path: Path): String =
        runCatching {
            val attrs =
                Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java)
            "exists=${Files.exists(path)} dir=${attrs.isDirectory} reg=${attrs.isRegularFile} " +
                "link=${attrs.isSymbolicLink} other=${attrs.isOther} size=${attrs.size()} " +
                "readable=${Files.isReadable(path)} writable=${Files.isWritable(path)} " +
                "target=${runCatching { Files.readSymbolicLink(path)?.toString() }.getOrNull()}"
        }.getOrElse { "unreadable: ${it::class.simpleName}: ${it.message?.take(120)}" }

    private fun sha256(input: InputStream, buffer: ByteArray = ByteArray(65_536)): String {
        val digest = MessageDigest.getInstance("SHA-256")
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return toHex(digest.digest())
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hex[v ushr 4]
            out[i * 2 + 1] = hex[v and 0x0F]
        }
        return String(out)
    }

    companion object {
        private fun deleteTreeIfPresent(root: Path) {
            if (!Files.exists(root)) return
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }

        /** Optional file beside the runtime executable listing the arguments that go before the agent's own. */
        internal const val LAUNCH_DESCRIPTOR = "code4me-launch.json"

        /**
         * The arguments that start a packaged runtime. The Windows runtime is the
         * PSF-signed embeddable python.exe renamed to code4me2-agent.exe, which needs
         * `-I -B -X utf8 -m code4me2_agent` first. The descriptor is part of the
         * verified install, so the archive checksum covers it like every other file.
         */
        internal fun launchArgs(executable: Path): List<String> {
            val descriptor = executable.resolveSibling(LAUNCH_DESCRIPTOR)
            if (!Files.isRegularFile(descriptor)) return emptyList()
            val document = runCatching { Json.parseToJsonElement(Files.readString(descriptor)).jsonObject }.getOrNull()
            val args = (document?.get("args") as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
            // The JSON number 1 only: the string "1" is refused, as the release tooling and Gradle do.
            val schemaVersion = (document?.get("schema_version") as? JsonPrimitive)?.takeUnless { it.isString }
            require(
                schemaVersion?.intOrNull == 1 &&
                    args != null && args.size in 1..16 && args.all { !it.isNullOrEmpty() && '\u0000' !in it },
            ) { "The Code4Me runtime launch descriptor is invalid." }
            return args.map { it!! }
        }

        /** Self-checks the runtime at [executable], reading its launch descriptor. */
        internal fun selfCheck(executable: Path, expectedVersion: String? = null): String? {
            val launch =
                try {
                    listOf(executable.toString()) + launchArgs(executable)
                } catch (e: Exception) {
                    logger().warn("Managed runtime self-check could not start", e)
                    return "The bundled Code4Me runtime could not start (${e.message ?: "unknown error"})."
                }
            return selfCheck(launch, expectedVersion)
        }

        /**
         * Runs `launch + --self-check`, where [launch] is the already-resolved launch command:
         * the executable followed by its descriptor arguments, without `--managed`. Only stdout is
         * parsed (warnings on stderr or before the JSON line are tolerated). An Application Control
         * block, whether Windows refused the process or a bundled native module inside it, maps to
         * [APPLICATION_CONTROL_BLOCKED].
         *
         * On Windows a check that times out (and only that) runs once more in a new process, with
         * the same bound, after the first one's process tree was stopped. Smart App Control can
         * spend about 10 s on its cloud lookup of each native file it has not seen before, so a
         * release's first start may need longer than [timeoutMs]; the verdicts it reached are
         * cached, so the second start is fast. When the second check times out too, the result is
         * [SELF_CHECK_SLOW_START]. A failure or an Application Control block is reported at once,
         * never run again; other platforms report a timeout at once, as before.
         *
         * The wait is at most `2 * timeoutMs` (two minutes on Windows) plus up to 2 s per attempt
         * to stop its processes and 1 s to collect their output. Not bounded here: starting the
         * process itself, which can block while Windows checks the executable.
         *
         * [isCurrent] is polled every 250 ms while the check runs, before the second attempt and
         * before a failure is reported: once it is false (Prepare cancelled, sign-out, the session
         * stopped) the process tree is stopped and the result is [SELF_CHECK_CANCELLED], which the
         * caller must not report as a failure. An interrupt ends the check the same way (the thread
         * keeps its interrupt status) and is never followed by a second attempt.
         */
        internal fun selfCheck(
            launch: List<String>,
            expectedVersion: String? = null,
            timeoutMs: Long = selfCheckTimeoutMs(isWindowsHost()),
            windows: Boolean = isWindowsHost(),
            isCurrent: () -> Boolean = { true },
        ): String? {
            val first = selfCheckOnce(launch, expectedVersion, timeoutMs, isCurrent)
            if (first != null && stopped(isCurrent)) return SELF_CHECK_CANCELLED
            if (!windows || first != SELF_CHECK_TIMED_OUT) return first
            logger().info("Managed runtime self-check timed out after ${timeoutMs / 1000} s on Windows; running it once more in a new process")
            val second = selfCheckOnce(launch, expectedVersion, timeoutMs, isCurrent)
            if (second == null) logger().info("Managed runtime self-check passed on its second start after a timeout")
            if (second != null && stopped(isCurrent)) return SELF_CHECK_CANCELLED
            return if (second == SELF_CHECK_TIMED_OUT) SELF_CHECK_SLOW_START else second
        }

        /** Whether the check must end without a verdict: interrupted, or no longer [isCurrent]. */
        private fun stopped(isCurrent: () -> Boolean): Boolean = Thread.currentThread().isInterrupted || !isCurrent()

        /**
         * One self-check in a new process: [SELF_CHECK_TIMED_OUT] when it did not finish within
         * [timeoutMs], [SELF_CHECK_CANCELLED] when it was cancelled or interrupted.
         */
        private fun selfCheckOnce(
            launch: List<String>,
            expectedVersion: String?,
            timeoutMs: Long,
            isCurrent: () -> Boolean,
        ): String? {
            if (!isCurrent()) return SELF_CHECK_CANCELLED
            val process =
                try {
                    require(launch.isNotEmpty()) { "The runtime launch command is empty." }
                    ProcessBuilder(launch + SELF_CHECK_FLAG).start()
                } catch (e: Exception) {
                    logger().warn("Managed runtime self-check could not start", e)
                    return if (isApplicationControlBlock(e)) APPLICATION_CONTROL_BLOCKED
                    else "The bundled Code4Me runtime could not start (${e.message ?: "unknown error"})."
                }
            runCatching { process.outputStream.close() }
            val stdout = BoundedOutput(process.inputStream, name = "code4me-self-check-stdout")
            val stderr = BoundedOutput(process.errorStream, name = "code4me-self-check-stderr")
            return when (awaitProcessExit(process, timeoutMs, isCurrent)) {
                ProcessWait.TIMED_OUT -> {
                    logger().warn("Managed runtime self-check timed out after ${timeoutMs / 1000} s:\n" + firstLines(stdout.text(500) + "\n" + stderr.text(500)))
                    SELF_CHECK_TIMED_OUT
                }
                ProcessWait.CANCELLED -> {
                    logger().info("Managed runtime self-check stopped: the preparation was cancelled")
                    SELF_CHECK_CANCELLED
                }
                ProcessWait.INTERRUPTED -> {
                    logger().info("Managed runtime self-check stopped: the thread was interrupted")
                    SELF_CHECK_CANCELLED
                }
                ProcessWait.EXITED -> {
                    val out = stdout.text()
                    val err = stderr.text()
                    selfCheckVerdict(process.exitValue(), out, err, expectedVersion).also { failure ->
                        if (failure != null) {
                            logger().warn("Managed runtime self-check failed (exit ${process.exitValue()}): $failure\n" + firstLines("$out\n$err"))
                        } else {
                            selfCheckRetried(out).takeIf { it.isNotEmpty() }?.let { modules ->
                                logger().info(
                                    "Managed runtime self-check passed; Windows Application Control first refused, then " +
                                        "allowed: ${modules.joinToString()}",
                                )
                            }
                        }
                    }
                }
            }
        }

        /**
         * Maps a finished self-check to a participant-facing failure, or `null` when it passed.
         * Only the top-level `code` counts: a runtime (0.0.8 and later) that loaded a module only
         * after Application Control first refused it still exits 0 with `"code":"ok"`, and lists
         * that module, with its first refusal, under `retried` ([selfCheckRetried]).
         */
        internal fun selfCheckVerdict(exitCode: Int, stdout: String, stderr: String, expectedVersion: String?): String? {
            val result = selfCheckResult(stdout)
            val code = (result?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (code == APPLICATION_CONTROL_CODE ||
                exitCode != 0 && (isApplicationControlText(stdout) || isApplicationControlText(stderr))
            ) {
                return APPLICATION_CONTROL_BLOCKED
            }
            if (exitCode != 0) {
                val detail = listOf(stdout.trim(), stderr.trim()).filter { it.isNotEmpty() }.joinToString("\n").take(500)
                return "The bundled Code4Me runtime self-check failed" + if (detail.isBlank()) "." else ": $detail"
            }
            if (expectedVersion == null) return null
            if (result == null) return "The bundled Code4Me runtime self-check returned no result."
            val version = (result["runtime_version"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            return if (version != expectedVersion) "The installed agent version does not match the study release." else null
        }

        /**
         * The self-check's JSON object: the whole of stdout when it is one document, otherwise the
         * last line that is a JSON object (so leading or trailing warning lines are tolerated).
         */
        internal fun selfCheckResult(stdout: String): JsonObject? {
            runCatching { Json.parseToJsonElement(stdout.trim()) as? JsonObject }.getOrNull()?.let { return it }
            return stdout.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("{") && it.endsWith("}") }
                .toList()
                .asReversed()
                .firstNotNullOfOrNull { line -> runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() }
        }

        /**
         * The modules a self-check loaded only after Windows Application Control first refused
         * them, each as `<module> (after <n> s)`: the `retried` list of runtime 0.0.8 and later,
         * empty when there is none. For idea.log, so support can see a refusal that lifted.
         */
        internal fun selfCheckRetried(stdout: String): List<String> {
            val retried = selfCheckResult(stdout)?.get("retried") as? JsonArray ?: return emptyList()
            return retried.mapNotNull { entry ->
                val item = entry as? JsonObject ?: return@mapNotNull null
                val module = (item["module"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
                val waited = (item["waited_seconds"] as? JsonPrimitive)?.takeUnless { it.isString }?.content
                if (waited == null) module else "$module (after $waited s)"
            }
        }

        /**
         * A cold Windows start under Defender and Smart App Control's cloud lookup takes far longer.
         * The Windows bound also holds the runtime's own retries of a module Application Control
         * refused (runtime 0.0.8+: at most 14 s of pauses). In Windows chain run 48439323661 the
         * first Prepare self-check under a cloud-reputation policy took 10.6 to 14.3 s; the
         * slowest included one refused module loaded after a 2 s retry pause. About 12.3 s of
         * work plus the full 14 s of pauses stays well inside 60 s.
         */
        internal fun selfCheckTimeoutMs(windows: Boolean): Long = if (windows) 60_000L else 20_000L

        private fun logger() = com.intellij.openapi.diagnostic.Logger.getInstance(ManagedRuntimeInstaller::class.java)

        internal const val SELF_CHECK_FLAG: String = "--self-check"

        /** A self-check that did not finish in time; the result elsewhere than Windows, as before. */
        internal const val SELF_CHECK_TIMED_OUT: String = "The bundled Code4Me runtime self-check timed out."

        /**
         * What to do first after a Windows self-check timed out twice ([selfCheck]): wait, then
         * prepare again. Repairing downloads the same files, which Windows then has to check again,
         * so it only comes after that ([ParticipantAgentSetupService] adds it).
         */
        internal const val SELF_CHECK_SLOW_START_ADVICE: String =
            "The Code4Me agent took too long to start. The first start after installing can be slow while " +
                "Windows checks the agent's files: wait a minute, then choose Prepare agent again."

        /** The result of a Windows self-check that timed out twice ([selfCheck]). */
        internal const val SELF_CHECK_SLOW_START: String =
            "$SELF_CHECK_SLOW_START_ADVICE If this keeps happening, contact the research team."

        /**
         * The result of a self-check stopped by a cancelled preparation or an interrupt
         * ([selfCheck]): nothing was decided, and callers do not report it as a failure.
         */
        internal const val SELF_CHECK_CANCELLED: String = "The agent check was stopped before it finished. Choose Prepare agent again."

        /** The self-check's stable `code` when Application Control blocked a bundled module in-process. */
        internal const val APPLICATION_CONTROL_CODE: String = "application_control_blocked"

        /**
         * Shown when Windows refuses to start the agent. Repair and reinstall
         * cannot help: Smart App Control (or an organisation's App Control policy)
         * blocks unsigned executables it has no reputation for.
         *
         * The remedy it names is the one observed on a consumer machine (2026-12-10):
         * with Defender's cloud-delivered protection off, or switched on without a
         * restart, Smart App Control makes no reputation lookup and refuses every
         * unsigned module the agent ships; after a restart the same files loaded.
         */
        internal const val APPLICATION_CONTROL_BLOCKED: String =
            "Windows blocked the Code4Me agent: Smart App Control or an application control policy on this " +
                "computer does not allow it to run. In Windows Security, check that Cloud-delivered protection " +
                "is on, restart the computer, then choose Prepare agent again. Repairing or reinstalling will " +
                "not help; if it is still blocked, contact the research team."

        /** Whether starting a process failed because Application Control refused it ([ApplicationControl]). */
        internal fun isApplicationControlBlock(error: Throwable): Boolean = ApplicationControl.isStartRefusal(error)

        /** Whether the Win32 [code] is an Application Control (code integrity) refusal ([ApplicationControl]). */
        internal fun isApplicationControlError(code: Int?): Boolean = ApplicationControl.isError(code)

        /**
         * Whether process output reports an Application Control block ([ApplicationControl]), for
         * example `DLL load failed while importing _rust: An Application Control policy has blocked
         * this file.`, `[WinError 4551] ...`, or CPython's `DLL load failed with error code 4551
         * while importing ...` when the system has no text for the code.
         */
        internal fun isApplicationControlText(text: String): Boolean = ApplicationControl.isText(text)

        private const val SUPPORTED_MANIFEST_VERSION = "1"
        private const val SUPPORTED_MANAGED_PROTOCOL = "1"
        private const val SUPPORTED_RUNTIME_ID = "code4me-agent"
        const val MANIFEST_RESOURCE = "/code4me-runtime/manifest.json"

        internal fun platformId(): String = platformId(System.getProperty("os.name"))

        internal fun platformId(osName: String?): String = when {
            osName.orEmpty().startsWith("Windows", true) -> "windows"
            osName.orEmpty().startsWith("Mac", true) -> "macos"
            osName.orEmpty().startsWith("Linux", true) -> "linux"
            else -> "unsupported"
        }

        internal fun architectureId(): String = architectureId(System.getProperty("os.name"), System.getProperty("os.arch"))

        /** Windows on Arm requests the x64 runtime ([runsX64Emulated]); other hosts keep their own. */
        internal fun architectureId(osName: String?, osArch: String?): String = when {
            runsX64Emulated(osName, osArch) -> "x64"
            else -> when (osArch.orEmpty().lowercase()) {
                "aarch64", "arm64" -> "arm64"
                "amd64", "x86_64", "x64" -> "x64"
                else -> "unsupported"
            }
        }

        private val INSTALL_LOCKS = ConcurrentHashMap<String, ReentrantLock>()
        private val DOWNLOAD_HOSTS = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")
        // Only runtime releases published by this repository are downloaded; the server's
        // release import enforces the same pin (manifest_import.RUNTIME_RELEASE_REPOSITORY).
        private const val RELEASE_OWNER = "AISE-TUDelft"
        private const val RELEASE_REPOSITORY = "code4me2-server"
        private val DOWNLOAD_CLIENT = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(5, TimeUnit.MINUTES).build()
        private const val MAX_ARCHIVE_BYTES = 512L * 1024 * 1024
        private const val INSTALL_MARKER = ".code4me-runtime.sha256"
        private const val REPAIR_INFIX = "-repair-"
        private const val WINDOWS_REPAIR_INFIX = "-r-"
        private const val AGENT_COMPONENT = "Code4Me agent"
        private const val MAX_ARCHIVE_ENTRIES = 50_000
        private const val MAX_EXTRACTED_BYTES = 2L * 1024 * 1024 * 1024
    }
}
