package me.code4me.research.proxy

import com.intellij.openapi.diagnostic.Logger
import me.code4me.research.runtime.ContentHasher
import me.code4me.research.telemetry.canonicalJson
import me.code4me.services.agent.AcpRegistryWriter
import me.code4me.services.agent.LockedFileRetry
import me.code4me.services.agent.isWindowsHost
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Registers the packaged research proxy as an ACP host entry (Issue 08/10/11).
 *
 * The entry command is the resolved proxy argv and the args pin the real agent,
 * the one-time spool capability file, and the spool endpoint. Registration is
 * additive and idempotent: every unrelated `agent_servers` entry (Goose, Codex,
 * third-party) is preserved, and an already-correct entry is left untouched.
 * [unregister] removes exactly this component's entry.
 *
 * The one-time capability is the LOCAL IPC capability of the live spool server.
 * It is carried **in the ACP entry's `env`** as `CODE4ME_RESEARCH_CAPABILITY`
 * (so a launch can start while the file cannot be read) and written, atomically
 * and owner-only where the filesystem supports it, to [capabilityFile]. The file
 * is plugin-owned: it is rewritten on every activation (the ACP entry is
 * persistent, so the proxy may be launched repeatedly), removed at teardown (or
 * emptied when Windows keeps refusing the delete, [removeSecretFile]), and only
 * read by the proxy. A running proxy treats a removed, emptied or rewritten file
 * as the end of its chat's session: it refuses further requests and stops the
 * agent, so no agent keeps working after its telemetry path is gone.
 *
 * The study privacy policy and the selected adapter are passed as CLI flags
 * (`--telemetry-policy`, `--telemetry-policy-digest`, `--adapter`), so the proxy
 * enforces the frozen policy and resolves the allowlisted adapter from the same
 * contract the manifest declares.
 *
 * A gateway-bound (Goose) agent receives the study's inference credential the
 * same way the proxy receives its IPC capability: only the **path** of the
 * plugin-owned, owner-only credential file travels (`--inference-credential-file`
 * plus the entry env [INFERENCE_CREDENTIAL_FILE_ENV_VAR]); the proxy reads the
 * file and injects the credential into the agent child's environment. The
 * credential value itself is never part of the argv or the entry env.
 */
class AcpHostRegistration internal constructor(
    private val registryPath: Path,
    private val entryName: String,
    private val registryWriterFactory: (Path) -> AcpRegistryWriter,
    private val capabilityWriter: (Path, String) -> Unit,
    private val capabilityFactory: () -> String,
    private val digestFactory: (Path) -> String,
    /** The owner marker every registration carries in its env ([registeringProcessMarker]). */
    private val ownerMarker: () -> Map<String, String> = ::registeringProcessMarker,
) {
    /** Production constructor: the default registry, capability, and hashing. */
    constructor(
        registryPath: Path,
        entryName: String = DEFAULT_ENTRY_NAME,
    ) : this(
        registryPath = registryPath,
        entryName = entryName,
        registryWriterFactory = { AcpRegistryWriter(it) },
        // Atomic: a running proxy re-reads this file before every host request
        // to notice a torn-down session, and must never see it half written.
        capabilityWriter = ::writeOwnerOnlyFileAtomically,
        capabilityFactory = { UUID.randomUUID().toString().replace("-", "") },
        digestFactory = { ContentHasher.STREAMING.sha256(it) },
    )

    init {
        require(entryName.isNotBlank()) { "ACP entry name must not be blank" }
    }

    /** Where this registration writes; the IDE layer refreshes VFS around writes. */
    val registryLocation: Path
        get() = registryPath

    /**
     * Register (or refresh) the research proxy entry.
     *
     * @param resolved the verified packaged proxy runtime.
     * @param agentArgv the installed agent argv array; it is the `--agent-cmd`
     * REMAINDER and is always the last option on the command line. It is empty
     * only for an explicitly enabled development (source) runtime, which carries
     * no packaged agent; the entry then pins no agent contract.
     * @param spoolEndpoint the local spool endpoint, or `null` to omit the spool.
     * @param capabilityFile the fallback file the one-time capability is written to;
     * the proxy reads it without deleting it. Required when [spoolEndpoint] is set.
     * The capability is also carried in the entry `env`, which is authoritative.
     * @param env environment markers for the host entry.
     * @param capabilityValue an explicit one-time capability to write (for example
     * the value the local spool IPC server is already authenticating with). When
     * `null`, a fresh capability is minted.
     * @param adapterId non-secret adapter identity from the bootstrap manifest, or
     * `null` when the release declares none. It is passed to the proxy as
     * `--adapter` (the proxy's validated allowlist) and also carried in the
     * entry `env` as a durable, non-secret marker.
     * @param adapterVersion non-secret adapter version paired with [adapterId].
     * @param agentRunId the native agent run id minted for this activation, or
     * `null` when the caller has none. It is emitted as `--agent-run-id` and
     * carried in the entry `env` as [RUN_ID_ENV_VAR] so the proxy stamps
     * `agent_run_id` on every canonical event it produces.
     * @param policyFile the frozen telemetry policy JSON the proxy enforces; it
     * is emitted as `--telemetry-policy` and is never inlined on the command
     * line.
     * @param policyDigest the digest the policy document declares; it is emitted
     * as `--telemetry-policy-digest` and makes a tampered/stale policy fail
     * closed at launch.
     * @param statusFile the plugin-owned, per-context delivery status document
     * the proxy writes (drop counters). It is emitted as `--status-file` and
     * carried in the entry `env` as [STATUS_FILE_ENV_VAR] so the participant
     * status surface can read the proxy's local telemetry loss. Content-free:
     * the path travels, never any payload.
     * @param spillDirectory the plugin-owned inbox inside the context's spool
     * directory, where the proxy appends the telemetry it cannot deliver because
     * the spool endpoint is unreachable (the IDE died) for the plugin's next
     * activation to import. Emitted as `--spill-dir` and carried in the entry
     * `env` as [SPILL_DIR_ENV_VAR]; `null` keeps the proxy's drop-and-count
     * behaviour. The proxy never creates the directory.
     * @param agentEnv release-declared BYOA configuration overrides for the
     * agent child, emitted as repeated `--agent-env KEY=VALUE`. Blank when the
     * release declares none. Never carries a credential.
     * @param inferenceCredentialFile the plugin-owned, owner-only file holding
     * the study's inference credential for a gateway-bound agent, or `null`
     * when the arm does not use the gateway. Only its path is emitted
     * (`--inference-credential-file`, before `--agent-cmd`) and carried in the
     * entry `env` as [INFERENCE_CREDENTIAL_FILE_ENV_VAR].
     */
    fun register(
        resolved: ResolvedProxyRuntime,
        agentArgv: List<String>,
        spoolEndpoint: String?,
        capabilityFile: Path?,
        env: Map<String, String> = emptyMap(),
        agentDigest: String? = null,
        digestFallbackToAgentArgv: Boolean = true,
        capabilityValue: String? = null,
        adapterId: String? = null,
        adapterVersion: String? = null,
        agentRunId: String? = null,
        policyFile: Path? = null,
        policyDigest: String? = null,
        statusFile: Path? = null,
        agentEnv: Map<String, String> = emptyMap(),
        inferenceCredentialFile: Path? = null,
        spillDirectory: Path? = null,
        workspacePath: Path? = null,
    ): Result<Unit> =
        runCatching {
            require(resolved.proxyArgv.isNotEmpty()) { "resolved proxy argv must not be empty" }
            if (spoolEndpoint != null) {
                require(capabilityFile != null) { "a spool endpoint requires a one-time capability file" }
            }
            val capability =
                if (spoolEndpoint != null && capabilityFile != null) {
                    val value = capabilityValue?.takeIf { it.isNotBlank() } ?: capabilityFactory()
                    capabilityWriter(capabilityFile, value)
                    value
                } else {
                    null
                }
            // The capability also travels with the entry env, so a launch can
            // start while the file cannot be read; the file stays the liveness
            // signal of a running chat.
            // The adapter identity travels the same way as a durable, non-secret
            // marker; the effective selection is the `--adapter` argv flag.
            // The owner marker (this IDE process's PID and start instant) lets a
            // later sweep remove the entry once that process is provably gone: a
            // killed or powered-off IDE never ran its teardown. Every
            // (re-)registration refreshes it. The proxy ignores it, and its
            // allowlisted child environment never receives it.
            val entryEnv =
                buildMap {
                    putAll(env)
                    putAll(ownerMarker())
                    adapterId?.takeIf { it.isNotBlank() }?.let { put(ADAPTER_ID_ENV_VAR, it) }
                    adapterVersion?.takeIf { it.isNotBlank() }?.let { put(ADAPTER_VERSION_ENV_VAR, it) }
                    agentRunId?.takeIf { it.isNotBlank() }?.let { put(RUN_ID_ENV_VAR, it) }
                    statusFile?.let { put(STATUS_FILE_ENV_VAR, it.toAbsolutePath().normalize().toString()) }
                    spillDirectory?.let { put(SPILL_DIR_ENV_VAR, it.toAbsolutePath().normalize().toString()) }
                    inferenceCredentialFile?.let {
                        put(INFERENCE_CREDENTIAL_FILE_ENV_VAR, it.toAbsolutePath().normalize().toString())
                    }
                    if (capability != null) put(CAPABILITY_ENV_VAR, capability)
                }

            // The proxy CLI treats `--agent-cmd` as an argparse REMAINDER: it
            // consumes every following token as the agent argv. It must therefore
            // be the LAST option on the command line, so the digest, spool,
            // policy, and adapter flags are emitted before it.
            val args =
                buildList {
                    addAll(resolved.proxyArgv.drop(1))
                    // The bundled proxy is digest-pinned to this plugin, so the
                    // compatibility flag is part of the pinned contract and is
                    // always emitted (see COMPAT_IDEMPOTENT_INITIALIZE_FLAG).
                    add(COMPAT_IDEMPOTENT_INITIALIZE_FLAG)
                    if (digestFallbackToAgentArgv) {
                        add(AGENT_DIGEST_FLAG)
                        add(agentDigest ?: agentDigestOf(agentArgv.first()))
                    }
                    if (spoolEndpoint != null && capability != null && capabilityFile != null) {
                        add(SPOOL_ENDPOINT_FLAG)
                        add(spoolEndpoint)
                        add(CAPABILITY_FILE_FLAG)
                        add(capabilityFile.toAbsolutePath().normalize().toString())
                    }
                    if (policyFile != null) {
                        add(TELEMETRY_POLICY_FLAG)
                        add(policyFile.toAbsolutePath().normalize().toString())
                        policyDigest?.takeIf { it.isNotBlank() }?.let {
                            add(TELEMETRY_POLICY_DIGEST_FLAG)
                            add(it)
                        }
                    }
                    statusFile?.let {
                        add(STATUS_FILE_FLAG)
                        add(it.toAbsolutePath().normalize().toString())
                    }
                    spillDirectory?.let {
                        add(SPILL_DIR_FLAG)
                        add(it.toAbsolutePath().normalize().toString())
                    }
                    adapterId?.takeIf { it.isNotBlank() }?.let {
                        add(ADAPTER_FLAG)
                        add(it)
                    }
                    agentRunId?.takeIf { it.isNotBlank() }?.let {
                        add(AGENT_RUN_ID_FLAG)
                        add(it)
                    }
                    agentEnv.toSortedMap().forEach { (key, value) ->
                        add(AGENT_ENV_FLAG)
                        add("$key=$value")
                    }
                    // Only the path: the proxy reads the owner-only file itself.
                    inferenceCredentialFile?.let {
                        add(INFERENCE_CREDENTIAL_FILE_FLAG)
                        add(it.toAbsolutePath().normalize().toString())
                    }
                    workspacePath?.let {
                        add(WORKSPACE_FLAG)
                        add(it.toAbsolutePath().normalize().toString())
                    }
                    if (agentArgv.isNotEmpty()) {
                        add(AGENT_CMD_FLAG)
                        addAll(agentArgv)
                    }
                }

            registryWriterFactory(registryPath)
                .registerProxyEntry(
                    name = entryName,
                    command = resolved.proxyArgv.first(),
                    args = args,
                    env = entryEnv,
                ).getOrThrow()
        }

    /**
     * Remove exactly this component's ACP entry (idempotent, never throws).
     *
     * Removal is verified rather than trusted: the writer's reported success is
     * not enough, because a concurrent writer can leave the entry in place. A
     * still-present entry is removed once more and, if it survives that retry,
     * the caller receives an [IllegalStateException] naming the entry instead of
     * a silent success — an unremoved entry would otherwise outlive its
     * capability and be read as a pre-existing entry on the next login.
     */
    fun unregister(): Result<Unit> =
        runCatching {
            val writer = registryWriterFactory(registryPath)
            writer.removeEntry(entryName).getOrThrow()
            if (writer.hasEntry(entryName)) {
                writer.removeEntry(entryName).getOrThrow()
                if (writer.hasEntry(entryName)) {
                    throw IllegalStateException(
                        "ACP registry entry '$entryName' is still present after removal",
                    )
                }
            }
        }

    /** Whether this component currently has an ACP entry. */
    fun hasEntry(): Boolean = registryWriterFactory(registryPath).hasEntry(entryName)

    private fun agentDigestOf(executable: String): String {
        val path =
            try {
                Path.of(executable)
            } catch (exception: Exception) {
                throw IllegalArgumentException("agent executable is not a valid path", exception)
            }
        require(Files.isRegularFile(path)) { "agent executable is not a readable file" }
        return digestFactory(path)
    }

    companion object {
        /** Dedicated ACP registry entry name; never a Goose/Codex entry. */
        const val DEFAULT_ENTRY_NAME: String = "Code4Me Research Proxy"

        /**
         * Context-scoped ACP entry name. Each project/window owns its own entry so
         * closing one window removes only its own registration; when [projectName]
         * is provided a sanitized, path-free label plus short context suffix is
         * shown so participants with multiple open windows can pick the right entry.
         */
        fun contextEntryName(
            contextId: String,
            projectName: String? = null,
        ): String {
            val safeLabel = sanitizeProjectLabel(projectName)
            return when {
                safeLabel != null && contextId.isNotBlank() ->
                    "$DEFAULT_ENTRY_NAME · $safeLabel (${contextId.removePrefix("ctx-").take(6)})"
                safeLabel != null -> "$DEFAULT_ENTRY_NAME · $safeLabel"
                contextId.isBlank() -> DEFAULT_ENTRY_NAME
                else -> "$DEFAULT_ENTRY_NAME · ${contextId.take(16)}"
            }
        }

        private fun sanitizeProjectLabel(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val cleaned =
                raw
                    .replace('/', ' ')
                    .replace('\\', ' ')
                    .replace(':', ' ')
                    .replace(Regex("[\\p{Cntrl}\\s]+"), " ")
                    .trim()
            return cleaned.take(MAX_PROJECT_LABEL_LENGTH).trim().takeIf { it.isNotEmpty() }
        }

        private const val MAX_PROJECT_LABEL_LENGTH: Int = 24
        const val WORKSPACE_FLAG: String = "--workspace"

        const val AGENT_CMD_FLAG: String = "--agent-cmd"
        const val AGENT_DIGEST_FLAG: String = "--agent-digest"
        const val SPOOL_ENDPOINT_FLAG: String = "--spool-endpoint"
        const val CAPABILITY_FILE_FLAG: String = "--capability-file"

        /**
         * Opt-in proxy compatibility mode: answer a repeated `initialize` on the
         * same connection from the cached handshake result instead of forwarding
         * it to the agent.
         *
         * JetBrains AI Assistant resubmits a failed prompt by creating a new
         * session on an already-initialized proxy process; the duplicate
         * `initialize` reaches a strict ACP agent, which rejects it with JSON-RPC
         * `-32603` ("Already initialized") and wedges the chat. The bundled proxy
         * is digest-pinned to this plugin, so the flag is always emitted; the
         * proxy's default (no flag) remains byte-preserving.
         */
        const val COMPAT_IDEMPOTENT_INITIALIZE_FLAG: String = "--compat-idempotent-initialize"

        /** Path to the frozen study privacy policy JSON the proxy enforces. */
        const val TELEMETRY_POLICY_FLAG: String = "--telemetry-policy"

        /** Expected digest of the frozen policy; a mismatch exits with a usage error. */
        const val TELEMETRY_POLICY_DIGEST_FLAG: String = "--telemetry-policy-digest"

        /**
         * Content-free delivery status document the proxy writes (drop
         * counters). It is the only channel that makes local telemetry loss
         * visible to the participant status surface.
         */
        const val STATUS_FILE_FLAG: String = "--status-file"

        /**
         * The plugin-owned spill inbox inside the context's spool directory: the
         * proxy appends telemetry it cannot deliver because the spool endpoint is
         * unreachable there, for [me.code4me.research.spool.SpillDrainer].
         */
        const val SPILL_DIR_FLAG: String = "--spill-dir"

        /** Allowlisted adapter id the proxy resolves for enrichment. */
        const val ADAPTER_FLAG: String = "--adapter"

        /**
         * Native agent run id minted for this activation. The proxy stamps it as
         * `agent_run_id` on every canonical event it produces.
         */
        const val AGENT_RUN_ID_FLAG: String = "--agent-run-id"

        /** Release-declared BYOA configuration override for the agent child. */
        const val AGENT_ENV_FLAG: String = "--agent-env"

        /**
         * Path of the plugin-owned inference credential file for a gateway-bound
         * agent. The proxy reads it (never deletes it) and injects the credential
         * into the agent child's environment under the file's `credential_env_key`.
         */
        const val INFERENCE_CREDENTIAL_FILE_FLAG: String = "--inference-credential-file"

        /**
         * The ACP entry env key carrying the inference credential file path; the
         * proxy's fallback when `--inference-credential-file` is absent. Only
         * the path, never the credential.
         */
        const val INFERENCE_CREDENTIAL_FILE_ENV_VAR: String = "CODE4ME_RESEARCH_INFERENCE_CREDENTIAL_FILE"

        /** The credential file schema the proxy accepts. */
        const val INFERENCE_CREDENTIAL_SCHEMA_VERSION: String = "1"

        /**
         * The ACP entry env key carrying the one-time LOCAL IPC capability. It
         * persists with the entry, so the proxy can authenticate even after the
         * fallback capability file has been removed.
         */
        const val CAPABILITY_ENV_VAR: String = "CODE4ME_RESEARCH_CAPABILITY"

        /** The ACP entry env key marking a research proxy entry of this plugin (the proxy digest). */
        const val PROXY_MARKER_ENV_VAR: String = "CODE4ME_RESEARCH_PROXY"

        /** The ACP entry env key carrying the enrollment the entry was registered for. */
        const val ENROLLMENT_ID_ENV_VAR: String = "CODE4ME_RESEARCH_ENROLLMENT_ID"

        /** The ACP entry env key carrying the PID of the IDE process that registered the entry. */
        const val OWNER_PID_ENV_VAR: String = "CODE4ME_RESEARCH_OWNER_PID"

        /** The ACP entry env key carrying that process's start instant (ISO-8601, milliseconds). */
        const val OWNER_STARTED_AT_ENV_VAR: String = "CODE4ME_RESEARCH_OWNER_STARTED_AT"

        /**
         * The ACP entry env key carrying the allowlisted adapter id. Non-secret
         * and advisory: an unknown/absent id falls back to generic normalization.
         */
        const val ADAPTER_ID_ENV_VAR: String = "CODE4ME_AGENT_ADAPTER_ID"

        /** The ACP entry env key carrying the adapter version paired with the id. */
        const val ADAPTER_VERSION_ENV_VAR: String = "CODE4ME_AGENT_ADAPTER_VERSION"

        /**
         * The ACP entry env key carrying the native agent run id. Durable like
         * the capability, it is the proxy's fallback when `--agent-run-id` is
         * absent, so a launch never loses run attribution.
         */
        const val RUN_ID_ENV_VAR: String = "CODE4ME_RESEARCH_RUN_ID"

        /**
         * The ACP entry env key carrying the delivery status document path. The
         * proxy's fallback when `--status-file` is absent.
         */
        const val STATUS_FILE_ENV_VAR: String = "CODE4ME_RESEARCH_STATUS_FILE"

        /** The ACP entry env key carrying the spill inbox path; the proxy's fallback when `--spill-dir` is absent. */
        const val SPILL_DIR_ENV_VAR: String = "CODE4ME_RESEARCH_SPILL_DIR"

        /** The default JetBrains ACP registry the AI Assistant reads. */
        fun defaultRegistryPath(): Path = Path.of(System.getProperty("user.home"), ".jetbrains", "acp.json")

        /**
         * Delete a leftover capability file, or empty it when it cannot be deleted
         * ([removeSecretFile]); never throws.
         */
        fun cleanupCapabilityFile(path: Path?) {
            if (path == null) return
            removeSecretFile(path, "one-time capability")
        }

        /**
         * Delete the plugin-owned inference credential file, or empty it when it cannot be
         * deleted ([removeSecretFile]); never throws.
         */
        fun cleanupInferenceCredentialFile(path: Path?) {
            if (path == null) return
            removeSecretFile(path, "inference credential")
        }
    }
}

/** What [removeSecretFile] achieved. */
internal enum class SecretFileRemoval {
    /** The file is gone. */
    REMOVED,

    /** The file holds another value by now (a new activation wrote it) and was left alone. */
    REPLACED,

    /** The delete was refused; the file was emptied in place. */
    EMPTIED,

    /** The file could not be deleted, nor emptied (or not read to check it first): it may still hold its value. */
    LEFT,
}

/**
 * The waits between delete attempts of a secret file at teardown, on Windows only: 350 ms per
 * file, so the two files a teardown removes cost well under a second on the thread running it
 * (the UI thread when a project closes).
 */
internal fun secretFileTeardownDelaysMs(): List<Long> = if (isWindowsHost()) listOf(50L, 100L, 200L) else emptyList()

/**
 * The owner marker of an entry this IDE process registers: its PID and, when the platform tells,
 * its start instant; nothing else. [sweepStaleResearchEntries] removes a live-looking entry once
 * that process is provably gone. Empty when the platform does not expose the current process.
 */
internal fun registeringProcessMarker(): Map<String, String> =
    try {
        val self = ProcessHandle.current()
        val startedAt = self.info().startInstant().orElse(null)
        buildMap {
            put(AcpHostRegistration.OWNER_PID_ENV_VAR, self.pid().toString())
            startedAt?.let { put(AcpHostRegistration.OWNER_STARTED_AT_ENV_VAR, it.truncatedTo(ChronoUnit.MILLIS).toString()) }
        }
    } catch (_: Exception) {
        emptyMap()
    }

/**
 * Remove a plugin-owned secret file at teardown (the one-time capability or the inference
 * credential); never throws.
 *
 * Windows refuses the delete while another process has the file open without delete sharing,
 * which is how CPython opens it while a proxy reads it, so the delete is retried briefly
 * ([delaysMs]). When it is still refused the file is emptied in place, once (writing needs no
 * delete access), so neither the token nor the credential remains: a running proxy's
 * stale-session guard treats an empty capability file as the end of its chat, and a proxy launch
 * refuses an empty credential file.
 *
 * A new activation of the same enrollment writes the same path, and teardown is not serialized
 * with it, so a retry and the emptying only go ahead while the file still holds the value this
 * teardown read at its start. That check is not atomic with the delete, but it narrows the
 * overlap to the moment of one check. When the file cannot be read at the start, only the first
 * delete is made. An interrupted wait stops the retries; the emptying still happens (it does not
 * wait) and the interrupt status is restored. A link is never followed. Only the path and the
 * error are logged, never the content.
 */
internal fun removeSecretFile(
    path: Path,
    description: String,
    delaysMs: List<Long> = secretFileTeardownDelaysMs(),
    sleep: (Long) -> Unit = { Thread.sleep(it) },
    read: (Path) -> ByteArray = ::readUninterruptibly,
    delete: (Path) -> Unit = { Files.deleteIfExists(it) },
    empty: (Path) -> Unit = {
        Files.newByteChannel(it, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS).close()
    },
    warn: (String, Throwable) -> Unit = { message, error ->
        Logger.getInstance(AcpHostRegistration::class.java).warn(message, error)
    },
): SecretFileRemoval {
    val tornDown =
        try {
            read(path)
        } catch (_: NoSuchFileException) {
            return SecretFileRemoval.REMOVED
        } catch (_: Exception) {
            null
        }
    var interrupted = false
    try {
        var refused: Exception? = null
        for (attempt in 0..delaysMs.size) {
            if (attempt > 0) {
                if (tornDown == null || !LockedFileRetry.isTransient(refused!!)) break
                try {
                    sleep(delaysMs[attempt - 1])
                } catch (_: InterruptedException) {
                    interrupted = true
                    break
                }
                when (val now = changedFrom(tornDown, path, read)) {
                    null -> Unit
                    SecretFileRemoval.LEFT -> break
                    else -> return now
                }
            }
            try {
                delete(path)
                return SecretFileRemoval.REMOVED
            } catch (error: Exception) {
                refused = error
            }
        }
        val failure = refused!!
        val cut = if (interrupted) " before teardown was interrupted" else ""
        if (tornDown == null) {
            warn("The $description file $path could not be read or deleted and may still hold its value", failure)
            return SecretFileRemoval.LEFT
        }
        val outcome =
            changedFrom(tornDown, path, read)
                ?: try {
                    empty(path)
                    SecretFileRemoval.EMPTIED
                } catch (_: NoSuchFileException) {
                    SecretFileRemoval.REMOVED
                } catch (error: Exception) {
                    failure.addSuppressed(error)
                    SecretFileRemoval.LEFT
                }
        when (outcome) {
            SecretFileRemoval.EMPTIED -> warn("The $description file $path could not be deleted$cut; it was emptied instead", failure)
            SecretFileRemoval.LEFT -> warn("The $description file $path could neither be deleted nor emptied$cut and may still hold its value", failure)
            else -> Unit
        }
        return outcome
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

/**
 * `null` while [path] still holds [value]; otherwise [SecretFileRemoval.REMOVED] when it is gone,
 * [SecretFileRemoval.REPLACED] when it holds something else, [SecretFileRemoval.LEFT] when it
 * cannot be read to tell. The content is compared, never kept or logged.
 */
private fun changedFrom(
    value: ByteArray,
    path: Path,
    read: (Path) -> ByteArray,
): SecretFileRemoval? =
    try {
        if (read(path).contentEquals(value)) null else SecretFileRemoval.REPLACED
    } catch (_: NoSuchFileException) {
        SecretFileRemoval.REMOVED
    } catch (_: Exception) {
        SecretFileRemoval.LEFT
    }

/**
 * The bytes of [path] read through `java.io`, which still works on an interrupted thread (a
 * channel read fails there with `ClosedByInterruptException`); a missing file is reported as
 * [NoSuchFileException].
 */
private fun readUninterruptibly(path: Path): ByteArray =
    try {
        FileInputStream(path.toFile()).use { it.readAllBytes() }
    } catch (missing: FileNotFoundException) {
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(path.toString())
        throw missing
    }

private val ENV_KEY_PATTERN = Regex("[A-Za-z_][A-Za-z0-9_]*")

/**
 * Write [value] to [path] owner-only **and atomically**: the content is staged
 * in a uniquely named temporary file in the same directory (created 0600 before
 * any byte is written) and moved into place with `ATOMIC_MOVE`, so a reader
 * never observes a partial or group-readable document. Used for the inference
 * credential file, which is rewritten on every manifest refresh while a
 * launch may be reading it (the proxy retries a briefly unreadable file), for
 * the one-time capability file, which a running proxy re-reads as its
 * session-liveness signal, and for the frozen telemetry policy, which every
 * activation of the enrollment rewrites while a launch may be reading it
 * ([writeFrozenTelemetryPolicy]).
 */
internal fun writeOwnerOnlyFileAtomically(
    path: Path,
    value: String,
) {
    val absolute = path.toAbsolutePath().normalize()
    val directory = absolute.parent ?: throw IllegalArgumentException("the file path has no parent directory")
    Files.createDirectories(directory)
    val temporary = Files.createTempFile(directory, ".${absolute.fileName}.", ".tmp")
    try {
        try {
            Files.setPosixFilePermissions(
                temporary,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        } catch (_: UnsupportedOperationException) {
            // Windows and non-POSIX filesystems: the ACL keeps the file user-scoped.
        }
        Files.writeString(temporary, value, StandardCharsets.UTF_8, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)
        // A running proxy re-reads the capability file every few seconds; on Windows the
        // replace is refused while it has the file open, so it is retried briefly.
        LockedFileRetry.run {
            try {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
        }
    } finally {
        Files.deleteIfExists(temporary)
    }
}

/**
 * The inference credential document the proxy reads:
 * `{"schema_version":"1","credential_env_key":<env var>,"credential":<bearer>}`
 * (canonical JSON; key order is irrelevant to the proxy's JSON parser).
 */
internal fun inferenceCredentialDocument(
    credentialEnvKey: String,
    credential: String,
): String =
    canonicalJson(
        linkedMapOf(
            "schema_version" to AcpHostRegistration.INFERENCE_CREDENTIAL_SCHEMA_VERSION,
            "credential_env_key" to credentialEnvKey,
            "credential" to credential,
        ),
    )

/**
 * Write the study's inference credential for a gateway-bound agent to [path]:
 * owner-only, atomically replaced, and read back verbatim so a launch can never
 * pick up a document the proxy would reject. Fails (never throws) on an env key
 * that is not a valid variable name or a credential that is blank or carries
 * control characters — exactly the documents the proxy refuses. No failure
 * message ever includes the credential.
 */
internal fun writeInferenceCredentialFile(
    path: Path,
    credentialEnvKey: String,
    credential: String,
): Result<Unit> =
    runCatching {
        require(ENV_KEY_PATTERN.matches(credentialEnvKey)) {
            "the inference credential env key is not a valid environment variable name"
        }
        require(credential.isNotBlank()) { "the inference credential is blank" }
        require(credential.none { it < ' ' || it == '\u007f' }) {
            "the inference credential contains control characters"
        }
        val document = inferenceCredentialDocument(credentialEnvKey, credential)
        writeOwnerOnlyFileAtomically(path, document)
        val reloaded = Files.readString(path.toAbsolutePath().normalize(), StandardCharsets.UTF_8)
        require(reloaded == document) { "the inference credential file could not be read back verbatim" }
    }
