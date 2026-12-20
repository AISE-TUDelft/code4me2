package me.code4me.services.state

import me.code4me.services.app.signOutAfterServerChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.beans.PropertyChangeListener

/**
 * R2 (issue 22, part B): the credential store (macOS Keychain, Windows KeePass) is never read or
 * written on the UI thread by a server switch. The IDE runs logged `SlowOperations` from
 * `AppService.setServerConfig` -> `signOutForServerChange` -> `AuthSettings.clearUserData` and
 * from loading the stored login (`AuthState.<init>`) there.
 */
class AuthSettingsUiThreadTest {
    @Test
    fun `a sign-out on the UI thread leaves memory at once and the credential store later, in order, then saves`() {
        val removed = mutableListOf<String>()
        val queued = mutableListOf<Runnable>()
        val settings =
            AuthSettings(
                "Participant", "participant@example.org", "old-token",
                secureDataRemover = { removed += it },
                persistRemoval = { removed += "save" },
                onSignOutBegun = { },
                onUiThread = { true },
                deferStoreWrite = { queued += it },
            ) { }
        val seen = mutableListOf<Any?>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { seen += it.newValue })

        settings.clearUserData()

        assertNull(settings.getToken())
        assertFalse(settings.isAuthenticated())
        assertEquals(listOf<Any?>(null), seen, "the sign-out event fires at once")
        assertEquals(emptyList<String>(), removed, "the credential store was touched on the UI thread")
        assertEquals(1, queued.size)
        queued.single().run()
        assertEquals(listOf(TOKEN_PROPERTY, USER_NAME_PROPERTY, USER_EMAIL_PROPERTY, IS_VERIFIED_PROPERTY, "save"), removed)
    }

    @Test
    fun `a failing listener still gets the removed sign-in out of the store`() {
        val removed = mutableListOf<String>()
        val queued = mutableListOf<Runnable>()
        val settings =
            AuthSettings(
                null, null, "old-token",
                secureDataRemover = { removed += it },
                persistRemoval = { },
                onSignOutBegun = { },
                onUiThread = { true },
                deferStoreWrite = { queued += it },
            ) { }
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { error("listener failed") })

        // clearUserData logs the listener failure as an error (an assertion in the test logger).
        runCatching { settings.clearUserData() }

        queued.forEach { it.run() }
        assertTrue(TOKEN_PROPERTY in removed, removed.toString())
    }

    @Test
    fun `a stored login not loaded yet is loaded and signed out off the UI thread, unless a sign-in replaced it`() {
        val background = mutableListOf<Runnable>()
        var loads = 0
        val stored = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }

        signOutAfterServerChange(onUiThread = true, loaded = null, load = { loads++; stored }, inBackground = { background += it })

        assertEquals(0, loads, "the stored login was read on the UI thread")
        background.single().run()
        assertEquals(1, loads)
        assertNull(stored.getToken())

        val signedInMeanwhile = AuthSettings(null, null, null, secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }
        signedInMeanwhile.setToken("new-server-token")
        background.clear()
        signOutAfterServerChange(onUiThread = true, loaded = null, load = { signedInMeanwhile }, inBackground = { background += it })
        background.single().run()
        assertEquals("new-server-token", signedInMeanwhile.getToken(), "the new server's sign-in was removed")
    }
}
