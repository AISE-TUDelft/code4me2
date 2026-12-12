package me.code4me.research.proxy

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.code4me.services.agent.AcpRegistryWriter
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/** What one [sweepStaleResearchEntries] did: enrollment ids and counts, never a capability or a path. */
internal data class StaleResearchEntrySweep(
    /** The ended enrollments whose entries this sweep removed, each once. */
    val endedEnrollmentIds: List<String> = emptyList(),
    /** Entries removed because their enrollment ended. */
    val removedEnded: Int = 0,
    /** Entries of the active enrollment removed because their capability file no longer holds their capability. */
    val removedDead: Int = 0,
    /** Secret files of removed entries that could neither be deleted nor emptied ([SecretFileRemoval.LEFT]). */
    val secretFilesLeft: Int = 0,
    /** Secret files of removed entries the sweep may not delete ([deletableSecretPath]); never touched. */
    val secretFilesOutside: Int = 0,
    /** Live-looking entries of the active enrollment removed because the IDE process that registered them is gone. */
    val removedOwnerGone: Int = 0,
) {
    val removed: Int
        get() = removedEnded + removedDead + removedOwnerGone
}

/** What [OwnerProcessLookup] found for a recorded owner PID. */
internal sealed interface OwnerProcess {
    /** No process has that PID now. */
    data object Gone : OwnerProcess

    /** A process has that PID; [startedAt] is `null` when the platform does not tell when it started. */
    data class Running(val startedAt: Instant?) : OwnerProcess
}

/** Looks a process up by PID: the seam tests fake. */
internal fun interface OwnerProcessLookup {
    fun find(pid: Long): OwnerProcess

    companion object {
        val SYSTEM =
            OwnerProcessLookup { pid ->
                ProcessHandle.of(pid).map<OwnerProcess> { OwnerProcess.Running(it.info().startInstant().orElse(null)) }
                    .orElse(OwnerProcess.Gone)
            }
    }
}

/**
 * How far a recorded owner start instant may be from the one the platform reports now and still
 * name the same process. Windows and macOS report the stored creation time, but Linux derives it
 * from the boot time each JVM reads once (whole seconds), which moves with a wall-clock step, so
 * two IDEs can disagree about one process by such a step. A reused PID belongs to a process that
 * started after the owner died, which is after the owner registered, so it differs by far more.
 */
private val OWNER_START_TOLERANCE: Duration = Duration.ofMinutes(1)

/**
 * Remove this plugin's own research proxy entries that outlived their study or their IDE from the
 * ACP registry.
 *
 * Only a project's own manager removes its entry, so an entry whose project is not open (the IDE
 * shut down without project teardown, as Windows does on power-off, or was killed) stays listed in
 * AI Chat. Only entries named [AcpHostRegistration.DEFAULT_ENTRY_NAME]… whose env carries the
 * plugin's [AcpHostRegistration.PROXY_MARKER_ENV_VAR] are considered, and never [ownEntryName].
 * One is removed when
 * - its enrollment is one of [endedEnrollmentIds]; or
 * - its enrollment is [activeEnrollmentId] and its capability file is missing, empty or holds
 *   another value than the entry's env capability: its teardown ran but the unregister failed.
 *   No file is touched then; or
 * - its enrollment is [activeEnrollmentId], its capability file still holds its capability, and
 *   the IDE process its owner marker names ([AcpHostRegistration.OWNER_PID_ENV_VAR]) is provably
 *   gone: no process has that PID, or one that started at another time
 *   ([OWNER_START_TOLERANCE]). Without a marker, or while the platform cannot tell, it is kept.
 *
 * An entry of an enrollment this account does not know (another account on this machine) and a
 * live entry of the active enrollment (another project, window or IDE) are kept, as is one whose
 * capability file cannot be read, or is not a regular file.
 *
 * Every file is read before the registry lock is taken (a capability file on a FIFO, a device or
 * an unreachable network path must never block the lock the UI thread also takes at project
 * close), and only through [readCapabilityFile]. Under the lock, an entry is removed only while
 * its stored JSON is exactly what was inspected, so an entry re-registered meanwhile is kept.
 *
 * The secret files (capability, inference credential) of a removed ended or ownerless entry are
 * removed through [removeSecret] afterwards, outside the lock, and only where [deletableSecretPath]
 * allows: in this IDE's [researchRoot], or with this plugin's exact secret file shape in another
 * IDE's research directory. The registry is shared by every JetBrains IDE and version on the
 * machine, so leaving such an entry "for its owning IDE" would keep it in every AI Chat for good
 * once that IDE was upgraded away, and removing only the entry would orphan its secrets. A file of
 * an ownerless entry is deleted only while it still holds what was inspected: the same project
 * reopening now writes the same paths.
 */
internal fun sweepStaleResearchEntries(
    registryWriter: AcpRegistryWriter,
    ownEntryName: String,
    activeEnrollmentId: String?,
    endedEnrollmentIds: Set<String>,
    researchRoot: Path,
    readCapabilityFile: (Path) -> ByteArray = ::readSmallRegularFile,
    removeSecret: (Path, String) -> SecretFileRemoval = { path, description -> removeSecretFile(path, description) },
    ownerProcesses: OwnerProcessLookup = OwnerProcessLookup.SYSTEM,
): Result<StaleResearchEntrySweep> {
    val snapshot = registryWriter.entries().getOrElse { return Result.failure(it) }
    val candidates = LinkedHashMap<String, Candidate>()
    for ((name, entry) in snapshot) {
        inspect(name, entry, ownEntryName, activeEnrollmentId, endedEnrollmentIds, researchRoot, readCapabilityFile, ownerProcesses)
            ?.let { candidates[name] = it }
    }
    if (candidates.isEmpty()) return Result.success(StaleResearchEntrySweep())
    // An in-memory comparison only: nothing is read while the lock is held.
    val removal = registryWriter.removeEntriesWhere { name, entry -> candidates[name]?.entry == entry }
    return removal.mapCatching { removedNames ->
        val removed = removedNames.mapNotNull { candidates[it] }
        var left = 0
        var outside = 0
        for (candidate in removed) {
            for (file in candidate.files) {
                when (removeEntrySecret(file, researchRoot, readCapabilityFile, removeSecret)) {
                    SecretOutcome.LEFT -> left++
                    SecretOutcome.OUTSIDE -> outside++
                    SecretOutcome.DONE -> Unit
                    // Rewritten since inspection: a new registration owns the file and its sibling.
                    SecretOutcome.REWRITTEN -> break
                }
            }
        }
        StaleResearchEntrySweep(
            endedEnrollmentIds = removed.filter { it.kind == Kind.ENDED }.map { it.enrollmentId }.distinct(),
            removedEnded = removed.count { it.kind == Kind.ENDED },
            removedDead = removed.count { it.kind == Kind.DEAD },
            secretFilesLeft = left,
            secretFilesOutside = outside,
            removedOwnerGone = removed.count { it.kind == Kind.OWNER_GONE },
        )
    }
}

private enum class Kind { ENDED, DEAD, OWNER_GONE }

/**
 * A secret file named by a removed entry. When [guarded], it is deleted only while it still holds
 * [inspected] (`null`: it could not be read at inspection, so it is never deleted).
 */
private class SecretFile(
    val path: String,
    val description: String,
    val guarded: Boolean = false,
    val inspected: ByteArray? = null,
)

private class Candidate(
    val entry: JsonObject,
    val kind: Kind,
    val enrollmentId: String,
    val files: List<SecretFile>,
)

private fun inspect(
    name: String,
    entry: JsonObject,
    ownEntryName: String,
    activeEnrollmentId: String?,
    endedEnrollmentIds: Set<String>,
    researchRoot: Path,
    read: (Path) -> ByteArray,
    ownerProcesses: OwnerProcessLookup,
): Candidate? {
    if (name == ownEntryName || !name.startsWith(AcpHostRegistration.DEFAULT_ENTRY_NAME)) return null
    if (entry.envString(AcpHostRegistration.PROXY_MARKER_ENV_VAR).isNullOrBlank()) return null
    val enrollmentId = entry.envString(AcpHostRegistration.ENROLLMENT_ID_ENV_VAR)?.takeIf { it.isNotBlank() } ?: return null
    val capabilityFile = entry.argAfter(AcpHostRegistration.CAPABILITY_FILE_FLAG)
    val credentialFile =
        entry.argAfter(AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_FLAG)
            ?: entry.envString(AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_ENV_VAR)
    if (enrollmentId in endedEnrollmentIds) {
        val files =
            listOfNotNull(
                capabilityFile?.let { SecretFile(it, CAPABILITY_DESCRIPTION) },
                credentialFile?.let { SecretFile(it, CREDENTIAL_DESCRIPTION) },
            )
        return Candidate(entry, Kind.ENDED, enrollmentId, files)
    }
    if (enrollmentId != activeEnrollmentId || capabilityFile == null) return null
    val capability = inspectCapability(capabilityFile, entry.envString(AcpHostRegistration.CAPABILITY_ENV_VAR), read)
    return when (capability) {
        CapabilityFile.Gone -> Candidate(entry, Kind.DEAD, enrollmentId, emptyList())
        CapabilityFile.Unknown -> null
        is CapabilityFile.Live -> {
            if (!ownerIsGone(entry, ownerProcesses)) return null
            val files =
                listOfNotNull(
                    SecretFile(capabilityFile, CAPABILITY_DESCRIPTION, guarded = true, inspected = capability.content),
                    credentialFile?.let { file ->
                        SecretFile(file, CREDENTIAL_DESCRIPTION, guarded = true, inspected = readForGuard(file, researchRoot, read))
                    },
                )
            Candidate(entry, Kind.OWNER_GONE, enrollmentId, files)
        }
    }
}

private sealed interface CapabilityFile {
    /** Missing, blank, or another token than the entry's: the stale-session guard reads it as a finished chat. */
    data object Gone : CapabilityFile

    /** Holds exactly the entry's capability. */
    class Live(val content: ByteArray) : CapabilityFile

    /** Cannot be read now, is not a regular file, or the entry carries no capability to compare. */
    data object Unknown : CapabilityFile
}

/**
 * What [file] says about the entry's chat, as the proxy's stale-session guard reads it. The values
 * are compared in memory and never kept beyond the sweep or logged.
 */
private fun inspectCapability(
    file: String,
    envCapability: String?,
    read: (Path) -> ByteArray,
): CapabilityFile {
    val content =
        try {
            read(Path.of(file))
        } catch (_: NoSuchFileException) {
            return CapabilityFile.Gone
        } catch (_: Exception) {
            return CapabilityFile.Unknown
        }
    val token = String(content, StandardCharsets.UTF_8).trim()
    if (token.isEmpty()) return CapabilityFile.Gone
    val expected = envCapability?.trim()?.takeIf { it.isNotEmpty() } ?: return CapabilityFile.Unknown
    val same = MessageDigest.isEqual(token.toByteArray(StandardCharsets.UTF_8), expected.toByteArray(StandardCharsets.UTF_8))
    return if (same) CapabilityFile.Live(content) else CapabilityFile.Gone
}

/** The content of a file the sweep may delete later, or `null` when it cannot be read now. */
private fun readForGuard(
    file: String,
    researchRoot: Path,
    read: (Path) -> ByteArray,
): ByteArray? {
    val path = deletableSecretPath(researchRoot, file) ?: return null
    return try {
        read(path)
    } catch (_: Exception) {
        null
    }
}

/** Whether the IDE process [entry]'s owner marker names is provably gone; unknown is `false`. */
private fun ownerIsGone(
    entry: JsonObject,
    ownerProcesses: OwnerProcessLookup,
): Boolean {
    val pid = entry.envString(AcpHostRegistration.OWNER_PID_ENV_VAR)?.toLongOrNull()?.takeIf { it > 0 } ?: return false
    val recorded =
        entry.envString(AcpHostRegistration.OWNER_STARTED_AT_ENV_VAR)?.let {
            try {
                Instant.parse(it)
            } catch (_: Exception) {
                null
            }
        }
    val owner =
        try {
            ownerProcesses.find(pid)
        } catch (_: Exception) {
            return false
        }
    return when (owner) {
        OwnerProcess.Gone -> true
        is OwnerProcess.Running -> {
            val started = owner.startedAt ?: return false
            recorded != null && Duration.between(recorded, started).abs() > OWNER_START_TOLERANCE
        }
    }
}

private enum class SecretOutcome { DONE, LEFT, OUTSIDE, REWRITTEN }

private fun removeEntrySecret(
    file: SecretFile,
    researchRoot: Path,
    read: (Path) -> ByteArray,
    removeSecret: (Path, String) -> SecretFileRemoval,
): SecretOutcome {
    val path = deletableSecretPath(researchRoot, file.path) ?: return SecretOutcome.OUTSIDE
    val attributes =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            return SecretOutcome.DONE
        } catch (_: Exception) {
            return SecretOutcome.LEFT
        }
    // A link, directory, FIFO or device is never touched, nor what a link points at.
    if (!attributes.isRegularFile) return SecretOutcome.OUTSIDE
    if (file.guarded) {
        val inspected = file.inspected ?: return SecretOutcome.LEFT
        val now =
            try {
                read(path)
            } catch (_: NoSuchFileException) {
                return SecretOutcome.DONE
            } catch (_: Exception) {
                return SecretOutcome.LEFT
            }
        if (!now.contentEquals(inspected)) return SecretOutcome.REWRITTEN
    }
    return if (removeSecret(path, file.description) == SecretFileRemoval.LEFT) SecretOutcome.LEFT else SecretOutcome.DONE
}

/** This plugin's secret file names: `capability-<key>.txt` and `inference-credential-<key>.json`. */
private val SECRET_FILE_NAME = Regex("(capability-[0-9a-f]{32}\\.txt|inference-credential-[0-9a-f]{32}\\.json)")

/**
 * [file] as the normalized absolute path the sweep may delete, or `null`: a direct child of this
 * IDE's [researchRoot], or a file of this plugin's exact shape in another IDE's research directory
 * (another JetBrains product, or the previous version's system directory after an upgrade):
 * `<dir>/code4me/research/capability-<32 hex>.txt` or `.../inference-credential-<32 hex>.json`.
 * Pure: whether it is a regular file is checked before it is touched.
 */
internal fun deletableSecretPath(
    researchRoot: Path,
    file: String,
): Path? =
    try {
        val path = Path.of(file)
        val normalized = path.normalize()
        when {
            !path.isAbsolute -> null
            normalized.parent == researchRoot.toAbsolutePath().normalize() -> normalized
            isResearchSecretShape(normalized) -> normalized
            else -> null
        }
    } catch (_: Exception) {
        null
    }

private fun isResearchSecretShape(path: Path): Boolean {
    val research = path.parent ?: return false
    val code4me = research.parent ?: return false
    return code4me.parent != null &&
        research.fileName?.toString() == "research" &&
        code4me.fileName?.toString() == "code4me" &&
        SECRET_FILE_NAME.matches(path.fileName?.toString().orEmpty())
}

/** Capability and credential files are tiny; anything longer is another value anyway. */
private const val SECRET_FILE_READ_LIMIT = 16 * 1024

/**
 * At most the first [SECRET_FILE_READ_LIMIT] bytes of [path], which must be a regular file; a link
 * is never followed. A FIFO, device, directory or link is never opened (opening a FIFO blocks
 * until a writer appears) and is reported as an [IOException]; a missing file as
 * [NoSuchFileException].
 */
internal fun readSmallRegularFile(path: Path): ByteArray {
    val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (!attributes.isRegularFile) throw IOException("not a regular file")
    return Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(SECRET_FILE_READ_LIMIT) }
}

private const val CAPABILITY_DESCRIPTION = "one-time capability"
private const val CREDENTIAL_DESCRIPTION = "inference credential"

private fun JsonObject.envString(key: String): String? =
    ((this["env"] as? JsonObject)?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The value after [flag] among the proxy options; the agent argv after `--agent-cmd` is never read. */
private fun JsonObject.argAfter(flag: String): String? {
    val args = this["args"] as? JsonArray ?: return null
    for (index in 0 until args.size - 1) {
        val token = (args[index] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (token == AcpHostRegistration.AGENT_CMD_FLAG) return null
        if (token == flag) return (args[index + 1] as? JsonPrimitive)?.takeIf { it.isString }?.content
    }
    return null
}
