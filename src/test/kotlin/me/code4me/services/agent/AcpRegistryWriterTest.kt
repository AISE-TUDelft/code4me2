package me.code4me.services.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AcpRegistryWriterTest {
    @Test
    fun `concurrent project registrations preserve every proxy entry`() {
        val directory = Files.createTempDirectory("acp-registry-concurrent")
        val registry = directory.resolve("acp.json")
        val workers = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val writes =
                (1..8).map { index ->
                    workers.submit<Result<Unit>> {
                        start.await()
                        AcpRegistryWriter(registry).registerProxyEntry(
                            name = "Code4Me Research Proxy $index",
                            command = "/runtime/proxy",
                            args = emptyList(),
                            env = emptyMap(),
                        )
                    }
                }
            start.countDown()
            writes.forEach { assertTrue(it.get(10, TimeUnit.SECONDS).isSuccess) }

            val servers = Json.parseToJsonElement(Files.readString(registry)).jsonObject.getValue("agent_servers").jsonObject
            assertEquals(8, servers.size)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `managed registration preserves third party entries and backs up local dev`() {
        val directory = Files.createTempDirectory("acp-registry")
        val registry = directory.resolve("acp.json")
        Files.writeString(registry, """{"custom":"kept","agent_servers":{"Other":{"command":"other"},"Code4Me Agent":{"command":"/repo/local-dev/.venv/bin/python"}}}""")

        val result = AcpRegistryWriter(registry).registerManagedAgent("/runtime/code4me-agent", "/bridges")

        assertTrue(result.isSuccess)
        val root = Json.parseToJsonElement(Files.readString(registry)).jsonObject
        assertEquals("kept", root["custom"]?.toString()?.trim('"'))
        val servers = root.getValue("agent_servers").jsonObject
        assertTrue(servers.containsKey("Other"))
        assertTrue(servers.containsKey("Code4Me Agent (local-dev backup)"))
        assertTrue(servers.getValue("Code4Me Agent").toString().contains("--managed"))
    }

    @Test
    fun `managed registration puts the runtime launch arguments before --managed`() {
        val registry = Files.createTempDirectory("acp-registry-launch").resolve("acp.json")

        val result = AcpRegistryWriter(registry).registerManagedAgent(
            "C:/runtime/code4me2-agent.exe", "/bridges", listOf("-I", "-B", "-X", "utf8", "-m", "code4me2_agent"),
        )

        assertTrue(result.isSuccess)
        val entry = Json.parseToJsonElement(Files.readString(registry)).jsonObject
            .getValue("agent_servers").jsonObject.getValue("Code4Me Agent").jsonObject
        assertEquals("C:/runtime/code4me2-agent.exe", entry.getValue("command").jsonPrimitive.content)
        assertEquals(
            listOf("-I", "-B", "-X", "utf8", "-m", "code4me2_agent", "--managed"),
            entry.getValue("args").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `invalid registry remains untouched`() {
        val directory = Files.createTempDirectory("acp-registry-invalid")
        val registry = directory.resolve("acp.json")
        Files.writeString(registry, "not json")

        val result = AcpRegistryWriter(registry).registerManagedAgent("agent", "bridges")

        assertTrue(result.isFailure)
        assertEquals("not json", Files.readString(registry))
        assertFalse(Files.exists(directory.resolve("acp.json.tmp")))
    }

    @Test
    fun `a proxy registration leaves the registry owner only`() {
        val directory = Files.createTempDirectory("acp-registry-perms")
        val registry = directory.resolve("acp.json")
        val writer = AcpRegistryWriter(registry)
        val env = mapOf("CODE4ME_RESEARCH_CAPABILITY" to "one-time-secret")

        assertTrue(
            writer.registerProxyEntry(
                name = "Code4Me Research Proxy",
                command = "/runtime/proxy",
                args = listOf("--agent-digest", "a".repeat(64), "--agent-cmd", "agent"),
                env = env,
            ).isSuccess,
        )

        // A registry written by an older plugin (or a copy) may be loose while
        // still carrying the capability in the entry env; an idempotent refresh
        // must tighten it even though the entry itself is already correct.
        loosen(registry)
        assertTrue(
            writer.registerProxyEntry(
                name = "Code4Me Research Proxy",
                command = "/runtime/proxy",
                args = listOf("--agent-digest", "a".repeat(64), "--agent-cmd", "agent"),
                env = env,
            ).isSuccess,
        )

        assertOwnerOnly(registry)
    }

    @Test
    fun `an idempotent managed registration also leaves the registry owner only`() {
        val directory = Files.createTempDirectory("acp-registry-managed-perms")
        val registry = directory.resolve("acp.json")
        val writer = AcpRegistryWriter(registry)

        assertTrue(writer.registerManagedAgent("/runtime/agent", "/bridges").isSuccess)
        // A registry copied from an older install may be loose; the no-op
        // refresh must restore the owner-only invariant.
        loosen(registry)
        assertTrue(writer.registerManagedAgent("/runtime/agent", "/bridges").isSuccess)

        assertOwnerOnly(registry)
    }

    @Test
    fun `developer entries keep the research entry and leave the registry owner only`() {
        val registry = Files.createTempDirectory("acp-registry-developer").resolve("acp.json")
        val research = mapOf("CODE4ME_RESEARCH_CAPABILITY" to "one-time-secret")
        assertTrue(
            AcpRegistryWriter(registry)
                .registerProxyEntry("Code4Me Research Proxy", "/runtime/proxy", emptyList(), research)
                .isSuccess,
        )
        loosen(registry)

        AcpManager.writeDeveloperEntries(
            registry,
            "/usr/local/bin/goose",
            mapOf("GOOSE_PROVIDER" to "openai"),
            "http://127.0.0.1:8765/",
            "/src/codex-acp",
        )

        val servers = servers(registry)
        assertEquals(setOf("Code4Me Research Proxy", AcpManager.GOOSE_ENTRY_NAME, AcpManager.CODEX_ENTRY_NAME), servers.keys)
        val codex = servers.getValue(AcpManager.CODEX_ENTRY_NAME).jsonObject
        // npm must not print its script banner onto the ACP stdout.
        assertEquals(
            listOf("npm", "run", "--silent", "start", "--prefix", "/src/codex-acp"),
            codex.getValue("args").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals("http://127.0.0.1:8765/v1", codex.getValue("env").jsonObject.getValue("CODEX_PROXY_URL").jsonPrimitive.content)
        assertOwnerOnly(registry)
    }

    @Test
    fun `developer writes never replace a registry they cannot parse`() {
        val registry = Files.createTempDirectory("acp-registry-developer-invalid").resolve("acp.json")
        Files.writeString(registry, "{not json")

        writeDeveloperEntries(registry)
        AcpManager.removeDeveloperEntry(registry, AcpManager.GOOSE_ENTRY_NAME)

        assertEquals("{not json", Files.readString(registry))
    }

    @Test
    fun `removing a developer entry keeps every other entry`() {
        val registry = Files.createTempDirectory("acp-registry-developer-remove").resolve("acp.json")
        assertTrue(AcpRegistryWriter(registry).registerProxyEntry("Third Party", "/bin/agent", emptyList(), emptyMap()).isSuccess)
        writeDeveloperEntries(registry)

        AcpManager.removeDeveloperEntry(registry, AcpManager.GOOSE_ENTRY_NAME)

        assertEquals(setOf("Third Party", AcpManager.CODEX_ENTRY_NAME), servers(registry).keys)
    }

    @Test
    fun `developer and research writers running together lose no entry`() {
        val registry = Files.createTempDirectory("acp-registry-mixed").resolve("acp.json")
        val workers = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val research =
                (1..6).map { index ->
                    workers.submit<Result<Unit>> {
                        start.await()
                        AcpRegistryWriter(registry).registerProxyEntry(
                            "Code4Me Research Proxy $index",
                            "/runtime/proxy",
                            emptyList(),
                            emptyMap(),
                        )
                    }
                }
            val developer =
                (1..6).map {
                    workers.submit {
                        start.await()
                        writeDeveloperEntries(registry)
                    }
                }
            start.countDown()
            research.forEach { assertTrue(it.get(10, TimeUnit.SECONDS).isSuccess) }
            developer.forEach { it.get(10, TimeUnit.SECONDS) }

            val names = servers(registry).keys
            assertTrue((1..6).all { "Code4Me Research Proxy $it" in names })
            assertTrue(AcpManager.GOOSE_ENTRY_NAME in names && AcpManager.CODEX_ENTRY_NAME in names)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    fun `a predicate removal decides under the registry lock and preserves foreign entries and unknown fields`() {
        val registry = Files.createTempDirectory("acp-registry-remove-where").resolve("acp.json")
        Files.writeString(
            registry,
            """
            {"custom":{"nested":[1,{"deep":true}]},"agent_servers":{
              "Other":{"command":"other","extra":{"kept":1}},
              "Code4Me Research Proxy · stale":{"command":"/proxy","env":{"CODE4ME_RESEARCH_PROXY":"digest"},"future":"field"},
              "Code4Me Research Proxy · unmarked":{"command":"/proxy","env":{}},
              "Not An Object":"text"
            },"version":3}
            """.trimIndent(),
        )
        val before = Json.parseToJsonElement(Files.readString(registry)).jsonObject
        val offered = mutableListOf<String>()
        val lockHeldWhileDeciding = mutableListOf<Boolean>()

        val removed =
            AcpRegistryWriter(registry).removeEntriesWhere { name, entry ->
                offered += name
                lockHeldWhileDeciding += registryLockIsHeld(registry)
                entry["env"]?.jsonObject?.containsKey("CODE4ME_RESEARCH_PROXY") == true
            }

        assertEquals(listOf("Code4Me Research Proxy · stale"), removed.getOrThrow())
        assertEquals(listOf("Other", "Code4Me Research Proxy · stale", "Code4Me Research Proxy · unmarked"), offered)
        assertTrue(lockHeldWhileDeciding.all { it }, "every decision is made while the registry lock is held")
        val after = Json.parseToJsonElement(Files.readString(registry)).jsonObject
        assertEquals(before.getValue("custom"), after.getValue("custom"))
        assertEquals(before.getValue("version"), after.getValue("version"))
        val servers = after.getValue("agent_servers").jsonObject
        assertEquals(setOf("Other", "Code4Me Research Proxy · unmarked", "Not An Object"), servers.keys)
        assertEquals(before.getValue("agent_servers").jsonObject.getValue("Other"), servers.getValue("Other"))
        assertEquals(before.getValue("agent_servers").jsonObject.getValue("Not An Object"), servers.getValue("Not An Object"))
        assertOwnerOnly(registry)
    }

    @Test
    fun `a registration racing a predicate removal waits for it and is kept`() {
        val registry = Files.createTempDirectory("acp-registry-remove-race").resolve("acp.json")
        val writer = AcpRegistryWriter(registry)
        assertTrue(writer.registerProxyEntry("Code4Me Research Proxy · stale", "/proxy", emptyList(), emptyMap()).isSuccess)
        val worker = Executors.newSingleThreadExecutor()
        try {
            var registration: java.util.concurrent.Future<Result<Unit>>? = null
            val removed =
                writer.removeEntriesWhere { name, _ ->
                    registration =
                        worker.submit<Result<Unit>> {
                            AcpRegistryWriter(registry).registerProxyEntry("Code4Me Research Proxy · new", "/proxy", emptyList(), emptyMap())
                        }
                    Thread.sleep(200)
                    assertFalse(registration!!.isDone, "a concurrent registration must wait for the decision and the write")
                    name == "Code4Me Research Proxy · stale"
                }

            assertEquals(listOf("Code4Me Research Proxy · stale"), removed.getOrThrow())
            assertTrue(registration!!.get(10, TimeUnit.SECONDS).isSuccess)
            assertEquals(setOf("Code4Me Research Proxy · new"), servers(registry).keys)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `a predicate removal never rewrites a registry it cannot parse or creates a missing one`() {
        val directory = Files.createTempDirectory("acp-registry-remove-invalid")
        val registry = directory.resolve("acp.json")

        assertEquals(emptyList<String>(), AcpRegistryWriter(registry).removeEntriesWhere { _, _ -> true }.getOrThrow())
        assertFalse(Files.exists(registry))

        Files.writeString(registry, "{not json")
        assertTrue(AcpRegistryWriter(registry).removeEntriesWhere { _, _ -> true }.isFailure)
        assertEquals("{not json", Files.readString(registry))
    }

    @Test
    fun `the entry snapshot lists object entries, writes nothing and fails on a registry it cannot parse`() {
        val directory = Files.createTempDirectory("acp-registry-entries")
        val registry = directory.resolve("acp.json")
        assertEquals(emptyMap<String, Any>(), AcpRegistryWriter(registry).entries().getOrThrow())
        assertFalse(Files.exists(registry))

        val document = """{"agent_servers":{"Agent":{"command":"agent","env":{"K":"V"}},"Not An Object":"text"},"version":3}"""
        Files.writeString(registry, document)
        val entries = AcpRegistryWriter(registry).entries().getOrThrow()

        assertEquals(setOf("Agent"), entries.keys)
        assertEquals(Json.parseToJsonElement(document).jsonObject.getValue("agent_servers").jsonObject.getValue("Agent"), entries.getValue("Agent"))
        assertEquals(document, Files.readString(registry))

        Files.writeString(registry, "{not json")
        assertTrue(AcpRegistryWriter(registry).entries().isFailure)
        assertEquals("{not json", Files.readString(registry))
    }

    /** Whether this JVM holds the registry's file lock (a second lock in the same JVM overlaps). */
    private fun registryLockIsHeld(registry: Path): Boolean =
        java.nio.channels.FileChannel
            .open(registry.resolveSibling("${registry.fileName}.lock"), java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE)
            .use { channel ->
                try {
                    channel.tryLock()?.release()
                    false
                } catch (_: java.nio.channels.OverlappingFileLockException) {
                    true
                }
            }

    /**
     * Owner-only means mode 0600 where the file system has POSIX permissions. Windows has
     * no mode bits: `~/.jetbrains/acp.json` stays private through the per-user ACL it
     * inherits from the user profile, and the writer deliberately neither widens nor
     * rewrites that ACL (see `AcpRegistryWriter.restrictToOwner`).
     */
    private fun posix(path: Path): Boolean = Files.getFileStore(path).supportsFileAttributeView(PosixFileAttributeView::class.java)

    /** Make the registry group/world accessible, as an older plugin or a copy might have left it. POSIX only. */
    private fun loosen(registry: Path) {
        if (posix(registry)) Files.setPosixFilePermissions(registry, PosixFilePermission.entries.toSet())
    }

    private fun assertOwnerOnly(registry: Path) {
        if (posix(registry)) {
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(registry))
            return
        }
        // Windows: exactly the ACL a new file in the same directory inherits (no added grant).
        val probe = Files.createTempFile(registry.parent, "inherited", ".probe")
        try {
            assertEquals(acl(probe), acl(registry))
        } finally {
            Files.deleteIfExists(probe)
        }
    }

    private fun acl(path: Path) = Files.getFileAttributeView(path, AclFileAttributeView::class.java).acl

    private fun writeDeveloperEntries(registry: java.nio.file.Path) =
        AcpManager.writeDeveloperEntries(registry, "/usr/local/bin/goose", emptyMap(), "http://127.0.0.1:8765", "/src/codex-acp")

    private fun servers(registry: java.nio.file.Path) =
        Json.parseToJsonElement(Files.readString(registry)).jsonObject.getValue("agent_servers").jsonObject
}
