package me.code4me.research.status

import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import me.code4me.research.session.InferenceBudgetState
import me.code4me.research.session.ParticipantStudyStateV1
import me.code4me.research.session.SpoolDeliveryState
import me.code4me.research.session.StudyBlockReason
import me.code4me.research.session.StudyComponentState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

// --------------------------------------------------------------------------
// ParticipantStatusPresentationTest.kt
// --------------------------------------------------------------------------

/**
 * Pure-JVM tests for the participant status presentation (Issue 10).
 *
 * They pin the mapping from [ParticipantStudyStateV1] to the participant-visible
 * status view and, critically, assert that no study internal (enrollment/study
 * ids, manifest digest) or synthetic canary can leak through the
 * status surface.
 */
class ParticipantStatusPresentationTest {
    private fun state(
        blockReason: StudyBlockReason? = null,
        consent: StudyComponentState = StudyComponentState.AVAILABLE,
        compatibility: StudyComponentState = StudyComponentState.AVAILABLE,
        session: StudyComponentState = StudyComponentState.AVAILABLE,
        manifestDigest: String? = "sha256:" + "a".repeat(64),
        delivery: SpoolDeliveryState = SpoolDeliveryState.UNAVAILABLE,
    ): ParticipantStudyStateV1 =
        ParticipantStudyStateV1(
            consentState = consent,
            compatibilityState = compatibility,
            sessionState = session,
            manifestDigest = manifestDigest,
            blockReason = blockReason,
            deliveryState = delivery,
        )

    @Test
    fun `active study reports collecting without an action`() {
        val view = ParticipantStatusPresentation.of(state())

        assertEquals(ParticipantStatusPresentation.ACTIVE_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.OK, view.severity)
        assertTrue(view.isCollecting)
        assertNull(view.actionHint)
        assertNull(view.reasonCode)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view))
    }

    @Test
    fun `inactive study is informational and never notifies`() {
        val view =
            ParticipantStatusPresentation.of(
                state(session = StudyComponentState.UNAVAILABLE, manifestDigest = null),
            )

        assertEquals(ParticipantStatusPresentation.INACTIVE_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.INFO, view.severity)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view))
        // Joining happens on the website now; the "Code4Me research settings" page no longer exists.
        assertTrue(view.actionHint?.contains("Code4Me website") == true)
    }

    /**
     * R1: a hint must say what to do in a place that exists. The Code4Me research settings page is
     * gone; joining, rejoining and consent are on the Code4Me website, and Prepare agent is on the
     * Settings > Tools > Code4Me V2 page. No setting takes an agent path any more.
     */
    @Test
    fun `every hint points to a place that exists`() {
        val views =
            StudyBlockReason.entries.map { ParticipantStatusPresentation.of(state(blockReason = it)) } +
                ParticipantStatusPresentation.of(state(consent = StudyComponentState.PAUSED)) +
                ParticipantStatusPresentation.of(state(session = StudyComponentState.UNAVAILABLE, manifestDigest = null))
        views.forEach { view ->
            assertFalse(view.actionHint.orEmpty().contains("research settings"), "${view.reasonCode}: ${view.actionHint}")
            assertFalse(view.actionHint.orEmpty().contains("set its path"), "${view.reasonCode}: ${view.actionHint}")
        }
        assertEquals(
            "Install the agent this study requires, then choose Prepare agent in Settings > Tools > Code4Me V2.",
            ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.AGENT_NOT_FOUND)).actionHint,
        )
        val ended = ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.SESSION_ENDED)).actionHint.orEmpty()
        assertTrue(ended.contains("Prepare agent in Settings > Tools > Code4Me V2") && ended.contains("Code4Me website"), ended)
        val consent = ParticipantStatusPresentation.of(state(consent = StudyComponentState.PAUSED)).actionHint.orEmpty()
        assertTrue(consent.startsWith("Resume the study consent on the Code4Me website"), consent)
    }

    @Test
    fun `enrolled study awaiting first IDE activity is ready rather than unenrolled`() {
        val view = ParticipantStatusPresentation.of(state(session = StudyComponentState.UNAVAILABLE))

        assertEquals(ParticipantStatusPresentation.READY_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.INFO, view.severity)
        assertFalse(view.isCollecting)
        assertTrue(view.actionHint?.contains("open, edit, or save") == true)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view))
    }

    
    @Test
    fun `revoked studies are terminal blocks`() {
        for (reason in listOf(StudyBlockReason.REVOKED)) {
            val view = ParticipantStatusPresentation.of(state(blockReason = reason))

            assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, view.headline)
            assertEquals(ParticipantStatusSeverity.ERROR, view.severity)
            assertEquals(reason.value, view.reasonCode)
            assertTrue(ParticipantStatusPresentation.shouldNotify(view))
        }
    }

    @Test
    fun `manifest expiry and incompatibility are actionable blocks`() {
        val expired =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.MANIFEST_EXPIRED),
            )
        assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, expired.headline)
        assertEquals(ParticipantStatusSeverity.WARNING, expired.severity)
        assertTrue(expired.actionHint?.contains("Reconnect") == true)

        val incompatible =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.INCOMPATIBLE_ENVIRONMENT),
            )
        assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, incompatible.headline)
        assertEquals(StudyBlockReason.INCOMPATIBLE_ENVIRONMENT.value, incompatible.reasonCode)
        assertTrue(incompatible.actionHint?.contains("Update") == true)

        val invalid =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.MANIFEST_INVALID),
            )
        assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, invalid.headline)
        assertEquals(ParticipantStatusSeverity.ERROR, invalid.severity)
    }

    @Test
    fun `a missing study policy is an actionable configuration block`() {
        val view =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.POLICY_INVALID),
            )

        assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.ERROR, view.severity)
        assertEquals(StudyBlockReason.POLICY_INVALID.value, view.reasonCode)
        assertTrue(ParticipantStatusPresentation.shouldNotify(view))
        assertTrue(view.actionHint?.contains("session policy") == true, view.actionHint)
    }

    @Test
    fun `transport failure with a held manifest is recovering`() {
        val view =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.TRANSPORT_FAILED),
            )

        assertEquals(ParticipantStatusPresentation.RECOVERING_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.WARNING, view.severity)
        assertTrue(ParticipantStatusPresentation.shouldNotify(view))
    }

    @Test
    fun `transport failure without a manifest is a failure`() {
        val view =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.TRANSPORT_FAILED, manifestDigest = null),
            )

        assertEquals(ParticipantStatusPresentation.FAILED_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.WARNING, view.severity)
    }

    @Test
    fun `runtime unavailable and unknown are failures`() {
        assertEquals(
            ParticipantStatusPresentation.FAILED_HEADLINE,
            ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.RUNTIME_UNAVAILABLE)).headline,
        )
        assertEquals(
            ParticipantStatusSeverity.ERROR,
            ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.UNKNOWN)).severity,
        )
    }

    @Test
    fun `component states without a block reason are mapped explicitly`() {
        assertEquals(
            ParticipantStatusPresentation.BLOCKED_HEADLINE,
            ParticipantStatusPresentation.of(state(compatibility = StudyComponentState.BLOCKED)).headline,
        )
        assertEquals(
            ParticipantStatusPresentation.FAILED_HEADLINE,
            ParticipantStatusPresentation.of(state(session = StudyComponentState.FAILED)).headline,
        )
        assertEquals(
            ParticipantStatusPresentation.PAUSED_HEADLINE,
            ParticipantStatusPresentation.of(state(session = StudyComponentState.PAUSED)).headline,
        )
    }

    @Test
    fun `session ended is informational`() {
        val view =
            ParticipantStatusPresentation.of(
                state(blockReason = StudyBlockReason.SESSION_ENDED),
            )

        assertEquals(ParticipantStatusPresentation.INACTIVE_HEADLINE, view.headline)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view))
    }

    @Test
    fun `a pending rotation and an operator pause are informational and never nag`() {
        val reconnecting = ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.SESSION_ROTATING))
        assertEquals(ParticipantStatusPresentation.RECONNECTING_HEADLINE, reconnecting.headline)
        assertEquals("SESSION_ROTATING", reconnecting.reasonCode)
        assertFalse(ParticipantStatusPresentation.shouldNotify(reconnecting), "the participant does nothing")
        assertTrue(reconnecting.tooltip.contains("reconnecting"), reconnecting.tooltip)

        val paused = ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.KILL_SWITCH_ENGAGED))
        assertEquals(ParticipantStatusPresentation.PAUSED_BY_TEAM_HEADLINE, paused.headline)
        assertEquals("KILL_SWITCH_ENGAGED", paused.reasonCode)
        assertFalse(ParticipantStatusPresentation.shouldNotify(paused))
        assertTrue(paused.tooltip.contains("resumes automatically"), paused.tooltip)
    }

    @Test
    fun `a required sign-in and a missing or outdated AI Assistant are actionable blocks naming the fix`() {
        val signIn = ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.AUTHENTICATION_REQUIRED))
        assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, signIn.headline)
        assertEquals("Sign in again to continue the study.", signIn.actionHint)
        assertTrue(ParticipantStatusPresentation.shouldNotify(signIn))

        listOf(StudyBlockReason.AI_ASSISTANT_MISSING, StudyBlockReason.AI_ASSISTANT_OUTDATED).forEach { reason ->
            val view = ParticipantStatusPresentation.of(state(blockReason = reason))
            assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, view.headline, reason.name)
            assertEquals(reason.value, view.reasonCode)
            assertTrue(view.actionHint!!.contains("262.8665.344"), "$reason names the minimum version: ${view.actionHint}")
            assertTrue(ParticipantStatusPresentation.shouldNotify(view), "$reason needs the participant")
        }
    }

    /**
     * Issue 25: once the server refused the stored login, the status bar itself says what to do, within
     * one refresh, whatever the study was showing that signing in again can lift; collection may still
     * be running on the held capability, which the hint does not deny.
     */
    @Test
    fun `an expired login asks the participant to sign in again in the status bar itself`() {
        val liftedBySignIn =
            listOf(
                state(),
                state(session = StudyComponentState.UNAVAILABLE),
                state(blockReason = StudyBlockReason.SESSION_ROTATING),
                state(blockReason = StudyBlockReason.AUTHENTICATION_REQUIRED),
                state(delivery = SpoolDeliveryState.RECOVERING),
            )
        liftedBySignIn.forEach { shown ->
            val view = ParticipantStatusPresentation.of(shown, loginExpired = true)

            assertEquals("Research: sign in again", view.headline, shown.toString())
            assertEquals(ParticipantStatusSeverity.WARNING, view.severity)
            assertEquals("AUTHENTICATION_REQUIRED", view.reasonCode)
            assertEquals(
                "Your Code4Me login has expired. Sign in again in Settings > Tools > Code4Me V2; " +
                    "what was recorded on this computer is kept.",
                view.actionHint,
            )
            assertEquals(
                "Code4Me research is waiting for you to sign in again. Reason code: AUTHENTICATION_REQUIRED. " +
                    "Your Code4Me login has expired. Sign in again in Settings > Tools > Code4Me V2; " +
                    "what was recorded on this computer is kept.",
                view.tooltip,
            )
            assertTrue(ParticipantStatusPresentation.shouldNotify(view))
        }
    }

    /**
     * Issue 26 item 7: a signed-in non-participant (no study context) whose login expired keeps the
     * status-bar text, but gets no editor banner: the banner is for participants.
     */
    @Test
    fun `an expired login of a non-participant shows in the status bar only, never as an editor banner`() {
        val view =
            ParticipantStatusPresentation.of(state(session = StudyComponentState.UNAVAILABLE, manifestDigest = null), loginExpired = true)

        assertEquals("Research: sign in again", view.headline)
        assertEquals("AUTHENTICATION_REQUIRED", view.reasonCode)
        assertTrue(view.tooltip.contains("Sign in again in Settings > Tools > Code4Me V2"), view.tooltip)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view), "a banner on every file of a non-participant")
    }

    /**
     * Issue 27 item 6 (Opus M1): a participant whose IDE starts with an expired login has no study
     * context yet (research does not start while the login is expired), but this computer knows the
     * enrollment: the banner is shown. Without either, the editor gets no banner (above).
     */
    @Test
    fun `a participant known on this computer gets the banner even before the study context exists`() {
        val beforeActivation = state(session = StudyComponentState.UNAVAILABLE, manifestDigest = null)

        val view = ParticipantStatusPresentation.of(beforeActivation, loginExpired = true, enrolledOnThisComputer = true)

        assertEquals("Research: sign in again", view.headline)
        assertEquals(ParticipantStatusSeverity.WARNING, view.severity)
        assertTrue(ParticipantStatusPresentation.shouldNotify(view))
    }

    /**
     * Issue 28 item 4 (Gemini L2): the project's enrollment settings are read only when they can matter, an
     * expired login without a live study context; the status bar refreshes every 5 s on the UI thread.
     */
    @Test
    fun `the enrollment hint is read only for an expired login without a study context`() {
        var reads = 0
        val enrolled = { reads++; true }
        val withoutContext = state(session = StudyComponentState.UNAVAILABLE, manifestDigest = null)

        ParticipantStatusSupport.viewOf(state(), loginExpired = false, enrolledOnThisComputer = enrolled)
        ParticipantStatusSupport.viewOf(withoutContext, loginExpired = false, enrolledOnThisComputer = enrolled)
        ParticipantStatusSupport.viewOf(state(), loginExpired = true, enrolledOnThisComputer = enrolled)
        assertEquals(0, reads, "read while it could not matter")

        val view = ParticipantStatusSupport.viewOf(withoutContext, loginExpired = true, enrolledOnThisComputer = enrolled)
        assertEquals(1, reads)
        assertTrue(ParticipantStatusPresentation.shouldNotify(view))
    }

    @Test
    fun `a valid login shows the study as before, and an expired one never hides what signing in cannot lift`() {
        assertEquals(ParticipantStatusPresentation.of(state()), ParticipantStatusPresentation.of(state(), loginExpired = false))
        val notLiftedBySignIn =
            listOf(
                state(blockReason = StudyBlockReason.REVOKED),
                state(blockReason = StudyBlockReason.CONSENT_REQUIRED),
                state(blockReason = StudyBlockReason.KILL_SWITCH_ENGAGED),
                state(blockReason = StudyBlockReason.AI_ASSISTANT_MISSING),
                state(delivery = SpoolDeliveryState.REVOKED),
                state(consent = StudyComponentState.PAUSED),
                state(compatibility = StudyComponentState.BLOCKED),
            )
        notLiftedBySignIn.forEach { shown ->
            assertEquals(ParticipantStatusPresentation.of(shown), ParticipantStatusPresentation.of(shown, loginExpired = true), shown.toString())
        }
    }

    @Test
    fun `status view never leaks study internals or canaries`() {
        val canaries =
            listOf(
                "CANARY_ENROLLMENT",
                "CANARY_STUDY",
                "CANARY_MANIFEST_DIGEST",
                "/Users/participant/secret-project",
                "CANARY_PROFILE",
                "CANARY_PROFILE_DIGEST",
            )
        val state =
            ParticipantStudyStateV1(
                enrollmentId = canaries[0],
                studyId = canaries[1],
                assignmentId = canaries[2],
                agentProfileId = canaries[4],
                profileDigest = canaries[5],
                consentState = StudyComponentState.BLOCKED,
                compatibilityState = StudyComponentState.BLOCKED,
                sessionState = StudyComponentState.BLOCKED,
                manifestDigest = canaries[2],
                manifestExpiry = "2026-01-01T00:00:00Z",
                blockReason = StudyBlockReason.MANIFEST_INVALID,
                blockReasonDetail = canaries[3],
            )

        val view = ParticipantStatusPresentation.of(state)
        val rendered = "${view.headline}\n${view.tooltip}\n${view.actionHint}"

        canaries.forEach { canary ->
            assertFalse(rendered.contains(canary), "status surface leaked $canary")
        }
        assertTrue(view.tooltip.contains(StudyBlockReason.MANIFEST_INVALID.value))
    }

    @Test
    fun `unavailable fallback is informational and safe`() {
        val view = ParticipantStatusPresentation.unavailable()

        assertEquals(ParticipantStatusPresentation.UNAVAILABLE_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.INFO, view.severity)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view))
    }

    @Test
    fun `spool delivery posture is surfaced without study internals`() {
        val recovering = ParticipantStatusPresentation.of(state(delivery = SpoolDeliveryState.RECOVERING))
        assertEquals(ParticipantStatusPresentation.RECOVERING_HEADLINE, recovering.headline)
        assertEquals(ParticipantStatusSeverity.WARNING, recovering.severity)
        assertEquals(SpoolDeliveryState.RECOVERING.value, recovering.reasonCode)

        val full = ParticipantStatusPresentation.of(state(delivery = SpoolDeliveryState.SPOOL_FULL))
        assertEquals(ParticipantStatusPresentation.RECOVERING_HEADLINE, full.headline)
        assertEquals(SpoolDeliveryState.SPOOL_FULL.value, full.reasonCode)

        val revoked = ParticipantStatusPresentation.of(state(delivery = SpoolDeliveryState.REVOKED))
        assertEquals(ParticipantStatusPresentation.BLOCKED_HEADLINE, revoked.headline)
        assertEquals(ParticipantStatusSeverity.ERROR, revoked.severity)
    }

    @Test
    fun `only warning and error severities notify`() {
        for (severity in ParticipantStatusSeverity.entries) {
            val view = ParticipantStatusView("h", "t", severity)
            assertEquals(
                severity == ParticipantStatusSeverity.WARNING || severity == ParticipantStatusSeverity.ERROR,
                ParticipantStatusPresentation.shouldNotify(view),
                "unexpected notify decision for $severity",
            )
        }
    }

    // ------------------------------------------------------------------
    // Advisory AI budget (participant budgets): never a block
    // ------------------------------------------------------------------

    private fun budget(
        exhausted: Boolean,
        fractionUsed: Double,
    ): InferenceBudgetState {
        val limit = 5_000_000L
        val consumed = (fractionUsed * limit).toLong()
        return InferenceBudgetState(
            limitMicroUsd = limit,
            consumedMicroUsd = consumed,
            reservedMicroUsd = 0L,
            remainingMicroUsd = (limit - consumed).coerceAtLeast(0L),
            fractionUsed = fractionUsed,
            warningFraction = 0.8,
            warning = exhausted || fractionUsed >= 0.8,
            exhausted = exhausted,
            exhaustedAt = if (exhausted) "2026-01-01T00:20:00Z" else null,
            asOf = "2026-01-01T00:30:00Z",
        )
    }

    private fun rendered(view: ParticipantStatusView): String = "${view.headline}\n${view.tooltip}\n${view.actionHint}"

    /** A collecting, launchable state (the shared fixture carries no expiry) holding [budget]. */
    private fun activeWithBudget(budget: InferenceBudgetState): ParticipantStudyStateV1 =
        state().copy(manifestExpiry = "2026-01-01T01:00:00Z", inferenceBudget = budget)

    /**
     * Review M3(a)/L4: research events lost on this computer were counted but shown nowhere. A
     * positive count is one short sentence in the tooltip; zero and unknown show nothing (unknown
     * is never shown as a number); the headline and severity do not change.
     */
    @Test
    fun `a positive local loss is one short tooltip sentence, and zero or unknown show nothing`() {
        val quiet = ParticipantStatusPresentation.of(state())
        for (lost in listOf(null, 0)) {
            val view = ParticipantStatusPresentation.of(state().copy(droppedTelemetryCount = lost))
            assertNull(ParticipantStatusPresentation.lossNotice(state().copy(droppedTelemetryCount = lost)), "$lost")
            assertEquals(quiet, view, "nothing is shown for $lost")
            assertFalse(view.tooltip.contains("could not be saved"), view.tooltip)
        }

        val one = ParticipantStatusPresentation.of(state().copy(droppedTelemetryCount = 1))
        val many = ParticipantStatusPresentation.of(state().copy(droppedTelemetryCount = 12))

        assertTrue(one.tooltip.endsWith(" 1 research event could not be saved on this computer; please tell the research team."), one.tooltip)
        assertTrue(many.tooltip.contains("12 research events could not be saved on this computer"), many.tooltip)
        assertTrue(many.tooltip.contains("tell the research team"), many.tooltip)
        assertEquals(quiet.headline, many.headline)
        assertEquals(quiet.severity, many.severity)
        assertFalse(ParticipantStatusPresentation.shouldNotify(many), "information only: no editor banner")
        // A blocked study still shows its own tooltip first, then the loss.
        val blocked = ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.REVOKED).copy(droppedTelemetryCount = 2))
        assertTrue(blocked.tooltip.contains(StudyBlockReason.REVOKED.value), blocked.tooltip)
        assertTrue(blocked.tooltip.endsWith("2 research events could not be saved on this computer; please tell the research team."), blocked.tooltip)
    }

    @Test
    fun `an exhausted AI budget warns with a banner but never blocks`() {
        val state = activeWithBudget(budget(exhausted = true, fractionUsed = 1.0))

        val view = ParticipantStatusPresentation.of(state)

        assertEquals(ParticipantStatusPresentation.BUDGET_EXHAUSTED_HEADLINE, view.headline)
        assertEquals(ParticipantStatusSeverity.WARNING, view.severity)
        assertEquals(ParticipantStatusPresentation.BUDGET_EXHAUSTED_CODE, view.reasonCode)
        assertTrue(ParticipantStatusPresentation.shouldNotify(view), "an exhausted budget shows the editor banner")
        assertTrue(view.actionHint?.contains("tops up") == true, view.actionHint)
        assertTrue(view.actionHint?.contains("research collection continues") == true, view.actionHint)
        assertTrue(view.tooltip.contains("active"), view.tooltip)
        // Advisory only: the state itself still collects and may launch.
        assertNull(state.blockReason)
        assertTrue(state.isCollecting)
        assertTrue(state.canLaunch)
        // Never an amount, only the posture.
        val text = rendered(view)
        assertFalse(text.contains("5000000"), text)
        assertFalse(text.contains("micro"), text)
        assertFalse(text.contains("$"), text)
    }

    @Test
    fun `a nearly used up AI budget is status-bar information with the percentage only`() {
        val state = activeWithBudget(budget(exhausted = false, fractionUsed = 0.85))

        val view = ParticipantStatusPresentation.of(state)

        assertEquals(ParticipantStatusPresentation.budgetWarningHeadline(85), view.headline)
        assertTrue(view.headline.contains("85%"), view.headline)
        assertEquals(ParticipantStatusSeverity.INFO, view.severity)
        assertEquals(ParticipantStatusPresentation.BUDGET_WARNING_CODE, view.reasonCode)
        assertFalse(ParticipantStatusPresentation.shouldNotify(view), "a budget warning never nags in the editor")
        assertTrue(state.isCollecting)
        assertTrue(state.canLaunch)
        val text = rendered(view)
        assertFalse(text.contains("4250000"), text)
        assertFalse(text.contains("micro"), text)
        assertFalse(text.contains("$"), text)

        // Below the warning threshold the budget is invisible.
        val quiet = ParticipantStatusPresentation.of(state().copy(inferenceBudget = budget(exhausted = false, fractionUsed = 0.5)))
        assertEquals(ParticipantStatusPresentation.ACTIVE_HEADLINE, quiet.headline)
        assertEquals(ParticipantStatusSeverity.OK, quiet.severity)
        assertNull(quiet.reasonCode)
    }

    @Test
    fun `typed blocks and delivery problems outrank the AI budget`() {
        val exhausted = budget(exhausted = true, fractionUsed = 1.0)

        assertEquals(
            ParticipantStatusPresentation.BLOCKED_HEADLINE,
            ParticipantStatusPresentation.of(state(blockReason = StudyBlockReason.REVOKED).copy(inferenceBudget = exhausted)).headline,
        )
        assertEquals(
            ParticipantStatusPresentation.PAUSED_HEADLINE,
            ParticipantStatusPresentation.of(state(consent = StudyComponentState.PAUSED).copy(inferenceBudget = exhausted)).headline,
        )
        assertEquals(
            ParticipantStatusPresentation.RECOVERING_HEADLINE,
            ParticipantStatusPresentation.of(state(delivery = SpoolDeliveryState.RECOVERING).copy(inferenceBudget = exhausted)).headline,
        )
        // A warning-level budget is only shown while collecting; an enrolled
        // context awaiting its first IDE activity reads as ready.
        assertEquals(
            ParticipantStatusPresentation.READY_HEADLINE,
            ParticipantStatusPresentation
                .of(state(session = StudyComponentState.UNAVAILABLE).copy(inferenceBudget = budget(exhausted = false, fractionUsed = 0.9)))
                .headline,
        )
    }
}

// --------------------------------------------------------------------------
// ResearchStatusRegistrationTest.kt
// --------------------------------------------------------------------------

/**
 * Guards the plugin descriptor wiring for the participant status surface (Issue 10).
 *
 * The descriptor is read from the project tree rather than the test classpath
 * because every IntelliJ distribution jar also ships a `META-INF/plugin.xml`.
 */
class ResearchStatusRegistrationTest {
    private fun pluginXml(): String {
        val candidates =
            listOf(
                Path.of("src/main/resources/META-INF/plugin.xml"),
                Path.of("build/resources/main/META-INF/plugin.xml"),
            )
        val path =
            candidates.firstOrNull { Files.exists(it) }
                ?: error("Could not locate plugin.xml from ${Path.of("").toAbsolutePath()}")
        return Files.readString(path)
    }

    @Test
    fun `status bar widget factory is registered`() {
        val xml = pluginXml()
        assertTrue(
            Regex(
                "<statusBarWidgetFactory[^>]*id=\"me\\.code4me\\.research\\.status\"[^>]*" +
                    "implementation=\"me\\.code4me\\.research\\.status\\.ResearchStatusBarWidgetFactory\"",
            ).containsMatchIn(xml),
            "ResearchStatusBarWidgetFactory must be registered as a statusBarWidgetFactory",
        )
    }

    @Test
    fun `editor notification provider is registered`() {
        val xml = pluginXml()
        assertTrue(
            Regex(
                "<editorNotificationProvider[^>]*" +
                    "implementation=\"me\\.code4me\\.research\\.status\\.ResearchEditorNotificationProvider\"",
            ).containsMatchIn(xml),
            "ResearchEditorNotificationProvider must be registered as an editorNotificationProvider",
        )
    }
}

// --------------------------------------------------------------------------
// ResearchStatusSurfaceTest.kt
// --------------------------------------------------------------------------

/**
 * Light-platform test for the participant status surface (Issue 10).
 *
 * It verifies the status-bar widget is constructed with the registered id and
 * yields a non-blank text presentation, and that the editor notification
 * provider returns a decision function without a banner while the study is
 * inactive (so ordinary plugin use is not disturbed).
 */
class ResearchStatusSurfaceTest : BasePlatformTestCase() {
    fun testFactoryCreatesConfiguredWidget() {
        val factory = ResearchStatusBarWidgetFactory()

        assertEquals("me.code4me.research.status", factory.getId())
        assertEquals("Code4Me Research Status", factory.getDisplayName())
        assertTrue(factory.isEnabledByDefault())
        assertTrue(factory.isAvailable(project))

        val widget = factory.createWidget(project)
        assertEquals(factory.getId(), widget.ID())
        assertNotNull(widget.getPresentation())
    }

    fun testStatusTextAndTooltipAreNonBlank() {
        val widget = ResearchStatusBarWidget(project)
        val presentation = widget.getPresentation() as StatusBarWidget.TextPresentation

        assertTrue(presentation.getText().isNotBlank())
        assertTrue(presentation.getTooltipText()?.isNotBlank() == true)
    }

    /** Issue 25: the widget reads the stored login's expiry at each refresh (it never constructs the auth service). */
    fun testAnExpiredStoredLoginShowsSignInAgainInTheStatusBar() {
        val auth = com.intellij.openapi.components.service<me.code4me.services.state.AuthState>()
        val original = auth.state
        val settings =
            me.code4me.services.state.AuthSettings(
                null, null, "stored-token",
                userInfoWriter = { _, _ -> }, secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { },
            ) { }
        auth.loadState(settings)
        try {
            val presentation = ResearchStatusBarWidget(project).getPresentation() as StatusBarWidget.TextPresentation
            assertFalse(presentation.getText().contains("sign in again"))

            runCatching {
                settings.withStoredLogin<Unit> { throw me.code4me.api.generated.infrastructure.ClientException("unauthorized", 401) }
            }

            assertEquals("Research: sign in again", presentation.getText())
            assertTrue(presentation.getTooltipText()!!.contains("Settings > Tools > Code4Me V2"))
        } finally {
            auth.loadState(original)
        }
    }

    /** Issue 27 item 6: the editor banner reads the project's enrollment hint, which outlives an IDE restart. */
    fun testAnExpiredLoginOfAProjectThatJoinedAStudyShowsTheEditorBanner() {
        val auth = com.intellij.openapi.components.service<me.code4me.services.state.AuthState>()
        val original = auth.state
        val enrollment = me.code4me.research.actions.getResearchEnrollmentSettings(project)
        val hint = enrollment.enrollmentId()
        val settings =
            me.code4me.services.state.AuthSettings(
                null, null, "stored-token",
                userInfoWriter = { _, _ -> }, secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { },
            ) { }
        auth.loadState(settings)
        try {
            runCatching {
                settings.withStoredLogin<Unit> { throw me.code4me.api.generated.infrastructure.ClientException("unauthorized", 401) }
            }
            val file = myFixture.configureByText("Sample.kt", "fun main() {}").virtualFile
            val editor = FileEditorManager.getInstance(project).getSelectedEditor(file)!!
            assertNull(ResearchEditorNotificationProvider().collectNotificationData(project, file).apply(editor), "a non-participant got a banner")

            enrollment.setEnrollmentId("enrollment-1")

            assertNotNull(ResearchEditorNotificationProvider().collectNotificationData(project, file).apply(editor))
        } finally {
            enrollment.setEnrollmentId(hint)
            auth.loadState(original)
        }
    }

    fun testEditorNotificationReturnsADecisionFunction() {
        val file = myFixture.configureByText("Sample.kt", "fun main() {}").virtualFile

        val decision = ResearchEditorNotificationProvider().collectNotificationData(project, file)

        assertNotNull(decision)
    }

    fun testInactiveStudyDoesNotShowAnEditorBanner() {
        val file = myFixture.configureByText("Sample.kt", "fun main() {}").virtualFile
        val fileEditor = FileEditorManager.getInstance(project).getSelectedEditor(file)
        assertNotNull(fileEditor)

        val decision = ResearchEditorNotificationProvider().collectNotificationData(project, file)

        assertNull(decision.apply(fileEditor!!))
    }
}
