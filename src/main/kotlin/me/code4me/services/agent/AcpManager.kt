package me.code4me.services.agent

import com.intellij.openapi.diagnostic.thisLogger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission

/**
 * Registers Code4Me-managed agent runtimes in `~/.jetbrains/acp.json`, the registry JetBrains'
 * native AI Assistant reads to populate its agent picker.
 *
 * This is the additive half of the "native as primary" merge decision: writing this file makes
 * Goose and Codex appear in the AI Assistant tool window without the plugin having to host or
 * replace any chat UI of its own. The custom [me.code4me.chatWindow.components.ChatPanel] keeps
 * serving the non-agentic chat feature untouched.
 */
object AcpManager {
    private val LOG = thisLogger()

    internal val acpFile: File
        get() = File(System.getProperty("user.home"), ".jetbrains/acp.json")

    /** Registers the participant runtime while preserving every unrelated ACP entry. */
    fun registerManagedAgent(
        executable: String,
        bridgeDirectory: String,
        launchArgs: List<String> = emptyList(),
    ): Result<Unit> {
        val path = acpFile.toPath()
        AcpRegistryVfs.beforeWrite(path)
        return AcpRegistryWriter(path).registerManagedAgent(executable, bridgeDirectory, launchArgs).also {
            AcpRegistryVfs.afterWrite(path)
        }
    }

    fun writeOrUpdate(
        goosePath: String?,
        envBundle: Map<String, String>,
        localProxyBaseUrl: String,
        codexSourceDir: String? = null,
    ) {
        LOG.info("[AcpManager] writeOrUpdate called with goosePath=${goosePath ?: "<null>"}, codexSourceDir=${codexSourceDir ?: "<null>"}")
        val path = acpFile.toPath()
        AcpRegistryVfs.beforeWrite(path)
        try {
            writeDeveloperEntries(path, goosePath, envBundle, localProxyBaseUrl, codexSourceDir)
        } finally {
            AcpRegistryVfs.afterWrite(path)
        }
    }

    /**
     * Register the developer Goose/Codex entries in [registryPath].
     *
     * Every write goes through [AcpRegistryWriter]: under the JVM monitor and
     * the file lock, through a unique temporary file, owner-only (the registry
     * can carry a research entry's capability), idempotent, and never over a
     * registry it cannot parse.
     */
    internal fun writeDeveloperEntries(
        registryPath: java.nio.file.Path,
        goosePath: String?,
        envBundle: Map<String, String>,
        localProxyBaseUrl: String,
        codexSourceDir: String?,
    ) {
        val writer = AcpRegistryWriter(registryPath)
        if (goosePath != null) {
            writer
                .registerProxyEntry(GOOSE_ENTRY_NAME, goosePath, listOf("acp"), envBundle)
                .onFailure { LOG.warn("[AcpManager] Failed to register '$GOOSE_ENTRY_NAME'", it) }
        } else {
            LOG.info("[AcpManager] Goose not detected — leaving any existing '$GOOSE_ENTRY_NAME' entry untouched")
        }
        if (!codexSourceDir.isNullOrBlank()) {
            writer
                .registerProxyEntry(
                    CODEX_ENTRY_NAME,
                    "npx",
                    // `--silent`: ACP stdout must carry JSON-RPC only, and `npm run`
                    // otherwise prints its script banner there before the adapter starts.
                    listOf("npm", "run", "--silent", "start", "--prefix", codexSourceDir),
                    // The vendored codex-acp patch routes every Codex model call at
                    // CODEX_PROXY_URL, so OPENAI_API_KEY is never used against OpenAI
                    // directly — it only exists because the Codex CLI refuses to start
                    // without one.
                    mapOf(
                        "CODEX_PROXY_URL" to "${localProxyBaseUrl.trimEnd('/')}/v1",
                        "OPENAI_API_KEY" to GooseRuntime.PROXY_API_KEY_PLACEHOLDER,
                    ),
                ).onFailure { LOG.warn("[AcpManager] Failed to register '$CODEX_ENTRY_NAME'", it) }
        } else {
            LOG.info("[AcpManager] codexSourceDir not set — leaving any existing '$CODEX_ENTRY_NAME' entry untouched")
        }
    }

    fun removeDeveloperGooseEntry() = removeDeveloperEntry(acpFile.toPath(), GOOSE_ENTRY_NAME)

    fun removeDeveloperCodexEntry() = removeDeveloperEntry(acpFile.toPath(), CODEX_ENTRY_NAME)

    /** Remove one developer entry the same locked, owner-only way (see [writeDeveloperEntries]). */
    internal fun removeDeveloperEntry(
        registryPath: java.nio.file.Path,
        entryName: String,
    ) {
        val writer = AcpRegistryWriter(registryPath)
        if (!writer.hasEntry(entryName)) return
        AcpRegistryVfs.beforeWrite(registryPath)
        writer
            .removeEntry(entryName)
            .onSuccess { LOG.info("[AcpManager] removed '$entryName' because it is not the assigned runtime") }
            .onFailure { LOG.warn("[AcpManager] Failed to remove stale '$entryName' entry", it) }
        AcpRegistryVfs.afterWrite(registryPath)
    }

    internal const val GOOSE_ENTRY_NAME = "Goose (Code4Me)"
    internal const val CODEX_ENTRY_NAME = "Codex (Code4Me)"
}

internal class AcpRegistryWriter(private val registryPath: java.nio.file.Path) {
    private val log = thisLogger()
    private val json = Json { prettyPrint = true }

    fun registerManagedAgent(
        executable: String,
        bridgeDirectory: String,
        launchArgs: List<String> = emptyList(),
    ): Result<Unit> =
        runCatching {
            Files.createDirectories(registryPath.parent)
            withRegistryLock { updateRegistry(executable, bridgeDirectory, launchArgs) }
        }

    private fun updateRegistry(
        executable: String,
        bridgeDirectory: String,
        launchArgs: List<String>,
    ) {
        val root =
            if (Files.exists(registryPath)) {
                try {
                    json.parseToJsonElement(Files.readString(registryPath)).jsonObject
                } catch (e: Exception) {
                    throw IllegalStateException(
                        "The JetBrains ACP registry is invalid. Code4Me left it unchanged; repair ~/.jetbrains/acp.json and retry.",
                        e,
                    )
                }
            } else {
                JsonObject(emptyMap())
            }
        val servers = (root["agent_servers"]?.jsonObject ?: JsonObject(emptyMap())).toMutableMap()
        val managed =
            JsonObject(
                mapOf(
                    "command" to JsonPrimitive(executable),
                    "args" to JsonArray((launchArgs + "--managed").map(::JsonPrimitive)),
                    "env" to JsonObject(mapOf("CODE4ME_BRIDGE_DIR" to JsonPrimitive(bridgeDirectory))),
                ),
            )

        val existing = servers[MANAGED_ENTRY_NAME]
        if (isLegacyLocalDev(existing)) {
            val backupName = "$MANAGED_ENTRY_NAME (local-dev backup)"
            if (!servers.containsKey(backupName)) servers[backupName] = existing!!
        }
        if (existing == managed) {
            // Keep the owner-only invariant on an idempotent refresh too: the
            // registry can carry the research entry's capability secret.
            restrictToOwner(registryPath)
            return
        }
        servers[MANAGED_ENTRY_NAME] = managed

        val updated = JsonObject(root.toMutableMap().also { it["agent_servers"] = JsonObject(servers) })
        val temp = Files.createTempFile(registryPath.parent, "acp", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(JsonObject.serializer(), updated))
            restrictToOwner(temp)
            replaceRegistry(temp)
        } finally {
            Files.deleteIfExists(temp)
        }
        log.info("Code4Me managed ACP agent registered in $registryPath")
    }

    private fun isLegacyLocalDev(entry: JsonElement?): Boolean {
        val text = entry?.toString()?.lowercase() ?: return false
        return text.contains("local-dev") || text.contains(".venv/bin/python") || text.contains("configure-agent")
    }

    /**
     * Write (or refresh) the generic `agent_servers[name]` entry atomically,
     * preserving every unrelated entry. Idempotent: an already-correct entry is
     * left untouched. The registry is never rewritten when it cannot be parsed.
     */
    fun registerProxyEntry(
        name: String,
        command: String,
        args: List<String>,
        env: Map<String, String>,
    ): Result<Unit> =
        runCatching {
            require(name.isNotBlank()) { "ACP entry name must not be blank" }
            require(command.isNotBlank()) { "ACP entry command must not be blank" }
            Files.createDirectories(registryPath.parent)
            withRegistryLock {
                val root = readRootOrThrow()
                val servers = (root["agent_servers"]?.jsonObject ?: JsonObject(emptyMap())).toMutableMap()
                val entry =
                    JsonObject(
                        mapOf(
                            "command" to JsonPrimitive(command),
                            "args" to JsonArray(args.map { JsonPrimitive(it) }),
                            "env" to JsonObject(env.mapValues { JsonPrimitive(it.value) }),
                        ),
                    )
                if (servers[name] == entry) {
                    // An already-correct entry still gets the owner-only fix-up:
                    // a registry written by an older plugin version may be
                    // group/world readable while carrying the capability secret.
                    restrictToOwner(registryPath)
                    return@withRegistryLock
                }
                servers[name] = entry
                writeAtomic(JsonObject(root.toMutableMap().also { it["agent_servers"] = JsonObject(servers) }))
            }
        }

    /** Remove exactly `agent_servers[name]`, preserving every unrelated entry. */
    fun removeEntry(name: String): Result<Unit> =
        runCatching {
            require(name.isNotBlank()) { "ACP entry name must not be blank" }
            if (!Files.exists(registryPath)) return@runCatching
            withRegistryLock {
                val root = readRootOrThrow()
                val servers = (root["agent_servers"]?.jsonObject ?: return@withRegistryLock).toMutableMap()
                if (servers.remove(name) == null) return@withRegistryLock
                writeAtomic(JsonObject(root.toMutableMap().also { it["agent_servers"] = JsonObject(servers) }))
            }
        }

    /**
     * The `agent_servers` entries that are JSON objects, read under the registry lock so the
     * snapshot is never a half-replaced file. A missing registry has none; one that cannot be
     * parsed is a failure. Nothing is written.
     */
    fun entries(): Result<Map<String, JsonObject>> =
        runCatching {
            if (!Files.exists(registryPath)) return@runCatching emptyMap()
            withRegistryLock {
                val servers = readRootOrThrow()["agent_servers"] as? JsonObject ?: return@withRegistryLock emptyMap()
                servers.entries.mapNotNull { (name, entry) -> (entry as? JsonObject)?.let { name to it } }.toMap()
            }
        }

    /**
     * Remove every `agent_servers` entry [predicate] selects, preserving every other entry and
     * field, and return the removed names. Reading, deciding and writing share one registry lock,
     * so a concurrent registration (another window or IDE) is never decided on a stale read or
     * lost. Entries that are not JSON objects are never offered to [predicate]. The lock is
     * JVM-wide and also taken on the UI thread (unregister at project close), so [predicate] must
     * not do file or network I/O: decide on what was read before, as [entries] gives it.
     */
    fun removeEntriesWhere(predicate: (name: String, entry: JsonObject) -> Boolean): Result<List<String>> =
        runCatching {
            if (!Files.exists(registryPath)) return@runCatching emptyList()
            withRegistryLock {
                val root = readRootOrThrow()
                val servers = root["agent_servers"] as? JsonObject ?: return@withRegistryLock emptyList()
                val removed = servers.filter { (name, entry) -> entry is JsonObject && predicate(name, entry) }.keys
                if (removed.isNotEmpty()) {
                    writeAtomic(JsonObject(root.toMutableMap().also { it["agent_servers"] = JsonObject(servers - removed) }))
                }
                removed.toList()
            }
        }

    /** Whether `agent_servers[name]` exists. Never throws; an unreadable file is `false`. */
    fun hasEntry(name: String): Boolean =
        try {
            if (!Files.exists(registryPath)) {
                false
            } else {
                val root = json.parseToJsonElement(Files.readString(registryPath)).jsonObject
                (root["agent_servers"]?.jsonObject ?: JsonObject(emptyMap())).containsKey(name)
            }
        } catch (_: Exception) {
            false
        }

    private fun readRootOrThrow(): JsonObject =
        if (Files.exists(registryPath)) {
            try {
                json.parseToJsonElement(Files.readString(registryPath)).jsonObject
            } catch (e: Exception) {
                throw IllegalStateException(
                    "The JetBrains ACP registry is invalid. Code4Me left it unchanged; repair ~/.jetbrains/acp.json and retry.",
                    e,
                )
            }
        } else {
            JsonObject(emptyMap())
        }

    private fun <T> withRegistryLock(action: () -> T): T {
        // The OS lock serializes processes; a JVM-wide monitor serializes the
        // threads of this IDE, which would otherwise hit
        // OverlappingFileLockException on the same channel.
        synchronized(REGISTRY_MONITOR) {
            val lockPath = registryPath.resolveSibling("${registryPath.fileName}.lock")
            FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                return channel.lock().use { action() }
            }
        }
    }

    private fun writeAtomic(root: JsonObject) {
        val temp = Files.createTempFile(registryPath.parent, "acp", ".tmp")
        try {
            Files.writeString(temp, json.encodeToString(JsonObject.serializer(), root))
            restrictToOwner(temp)
            replaceRegistry(temp)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /**
     * Move [temp] over the registry. On Windows the replace fails while AI Assistant or
     * another reader holds `acp.json` open, so it is retried briefly ([LockedFileRetry]).
     */
    private fun replaceRegistry(temp: java.nio.file.Path) {
        LockedFileRetry.run {
            try {
                Files.move(temp, registryPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(temp, registryPath, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        // Only a replaced registry is announced to AI Assistant (issue 27).
        AcpRegistryVfs.noteWritten(registryPath)
    }

    /**
     * Restrict the registry to its owner before it is moved into place.
     *
     * The research proxy entry carries the one-time local IPC capability in its
     * `env`, so `~/.jetbrains/acp.json` must never be group/world readable.
     * POSIX filesystems get `0600`; Windows and non-POSIX filesystems rely on the
     * per-user ACL (setting POSIX permissions throws there and is ignored).
     */
    private fun restrictToOwner(path: java.nio.file.Path) {
        try {
            Files.setPosixFilePermissions(
                path,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        } catch (_: UnsupportedOperationException) {
            // Windows and non-POSIX filesystems: the user ACL keeps it user-scoped.
        }
    }

    companion object {
        /** One monitor for every registry writer in this JVM (see [withRegistryLock]). */
        private val REGISTRY_MONITOR = Any()

        const val MANAGED_ENTRY_NAME = "Code4Me Agent"
    }
}
