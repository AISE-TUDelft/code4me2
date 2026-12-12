package me.code4me.services.app

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import me.code4me.research.spool.RestorableQuarantines
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.TOKEN_PROPERTY
import me.code4me.services.state.TokenRemovalReason
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.beans.PropertyChangeListener
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CompletableFuture

/**
 * A server switch signs out ([signOutForServerChange]). While nobody is signed in it removes no
 * token and fires no event, yet what a refused login on the old server left must end with it:
 * switching back and signing in again restores nothing.
 */
class AppServiceServerChangeTest {
    @BeforeEach
    fun setUp() = RestorableQuarantines.clearForTests()

    @AfterEach
    fun tearDown() = RestorableQuarantines.clearForTests()

    @Test
    fun `a server switch while signed out ends every restore`() {
        val root = Files.createTempDirectory("server-change")
        val live = root.resolve("spool-e")
        val copy = Files.createDirectories(root.resolve("spool-e-quarantine-1"))
        // A refused login on the old server removed the token; its grant is bound to the next sign-in.
        val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }) { }
        withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }
        val next = settings.tokenGeneration() + 1
        fun grant() = RestorableQuarantines.grant(copy, live, "e", "ctx", "https://old.example", next, RestorableQuarantines.eraseEpoch())
        assertTrue(grant())
        var events = 0
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { events++ })

        withoutOpenProjects { signOutForServerChange(settings) }

        assertEquals(0, events, "nothing was signed in")
        assertEquals(0, RestorableQuarantines.size())
        assertFalse(grant(), "not even by a cleanup still to run")
    }

    @Test
    fun `a server switch while signed in removes the login as a sign-out`() {
        val settings = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }) { }
        val reasons = mutableListOf<TokenRemovalReason>()
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { reasons += settings.lastTokenRemovalReason() })

        withoutOpenProjects { signOutForServerChange(settings) }
        // A background call that got a 401 from the old server afterwards changes nothing.
        withoutOpenProjects { settings.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }

        assertEquals(listOf(TokenRemovalReason.SIGN_OUT), reasons)
        assertFalse(settings.isAuthenticated())
    }

    /** Runs [action] with an application that has no open project (clearUserData walks them). */
    private fun withoutOpenProjects(action: () -> Unit) {
        mockkStatic(ProjectManager::class, ApplicationManager::class)
        try {
            val projects = mockk<ProjectManager>()
            every { projects.openProjects } returns emptyArray()
            every { ProjectManager.getInstance() } returns projects
            every { ApplicationManager.getApplication() } returns
                Proxy.newProxyInstance(Application::class.java.classLoader, arrayOf(Application::class.java)) { _, method, _ ->
                    when {
                        method.name == "executeOnPooledThread" -> CompletableFuture.completedFuture(null)
                        method.returnType == Void.TYPE -> null
                        method.returnType == java.lang.Boolean.TYPE -> false
                        else -> throw UnsupportedOperationException(method.name)
                    }
                } as Application
            action()
        } finally {
            unmockkAll()
        }
    }
}
