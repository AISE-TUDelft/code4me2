package me.code4me.services.state

import me.code4me.services.app.signOutAfterServerChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable
import java.beans.PropertyChangeListener
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Issue 23 items 4 and 5: the order of credential-store work (`CredentialStoreQueue`) and of the
 * sign-out of a server switch (`signOutAfterServerChange`), from the two round-3 reviews.
 */
class CredentialQueueOrderTest {
    private fun queue(
        onUiThread: Boolean = false,
        uiWaitMs: Long = 200,
    ) = CredentialStoreQueue(
        executorFactory = { Executors.newSingleThreadExecutor() },
        onUiThread = { onUiThread },
        uiWaitNanos = TimeUnit.MILLISECONDS.toNanos(uiWaitMs),
    )

    /** 5b (Gemini M2.2): a write that passed the "nothing queued" check must not land after a removal queued meanwhile. */
    @Test
    fun `a removal queued while a store write is in progress runs after it`() {
        val queue = queue()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val writer =
            Thread {
                queue.inOrder {
                    inside.countDown()
                    release.await(30, TimeUnit.SECONDS)
                    order += "write"
                }
            }
        writer.start()
        assertTrue(inside.await(30, TimeUnit.SECONDS))

        queue.later { order += "remove" }
        Thread.sleep(200)
        release.countDown()
        writer.join(30_000)
        assertTrue(queue.drain(TimeUnit.SECONDS.toNanos(30)))

        assertEquals(listOf("write", "remove"), order.toList())
    }

    /** 5c (Gemini M2.3, Opus L5): the UI thread never waits on the queue without a bound. */
    @Test
    fun `on the UI thread a call waits for queued work only up to its bound and then neither reads nor writes`() {
        val queue = queue(onUiThread = true, uiWaitMs = 200)
        val stuck = CountDownLatch(1)
        queue.later { stuck.await(30, TimeUnit.SECONDS) } // e.g. a KeePass dialog that needs the UI thread
        var ran = false

        assertTimeoutPreemptively(Duration.ofSeconds(5)) {
            assertThrows(CredentialStoreBusyException::class.java) { queue.inOrder { ran = true } }
        }

        assertFalse(ran, "the operation ran although it could not be ordered")
        stuck.countDown()
        assertTrue(queue.drain(TimeUnit.SECONDS.toNanos(30)))
        assertEquals(1, queue.inOrder { 1 })
    }

    /**
     * Issue 24 (found by the 20-run loop of this round): the UI thread waited on the queue's condition,
     * which re-takes the store lock before returning; a queued task that started meanwhile holds that
     * lock while it runs, so the bound was not kept and, once the task ended, the operation ran.
     */
    @Test
    fun `the UI-thread bound holds while a queued task that started during the wait is running`() {
        val gate = CountDownLatch(1)
        val running = CountDownLatch(1)
        val stuck = CountDownLatch(1)
        val queue =
            CredentialStoreQueue(
                // The queued task starts only when the test opens the gate: after the UI call began waiting.
                executorFactory = { java.util.concurrent.Executor { task -> Thread { gate.await(30, TimeUnit.SECONDS); task.run() }.start() } },
                onUiThread = { true },
                uiWaitNanos = TimeUnit.MILLISECONDS.toNanos(300),
            )
        queue.later {
            running.countDown()
            stuck.await(30, TimeUnit.SECONDS)
        }
        var ran = false
        var outcome: Throwable? = null
        val ui =
            Thread {
                outcome = runCatching { queue.inOrder { ran = true } }.exceptionOrNull()
            }
        try {
            ui.start()
            Thread.sleep(100) // the UI call is waiting for the queue now
            gate.countDown()
            assertTrue(running.await(30, TimeUnit.SECONDS))
            ui.join(5_000)
            assertFalse(ui.isAlive, "the UI thread waited past its bound while a queued task ran")
            assertTrue(outcome is CredentialStoreBusyException, "got $outcome")
            assertFalse(ran)
        } finally {
            stuck.countDown()
            ui.join(30_000)
        }
        assertFalse(ran, "the operation ran after the bound had passed")
    }

    /** 5c: an interrupted wait keeps the interrupt and reads as busy. */
    @Test
    fun `an interrupted wait keeps the interrupt flag`() {
        val queue = queue()
        val stuck = CountDownLatch(1)
        queue.later { stuck.await(30, TimeUnit.SECONDS) }
        var interruptKept = false
        var failure: Throwable? = null
        val waiter =
            Thread {
                try {
                    queue.inOrder { "read" }
                } catch (t: Throwable) {
                    failure = t
                    interruptKept = Thread.currentThread().isInterrupted
                }
            }
        waiter.start()
        Thread.sleep(200)
        waiter.interrupt()
        waiter.join(30_000)
        stuck.countDown()

        assertTrue(failure is CredentialStoreBusyException, "got $failure")
        assertTrue(interruptKept, "the interrupt was swallowed")
    }

    /** 5c: what a stored-login read on the UI thread gets on a timeout: busy, never "no login". */
    @Test
    fun `a read that could not be ordered is never reported as no stored login`() {
        val busy = queue(onUiThread = true, uiWaitMs = 100)
        val stuck = CountDownLatch(1)
        busy.later { stuck.await(30, TimeUnit.SECONDS) }
        val shared = credentialStoreQueue
        credentialStoreQueue = busy
        try {
            assertThrows(CredentialStoreBusyException::class.java) { AuthState.getAuthToken(TOKEN_PROPERTY) }
            assertThrows(CredentialStoreBusyException::class.java) { AuthState.getUserInfo(USER_NAME_PROPERTY) }
        } finally {
            credentialStoreQueue = shared
            stuck.countDown()
        }
    }

    /** 5d (Opus L5): what is queued is written before the application exits. */
    @Test
    fun `queued removals are flushed when asked to (application shutdown)`() {
        val queue = queue()
        var done = false
        queue.later {
            Thread.sleep(300)
            done = true
        }

        assertTrue(queue.drain(TimeUnit.SECONDS.toNanos(30)))
        assertTrue(done)
    }

    /** 5a (Gemini M2.1): a store call a sign-out listener makes runs after the sign-out's removals. */
    @Test
    fun `a listener's store call during a sign-out on the UI thread runs after the removals`() {
        val queue = queue()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val settings =
            AuthSettings(
                "Participant", "participant@example.org", "old-token",
                secureDataRemover = { order += "remove $it" },
                persistRemoval = { },
                onSignOutBegun = { },
                onUiThread = { true },
                deferStoreWrite = { queue.later(it) },
            ) { }
        val started = CountDownLatch(1)
        val stuck = CountDownLatch(1)
        // Something slow ahead in the queue, so the removals cannot have run yet when the listener fires.
        queue.later {
            started.countDown()
            stuck.await(30, TimeUnit.SECONDS)
        }
        assertTrue(started.await(30, TimeUnit.SECONDS))
        settings.addPropertyChangeListener(TOKEN_PROPERTY, PropertyChangeListener { Thread { queue.inOrder { order += "listener" } }.start() })

        settings.clearUserData()
        Thread.sleep(200)
        stuck.countDown()
        assertTrue(queue.drain(TimeUnit.SECONDS.toNanos(30)))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while ("listener" !in order && System.nanoTime() < deadline) Thread.sleep(10)

        assertEquals("listener", order.last(), "the listener's store call ran before the removals: $order")
        assertTrue(order.containsAll(listOf("remove $TOKEN_PROPERTY", "remove $USER_NAME_PROPERTY")), order.toString())
    }

    /** 5b (Gemini M2.2): a profile write in progress never puts the old name back after a sign-out. */
    @Test
    fun `a name being stored while the user signs out is not kept`() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val settings =
            AuthSettings(
                null, null, "old-token",
                userInfoWriter = { _, _ ->
                    writing.countDown()
                    release.await(30, TimeUnit.SECONDS)
                },
                secureDataRemover = { },
                persistRemoval = { },
                onSignOutBegun = { },
                onUiThread = { false },
            ) { }
        val writer = Thread { settings.setUserName("Old Server Name") }
        writer.start()
        assertTrue(writing.await(30, TimeUnit.SECONDS))
        val signOut = Thread { settings.clearUserData() }
        signOut.start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (signOut.isAlive && signOut.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(5)
        release.countDown()
        writer.join(30_000)
        signOut.join(30_000)

        assertNull(settings.getUserName(), "the old server's name came back after the sign-out")
        assertNull(settings.getToken())
    }

    /** Item 4 (Gemini M1, Opus L5): a sign-in made while the switch's sign-out checks the generation is never wiped. */
    @Test
    fun `a sign-in made while the server switch signs out a login not loaded yet is kept`() {
        val settings = AuthSettings(null, null, "old-server-token", secureDataRemover = { }, persistRemoval = { }, onSignOutBegun = { }) { }
        var signOutThread: Thread? = null

        // The test holds the settings' monitor, as a sign-in in progress does.
        synchronized(settings) {
            signOutAfterServerChange(
                onUiThread = true,
                loaded = null,
                load = { settings },
                inBackground = { task -> Thread(task, "server-switch-sign-out").also { signOutThread = it }.start() },
            )
            val thread = signOutThread!!
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (thread.state != Thread.State.BLOCKED && thread.isAlive && System.nanoTime() < deadline) Thread.sleep(5)
            // The new server's sign-in completes while the sign-out waits.
            settings.setToken("new-server-token")
        }
        signOutThread!!.join(30_000)

        assertEquals("new-server-token", settings.getToken(), "the new server's sign-in was wiped")
    }

    @Test
    fun `the UI-thread bound is short and positive`() {
        assertTrue(CredentialStoreQueue.UI_WAIT_NANOS in TimeUnit.MILLISECONDS.toNanos(100)..TimeUnit.SECONDS.toNanos(5))
        assertTimeoutPreemptively(Duration.ofSeconds(5), Executable { queue().inOrder { } })
    }
}
