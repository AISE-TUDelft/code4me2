package me.code4me.research.proxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.code4me.services.agent.AcpRegistryWriter
import me.code4me.services.agent.isWindowsHost
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.fail
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit

class StaleResearchEntrySweepTest {
    private lateinit var directory: Path
    private lateinit var registry: Path
    private lateinit var researchRoot: Path

    @BeforeEach
    fun setUp() {
        directory = Files.createTempDirectory("stale-research-entries")
        registry = directory.resolve("acp.json")
        researchRoot = Files.createDirectories(directory.resolve("system/code4me/research"))
    }

    @Test
    fun `an entry of an ended enrollment is removed with its capability and credential files`() {
        AcpRegistryWriter(registry).registerProxyEntry("Third Party", "/bin/agent", emptyList(), emptyMap())
        val own = register(OWN, "enrollment-2", "own-capability")
        val stale = register(name("project-a"), "enrollment-1", "stale-capability", credential = true)

        val sweep = sweep(active = "enrollment-2", ended = setOf("enrollment-1")).getOrThrow()

        assertEquals(listOf("enrollment-1"), sweep.endedEnrollmentIds)
        assertEquals(1, sweep.removedEnded)
        assertEquals(0, sweep.removedDead)
        assertEquals(setOf("Third Party", OWN), servers().keys)
        assertFalse(Files.exists(stale.capability), "the ended entry's capability is deleted")
        assertFalse(Files.exists(stale.credential!!), "the ended entry's credential is deleted")
        assertTrue(Files.exists(own.capability), "the own entry's files are untouched")
    }

    @Test
    fun `an entry whose capability file is missing, empty or rewritten is removed without touching files`() {
        val missing = register(name("missing"), "enrollment-2", "capability-missing")
        Files.delete(missing.capability)
        val empty = register(name("empty"), "enrollment-2", "capability-empty", credential = true)
        Files.writeString(empty.capability, "")
        val rewritten = register(name("rewritten"), "enrollment-2", "capability-old")
        Files.writeString(rewritten.capability, "capability-new")
        register(OWN, "enrollment-2", "own-capability")

        val sweep =
            sweep(active = "enrollment-2", ended = emptySet(), removeSecret = { _, _ -> fail("no file is touched for a dead entry") })
                .getOrThrow()

        assertEquals(3, sweep.removedDead)
        assertEquals(emptyList<String>(), sweep.endedEnrollmentIds)
        assertEquals(setOf(OWN), servers().keys)
        assertEquals("", Files.readString(empty.capability))
        assertTrue(Files.exists(empty.credential!!))
        assertEquals("capability-new", Files.readString(rewritten.capability))
    }

    @Test
    fun `the own entry, unknown enrollments, unmarked entries and live entries of the active enrollment are kept`() {
        // The own entry is never touched, even when its enrollment ended and its file is gone.
        Files.delete(register(OWN, "enrollment-1", "own-capability").capability)
        // Another account on this machine: unknown here, dead-looking or not.
        Files.delete(register(name("other-account"), "enrollment-foreign", "foreign-capability").capability)
        // Another project, window or IDE of the active enrollment.
        register(name("live"), "enrollment-2", "live-capability")
        // Not this plugin's: no marker, or not a research proxy entry name.
        register(name("unmarked"), "enrollment-1", "unmarked-capability", marker = false)
        register("Somebody Else's Agent", "enrollment-1", "foreign-name-capability")
        val before = Files.readString(registry)

        val sweep = sweep(active = "enrollment-2", ended = setOf("enrollment-1"), removeSecret = { _, _ -> fail("nothing is removed") })
            .getOrThrow()

        assertEquals(0, sweep.removed)
        assertEquals(before, Files.readString(registry), "a sweep that removes nothing never rewrites the registry")
    }

    @Test
    fun `secret files outside the research directory are never deleted`() {
        val elsewhere = Files.createDirectories(directory.resolve("elsewhere"))
        val outsideCapability = elsewhere.resolve("capability.txt")
        val outsideCredential = elsewhere.resolve("credential.json")
        val nested = Files.createDirectories(researchRoot.resolve("nested")).resolve("capability.txt")
        listOf(outsideCapability, outsideCredential, nested).forEach { Files.writeString(it, "value") }
        AcpRegistryWriter(registry).registerProxyEntry(
            name("outside"),
            "/proxy",
            listOf(
                AcpHostRegistration.CAPABILITY_FILE_FLAG,
                researchRoot.resolve("../../../elsewhere/capability.txt").toString(),
                AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_FLAG,
                outsideCredential.toString(),
                AcpHostRegistration.AGENT_CMD_FLAG,
                "agent",
            ),
            markerEnv("enrollment-1"),
        )
        AcpRegistryWriter(registry).registerProxyEntry(
            name("relative-and-nested"),
            "/proxy",
            listOf(AcpHostRegistration.CAPABILITY_FILE_FLAG, "research/capability.txt", AcpHostRegistration.AGENT_CMD_FLAG, "agent"),
            markerEnv("enrollment-1") + (AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_ENV_VAR to nested.toString()),
        )

        val sweep = sweep(active = null, ended = setOf("enrollment-1"), removeSecret = { _, _ -> fail("only research-directory files") })
            .getOrThrow()

        assertEquals(2, sweep.removedEnded)
        assertEquals(4, sweep.secretFilesOutside)
        assertTrue(listOf(outsideCapability, outsideCredential, nested).all { Files.exists(it) })
        assertEquals(emptySet<String>(), servers().keys)
    }

    @Test
    fun `secret files Windows keeps locked are emptied or reported, and a rewritten one is left alone`() {
        val emptied = register(name("emptied"), "enrollment-1", "capability-emptied")
        val left = register(name("left"), "enrollment-3", "capability-left")
        val replaced = register(name("replaced"), "enrollment-4", "capability-replaced")

        val sweep =
            sweep(
                active = null,
                ended = setOf("enrollment-1", "enrollment-3", "enrollment-4"),
                removeSecret = { path, description ->
                    when (path) {
                        emptied.capability ->
                            removeSecretFile(path, description, delaysMs = listOf(1L, 1L), delete = { throw sharingViolation(it) }, warn = { _, _ -> })
                        left.capability ->
                            removeSecretFile(
                                path,
                                description,
                                delaysMs = listOf(1L),
                                delete = { throw sharingViolation(it) },
                                empty = { throw sharingViolation(it) },
                                warn = { _, _ -> },
                            )
                        else ->
                            removeSecretFile(path, description, delaysMs = listOf(1L), delete = {
                                // A new activation rewrote the file while the delete was refused.
                                Files.writeString(it, "capability-of-a-new-activation")
                                throw sharingViolation(it)
                            }, warn = { _, _ -> })
                    }
                },
            ).getOrThrow()

        assertEquals(3, sweep.removedEnded)
        assertEquals(1, sweep.secretFilesLeft)
        assertEquals(0L, Files.size(emptied.capability))
        assertEquals("capability-left", Files.readString(left.capability))
        assertEquals("capability-of-a-new-activation", Files.readString(replaced.capability))
        assertEquals(emptySet<String>(), servers().keys)
    }

    @Test
    fun `a capability file that cannot be read now keeps its entry`() {
        register(name("held"), "enrollment-2", "capability-held")

        val sweep =
            sweep(active = "enrollment-2", ended = emptySet(), read = { throw sharingViolation(it) }).getOrThrow()

        assertEquals(0, sweep.removed)
        assertEquals(setOf(name("held")), servers().keys)
    }

    @Test
    fun `a registry that cannot be parsed is left alone and no file is touched`() {
        val capability = researchRoot.resolve("capability-x.txt")
        Files.writeString(capability, "value")
        Files.writeString(registry, "{not json")

        val sweep = sweep(active = "enrollment-2", ended = setOf("enrollment-1"), removeSecret = { _, _ -> fail("no file is touched") })

        assertTrue(sweep.isFailure)
        assertEquals("{not json", Files.readString(registry))
        assertTrue(Files.exists(capability))
    }

    // ------------------------------------------------------------------
    // No file I/O under the registry lock (2a)
    // ------------------------------------------------------------------

    @Test
    fun `every file is read and removed outside the registry lock`() {
        register(name("ended"), "enrollment-1", "ended-capability", credential = true)
        val dead = register(name("dead"), "enrollment-2", "dead-capability")
        Files.writeString(dead.capability, "rewritten")
        register(name("live"), "enrollment-2", "live-capability")
        register(name("orphan"), "enrollment-2", "orphan-capability", credential = true, owner = owner(41L, STARTED))
        val readsUnderLock = mutableListOf<Boolean>()
        val removalsUnderLock = mutableListOf<Boolean>()

        val sweep =
            sweep(
                active = "enrollment-2",
                ended = setOf("enrollment-1"),
                read = { path ->
                    readsUnderLock += registryLockIsHeld()
                    readSmallRegularFile(path)
                },
                removeSecret = { path, description ->
                    removalsUnderLock += registryLockIsHeld()
                    removeSecretFile(path, description)
                },
                owners = OwnerProcessLookup { pid -> if (pid == 41L) OwnerProcess.Gone else OwnerProcess.Running(null) },
            ).getOrThrow()

        assertEquals(1, sweep.removedEnded)
        assertEquals(1, sweep.removedDead)
        assertEquals(1, sweep.removedOwnerGone)
        assertEquals(setOf(name("live")), servers().keys)
        assertTrue(readsUnderLock.isNotEmpty() && readsUnderLock.none { it }, "no capability file is read under the lock: $readsUnderLock")
        assertEquals(4, removalsUnderLock.size, "the ended and the ownerless entry's capability and credential files")
        assertTrue(removalsUnderLock.none { it }, "no secret file is removed under the lock")
    }

    @Test
    fun `an entry re-registered while it was inspected is kept`() {
        val stale = register(name("reopened"), "enrollment-2", "old-capability")
        Files.writeString(stale.capability, "new-capability")

        val sweep =
            sweep(
                active = "enrollment-2",
                ended = emptySet(),
                read = { path ->
                    // The project reopens: its manager registers the entry again for the new capability.
                    val reregistered = AcpRegistryWriter(registry).registerProxyEntry(name("reopened"), "/proxy", emptyList(), markerEnv("enrollment-2"))
                    assertTrue(reregistered.isSuccess, "a registration never waits for a file read: ${reregistered.exceptionOrNull()}")
                    Files.readAllBytes(path)
                },
                removeSecret = { _, _ -> fail("nothing is removed") },
            ).getOrThrow()

        assertEquals(0, sweep.removed)
        assertEquals(setOf(name("reopened")), servers().keys)
        assertEquals("/proxy", servers().getValue(name("reopened")).jsonObject.getValue("command").jsonPrimitive.content)
    }

    @Test
    fun `a capability file that is a FIFO or a directory is never opened and keeps its entry`() {
        val directory = register(name("directory"), "enrollment-2", "directory-capability")
        Files.delete(directory.capability)
        Files.createDirectory(directory.capability)
        val fifoCapability =
            if (isWindowsHost()) {
                null
            } else {
                val fifo = register(name("fifo"), "enrollment-2", "fifo-capability")
                Files.delete(fifo.capability)
                val made = ProcessBuilder("mkfifo", fifo.capability.toString()).start()
                assertTrue(made.waitFor(10, TimeUnit.SECONDS) && made.exitValue() == 0, "mkfifo")
                fifo.capability
            }

        // A reader that opened the FIFO would wait for a writer forever.
        val sweep =
            assertTimeoutPreemptively<StaleResearchEntrySweep>(Duration.ofSeconds(20)) {
                sweepStaleResearchEntries(AcpRegistryWriter(registry), OWN, "enrollment-2", emptySet(), researchRoot).getOrThrow()
            }

        assertEquals(0, sweep.removed)
        assertEquals(setOfNotNull(name("directory"), fifoCapability?.let { name("fifo") }), servers().keys)
    }

    @Test
    fun `a capability file is read only up to a small bound`() {
        val large = researchRoot.resolve("large.txt")
        Files.write(large, ByteArray(1024 * 1024) { 'a'.code.toByte() })

        assertEquals(16 * 1024, readSmallRegularFile(large).size)
    }

    // ------------------------------------------------------------------
    // Secret files of another IDE's research directory (2b)
    // ------------------------------------------------------------------

    @Test
    fun `secret files of another IDE are deleted only with this plugin's exact shape`() {
        val otherIde = Files.createDirectories(directory.resolve("PyCharm2026.2/code4me/research"))
        val key = "0123456789abcdef0123456789abcdef"
        val capability = otherIde.resolve("capability-$key.txt")
        val credential = otherIde.resolve("inference-credential-$key.json")
        registerFiles(name("other-ide"), "enrollment-1", capability, credential)
        // Wrong prefix, extension, key, directory names or depth: never deleted.
        val lookalikes =
            listOf(
                otherIde.resolve("token-$key.txt"),
                otherIde.resolve("capability-$key.json"),
                otherIde.resolve("inference-credential-$key.txt"),
                Files.createDirectories(directory.resolve("Upper/code4me/research")).resolve("capability-${key.uppercase()}.txt"),
                otherIde.resolve("capability-${key}0.txt"),
                Files.createDirectories(otherIde.resolve("nested")).resolve("capability-$key.txt"),
                Files.createDirectories(directory.resolve("Other/code4me/state")).resolve("capability-$key.txt"),
                Files.createDirectories(directory.resolve("Other/codeforme/research")).resolve("capability-$key.txt"),
            )
        lookalikes.forEachIndexed { index, file -> registerFiles(name("lookalike-$index"), "enrollment-1", file, null) }
        // The exact shape, but a directory: not a file the plugin wrote.
        val directoryShaped = Files.createDirectory(Files.createDirectories(directory.resolve("Dir/code4me/research")).resolve("capability-$key.txt"))
        registerFiles(name("directory-shaped"), "enrollment-1", directoryShaped, null)

        val sweep = sweep(active = null, ended = setOf("enrollment-1")).getOrThrow()

        assertEquals(2 + lookalikes.size, sweep.removedEnded)
        assertFalse(Files.exists(capability), "another IDE's capability of the exact shape is deleted")
        assertFalse(Files.exists(credential), "another IDE's credential of the exact shape is deleted")
        assertTrue(lookalikes.all { Files.readString(it) == "secret" }, "no lookalike is touched")
        assertTrue(Files.isDirectory(directoryShaped))
        assertEquals(lookalikes.size + 1, sweep.secretFilesOutside)
        assertEquals(emptySet<String>(), servers().keys)
    }

    @Test
    fun `a link of the exact shape is never followed nor deleted`() {
        val otherIde = Files.createDirectories(directory.resolve("Other/code4me/research"))
        val victim = Files.writeString(directory.resolve("victim.txt"), "keep me")
        val link = otherIde.resolve("capability-0123456789abcdef0123456789abcdef.txt")
        registerFiles(name("link"), "enrollment-1", link, null)
        Files.delete(link)
        try {
            Files.createSymbolicLink(link, victim)
        } catch (_: Exception) {
            assumeTrue(false, "this machine cannot create symbolic links")
        }

        val sweep = sweep(active = null, ended = setOf("enrollment-1")).getOrThrow()

        assertEquals(1, sweep.removedEnded)
        assertEquals(1, sweep.secretFilesOutside)
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("keep me", Files.readString(victim))
    }

    // ------------------------------------------------------------------
    // Entries of a still-active enrollment whose IDE process is gone (2e)
    // ------------------------------------------------------------------

    @Test
    fun `a live-looking entry of the active enrollment is removed only when its owner process is provably gone`() {
        val gone = register(name("pid-gone"), "enrollment-2", "c-gone", credential = true, owner = owner(11L, STARTED))
        register(name("pid-alive"), "enrollment-2", "c-alive", owner = owner(12L, STARTED))
        val reused = register(name("pid-reused"), "enrollment-2", "c-reused", owner = owner(13L, STARTED))
        register(name("clock-step"), "enrollment-2", "c-step", owner = owner(14L, STARTED))
        register(name("no-marker"), "enrollment-2", "c-none", owner = emptyMap())
        register(name("no-start-recorded"), "enrollment-2", "c-pid-only", owner = mapOf(AcpHostRegistration.OWNER_PID_ENV_VAR to "15"))
        register(name("start-unknown"), "enrollment-2", "c-unknown", owner = owner(16L, STARTED))
        register(name("lookup-fails"), "enrollment-2", "c-fails", owner = owner(17L, STARTED))
        register(name("bad-pid"), "enrollment-2", "c-bad", owner = mapOf(AcpHostRegistration.OWNER_PID_ENV_VAR to "not-a-pid"))
        register(OWN, "enrollment-2", "c-own", owner = owner(11L, STARTED))
        register(name("other-account"), "enrollment-foreign", "c-foreign", owner = owner(11L, STARTED))
        val owners =
            OwnerProcessLookup { pid ->
                when (pid) {
                    11L, 15L -> OwnerProcess.Gone
                    12L -> OwnerProcess.Running(STARTED)
                    13L -> OwnerProcess.Running(STARTED.plus(Duration.ofHours(3)))
                    14L -> OwnerProcess.Running(STARTED.plusSeconds(2))
                    16L -> OwnerProcess.Running(null)
                    17L -> throw SecurityException("no access")
                    else -> fail("unexpected pid $pid")
                }
            }

        val sweep = sweep(active = "enrollment-2", ended = emptySet(), owners = owners).getOrThrow()

        assertEquals(3, sweep.removedOwnerGone, "a gone PID, a reused PID, and a gone PID without a recorded start")
        assertEquals(0, sweep.removedEnded + sweep.removedDead)
        assertEquals(
            setOf(name("pid-alive"), name("clock-step"), name("no-marker"), name("start-unknown"), name("lookup-fails"), name("bad-pid"), OWN, name("other-account")),
            servers().keys,
        )
        assertFalse(Files.exists(gone.capability), "the gone owner's capability is deleted")
        assertFalse(Files.exists(gone.credential!!), "the gone owner's credential is deleted")
        assertFalse(Files.exists(reused.capability))
    }

    @Test
    fun `an ownerless entry's files rewritten by a reopening project are kept`() {
        val reopened = register(name("reopening"), "enrollment-2", "old-capability", credential = true, owner = owner(21L, STARTED))
        val owners =
            OwnerProcessLookup {
                // The project reopens after the capability was inspected: new files, same paths.
                Files.writeString(reopened.capability, "new-capability")
                assertTrue(writeInferenceCredentialFile(reopened.credential!!, "OPENAI_API_KEY", "c4m-" + "n".repeat(24)).isSuccess)
                OwnerProcess.Gone
            }

        val sweep = sweep(active = "enrollment-2", ended = emptySet(), removeSecret = { _, _ -> fail("a rewritten file is not ours") }, owners = owners)
            .getOrThrow()

        assertEquals(1, sweep.removedOwnerGone)
        assertEquals("new-capability", Files.readString(reopened.capability))
        assertTrue(Files.readString(reopened.credential!!).contains("n".repeat(24)))
    }

    @Test
    fun `this process's own registrations carry its marker, are kept, and a re-registration refreshes the marker`() {
        val self = ProcessHandle.current()
        assertEquals(self.pid().toString(), registeringProcessMarker()[AcpHostRegistration.OWNER_PID_ENV_VAR])
        register(name("this-process"), "enrollment-2", "c-this")
        assertEquals(self.pid().toString(), envOf(name("this-process"))[AcpHostRegistration.OWNER_PID_ENV_VAR])
        assertEquals(0, sweep(active = "enrollment-2", ended = emptySet()).getOrThrow().removed, "a live owner keeps its entry")

        register(name("refreshed"), "enrollment-2", "c-refreshed", owner = owner(31L, STARTED))
        register(name("refreshed"), "enrollment-2", "c-refreshed", owner = owner(32L, STARTED.plusSeconds(60)))

        val env = envOf(name("refreshed"))
        assertEquals("32", env[AcpHostRegistration.OWNER_PID_ENV_VAR])
        assertEquals(STARTED.plusSeconds(60).toString(), env[AcpHostRegistration.OWNER_STARTED_AT_ENV_VAR])
    }

    private class Registered(val capability: Path, val credential: Path?)

    /**
     * Register [entryName] the way the session manager does, with its files under the research
     * root. [owner] replaces this process's owner marker when given.
     */
    private fun register(
        entryName: String,
        enrollmentId: String,
        capability: String,
        credential: Boolean = false,
        marker: Boolean = true,
        owner: Map<String, String>? = null,
    ): Registered {
        val key = entryName.substringAfterLast(' ')
        val capabilityFile = researchRoot.resolve("capability-$key.txt")
        val credentialFile = researchRoot.resolve("inference-credential-$key.json").takeIf { credential }
        credentialFile?.let { assertTrue(writeInferenceCredentialFile(it, "OPENAI_API_KEY", "c4m-" + "k".repeat(24)).isSuccess) }
        val env = if (marker) markerEnv(enrollmentId) else mapOf(AcpHostRegistration.ENROLLMENT_ID_ENV_VAR to enrollmentId)
        val registration =
            if (owner == null) {
                AcpHostRegistration(registry, entryName = entryName)
            } else {
                AcpHostRegistration(
                    registryPath = registry,
                    entryName = entryName,
                    registryWriterFactory = { AcpRegistryWriter(it) },
                    capabilityWriter = ::writeOwnerOnlyFileAtomically,
                    capabilityFactory = { "unused" },
                    digestFactory = { "unused" },
                    ownerMarker = { owner },
                )
            }
        val result =
            registration.register(
                resolved = ResolvedProxyRuntime(directory, listOf(directory.resolve("proxy").toString(), "--stdio"), "digest"),
                agentArgv = listOf("agent"),
                spoolEndpoint = "http://127.0.0.1:1/spool",
                capabilityFile = capabilityFile,
                env = env,
                agentDigest = "a".repeat(64),
                capabilityValue = capability,
                inferenceCredentialFile = credentialFile,
            )
        assertTrue(result.isSuccess, result.exceptionOrNull()?.toString())
        return Registered(capabilityFile.toAbsolutePath().normalize(), credentialFile?.toAbsolutePath()?.normalize())
    }

    /** An entry of an ended enrollment whose capability (and credential) files are the given paths, each holding "secret". */
    private fun registerFiles(
        entryName: String,
        enrollmentId: String,
        capability: Path,
        credential: Path?,
    ) {
        listOfNotNull(capability, credential).filter { !Files.isDirectory(it) }.forEach { Files.writeString(it, "secret") }
        val args =
            buildList {
                add(AcpHostRegistration.CAPABILITY_FILE_FLAG)
                add(capability.toString())
                credential?.let {
                    add(AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_FLAG)
                    add(it.toString())
                }
                add(AcpHostRegistration.AGENT_CMD_FLAG)
                add("agent")
            }
        assertTrue(AcpRegistryWriter(registry).registerProxyEntry(entryName, "/proxy", args, markerEnv(enrollmentId)).isSuccess)
    }

    private fun owner(
        pid: Long,
        startedAt: Instant,
    ): Map<String, String> =
        mapOf(AcpHostRegistration.OWNER_PID_ENV_VAR to pid.toString(), AcpHostRegistration.OWNER_STARTED_AT_ENV_VAR to startedAt.toString())

    private fun envOf(entryName: String): Map<String, String> =
        servers().getValue(entryName).jsonObject.getValue("env").jsonObject.mapValues { it.value.jsonPrimitive.content }

    private fun markerEnv(enrollmentId: String): Map<String, String> =
        mapOf(AcpHostRegistration.PROXY_MARKER_ENV_VAR to "digest", AcpHostRegistration.ENROLLMENT_ID_ENV_VAR to enrollmentId)

    private fun sweep(
        active: String?,
        ended: Set<String>,
        read: ((Path) -> ByteArray)? = null,
        removeSecret: ((Path, String) -> SecretFileRemoval)? = null,
        owners: OwnerProcessLookup = OwnerProcessLookup.SYSTEM,
    ): Result<StaleResearchEntrySweep> =
        sweepStaleResearchEntries(
            registryWriter = AcpRegistryWriter(registry),
            ownEntryName = OWN,
            activeEnrollmentId = active,
            endedEnrollmentIds = ended,
            researchRoot = researchRoot,
            readCapabilityFile = read ?: { Files.readAllBytes(it) },
            removeSecret = removeSecret ?: { path, description -> removeSecretFile(path, description) },
            ownerProcesses = owners,
        )

    private fun servers() = Json.parseToJsonElement(Files.readString(registry)).jsonObject.getValue("agent_servers").jsonObject

    /** Whether this JVM holds the registry's file lock (a second lock in the same JVM overlaps). */
    private fun registryLockIsHeld(): Boolean =
        FileChannel.open(registry.resolveSibling("${registry.fileName}.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            try {
                channel.tryLock()?.release()
                false
            } catch (_: OverlappingFileLockException) {
                true
            }
        }

    private fun sharingViolation(path: Path) =
        FileSystemException(path.toString(), null, "The process cannot access the file because it is being used by another process")

    private companion object {
        val OWN = AcpHostRegistration.contextEntryName("ctx-own")
        val STARTED: Instant = Instant.parse("2026-12-01T08:00:00.123Z")

        fun name(context: String) = AcpHostRegistration.contextEntryName("ctx-$context")
    }
}
