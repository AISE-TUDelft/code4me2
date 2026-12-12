package me.code4me.services.state

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.api.generated.infrastructure.ServerException
import me.code4me.lifecycle.restoreGenerationFor
import me.code4me.research.lifecycle.ResearchLogoutHook
import me.code4me.research.spool.RestorableQuarantines
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.beans.PropertyChangeListener
import java.io.IOException
import java.nio.file.Files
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
     * The research restore after a refused login reads why the token went inside the token
     * event itself: the reason must be recorded before the event fires, and every removal that
     * does not name a reason is a sign-out.
     */
    @Test
    fun `the removal reason is recorded before the token event fires, defaults to a sign-out, and the generation moves`() {
        val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }) { }
        val observed = mutableListOf<Pair<TokenRemovalReason, Long>>()
        settings.addPropertyChangeListener(
            TOKEN_PROPERTY,
            PropertyChangeListener { event ->
                if (event.newValue == null) observed += settings.lastTokenRemovalReason() to settings.tokenGeneration()
            },
        )
        assertEquals(TokenRemovalReason.SIGN_OUT, settings.lastTokenRemovalReason(), "nothing removed yet: a sign-out")
        val before = settings.tokenGeneration()

        withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }

        assertEquals(listOf(TokenRemovalReason.LOGIN_REFUSED to before + 1), observed, "seen by the listener, after the generation moved")

        settings.setToken("new-token")
        assertEquals(before + 2, settings.tokenGeneration())
        withoutOpenProjects { settings.clearUserData() }

        assertEquals(TokenRemovalReason.SIGN_OUT to before + 3, observed.last(), "a removal without a reason is a sign-out")
        assertEquals(TokenRemovalReason.SIGN_OUT, settings.lastTokenRemovalReason())
    }

    /** The decision the automatic token removals (start-up, Settings, ACP preparation) make from the failure they saw. */
    @Test
    fun `only an HTTP 401 makes an automatic removal a refused login`() {
        assertEquals(TokenRemovalReason.LOGIN_REFUSED, tokenRemovalReasonOf(ClientException("unauthorized", 401)))
        for (failure in listOf(
            ClientException("not found", 404),
            ClientException("forbidden", 403),
            ClientException("no status"),
            ServerException("unavailable", 503),
            ServerException("unauthorized-looking 5xx", 401),
            IOException("connection reset"),
            IllegalStateException("anything else"),
            null,
        )) {
            assertEquals(TokenRemovalReason.SIGN_OUT, tokenRemovalReasonOf(failure), failure.toString())
        }
    }

    /**
     * A deliberate sign-out ends the login on the server before the token is removed here. A
     * background call that gets the 401 meanwhile must not turn it into a refused login, in
     * whichever order the two removals reach the synchronized clear.
     */
    @Test
    fun `once a deliberate sign-out began, no removal is a refused login until the next sign-in`() {
        // The background 401 wins the race.
        run {
            val hook = mutableListOf<Long>()
            val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { hook += it }) { }
            val observed = recordRemovals(settings)
            val generation = settings.tokenGeneration()

            settings.beginSignOut()
            withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) } // background call, 401
            withoutOpenProjects { settings.clearUserData() } // the sign-out itself: nothing left to remove

            assertEquals(listOf(TokenRemovalReason.SIGN_OUT to null), observed)
            assertEquals(listOf(generation), hook)
        }
        // The deliberate removal wins; the background 401 finds nothing.
        run {
            val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }
            val observed = recordRemovals(settings)

            settings.beginSignOut()
            withoutOpenProjects { settings.clearUserData() }
            withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }

            assertEquals(listOf(TokenRemovalReason.SIGN_OUT to null), observed)
            assertEquals(TokenRemovalReason.SIGN_OUT, settings.lastTokenRemovalReason())

            // The next sign-in ends the sign-out: a later refused login is one again.
            settings.setToken("new-token")
            withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }
            assertEquals(TokenRemovalReason.LOGIN_REFUSED to settings.tokenGeneration() + 1, observed.last())
        }
    }

    @Test
    fun `a deliberate sign-out ends every restore even when the token is already gone`() {
        RestorableQuarantines.clearForTests()
        val root = Files.createTempDirectory("auth-sign-out")
        val live = root.resolve("spool-e")
        val copy = Files.createDirectories(root.resolve("spool-e-quarantine-1"))
        try {
            // A refused login removed the token (generation 1); its grant is bound to the next sign-in (2).
            val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }) { }
            withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }
            val next = settings.tokenGeneration() + 1
            fun grant(generation: Long) =
                RestorableQuarantines.grant(copy, live, "e", "ctx", "https://a.example", generation, RestorableQuarantines.eraseEpoch())
            assertTrue(grant(next))

            settings.beginSignOut()

            assertEquals(0, RestorableQuarantines.size(), "revoked")
            assertFalse(grant(next), "nor registered by a cleanup still to run")
            assertTrue(grant(next + 1), "a later sign-in's own restore is not affected")
        } finally {
            RestorableQuarantines.clearForTests()
        }
    }

    /** The reconciliation listener's restore generation, read inside the real token events. */
    @Test
    fun `the token listener names a restore generation only for a replaced token or a refused login`() {
        val settings = AuthSettings(null, null, null, secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }
        val seen = mutableListOf<Long?>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { seen += restoreGenerationFor(it, settings) })

        settings.setToken("first") // a first sign-in
        settings.setToken("second") // T1: replaced while stored
        val replaced = settings.tokenGeneration()
        withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) } // T2
        val refused = settings.tokenGeneration() + 1
        settings.setToken("third") // the sign-in after it
        withoutOpenProjects { settings.clearUserData() } // a deliberate sign-out

        assertEquals(listOf(null, replaced, refused, null, null), seen)
    }

    @Test
    fun `a login refused while a privacy erase runs names no restore generation`() {
        RestorableQuarantines.clearForTests()
        try {
            val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }
            val observed = recordRemovals(settings)

            ResearchLogoutHook.whileErasing(tokenGeneration = { settings.tokenGeneration() }) {
                withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }
            }
            settings.setToken("new-token")
            withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }

            assertEquals(
                listOf(TokenRemovalReason.LOGIN_REFUSED to null, TokenRemovalReason.LOGIN_REFUSED to settings.tokenGeneration() + 1),
                observed,
                "during the erase nothing; after it a refused login restores again",
            )
        } finally {
            RestorableQuarantines.clearForTests()
        }
    }

    /** The removals [settings] announces: the recorded reason and the restore generation the listener derives. */
    private fun recordRemovals(settings: AuthSettings): MutableList<Pair<TokenRemovalReason, Long?>> {
        val observed = mutableListOf<Pair<TokenRemovalReason, Long?>>()
        settings.addPropertyChangeListener(
            TOKEN_PROPERTY,
            PropertyChangeListener { event ->
                if (event.newValue == null) observed += settings.lastTokenRemovalReason() to restoreGenerationFor(event, settings)
            },
        )
        return observed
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
