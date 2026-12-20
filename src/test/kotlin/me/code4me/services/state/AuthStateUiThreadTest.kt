package me.code4me.services.state

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.registerOrReplaceServiceInstance
import com.intellij.testFramework.replaceService
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import me.code4me.services.app.AppService
import me.code4me.services.config.models.ServerConfig
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * R2 (issue 22, part B): the credential store (macOS Keychain, Windows KeePass) is never read or
 * written on the UI thread by a server switch. The IDE runs logged `SlowOperations` from
 * `AppService.setServerConfig` -> `signOutForServerChange` -> `AuthSettings.clearUserData` and
 * from loading the stored login (`AuthState.<init>`) there.
 */
class AuthStateUiThreadTest : BasePlatformTestCase() {
    fun testAServerSwitchOnTheUiThreadNeverReadsOrWritesTheCredentialStoreThere() {
        val application = ApplicationManager.getApplication()
        assertTrue("platform tests run on the UI thread", application.isDispatchThread)
        val onUiThread = CopyOnWriteArrayList<String>()
        val offUiThread = CopyOnWriteArrayList<String>()
        fun record(call: String) {
            (if (application.isDispatchThread) onUiThread else offUiThread) += call
        }
        val original = PasswordSafe.instance
        val passwordSafe = RecordingPasswordSafe(original, ::record)
        application.replaceService(PasswordSafe::class.java, passwordSafe, testRootDisposable)
        // A stored sign-in, loaded and written off the UI thread as the plugin's start-up does.
        val authState =
            application.executeOnPooledThread<AuthState> {
                AuthState().also { it.state.setToken("old-server-login") }
            }.get(30, TimeUnit.SECONDS)
        application.registerOrReplaceServiceInstance(AuthState::class.java, authState, testRootDisposable)
        assertTrue("the spy saw the set-up", offUiThread.isNotEmpty())
        onUiThread.clear()
        offUiThread.clear()

        AppService().setServerConfig(ServerConfig(host = "https://switched.invalid", port = 0, contextPath = "", timeout = 30))

        assertNull("still signed in after the switch", authState.state.getToken())
        assertEquals("the credential store was used on the UI thread", emptyList<String>(), onUiThread.toList())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (offUiThread.count { it == "set" } < 2 && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("the sign-in was not removed from the store: $offUiThread", offUiThread.count { it == "set" } >= 2)
        assertEquals(emptyList<String>(), onUiThread.toList())
    }
}

/** The IDE's own credential store, noting on which thread every read and write happens. */
private class RecordingPasswordSafe(
    private val delegate: PasswordSafe,
    private val record: (String) -> Unit,
) : PasswordSafe() {
    override fun get(attributes: CredentialAttributes): Credentials? {
        record("get")
        return delegate.get(attributes)
    }

    override fun set(
        attributes: CredentialAttributes,
        credentials: Credentials?,
    ) {
        record("set")
        delegate.set(attributes, credentials)
    }

    override fun set(
        attributes: CredentialAttributes,
        credentials: Credentials?,
        memoryOnly: Boolean,
    ) {
        record("set")
        delegate.set(attributes, credentials, memoryOnly)
    }

    override var isRememberPasswordByDefault: Boolean
        get() = delegate.isRememberPasswordByDefault
        set(value) {
            delegate.isRememberPasswordByDefault = value
        }

    override val isMemoryOnly: Boolean
        get() = delegate.isMemoryOnly

    override fun isPasswordStoredOnlyInMemory(
        attributes: CredentialAttributes,
        credentials: Credentials,
    ): Boolean = delegate.isPasswordStoredOnlyInMemory(attributes, credentials)
}
