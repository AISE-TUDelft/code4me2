package me.code4me.services.state

import me.code4me.components.settings.sections.FetchedProfile
import me.code4me.components.settings.sections.refreshProfileOnOpen
import me.code4me.components.settings.sections.storeIfNotBusy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Issue 24 item 3 (review M3): a credential store that is busy on the UI thread
 * ([CredentialStoreBusyException]) never signs the participant out and never raises an IDE error
 * (`LOG.error`, which this test JVM turns into an assertion).
 */
class CredentialStoreBusyOnUiThreadTest {
    private fun <T> withBusyStoreOnUiThread(block: () -> T): T {
        val busy =
            CredentialStoreQueue(
                executorFactory = { Executors.newSingleThreadExecutor() },
                onUiThread = { true },
                uiWaitNanos = TimeUnit.MILLISECONDS.toNanos(100),
            )
        val stuck = CountDownLatch(1)
        busy.later { stuck.await(30, TimeUnit.SECONDS) }
        val shared = credentialStoreQueue
        credentialStoreQueue = busy
        try {
            return block()
        } finally {
            credentialStoreQueue = shared
            stuck.countDown()
        }
    }

    @Test
    fun `opening the user page while the store is busy keeps the session`() {
        val settings =
            AuthSettings(
                "Participant", "participant@example.org", "signed-in-token",
                userInfoWriter = { _, _ -> throw CredentialStoreBusyException("busy") },
                secureDataRemover = { },
                persistRemoval = { },
                onSignOutBegun = { },
            ) { }

        refreshProfileOnOpen(settings) { FetchedProfile("Participant", "participant@example.org", true) }

        assertEquals("signed-in-token", settings.getToken(), "a busy store signed the participant out")
    }

    /** Issue 25 changed this: a failed fetch never signs out any more (a 401 marks the login expired, see LoginExpiryTest). */
    @Test
    fun `a failed fetch keeps the sign-in`() {
        val settings = AuthSettings(null, null, "signed-in-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }

        refreshProfileOnOpen(settings) { throw java.io.IOException("offline") }

        assertEquals("signed-in-token", settings.getToken())
    }

    @Test
    fun `a busy store on the UI thread is reported as busy by every setter, never as an IDE error`() {
        val settings = AuthSettings(null, null, "signed-in-token", persistRemoval = { }, onSignOutBegun = { }) { }
        withBusyStoreOnUiThread {
            assertThrows(CredentialStoreBusyException::class.java) { settings.setVerified(true) }
            assertThrows(CredentialStoreBusyException::class.java) { settings.setUserName("New Name") }
            assertThrows(CredentialStoreBusyException::class.java) { settings.setUserEmail("new@example.org") }
            assertThrows(CredentialStoreBusyException::class.java) { AuthState.setAuthToken(TOKEN_PROPERTY, "t") }
        }
        assertEquals("signed-in-token", settings.getToken())
        assertEquals(null, settings.getUserName(), "a name that was not stored is not shown as stored")
    }

    /** The Recheck Status and profile-edit buttons (and `AppService.updateUser` behind the latter). */
    @Test
    fun `a UI action that stores while the store is busy goes on without an error`() {
        val settings = AuthSettings(null, null, "signed-in-token", persistRemoval = { }, onSignOutBegun = { }) { }
        withBusyStoreOnUiThread {
            storeIfNotBusy { settings.setVerified(true) }
            storeIfNotBusy { settings.setUserName("New Name") }
        }
        assertEquals("signed-in-token", settings.getToken())
    }

    /**
     * Issue 26 item 8 (Gemini L4): the profile dialog stored the new name and e-mail again after
     * `AppService.updateUser` had stored them, so a busy store kept the UI thread three bounds
     * instead of one. Each value is stored once.
     */
    @Test
    fun `a profile edit stores the new name and e-mail once`() {
        val writes = mutableListOf<String>()
        val settings =
            AuthSettings("Old Name", "old@example.org", "signed-in-token", userInfoWriter = { key, _ -> writes += key }, persistRemoval = { }, onSignOutBegun = { }) { }
        val edit = me.code4me.api.generated.model.UpdateUser(name = "New Name", email = "new@example.org")

        me.code4me.components.settings.sections.saveProfileEdit(edit) { update ->
            // what AppService.updateUser does once the server accepted it
            update.name?.let { settings.setUserName(it) }
            update.email?.let { settings.setUserEmail(it) }
        }

        assertEquals(listOf(USER_NAME_PROPERTY, USER_EMAIL_PROPERTY), writes)
    }
}
