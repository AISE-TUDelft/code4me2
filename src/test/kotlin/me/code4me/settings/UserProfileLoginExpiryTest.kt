package me.code4me.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.wrapper.CookieAwareApiClient
import me.code4me.services.app.AppService
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.AuthState
import me.code4me.services.state.getPrefState
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel

/**
 * Issue 26 item 5: while the stored login is expired the User Profile page does not look signed in
 * (no profile, no Log out, no request), and a Recheck Status the server refuses changes no stored
 * profile data. A local stand-in answers for the backend, so nothing leaves this machine.
 */
class UserProfileLoginExpiryTest : BasePlatformTestCase() {
    private lateinit var server: HttpServer
    private lateinit var original: AuthSettings
    private lateinit var settings: AuthSettings
    private var savedServer: Triple<String?, Int, String?>? = null
    private var previousDialog: TestDialog? = null
    private var page: UserConfigurable? = null
    private val profileRequests = AtomicInteger()
    private val shownMessages = CopyOnWriteArrayList<String>()

    @Volatile private var profileStatus = 200

    override fun setUp() {
        super.setUp()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/user/get") {
            profileRequests.incrementAndGet()
            if (profileStatus == 200) respond(it, 200, "{\"user\":${user()},\"config\":\"{}\"}") else respond(it, 401, UNAUTHORIZED)
        }
        server.createContext("/api/user/verify/check") { respond(it, 401, UNAUTHORIZED) }
        server.start()
        val prefs = getPrefState()
        savedServer = Triple(prefs.lastServerHost, prefs.lastServerPort, prefs.lastServerContextPath)
        prefs.lastServerHost = "http://127.0.0.1"
        prefs.lastServerPort = server.address.port
        prefs.lastServerContextPath = ""
        ApplicationManager.getApplication().replaceService(AppService::class.java, AppService(), testRootDisposable)

        val auth = service<AuthState>()
        original = auth.state
        settings =
            AuthSettings("Participant", EMAIL, "stored-token", userInfoWriter = { _, _ -> }, secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }
        auth.loadState(settings)
        previousDialog = TestDialogManager.setTestDialog { message -> shownMessages += message; 0 }
    }

    override fun tearDown() {
        try {
            page?.disposeUIResources()
            previousDialog?.let { TestDialogManager.setTestDialog(it) }
            service<AuthState>().loadState(original)
            savedServer?.let { (host, port, path) ->
                getPrefState().lastServerHost = host
                getPrefState().lastServerPort = port
                getPrefState().lastServerContextPath = path
            }
            CookieAwareApiClient.clearCookies()
            server.stop(0)
        } finally {
            super.tearDown()
        }
    }

    private fun user(): String =
        "{\"email\":\"$EMAIL\",\"name\":\"Participant\",\"password\":\"x\",\"config_id\":1," +
            "\"user_id\":\"${UUID.randomUUID()}\",\"joined_at\":\"2026-12-19T10:00:00Z\",\"verified\":false}"

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        exchange.requestBody.readAllBytes()
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun expire() {
        runCatching { settings.withStoredLogin<Unit> { throw ClientException("Client error : 401 Unauthorized", 401) } }
        assertTrue(settings.isLoginExpired())
    }

    private fun open(): JComponent {
        val created = UserConfigurable()
        page = created
        return created.createComponent()!!
    }

    private fun texts(component: JComponent): List<String> =
        UIUtil.findComponentsOfType(component, JLabel::class.java).map { it.text.orEmpty() } +
            UIUtil.findComponentsOfType(component, JButton::class.java).map { it.text.orEmpty() }

    private fun showsExpiredNotice(component: JComponent): Boolean {
        val shown = texts(component)
        return shown.any { it.contains("Your Code4Me login has expired") } && "Go to Login" in shown && "Sign Out" !in shown
    }

    fun testAnExpiredLoginShowsTheNoticeInsteadOfTheProfileAndAsksNothing() {
        expire()

        val shown = open()

        assertTrue("profile shown while expired: ${texts(shown)}", showsExpiredNotice(shown))
        assertEquals("no profile request with a refused login", 0, profileRequests.get())
    }

    fun testALoginThatExpiresWhileTheProfileIsOpenTurnsThePageIntoTheNotice() {
        val shown = open()
        assertFalse(showsExpiredNotice(shown))

        expire()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertTrue("still the profile: ${texts(shown)}", showsExpiredNotice(shown))
    }

    fun testARecheckTheServerRefusesStoresNoVerificationAndSaysToSignInAgain() {
        val shown = open()
        val recheck = UIUtil.findComponentsOfType(shown, JButton::class.java).first { it.text == "Recheck Status" }

        recheck.doClick()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertTrue(settings.isLoginExpired())
        assertFalse("a refused check read as \"not verified\": $shownMessages", shownMessages.any { it.contains("still not verified") })
        assertTrue("$shownMessages", shownMessages.any { it.contains("Your Code4Me login has expired") })
        assertTrue("the page did not turn into the notice: ${texts(shown)}", showsExpiredNotice(shown))
    }

    private companion object {
        const val EMAIL = "participant@example.org"
        const val UNAUTHORIZED = "{\"detail\":\"Invalid or expired auth token\"}"
    }
}
