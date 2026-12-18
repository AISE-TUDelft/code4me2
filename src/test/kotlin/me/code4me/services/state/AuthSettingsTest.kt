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
