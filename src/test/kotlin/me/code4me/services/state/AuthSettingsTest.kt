package me.code4me.services.state

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.beans.PropertyChangeListener
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture

class AuthSettingsTest {
    @Test
    fun `deferred logout reset skips a newer login including a reused token`() {
        for (replacement in listOf("new-token", "old-token")) {
            val settings = AuthSettings(null, null, null) { }
            val logoutGeneration = settings.tokenGeneration()
            var resetRan = false
            assertTrue(settings.runIfSignedOut(logoutGeneration) { resetRan = true })
            assertTrue(resetRan)

            resetRan = false
            settings.setToken(replacement)
            assertFalse(settings.runIfSignedOut(logoutGeneration) { resetRan = true })
            assertFalse(resetRan)
        }
    }

    @Test
    fun `deferred signed-in work skips a signed-out state and a newer login including a reused token`() {
        val signedOut = AuthSettings(null, null, null) { }
        var workRan = false
        assertFalse(signedOut.runIfSignedIn(signedOut.tokenGeneration()) { workRan = true })
        assertFalse(workRan)

        for (replacement in listOf("new-token", "old-token")) {
            val settings = AuthSettings(null, null, "old-token") { }
            val erasedGeneration = settings.tokenGeneration()
            assertTrue(settings.runIfSignedIn(erasedGeneration) { workRan = true })
            assertTrue(workRan)

            workRan = false
            settings.setToken(replacement)
            assertFalse(settings.runIfSignedIn(erasedGeneration) { workRan = true })
            assertFalse(workRan)
        }
    }

    @Test
    fun `token listener observes the newly published authentication state`() {
        var persistedToken: String? = null
        val settings = AuthSettings(null, null, null) { persistedToken = it }
        var observedToken: String? = null
        settings.addPropertyChangeListener(
            TOKEN_PROPERTY,
            PropertyChangeListener { observedToken = settings.getToken() },
        )

        settings.setToken("new-token")

        assertEquals("new-token", observedToken)
        assertEquals("new-token", settings.getToken())
        assertEquals("new-token", persistedToken)
    }

    /**
     * On Windows the token lives in PasswordSafe's KeePass store, which writes a removal to disk
     * only at the next settings save: an IDE killed before then started again with the old token.
     * Sign-out asks for that save at once, after every value is removed.
     */
    @Test
    fun `signing out removes the sign-in and then asks for it to be written to disk at once`() {
        val events = mutableListOf<String>()
        val settings =
            AuthSettings(
                "Participant", "participant@example.org", "old-token",
                secureDataRemover = { events += "remove $it" },
                persistRemoval = { events += "save" },
            ) { }

        withoutOpenProjects { settings.clearUserData() }

        assertEquals(
            listOf("remove $TOKEN_PROPERTY", "remove $USER_NAME_PROPERTY", "remove $USER_EMAIL_PROPERTY", "remove $IS_VERIFIED_PROPERTY", "save"),
            events,
        )
        assertNull(settings.getToken())
        assertFalse(settings.isAuthenticated())
    }

    @Test
    fun `clearing when nobody is signed in asks for no save`() {
        val events = mutableListOf<String>()
        val settings =
            AuthSettings(
                null, null, null,
                secureDataRemover = { events += "remove $it" },
                persistRemoval = { events += "save" },
            ) { }

        withoutOpenProjects { settings.clearUserData() }

        assertFalse("save" in events, events.toString())
    }

    @Test
    fun `a failed save request still signs out`() {
        val settings =
            AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { error("no pooled thread") }) { }

        withoutOpenProjects { settings.clearUserData() }

        assertNull(settings.getToken())
    }

    @Test
    fun `the credential store is saved through the application's settings save on a pooled thread`() {
        val pooled = mutableListOf<Runnable>()
        var saves = 0
        var failSave = false
        val application = fakeApplication(pooled) {
            saves++
            if (failSave) throw IllegalStateException("disk full")
        }

        AuthState.saveCredentialStoreSoon(application)

        assertEquals(0, saves, "never on the caller's thread")
        assertEquals(1, pooled.size)
        pooled.single().run()
        assertEquals(1, saves)

        // A failing save is logged by the pooled task, never thrown.
        failSave = true
        pooled.single().run()
        assertEquals(2, saves)
        AuthState.saveCredentialStoreSoon(null)
    }

    @Test
    fun `no save is attempted while the IDE does not allow saving, and a cancelled save is not thrown`() {
        val pooled = mutableListOf<Runnable>()
        var saves = 0
        AuthState.saveCredentialStoreSoon(fakeApplication(pooled, saveAllowed = false) { saves++ })
        pooled.single().run()
        assertEquals(0, saves)

        val cancelled = mutableListOf<Runnable>()
        AuthState.saveCredentialStoreSoon(
            fakeApplication(cancelled) { throw java.util.concurrent.CancellationException("save cancelled") },
        )
        cancelled.single().run()
    }

    /**
     * An [Application] that queues [Application.executeOnPooledThread] tasks in [pooled], answers
     * [Application.isSaveAllowed] with [saveAllowed], runs [saveSettings] for
     * [Application.saveSettings] and ignores other calls without a result (`invokeLater`).
     */
    private fun fakeApplication(
        pooled: MutableList<Runnable>,
        saveAllowed: Boolean = true,
        saveSettings: () -> Unit,
    ): Application =
        Proxy.newProxyInstance(Application::class.java.classLoader, arrayOf(Application::class.java)) { _, method, args ->
            when (method.name) {
                "executeOnPooledThread" -> {
                    pooled += args!![0] as Runnable
                    CompletableFuture.completedFuture(null)
                }
                "saveSettings" -> saveSettings()
                "isSaveAllowed" -> saveAllowed
                else -> if (method.returnType == Void.TYPE) null else throw UnsupportedOperationException(method.name)
            }
        } as Application

    /** Runs [action] with an application that has no open project (clearUserData walks them). */
    private fun withoutOpenProjects(action: () -> Unit) {
        mockkStatic(ProjectManager::class, ApplicationManager::class)
        try {
            val projects = mockk<ProjectManager>()
            every { projects.openProjects } returns emptyArray()
            every { ProjectManager.getInstance() } returns projects
            every { ApplicationManager.getApplication() } returns fakeApplication(mutableListOf()) { }
            action()
        } finally {
            unmockkAll()
        }
    }
}
