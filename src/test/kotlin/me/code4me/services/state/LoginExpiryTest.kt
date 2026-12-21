package me.code4me.services.state

import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.generated.infrastructure.ServerException
import me.code4me.components.settings.sections.refreshProfileOnOpen
import me.code4me.lifecycle.restoreGenerationFor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.beans.PropertyChangeListener
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Issue 25 part A: a stored login the server refuses is an expired login. Only an HTTP 401
 * answered to a request made with the stored login counts (in the plugin, `GET /api/session/acquire`
 * and `GET /api/user/get`, the two requests that check it); a network error, a timeout, a 5xx or
 * another 4xx never does. An expired login is kept, with everything else: no token event, so no
 * research cleanup, nothing removed from the credential store; the next sign-in replaces it and
 * ends the expiry.
 */
class LoginExpiryTest {
    private val removed = mutableListOf<String>()

    private fun signedIn(): AuthSettings =
        AuthSettings(
            "Participant",
            "participant@example.org",
            "stored-token",
            userInfoWriter = { _, _ -> },
            secureDataRemover = { removed += it },
            persistRemoval = { },
            onSignOutBegun = { },
        ) { }

    @Test
    fun `a 401 on a request made with the stored login marks it expired and removes nothing`() {
        val settings = signedIn()
        val generation = settings.tokenGeneration()
        val tokenEvents = mutableListOf<Any?>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { tokenEvents += it.newValue })

        assertThrows(ClientException::class.java) {
            settings.withStoredLogin<Unit> { stored ->
                assertEquals("stored-token", stored)
                throw ClientException("Client error : 401 Unauthorized", 401)
            }
        }

        assertTrue(settings.isLoginExpired())
        assertTrue(settings.isAuthenticated(), "the stored login is kept: the participant signs in again over it")
        assertEquals("stored-token", settings.getToken())
        assertEquals("participant@example.org", settings.getUserEmail(), "the e-mail stays for the sign-in form")
        assertEquals("Participant", settings.getUserName())
        assertEquals(generation, settings.tokenGeneration())
        assertEquals(emptyList<Any?>(), tokenEvents, "no token event: research and the ACP setup are not torn down")
        assertEquals(emptyList<String>(), removed, "nothing is removed from the credential store")
        assertEquals(TokenRemovalReason.SIGN_OUT, settings.lastTokenRemovalReason(), "no removal was recorded")
    }

    @Test
    fun `a network error, a timeout, a 5xx and every other 4xx never mark the login expired`() {
        for (failure in listOf(
            IOException("connection reset"),
            SocketTimeoutException("read timed out"),
            ServerException("Server error : 500", 500),
            ServerException("Server error : 503", 503),
            ClientException("Client error : 403", 403),
            ClientException("Client error : 404", 404),
            ClientException("Client error : 429", 429),
            ClientException("no status"),
            IllegalStateException("anything else"),
        )) {
            val settings = signedIn()
            runCatching { settings.withStoredLogin<Unit> { throw failure } }

            assertFalse(settings.isLoginExpired(), failure.toString())
        }
    }

    @Test
    fun `a 401 without a stored login, or for a login replaced meanwhile, marks nothing`() {
        val signedOut = AuthSettings(null, null, null, persistRemoval = { }, onSignOutBegun = { }) { }
        runCatching { signedOut.withStoredLogin<Unit> { throw ClientException("unauthorized", 401) } }
        assertFalse(signedOut.isLoginExpired())

        val settings = signedIn()
        runCatching {
            settings.withStoredLogin<Unit> {
                settings.setToken("new-token") // a new sign-in finished while the old login's request ran
                throw ClientException("unauthorized", 401)
            }
        }
        assertFalse(settings.isLoginExpired(), "the refusal of the replaced login does not expire the new one")
    }

    @Test
    fun `the expiry is announced once, and signing in again ends it and restores what it held back`() {
        val settings = signedIn()
        val announced = mutableListOf<Any?>()
        settings.addPropertyChangeListener(LOGIN_EXPIRED_PROPERTY, PropertyChangeListener { announced += it.newValue })
        val restore = mutableListOf<Long?>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { restore += restoreGenerationFor(it, settings) })

        repeat(2) { runCatching { settings.withStoredLogin<Unit> { throw ClientException("unauthorized", 401) } } }
        assertEquals(listOf<Any?>(true), announced)

        settings.setToken("new-token")

        assertFalse(settings.isLoginExpired())
        assertEquals(listOf<Any?>(settings.tokenGeneration()), restore, "the new sign-in may restore the spool held back meanwhile")
        assertEquals(listOf<Any?>(true), announced, "the token event announces the end")
    }

    @Test
    fun `a sign-out ends the expiry`() {
        val settings = signedIn()
        runCatching { settings.withStoredLogin<Unit> { throw ClientException("unauthorized", 401) } }

        settings.clearUserData()

        assertFalse(settings.isLoginExpired())
    }

    @Test
    fun `opening the user page with a refused login keeps the sign-in and marks it expired`() {
        val settings = signedIn()

        refreshProfileOnOpen(settings) { throw ClientException("Client error : 401 Unauthorized", 401) }

        assertEquals("stored-token", settings.getToken())
        assertTrue(settings.isLoginExpired())
        assertEquals(emptyList<String>(), removed)
    }

    @Test
    fun `opening the user page while offline keeps the sign-in and does not expire it`() {
        for (failure in listOf(IOException("offline"), ServerException("Server error : 502", 502))) {
            val settings = signedIn()

            refreshProfileOnOpen(settings) { throw failure }

            assertEquals("stored-token", settings.getToken(), failure.toString())
            assertFalse(settings.isLoginExpired(), failure.toString())
        }
        assertEquals(emptyList<String>(), removed)
    }

    private fun refuse(settings: AuthSettings) {
        runCatching { settings.withStoredLogin<Unit> { throw ClientException("Client error : 401 Unauthorized", 401) } }
    }

    /**
     * Issue 26 item 1: storing the token that is already stored is no new sign-in. It keeps the
     * generation (the restore grant a token change bound stays claimable) and ends an expiry,
     * with its event (no token event fires for an equal value).
     */
    @Test
    fun `storing the token already stored keeps the generation and ends an expiry with its event`() {
        val settings = signedIn()
        val announced = mutableListOf<Any?>()
        settings.addPropertyChangeListener(LOGIN_EXPIRED_PROPERTY, PropertyChangeListener { announced += it.newValue })
        val tokenEvents = mutableListOf<Any?>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { tokenEvents += it.newValue })
        refuse(settings)
        val generation = settings.tokenGeneration()

        settings.setToken("stored-token")

        assertEquals(generation, settings.tokenGeneration())
        assertFalse(settings.isLoginExpired())
        assertEquals(listOf<Any?>(true, false), announced)
        assertEquals(emptyList<Any?>(), tokenEvents)
    }

    /**
     * Issue 26 item 1, both restorable transitions: a sign-in that stores its token twice (the
     * Settings form did, through `AppService.authenticateUser` and then itself) leaves the grant
     * the token event bound claimable at the generation the re-activation reads afterwards.
     */
    @Test
    fun `a sign-in that stores its token twice keeps the restore claimable after an expiry`() {
        // After a login marked expired (kept, then replaced: the restore generation is the new token's).
        val expired = signedIn()
        val expiredGrants = mutableListOf<Long?>()
        expired.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { expiredGrants += restoreGenerationFor(it, expired) })
        refuse(expired)
        repeat(2) { expired.setToken("new-token") }
        assertEquals(listOf<Long?>(expired.tokenGeneration()), expiredGrants)
    }

    @Test
    fun `a sign-in that stores its token twice keeps the restore claimable after a removal`() {
        // After a login removed as refused (the 12 December path: the grant is for the next sign-in's generation).
        val refusedAndRemoved = signedIn()
        val removalGrants = mutableListOf<Long?>()
        refusedAndRemoved.addPropertyChangeListener(
            TOKEN_PROPERTY,
            PropertyChangeListener { removalGrants += restoreGenerationFor(it, refusedAndRemoved) },
        )
        refusedAndRemoved.clearUserData(TokenRemovalReason.LOGIN_REFUSED)
        repeat(2) { refusedAndRemoved.setToken("new-token") }
        assertEquals(
            refusedAndRemoved.tokenGeneration(),
            removalGrants.first(),
            "the removal bound its grant to the next sign-in's generation",
        )
    }

    @Test
    fun `a refusal read before a re-sign-in with the same token does not mark it expired again`() {
        val settings = signedIn()

        runCatching {
            settings.withStoredLogin<Unit> {
                settings.setToken("stored-token") // the same login, confirmed by a sign-in while this request ran
                throw ClientException("unauthorized", 401)
            }
        }

        assertFalse(settings.isLoginExpired())
    }

    /** Issue 26 item 3: a 401 a deliberate sign-out provokes (its own request) is no expiry. */
    @Test
    fun `a refusal during a deliberate sign-out does not mark the login expired`() {
        val settings = signedIn()
        val announced = mutableListOf<Any?>()
        settings.addPropertyChangeListener(LOGIN_EXPIRED_PROPERTY, PropertyChangeListener { announced += it.newValue })

        settings.beginSignOut()
        refuse(settings)

        assertFalse(settings.isLoginExpired())
        assertEquals(emptyList<Any?>(), announced)
    }

    /** Issue 26 item 3: marks only move forward; an older sign-in's late refusal neither clears nor re-announces. */
    @Test
    fun `a late refusal of an older sign-in never clears the newer sign-in's expiry`() {
        val settings = signedIn()
        val announced = mutableListOf<Any?>()
        settings.addPropertyChangeListener(LOGIN_EXPIRED_PROPERTY, PropertyChangeListener { announced += it.newValue })

        runCatching {
            settings.withStoredLogin<Unit> {
                settings.setToken("new-token")
                refuse(settings) // the new sign-in's own request is refused
                throw ClientException("unauthorized", 401) // then the old sign-in's request answers
            }
        }

        assertTrue(settings.isLoginExpired())
        assertEquals(listOf<Any?>(true), announced)
    }
}
