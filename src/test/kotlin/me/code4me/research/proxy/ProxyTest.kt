package me.code4me.research.proxy

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.code4me.research.runtime.ContentHasher
import me.code4me.research.runtime.ProcessOutcome
import me.code4me.research.telemetry.PrivacyPolicy
import me.code4me.research.telemetry.parseCanonicalJsonObject
import me.code4me.research.telemetry.sha256Hex
import me.code4me.services.agent.AcpRegistryWriter
import me.code4me.services.agent.LockedFileRetry
import me.code4me.services.agent.WindowsPathLimit
import me.code4me.services.agent.isWindowsHost
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

// --------------------------------------------------------------------------
// AcpHostRegistrationTest.kt
// --------------------------------------------------------------------------

class AcpHostRegistrationTest {
    private lateinit var directory: Path
    private lateinit var registry: Path

    @BeforeEach
    fun setUp() {
        directory = Files.createTempDirectory("acp-host-registration")
        registry = directory.resolve("acp.json")
    }

    @Test
    fun `register preserves unrelated goose and codex entries and includes the pinned agent`() {
        writeExistingRegistry()
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")
        val capabilityFile = directory.resolve("capability.txt")
        val agentDigest = ContentHasher.STREAMING.sha256(agentExecutable)
        val spoolEndpoint = "file:///var/run/code4me/spool.jsonl"

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = spoolEndpoint,
                capabilityFile = capabilityFile,
                env = mapOf("CODE4ME_RESEARCH_PROXY" to "digest"),
            )

        assertTrue(result.isSuccess)
        val servers = servers()
        assertEquals("\"kept\"", rootValue("custom"))
        assertTrue(servers.getValue("Goose (Code4Me)").toString().contains("goose"))
        assertTrue(servers.getValue("Codex (Code4Me)").toString().contains("npx"))
        assertTrue(servers.containsKey("Other"))

        val entry = servers.getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        assertEquals(proxyExecutable.toString(), entry.getValue("command").jsonPrimitive.content)
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        assertEquals("--stdio", args.first())
        assertTrue(args.containsAll(listOf("--agent-cmd", agentExecutable.toString())))
        assertTrue(args.containsAll(listOf("--agent-digest", agentDigest)))
        assertTrue(args.containsAll(listOf("--spool-endpoint", spoolEndpoint)))
        val expectedCapabilityPath = capabilityFile.toAbsolutePath().normalize().toString()
        assertTrue(args.containsAll(listOf("--capability-file", expectedCapabilityPath)))
        // `--agent-cmd` is an argparse REMAINDER: it must be the LAST option so
        // every following token is the agent argv.
        val agentCmdIndex = args.indexOf("--agent-cmd")
        assertEquals(args.size - 2, agentCmdIndex, "the agent argv must contain exactly one token here")
        assertEquals(agentExecutable.toString(), args.last(), "the agent executable must be the final argument")
        assertTrue(args.indexOf("--agent-digest") in 0 until agentCmdIndex)
        assertTrue(args.indexOf("--spool-endpoint") in 0 until agentCmdIndex)
        assertTrue(args.indexOf("--capability-file") in 0 until agentCmdIndex)
        assertTrue(
            AcpHostRegistration.COMPAT_IDEMPOTENT_INITIALIZE_FLAG in args,
            "the bundled proxy compatibility mode must be enabled in the entry",
        )
        assertTrue(
            args.indexOf(AcpHostRegistration.COMPAT_IDEMPOTENT_INITIALIZE_FLAG) in 0 until agentCmdIndex,
            "the compatibility flag must precede the --agent-cmd REMAINDER",
        )

        assertTrue(Files.exists(capabilityFile))
        assertTrue(Files.readString(capabilityFile).isNotBlank())
        assertOwnerOnly(capabilityFile)
        assertNoTempFiles()
    }

    @Test
    fun `register carries the one-time capability in the entry env`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")
        val capabilityFile = directory.resolve("capability.txt")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = "file:///spool",
                capabilityFile = capabilityFile,
            )

        assertTrue(result.isSuccess)
        val env =
            servers()
                .getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME)
                .jsonObject
                .getValue("env")
                .jsonObject
        val capability = env.getValue(AcpHostRegistration.CAPABILITY_ENV_VAR).jsonPrimitive.content
        assertTrue(capability.isNotBlank(), "the entry env must carry the capability")
        // The env token is authoritative; the fallback file holds the same value.
        assertEquals(capability, Files.readString(capabilityFile).trim())
    }

    @Test
    fun `re-register with the same capability is idempotent and leaves no temp file`() {
        writeExistingRegistry()
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")
        val capabilityFile = directory.resolve("capability.txt")

        // The entry now carries the capability in its env, so idempotency
        // requires the same capability the live IPC server authenticates with
        // (production always supplies it). A freshly minted token is genuinely a
        // different entry.
        val first =
            registration().register(
                runtime(proxyExecutable),
                listOf(agentExecutable.toString()),
                "file:///spool",
                capabilityFile,
                emptyMap(),
                capabilityValue = "stable-capability",
            )
        assertTrue(first.isSuccess)
        val firstContent = Files.readString(registry)

        val second =
            registration().register(
                runtime(proxyExecutable),
                listOf(agentExecutable.toString()),
                "file:///spool",
                capabilityFile,
                emptyMap(),
                capabilityValue = "stable-capability",
            )
        assertTrue(second.isSuccess)
        assertEquals(firstContent, Files.readString(registry))
        assertNoTempFiles()
    }

    @Test
    fun `unregister removes only our entry and keeps unrelated entries`() {
        writeExistingRegistry()
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")
        val registration = registration()
        val registered =
            registration.register(
                runtime(proxyExecutable),
                listOf(agentExecutable.toString()),
                "file:///spool",
                directory.resolve("cap.txt"),
                emptyMap(),
            )
        assertTrue(registered.isSuccess)
        assertTrue(registration.hasEntry())

        assertTrue(registration.unregister().isSuccess)

        assertFalse(registration.hasEntry())
        val servers = servers()
        assertFalse(servers.containsKey(AcpHostRegistration.DEFAULT_ENTRY_NAME))
        assertTrue(servers.containsKey("Goose (Code4Me)"))
        assertTrue(servers.containsKey("Codex (Code4Me)"))
        assertTrue(servers.containsKey("Other"))
    }

    @Test
    fun `closing one context removes only its own entry, not another window's`() {
        writeExistingRegistry()
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")

        val contextA = AcpHostRegistration.contextEntryName("ctx-aaaaaaaaaaaaaaaa")
        val contextB = AcpHostRegistration.contextEntryName("ctx-bbbbbbbbbbbbbbbb")
        assertTrue(contextA != contextB)

        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")
        val windowA = registration(contextA)
        val windowB = registration(contextB)
        assertTrue(
            windowA.register(
                runtime(proxyExecutable), listOf(agentExecutable.toString()), "file:///spool", directory.resolve("a.txt"),
            ).isSuccess,
        )
        assertTrue(
            windowB.register(
                runtime(proxyExecutable), listOf(agentExecutable.toString()), "file:///spool", directory.resolve("b.txt"),
            ).isSuccess,
        )
        assertTrue(servers().containsKey(contextA))
        assertTrue(servers().containsKey(contextB))

        // Closing window A removes A's entry and leaves B's intact.
        assertTrue(windowA.unregister().isSuccess)
        val servers = servers()
        assertFalse(servers.containsKey(contextA))
        assertTrue(servers.containsKey(contextB))
        assertTrue(servers.containsKey("Goose (Code4Me)"))
    }

    @Test
    fun `the ACP entry carries the resolved agent argv and digest with --agent-cmd last`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("runtime/agents/macos-aarch64/code4me-agent")
        Files.createDirectories(agentExecutable.parent)
        Files.writeString(agentExecutable, "agent-binary")
        val agentDigest = "ef".repeat(32)
        val resolved =
            ResolvedProxyRuntime(
                runtimeRoot = directory.resolve("runtime"),
                proxyArgv = listOf(proxyExecutable.toString(), "--stdio"),
                proxyDigest = "ab".repeat(32),
            )
        val capabilityFile = directory.resolve("capability-argv.txt")

        val result =
            registration().register(
                resolved = resolved,
                agentArgv = listOf(agentExecutable.toString(), "acp"),
                spoolEndpoint = "file:///spool",
                capabilityFile = capabilityFile,
                agentDigest = agentDigest,
            )

        assertTrue(result.isSuccess)
        val args =
            servers()
                .getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME)
                .jsonObject
                .getValue("args")
                .jsonArray
                .map { it.jsonPrimitive.content }
        val agentCmdIndex = args.indexOf("--agent-cmd")
        assertEquals(AcpHostRegistration.AGENT_CMD_FLAG, args[args.size - 3], "--agent-cmd is a REMAINDER and must be last")
        assertEquals(agentExecutable.toString(), args[args.size - 2])
        assertEquals("acp", args.last())
        assertTrue(args.containsAll(listOf(AcpHostRegistration.AGENT_DIGEST_FLAG, agentDigest)))
        assertTrue(args.indexOf(AcpHostRegistration.AGENT_DIGEST_FLAG) in 0 until agentCmdIndex)
        assertTrue(args.indexOf(AcpHostRegistration.SPOOL_ENDPOINT_FLAG) in 0 until agentCmdIndex)
        assertTrue(args.indexOf(AcpHostRegistration.CAPABILITY_FILE_FLAG) in 0 until agentCmdIndex)
        assertTrue(
            args.indexOf(AcpHostRegistration.COMPAT_IDEMPOTENT_INITIALIZE_FLAG) in 0 until agentCmdIndex,
            "the compatibility flag must precede the --agent-cmd REMAINDER",
        )
    }

    @Test
    fun `a spool endpoint without a capability file fails and writes nothing`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")

        val result =
            registration().register(
                runtime(proxyExecutable),
                listOf(proxyExecutable.toString()),
                "file:///spool",
                null,
                emptyMap(),
            )

        assertTrue(result.isFailure)
        assertFalse(Files.exists(registry))
    }

    @Test
    fun `hasEntry is false for a missing registry`() {
        assertFalse(registration().hasEntry())
    }

    @Test
    fun `register emits the adapter and frozen policy contract before the agent command`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")
        val capabilityFile = directory.resolve("capability.txt")
        val policyFile = directory.resolve("telemetry-policy.json")
        Files.writeString(policyFile, "{\"policy_digest\":\"abc\"}")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = "file:///spool",
                capabilityFile = capabilityFile,
                adapterId = "codex-v1",
                adapterVersion = "0.4.0",
                policyFile = policyFile,
                policyDigest = "abc",
            )

        assertTrue(result.isSuccess)
        val entry = servers().getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        val agentCmdIndex = args.indexOf("--agent-cmd")
        assertEquals(args.size - 2, agentCmdIndex)
        assertTrue(
            args.containsAll(
                listOf(
                    "--adapter",
                    "codex-v1",
                    "--telemetry-policy",
                    policyFile.toAbsolutePath().normalize().toString(),
                    "--telemetry-policy-digest",
                    "abc",
                )
            )
        )
        assertTrue(args.indexOf("--adapter") in 0 until agentCmdIndex)
        assertTrue(args.indexOf("--telemetry-policy") in 0 until agentCmdIndex)
        assertTrue(args.indexOf("--telemetry-policy-digest") in 0 until agentCmdIndex)
        assertTrue(args.indexOf(AcpHostRegistration.COMPAT_IDEMPOTENT_INITIALIZE_FLAG) in 0 until agentCmdIndex)
    }

    @Test
    fun `register omits the adapter flag when the manifest declares none`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = null,
                capabilityFile = null,
                adapterId = "   ",
            )

        assertTrue(result.isSuccess)
        val entry = servers().getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        assertFalse(args.contains("--adapter"))
    }

    @Test
    fun `register emits sorted agent env overrides before the agent command`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = null,
                capabilityFile = null,
                agentEnv = mapOf("GOOSE_MODEL" to "gpt-5", "GOOSE_MODE" to "auto"),
            )

        assertTrue(result.isSuccess)
        val entry = servers().getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        val agentCmdIndex = args.indexOf("--agent-cmd")
        assertTrue(agentCmdIndex > 0)
        assertEquals(
            listOf(
                AcpHostRegistration.AGENT_ENV_FLAG,
                "GOOSE_MODE=auto",
                AcpHostRegistration.AGENT_ENV_FLAG,
                "GOOSE_MODEL=gpt-5",
            ),
            args.subList(
                args.indexOf(AcpHostRegistration.AGENT_ENV_FLAG),
                agentCmdIndex,
            ),
        )
    }

    @Test
    fun `register emits the agent run id as a flag and an env marker before the agent command`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = null,
                capabilityFile = null,
                agentRunId = "run-123",
            )

        assertTrue(result.isSuccess)
        val entry = servers().getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        val env = entry.getValue("env").jsonObject
        assertEquals("run-123", env.getValue(AcpHostRegistration.RUN_ID_ENV_VAR).jsonPrimitive.content)
        val runIndex = args.indexOf(AcpHostRegistration.AGENT_RUN_ID_FLAG)
        assertTrue(runIndex >= 0, "the run id flag must be present")
        assertEquals("run-123", args[runIndex + 1])
        assertTrue(
            runIndex < args.indexOf(AcpHostRegistration.AGENT_CMD_FLAG),
            "--agent-run-id must precede the --agent-cmd REMAINDER",
        )
    }

    @Test
    fun `register omits the agent contract when the development runtime carries no packaged agent`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = emptyList(),
                spoolEndpoint = null,
                capabilityFile = null,
                digestFallbackToAgentArgv = false,
            )

        assertTrue(result.isSuccess)
        val args =
            servers()
                .getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME)
                .jsonObject
                .getValue("args")
                .jsonArray
                .map { it.jsonPrimitive.content }
        assertFalse(args.contains(AcpHostRegistration.AGENT_CMD_FLAG))
        assertFalse(args.contains(AcpHostRegistration.AGENT_DIGEST_FLAG))
        assertTrue(
            AcpHostRegistration.COMPAT_IDEMPOTENT_INITIALIZE_FLAG in args,
            "the compatibility flag is always emitted, even without a packaged agent",
        )
    }

    @Test
    fun `register omits the run id flag and env when no run id is supplied`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("agent")
        Files.writeString(agentExecutable, "agent-binary")

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString()),
                spoolEndpoint = null,
                capabilityFile = null,
                agentRunId = "   ",
            )

        assertTrue(result.isSuccess)
        val entry = servers().getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        val env = entry.getValue("env").jsonObject
        assertFalse(args.contains(AcpHostRegistration.AGENT_RUN_ID_FLAG))
        assertFalse(env.containsKey(AcpHostRegistration.RUN_ID_ENV_VAR))
    }

    @Test
    fun `register emits the inference credential file path before the agent command and never the credential`() {
        val proxyExecutable = directory.resolve("runtime/bin/telemetry-acp-proxy")
        Files.createDirectories(proxyExecutable.parent)
        Files.writeString(proxyExecutable, "proxy-binary")
        val agentExecutable = directory.resolve("goose")
        Files.writeString(agentExecutable, "agent-binary")
        val credentialFile = directory.resolve("research/inference-credential-1.json")
        val canary = "CANARY-BEARER-" + "x".repeat(24)
        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", canary).isSuccess)

        val result =
            registration().register(
                resolved = runtime(proxyExecutable),
                agentArgv = listOf(agentExecutable.toString(), "acp"),
                spoolEndpoint = null,
                capabilityFile = null,
                agentEnv = mapOf("OPENAI_HOST" to "https://research.example.org", "GOOSE_PROVIDER" to "openai"),
                inferenceCredentialFile = credentialFile,
            )

        assertTrue(result.isSuccess)
        val entry = servers().getValue(AcpHostRegistration.DEFAULT_ENTRY_NAME).jsonObject
        val args = entry.getValue("args").jsonArray.map { it.jsonPrimitive.content }
        val env = entry.getValue("env").jsonObject.mapValues { (_, value) -> value.jsonPrimitive.content }
        val expectedPath = credentialFile.toAbsolutePath().normalize().toString()
        val flagIndex = args.indexOf(AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_FLAG)
        val agentCmdIndex = args.indexOf(AcpHostRegistration.AGENT_CMD_FLAG)
        assertTrue(flagIndex >= 0, "the credential file flag must be present")
        assertEquals(expectedPath, args[flagIndex + 1])
        assertTrue(flagIndex < agentCmdIndex, "--inference-credential-file must precede the --agent-cmd REMAINDER")
        assertEquals(expectedPath, env[AcpHostRegistration.INFERENCE_CREDENTIAL_FILE_ENV_VAR])
        // Only the path travels: the credential never enters argv or the entry env.
        assertFalse(Files.readString(registry).contains(canary), "the credential must never enter the ACP registry")
        assertFalse(args.any { it.startsWith("OPENAI_API_KEY=") })
        assertFalse(env.containsKey("OPENAI_API_KEY"))
        assertTrue(Files.readString(credentialFile).contains(canary))
    }

    @Test
    fun `the inference credential file is owner-only, atomically replaced, and shaped for the proxy`() {
        val credentialFile = directory.resolve("research/inference-credential-2.json")

        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", "first-" + "a".repeat(20)).isSuccess)
        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", "second-" + "b".repeat(20)).isSuccess)

        assertOwnerOnly(credentialFile)
        Files.newDirectoryStream(credentialFile.parent).use { stream ->
            assertTrue(stream.none { it.fileName.toString().endsWith(".tmp") }, "no staging file may remain")
        }
        val document = parseCanonicalJsonObject(Files.readString(credentialFile))
        assertEquals(setOf("schema_version", "credential_env_key", "credential"), document.keys)
        assertEquals("1", document["schema_version"])
        assertEquals("OPENAI_API_KEY", document["credential_env_key"])
        assertEquals("second-" + "b".repeat(20), document["credential"])
    }

    @Test
    fun `the frozen telemetry policy is owner-only, replaced atomically, and pinned by its digest`() {
        val policyFile = directory.resolve("research/telemetry-policy-atomic.json")
        val first = frozen(PrivacyPolicy(consentActive = false))
        val second = frozen(PrivacyPolicy(consentActive = true))

        assertTrue(writeFrozenTelemetryPolicy(policyFile, first).isSuccess)
        assertTrue(writeFrozenTelemetryPolicy(policyFile, second).isSuccess)

        assertOwnerOnly(policyFile)
        Files.newDirectoryStream(policyFile.parent).use { stream ->
            assertTrue(stream.none { it.fileName.toString().endsWith(".tmp") }, "no staging file may remain")
        }
        assertEquals(telemetryPolicyJson(second), Files.readString(policyFile))
        assertEquals(second.policyDigest, parseCanonicalJsonObject(Files.readString(policyFile))["policy_digest"])
    }

    /**
     * Every activation of the enrollment rewrites the policy file (each open project of the study,
     * a repeated Prepare agent) while the ACP entry may be starting a proxy that reads it. Replaced
     * rather than truncated in place, a reader that opened the file first still reads the whole
     * previous document. POSIX only: Windows refuses the replace while a reader holds the file, and
     * the writer and the proxy both retry that.
     */
    @Test
    fun `a proxy that opened the frozen policy before a rewrite still reads a whole document`() {
        Assumptions.assumeFalse(isWindowsHost(), "on Windows the replace waits for the reader instead")
        val policyFile = directory.resolve("research/telemetry-policy-reader.json")
        val first = frozen(PrivacyPolicy(consentActive = false))
        val second = frozen(PrivacyPolicy(consentActive = true, contentAllowed = true))
        assertTrue(writeFrozenTelemetryPolicy(policyFile, first).isSuccess)

        val readByEarlyReader =
            Files.newInputStream(policyFile).use { reader ->
                assertTrue(writeFrozenTelemetryPolicy(policyFile, second).isSuccess)
                String(reader.readAllBytes(), Charsets.UTF_8)
            }

        assertEquals(telemetryPolicyJson(first), readByEarlyReader)
        assertEquals(telemetryPolicyJson(second), Files.readString(policyFile))
    }

    private fun frozen(policy: PrivacyPolicy): PrivacyPolicy = policy.copy(policyDigest = policy.computedDigest())

    @Test
    fun `the inference credential writer refuses documents the proxy would reject`() {
        val credentialFile = directory.resolve("research/inference-credential-3.json")

        assertTrue(writeInferenceCredentialFile(credentialFile, "not a var", "value").isFailure)
        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", "  ").isFailure)
        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", "bad\nvalue").isFailure)
        assertFalse(Files.exists(credentialFile), "a refused document must not be written")
        val failure = writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", "secret\u0000value").exceptionOrNull()
        assertTrue(failure != null)
        assertFalse(failure?.message?.contains("secret") == true, "failure messages never carry the credential")
    }

    @Test
    fun `teardown deletes the capability and inference credential files and tolerates missing ones`() {
        val capabilityFile = directory.resolve("research/capability-teardown.txt")
        val credentialFile = directory.resolve("research/inference-credential-teardown.json")
        writeOwnerOnlyFileAtomically(capabilityFile, "live-capability")
        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", "c4m-" + "k".repeat(24)).isSuccess)

        AcpHostRegistration.cleanupCapabilityFile(capabilityFile)
        AcpHostRegistration.cleanupInferenceCredentialFile(credentialFile)

        assertFalse(Files.exists(capabilityFile))
        assertFalse(Files.exists(credentialFile))
        assertDoesNotThrow {
            AcpHostRegistration.cleanupCapabilityFile(capabilityFile)
            AcpHostRegistration.cleanupInferenceCredentialFile(null)
        }
    }

    @Test
    fun `a teardown delete refused for a moment is retried`() {
        val capabilityFile = directory.resolve("capability-locked-briefly.txt")
        Files.writeString(capabilityFile, "live-capability")
        var attempts = 0
        val warnings = mutableListOf<String>()

        val outcome =
            removeSecretFile(
                capabilityFile,
                "one-time capability",
                delaysMs = listOf(1L, 1L),
                delete = {
                    if (++attempts == 1) throw sharingViolation(it)
                    Files.deleteIfExists(it)
                },
                warn = { message, _ -> warnings += message },
            )

        assertEquals(SecretFileRemoval.REMOVED, outcome)
        assertEquals(2, attempts)
        assertFalse(Files.exists(capabilityFile))
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `a teardown delete Windows keeps refusing empties the file so no token or credential remains`() {
        val canary = "c4m-" + "s".repeat(24)
        val capabilityFile = directory.resolve("capability-locked.txt")
        val credentialFile = directory.resolve("inference-credential-locked.json")
        writeOwnerOnlyFileAtomically(capabilityFile, canary)
        assertTrue(writeInferenceCredentialFile(credentialFile, "OPENAI_API_KEY", canary).isSuccess)

        for ((file, description) in listOf(capabilityFile to "one-time capability", credentialFile to "inference credential")) {
            var attempts = 0
            val warnings = mutableListOf<Pair<String, Throwable>>()

            val outcome =
                removeSecretFile(
                    file,
                    description,
                    delaysMs = listOf(1L, 1L),
                    delete = {
                        attempts++
                        throw sharingViolation(it)
                    },
                    warn = { message, error -> warnings += message to error },
                )

            assertEquals(SecretFileRemoval.EMPTIED, outcome)
            assertEquals(3, attempts, "the delete is retried as a locked file first")
            assertTrue(Files.isRegularFile(file))
            // Empty: the proxy's stale-session guard reads that as the end of the chat, and a
            // launch refuses an empty credential file.
            assertEquals(0L, Files.size(file))
            val (message, error) = warnings.single()
            assertTrue(message.contains(file.toString()) && message.contains(description), message)
            assertFalse(message.contains(canary) || error.message.orEmpty().contains(canary), "the log never carries the value")
        }
    }

    @Test
    fun `a secret file that can neither be deleted nor emptied is reported and never throws`() {
        val capabilityFile = directory.resolve("capability-held.txt")
        Files.writeString(capabilityFile, "live-capability")
        val warnings = mutableListOf<String>()

        val outcome =
            removeSecretFile(
                capabilityFile,
                "one-time capability",
                delaysMs = emptyList(),
                delete = { throw sharingViolation(it) },
                empty = { throw sharingViolation(it) },
                warn = { message, _ -> warnings += message },
            )

        assertEquals(SecretFileRemoval.LEFT, outcome)
        assertTrue(warnings.single().contains("could neither be deleted nor emptied"), warnings.toString())
        // A file that disappeared while the delete was refused counts as removed.
        val gone = directory.resolve("capability-gone.txt")
        Files.writeString(gone, "live-capability")
        assertEquals(
            SecretFileRemoval.REMOVED,
            removeSecretFile(gone, "one-time capability", delaysMs = emptyList(), delete = {
                Files.delete(it)
                throw sharingViolation(it)
            }),
        )
    }

    @Test
    fun `teardown waits at most 350 ms per secret file and empties it once`() {
        assertEquals(if (me.code4me.services.agent.isWindowsHost()) listOf(50L, 100L, 200L) else emptyList<Long>(), secretFileTeardownDelaysMs())
        val capabilityFile = directory.resolve("capability-bounded.txt")
        Files.writeString(capabilityFile, "live-capability")
        val sleeps = mutableListOf<Long>()
        var deletes = 0
        var empties = 0

        val outcome =
            removeSecretFile(
                capabilityFile,
                "one-time capability",
                delaysMs = listOf(50L, 100L, 200L),
                sleep = { sleeps += it },
                delete = {
                    deletes++
                    throw sharingViolation(it)
                },
                empty = {
                    empties++
                    Files.writeString(it, "")
                },
                warn = { _, _ -> },
            )

        assertEquals(SecretFileRemoval.EMPTIED, outcome)
        assertEquals(listOf(50L, 100L, 200L), sleeps)
        assertEquals(4, deletes)
        assertEquals(1, empties, "the emptying is a single attempt")
    }

    @Test
    fun `a teardown retry leaves alone the file a new activation wrote meanwhile`() {
        val capabilityFile = directory.resolve("capability-reactivated.txt")
        Files.writeString(capabilityFile, "old-capability")
        var deletes = 0
        val warnings = mutableListOf<String>()

        val outcome =
            removeSecretFile(
                capabilityFile,
                "one-time capability",
                delaysMs = listOf(1L, 1L, 1L),
                // The new activation of the same enrollment writes the same path.
                sleep = { Files.writeString(capabilityFile, "new-capability") },
                delete = {
                    deletes++
                    throw sharingViolation(it)
                },
                empty = { error("a new activation's file must never be emptied") },
                warn = { message, _ -> warnings += message },
            )

        assertEquals(SecretFileRemoval.REPLACED, outcome)
        assertEquals(1, deletes, "no retry once the file holds another value")
        assertEquals("new-capability", Files.readString(capabilityFile))
        assertEquals(emptyList<String>(), warnings)
    }

    @Test
    fun `the emptying leaves alone a file a new activation wrote after the last refused delete`() {
        val capabilityFile = directory.resolve("capability-reactivated-late.txt")
        Files.writeString(capabilityFile, "old-capability")

        val outcome =
            removeSecretFile(
                capabilityFile,
                "one-time capability",
                delaysMs = emptyList(),
                delete = {
                    Files.writeString(it, "new-capability")
                    throw sharingViolation(it)
                },
                empty = { error("a new activation's file must never be emptied") },
                warn = { _, _ -> },
            )

        assertEquals(SecretFileRemoval.REPLACED, outcome)
        assertEquals("new-capability", Files.readString(capabilityFile))
    }

    @Test
    fun `a secret file that cannot be read is deleted once and never retried or emptied`() {
        val capabilityFile = directory.resolve("capability-unreadable.txt")
        Files.writeString(capabilityFile, "live-capability")
        var deletes = 0
        val warnings = mutableListOf<String>()

        val outcome =
            removeSecretFile(
                capabilityFile,
                "one-time capability",
                delaysMs = listOf(1L, 1L),
                read = { throw sharingViolation(it) },
                delete = {
                    deletes++
                    throw sharingViolation(it)
                },
                empty = { error("an unverified file must never be emptied") },
                warn = { message, _ -> warnings += message },
            )

        assertEquals(SecretFileRemoval.LEFT, outcome)
        assertEquals(1, deletes)
        assertTrue(warnings.single().contains("could not be read or deleted"), warnings.toString())
    }

    @Test
    fun `an interrupted teardown stops retrying, still empties the file and keeps the interrupt`() {
        val capabilityFile = directory.resolve("capability-interrupted.txt")
        Files.writeString(capabilityFile, "live-capability")
        var deletes = 0
        val warnings = mutableListOf<String>()

        val outcome =
            try {
                removeSecretFile(
                    capabilityFile,
                    "one-time capability",
                    delaysMs = listOf(50L, 100L, 200L),
                    sleep = { throw InterruptedException("maintenance stopped") },
                    delete = {
                        deletes++
                        throw sharingViolation(it)
                    },
                    warn = { message, _ -> warnings += message },
                )
            } finally {
                assertTrue(Thread.interrupted(), "the interrupt status is restored (and cleared here)")
            }

        assertEquals(SecretFileRemoval.EMPTIED, outcome)
        assertEquals(1, deletes, "no retry after the interrupt")
        assertEquals(0L, Files.size(capabilityFile))
        assertTrue(warnings.single().contains("before teardown was interrupted; it was emptied instead"), warnings.toString())
    }

    /**
     * A teardown on the maintenance thread runs interrupted: stopping maintenance shuts down its
     * own executor first. The real read and the emptying still work there.
     */
    @Test
    fun `a teardown on an interrupted thread still checks and empties the file`() {
        val capabilityFile = directory.resolve("capability-interrupted-thread.txt")
        Files.writeString(capabilityFile, "live-capability")
        Thread.currentThread().interrupt()

        val outcome =
            try {
                removeSecretFile(
                    capabilityFile,
                    "one-time capability",
                    delaysMs = listOf(50L, 100L, 200L),
                    delete = { throw sharingViolation(it) },
                    warn = { _, _ -> },
                )
            } finally {
                assertTrue(Thread.interrupted(), "the interrupt status is kept (and cleared here)")
            }

        assertEquals(SecretFileRemoval.EMPTIED, outcome)
        assertEquals(0L, Files.size(capabilityFile))
    }

    private fun sharingViolation(path: Path) =
        java.nio.file.FileSystemException(path.toString(), null, "The process cannot access the file because it is being used by another process")

    private fun registration(): AcpHostRegistration = AcpHostRegistration(registry)

    private fun registration(entryName: String): AcpHostRegistration =
        AcpHostRegistration(registry, entryName = entryName)

    /**
     * An [AcpHostRegistration] whose registry writer is [writer]; the other
     * injected collaborators are never exercised by [AcpHostRegistration.unregister].
     */
    private fun registrationWith(writer: AcpRegistryWriter): AcpHostRegistration =
        AcpHostRegistration(
            registryPath = registry,
            entryName = AcpHostRegistration.DEFAULT_ENTRY_NAME,
            registryWriterFactory = { writer },
            capabilityWriter = { _, _ -> },
            capabilityFactory = { "test-capability" },
            digestFactory = { "test-digest" },
        )

    @Test
    fun `unregister retries once when the entry survives the first removal`() {
        val writer = mock<AcpRegistryWriter>()
        whenever(writer.removeEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)).thenReturn(Result.success(Unit))
        // The entry is reported present after the first removal and gone after
        // the retry: the second removal must have been attempted.
        whenever(writer.hasEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)).thenReturn(true, false)

        val result = registrationWith(writer).unregister()

        assertTrue(result.isSuccess)
        verify(writer, times(2)).removeEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)
        verify(writer, times(2)).hasEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)
    }

    @Test
    fun `unregister fails when the entry survives the retry`() {
        val writer = mock<AcpRegistryWriter>()
        whenever(writer.removeEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)).thenReturn(Result.success(Unit))
        whenever(writer.hasEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)).thenReturn(true)

        val result = registrationWith(writer).unregister()

        assertTrue(result.isFailure, "a surviving entry must not be reported as success")
        val failure = result.exceptionOrNull()
        assertTrue(failure is IllegalStateException, "expected an IllegalStateException, got $failure")
        assertTrue(
            failure?.message?.contains(AcpHostRegistration.DEFAULT_ENTRY_NAME) == true,
            "the failure must name the surviving entry: ${failure?.message}",
        )
        verify(writer, times(2)).removeEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)
        verify(writer, times(2)).hasEntry(AcpHostRegistration.DEFAULT_ENTRY_NAME)
    }

    private fun runtime(proxyExecutable: Path): ResolvedProxyRuntime =
        ResolvedProxyRuntime(
            runtimeRoot = proxyExecutable.parent.parent,
            proxyArgv = listOf(proxyExecutable.toString(), "--stdio"),
            proxyDigest = "ab".repeat(32),
        )

    private fun writeExistingRegistry() {
        val registryJson =
            """{"custom":"kept","agent_servers":{""" +
                """"Goose (Code4Me)":{"command":"goose"},""" +
                """"Codex (Code4Me)":{"command":"npx"},""" +
                """"Other":{"command":"other"}}}"""
        Files.writeString(registry, registryJson)
    }

    private fun servers(): Map<String, kotlinx.serialization.json.JsonElement> =
        Json.parseToJsonElement(Files.readString(registry)).jsonObject
            .getValue("agent_servers")
            .jsonObject

    private fun rootValue(key: String): String = Json.parseToJsonElement(Files.readString(registry)).jsonObject.getValue(key).toString()

    private fun assertNoTempFiles() {
        Files.newDirectoryStream(directory).use { stream ->
            assertTrue(stream.none { it.fileName.toString().endsWith(".tmp") })
        }
    }

    private fun assertOwnerOnly(file: Path) {
        try {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(file),
            )
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX filesystem: the user ACL keeps the file scoped.
        }
    }
}

// --------------------------------------------------------------------------
// ByoaAgentResolverTest.kt
// --------------------------------------------------------------------------

/**
 * BYOA agent resolution: a participant-installed agent is located in the
 * documented order (configured command, release command, package discovery via
 * PATH then known locations) and the observed identity records what was used.
 * A missing configured command never falls back silently.
 */
class ByoaAgentResolverTest {
    private fun executable(
        directory: Path,
        name: String,
        content: String = "$name-binary",
    ): Path {
        Files.createDirectories(directory)
        val file = directory.resolve(name)
        Files.writeString(file, content)
        file.toFile().setExecutable(true, false)
        return file
    }

    /**
     * POSIX lookup unless [windows]: the discovery-order tests use bare file names on every OS,
     * the Windows lookup (PATHEXT, programs only) has its own tests below.
     */
    private fun resolver(
        pathEnv: String? = "",
        knownLocations: List<Path> = emptyList(),
        version: String? = null,
        windows: Boolean = false,
    ): DefaultByoaAgentResolver =
        DefaultByoaAgentResolver(
            pathEnv = pathEnv,
            knownLocations = knownLocations,
            isExecutable = { Files.isRegularFile(it) },
            versionProbe = { version },
            windows = windows,
            pathExt = ".COM;.EXE;.BAT;.CMD",
        )

    @Test
    fun `a configured command is authoritative and records the configured source`() {
        val directory = Files.createTempDirectory("byoa-configured")
        val goose = executable(directory, "goose", "goose-binary")

        val result = resolver(version = "goose version 1.2.3").resolve(
            ByoaAgentSpec(configuredCommand = goose.toString(), command = "codex", agentPackage = "codex"),
        ) as ByoaAgentResolution.Resolved

        assertEquals(goose.toAbsolutePath().normalize(), result.identity.executable)
        assertEquals(AgentDiscoverySource.CONFIGURED, result.identity.source)
        assertEquals(sha256Hex("goose-binary"), result.identity.digest)
        assertEquals("goose version 1.2.3", result.identity.version)
        assertEquals(listOf(goose.toAbsolutePath().normalize().toString()), result.argv)
    }

    @Test
    fun `a missing configured command blocks instead of falling back to PATH`() {
        val pathDirectory = Files.createTempDirectory("byoa-path-fallback")
        executable(pathDirectory, "goose")
        val byoa = resolver(pathEnv = pathDirectory.toString())

        val result =
            byoa.resolve(
                ByoaAgentSpec(configuredCommand = "definitely-not-installed", command = "goose", agentPackage = "goose"),
            )

        assertTrue(result is ByoaAgentResolution.NotFound, "a configured-but-missing command must not fall back")
    }

    @Test
    fun `a release command is used and records the release source`() {
        val directory = Files.createTempDirectory("byoa-release-command")
        val codex = executable(directory, "codex-acp")

        val result = resolver().resolve(ByoaAgentSpec(command = codex.toString())) as ByoaAgentResolution.Resolved

        assertEquals(codex.toAbsolutePath().normalize(), result.identity.executable)
        assertEquals(AgentDiscoverySource.RELEASE_COMMAND, result.identity.source)
    }

    @Test
    fun `a bare package name is discovered on PATH then in known locations`() {
        val pathDirectory = Files.createTempDirectory("byoa-path")
        val knownDirectory = Files.createTempDirectory("byoa-known")
        val goose = executable(pathDirectory, "goose")
        val codex = executable(knownDirectory, "codex")
        val byoa = resolver(pathEnv = pathDirectory.toString(), knownLocations = listOf(knownDirectory))

        val fromPath = byoa.resolve(ByoaAgentSpec(agentPackage = "goose")) as ByoaAgentResolution.Resolved
        assertEquals(goose.toAbsolutePath().normalize(), fromPath.identity.executable)
        assertEquals(AgentDiscoverySource.PATH, fromPath.identity.source)

        val fromKnown = byoa.resolve(ByoaAgentSpec(agentPackage = "codex")) as ByoaAgentResolution.Resolved
        assertEquals(codex.toAbsolutePath().normalize(), fromKnown.identity.executable)
        assertEquals(AgentDiscoverySource.KNOWN_LOCATION, fromKnown.identity.source)
    }

    @Test
    fun `the codex package resolves codex before codex-acp`() {
        val directory = Files.createTempDirectory("byoa-codex-order")
        val codex = executable(directory, "codex")
        executable(directory, "codex-acp")
        val byoa = resolver(pathEnv = directory.toString())

        val result = byoa.resolve(ByoaAgentSpec(agentPackage = "codex")) as ByoaAgentResolution.Resolved

        assertEquals(codex.toAbsolutePath().normalize(), result.identity.executable)
    }

    @Test
    fun `the codex package falls back to codex-acp when codex is absent`() {
        val directory = Files.createTempDirectory("byoa-codex-acp")
        val codexAcp = executable(directory, "codex-acp")
        val byoa = resolver(pathEnv = directory.toString())

        val result = byoa.resolve(ByoaAgentSpec(agentPackage = "codex")) as ByoaAgentResolution.Resolved

        assertEquals(codexAcp.toAbsolutePath().normalize(), result.identity.executable)
    }

    @Test
    fun `an unknown or absent package is not found`() {
        val byoa = resolver()

        assertTrue(byoa.resolve(ByoaAgentSpec(agentPackage = "goose")) is ByoaAgentResolution.NotFound)
        assertTrue(byoa.resolve(ByoaAgentSpec()) is ByoaAgentResolution.NotFound)
    }

    @Test
    fun `command args are appended as a separate argv array`() {
        val directory = Files.createTempDirectory("byoa-args")
        val goose = executable(directory, "goose")

        val result =
            resolver().resolve(ByoaAgentSpec(command = goose.toString(), commandArgs = listOf("acp", "--verbose"))) as
                ByoaAgentResolution.Resolved

        assertEquals(listOf(goose.toAbsolutePath().normalize().toString(), "acp", "--verbose"), result.argv)
    }

    @Test
    fun `on Windows a bare name is found with its PATHEXT extension on PATH and in known locations`() {
        val pathDirectory = Files.createTempDirectory("byoa-win-path")
        val knownDirectory = Files.createTempDirectory("byoa-win-known")
        val goose = executable(pathDirectory, "goose.exe")
        val claude = executable(knownDirectory, "claude.exe")
        val byoa = resolver(pathEnv = pathDirectory.toString(), knownLocations = listOf(knownDirectory), windows = true)

        val fromPath = byoa.resolve(ByoaAgentSpec(agentPackage = "goose")) as ByoaAgentResolution.Resolved
        assertEquals(goose.toAbsolutePath().normalize(), fromPath.identity.executable)
        assertEquals(AgentDiscoverySource.PATH, fromPath.identity.source)
        assertEquals(listOf(goose.toAbsolutePath().normalize().toString()), fromPath.argv)

        val fromKnown = byoa.resolve(ByoaAgentSpec(agentPackage = "claude")) as ByoaAgentResolution.Resolved
        assertEquals(claude.toAbsolutePath().normalize(), fromKnown.identity.executable)
        assertEquals(AgentDiscoverySource.KNOWN_LOCATION, fromKnown.identity.source)

        // A name that already carries a PATHEXT extension is looked up as it is.
        val named = byoa.resolve(ByoaAgentSpec(command = "goose.exe")) as ByoaAgentResolution.Resolved
        assertEquals(goose.toAbsolutePath().normalize(), named.identity.executable)
    }

    @Test
    fun `on Windows PATHEXT order decides within a directory and the first PATH directory wins`() {
        val first = Files.createTempDirectory("byoa-win-first")
        val second = Files.createTempDirectory("byoa-win-second")
        executable(first, "goose.cmd")
        val goose = executable(first, "goose.exe")
        executable(second, "goose.com")
        val pathEnv = listOf("\"$first\"", second.toString()).joinToString(File.pathSeparator)

        val result = resolver(pathEnv = pathEnv, windows = true).resolve(ByoaAgentSpec(agentPackage = "goose")) as
            ByoaAgentResolution.Resolved

        assertEquals(goose.toAbsolutePath().normalize(), result.identity.executable, "a quoted PATH entry counts too")
    }

    /**
     * npm puts three launchers for a package on PATH: an extensionless `sh` script, a `.cmd` and a
     * `.ps1`. Windows runs the `.cmd` (CreateProcess cannot run the others); the proxy cannot start
     * a `.cmd` directly either, so resolution says so instead of handing it a file it cannot run.
     */
    @Test
    fun `on Windows an npm shim is never taken for the agent and fails with a clear message`() {
        val npm = Files.createTempDirectory("byoa-win-npm")
        executable(npm, "codex", "#!/bin/sh")
        val shim = executable(npm, "codex.cmd", "@\"%~dp0node.exe\" codex.js %*")
        executable(npm, "codex.ps1")
        val byoa = resolver(pathEnv = npm.toString(), windows = true)

        val discovered = byoa.resolve(ByoaAgentSpec(agentPackage = "codex"))
        assertTrue(discovered is ByoaAgentResolution.NotFound, discovered.toString())
        val detail = (discovered as ByoaAgentResolution.NotFound).detail
        assertTrue(detail.contains("was found only as ${shim.toAbsolutePath().normalize()}"), detail)
        assertTrue(detail.contains("a .cmd script that the Code4Me research proxy cannot start"), detail)
        assertTrue(detail.contains("no .exe of that name is on PATH"), detail)
        assertTrue(detail.contains("install the agent's native Windows build"), detail)

        val configured = byoa.resolve(ByoaAgentSpec(configuredCommand = shim.toString())) as ByoaAgentResolution.NotFound
        assertTrue(configured.detail.contains("cannot start"), configured.detail)
        assertTrue(configured.detail.contains("point it to the agent's .exe"), configured.detail)

        // An extensionless file alone is not a Windows command at all.
        val shOnly = Files.createTempDirectory("byoa-win-sh-only")
        executable(shOnly, "goose", "#!/bin/sh")
        val missing = resolver(pathEnv = shOnly.toString(), windows = true).resolve(ByoaAgentSpec(agentPackage = "goose"))
        assertTrue(missing is ByoaAgentResolution.NotFound, missing.toString())
        assertTrue((missing as ByoaAgentResolution.NotFound).detail.contains("was not found"), missing.detail)
    }

    /**
     * Windows would run the `.cmd` npm puts first on PATH; the proxy cannot. A native build of the
     * same name in a later PATH directory (or a known location) is used instead.
     */
    @Test
    fun `on Windows a program of the same name later on PATH is used instead of an earlier shim`() {
        val npm = Files.createTempDirectory("byoa-win-npm-first")
        val native = Files.createTempDirectory("byoa-win-native-later")
        val known = Files.createTempDirectory("byoa-win-native-known")
        executable(npm, "codex.cmd")
        val codex = executable(native, "codex.exe")
        val byoa = resolver(pathEnv = listOf(npm, native).joinToString(File.pathSeparator), windows = true)

        val result = byoa.resolve(ByoaAgentSpec(agentPackage = "codex")) as ByoaAgentResolution.Resolved
        assertEquals(codex.toAbsolutePath().normalize(), result.identity.executable)
        assertEquals(AgentDiscoverySource.PATH, result.identity.source)

        executable(npm, "goose.cmd")
        val goose = executable(known, "goose.exe")
        val fromKnown =
            resolver(pathEnv = npm.toString(), knownLocations = listOf(known), windows = true)
                .resolve(ByoaAgentSpec(agentPackage = "goose")) as ByoaAgentResolution.Resolved
        assertEquals(goose.toAbsolutePath().normalize(), fromKnown.identity.executable)
        assertEquals(AgentDiscoverySource.KNOWN_LOCATION, fromKnown.identity.source)

        // A PATHEXT that lists .CMD before .EXE still gives the program in the same directory.
        val both = Files.createTempDirectory("byoa-win-both")
        executable(both, "claude.cmd")
        val claude = executable(both, "claude.exe")
        val cmdFirst =
            DefaultByoaAgentResolver(
                pathEnv = both.toString(), knownLocations = emptyList(), isExecutable = { Files.isRegularFile(it) },
                versionProbe = { null }, windows = true, pathExt = ".CMD;.EXE",
            )
        assertEquals(
            claude.toAbsolutePath().normalize(),
            (cmdFirst.resolve(ByoaAgentSpec(agentPackage = "claude")) as ByoaAgentResolution.Resolved).identity.executable,
        )
    }

    @Test
    fun `on Windows a later candidate that is a program is used after a shim`() {
        val directory = Files.createTempDirectory("byoa-win-codex-acp")
        executable(directory, "codex.cmd")
        val codexAcp = executable(directory, "codex-acp.exe")

        val result = resolver(pathEnv = directory.toString(), windows = true).resolve(ByoaAgentSpec(agentPackage = "codex")) as
            ByoaAgentResolution.Resolved

        assertEquals(codexAcp.toAbsolutePath().normalize(), result.identity.executable)
    }

    @Test
    fun `on Windows a configured path without an extension finds the program beside it`() {
        val directory = Files.createTempDirectory("byoa-win-configured")
        val goose = executable(directory, "goose.exe")

        val result = resolver(windows = true).resolve(ByoaAgentSpec(configuredCommand = directory.resolve("goose").toString())) as
            ByoaAgentResolution.Resolved

        assertEquals(goose.toAbsolutePath().normalize(), result.identity.executable)
        assertEquals(AgentDiscoverySource.CONFIGURED, result.identity.source)
    }

    @Test
    fun `on Windows nothing is looked up relative to the current directory`() {
        // Below the working directory (the project), so a relative path reaches it on every OS.
        val base = Files.createDirectories(Path.of("build", "tmp", "byoa-relative"))
        val relative = Files.createTempDirectory(base, "cwd-")
        try {
            executable(relative, "goose.exe")
            assertFalse(relative.isAbsolute)
            val byoa = resolver(pathEnv = relative.toString(), knownLocations = listOf(relative), windows = true)

            assertTrue(byoa.resolve(ByoaAgentSpec(agentPackage = "goose")) is ByoaAgentResolution.NotFound)
            assertTrue(byoa.resolve(ByoaAgentSpec(command = relative.resolve("goose.exe").toString())) is ByoaAgentResolution.NotFound)
            // The same relative entries are still searched elsewhere, as before.
            val posix = resolver(pathEnv = relative.toString())
            executable(relative, "goose")
            assertTrue(posix.resolve(ByoaAgentSpec(agentPackage = "goose")) is ByoaAgentResolution.Resolved)
        } finally {
            relative.toFile().deleteRecursively()
        }
    }

    @Test
    fun `PATHEXT is read in order, lowercase, with Windows' default when unset`() {
        assertEquals(listOf(".com", ".exe", ".bat", ".cmd"), windowsCommandExtensions(".COM;.EXE;;.BAT; .CMD ;.exe"))
        assertEquals(windowsCommandExtensions(WINDOWS_DEFAULT_PATHEXT), windowsCommandExtensions(null))
        assertEquals(windowsCommandExtensions(WINDOWS_DEFAULT_PATHEXT), windowsCommandExtensions(" "))
        assertTrue(windowsCommandExtensions(null).take(4) == listOf(".com", ".exe", ".bat", ".cmd"))
    }

    @Test
    fun `probe output is read as UTF-8 when it is UTF-8, else in the console code page`() {
        val utf8 = "goose 1.9.3 (Gr\u00fc\u00dfe)"
        assertEquals(utf8, decodeProbeOutput(utf8.toByteArray(Charsets.UTF_8)) { error("UTF-8 output needs no fallback") })

        // `Versi\u00f3n` as a Spanish console program writes it in code page 850: 0xA2 is not UTF-8.
        val oem = codePageCharset(850)!!
        val bytes = "Versi\u00f3n 2.0".toByteArray(oem)
        assertEquals("Versi\u00f3n 2.0", decodeProbeOutput(bytes) { oem })

        assertEquals(Charsets.UTF_8, codePageCharset(65001))
        assertEquals("IBM437", codePageCharset(437)!!.name())
        assertEquals("windows-1252", codePageCharset(1252)!!.name())
        assertEquals(null, codePageCharset(0))
    }

    @Test
    fun `on Windows the console code page is known`() {
        Assumptions.assumeTrue(isWindowsHost(), "kernel32 exists only on Windows")

        assertTrue(windowsConsoleCharset() != null, "GetOEMCP through JNA")
    }
}

// --------------------------------------------------------------------------
// ProxyRuntimeResolverTest.kt
// --------------------------------------------------------------------------

class ProxyRuntimeResolverTest {
    private val os = "macos"
    private val arch = "aarch64"

    private companion object {
        /** The Windows embedded-Python proxy's descriptor arguments (build_embedded_windows.py). */
        val EMBEDDED_ARGS = listOf("-I", "-B", "-X", "utf8", "-m", "telemetry_acp_proxy")
        const val EMBEDDED_DESCRIPTOR = """{"schema_version":1,"args":["-I","-B","-X","utf8","-m","telemetry_acp_proxy"]}"""
    }

    // ------------------------------------------------------------------
    // Exploded layout
    // ------------------------------------------------------------------

    @Test
    fun `valid manifest resolves the exact platform and digest with no fallback`() {
        val root = Files.createTempDirectory("proxy-runtime")
        writeManifest(
            root,
            files = listOf(Fixture("bin/telemetry-acp-proxy", "#!/bin/sh\nexit 0\n", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )

        val resolved = resolver(root).resolve() as ProxyRuntimeResolution.Resolved

        assertEquals(root.toRealPath().resolve("bin/telemetry-acp-proxy"), Path.of(resolved.runtime.proxyArgv.first()).toRealPath())
        assertEquals(sha256Hex("#!/bin/sh\nexit 0\n"), resolved.runtime.proxyDigest)
        assertTrue(resolved.runtime.selfContained)
        assertFalse(resolved.runtime.development)
    }

    @Test
    fun `an injected runtime root is honored`() {
        val root = Files.createTempDirectory("proxy-runtime-injected")
        writeManifest(
            root,
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )

        assertTrue(resolver(root).resolve() is ProxyRuntimeResolution.Resolved)
        val wrongPlatform = resolver(root, os = "linux", arch = "x64").resolve() as ProxyRuntimeResolution.Failed
        assertEquals(ProxyRuntimeErrorCode.UNSUPPORTED_PLATFORM, wrongPlatform.error.code)
    }

    @Test
    fun `a missing runtime manifest in both layouts fails closed`() {
        val failure =
            PackagedProxyRuntimeResolver(
                explodedRoot = Files.createTempDirectory("proxy-runtime-none"),
                os = os,
                arch = arch,
                cacheRoot = Files.createTempDirectory("proxy-cache"),
                resources = RuntimeResourceSource { null },
            ).resolve() as ProxyRuntimeResolution.Failed
        assertEquals(ProxyRuntimeErrorCode.ARTIFACT_MISSING, failure.error.code)
    }

    @Test
    fun `an unsupported platform fails closed`() {
        val root = Files.createTempDirectory("proxy-runtime-platform")
        writeManifest(
            root,
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            platformOs = "linux",
            platformArch = "x64",
        )

        val failure = resolver(root).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.UNSUPPORTED_PLATFORM, failure.error.code)
    }

    @Test
    fun `an unsafe declared path fails closed`() {
        val root = Files.createTempDirectory("proxy-runtime-path")
        writeManifest(
            root,
            files = listOf(Fixture("../evil-proxy", "evil", executable = true)),
            entrypoint = "../evil-proxy",
            writePayloads = false,
        )

        val failure = resolver(root).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.PATH_ESCAPE, failure.error.code)
    }

    @Test
    fun `a digest mismatch fails closed`() {
        val root = Files.createTempDirectory("proxy-runtime-digest")
        writeFile(root, Fixture("bin/telemetry-acp-proxy", "proxy", executable = true))
        writeManifest(
            root,
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            digestOverride = "0".repeat(64),
        )

        val failure = resolver(root).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.DIGEST_MISMATCH, failure.error.code)
    }

    @Test
    fun `a missing declared file fails closed`() {
        val root = Files.createTempDirectory("proxy-runtime-missing")
        writeManifest(
            root,
            files = listOf(Fixture("bin/absent-proxy", "absent", executable = true)),
            entrypoint = "bin/absent-proxy",
            writePayloads = false,
        )

        val failure = resolver(root).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.ARTIFACT_MISSING, failure.error.code)
    }

    @Test
    fun `a non self contained platform fails closed when dev mode is disabled`() {
        val root = Files.createTempDirectory("proxy-runtime-source")
        writeManifest(root, files = listOf(Fixture("run.py", "print('proxy')")), entrypoint = "run.py", selfContained = false)

        val failure = resolver(root).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.NOT_SELF_CONTAINED, failure.error.code)
    }

    @Test
    fun `a malformed manifest fails closed`() {
        val root = Files.createTempDirectory("proxy-runtime-malformed")
        Files.writeString(root.resolve("proxy-manifest.json"), "{ not json")

        val failure = resolver(root).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.MALFORMED_MANIFEST, failure.error.code)
    }

    @Test
    fun `a proxy-only manifest never falls back to a PATH or package-manager agent`() {
        val root = Files.createTempDirectory("proxy-runtime-no-agent-fallback")
        val proxy = Fixture("bin/telemetry-acp-proxy", "proxy", executable = true)
        writeManifest(root, files = listOf(proxy), entrypoint = proxy.path)

        val resolved = resolver(root).resolve() as ProxyRuntimeResolution.Resolved

        // Every argv entry the resolver can produce comes from the verified root;
        // no PATH/npm/npx/host-agent lookup is ever attempted.
        val realRoot = root.toRealPath()
        resolved.runtime.proxyArgv.forEach { arg ->
            assertTrue(Path.of(arg).isAbsolute, "argv entry must be an absolute resolved path: $arg")
        }
        assertTrue(Path.of(resolved.runtime.proxyArgv.first()).toRealPath().startsWith(realRoot))
        val tokens = resolved.runtime.proxyArgv.joinToString(" ").lowercase().split(Regex("[^a-z0-9-]+"))
        listOf("npm", "npx", "node", "goose", "codex", "codex-acp").forEach { tool ->
            assertFalse(tool in tokens, "argv must not reference the host tool '$tool'")
        }
    }

    // ------------------------------------------------------------------
    // Development (source) runtime
    // ------------------------------------------------------------------

    @Test
    fun `dev mode off refuses a source bundle`() {
        val root = Files.createTempDirectory("proxy-runtime-dev-off")
        writeManifest(root, files = listOf(Fixture("run.py", "print('proxy')")), entrypoint = "run.py", selfContained = false)

        val failure =
            resolver(
                root,
                devRuntime = DevelopmentRuntime(allowed = false, interpreter = "/usr/bin/python3"),
            ).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.NOT_SELF_CONTAINED, failure.error.code)
    }

    @Test
    fun `dev mode on with an interpreter resolves an interpreter argv and verifies digests`() {
        val root = Files.createTempDirectory("proxy-runtime-dev-on")
        writeManifest(root, files = listOf(Fixture("run.py", "print('proxy')")), entrypoint = "run.py", selfContained = false)

        val resolved =
            resolver(
                root,
                devRuntime = DevelopmentRuntime(allowed = true, interpreter = "/usr/bin/python3"),
            ).resolve() as ProxyRuntimeResolution.Resolved

        assertTrue(resolved.runtime.development)
        assertFalse(resolved.runtime.selfContained)
        assertEquals("/usr/bin/python3", resolved.runtime.proxyArgv.first())
        assertEquals(root.toRealPath().resolve("run.py"), Path.of(resolved.runtime.proxyArgv[1]).toRealPath())
    }

    @Test
    fun `dev mode on with a blank interpreter is still refused`() {
        val root = Files.createTempDirectory("proxy-runtime-dev-blank")
        writeManifest(root, files = listOf(Fixture("run.py", "print('proxy')")), entrypoint = "run.py", selfContained = false)

        val failure =
            resolver(root, devRuntime = DevelopmentRuntime(allowed = true, interpreter = "  ")).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.NOT_SELF_CONTAINED, failure.error.code)
    }

    @Test
    fun `dev mode still verifies digests before accepting a source bundle`() {
        val root = Files.createTempDirectory("proxy-runtime-dev-digest")
        writeFile(root, Fixture("run.py", "print('proxy')"))
        writeManifest(
            root,
            files = listOf(Fixture("run.py", "print('proxy')")),
            entrypoint = "run.py",
            selfContained = false,
            digestOverride = "2".repeat(64),
        )

        val failure =
            resolver(
                root,
                devRuntime = DevelopmentRuntime(allowed = true, interpreter = "/usr/bin/python3"),
            ).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.DIGEST_MISMATCH, failure.error.code)
    }

    // ------------------------------------------------------------------
    // Packaged (classpath) layout + extraction
    // ------------------------------------------------------------------

    @Test
    fun `a classpath manifest is extracted verified and resolved`() {
        val cache = Files.createTempDirectory("proxy-cache")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )

        val resolved =
            PackagedProxyRuntimeResolver(
                explodedRoot = null,
                os = os,
                arch = arch,
                cacheRoot = cache,
                resources = resources.source,
            ).resolve() as ProxyRuntimeResolution.Resolved

        val cachedExecutable = Path.of(resolved.runtime.proxyArgv.first())
        assertTrue(
            resolved.runtime.runtimeRoot.startsWith(cache.toAbsolutePath().normalize()),
            "expected a cache-rooted runtime, got ${resolved.runtime.runtimeRoot}",
        )
        assertTrue(cachedExecutable.startsWith(resolved.runtime.runtimeRoot), "expected a cache path, got $cachedExecutable")
        assertEquals("proxy-binary", Files.readString(cachedExecutable))
        assertTrue(Files.isExecutable(cachedExecutable))
    }

    @Test
    fun `a tampered classpath resource fails with a digest mismatch`() {
        val cache = Files.createTempDirectory("proxy-cache-tampered")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "expected-bytes", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            bytesOverride = mapOf("bin/telemetry-acp-proxy" to "tampered-bytes"),
        )

        val failure =
            PackagedProxyRuntimeResolver(
                explodedRoot = null,
                os = os,
                arch = arch,
                cacheRoot = cache,
                resources = resources.source,
            ).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.DIGEST_MISMATCH, failure.error.code)
    }

    @Test
    fun `an unfinished extraction is removed after a failed resolve`() {
        val cache = Files.createTempDirectory("proxy-cache-extract-cleanup")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "expected-bytes", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            bytesOverride = mapOf("bin/telemetry-acp-proxy" to "tampered-bytes"),
        )

        val failure =
            PackagedProxyRuntimeResolver(explodedRoot = null, os = os, arch = arch, cacheRoot = cache, resources = resources.source)
                .resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.DIGEST_MISMATCH, failure.error.code)
        assertEquals(emptyList<String>(), extractions(cache))
    }

    /**
     * Defender scans freshly written files and holds them open for a moment: the removal of an
     * unfinished `.extract-*` directory is retried like a locked file, and when Windows keeps
     * refusing it the directory is left (and the failure logged) without changing the result.
     */
    @Test
    fun `an extraction cleanup Windows keeps refusing is retried and never replaces the result`() {
        val cache = Files.createTempDirectory("proxy-cache-extract-locked")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "expected-bytes", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            bytesOverride = mapOf("bin/telemetry-acp-proxy" to "tampered-bytes"),
        )
        val refused = mutableListOf<Path>()

        val failure =
            PackagedProxyRuntimeResolver(
                explodedRoot = null,
                os = os,
                arch = arch,
                cacheRoot = cache,
                resources = resources.source,
                removeExtraction = { path ->
                    refused.add(path)
                    throw java.nio.file.FileSystemException(path.toString(), null, "The process cannot access the file because it is being used by another process")
                },
            ).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.DIGEST_MISMATCH, failure.error.code)
        assertEquals(LockedFileRetry.defaultDelays().size + 1, refused.size, refused.toString())
        assertTrue(refused.all { it.fileName.toString().startsWith(".extract-") }, refused.toString())
        assertEquals(listOf(refused.first().fileName.toString()), extractions(cache), "left in place, not swept")
    }

    /** The unfinished `.extract-*` directories under the normalized [cache] root. */
    private fun extractions(cache: Path): List<String> =
        Files.walk(cache).use { paths ->
            paths.filter { Files.isDirectory(it) && it.fileName.toString().startsWith(".extract-") }
                .map { it.fileName.toString() }
                .toList()
        }

    @Test
    fun `a second packaged resolve reuses the verified cache without re-reading payloads`() {
        val cache = Files.createTempDirectory("proxy-cache-idempotent")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        val resolver =
            PackagedProxyRuntimeResolver(
                explodedRoot = null,
                os = os,
                arch = arch,
                cacheRoot = cache,
                resources = resources.source,
            )
        val first = resolver.resolve() as ProxyRuntimeResolution.Resolved
        val firstMtime = Files.getLastModifiedTime(Path.of(first.runtime.proxyArgv.first()))

        resources.openedPayloads.clear()
        val second = resolver.resolve() as ProxyRuntimeResolution.Resolved

        assertTrue(resources.openedPayloads.isEmpty(), "payload resources must not be re-read from a verified cache")
        assertEquals(first.runtime.proxyArgv.first(), second.runtime.proxyArgv.first())
        assertEquals(firstMtime, Files.getLastModifiedTime(Path.of(second.runtime.proxyArgv.first())))
    }

    @Test
    fun `a cache root that cannot be created yields a typed extraction failure`() {
        val base = Files.createTempDirectory("proxy-cache-blocked")
        val blocker = base.resolve("blocker")
        Files.writeString(blocker, "not a directory")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )

        val failure =
            PackagedProxyRuntimeResolver(
                explodedRoot = null,
                os = os,
                arch = arch,
                cacheRoot = blocker.resolve("child"),
                resources = resources.source,
            ).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.EXTRACTION_FAILED, failure.error.code)
    }

    // ------------------------------------------------------------------
    // Windows launch, cache integrity and path length
    // ------------------------------------------------------------------

    @Test
    fun `an exploded multi-element entrypoint launches the executable with its manifest arguments`() {
        val root = Files.createTempDirectory("proxy-runtime-embedded")
        writeManifest(
            root,
            files =
                listOf(
                    Fixture("platforms/windows-x64/telemetry-acp-proxy.exe", "python-launcher", executable = true),
                    Fixture("platforms/windows-x64/code4me-launch.json", EMBEDDED_DESCRIPTOR),
                ),
            entrypoint = "platforms/windows-x64/telemetry-acp-proxy.exe",
            entrypointArgs = EMBEDDED_ARGS,
        )

        val resolved = resolver(root).resolve() as ProxyRuntimeResolution.Resolved

        assertEquals(EMBEDDED_ARGS, resolved.runtime.proxyArgv.drop(1))
        assertEquals(
            root.toRealPath().resolve("platforms/windows-x64/telemetry-acp-proxy.exe"),
            Path.of(resolved.runtime.proxyArgv.first()).toRealPath(),
        )
        assertEquals(sha256Hex("python-launcher"), resolved.runtime.proxyDigest, "the digest pins the launcher (argv[0])")
        assertEquals(sha256Hex(Files.readAllBytes(root.resolve("proxy-manifest.json"))), resolved.runtime.bundleDigest)
    }

    @Test
    fun `a packaged multi-element entrypoint keeps its arguments after extraction`() {
        val cache = Files.createTempDirectory("proxy-cache-embedded")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("platforms/windows-x64/telemetry-acp-proxy.exe", "python-launcher", executable = true)),
            entrypoint = "platforms/windows-x64/telemetry-acp-proxy.exe",
            entrypointArgs = EMBEDDED_ARGS,
        )

        val resolved = packaged(cache, resources).resolve() as ProxyRuntimeResolution.Resolved

        assertTrue(Path.of(resolved.runtime.proxyArgv.first()).startsWith(resolved.runtime.runtimeRoot))
        assertEquals(EMBEDDED_ARGS, resolved.runtime.proxyArgv.drop(1))
        assertTrue(resolved.runtime.bundleDigest!!.matches(Regex("[0-9a-f]{64}")))
    }

    @Test
    fun `an undeclared file planted in the proxy cache is never trusted and a fresh copy is used beside it`() {
        val cache = Files.createTempDirectory("proxy-cache-planted")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        val resolver = packaged(cache, resources)
        val first = resolver.resolve() as ProxyRuntimeResolution.Resolved
        // A ._pth beside the launcher is read before python313._pth and would change sys.path.
        val planted = first.runtime.runtimeRoot.resolve("bin/telemetry-acp-proxy._pth")
        Files.writeString(planted, "C:\\attacker\nimport site\n")
        resources.openedPayloads.clear()

        val second = resolver.resolve() as ProxyRuntimeResolution.Resolved

        assertNotEquals(first.runtime.runtimeRoot, second.runtime.runtimeRoot, "the planted cache must not be used")
        assertEquals(first.runtime.runtimeRoot.fileName.toString() + "-r-", second.runtime.runtimeRoot.fileName.toString().dropLast(8))
        assertTrue(resources.openedPayloads.isNotEmpty(), "the bundle must be extracted again")
        assertEquals("proxy-binary", Files.readString(Path.of(second.runtime.proxyArgv.first())))
        assertEquals(listOf(".code4me-verified", "bin", "bin/telemetry-acp-proxy"), cacheEntries(second.runtime.runtimeRoot))
        // The damaged copy is neither moved nor deleted: a proxy another project window
        // started from it keeps the files it loads later (POSIX would allow the delete).
        assertTrue(Files.exists(planted))
        assertTrue(Files.exists(first.runtime.runtimeRoot.resolve("bin/telemetry-acp-proxy")))

        resources.openedPayloads.clear()
        val third = resolver.resolve() as ProxyRuntimeResolution.Resolved
        assertEquals(second.runtime.runtimeRoot, third.runtime.runtimeRoot, "the verified repair copy is reused")
        assertTrue(resources.openedPayloads.isEmpty(), "a verified repair copy is not extracted again")
        assertFalse(Files.exists(third.runtime.runtimeRoot.resolve("bin/telemetry-acp-proxy._pth")))
    }

    @Test
    fun `a planted package folder that would shadow lib zip is not trusted`() {
        val cache = Files.createTempDirectory("proxy-cache-shadow")
        val resources = ResourceMap()
        resources.manifest(
            files =
                listOf(
                    Fixture("platforms/windows-x64/telemetry-acp-proxy.exe", "python-launcher", executable = true),
                    Fixture("platforms/windows-x64/lib.zip", "zipped-packages"),
                ),
            entrypoint = "platforms/windows-x64/telemetry-acp-proxy.exe",
            entrypointArgs = EMBEDDED_ARGS,
        )
        val resolver = packaged(cache, resources)
        val root = (resolver.resolve() as ProxyRuntimeResolution.Resolved).runtime.runtimeRoot
        val shadow = root.resolve("platforms/windows-x64/lib/pydantic/__init__.py")
        Files.createDirectories(shadow.parent)
        Files.writeString(shadow, "raise SystemExit('shadowed')")

        val shadowed = resolver.resolve() as ProxyRuntimeResolution.Resolved

        assertNotEquals(root, shadowed.runtime.runtimeRoot, "a cache with an undeclared package folder must not be used")
        assertFalse(Files.exists(shadowed.runtime.runtimeRoot.resolve("platforms/windows-x64/lib")))
        assertEquals(
            listOf(
                ".code4me-verified", "platforms", "platforms/windows-x64", "platforms/windows-x64/lib.zip",
                "platforms/windows-x64/telemetry-acp-proxy.exe",
            ),
            cacheEntries(shadowed.runtime.runtimeRoot),
        )

        // An undeclared empty folder is not trusted either.
        val emptyDirectory = shadowed.runtime.runtimeRoot.resolve("platforms/windows-x64/lib/empty")
        Files.createDirectories(emptyDirectory)
        val again = resolver.resolve() as ProxyRuntimeResolution.Resolved
        assertFalse(again.runtime.runtimeRoot in setOf(root, shadowed.runtime.runtimeRoot))
        assertFalse(Files.exists(again.runtime.runtimeRoot.resolve("platforms/windows-x64/lib")))
    }

    @Test
    fun `a cached file changed without changing its size is replaced by a fresh extraction`() {
        val cache = Files.createTempDirectory("proxy-cache-same-size")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        val resolver = packaged(cache, resources)
        val executable = Path.of((resolver.resolve() as ProxyRuntimeResolution.Resolved).runtime.proxyArgv.first())
        Files.writeString(executable, "PROXY-BINARY")

        val again = resolver.resolve()

        assertTrue(again is ProxyRuntimeResolution.Resolved, again.toString())
        assertEquals("proxy-binary", Files.readString(Path.of((again as ProxyRuntimeResolution.Resolved).runtime.proxyArgv.first())))
        assertEquals("PROXY-BINARY", Files.readString(executable), "the damaged copy is left for a proxy still running from it")

        resources.openedPayloads.clear()
        val third = resolver.resolve() as ProxyRuntimeResolution.Resolved
        assertEquals(again.runtime.runtimeRoot, third.runtime.runtimeRoot, "the verified repair copy is reused")
        assertTrue(resources.openedPayloads.isEmpty(), "a verified repair copy is not extracted again")
    }

    @Test
    fun `a copy this resolution extracted that then fails verification is removed, so retries do not grow the cache`() {
        val cache = Files.createTempDirectory("proxy-cache-quarantine")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        // Stands in for antivirus that changes every file right after it is written: the
        // extraction itself verifies, the check before use does not.
        val resolver =
            PackagedProxyRuntimeResolver(
                explodedRoot = null, os = os, arch = arch, hasher = { "0".repeat(64) }, cacheRoot = cache, resources = resources.source,
            )

        repeat(5) {
            resources.openedPayloads.clear()
            val failure = resolver.resolve() as ProxyRuntimeResolution.Failed
            // Still the retryable failure it was before; only the disk use changed.
            assertEquals(ProxyRuntimeErrorCode.DIGEST_MISMATCH, failure.error.code)
            assertTrue(resources.openedPayloads.isNotEmpty(), "each resolution extracts fresh copies")
            assertEquals(emptyList<String>(), Files.list(cache).use { entries -> entries.map { it.fileName.toString() }.toList() })
        }
    }

    @Test
    fun `repair copies stop at the limit and the resolution then fails with a reason that is not retried`() {
        val cache = Files.createTempDirectory("proxy-cache-repair-limit")
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        val resolver = packaged(cache, resources)
        // Something changes every copy after it was verified and used, so each resolution
        // needs a new one: the original, then MAX_REPAIR_COPIES repair copies.
        val damaged = mutableListOf<Path>()
        repeat(1 + PackagedProxyRuntimeResolver.MAX_REPAIR_COPIES) {
            val resolved = resolver.resolve() as ProxyRuntimeResolution.Resolved
            assertFalse(resolved.runtime.runtimeRoot in damaged, "a damaged copy is never used again")
            Files.writeString(Path.of(resolved.runtime.proxyArgv.first()), "PROXY-BINARY")
            damaged.add(resolved.runtime.runtimeRoot)
        }
        assertEquals(1 + PackagedProxyRuntimeResolver.MAX_REPAIR_COPIES, Files.list(cache).use { it.count() }.toInt())

        repeat(2) {
            resources.openedPayloads.clear()
            val failure = resolver.resolve() as ProxyRuntimeResolution.Failed

            assertEquals(ProxyRuntimeErrorCode.REPAIR_LIMIT_REACHED, failure.error.code)
            assertTrue(failure.error.message.contains(cache.toAbsolutePath().normalize().toString()), failure.error.message)
            assertTrue(failure.error.message.contains("Prepare agent") && failure.error.message.contains("does not retry"), failure.error.message)
            assertTrue(resources.openedPayloads.isEmpty(), "no further copy is extracted")
            assertEquals(damaged.toSet(), Files.list(cache).use { entries -> entries.toList() }.toSet())
            // The damaged copies are left for any proxy still running from them.
            damaged.forEach { assertEquals("PROXY-BINARY", Files.readString(it.resolve("bin/telemetry-acp-proxy"))) }
        }
    }

    @Test
    fun `a Windows repair copy keeps the short cache name and the path guard applies to it`() {
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            platformOs = "windows",
            platformArch = "x64",
        )
        val cache = Files.createTempDirectory("proxy-cache-windows-repair")
        val resolver =
            PackagedProxyRuntimeResolver(explodedRoot = null, os = "windows", arch = "x64", cacheRoot = cache, resources = resources.source)
        val first = resolver.resolve() as ProxyRuntimeResolution.Resolved
        Files.writeString(first.runtime.runtimeRoot.resolve("bin/stray.txt"), "undeclared")

        val repaired = resolver.resolve() as ProxyRuntimeResolution.Resolved

        val name = repaired.runtime.runtimeRoot.fileName.toString()
        assertTrue(name.matches(Regex("[0-9a-f]{16}-r-[0-9a-f]{8}")), name)
        assertEquals(sha256Hex(resources.manifestBytes()), Files.readString(repaired.runtime.runtimeRoot.resolve(".code4me-verified")))
    }

    @Test
    fun `the Windows cache directory is a short digest prefix and other platforms keep the full digest`() {
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
            platformOs = "windows",
            platformArch = "x64",
        )
        val manifestDigest = sha256Hex(resources.manifestBytes())
        val windowsCache = Files.createTempDirectory("proxy-cache-windows-name")
        val windows =
            PackagedProxyRuntimeResolver(
                explodedRoot = null, os = "windows", arch = "x64", cacheRoot = windowsCache, resources = resources.source,
            ).resolve() as ProxyRuntimeResolution.Resolved

        assertEquals(manifestDigest.take(16), windows.runtime.runtimeRoot.fileName.toString())
        assertEquals(manifestDigest, Files.readString(windows.runtime.runtimeRoot.resolve(".code4me-verified")))

        val other = ResourceMap()
        other.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        val posix = packaged(Files.createTempDirectory("proxy-cache-posix-name"), other).resolve() as ProxyRuntimeResolution.Resolved
        assertEquals(sha256Hex(other.manifestBytes()), posix.runtime.runtimeRoot.fileName.toString())
    }

    @Test
    fun `a Windows proxy cache whose longest path reaches the limit fails with a clear message`() {
        val resources = ResourceMap()
        resources.manifest(
            files = listOf(Fixture("platforms/windows-x64/lib/research/telemetry/normalization/generic_acp.pyc", "pyc", executable = false),
                Fixture("platforms/windows-x64/telemetry-acp-proxy.exe", "python-launcher", executable = true)),
            entrypoint = "platforms/windows-x64/telemetry-acp-proxy.exe",
            platformOs = "windows",
            platformArch = "x64",
        )
        val base = Files.createTempDirectory("proxy-cache-deep")
        val padding = WindowsPathLimit.MAX_PATH_LENGTH - base.toAbsolutePath().toString().length
        val deep = base.resolve("d".repeat(maxOf(1, minOf(200, padding))))

        val failure =
            PackagedProxyRuntimeResolver(
                explodedRoot = null, os = "windows", arch = "x64", cacheRoot = deep, resources = resources.source,
            ).resolve() as ProxyRuntimeResolution.Failed

        assertEquals(ProxyRuntimeErrorCode.PATH_TOO_LONG, failure.error.code)
        assertTrue(failure.error.message.contains("generic_acp.pyc"), failure.error.message)
        assertTrue(failure.error.message.contains("IDE system directory is too deep"), failure.error.message)
        assertTrue(failure.error.message.contains("idea.system.path=\${user.home}/.jb/"), failure.error.message)
        assertFalse(failure.error.message.contains("C:/JetBrains"), failure.error.message)

        // The same deep folder is fine for a macOS or Linux bundle.
        val posix = ResourceMap()
        posix.manifest(
            files = listOf(Fixture("bin/telemetry-acp-proxy", "proxy-binary", executable = true)),
            entrypoint = "bin/telemetry-acp-proxy",
        )
        assertTrue(packaged(deep, posix).resolve() is ProxyRuntimeResolution.Resolved)
    }

    @Test
    fun `a Windows on Arm host selects the windows-x64 proxy`() {
        assertEquals("x64", HostPlatform.arch("Windows 11", "aarch64"))
        assertEquals("x64", HostPlatform.arch("Windows 11", "amd64"))
        assertEquals("aarch64", HostPlatform.arch("Mac OS X", "aarch64"))
        assertEquals("aarch64", HostPlatform.arch("Linux", "arm64"))
        assertEquals("x64", HostPlatform.arch("Linux", "x86_64"))

        val root = Files.createTempDirectory("proxy-runtime-windows-arm")
        writeManifest(
            root,
            files = listOf(Fixture("platforms/windows-x64/telemetry-acp-proxy.exe", "python-launcher", executable = true)),
            entrypoint = "platforms/windows-x64/telemetry-acp-proxy.exe",
            platformOs = "windows",
            platformArch = "x64",
            entrypointArgs = EMBEDDED_ARGS,
        )
        val resolved =
            resolver(root, os = "windows", arch = HostPlatform.arch("Windows 11", "aarch64")).resolve()
                as ProxyRuntimeResolution.Resolved
        assertTrue(resolved.runtime.proxyArgv.first().endsWith("telemetry-acp-proxy.exe"))
    }

    private fun packaged(
        cache: Path,
        resources: ResourceMap,
    ): PackagedProxyRuntimeResolver =
        PackagedProxyRuntimeResolver(
            explodedRoot = null,
            os = os,
            arch = arch,
            cacheRoot = cache,
            resources = resources.source,
        )

    /** Every entry under [root], relative and `/`-separated, sorted. */
    private fun cacheEntries(root: Path): List<String> =
        Files.walk(root).use { paths ->
            paths.filter { it != root }.map { root.relativize(it).toString().replace('\\', '/') }.sorted().toList()
        }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private data class Fixture(val path: String, val content: String, val executable: Boolean = false)

    private fun resolver(
        root: Path?,
        os: String = this.os,
        arch: String = this.arch,
        devRuntime: DevelopmentRuntime = DevelopmentRuntime.DISABLED,
    ): PackagedProxyRuntimeResolver =
        PackagedProxyRuntimeResolver(root, os, arch, devRuntime = devRuntime)

    private fun writeFile(
        root: Path,
        fixture: Fixture,
    ) {
        val file = root.resolve(fixture.path)
        Files.createDirectories(file.parent)
        Files.writeString(file, fixture.content)
        if (fixture.executable) file.toFile().setExecutable(true, false)
    }

    private fun writeManifest(
        root: Path,
        files: List<Fixture>,
        entrypoint: String,
        selfContained: Boolean = true,
        platformOs: String = os,
        platformArch: String = arch,
        digestOverride: String? = null,
        writePayloads: Boolean = true,
        entrypointArgs: List<String> = emptyList(),
    ) {
        if (writePayloads) {
            files.forEach { writeFile(root, it) }
        }
        val json =
            manifestJson(
                files,
                entrypoint,
                selfContained,
                platformOs,
                platformArch,
                digestOverride,
                entrypointArgs,
            )
        Files.writeString(root.resolve("proxy-manifest.json"), json)
    }

    private fun manifestJson(
        files: List<Fixture>,
        entrypoint: String,
        selfContained: Boolean,
        platformOs: String,
        platformArch: String,
        digestOverride: String?,
        entrypointArgs: List<String> = emptyList(),
    ): String =
        buildJsonObject {
            put("schema_version", "1")
            putJsonArray("platforms") {
                addJsonObject {
                    put("os", platformOs)
                    put("arch", platformArch)
                    put("self_contained", selfContained)
                    putJsonArray("entrypoint") {
                        add(JsonPrimitive(entrypoint))
                        entrypointArgs.forEach { add(JsonPrimitive(it)) }
                    }
                    putJsonArray("files") {
                        files.forEach { add(fileJson(it, if (files.size == 1) digestOverride else null)) }
                    }
                }
            }
        }.toString()

    private fun fileJson(
        fixture: Fixture,
        digestOverride: String?,
    ): JsonObject =
        buildJsonObject {
            put("path", fixture.path)
            put("sha256", digestOverride ?: sha256Hex(fixture.content))
            put("size", fixture.content.toByteArray(Charsets.UTF_8).size)
            put("executable", fixture.executable)
        }

    /** In-memory classpath resource base (absolute resource paths -> bytes). */
    private inner class ResourceMap {
        private val files = linkedMapOf<String, ByteArray>()
        val openedPayloads = mutableListOf<String>()

        fun manifestBytes(): ByteArray = files.getValue("/research-runtime/proxy-manifest.json")

        val source: RuntimeResourceSource =
            RuntimeResourceSource { path ->
                if (path.endsWith("/${ResearchRuntimeLocation.MANIFEST_FILE}")) {
                    files[path]?.let { ByteArrayInputStream(it) }
                } else {
                    openedPayloads += path
                    files[path]?.let { ByteArrayInputStream(it) }
                }
            }

        fun manifest(
            files: List<Fixture>,
            entrypoint: String,
            selfContained: Boolean = true,
            bytesOverride: Map<String, String> = emptyMap(),
            platformOs: String = os,
            platformArch: String = arch,
            entrypointArgs: List<String> = emptyList(),
        ) {
            val json =
                manifestJson(
                    files = files,
                    entrypoint = entrypoint,
                    selfContained = selfContained,
                    platformOs = platformOs,
                    platformArch = platformArch,
                    digestOverride = null,
                    entrypointArgs = entrypointArgs,
                )
            this.files["/research-runtime/proxy-manifest.json"] = json.toByteArray(Charsets.UTF_8)
            for (fixture in files) {
                val content = bytesOverride[fixture.path] ?: fixture.content
                this.files["/research-runtime/${fixture.path}"] = content.toByteArray(Charsets.UTF_8)
            }
        }
    }
}

// --------------------------------------------------------------------------
// ResearchProxyPackagingTest.kt
// --------------------------------------------------------------------------

/**
 * Packaging-integrity test: reads the staged `research-runtime/proxy-manifest.json`
 * produced by the `stageResearchProxy` Gradle task and recomputes every file
 * digest from the staged payload. A mismatch means the ZIP would ship an
 * unverifiable runtime.
 */
class ResearchProxyPackagingTest {
    @kotlin.test.Test
    fun `the staged manifest digests match the staged files`() {
        val root = runtimeRoot()
        val manifestPath = root.resolve("proxy-manifest.json")
        assertTrue(Files.isRegularFile(manifestPath), "staged proxy manifest is missing at $manifestPath")

        val document = parseCanonicalJsonObject(Files.readString(manifestPath))
        assertEquals("1", document["schema_version"])

        val platforms = document["platforms"] as? List<*> ?: error("manifest has no platforms")
        assertTrue(platforms.isNotEmpty())

        var verified = 0
        for (rawPlatform in platforms) {
            val platform = rawPlatform as? Map<*, *> ?: error("platform must be an object")
            val files = platform["files"] as? List<*> ?: error("platform has no files")
            assertTrue(files.isNotEmpty(), "platform declares no files")
            val declaredPaths = verifyEntries(root, files) { verified++ }
            val entrypoint = (platform["entrypoint"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
            assertTrue(entrypoint.isNotEmpty(), "platform declares no entrypoint")
            assertTrue(
                declaredPaths.contains(entrypoint.first()),
                "entrypoint '${entrypoint.first()}' is not declared in files",
            )

            assertFalse(platform.containsKey("agent"), "the proxy manifest must not declare a legacy agent block")
            assertFalse(platform.containsKey("agents"), "the proxy manifest must not declare release-keyed agents")
        }
        assertNotEquals(0, verified)
        assertTrue(verified >= 2, "expected the staged proxy package to declare its payload files")
    }

    private fun verifyEntries(
        root: Path,
        entries: List<*>,
        onVerified: () -> Unit,
    ): List<String> =
        entries.map { entry ->
            val map = entry as Map<*, *>
            val relative = map["path"] as? String ?: error("file entry has no path")
            assertTrue(!Path.of(relative).isAbsolute, "declared path must be relative: $relative")
            assertTrue(!relative.split('/').contains(".."), "declared path must not contain '..': $relative")
            val file = root.resolve(relative).normalize()
            assertTrue(file.startsWith(root), "declared path escapes the runtime root: $relative")
            assertTrue(Files.isRegularFile(file), "declared file is missing: $relative")
            assertEquals((map["size"] as? Number)?.toLong(), Files.size(file), "size mismatch for $relative")
            assertEquals(map["sha256"] as? String, sha256Hex(Files.readAllBytes(file)), "sha256 mismatch for $relative")
            onVerified()
            relative
        }

    private fun runtimeRoot(): Path {
        val resource = javaClass.getResource("/research-runtime/proxy-manifest.json")
        if (resource != null && resource.protocol == "file") {
            return Path.of(resource.toURI()).parent
        }
        return Path
            .of(System.getProperty("user.dir"))
            .resolve("build")
            .resolve("resources")
            .resolve("main")
            .resolve("research-runtime")
    }
}
