package me.code4me.services.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import me.code4me.research.bootstrap.AgentReleaseRef
import me.code4me.research.proxy.ProductionPackagedAgentInstaller
import me.code4me.research.proxy.PackagedAgentInstall

class ManagedRuntimeInstallerTest {
    @Test
    fun `two supplied native releases install side by side and speak ACP without a source checkout`() {
        val directories = System.getenv("CODE4ME_NATIVE_RUNTIME_BUNDLES")?.split(java.io.File.pathSeparator).orEmpty()
        Assumptions.assumeTrue(directories.size == 2, "supply two producer bundles")
        val artifacts = directories.map { directory ->
            val manifest = Json.parseToJsonElement(Files.readString(Path.of(directory, "code4me-managed-runtime-release.json"))).jsonObject
            val entry = manifest.getValue("artifacts").jsonArray.map { it.jsonObject }.single {
                it.getValue("platform").jsonPrimitive.content == ManagedRuntimeInstaller.platformId() &&
                    it.getValue("architecture").jsonPrimitive.content == ManagedRuntimeInstaller.architectureId()
            }
            val version = entry.getValue("version").jsonPrimitive.content
            val archive = entry.getValue("archive").jsonPrimitive.content
            RuntimeArtifact(
                "code4me-agent", version,
                ManagedRuntimeInstaller.platformId(), ManagedRuntimeInstaller.architectureId(),
                archive, entry.getValue("sha256").jsonPrimitive.content,
                entry.getValue("executable").jsonPrimitive.content, manifest.getValue("managed_protocol_version").jsonPrimitive.content,
                downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/$version/$archive",
                size = entry.getValue("size").jsonPrimitive.content.toLong(),
            )
        }
        assertTrue(artifacts[0].sha256 != artifacts[1].sha256 && artifacts[0].version != artifacts[1].version)
        var downloads = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads++
            // Every release names its asset for a platform the same, so the version must be part of the match.
            val selected = artifacts.single { chain.request().url.encodedPath.endsWith("/${it.version}/${it.archive}") }
            val bytes = Files.readAllBytes(Path.of(directories[artifacts.indexOf(selected)], selected.archive))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(bytes.toResponseBody()).build()
        }.build()
        val installer = ManagedRuntimeInstaller(Files.createTempDirectory("native-study-runtimes"), client)
        val packaged = ProductionPackagedAgentInstaller { installer }
        val installed = artifacts.map { artifact ->
            val release = AgentReleaseRef("native-agent", artifact.sha256, artifact.version, artifact.sha256, artifact = artifact)
            val ready = packaged.prepare(release, { _, _ -> }, { true }) as PackagedAgentInstall.Ready
            assertNull(packaged.validate(ready), "native self-check for ${artifact.version}")
            val process = ProcessBuilder(ready.argv).directory(Path.of(ready.argv.first()).parent.toFile()).start()
            process.outputStream.bufferedWriter().use {
                it.write(
                    Json.parseToJsonElement(
                        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{
                            "protocolVersion":1,"clientCapabilities":{},"clientInfo":{"name":"study-test","version":"1"}}}
                        """,
                    ).toString(),
                )
                it.newLine()
            }
            val exited = process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)
            if (!exited) process.destroyForcibly()
            assertTrue(exited, "native ACP initialize timed out")
            assertEquals(0, process.exitValue(), process.errorStream.readAllBytes().decodeToString())
            val response = process.inputStream.bufferedReader().readLines().map { Json.parseToJsonElement(it).jsonObject }
                .single { it["id"]?.jsonPrimitive?.content == "1" }
            assertEquals("1", response.getValue("result").jsonObject.getValue("protocolVersion").jsonPrimitive.content)
            val cached = packaged.prepare(release, { _, _ -> }, { true }) as PackagedAgentInstall.Ready
            assertEquals(ready.argv, cached.argv)
            ready.argv.first()
        }
        assertTrue(installed[0] != installed[1])
        assertEquals(2, downloads, "each study release must come from its public URL")
    }

    @Test
    fun `cancelled download removes partial bytes and never publishes an installation`() {
        val zip = archive("agent", "cancelled")
        val root = Files.createTempDirectory("cancelled-study-download")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()
        val artifact = RuntimeArtifact("code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "agent.zip", sha256(zip), "agent", "1",
            downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/v1/agent.zip", size = zip.size.toLong())
        var current = true
        val result = ManagedRuntimeInstaller(root, client) { null }.ensureInstalled(
            artifact, progress = { _, _ -> current = false }, isCurrent = { current },
        )
        assertTrue(result is RuntimeInstallResult.Failed)
        Files.walk(root).use { files -> assertEquals(0, files.filter { Files.isRegularFile(it) }.count()) }
    }

    @Test
    fun `concurrent projects share one download even with differently cased sha pins`() {
        val root = Files.createTempDirectory("shared-study-runtime")
        val zip = archive("agent", "shared")
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val downloads = java.util.concurrent.atomic.AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads.incrementAndGet()
            entered.countDown()
            assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()
        val artifact = RuntimeArtifact("code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "agent.zip", sha256(zip), "agent", "1",
            downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/v1/agent.zip", size = zip.size.toLong())
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val first = workers.submit<RuntimeInstallResult> { ManagedRuntimeInstaller(root, client) { null }.ensureInstalled(artifact) }
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val second = workers.submit<RuntimeInstallResult> { ManagedRuntimeInstaller(root, client) { null }.ensureInstalled(artifact.copy(sha256 = artifact.sha256.uppercase())) }
            release.countDown()
            assertTrue(first.get(5, java.util.concurrent.TimeUnit.SECONDS) is RuntimeInstallResult.Ready)
            assertTrue(second.get(5, java.util.concurrent.TimeUnit.SECONDS) is RuntimeInstallResult.Ready)
            assertEquals(1, downloads.get())
        } finally { workers.shutdownNow() }
    }

    @Test
    fun `an archive cannot overwrite a previously extracted file through another entry name`() {
        val zip = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { stream ->
                for (entry in listOf("agent", "./agent")) {
                    stream.putNextEntry(ZipEntry(entry))
                    stream.write(entry.toByteArray())
                    stream.closeEntry()
                }
            }
        }.toByteArray()
        val recipe = manifest("agent", sha256(zip))
        val installer = ManagedRuntimeInstaller(Files.createTempDirectory("ambiguous-study-archive")) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }
        assertTrue(installer.ensureInstalled() is RuntimeInstallResult.Failed)
    }

    @Test
    fun `a damaged installation is repaired once and reused on the next preparation`() {
        val root = Files.createTempDirectory("damaged-study-runtime")
        val zip = archive("agent", "original")
        val recipe = manifest("agent", sha256(zip))
        val installer = ManagedRuntimeInstaller(root) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }
        val original = installer.ensureInstalled() as RuntimeInstallResult.Ready
        Files.writeString(original.executable, "corrupted")
        val repaired = installer.ensureInstalled() as RuntimeInstallResult.Ready
        val reused = installer.ensureInstalled() as RuntimeInstallResult.Ready
        assertEquals("original", Files.readString(repaired.executable))
        assertTrue(original.executable != repaired.executable)
        assertEquals(repaired.executable, reused.executable)
    }

    @Test
    fun `a study downloads its pinned agent and reuses it when the plugin bundle differs`() {
        val root = Files.createTempDirectory("study-runtime-download")
        val zip = archive("agent", "study-v1")
        var downloads = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()
        val requested = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "agent.zip", sha256(zip), "agent", "1",
            downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/runtime-v1.0.0/agent.zip",
            size = zip.size.toLong(),
        )
        val bundled = archive("agent", "plugin-v2")
        val recipe = manifest("agent", sha256(bundled))
        val installer = ManagedRuntimeInstaller(root, downloadClient = client) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else bundled.inputStream()
        }

        val first = installer.ensureInstalled(requested) as RuntimeInstallResult.Ready
        val second = installer.ensureInstalled(requested) as RuntimeInstallResult.Ready

        assertEquals("study-v1", Files.readString(first.executable))
        assertEquals(first.executable, second.executable)
        assertEquals(1, downloads)
    }

    @Test
    fun `study downloads matching bundled bytes from release while ordinary setup can use bundle`() {
        val zip = archive("agent", "same-agent")
        val recipe = manifest("agent", sha256(zip))
        val artifact = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "runtime.zip", sha256(zip), "agent", "1",
            downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/runtime-v1.0.0/runtime.zip",
            size = zip.size.toLong(),
        )
        var downloads = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()
        fun installer(root: Path) = ManagedRuntimeInstaller(root, client) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }

        val study = installer(Files.createTempDirectory("study-matching-bundle"))
        assertTrue(study.ensureInstalled(artifact, requirePublicRelease = true) is RuntimeInstallResult.Ready)
        assertEquals(1, downloads, "study cache miss must download even when identical bytes are bundled")
        assertTrue(study.ensureInstalled(artifact, requirePublicRelease = true) is RuntimeInstallResult.Ready)
        assertEquals(1, downloads, "verified cache should work without another download")

        val ordinary = installer(Files.createTempDirectory("ordinary-matching-bundle"))
        assertTrue(ordinary.ensureInstalled() is RuntimeInstallResult.Ready)
        assertEquals(1, downloads, "ordinary setup may still use its bundled runtime")
    }

    @Test
    fun `study without a public URL never uses the bundle and runs only from a verified cache`() {
        val zip = archive("agent", "same-agent")
        val recipe = manifest("agent", sha256(zip))
        val root = Files.createTempDirectory("study-no-public-url")
        val artifact = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "runtime.zip", sha256(zip), "agent", "1",
            size = zip.size.toLong(),
        )
        var downloads = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()
        val installer = ManagedRuntimeInstaller(root, client) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }
        assertTrue(installer.ensureInstalled(artifact, requirePublicRelease = true) is RuntimeInstallResult.Unavailable,
            "a cache miss without a public URL must not fall back to the matching bundle")

        // A seeded cache entry (as the e2e harness does) is verified by its digest alone.
        Files.write(Files.createDirectories(root.resolve("code4me-agent/archives")).resolve("${sha256(zip)}.zip"), zip)
        val cached = installer.ensureInstalled(artifact, requirePublicRelease = true)
        assertTrue(cached is RuntimeInstallResult.Ready, "a verified cache entry needs no download URL")
        assertEquals("same-agent", Files.readString((cached as RuntimeInstallResult.Ready).executable))

        val fresh = ManagedRuntimeInstaller(Files.createTempDirectory("study-latest-url"), client) { null }
        assertTrue(fresh.ensureInstalled(
            artifact.copy(downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/latest/runtime.zip"),
            requirePublicRelease = true,
        ) is RuntimeInstallResult.Failed)
        assertEquals(0, downloads)
    }

    @Test
    fun `a corrupted cache entry is not trusted when the study has no public URL`() {
        val zip = archive("agent", "assigned")
        val root = Files.createTempDirectory("study-corrupted-cache")
        val artifact = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "runtime.zip", sha256(zip), "agent", "1",
            size = zip.size.toLong(),
        )
        Files.write(Files.createDirectories(root.resolve("code4me-agent/archives")).resolve("${sha256(zip)}.zip"),
            archive("agent", "tampered"))
        var downloads = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()

        val result = ManagedRuntimeInstaller(root, client) { null }.ensureInstalled(artifact, requirePublicRelease = true)

        assertTrue(result is RuntimeInstallResult.Unavailable)
        assertEquals(0, downloads)
        assertTrue(Files.notExists(root.resolve("code4me-agent/1.0.0-${sha256(zip).take(12)}")), "nothing may be installed")
    }

    @Test
    fun `only release assets of the canonical repository are downloaded`() {
        val zip = archive("agent", "canonical")
        var downloads = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            downloads++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(zip.toResponseBody()).build()
        }.build()
        val artifact = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "runtime.zip", sha256(zip), "agent", "1",
            size = zip.size.toLong(),
        )
        fun install(url: String) = ManagedRuntimeInstaller(Files.createTempDirectory("study-repository"), client) { null }
            .ensureInstalled(artifact.copy(downloadUrl = url), requirePublicRelease = true)

        assertTrue(install("https://github.com/someone/code4me2-server/releases/download/runtime-v1.0.0/runtime.zip")
            is RuntimeInstallResult.Failed)
        assertEquals(0, downloads, "another repository's asset must be refused before any request")
        // GitHub treats owner and repository names case-insensitively.
        assertTrue(install("https://github.com/aise-tudelft/Code4Me2-Server/releases/download/runtime-v1.0.0/runtime.zip")
            is RuntimeInstallResult.Ready)
        assertEquals(1, downloads)
    }

    @Test
    fun `study rejects tampered release archive before installation`() {
        val expected = archive("agent", "assigned")
        val tampered = archive("agent", "different")
        val root = Files.createTempDirectory("study-tampered-release")
        val artifact = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "runtime.zip", sha256(expected), "agent", "1",
            downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/runtime-v1.0.0/runtime.zip",
            size = expected.size.toLong(),
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(tampered.toResponseBody()).build()
        }.build()
        val result = ManagedRuntimeInstaller(root, client) { null }.ensureInstalled(
            artifact, requirePublicRelease = true,
        )

        assertTrue(result is RuntimeInstallResult.Failed)
        assertTrue((result as RuntimeInstallResult.Failed).message.contains("checksum") || result.message.contains("size"))
        Files.walk(root).use { paths ->
            assertEquals(0, paths.filter { Files.isRegularFile(it) }.count(), "no tampered archive or executable may remain")
        }
    }

    @Test
    fun `installs matching verified archive atomically`() {
        val root = Files.createTempDirectory("managed-runtime")
        val executable = if (ManagedRuntimeInstaller.platformId() == "windows") "agent.exe" else "agent"
        val zip = archive(executable, "runtime")
        val manifest = manifest(executable, sha256(zip))
        val installer = ManagedRuntimeInstaller(root) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> manifest.byteInputStream()
                "/runtime.zip" -> zip.inputStream()
                else -> null
            }
        }

        val result = installer.ensureInstalled()

        assertTrue(result is RuntimeInstallResult.Ready)
        assertEquals("runtime", Files.readString((result as RuntimeInstallResult.Ready).executable))
    }

    @Test
    fun `repair installs beside a potentially running runtime`() {
        val root = Files.createTempDirectory("managed-runtime-repair")
        val executable = if (ManagedRuntimeInstaller.platformId() == "windows") "agent.exe" else "agent"
        val zip = archive(executable, "runtime")
        val manifest = manifest(executable, sha256(zip))
        val installer = ManagedRuntimeInstaller(root) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> manifest.byteInputStream()
                "/runtime.zip" -> zip.inputStream()
                else -> null
            }
        }

        val first = installer.ensureInstalled() as RuntimeInstallResult.Ready
        val repaired = installer.ensureInstalled(repair = true) as RuntimeInstallResult.Ready

        assertTrue(Files.isRegularFile(first.executable))
        assertTrue(Files.isRegularFile(repaired.executable))
        assertTrue(first.executable != repaired.executable)
    }

    @Test
    fun `rejects checksum mismatch before extraction`() {
        val installer = ManagedRuntimeInstaller(Files.createTempDirectory("managed-runtime-bad")) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> manifest("agent", "0".repeat(64)).byteInputStream()
                "/runtime.zip" -> archive("agent", "runtime").inputStream()
                else -> null
            }
        }
        assertTrue(installer.ensureInstalled() is RuntimeInstallResult.Failed)
    }

    @Test
    fun `accepts parent-folder archive by flattening single root`() {
        val root = Files.createTempDirectory("managed-runtime-nested")
        val executable = if (ManagedRuntimeInstaller.platformId() == "windows") "agent.exe" else "agent"
        val zip = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zipStream ->
                zipStream.putNextEntry(ZipEntry("bundle/")); zipStream.closeEntry()
                zipStream.putNextEntry(ZipEntry("bundle/$executable"))
                zipStream.write("runtime".toByteArray()); zipStream.closeEntry()
            }
        }.toByteArray()
        val manifest = manifest(executable, sha256(zip))
        val installer = ManagedRuntimeInstaller(root) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> manifest.byteInputStream()
                "/runtime.zip" -> zip.inputStream()
                else -> null
            }
        }

        val result = installer.ensureInstalled()

        assertTrue(result is RuntimeInstallResult.Ready)
        assertEquals("runtime", Files.readString((result as RuntimeInstallResult.Ready).executable))
    }

    @Test
    fun `accepts mixed archive with executable nested beside flat entries`() {
        val root = Files.createTempDirectory("managed-runtime-mixed")
        val executable = if (ManagedRuntimeInstaller.platformId() == "windows") "agent.exe" else "agent"
        val zip = ByteArrayOutputStream().also { output ->
            ZipOutputStream(output).use { zipStream ->
                zipStream.putNextEntry(ZipEntry("_internal/")); zipStream.closeEntry()
                zipStream.putNextEntry(ZipEntry("_internal/lib.txt"))
                zipStream.write("lib".toByteArray()); zipStream.closeEntry()
                zipStream.putNextEntry(ZipEntry("bundle/")); zipStream.closeEntry()
                zipStream.putNextEntry(ZipEntry("bundle/$executable"))
                zipStream.write("runtime".toByteArray()); zipStream.closeEntry()
            }
        }.toByteArray()
        val manifest = manifest(executable, sha256(zip))
        val installer = ManagedRuntimeInstaller(root) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> manifest.byteInputStream()
                "/runtime.zip" -> zip.inputStream()
                else -> null
            }
        }

        val result = installer.ensureInstalled()

        assertTrue(result is RuntimeInstallResult.Ready)
        val ready = result as RuntimeInstallResult.Ready
        assertEquals("runtime", Files.readString(ready.executable))
        assertTrue(Files.isRegularFile(ready.executable.parent.resolve("_internal/lib.txt")))
    }

    @Test
    fun `missing executable reports archive contents`() {
        val zip = archive("other", "runtime")
        val manifest = manifest("agent", sha256(zip))
        val installer = ManagedRuntimeInstaller(Files.createTempDirectory("managed-runtime-empty")) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> manifest.byteInputStream()
                "/runtime.zip" -> zip.inputStream()
                else -> null
            }
        }

        val result = installer.ensureInstalled()

        assertTrue(result is RuntimeInstallResult.Failed)
        assertTrue((result as RuntimeInstallResult.Failed).message.contains("other"))
    }

    @Test
    fun `development manifest reports missing archive clearly`() {
        val installer = ManagedRuntimeInstaller(Files.createTempDirectory("managed-runtime-missing")) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) manifest("agent", "0".repeat(64)).byteInputStream() else null
        }
        assertTrue(installer.ensureInstalled() is RuntimeInstallResult.Unavailable)
    }

    @Test
    fun `rejects artifact for another managed protocol`() {
        val executable = if (ManagedRuntimeInstaller.platformId() == "windows") "agent.exe" else "agent"
        val zip = archive(executable, "runtime")
        val incompatible = manifest(executable, sha256(zip)).replace(
            "\"managed_protocol\":\"1\"",
            "\"managed_protocol\":\"2\"",
        )
        val installer = ManagedRuntimeInstaller(Files.createTempDirectory("managed-runtime-protocol")) { path ->
            when (path) {
                ManagedRuntimeInstaller.MANIFEST_RESOURCE -> incompatible.byteInputStream()
                "/runtime.zip" -> zip.inputStream()
                else -> null
            }
        }

        assertTrue(installer.ensureInstalled() is RuntimeInstallResult.Failed)
    }

    /**
     * The bundled manifest and archive must agree, or `ensureInstalled` fails
     * checksum verification in the IDE. A clean checkout has no staged archive,
     * so the check is skipped there; a build that stages one must keep them in
     * sync.
     */
    @Test
    fun `the bundled manifest matches the bundled archive when a runtime is staged`() {
        val installerClass = ManagedRuntimeInstaller::class.java
        val manifestStream = installerClass.getResourceAsStream(ManagedRuntimeInstaller.MANIFEST_RESOURCE)
        Assumptions.assumeTrue(manifestStream != null, "no bundled runtime manifest in this build")
        val manifest = Json { ignoreUnknownKeys = true }
            .parseToJsonElement(manifestStream!!.use { it.readBytes().decodeToString() })
            .jsonObject
        val artifact = manifest.getValue("artifacts").jsonArray
            .map { it.jsonObject }
            .firstOrNull {
                it["platform"]?.jsonPrimitive?.content == ManagedRuntimeInstaller.platformId() &&
                    it["architecture"]?.jsonPrimitive?.content == ManagedRuntimeInstaller.architectureId()
            }
        Assumptions.assumeTrue(artifact != null, "no artifact for this host platform")
        val archivePath = "/${artifact!!.getValue("archive").jsonPrimitive.content}"
        val archive = installerClass.getResourceAsStream(archivePath)
        Assumptions.assumeTrue(archive != null, "runtime archive not staged in this build")

        val actual = sha256(archive!!.use { it.readBytes() })

        assertEquals(
            artifact.getValue("sha256").jsonPrimitive.content,
            actual,
            "the bundled runtime archive does not match the bundled manifest ($archivePath)",
        )
    }

    @Test
    fun `a Windows application control refusal is recognised however ProcessBuilder wraps it`() {
        val native = java.io.IOException("CreateProcess error=4551, An Application Control policy has blocked this file")
        val wrapped = java.io.IOException("Cannot run program \"C:\\code4me2-agent.exe\": ${native.message}", native)

        assertTrue(ManagedRuntimeInstaller.isApplicationControlBlock(wrapped))
        assertTrue(ManagedRuntimeInstaller.isApplicationControlBlock(RuntimeException("start failed", wrapped)))
        assertTrue(ManagedRuntimeInstaller.isApplicationControlBlock(java.io.IOException("CreateProcess error=4556, reputation")))
        assertFalse(ManagedRuntimeInstaller.isApplicationControlBlock(java.io.IOException("CreateProcess error=2, The system cannot find the file specified")))
        assertFalse(ManagedRuntimeInstaller.isApplicationControlBlock(java.io.IOException("error=4551 without the CreateProcess prefix")))
    }

    @Test
    fun `a runtime without a launch descriptor starts with the executable alone`() {
        val executable = Files.createTempDirectory("runtime-plain").resolve("code4me2-agent")
        Files.writeString(executable, "")

        assertEquals(emptyList<String>(), ManagedRuntimeInstaller.launchArgs(executable))
    }

    @Test
    fun `the self-check passes the launch descriptor arguments before its own flag`() {
        // A POSIX shell script, or a .cmd stand-in on Windows: the same check runs on both.
        val root = Files.createTempDirectory("runtime-embedded")
        val executable = StandInExecutable.expectingArgs(
            root, "code4me2-agent", listOf("-I", "-B", "-m", "code4me2_agent", "--self-check"), """{"runtime_version":"9.9.9"}""",
        )
        Files.writeString(root.resolve(ManagedRuntimeInstaller.LAUNCH_DESCRIPTOR), """{"schema_version":1,"args":["-I","-B","-m","code4me2_agent"]}""")

        assertEquals(listOf("-I", "-B", "-m", "code4me2_agent"), ManagedRuntimeInstaller.launchArgs(executable))
        assertNull(ManagedRuntimeInstaller.selfCheck(executable, "9.9.9"))
    }

    @Test
    fun `the self-check parses stdout only and tolerates warning lines around its JSON`() {
        val root = Files.createTempDirectory("runtime-self-check-noise")
        val executable = StandInExecutable.write(
            root, "code4me2-agent",
            posix = """
                echo 'DeprecationWarning: something is deprecated' >&2
                echo '{"runtime_version":"0.0.0-stderr"}' >&2
                echo 'note: warming caches'
                echo '{"runtime_version":"9.9.9","status":"ok"}'
                echo 'bye'
            """,
            windows = """
                echo DeprecationWarning: something is deprecated 1>&2
                echo {"runtime_version":"0.0.0-stderr"} 1>&2
                echo note: warming caches
                echo {"runtime_version":"9.9.9","status":"ok"}
                echo bye
            """,
        )

        assertNull(ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9"))
        assertEquals(
            "The installed agent version does not match the study release.",
            ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "1.0.0"),
        )
    }

    @Test
    fun `a self-check that writes far more than a pipe buffer to stderr still finishes`() {
        val root = Files.createTempDirectory("runtime-self-check-chatty")
        val executable = StandInExecutable.write(
            root, "code4me2-agent",
            posix = """
                i=0
                while [ ${'$'}i -lt 2000 ]; do echo "warning line ${'$'}i padding padding padding padding" >&2; i=${'$'}((i+1)); done
                echo '{"runtime_version":"9.9.9"}'
            """,
            windows = """
                for /L %%i in (1,1,2000) do echo warning line %%i padding padding padding padding 1>&2
                echo {"runtime_version":"9.9.9"}
            """,
        )

        assertNull(ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9", timeoutMs = 60_000))
    }

    @Test
    fun `the self-check's application control code maps to the clear message without repair advice`() {
        val root = Files.createTempDirectory("runtime-self-check-blocked")
        val executable = StandInExecutable.write(
            root, "code4me2-agent",
            posix = """
                echo 'warning: loading native modules'
                echo '{"code":"application_control_blocked","dependencies":"blocked: cryptography.hazmat.bindings._rust","status":"failed"}'
                exit 1
            """,
            windows = """
                echo warning: loading native modules
                echo {"code":"application_control_blocked","dependencies":"blocked: cryptography.hazmat.bindings._rust","status":"failed"}
                exit /b 1
            """,
        )

        val failure = ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9")

        assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, failure)
        assertFalse(failure!!.contains("Repair agent") || failure.contains("Sign in again"), failure)
    }

    @Test
    fun `an application control block reported by Python on stderr maps to the clear message`() {
        val root = Files.createTempDirectory("runtime-self-check-dll-blocked")
        val executable = StandInExecutable.write(
            root, "code4me2-agent",
            posix = """
                echo 'Traceback (most recent call last):' >&2
                echo 'ImportError: DLL load failed while importing _rust: An Application Control policy has blocked this file.' >&2
                exit 1
            """,
            windows = """
                echo Traceback (most recent call last): 1>&2
                echo ImportError: DLL load failed while importing _rust: An Application Control policy has blocked this file. 1>&2
                exit /b 1
            """,
        )

        assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, ManagedRuntimeInstaller.selfCheck(listOf(executable.toString())))
    }

    @Test
    fun `an ordinary self-check failure keeps its detail and is not an application control block`() {
        val root = Files.createTempDirectory("runtime-self-check-failed")
        val executable = StandInExecutable.write(
            root, "code4me2-agent",
            posix = """
                echo '{"dependencies":"missing: openai","status":"failed"}'
                exit 1
            """,
            windows = """
                echo {"dependencies":"missing: openai","status":"failed"}
                exit /b 1
            """,
        )

        val failure = ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9")!!

        assertTrue(failure.startsWith("The bundled Code4Me runtime self-check failed"), failure)
        assertTrue(failure.contains("missing: openai"), failure)
        assertFalse(failure == ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED)
    }

    @Test
    fun `self-check verdicts map application control codes and texts and nothing else`() {
        val blocked = ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED
        assertEquals(blocked, ManagedRuntimeInstaller.selfCheckVerdict(1, """{"code":"application_control_blocked"}""", "", null))
        assertEquals(blocked, ManagedRuntimeInstaller.selfCheckVerdict(1, """{"dependencies":"failed: [WinError 4551] blocked","status":"failed"}""", "", null))
        assertEquals(blocked, ManagedRuntimeInstaller.selfCheckVerdict(1, "", "OSError: [WinError 4556] reputation", null))
        assertEquals(blocked, ManagedRuntimeInstaller.selfCheckVerdict(1, "", "An Application Control policy has blocked this file.", null))
        assertTrue(ManagedRuntimeInstaller.selfCheckVerdict(1, "", "[WinError 2] The system cannot find the file specified", null)!!
            .startsWith("The bundled Code4Me runtime self-check failed"))
        assertTrue(ManagedRuntimeInstaller.selfCheckVerdict(1, "", "error 4551 without the Windows prefix", null) != blocked)
        assertNull(ManagedRuntimeInstaller.selfCheckVerdict(0, "noise\n{\"runtime_version\":\"1.2.3\"}\nmore noise", "", "1.2.3"))
        assertEquals(
            "The bundled Code4Me runtime self-check returned no result.",
            ManagedRuntimeInstaller.selfCheckVerdict(0, "not json at all", "", "1.2.3"),
        )
        assertNull(ManagedRuntimeInstaller.selfCheckVerdict(0, "not json at all", "", null))
    }

    /**
     * Runtime 0.0.8 retries a module Smart App Control refused on first sight (code4me2-server
     * 53f6486). One that then loads is listed under `retried`, with its first refusal's code and
     * text, while the check itself passes: exit 0, `"code":"ok"`. That is a pass, and the
     * module names go to idea.log.
     */
    @Test
    fun `a self-check that loaded a refused module on retry passes and names it for the log`() {
        // As runtime 0.0.8 prints it (json.dumps(checks, sort_keys=True)).
        val retried =
            """{"architecture":"AMD64","code":"ok","dependencies":"ok","frozen":false,"modules_checked":31,""" +
                """"os":"Windows","platform":"win32","platform_supported":true,"python":"3.13.5","retried":[""" +
                """{"code":"application_control_blocked","error":"ImportError: DLL load failed while importing win32job: """ +
                """An Application Control policy has blocked this file.","file":"C:\\rt\\lib\\win32\\win32job.pyd",""" +
                """"loaded_on_retry":true,"module":"win32job","waited_seconds":2.0,"winerror":4551},""" +
                """{"code":"application_control_blocked","module":"pydantic_core._pydantic_core","waited_seconds":6.0}],""" +
                """"runtime_version":"0.0.8","status":"ok"}"""

        assertNull(ManagedRuntimeInstaller.selfCheckVerdict(0, retried, "", "0.0.8"))
        assertNull(ManagedRuntimeInstaller.selfCheckVerdict(0, "warning: slow start\n$retried", "", null))
        assertEquals(
            listOf("win32job (after 2.0 s)", "pydantic_core._pydantic_core (after 6.0 s)"),
            ManagedRuntimeInstaller.selfCheckRetried(retried),
        )
        assertEquals(
            "The installed agent version does not match the study release.",
            ManagedRuntimeInstaller.selfCheckVerdict(0, retried, "", "0.0.7"),
        )
        // A refusal that did not lift still fails, whatever else was retried.
        val lasting = retried.replace(""""code":"ok","dependencies":"ok"""", """"code":"application_control_blocked","dependencies":"blocked: win32api"""")
        assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, ManagedRuntimeInstaller.selfCheckVerdict(1, lasting, "", "0.0.8"))

        assertEquals(emptyList<String>(), ManagedRuntimeInstaller.selfCheckRetried("""{"code":"ok","runtime_version":"0.0.7"}"""))
        assertEquals(emptyList<String>(), ManagedRuntimeInstaller.selfCheckRetried("not json"))
        assertEquals(listOf("win32job"), ManagedRuntimeInstaller.selfCheckRetried("""{"retried":[{"module":"win32job"},{"waited_seconds":2},"x"]}"""))

        val root = Files.createTempDirectory("runtime-self-check-retried")
        val compact =
            """{"code":"ok","dependencies":"ok","retried":[{"code":"application_control_blocked","module":"win32job",""" +
                """"waited_seconds":2.0,"winerror":4551}],"runtime_version":"9.9.9","status":"ok"}"""
        val executable = StandInExecutable.write(
            root, "code4me2-agent",
            posix = "echo '$compact'",
            windows = "echo $compact",
        )
        assertNull(ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9"))

        // The Windows bound holds the slowest first self-check seen under a cloud-reputation
        // policy (14.3 s, Windows chain run 48439323661) plus the runtime's whole 14 s of retry pauses.
        assertTrue(ManagedRuntimeInstaller.selfCheckTimeoutMs(windows = true) >= 14_300L + 14_000L)
    }

    @Test
    fun `the self-check waits longer for a cold Windows start than elsewhere`() {
        assertEquals(60_000L, ManagedRuntimeInstaller.selfCheckTimeoutMs(windows = true))
        assertEquals(20_000L, ManagedRuntimeInstaller.selfCheckTimeoutMs(windows = false))
    }

    /**
     * Smart App Control's first cloud lookup of a native file it has not seen can take about
     * 10 s, so a release's first self-check on Windows may outlast its bound while the next one,
     * with the verdicts cached, is fast. The stand-in hangs on its first start only.
     */
    @Test
    fun `on Windows a self-check that timed out runs once more in a new process and can pass`() {
        val root = Files.createTempDirectory("runtime-self-check-slow-first")
        val executable = slowFirstStart(root, """{"runtime_version":"9.9.9"}""")
        val started = System.nanoTime()

        val failure = ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9", timeoutMs = 3_000, windows = true)

        assertNull(failure)
        assertEquals(2, starts(root))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 20_000, "the hung first check was stopped at its bound (took $elapsedMs ms)")
    }

    @Test
    fun `on Windows a self-check that times out twice says to wait and prepare again, without repair advice`() {
        val root = Files.createTempDirectory("runtime-self-check-slow-always")
        val executable = hangingSelfCheck(root)

        val failure = ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9", timeoutMs = 1_000, windows = true)!!

        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_SLOW_START, failure)
        assertEquals(2, starts(root), "one more check, not a loop")
        assertTrue(failure.contains("wait a minute, then choose Prepare agent again"), failure)
        assertFalse(failure.contains("Repair") || failure.contains("reinstall"), failure)
    }

    @Test
    fun `off Windows a self-check timeout is reported at once, as before`() {
        val root = Files.createTempDirectory("runtime-self-check-slow-posix")
        val executable = hangingSelfCheck(root)

        val failure = ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9", timeoutMs = 1_000, windows = false)

        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_TIMED_OUT, failure)
        assertEquals(1, starts(root))
    }

    @Test
    fun `on Windows an application control block or a failure is not run again in a new process`() {
        val blockedRoot = Files.createTempDirectory("runtime-self-check-blocked-once")
        val blocked = countingSelfCheck(
            blockedRoot,
            posix = """
                echo '{"code":"application_control_blocked","status":"failed"}'
                exit 1
            """,
            windows = """
                echo {"code":"application_control_blocked","status":"failed"}
                exit /b 1
            """,
        )
        assertEquals(
            ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED,
            ManagedRuntimeInstaller.selfCheck(listOf(blocked.toString()), "9.9.9", timeoutMs = 10_000, windows = true),
        )
        assertEquals(1, starts(blockedRoot))

        val failedRoot = Files.createTempDirectory("runtime-self-check-failed-once")
        val failed = countingSelfCheck(
            failedRoot,
            posix = """
                echo '{"dependencies":"missing: openai","status":"failed"}'
                exit 1
            """,
            windows = """
                echo {"dependencies":"missing: openai","status":"failed"}
                exit /b 1
            """,
        )
        val failure = ManagedRuntimeInstaller.selfCheck(listOf(failed.toString()), "9.9.9", timeoutMs = 10_000, windows = true)!!
        assertTrue(failure.startsWith("The bundled Code4Me runtime self-check failed"), failure)
        assertEquals(1, starts(failedRoot))
    }

    @Test
    fun `a cancelled preparation stops a running self-check promptly and runs no second attempt`() {
        val root = Files.createTempDirectory("runtime-self-check-cancelled")
        val executable = hangingSelfCheck(root)
        val cancelAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
        val started = System.nanoTime()

        val result =
            ManagedRuntimeInstaller.selfCheck(
                listOf(executable.toString()), "9.9.9", timeoutMs = 30_000, windows = true,
                isCurrent = { System.nanoTime() < cancelAt },
            )

        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_CANCELLED, result)
        assertEquals(1, starts(root))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 10_000, "a cancel is seen within a poll, not after the 30 s bound (took $elapsedMs ms)")
    }

    @Test
    fun `a self-check cancelled after its first timeout is reported as cancelled, not as slow`() {
        val root = Files.createTempDirectory("runtime-self-check-cancelled-late")
        val executable = hangingSelfCheck(root)
        // After the first attempt's 1 s bound: between the attempts or during the second one.
        val cancelAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_300)

        val result =
            ManagedRuntimeInstaller.selfCheck(
                listOf(executable.toString()), "9.9.9", timeoutMs = 1_000, windows = true,
                isCurrent = { System.nanoTime() < cancelAt },
            )

        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_CANCELLED, result)
        assertTrue(starts(root) in 1..2, "starts: ${starts(root)}")
    }

    @Test
    fun `a self-check not current any more starts nothing`() {
        val root = Files.createTempDirectory("runtime-self-check-not-current")
        val executable = hangingSelfCheck(root)

        val result = ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9", windows = true, isCurrent = { false })

        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_CANCELLED, result)
        assertFalse(Files.exists(root.resolve("starts")))
    }

    @Test
    fun `an interrupted self-check stops its process, keeps the interrupt and runs no second attempt`() {
        val root = Files.createTempDirectory("runtime-self-check-interrupted")
        val executable = hangingSelfCheck(root)
        val result = java.util.concurrent.atomic.AtomicReference<String?>()
        val stillInterrupted = java.util.concurrent.atomic.AtomicBoolean(false)
        val check =
            Thread {
                result.set(ManagedRuntimeInstaller.selfCheck(listOf(executable.toString()), "9.9.9", timeoutMs = 30_000, windows = true))
                stillInterrupted.set(Thread.currentThread().isInterrupted)
            }
        val started = System.nanoTime()
        check.start()
        while (!Files.exists(root.resolve("starts")) && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10)) Thread.sleep(20)
        check.interrupt()
        check.join(15_000)

        assertFalse(check.isAlive, "the interrupted check returned")
        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_CANCELLED, result.get(), "not reported as a start failure")
        assertTrue(stillInterrupted.get(), "the interrupt status is kept")
        assertEquals(1, starts(root), "no second attempt after an interrupt")
    }

    /** A self-check stand-in that records each start in `<root>/starts`, then runs [posix] or [windows]. */
    private fun countingSelfCheck(root: Path, posix: String, windows: String): Path =
        StandInExecutable.write(
            root, "code4me2-agent",
            posix = "echo start >> \"${'$'}(dirname \"${'$'}0\")/starts\"\n" + posix.trimIndent(),
            windows = "echo start>> \"%~dp0starts\"\n" + windows.trimIndent(),
        )

    /** Hangs on every start (until it is stopped). */
    private fun hangingSelfCheck(root: Path): Path =
        countingSelfCheck(root, posix = "sleep 30", windows = "ping -n 30 127.0.0.1 >nul")

    /** Hangs on its first start only; later starts print [result] and pass. */
    private fun slowFirstStart(root: Path, result: String): Path =
        countingSelfCheck(
            root,
            posix = """
                if [ -f "${'$'}(dirname "${'$'}0")/started" ]; then
                  echo '$result'
                  exit 0
                fi
                touch "${'$'}(dirname "${'$'}0")/started"
                sleep 30
            """,
            windows = """
                if exist "%~dp0started" (
                  echo $result
                  exit /b 0
                )
                type nul > "%~dp0started"
                ping -n 30 127.0.0.1 >nul
            """,
        )

    private fun starts(root: Path): Int = Files.readAllLines(root.resolve("starts")).count { it.isNotBlank() }

    @Test
    fun `a launch descriptor must declare schema version 1 as a JSON number`() {
        val root = Files.createTempDirectory("runtime-descriptor-schema")
        val executable = root.resolve("code4me2-agent.exe")
        Files.writeString(executable, "")
        for (document in listOf(
            """{"schema_version":"1","args":["-I"]}""", """{"schema_version":1.5,"args":["-I"]}""",
            """{"schema_version":null,"args":["-I"]}""", """{"schema_version":true,"args":["-I"]}""",
        )) {
            Files.writeString(root.resolve(ManagedRuntimeInstaller.LAUNCH_DESCRIPTOR), document)
            assertThrows(IllegalArgumentException::class.java, { ManagedRuntimeInstaller.launchArgs(executable) }, document)
        }
        Files.writeString(root.resolve(ManagedRuntimeInstaller.LAUNCH_DESCRIPTOR), """{"schema_version":1,"args":["-I"]}""")
        assertEquals(listOf("-I"), ManagedRuntimeInstaller.launchArgs(executable))
    }

    @Test
    fun `a Windows on Arm host requests the x64 runtime while other hosts keep their own`() {
        assertEquals("x64", ManagedRuntimeInstaller.architectureId("Windows 11", "aarch64"))
        assertEquals("x64", ManagedRuntimeInstaller.architectureId("Windows 11", "ARM64"))
        assertEquals("x64", ManagedRuntimeInstaller.architectureId("Windows 11", "amd64"))
        assertEquals("arm64", ManagedRuntimeInstaller.architectureId("Mac OS X", "aarch64"))
        assertEquals("arm64", ManagedRuntimeInstaller.architectureId("Linux", "aarch64"))
        assertEquals("x64", ManagedRuntimeInstaller.architectureId("Linux", "amd64"))
        assertEquals("unsupported", ManagedRuntimeInstaller.architectureId("Windows 11", "x86"))
        assertEquals("windows", ManagedRuntimeInstaller.platformId("Windows 11"))
    }

    @Test
    fun `a Windows install whose longest path reaches the limit fails clearly and installs nothing`() {
        val zip = archive("agent", "deep")
        val recipe = manifest("agent", sha256(zip))
        val shallow = Files.createTempDirectory("deep-runtime")
        // Pad the install root so the installed executable lands just past the limit.
        val padding = WindowsPathLimit.MAX_PATH_LENGTH - shallow.toAbsolutePath().toString().length
        val root = shallow.resolve("p".repeat(maxOf(1, minOf(200, padding))))
        Files.createDirectories(root)
        fun installer(windows: Boolean) = ManagedRuntimeInstaller(root, windows = windows) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }

        val result = installer(windows = true).ensureInstalled()

        assertTrue(result is RuntimeInstallResult.Failed, result.toString())
        val failure = result as RuntimeInstallResult.Failed
        assertFalse(failure.repairable, "Repair cannot shorten the install path")
        assertFalse(failure.retryable)
        assertTrue(failure.message.contains("IDE system directory is too deep"), failure.message)
        // A short folder inside the profile, never one at the root of a drive (other users can write there).
        assertTrue(failure.message.contains("idea.system.path=\${user.home}/.jb/"), failure.message)
        assertFalse(Regex("""[A-Za-z]:[/\\]JetBrains""").containsMatchIn(failure.message), failure.message)
        assertTrue(failure.message.contains(root.resolve("code4me-agent").toAbsolutePath().toString()), failure.message)
        assertTrue(Regex("""path of \d{3,} characters""").containsMatchIn(failure.message), failure.message)
        assertFalse(Files.exists(root.resolve("code4me-agent/test-${sha256(zip).take(12)}")), "nothing may be installed")

        // macOS and Linux have no such limit: the same layout installs there.
        assertTrue(installer(windows = false).ensureInstalled() is RuntimeInstallResult.Ready)
        // A cached install that is too deep for Windows is refused the same way.
        assertTrue(installer(windows = true).ensureInstalled() is RuntimeInstallResult.Failed)
    }

    @Test
    fun `a staging cleanup Windows refuses never replaces the path-too-long failure`() {
        val zip = archive("agent", "deep")
        val recipe = manifest("agent", sha256(zip))
        val shallow = Files.createTempDirectory("deep-runtime-locked")
        val padding = WindowsPathLimit.MAX_PATH_LENGTH - shallow.toAbsolutePath().toString().length
        val root = shallow.resolve("p".repeat(maxOf(1, minOf(200, padding))))
        Files.createDirectories(root)
        val refused = mutableListOf<Path>()
        val installer = ManagedRuntimeInstaller(root, windows = true, removeTemporary = lockedWhilePresent(refused)) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }

        val result = installer.ensureInstalled()

        assertTrue(result is RuntimeInstallResult.Failed, result.toString())
        val failure = result as RuntimeInstallResult.Failed
        assertTrue(failure.message.contains("IDE system directory is too deep"), failure.message)
        assertFalse(failure.repairable, "Repair cannot shorten the install path")
        assertFalse(failure.retryable)
        // The staging tree was the one cleanup refused, retried as a locked file.
        assertTrue(refused.isNotEmpty() && refused.all { it.fileName.toString().startsWith(".test-install-") }, refused.toString())
        assertEquals(LockedFileRetry.defaultDelays().size + 1, refused.size)
    }

    @Test
    fun `a download cleanup Windows refuses never replaces the checksum failure`() {
        val expected = archive("agent", "assigned")
        val tampered = archive("agent", "tampered")
        val artifact = RuntimeArtifact(
            "code4me-agent", "1.0.0", ManagedRuntimeInstaller.platformId(),
            ManagedRuntimeInstaller.architectureId(), "runtime.zip", sha256(expected), "agent", "1",
            downloadUrl = "https://github.com/AISE-TUDelft/code4me2-server/releases/download/runtime-v1.0.0/runtime.zip",
        )
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(tampered.toResponseBody()).build()
        }.build()
        val refused = mutableListOf<Path>()
        val installer = ManagedRuntimeInstaller(
            Files.createTempDirectory("study-tampered-locked"), client, removeTemporary = lockedWhilePresent(refused),
        ) { null }

        val result = installer.ensureInstalled(artifact, requirePublicRelease = true)

        assertTrue(result is RuntimeInstallResult.Failed, result.toString())
        val failure = result as RuntimeInstallResult.Failed
        assertEquals("The agent archive failed checksum verification.", failure.message)
        assertFalse(failure.retryable, "a tampered release is not retried")
        assertTrue(refused.isNotEmpty() && refused.all { it.fileName.toString().endsWith(".part") }, refused.toString())
    }

    /** A cleanup Windows keeps refusing (a scanner holds the file); records every attempt. */
    private fun lockedWhilePresent(attempts: MutableList<Path>): (Path) -> Unit = { path ->
        if (Files.exists(path)) {
            attempts.add(path)
            throw java.nio.file.FileSystemException(path.toString(), null, "The process cannot access the file because it is being used by another process")
        }
    }

    @Test
    fun `the Windows path guard measures the installed location of a staged tree`() {
        val staged = Files.createTempDirectory("staged-tree")
        Files.createDirectories(staged.resolve("lib/pkg"))
        Files.writeString(staged.resolve("lib/pkg/module.pyd"), "x")
        Files.writeString(staged.resolve("short"), "x")
        val installed = Path.of(staged.toAbsolutePath().toString() + "-installed")

        val longest = WindowsPathLimit.longest(staged, installed)!!

        assertEquals(installed.resolve("lib/pkg/module.pyd").toString(), longest.path)
        assertEquals(longest.path.length, longest.length)
        assertNull(WindowsPathLimit.problem(staged, "test", installedAt = installed, limit = longest.length + 1))
        val message = WindowsPathLimit.problem(staged, "test", installedAt = installed, limit = longest.length)!!
        assertTrue(message.contains(longest.path) && message.contains("${longest.length} characters"), message)
    }

    @Test
    fun `the Windows path advice names a short folder in the profile, or says the profile folder itself is too long`() {
        val staged = Files.createTempDirectory("staged-agent")
        Files.createDirectories(staged.resolve("lib/pydantic_core"))
        Files.writeString(staged.resolve("lib/pydantic_core/_pydantic_core.cp313-win_amd64.pyd"), "x")
        val home = Files.createTempDirectory("profiles").resolve("a.very.long.participant.name.DOMAIN")
        val system = home.resolve("AppData").resolve("Local").resolve("JetBrains").resolve("IntelliJIdea2026.2")
        val installed = system.resolve("code4me").resolve("runtimes").resolve("code4me-agent").resolve("0.0.8-0123456789ab")
        val longest = WindowsPathLimit.longest(staged, installed)!!
        // `<home>/.jb/IntelliJIdea2026.2` instead of `<home>/AppData/Local/JetBrains/IntelliJIdea2026.2`.
        val projected = longest.length - "AppData/Local/JetBrains".length + ".jb".length
        fun advice(limit: Int) =
            WindowsPathLimit.problem(
                staged, "Code4Me agent", installedAt = installed, limit = limit,
                systemDirectory = { system }, userHome = home.toString(),
            )!!

        val movable = advice(limit = projected + 1)
        assertTrue(movable.contains("IDE system directory is too deep"), movable)
        assertTrue(movable.contains("idea.system.path=\${user.home}/.jb/IntelliJIdea2026.2"), movable)
        assertTrue(movable.contains("inside your user folder"), movable)

        val profileTooLong = advice(limit = projected)
        assertTrue(profileTooLong.contains("Your Windows user folder ($home) is itself too long"), profileTooLong)
        assertTrue(profileTooLong.contains("would leave a path of $projected characters"), profileTooLong)
        assertFalse(profileTooLong.contains("idea.system.path="), "no folder to move to: $profileTooLong")
        assertTrue(profileTooLong.contains("Contact the research team"), profileTooLong)
        for (message in listOf(movable, profileTooLong)) {
            assertTrue(message.contains(longest.path) && message.contains("${longest.length} characters"), message)
            assertFalse(Regex("""[A-Za-z]:[/\\]JetBrains""").containsMatchIn(message), message)
        }

        // Without a known system directory the advice is the profile folder, not a projection.
        val unknown = WindowsPathLimit.problem(staged, "test", installedAt = installed, limit = 1, systemDirectory = { null })!!
        assertTrue(unknown.contains("idea.system.path=\${user.home}/.jb/system"), unknown)
    }

    /**
     * The study's telemetry spool, its session store and the runtime caches live in the IDE
     * system directory, and the IDE starts from an empty one at a new path: a participant who
     * moved it mid-study would leave unsent records behind. The advice says so before it says how.
     */
    @Test
    fun `the advice to move the IDE system directory first tells a study participant to contact the research team`() {
        val staged = Files.createTempDirectory("staged-agent-study")
        Files.createDirectories(staged.resolve("lib"))
        Files.writeString(staged.resolve("lib/module.pyd"), "x")
        val home = Files.createTempDirectory("profiles-study").resolve("participant")
        val system = home.resolve("AppData").resolve("Local").resolve("JetBrains").resolve("IntelliJIdea2026.2")
        val installed = system.resolve("code4me").resolve("runtimes").resolve("code4me-agent").resolve("0.0.8")

        for (systemDirectory in listOf<() -> Path?>({ system }, { null })) {
            val advice =
                WindowsPathLimit.problem(
                    staged, "Code4Me agent", installedAt = installed, limit = 1,
                    systemDirectory = systemDirectory, userHome = null,
                )!!

            assertTrue(advice.contains(WindowsPathLimit.STUDY_DATA_CAUTION), advice)
            assertTrue(advice.contains("contact the research team before you change it"), advice)
            assertTrue(advice.contains("unsent records"), advice)
            assertTrue(
                advice.indexOf(WindowsPathLimit.STUDY_DATA_CAUTION) < advice.indexOf("idea.system.path="),
                "the caution comes before the instruction: $advice",
            )
        }
    }

    @Test
    fun `a Windows repair installs into a short directory and is reused`() {
        val root = Files.createTempDirectory("windows-repair-name")
        val zip = archive("agent", "original")
        val recipe = manifest("agent", sha256(zip))
        val installer = ManagedRuntimeInstaller(root, windows = true) { path ->
            if (path == ManagedRuntimeInstaller.MANIFEST_RESOURCE) recipe.byteInputStream() else zip.inputStream()
        }
        val original = installer.ensureInstalled() as RuntimeInstallResult.Ready
        Files.writeString(original.executable, "corrupted")

        val repaired = installer.ensureInstalled() as RuntimeInstallResult.Ready
        val reused = installer.ensureInstalled() as RuntimeInstallResult.Ready

        val base = original.executable.parent.fileName.toString()
        assertTrue(Regex("""${Regex.escape(base)}-r-[0-9a-f]{8}""").matches(repaired.executable.parent.fileName.toString()),
            repaired.executable.parent.fileName.toString())
        assertEquals("original", Files.readString(repaired.executable))
        assertEquals(repaired.executable, reused.executable)
    }

    @Test
    fun `a malformed launch descriptor is refused rather than ignored`() {
        val root = Files.createTempDirectory("runtime-bad-descriptor")
        val executable = root.resolve("code4me2-agent.exe")
        Files.writeString(executable, "")
        for (document in listOf("[]", """{"schema_version":2,"args":["-I"]}""", """{"schema_version":1,"args":[]}""",
            """{"schema_version":1,"args":[""]}""", """{"schema_version":1,"args":[1]}""", "not json")) {
            Files.writeString(root.resolve(ManagedRuntimeInstaller.LAUNCH_DESCRIPTOR), document)
            assertThrows(IllegalArgumentException::class.java) { ManagedRuntimeInstaller.launchArgs(executable) }
        }
    }

    private fun manifest(executable: String, checksum: String): String = """
        {"manifest_version":1,"managed_protocol_version":"1",
        "artifacts":[{"runtime_id":"code4me-agent","version":"test","platform":"${ManagedRuntimeInstaller.platformId()}",
        "architecture":"${ManagedRuntimeInstaller.architectureId()}","archive":"runtime.zip","sha256":"$checksum",
        "executable":"$executable","managed_protocol":"1"}]}
    """.trimIndent()

    private fun archive(name: String, content: String): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry(name)); zip.write(content.toByteArray()); zip.closeEntry()
        }
    }.toByteArray()

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
}
