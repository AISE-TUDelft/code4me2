package me.code4me.services.agent

import com.intellij.ide.plugins.PluginDetailsService
import com.intellij.openapi.project.Project
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import me.code4me.research.proxy.ProcessProxyPreflight
import me.code4me.research.session.ParticipantStudyStateV1
import me.code4me.research.session.ResearchActivationResult
import me.code4me.research.session.ResearchSessionService
import me.code4me.research.session.StudyBlockReason
import me.code4me.services.app.AppService
import me.code4me.services.app.PreparedAcpRuntimeHandoff
import me.code4me.services.app.ProjectAcpPreparation
import me.code4me.services.app.getAppService
import me.code4me.services.project.ProjectTokenService
import me.code4me.services.project.getProjectTokenService
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.getAuthState
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path

/**
 * ISSUE-18: while a research study owns a project, the direct managed
 * "Code4Me Agent" entry must not be registered or offered; the research
 * activation entry is authoritative. A project without a study keeps the
 * ordinary managed-agent setup.
 *
 * The study gate reads only an already-created [ResearchSessionService], so the
 * tests mock the project's service lookup instead of starting the research
 * stack. Study preparation requires an authenticated account. No test touches the
 * developer's real `~/.jetbrains/acp.json`.
 */
class ParticipantAgentSetupServiceTest {
    @TempDir lateinit var workspace: Path
    private val bridge = mock<ManagedAuthBridge>()
    private val service = ParticipantAgentSetupService(bridge)

    @AfterEach
    fun tearDown() {
        service.dispose()
        unmockkAll()
    }

    @Test
    fun `a signed out account cannot prepare an existing study context`() {
        val project = studyProject()
        stubAuth()

        assertEquals(ParticipantSetupStep.SIGN_IN, service.prepare(project).step)
        verify(bridge, never()).register(project)
    }

    @Test
    fun `an active study redirects prepare to the research entry`() {
        val project = studyProject()

        val status = service.prepare(project)

        assertEquals(ParticipantSetupStep.STUDY_ACTIVE, status.step)
        assertNotEquals(ParticipantSetupStep.READY, status.step)
        assertTrue(status.message.contains("Code4Me Research Proxy"), status.message)
        assertTrue(status.message.contains("research activation"), status.message)
        assertFalse(status.message.contains("Code4Me Agent is ready"), status.message)
        assertFalse(status.canRepair)
        assertFalse(status.useLegacyAcpPreparation)
    }

    @Test
    fun `an active study also blocks the legacy fallback preparation`() {
        val project = studyProject()
        var fallbackRuns = 0
        val preparation =
            ProjectAcpPreparation {
                fallbackRuns++
                PreparedAcpRuntimeHandoff(
                    workspace = "/tmp/project",
                    handoffPath = Path.of("/tmp/project/.idea/code4me/acp-runtime.env"),
                    expiresInSeconds = 300,
                )
            }

        val status = service.prepareWithLegacyFallback(project, preparation)

        assertEquals(ParticipantSetupStep.STUDY_ACTIVE, status.step)
        assertEquals(0, fallbackRuns, "the legacy ACP handoff must not run during a study")
    }

    @Test
    fun `failed study bridge registration retries and recovers without direct setup`() {
        val project = studyProject()
        doThrow(IllegalStateException("temporary discovery write failure"))
            .doNothing().whenever(bridge).register(project)

        val failed = service.prepareWithLegacyFallback(project)
        service.onLogout()
        val recovered = service.prepareWithLegacyFallback(project)

        assertEquals(ParticipantSetupStep.CHECK_SERVER, failed.step)
        assertTrue(failed.message.contains("research authentication bridge"), failed.message)
        assertFalse(failed.useLegacyAcpPreparation)
        assertEquals(ParticipantSetupStep.STUDY_ACTIVE, recovered.step)
        verify(bridge).unregister(project)
        verify(bridge, times(2)).register(project)
    }

    @Test
    fun `study bridge waits for a canonical workspace then recovers`() {
        val project = studyProject(basePath = null)

        val unavailable = service.prepare(project)
        verify(bridge, never()).register(project)
        whenever(project.basePath).thenReturn(workspace.toString())
        val recovered = service.prepare(project)

        assertEquals(ParticipantSetupStep.CHECK_SERVER, unavailable.step)
        assertFalse(unavailable.useLegacyAcpPreparation)
        assertEquals(ParticipantSetupStep.STUDY_ACTIVE, recovered.step)
        verify(bridge).register(project)
    }

    @Test
    fun `a project without a research service keeps the ordinary setup path`() {
        val project = mock<Project>()
        whenever(project.getServiceIfCreated(ResearchSessionService::class.java)).thenReturn(null)
        whenever(project.name).thenReturn("Example Project")
        stubAuth()

        val status = service.prepare(project)

        assertNotEquals(ParticipantSetupStep.STUDY_ACTIVE, status.step)
        assertFalse(status.message.contains("research study is active"), status.message)
    }

    @Test
    fun `a research service without a study context keeps the ordinary setup path`() {
        val project = mock<Project>()
        val research = mock<ResearchSessionService>()
        whenever(research.hasStudyContext()).thenReturn(false)
        whenever(project.getServiceIfCreated(ResearchSessionService::class.java)).thenReturn(research)
        whenever(project.name).thenReturn("Example Project")
        stubAuth()

        val status = service.prepare(project)

        assertNotEquals(ParticipantSetupStep.STUDY_ACTIVE, status.step)
        verify(research, never()).hasStudyContext()
    }

    @Test
    fun `a failing research lookup is treated as no study context`() {
        val project = mock<Project>()
        whenever(project.getServiceIfCreated(ResearchSessionService::class.java))
            .thenThrow(IllegalStateException("research service unavailable"))
        whenever(project.name).thenReturn("Example Project")
        stubAuth()

        val status = service.prepare(project)

        assertNotEquals(ParticipantSetupStep.STUDY_ACTIVE, status.step)
    }

    /**
     * ISSUE-005 F2 repair: prove the legacy-fallback trio actually executes. With a
     * non-study project, an Unavailable install result, and the sandbox property
     * unset (so [localDevelopmentRuntime] yields nothing), [prepare] must flag
     * [useLegacyAcpPreparation], and [prepareWithLegacyFallback] must then really
     * invoke the injected [ProjectAcpPreparation] and resolve READY via the
     * development handoff — not merely reference the call sites. The installer is
     * constructor-mocked (narrowest seam: the real flag-setting branch still runs);
     * the handoff itself is a fake returning a well-formed result, which proves
     * invocation, not handoff internals.
     */
    @Test
    fun `an unavailable runtime outside the sandbox runs the legacy fallback and resolves ready`() {
        val sandboxBefore = System.getProperty("idea.plugin.in.sandbox.mode")
        System.clearProperty("idea.plugin.in.sandbox.mode")
        try {
            val project = mock<Project>()
            whenever(project.getServiceIfCreated(ResearchSessionService::class.java)).thenReturn(null)

            val auth = mockk<AuthSettings>()
            every { auth.isAuthenticated() } returns true
            mockkStatic("me.code4me.services.state.AuthStateKt")
            every { getAuthState() } returns auth

            val plugins = mockk<PluginDetailsService>()
            mockkObject(PluginDetailsService.Companion)
            every { PluginDetailsService.getInstance() } returns plugins
            every { plugins.findDetails(any()) } returns mockk()
            every { plugins.isDisabled(any()) } returns false

            val tokens = mock<ProjectTokenService>()
            whenever(tokens.isActivated()).thenReturn(true)
            whenever(tokens.hasProjectToken()).thenReturn(true)
            mockkStatic("me.code4me.services.project.ProjectTokenServiceKt")
            every { getProjectTokenService(any()) } returns tokens

            val app = mock<AppService>()
            whenever(app.checkManagedCapabilities()).thenReturn(Result.success(Unit))
            mockkStatic("me.code4me.services.app.AppServiceKt")
            every { getAppService() } returns app

            mockkConstructor(ManagedRuntimeInstaller::class)
            every { anyConstructed<ManagedRuntimeInstaller>().ensureInstalled(any<Boolean>()) } returns
                RuntimeInstallResult.Unavailable("No managed runtime for this platform in tests.")

            // NB: constructed AFTER mockkConstructor, so its installer is the mocked one
            // (the shared field instance was built before this test's mocks existed).
            val localService = ParticipantAgentSetupService()
            try {
                var fallbackRuns = 0
                val preparation =
                    ProjectAcpPreparation {
                        fallbackRuns++
                        PreparedAcpRuntimeHandoff(
                            workspace = "/tmp/project",
                            handoffPath = Path.of("/tmp/project/.idea/code4me/acp-runtime.env"),
                            expiresInSeconds = 300,
                        )
                    }

                val flagged = localService.prepare(project)

                assertTrue(
                    flagged.useLegacyAcpPreparation,
                    "Unavailable with no sandbox runtime must flag the legacy handoff",
                )

                val status = localService.prepareWithLegacyFallback(project, preparation)

                assertEquals(1, fallbackRuns, "the injected legacy ACP handoff must actually execute")
                assertEquals(ParticipantSetupStep.READY, status.step)
                assertTrue(status.message.contains("development ACP handoff"), status.message)
                assertFalse(status.canRepair)
            } finally {
                localService.dispose()
            }
        } finally {
            if (sandboxBefore != null) System.setProperty("idea.plugin.in.sandbox.mode", sandboxBefore)
        }
    }

    @Test
    fun `the managed entry is registered with the runtime's launch descriptor arguments`() {
        val project = ordinaryProject()
        val runtime = workspace.resolve("runtime")
        val executable = StandInExecutable.expectingArgs(
            runtime, "code4me2-agent", listOf("-I", "-B", "-m", "code4me2_agent", "--self-check"),
            """{"runtime_version":"9.9.9","status":"ok"}""",
        )
        Files.writeString(
            runtime.resolve(ManagedRuntimeInstaller.LAUNCH_DESCRIPTOR),
            """{"schema_version":1,"args":["-I","-B","-m","code4me2_agent"]}""",
        )
        val registered = mutableListOf<Triple<String, String, List<String>>>()
        val local = ParticipantAgentSetupService(bridge, readyInstaller(executable)) { command, bridgeDirectory, args ->
            registered += Triple(command, bridgeDirectory, args)
            Result.success(Unit)
        }
        try {
            val status = local.prepare(project)

            assertEquals(ParticipantSetupStep.READY, status.step, status.message)
            val entry = registered.single()
            assertEquals(executable.toString(), entry.first)
            assertEquals(listOf("-I", "-B", "-m", "code4me2_agent"), entry.third, "the entry launches exactly what the self-check ran")
            verify(bridge).register(project)
        } finally {
            local.dispose()
        }
    }

    @Test
    fun `an application control block in the self-check gives the clear message and no repair`() {
        val project = ordinaryProject()
        val executable = StandInExecutable.write(
            workspace.resolve("blocked-runtime"), "code4me2-agent",
            posix = """
                echo '{"code":"application_control_blocked","status":"failed"}'
                exit 1
            """,
            windows = """
                echo {"code":"application_control_blocked","status":"failed"}
                exit /b 1
            """,
        )
        var registrations = 0
        val local = ParticipantAgentSetupService(bridge, readyInstaller(executable)) { _, _, _ ->
            registrations++
            Result.success(Unit)
        }
        try {
            val status = local.prepare(project)

            assertEquals(ManagedRuntimeInstaller.APPLICATION_CONTROL_BLOCKED, status.message)
            assertFalse(status.canRepair, "Repair cannot lift an Application Control block")
            assertFalse(status.message.contains("Repair agent") || status.message.contains("Sign in again"), status.message)
            assertEquals(0, registrations)
        } finally {
            local.dispose()
        }
    }

    @Test
    fun `a Windows self-check that stayed slow asks to wait and prepare again first, then offers Repair`() {
        val project = ordinaryProject()
        val executable = workspace.resolve("slow-runtime").resolve("code4me2-agent")
        var registrations = 0
        val local =
            ParticipantAgentSetupService(
                bridge,
                readyInstaller(executable),
                selfCheck = { ManagedRuntimeInstaller.SELF_CHECK_SLOW_START },
            ) { _, _, _ ->
                registrations++
                Result.success(Unit)
            }
        try {
            val status = local.prepare(project)

            assertEquals(ParticipantSetupStep.PREPARE_AGENT, status.step)
            assertTrue(status.message.startsWith(ManagedRuntimeInstaller.SELF_CHECK_SLOW_START_ADVICE), status.message)
            assertTrue(status.message.contains("Use Repair agent only if that does not help"), status.message)
            assertTrue(
                status.message.indexOf("wait a minute") < status.message.indexOf("Repair agent"),
                "waiting comes first: ${status.message}",
            )
            assertTrue(status.canRepair, "Repair stays available after waiting did not help")
            assertEquals(0, registrations)
        } finally {
            local.dispose()
        }
    }

    @Test
    fun `a stopped self-check gives no repair advice`() {
        val project = ordinaryProject()
        val executable = workspace.resolve("stopped-runtime").resolve("code4me2-agent")
        val local =
            ParticipantAgentSetupService(bridge, readyInstaller(executable), selfCheck = { ManagedRuntimeInstaller.SELF_CHECK_CANCELLED }) { _, _, _ ->
                Result.success(Unit)
            }
        try {
            val status = local.prepare(project)

            assertEquals(ManagedRuntimeInstaller.SELF_CHECK_CANCELLED, status.message)
            assertFalse(status.canRepair)
        } finally {
            local.dispose()
        }
    }

    @Test
    fun `a study self-check that stayed slow on Prepare agent keeps its own advice`() {
        val project =
            studyProjectReactivating(
                ResearchActivationResult.Blocked(StudyBlockReason.PREPARATION_FAILED, ManagedRuntimeInstaller.SELF_CHECK_SLOW_START),
            )

        val status = service.prepare(project, reactivate = true)

        assertEquals(ParticipantSetupStep.PREPARE_AGENT, status.step)
        assertEquals(ManagedRuntimeInstaller.SELF_CHECK_SLOW_START, status.message)
    }

    @Test
    fun `a runtime that cannot be repaired is not reported as corrupted`() {
        val project = ordinaryProject()
        val installer = mockk<ManagedRuntimeInstaller>()
        every { installer.ensureInstalled(any<Boolean>()) } returns
            RuntimeInstallResult.Failed("Windows cannot start the Code4Me agent from this folder.", repairable = false)
        val local = ParticipantAgentSetupService(bridge, installer) { _, _, _ -> Result.success(Unit) }
        try {
            val status = local.prepare(project)

            assertEquals("Windows cannot start the Code4Me agent from this folder.", status.message)
            assertFalse(status.canRepair)
        } finally {
            local.dispose()
        }
    }

    @Test
    fun `a research proxy preflight timeout on Prepare agent asks to retry, not to sign in again`() {
        val detail =
            "${ProcessProxyPreflight.COULD_NOT_START}: it did not answer within 60 seconds. Details are in idea.log. " +
                "Choose Prepare agent to retry; if it keeps failing, contact the research team."
        val project = studyProjectReactivating(ResearchActivationResult.Blocked(StudyBlockReason.RUNTIME_UNAVAILABLE, detail))

        val status = service.prepare(project, reactivate = true)

        assertEquals(ParticipantSetupStep.PREPARE_AGENT, status.step)
        assertEquals(detail, status.message, "the preflight's own advice is not repeated or contradicted")
        assertFalse(status.message.contains("Sign in again"), status.message)
        verify(bridge, never()).register(project)
    }

    @Test
    fun `a runtime that could not start on Prepare agent gets retry advice instead of sign-in advice`() {
        val detail = "EXTRACTION_FAILED: the runtime cache could not be committed"
        val project = studyProjectReactivating(ResearchActivationResult.Blocked(StudyBlockReason.RUNTIME_UNAVAILABLE, detail))

        val status = service.prepare(project, reactivate = true)

        assertEquals(ParticipantSetupStep.PREPARE_AGENT, status.step)
        assertEquals("$detail Choose Prepare agent to retry, or contact study support.", status.message)
    }

    @Test
    fun `a revoked study on Prepare agent still asks to sign in again`() {
        val project = studyProjectReactivating(ResearchActivationResult.Blocked(StudyBlockReason.REVOKED, "revoked"))

        val status = service.prepare(project, reactivate = true)

        assertEquals(ParticipantSetupStep.CHECK_SERVER, status.step)
        assertTrue(status.message.contains("Sign in again"), status.message)
    }

    /** A study project whose (not collecting) research service answers Prepare agent with [result]. */
    private fun studyProjectReactivating(result: ResearchActivationResult): Project {
        val project = studyProject()
        val research = project.getServiceIfCreated(ResearchSessionService::class.java)!!
        whenever(research.state()).thenReturn(ParticipantStudyStateV1())
        whenever(research.reactivateFromServer()).thenReturn(result)
        return project
    }

    /** A non-study project whose sign-in, AI Assistant, project token and server checks all pass. */
    private fun ordinaryProject(): Project {
        val project = mock<Project>()
        whenever(project.getServiceIfCreated(ResearchSessionService::class.java)).thenReturn(null)
        whenever(project.name).thenReturn("Example Project")
        stubAuth(signedIn = true)
        val plugins = mockk<PluginDetailsService>()
        mockkObject(PluginDetailsService.Companion)
        every { PluginDetailsService.getInstance() } returns plugins
        every { plugins.findDetails(any()) } returns mockk()
        every { plugins.isDisabled(any()) } returns false
        val tokens = mock<ProjectTokenService>()
        whenever(tokens.isActivated()).thenReturn(true)
        whenever(tokens.hasProjectToken()).thenReturn(true)
        mockkStatic("me.code4me.services.project.ProjectTokenServiceKt")
        every { getProjectTokenService(any()) } returns tokens
        val app = mock<AppService>()
        whenever(app.checkManagedCapabilities()).thenReturn(Result.success(Unit))
        mockkStatic("me.code4me.services.app.AppServiceKt")
        every { getAppService() } returns app
        return project
    }

    private fun readyInstaller(executable: Path): ManagedRuntimeInstaller {
        val installer = mockk<ManagedRuntimeInstaller>()
        every { installer.ensureInstalled(any<Boolean>()) } returns
            RuntimeInstallResult.Ready(
                executable,
                RuntimeArtifact(
                    "code4me-agent", "9.9.9", ManagedRuntimeInstaller.platformId(), ManagedRuntimeInstaller.architectureId(),
                    "runtime.zip", "0".repeat(64), executable.fileName.toString(), "1",
                ),
            )
        return installer
    }

    private fun studyProject(basePath: String? = workspace.toString()): Project {
        stubAuth(signedIn = true)
        val project = mock<Project>()
        whenever(project.basePath).thenReturn(basePath)
        val research = mock<ResearchSessionService>()
        whenever(research.hasStudyContext()).thenReturn(true)
        whenever(project.getServiceIfCreated(ResearchSessionService::class.java)).thenReturn(research)
        return project
    }

    private fun stubAuth(signedIn: Boolean = false) {
        val auth = mockk<AuthSettings>()
        every { auth.isAuthenticated() } returns signedIn
        mockkStatic("me.code4me.services.state.AuthStateKt")
        every { getAuthState() } returns auth
    }
}

/**
 * ISSUE-18 developer boundary: `prepareDeveloperAgents` stays behind the
 * `code4me.developerAgents` system property and is never reachable from a
 * study-active participant surface.
 */
class DeveloperAgentGateTest {
    private val service = ParticipantAgentSetupService()

    @AfterEach
    fun tearDown() {
        service.dispose()
        System.clearProperty(ParticipantAgentSetupService.DEVELOPER_AGENTS_PROPERTY)
    }

    @Test
    fun `developer agents are a no-op while the gate is unset`() {
        System.clearProperty(ParticipantAgentSetupService.DEVELOPER_AGENTS_PROPERTY)
        var started = 0

        service.prepareDeveloperAgents(mock(), { started++ }, runAsync = { it() })

        assertEquals(0, started)
        assertFalse(developerAgentsEnabled())
    }

    @Test
    fun `developer agents run when the gate is set`() {
        System.setProperty(ParticipantAgentSetupService.DEVELOPER_AGENTS_PROPERTY, "true")
        var started = 0

        service.prepareDeveloperAgents(mock(), { started++ }, runAsync = { it() })

        assertEquals(1, started)
        assertTrue(developerAgentsEnabled())
    }

    @Test
    fun `a study-active participant surface never reaches developer agents`() {
        assertFalse(
            mayPrepareDeveloperAgents(
                ParticipantSetupStatus(
                    ParticipantSetupStep.STUDY_ACTIVE,
                    ParticipantAgentSetupService.STUDY_ACTIVE_MESSAGE,
                ),
            ),
        )
        assertTrue(mayPrepareDeveloperAgents(ParticipantSetupStatus(ParticipantSetupStep.READY, "ready")))
        assertTrue(mayPrepareDeveloperAgents(ParticipantSetupStatus(ParticipantSetupStep.SIGN_IN, "sign in")))
        assertTrue(mayPrepareDeveloperAgents(ParticipantSetupStatus(ParticipantSetupStep.PREPARE_AGENT, "prepare")))
        assertTrue(mayPrepareDeveloperAgents(ParticipantSetupStatus(ParticipantSetupStep.CHECK_SERVER, "check")))
    }
}
