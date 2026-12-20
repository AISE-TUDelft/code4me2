package me.code4me.lifecycle

import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.services.state.AuthSettings
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Issue 26 item 4: the start-up "Code4Me login expired" notification only when the server really
 * refused the stored login (it is marked expired, and Settings then offers the sign-in form). A
 * 401 of the project creation or activation in the same start-up chain marks nothing.
 */
class StartupLoginExpiryTest {
    private fun signedIn() =
        AuthSettings(null, "participant@example.org", "stored-token", userInfoWriter = { _, _ -> }, persistRemoval = { }, onSignOutBegun = { }) { }

    @Test
    fun `a 401 that did not mark the login expired is not reported as an expired login`() {
        val settings = signedIn()

        assertFalse(startupLoginExpired(ClientException("Client error : 401", 401), settings))
    }

    @Test
    fun `a 401 that marked the login expired is reported, and no other status is`() {
        val settings = signedIn()
        runCatching { settings.withStoredLogin<Unit> { throw ClientException("Client error : 401", 401) } }

        assertTrue(startupLoginExpired(ClientException("Client error : 401", 401), settings))
        assertFalse(startupLoginExpired(ClientException("Client error : 404", 404), settings))
    }

    /** Issue 26 item 2: a project opened while the login is marked expired asks the server nothing with it. */
    @Test
    fun `a project opened with an expired login does not check the refused login again`() {
        val settings = signedIn()
        assertTrue(checksStoredLoginAtStartup(settings))

        runCatching { settings.withStoredLogin<Unit> { throw ClientException("Client error : 401", 401) } }

        assertFalse(checksStoredLoginAtStartup(settings))
        assertFalse(checksStoredLoginAtStartup(AuthSettings(null, null, null) { }))
    }
}
