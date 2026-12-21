package me.code4me.settings

import com.intellij.openapi.components.service
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.UIUtil
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.AuthState
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel

/**
 * Issue 25 part A: with a stored login the server refused, Settings > Tools > Code4Me V2 shows the
 * sign-in form at once, with a notice saying why and the account's e-mail filled in; no Log out
 * first. Signing in there replaces the page with the signed-in one while Settings stays open.
 */
class Code4MeConfigurableLoginExpiryTest : BasePlatformTestCase() {
    private lateinit var original: AuthSettings
    private lateinit var settings: AuthSettings
    private var configurable: Code4MeConfigurable? = null

    override fun setUp() {
        super.setUp()
        val auth = service<AuthState>()
        original = auth.state
        settings =
            AuthSettings(
                "Participant",
                "participant@example.org",
                "stored-token",
                userInfoWriter = { _, _ -> },
                secureDataRemover = { },
                persistRemoval = { },
                onSignOutBegun = { },
            ) { }
        auth.loadState(settings)
    }

    override fun tearDown() {
        try {
            configurable?.disposeUIResources()
            service<AuthState>().loadState(original)
        } finally {
            super.tearDown()
        }
    }

    private fun expire() {
        runCatching { settings.withStoredLogin<Unit> { throw ClientException("Client error : 401 Unauthorized", 401) } }
        assertTrue(settings.isLoginExpired())
    }

    private fun open(): JComponent {
        val created = Code4MeConfigurable()
        configurable = created
        val component = created.createComponent()!!
        created.reset()
        return component
    }

    private fun labels(component: JComponent): List<String> =
        UIUtil.findComponentsOfType(component, JLabel::class.java).map { it.text.orEmpty() }

    private fun signInForm(component: JComponent): Boolean =
        UIUtil.findComponentsOfType(component, JButton::class.java).any { it.text == "Login" && it.isVisible }

    fun testAnExpiredLoginShowsTheSignInFormWithTheNoticeAndTheEmail() {
        expire()

        val page = open()

        assertTrue("no sign-in form: ${labels(page)}", signInForm(page))
        assertTrue(
            "no notice: ${labels(page)}",
            labels(page).contains(
                "Your Code4Me login has expired. Sign in again to continue; what was recorded on this computer is kept.",
            ),
        )
        assertEquals("participant@example.org", UIUtil.findComponentsOfType(page, JBTextField::class.java).first().text)
        assertTrue(settings.isAuthenticated())
    }

    fun testAValidLoginStillShowsTheSignedInPage() {
        val page = open()

        assertFalse(signInForm(page))
        assertTrue(labels(page).contains("Code4Me V2 Settings"))
    }

    fun testALoginThatExpiresWhileSettingsIsOpenTurnsThePageIntoTheSignInForm() {
        val page = open()

        expire()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertTrue("no sign-in form: ${labels(page)}", signInForm(page))
    }

    fun testSigningInAgainShowsTheSignedInPageWithoutReopeningSettings() {
        expire()
        val page = open()

        settings.setToken("new-token")
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertFalse(settings.isLoginExpired())
        assertFalse("the sign-in form stayed: ${labels(page)}", signInForm(page))
        assertTrue(labels(page).contains("Code4Me V2 Settings"))
    }

    /** Issue 26 (Opus L5): a sign-in that got the login already stored back ends the expiry, with its event. */
    fun testSigningInAgainWithTheSameLoginShowsTheSignedInPage() {
        expire()
        val page = open()
        assertTrue(signInForm(page))

        settings.setToken("stored-token")
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertFalse(settings.isLoginExpired())
        assertFalse("the sign-in form stayed: ${labels(page)}", signInForm(page))
    }
}
