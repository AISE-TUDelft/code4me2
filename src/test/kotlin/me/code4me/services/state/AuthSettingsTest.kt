package me.code4me.services.state

import com.intellij.credentialStore.generateServiceName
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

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

    /**
     * Issue 26 changed the reused-token case: storing the token already stored is the same login
     * (the same token is the same account's login), not a newer one, so the deferred work still
     * runs. A newer login with another token, and a sign-in after a sign-out with the old token
     * (the test above), still skip it.
     */
    @Test
    fun `deferred signed-in work skips a signed-out state and a newer login, not the same login stored again`() {
        val signedOut = AuthSettings(null, null, null) { }
        var workRan = false
        assertFalse(signedOut.runIfSignedIn(signedOut.tokenGeneration()) { workRan = true })
        assertFalse(workRan)

        for ((replacement, newerLogin) in listOf("new-token" to true, "old-token" to false)) {
            val settings = AuthSettings(null, null, "old-token") { }
            val erasedGeneration = settings.tokenGeneration()
            assertTrue(settings.runIfSignedIn(erasedGeneration) { workRan = true })
            assertTrue(workRan)

            workRan = false
            settings.setToken(replacement)
            assertEquals(!newerLogin, settings.runIfSignedIn(erasedGeneration) { workRan = true }, replacement)
            assertEquals(!newerLogin, workRan, replacement)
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

    /**
     * Seen on Windows: a sign-in at 09:33:54 reached `c.kdbx` only at 10:01:58, so an IDE killed
     * in between would have started signed out. Storing the token asks for the save at once.
     */
    @Test
    fun `signing in stores the token and then asks for it to be written to disk at once`() {
        val events = mutableListOf<String>()
        val settings =
            AuthSettings(null, null, null, secureDataRemover = { }, persistRemoval = { events += "save" }) { events += "store $it" }

        settings.setToken("new-token")

        assertEquals(listOf("store new-token", "save"), events)
        assertEquals("new-token", settings.getToken())
    }

    /**
     * Seen on Windows: opening the profile page, which stores the name and email it has just
     * fetched, was followed by two settings saves although nothing had changed.
     */
    @Test
    fun `an unchanged name or email asks for no save, a changed one does`() {
        var saves = 0
        val stored = mutableListOf<String>()
        val settings =
            AuthSettings(
                "Ada",
                "ada@example.org",
                "token",
                secureDataRemover = { },
                persistRemoval = { saves++ },
                userInfoWriter = { _, value -> stored += value },
            ) { }

        settings.setUserName("Ada")
        settings.setUserEmail("ada@example.org")
        assertEquals(0, saves)

        settings.setUserName("Ada L.")
        assertEquals(1, saves)
        settings.setUserEmail("ada@example.com")
        assertEquals(2, saves)
        // The value itself is stored every time, as before.
        assertEquals(listOf("Ada", "ada@example.org", "Ada L.", "ada@example.com"), stored)
    }

    @Test
    fun `a failed save request still signs in`() {
        val settings =
            AuthSettings(null, null, null, secureDataRemover = { }, persistRemoval = { error("no pooled thread") }) { }

        settings.setToken("new-token")

        assertEquals("new-token", settings.getToken())
        assertEquals(1, settings.tokenGeneration())
    }

    @Test
    fun `save requests waiting for a pooled thread share one save, and a later one gets its own`() {
        val pooled = mutableListOf<Runnable>()
        var saves = 0
        val application = fakeApplication(pooled) { saves++ }

        // A sign-in: token, name and email, one after the other.
        repeat(3) { AuthState.saveCredentialStoreSoon(application) }
        assertEquals(1, pooled.size)
        pooled.removeAt(0).run()
        assertEquals(1, saves)

        AuthState.saveCredentialStoreSoon(application)
        assertEquals(1, pooled.size)
        pooled.removeAt(0).run()
        assertEquals(2, saves)
    }

    @Test
    fun `saves run one at a time, and requests made while one runs share the next`() {
        val pooled = CopyOnWriteArrayList<Runnable>()
        val running = AtomicInteger()
        val mostAtOnce = AtomicInteger()
        val saves = AtomicInteger()
        val firstSaveBegan = CountDownLatch(1)
        val letFirstSaveEnd = CountDownLatch(1)
        val application = fakeApplication(pooled) {
            mostAtOnce.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            if (saves.incrementAndGet() == 1) {
                firstSaveBegan.countDown()
                letFirstSaveEnd.await(30, TimeUnit.SECONDS)
            }
            running.decrementAndGet()
        }
        val workers = mutableListOf<Thread>()
        try {
            // A sign-in whose pooled thread is quicker than the next setter: the token's save
            // has already begun when the name and then the email are stored.
            AuthState.saveCredentialStoreSoon(application)
            workers += thread { pooled.removeAt(0).run() }
            assertTrue(firstSaveBegan.await(30, TimeUnit.SECONDS))

            AuthState.saveCredentialStoreSoon(application)
            assertEquals(1, pooled.size, "a request made after a save began gets its own save")
            val second = thread { pooled.removeAt(0).run() }
            workers += second
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (second.state != Thread.State.WAITING && second.isAlive && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals(Thread.State.WAITING, second.state, "the second save waits for the first to end")
            assertEquals(1, saves.get())

            AuthState.saveCredentialStoreSoon(application)
            assertEquals(0, pooled.size, "a request made while a save waits shares that save")
        } finally {
            letFirstSaveEnd.countDown()
            workers.forEach { it.join(30_000) }
        }

        assertEquals(2, saves.get())
        assertEquals(1, mostAtOnce.get(), "two settings saves at once collide on the same file on Windows")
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
    fun `nothing is written while the IDE does not allow saving, and a cancelled save is not thrown`() {
        val pooled = mutableListOf<Runnable>()
        var saves = 0
        val requested = AtomicInteger()
        // The fake's saveSettings() skips the write while saving is not allowed, as the platform's
        // ApplicationImpl.saveSettings() does; asking the internal isSaveAllowed() throws.
        AuthState.saveCredentialStoreSoon(fakeApplication(pooled, saveAllowed = false, requested = requested) { saves++ })
        pooled.single().run()
        assertEquals(1, requested.get(), "the save is asked of the platform, which decides whether saving is allowed")
        assertEquals(0, saves)

        val cancelled = mutableListOf<Runnable>()
        AuthState.saveCredentialStoreSoon(
            fakeApplication(cancelled) { throw java.util.concurrent.CancellationException("save cancelled") },
        )
        cancelled.single().run()
    }

    /**
     * Issue 06: a macOS Keychain item trusts only the application that created it, and the
     * item name every JetBrains IDE (and the sandbox IDE) shared made the next IDE that read it
     * ask for the login password at start-up.
     */
    @Test
    fun `each IDE product and a sandbox IDE store the sign-in under their own item, never the shared legacy one`() {
        val legacy = generateServiceName(AUTH_STATE_NAME, TOKEN_PROPERTY)
        val intellij = AuthState.credentialServiceName(TOKEN_PROPERTY, AuthState.credentialScopeOf("IU", sandbox = false))
        val pycharm = AuthState.credentialServiceName(TOKEN_PROPERTY, AuthState.credentialScopeOf("PY", sandbox = false))
        val sandbox = AuthState.credentialServiceName(TOKEN_PROPERTY, AuthState.credentialScopeOf("IU", sandbox = true))

        assertEquals(generateServiceName("me.code4me.credentials.IU", TOKEN_PROPERTY), intellij)
        assertEquals(generateServiceName("me.code4me.credentials.IU-sandbox", TOKEN_PROPERTY), sandbox)
        assertEquals(4, setOf(legacy, intellij, pycharm, sandbox).size, "every scope has its own item: $intellij, $pycharm, $sandbox")
        // Stable for one product, so a restart or an IDE update finds the sign-in again.
        assertEquals(intellij, AuthState.credentialServiceName(TOKEN_PROPERTY, AuthState.credentialScopeOf("IU", sandbox = false)))
        // Each stored value has its own item within a scope.
        val email = AuthState.credentialServiceName(USER_EMAIL_PROPERTY, AuthState.credentialScopeOf("IU", sandbox = false))
        assertTrue(email != intellij)

        assertEquals("unknown", AuthState.credentialScopeOf(null, sandbox = false))
        assertEquals("unknown-sandbox", AuthState.credentialScopeOf("  ", sandbox = true))
        assertEquals("IU", AuthState.credentialScopeOf("I U—\n", sandbox = false), "only letters and digits are kept")
    }

    @Test
    fun `the plugin's credential attributes never name the legacy shared item`() {
        val name = AuthState.createCredentialAttributes(TOKEN_PROPERTY).serviceName

        assertTrue(name != generateServiceName(AUTH_STATE_NAME, TOKEN_PROPERTY), name)
        assertTrue(name.startsWith("IntelliJ Platform me.code4me.credentials."), name)
        assertTrue(name.endsWith(TOKEN_PROPERTY), name)
    }

    @Test
    fun `only an IDE the Gradle plugin started counts as a sandbox IDE`() {
        assertTrue(AuthState.isSandboxIde { if (it == "idea.required.plugins.id") "me.code4me" else null })
        assertFalse(AuthState.isSandboxIde { null })
        assertFalse(AuthState.isSandboxIde { if (it == "idea.required.plugins.id") " " else null })
    }

    /**
     * An [Application] that queues [Application.executeOnPooledThread] tasks in [pooled], runs
     * [saveSettings] for [Application.saveSettings] only when [saveAllowed] (the platform's
     * `ApplicationImpl.saveSettings()` checks its own save-allowed flag the same way), fails on
     * the internal `isSaveAllowed()` and ignores other calls without a result (`invokeLater`).
     */
    private fun fakeApplication(
        pooled: MutableList<Runnable>,
        saveAllowed: Boolean = true,
        requested: AtomicInteger = AtomicInteger(),
        saveSettings: () -> Unit,
    ): Application =
        Proxy.newProxyInstance(Application::class.java.classLoader, arrayOf(Application::class.java)) { _, method, args ->
            when (method.name) {
                "executeOnPooledThread" -> {
                    pooled += args!![0] as Runnable
                    CompletableFuture.completedFuture(null)
                }
                "saveSettings" -> {
                    requested.incrementAndGet()
                    if (saveAllowed) saveSettings() else null
                }
                "isSaveAllowed" -> throw AssertionError("Application.isSaveAllowed() is internal API and must not be called")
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
