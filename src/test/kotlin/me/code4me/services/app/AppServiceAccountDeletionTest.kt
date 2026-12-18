package me.code4me.services.app

import me.code4me.api.generated.infrastructure.ClientError
import me.code4me.api.generated.infrastructure.ClientException
import me.code4me.services.state.AuthSettings
import me.code4me.services.state.TokenRemovalReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class AppServiceAccountDeletionTest {
    @Test
    fun `new login during deletion preserves its session`() {
        for (replacement in listOf("new-token", "old-token")) {
            var persistedToken: String? = null
            val authState = AuthSettings(null, null, "old-token") { persistedToken = it }
            val generation = authState.tokenGeneration()
            var cookiesCleared = false

            val cleared = deleteAccountAndClearLocalSession(
                authState,
                generation,
                { authState.setToken(replacement) },
                { cookiesCleared = true },
            )

            assertFalse(cleared)
            assertFalse(cookiesCleared)
            assertEquals(replacement, authState.getToken())
            assertEquals(replacement, persistedToken)
        }
    }

    @Test
    fun `stale UI deletion does not send a request`() {
        val authState = AuthSettings(null, null, "old-token") { }
        val generation = authState.tokenGeneration()
        authState.setToken("new-token")
        var requestSent = false
        var localDataCleared = false

        assertThrows(IllegalStateException::class.java) {
            deleteAccountAndClearLocalSession(
                authState,
                generation,
                { requestSent = true },
                { },
                { localDataCleared = true },
            )
        }
        assertFalse(requestSent)
        assertFalse(localDataCleared)
        assertEquals("new-token", authState.getToken())
    }

    @Test
    fun `concurrent login cannot change the token sent by deletion`() {
        val authState = AuthSettings(null, null, "old-token") { }
        val generation = authState.tokenGeneration()
        val loginAttempted = CountDownLatch(1)
        val loginFinished = CountDownLatch(1)
        val observedToken = AtomicReference<String?>()
        lateinit var loginThread: Thread

        val cleared = deleteAccountAndClearLocalSession(
            authState,
            generation,
            {
                loginThread = Thread {
                    loginAttempted.countDown()
                    authState.setToken("new-token")
                    loginFinished.countDown()
                }.also { it.start() }
                assertTrue(loginAttempted.await(2, TimeUnit.SECONDS))
                assertTrue(waitUntilBlocked(loginThread))
                observedToken.set(authState.getToken())
            },
            { },
            { },
        )

        loginThread.join(2_000)
        assertTrue(cleared)
        assertTrue(loginFinished.await(2, TimeUnit.SECONDS))
        assertEquals("old-token", observedToken.get())
        assertEquals("new-token", authState.getToken())
    }

    @Test
    fun `a deletion begins a sign-out before the request is sent`() {
        val events = mutableListOf<String>()
        val authState = AuthSettings(null, null, "old-token", onSignOutBegun = { events += "sign-out begun" }) { }

        val cleared = deleteAccountAndClearLocalSession(
            authState,
            authState.tokenGeneration(),
            { events += "deleted" },
            { events += "cookies" },
            { events += "token removed" },
        )

        assertTrue(cleared)
        assertEquals(listOf("sign-out begun", "deleted", "cookies", "token removed"), events)
    }

    /**
     * The server may complete a deletion whose response never arrives. The sign-out has begun
     * anyway, so the 401 the next background call gets removes the login as a sign-out.
     */
    @Test
    fun `a deletion whose request fails has still begun the sign-out`() {
        var begun = 0
        val authState = AuthSettings(null, null, "old-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { begun++ }) { }

        assertThrows(java.net.SocketTimeoutException::class.java) {
            deleteAccountAndClearLocalSession(authState, authState.tokenGeneration(), { throw java.net.SocketTimeoutException("no response") }, { }, { })
        }

        assertEquals(1, begun)
        assertEquals("old-token", authState.getToken(), "nothing removed locally")
        withoutOpenProjects { authState.clearUserData(TokenRemovalReason.LOGIN_REFUSED) }
        assertEquals(TokenRemovalReason.SIGN_OUT, authState.lastTokenRemovalReason())
    }

    /** Runs [action] with an application that has no open project (clearUserData walks them). */
    private fun withoutOpenProjects(action: () -> Unit) {
        io.mockk.mockkStatic(com.intellij.openapi.project.ProjectManager::class, com.intellij.openapi.application.ApplicationManager::class)
        try {
            val projects = io.mockk.mockk<com.intellij.openapi.project.ProjectManager>()
            io.mockk.every { projects.openProjects } returns emptyArray()
            io.mockk.every { com.intellij.openapi.project.ProjectManager.getInstance() } returns projects
            io.mockk.every { com.intellij.openapi.application.ApplicationManager.getApplication() } returns
                java.lang.reflect.Proxy.newProxyInstance(
                    com.intellij.openapi.application.Application::class.java.classLoader,
                    arrayOf(com.intellij.openapi.application.Application::class.java),
                ) { _, method, _ -> if (method.returnType == Void.TYPE) null else throw UnsupportedOperationException(method.name) }
                    as com.intellij.openapi.application.Application
            action()
        } finally {
            io.mockk.unmockkAll()
        }
    }

    @Test
    fun `refused deletion surfaces the server's reason`() {
        val reason = "This account owns research studies. Transfer or delete them before deleting the account."

        assertEquals(reason, accountDeletionRefusal(clientError(409, """{"message":"$reason"}""")))
        assertNull(accountDeletionRefusal(clientError(401, """{"message":"Not authenticated"}""")))
        assertNull(accountDeletionRefusal(clientError(409, "not json")))
        assertNull(accountDeletionRefusal(clientError(409, """{"message":"  "}""")))
        assertNull(accountDeletionRefusal(ClientException("Client error : 409", 409, null)))
    }

    private fun clientError(
        statusCode: Int,
        body: String,
    ): ClientException =
        ClientException(
            "Client error : $statusCode",
            statusCode,
            ClientError<Any>(body = body, statusCode = statusCode),
        )

    private fun waitUntilBlocked(thread: Thread): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            if (thread.state == Thread.State.BLOCKED) return true
            Thread.yield()
        }
        return false
    }
}
