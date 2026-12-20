package me.code4me.components

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.wrapper.CookieAwareApiClient
import me.code4me.components.settings.sections.AuthenticationSection
import me.code4me.lifecycle.restoreGenerationFor
import me.code4me.research.spool.RestorableQuarantines
import me.code4me.services.app.AppService
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.AuthState
import me.code4me.services.state.TOKEN_PROPERTY
import me.code4me.services.state.getPrefState
import java.beans.PropertyChangeListener
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Issue 26 item 1: signing in again from Settings > Tools > Code4Me V2 after the login expired
 * must leave the restore grant the token change registers claimable by the re-activation that
 * follows. The grant is bound to the token generation read inside the token event
 * ([restoreGenerationFor], as `AcpLoginReconciliationService` does); the re-activation claims at
 * the generation it reads when it starts, after the whole sign-in. The real sequence runs here:
 * the Settings handler (`runCredentialsAuthRequest`, off the UI thread as the button runs it),
 * which calls `AppService.authenticateUser` (or `createUser` first, for a sign-up) against a
 * local stand-in for the backend.
 */
class SettingsSignInRestoreTest : BasePlatformTestCase() {
    private lateinit var server: HttpServer
    private lateinit var original: AuthSettings
    private lateinit var settings: AuthSettings
    private lateinit var root: Path
    private var savedServer: Triple<String?, Int, String?>? = null
    private var previousDialog: TestDialog? = null
    private val newToken = UUID.randomUUID().toString()
    private val preferencesSynced = CountDownLatch(1)

    override fun setUp() {
        super.setUp()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/user/authenticate") { respond(it, 200, authenticated(), "auth_token=$newToken; Path=/") }
        server.createContext("/api/user/create") { respond(it, 201, "{\"user_id\":\"${UUID.randomUUID()}\",\"message\":\"created\"}") }
        server.createContext("/api/session/acquire") {
            respond(it, 200, "{\"session_token\":\"${UUID.randomUUID()}\",\"message\":\"ok\"}")
        }
        server.createContext("/api/user/update") {
            respond(it, 200, "{\"user\":${user()},\"message\":\"ok\"}")
            preferencesSynced.countDown()
        }
        server.start()

        val prefs = getPrefState()
        savedServer = Triple(prefs.lastServerHost, prefs.lastServerPort, prefs.lastServerContextPath)
        prefs.lastServerHost = "http://127.0.0.1"
        prefs.lastServerPort = server.address.port
        prefs.lastServerContextPath = ""
        // The saved selection is restored, not switched to: no sign-out at construction.
        ApplicationManager.getApplication().replaceService(AppService::class.java, AppService(), testRootDisposable)

        val auth = service<AuthState>()
        original = auth.state
        settings =
            AuthSettings(
                "Participant",
                EMAIL,
                "expired-token",
                userInfoWriter = { _, _ -> },
                secureDataRemover = { },
                persistRemoval = { },
                onSignOutBegun = { },
            ) { }
        auth.loadState(settings)
        previousDialog = TestDialogManager.setTestDialog(TestDialog.OK)
        root = Files.createTempDirectory("settings-sign-in-restore")
        RestorableQuarantines.clearForTests()
    }

    override fun tearDown() {
        try {
            RestorableQuarantines.clearForTests()
            previousDialog?.let { TestDialogManager.setTestDialog(it) }
            service<AuthState>().loadState(original)
            savedServer?.let { (host, port, path) ->
                getPrefState().lastServerHost = host
                getPrefState().lastServerPort = port
                getPrefState().lastServerContextPath = path
            }
            CookieAwareApiClient.clearCookies()
            server.stop(0)
            root.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun user(): String =
        "{\"email\":\"$EMAIL\",\"name\":\"Participant\",\"password\":\"x\",\"config_id\":1," +
            "\"user_id\":\"${UUID.randomUUID()}\",\"joined_at\":\"2026-12-19T10:00:00Z\",\"verified\":true," +
            "\"auth_token\":\"$newToken\"}"

    private fun authenticated(): String = "{\"message\":\"ok\",\"user\":${user()},\"config\":\"{}\"}"

    private fun respond(
        exchange: HttpExchange,
        status: Int,
        body: String,
        cookie: String? = null,
    ) {
        exchange.requestBody.readAllBytes()
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json")
        cookie?.let { exchange.responseHeaders.add("Set-Cookie", it) }
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    /** The grants the token events registered, as `AcpLoginReconciliationService` binds them. */
    private fun signInAgainFromSettings(signUp: Boolean): List<Long?> {
        runCatching { settings.withStoredLogin<Unit> { throw ClientException("Client error : 401 Unauthorized", 401) } }
        assertTrue(settings.isLoginExpired())
        val grants = CopyOnWriteArrayList<Long?>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { grants += restoreGenerationFor(it, settings) })

        val section = AuthenticationSection()
        val handler =
            AuthenticationSection::class.java
                .getDeclaredMethod("runCredentialsAuthRequest", Boolean::class.java, String::class.java, String::class.java, String::class.java)
                .apply { isAccessible = true }
        ApplicationManager.getApplication()
            .executeOnPooledThread { handler.invoke(section, signUp, EMAIL, "Password1", "Participant") }
            .get(60, TimeUnit.SECONDS)
        assertTrue("the preference sync after the sign-in never reached the server", preferencesSynced.await(30, TimeUnit.SECONDS))
        return grants
    }

    /** What the re-activation after the sign-in would import: the grant claimed at the current generation. */
    private fun claimedAfterSignIn(grantGeneration: Long): Int {
        val live = Files.createDirectories(root.resolve("spool-$ENROLLMENT"))
        val copy = Files.createDirectories(root.resolve("spool-$ENROLLMENT-quarantine-1"))
        assertTrue(RestorableQuarantines.grant(copy, live, ENROLLMENT, CONTEXT, ORIGIN, grantGeneration, RestorableQuarantines.eraseEpoch()))
        return RestorableQuarantines.claim(ENROLLMENT, CONTEXT, ORIGIN, settings.tokenGeneration()).size
    }

    fun testSigningInAgainFromSettingsLeavesTheHeldBackTelemetryRestorable() {
        val grants = signInAgainFromSettings(signUp = false)

        assertEquals(newToken, settings.getToken())
        assertFalse(settings.isLoginExpired())
        assertEquals("one token event, which binds the restore grant", 1, grants.size)
        assertEquals("the re-activation claimed no grant: the held-back telemetry stays quarantined", 1, claimedAfterSignIn(grants.single()!!))
        assertEquals("the re-activation must claim the generation the grant was bound to", settings.tokenGeneration(), grants.single())
    }

    fun testSigningUpFromSettingsLeavesTheHeldBackTelemetryRestorable() {
        val grants = signInAgainFromSettings(signUp = true)

        assertEquals(newToken, settings.getToken())
        assertEquals(1, grants.size)
        assertEquals("the re-activation claimed no grant: the held-back telemetry stays quarantined", 1, claimedAfterSignIn(grants.single()!!))
        assertEquals(settings.tokenGeneration(), grants.single())
    }

    private companion object {
        const val EMAIL = "participant@example.org"
        const val ENROLLMENT = "enrollment-1"
        const val CONTEXT = "ctx-settings-sign-in"
        const val ORIGIN = "http://127.0.0.1"
    }
}
