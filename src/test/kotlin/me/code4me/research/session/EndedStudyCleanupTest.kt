package me.code4me.research.session

import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.State
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.JDOMUtil
import com.intellij.util.xmlb.XmlSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.code4me.research.actions.ResearchEnrollmentSettings
import me.code4me.research.bootstrap.EndedEnrollment
import me.code4me.research.bootstrap.EnrollmentDiscovery
import me.code4me.research.proxy.AcpHostRegistration
import me.code4me.services.agent.AcpRegistryWriter
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.nio.file.Path

class EndedStudyCleanupTest {
    private lateinit var registry: Path
    private lateinit var researchRoot: Path
    private val messages = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        val directory = Files.createTempDirectory("ended-study-cleanup")
        registry = directory.resolve("acp.json")
        researchRoot = Files.createDirectories(directory.resolve("research"))
    }

    @Test
    fun `the ended-study notice shows once across two projects, repeated reconciles and a restart`() {
        val notices = EndedStudyNotices()
        val discovery = EnrollmentDiscovery.Active("enrollment-2", listOf(EndedEnrollment("enrollment-1", "Study One")))
        registerEntry(ownEntryName("hash-1"), "enrollment-2")
        registerEntry(ownEntryName("hash-2"), "enrollment-2")
        registerEntry(AcpHostRegistration.contextEntryName("ctx-project-a"), "enrollment-1")
        val first = service(project("hash-1"), discovery, notices)
        val second = service(project("hash-2"), discovery, notices)

        first.reconcileFromServer()
        first.reconcileFromServer()
        // Another project of the ended study that was closed without teardown.
        registerEntry(AcpHostRegistration.contextEntryName("ctx-project-c"), "enrollment-1")
        second.reconcileFromServer()
        second.reconcileFromServer()

        assertEquals(listOf("The study “Study One” has ended; its agent was removed from AI Chat."), messages)
        assertEquals(setOf(ownEntryName("hash-1"), ownEntryName("hash-2")), servers().keys)

        // After a restart the persisted record still knows the enrollment, by a key that is not its id.
        val saved = JDOMUtil.write(XmlSerializer.serialize(notices.state))
        assertFalse(saved.contains("enrollment-1"), saved)
        val restarted =
            EndedStudyNotices().also {
                it.loadState(XmlSerializer.deserialize(JDOMUtil.load(saved), EndedStudyNoticeState::class.java))
            }
        registerEntry(AcpHostRegistration.contextEntryName("ctx-project-d"), "enrollment-1")
        service(project("hash-3"), discovery, restarted).reconcileFromServer()

        assertEquals(1, messages.size)
        assertEquals(setOf(ownEntryName("hash-1"), ownEntryName("hash-2")), servers().keys)
    }

    @Test
    fun `this project's own ended enrollment is announced once, and an old one nothing removed is not`() {
        val notices = EndedStudyNotices()
        val discovery =
            EnrollmentDiscovery.Terminal(
                "STUDY_STOPPED",
                listOf(EndedEnrollment("enrollment-1", "Study One"), EndedEnrollment("enrollment-0", "Old Study")),
            )
        val first = service(project("hash-1"), discovery, notices, hint("enrollment-1"))
        val second = service(project("hash-2"), discovery, notices, hint("enrollment-1"))

        assertTrue(first.reconcileFromServer() is ResearchReconciliationResult.Terminal)
        first.reconcileFromServer()
        second.reconcileFromServer()

        // Nothing confirmed a removal from AI Chat here, so the notice does not claim one.
        assertEquals(listOf("The study “Study One” has ended. Code4Me no longer collects data for it."), messages)
    }

    @Test
    fun `a notice that could not be shown is shown by a later reconciliation, once`() {
        val notices = EndedStudyNotices()
        val discovery = EnrollmentDiscovery.Terminal("STUDY_STOPPED", listOf(EndedEnrollment("enrollment-1", "Study One")))
        var failing = true
        val announce: (String) -> Unit = { message ->
            if (failing) throw IllegalStateException("the notification group is not registered yet")
            messages += message
        }

        service(project("hash-1"), discovery, notices, hint("enrollment-1"), announce = announce).reconcileFromServer()
        assertEquals(emptyList<String>(), messages)

        failing = false
        service(project("hash-2"), discovery, notices, hint("enrollment-1"), announce = announce).reconcileFromServer()
        service(project("hash-3"), discovery, notices, hint("enrollment-1"), announce = announce).reconcileFromServer()

        assertEquals(listOf("The study “Study One” has ended. Code4Me no longer collects data for it."), messages)
    }

    @Test
    fun `a claim and a release mark the notice record modified, so the platform saves it`() {
        val notices = EndedStudyNotices()
        val start = notices.state.modificationCount

        assertTrue(notices.claim("enrollment-1"))
        val claimed = notices.state.modificationCount
        assertTrue(claimed > start, "an in-place change of the set must still be saved")

        assertFalse(notices.claim("enrollment-1"))
        assertEquals(claimed, notices.state.modificationCount, "a repeated claim changes nothing")

        notices.release("enrollment-1")
        val released = notices.state.modificationCount
        assertTrue(released > claimed)
        notices.release("enrollment-1")
        assertEquals(released, notices.state.modificationCount, "releasing what is not claimed changes nothing")
        assertTrue(notices.claim("enrollment-1"), "a released claim can be claimed again")
    }

    @Test
    fun `the notice record stays on this machine`() {
        val storage = EndedStudyNotices::class.java.getAnnotation(State::class.java).storages.single()

        assertEquals(RoamingType.DISABLED, storage.roamingType, "Settings Sync must not carry it to another machine")
    }

    @Test
    fun `the sweep never runs on the reconciling thread nor without a decided membership`() {
        val queued = mutableListOf<() -> Unit>()
        val stale = AcpHostRegistration.contextEntryName("ctx-project-a")
        registerEntry(stale, "enrollment-1")
        val discovery = EnrollmentDiscovery.Active("enrollment-2", listOf(EndedEnrollment("enrollment-1")))

        service(project("hash-1"), EnrollmentDiscovery.Unavailable("down"), EndedStudyNotices(), runInBackground = { queued += it })
            .reconcileFromServer()
        assertEquals(0, queued.size)

        service(project("hash-1"), discovery, EndedStudyNotices(), runInBackground = { queued += it }).reconcileFromServer()
        assertTrue(stale in servers().keys, "nothing is removed on the reconciling thread")

        queued.single()()
        assertFalse(stale in servers().keys)
        assertEquals(listOf("A study you took part in has ended; its agent was removed from AI Chat."), messages)
    }

    @Test
    fun `the notice escapes the study name and folds several studies into one`() {
        assertEquals(null, endedStudyNotice(emptyList(), removedFromAiChat = true))
        assertEquals(
            "The study “&lt;b&gt;Study&lt;/b&gt;” has ended; its agent was removed from AI Chat.",
            endedStudyNotice(listOf(EndedEnrollment("e", "<b>Study</b>")), removedFromAiChat = true),
        )
        assertEquals(
            "2 studies you took part in have ended; their agents were removed from AI Chat.",
            endedStudyNotice(listOf(EndedEnrollment("e1", "One"), EndedEnrollment("e2")), removedFromAiChat = true),
        )
    }

    @Test
    fun `without a confirmed removal the notice only says the study ended`() {
        assertEquals(null, endedStudyNotice(emptyList(), removedFromAiChat = false))
        assertEquals(
            "The study “&lt;b&gt;Study&lt;/b&gt;” has ended. Code4Me no longer collects data for it.",
            endedStudyNotice(listOf(EndedEnrollment("e", "<b>Study</b>")), removedFromAiChat = false),
        )
        assertEquals(
            "A study you took part in has ended. Code4Me no longer collects data for it.",
            endedStudyNotice(listOf(EndedEnrollment("e")), removedFromAiChat = false),
        )
        assertEquals(
            "2 studies you took part in have ended. Code4Me no longer collects data for them.",
            endedStudyNotice(listOf(EndedEnrollment("e1", "One"), EndedEnrollment("e2")), removedFromAiChat = false),
        )
    }

    private fun registerEntry(
        name: String,
        enrollmentId: String,
    ) {
        val capabilityFile = researchRoot.resolve("capability-${name.substringAfterLast(' ')}.txt")
        Files.writeString(capabilityFile, "live-capability")
        assertTrue(
            AcpRegistryWriter(registry)
                .registerProxyEntry(
                    name,
                    "/proxy",
                    listOf(AcpHostRegistration.CAPABILITY_FILE_FLAG, capabilityFile.toString(), AcpHostRegistration.AGENT_CMD_FLAG, "agent"),
                    mapOf(
                        AcpHostRegistration.PROXY_MARKER_ENV_VAR to "digest",
                        AcpHostRegistration.ENROLLMENT_ID_ENV_VAR to enrollmentId,
                        AcpHostRegistration.CAPABILITY_ENV_VAR to "live-capability",
                    ),
                ).isSuccess,
        )
    }

    private fun service(
        project: Project,
        discovery: EnrollmentDiscovery,
        notices: EndedStudyNotices,
        settings: ResearchEnrollmentSettings = ResearchEnrollmentSettings(),
        runInBackground: (() -> Unit) -> Unit = { it() },
        announce: (String) -> Unit = { messages += it },
    ): ResearchSessionService {
        val manager = mock<ResearchSessionManager>()
        whenever(manager.activate(any(), any(), any())).thenReturn(
            ResearchActivationResult.Activated("session", resumedExistingSession = false, manifestDigest = "digest"),
        )
        return ResearchSessionService(
            project,
            discoveryOverride = { discovery },
            managerFactoryOverride = { manager },
            enrollmentSettingsOverride = settings,
            endedStudyCleanup =
                EndedStudyCleanup(
                    registryPath = { registry },
                    researchRoot = { researchRoot },
                    notices = { notices },
                    announce = announce,
                    runInBackground = runInBackground,
                ),
        )
    }

    private fun project(locationHash: String): Project = mock<Project>().also { whenever(it.locationHash).thenReturn(locationHash) }

    private fun hint(enrollmentId: String) = ResearchEnrollmentSettings().also { it.setEnrollmentId(enrollmentId) }

    private fun ownEntryName(locationHash: String) =
        AcpHostRegistration.contextEntryName(ResearchSessionManager.opaqueContextId(locationHash))

    private fun servers() = Json.parseToJsonElement(Files.readString(registry)).jsonObject.getValue("agent_servers").jsonObject
}
