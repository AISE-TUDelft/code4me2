package me.code4me.lifecycle

import me.code4me.services.app.publishSessionReady
import me.code4me.services.state.TokenRemovalReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.ArrayDeque

class AcpLoginReconciliationServiceTest {
    @Test
    fun `preparation feedback stays through retries and clears on readiness or logout`() {
        val scheduler = ManualScheduler()
        val feedback = mutableListOf<Boolean>()
        var ready = false
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = { if (ready) ReconciliationAttemptResult.COMPLETE else ReconciliationAttemptResult.RETRY },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1L),
            onPreparingChanged = feedback::add,
        )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        scheduler.runNextDelay()
        assertEquals(listOf(true), feedback)

        ready = true
        controller.trigger()
        scheduler.runImmediate()
        assertEquals(listOf(true, false), feedback)

        controller.authenticationChanged(false)
        controller.authenticationChanged(true)
        controller.dispose()
        assertEquals(listOf(true, false, false, false, true, false), feedback)
    }

    @Test
    fun `reconciler acquisitions do not create cross-project retry storms`() {
        val firstScheduler = ManualScheduler()
        val secondScheduler = ManualScheduler()
        lateinit var first: AcpLoginReconciliationController
        lateinit var second: AcpLoginReconciliationController
        val listeners = mutableListOf<() -> Unit>()
        var firstAttempts = 0
        var secondAttempts = 0
        first = AcpLoginReconciliationController(
            firstScheduler,
            attempt = {
                firstAttempts++
                publishSessionReady(publish = false, listeners)
                ReconciliationAttemptResult.RETRY
            },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1_000L),
        )
        second = AcpLoginReconciliationController(
            secondScheduler,
            attempt = {
                secondAttempts++
                publishSessionReady(publish = false, listeners)
                ReconciliationAttemptResult.RETRY
            },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1_000L),
        )
        listeners += first::trigger
        listeners += second::trigger

        first.start(initiallyAuthenticated = true)
        second.start(initiallyAuthenticated = true)
        firstScheduler.runImmediate()
        secondScheduler.runImmediate()

        assertEquals(1, firstAttempts)
        assertEquals(1, secondAttempts)
        assertFalse(firstScheduler.hasImmediate())
        assertFalse(secondScheduler.hasImmediate())
        assertEquals(1, firstScheduler.activeDelayedCount())
        assertEquals(1, secondScheduler.activeDelayedCount())
    }

    @Test
    fun `session readiness expedites a delayed retry and healthy setup stays quiet`() {
        val scheduler = ManualScheduler()
        var ready = false
        var attempts = 0
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    if (ready) ReconciliationAttemptResult.COMPLETE else ReconciliationAttemptResult.RETRY
                },
                cleanup = { _, _ -> },
                retryDelaysMs = listOf(1_000L),
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        assertEquals(1, attempts)
        assertEquals(1, scheduler.activeDelayedCount())

        ready = true
        controller.trigger()
        scheduler.runImmediate()
        assertEquals(2, attempts)
        assertEquals(0, scheduler.activeDelayedCount())

        controller.trigger()
        controller.trigger()
        assertFalse(scheduler.hasImmediate(), "a completed auth generation must ignore duplicate signals")
    }

    @Test
    fun `transient failures keep retrying beyond the old seconds-only window`() {
        val scheduler = ManualScheduler()
        var attempts = 0
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    ReconciliationAttemptResult.RETRY
                },
                cleanup = { _, _ -> },
                retryDelaysMs = listOf(1L, 2L, 5L),
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        repeat(6) { scheduler.runNextDelay() }

        assertEquals(7, attempts)
        assertEquals(1, scheduler.activeDelayedCount(), "retry remains armed at the capped delay")
        assertEquals(listOf(1L, 2L, 5L, 5L, 5L, 5L, 5L), scheduler.recordedDelays)
    }

    @Test
    fun `duplicate triggers while running coalesce into one follow-up`() {
        val scheduler = ManualScheduler()
        lateinit var controller: AcpLoginReconciliationController
        var attempts = 0
        controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    if (attempts == 1) {
                        controller.trigger()
                        controller.trigger()
                        ReconciliationAttemptResult.RETRY
                    } else {
                        ReconciliationAttemptResult.COMPLETE
                    }
                },
                cleanup = { _, _ -> },
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        assertTrue(scheduler.hasImmediate())
        scheduler.runImmediate()

        assertEquals(2, attempts)
        assertFalse(scheduler.hasImmediate())
        assertEquals(0, scheduler.activeDelayedCount())
    }

    @Test
    fun `logout and later login create a new completed generation`() {
        val scheduler = ManualScheduler()
        val events = mutableListOf<String>()
        var attempts = 0
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    events += "attempt-$attempts"
                    ReconciliationAttemptResult.COMPLETE
                },
                cleanup = { _, _ -> events += "cleanup" },
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        controller.authenticationChanged(false)
        assertEquals(listOf("attempt-1"), events, "auth callbacks must not run cleanup inline")
        scheduler.runImmediate()
        controller.authenticationChanged(true)
        scheduler.runImmediate()

        assertEquals(listOf("attempt-1", "cleanup", "attempt-2"), events)
    }

    @Test
    fun `stale completion cleans up before the next login generation starts`() {
        val scheduler = ManualScheduler()
        val events = mutableListOf<String>()
        lateinit var controller: AcpLoginReconciliationController
        var attempts = 0
        controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    events += "attempt-$attempts-start"
                    if (attempts == 1) {
                        controller.authenticationChanged(false)
                        controller.authenticationChanged(true)
                    }
                    events += "attempt-$attempts-end"
                    ReconciliationAttemptResult.COMPLETE
                },
                cleanup = { _, _ -> events += "cleanup" },
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()

        assertEquals(listOf("attempt-1-start", "attempt-1-end", "cleanup"), events)
        assertTrue(scheduler.hasImmediate(), "the newer generation starts only after stale cleanup")
        scheduler.runImmediate()
        assertEquals(
            listOf("attempt-1-start", "attempt-1-end", "cleanup", "attempt-2-start", "attempt-2-end"),
            events,
        )
    }

    @Test
    fun `disposal cancels retry and rejects later triggers`() {
        val scheduler = ManualScheduler()
        var attempts = 0
        var cleanups = 0
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    ReconciliationAttemptResult.RETRY
                },
                cleanup = { _, _ -> cleanups++ },
                retryDelaysMs = listOf(1L),
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        controller.dispose()
        controller.trigger()

        assertEquals(1, attempts)
        assertEquals(1, cleanups)
        assertEquals(0, scheduler.activeDelayedCount())
        assertTrue(scheduler.disposed)
    }

    @Test
    fun `cleanup failure cannot strand the next login generation`() {
        val scheduler = ManualScheduler()
        var attempts = 0
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    ReconciliationAttemptResult.COMPLETE
                },
                cleanup = { _, _ -> error("cleanup failed") },
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        controller.authenticationChanged(false)
        scheduler.runImmediate()
        controller.authenticationChanged(true)
        scheduler.runImmediate()

        assertEquals(2, attempts)
    }

    @Test
    fun `auth-change cleanup quarantines while plain disposal does not`() {
        val scheduler = ManualScheduler()
        val cleanups = mutableListOf<Boolean>()
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = { ReconciliationAttemptResult.COMPLETE },
                cleanup = { quarantine, _ -> cleanups += quarantine },
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        controller.authenticationChanged(false)
        scheduler.runImmediate()

        assertEquals(listOf(true), cleanups, "a logout cleanup must quarantine the spool")

        controller.dispose()

        assertEquals(listOf(true, false), cleanups, "plain project disposal must not quarantine")
        assertTrue(scheduler.disposed)
    }

    @Test
    fun `disposal during a running attempt cleans up once without quarantine`() {
        val scheduler = ManualScheduler()
        lateinit var controller: AcpLoginReconciliationController
        val cleanups = mutableListOf<Boolean>()
        var attempts = 0
        controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    controller.dispose()
                    ReconciliationAttemptResult.RETRY
                },
                cleanup = { quarantine, _ -> cleanups += quarantine },
                retryDelaysMs = listOf(1L),
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()

        assertEquals(1, attempts)
        assertEquals(listOf(false), cleanups, "disposal must clean up exactly once, without quarantine")
        assertTrue(scheduler.disposed)
        assertEquals(0, scheduler.activeDelayedCount(), "no retry may stay queued after disposal")
        assertFalse(scheduler.hasImmediate())
    }

    @Test
    fun `thrown errors still arm the retry`() {
        val scheduler = ManualScheduler()
        var attempts = 0
        val controller =
            AcpLoginReconciliationController(
                scheduler,
                attempt = {
                    attempts++
                    throw AssertionError("attempt failed hard")
                },
                cleanup = { _, _ -> },
                retryDelaysMs = listOf(1_000L),
            )

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()

        assertEquals(1, attempts)
        assertEquals(listOf(1_000L), scheduler.recordedDelays)
        assertEquals(1, scheduler.activeDelayedCount(), "a thrown Error must still re-arm the retry")
    }

    /** A controller whose cleanups (quarantine flag and restore generation) are recorded. */
    private fun restoreController(
        scheduler: ManualScheduler,
        cleanups: MutableList<Pair<Boolean, Long?>>,
    ) = AcpLoginReconciliationController(
        scheduler,
        attempt = { ReconciliationAttemptResult.COMPLETE },
        cleanup = { quarantine, restoreGeneration -> cleanups += quarantine to restoreGeneration },
    )

    @Test
    fun `the token event names the generation of the sign-in that may restore the quarantined spool`() {
        // T1: a token replaced while one was stored; setToken already published generation 7.
        assertEquals(7L, restoreGenerationOf(replacedToken = "old", newToken = "new", currentGeneration = 7L, TokenRemovalReason.SIGN_OUT))
        // T2: the stored login removed after a 401 at generation 4; the next sign-in is generation 5.
        assertEquals(5L, restoreGenerationOf(replacedToken = "old", newToken = null, currentGeneration = 4L, TokenRemovalReason.LOGIN_REFUSED))
        // A deliberate sign-out, and a first sign-in, restore nothing.
        assertNull(restoreGenerationOf(replacedToken = "old", newToken = null, currentGeneration = 4L, TokenRemovalReason.SIGN_OUT))
        assertNull(restoreGenerationOf(replacedToken = null, newToken = "new", currentGeneration = 4L, TokenRemovalReason.LOGIN_REFUSED))
        assertNull(restoreGenerationOf(replacedToken = "", newToken = "new", currentGeneration = 4L, TokenRemovalReason.SIGN_OUT))
    }

    @Test
    fun `a replaced token and a refused login hand their restore generation to the cleanup`() {
        val scheduler = ManualScheduler()
        val cleanups = mutableListOf<Pair<Boolean, Long?>>()
        val controller = restoreController(scheduler, cleanups)
        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()

        // T1: generation g.
        controller.authenticationChanged(true, restoreGeneration = 2L)
        scheduler.runImmediate()
        assertEquals(listOf(true to 2L), cleanups)
        scheduler.runImmediate()

        // T2: the removal's cleanup has not run when the sign-in arrives; the sign-in keeps it (g + 1).
        controller.authenticationChanged(false, restoreGeneration = 4L)
        controller.authenticationChanged(true)
        scheduler.runImmediate()
        assertEquals(listOf(true to 2L, true to 4L), cleanups)
    }

    @Test
    fun `a deliberate sign-out, or one folded with a replacement, restores nothing`() {
        // A deliberate sign-out.
        run {
            val scheduler = ManualScheduler()
            val cleanups = mutableListOf<Pair<Boolean, Long?>>()
            val controller = restoreController(scheduler, cleanups)
            controller.start(initiallyAuthenticated = true)
            scheduler.runImmediate()
            controller.authenticationChanged(false)
            scheduler.runImmediate()
            assertEquals(listOf(true to null), cleanups)
        }
        // A sign-out, a sign-in and a replacement folded into one cleanup.
        run {
            val scheduler = ManualScheduler()
            val cleanups = mutableListOf<Pair<Boolean, Long?>>()
            val controller = restoreController(scheduler, cleanups)
            controller.start(initiallyAuthenticated = true)
            scheduler.runImmediate()
            controller.authenticationChanged(false)
            controller.authenticationChanged(true)
            controller.authenticationChanged(true, restoreGeneration = 3L)
            scheduler.runImmediate()
            assertEquals(listOf(true to null), cleanups)
        }
        // A replacement, then a deliberate sign-out, folded into one cleanup.
        run {
            val scheduler = ManualScheduler()
            val cleanups = mutableListOf<Pair<Boolean, Long?>>()
            val controller = restoreController(scheduler, cleanups)
            controller.start(initiallyAuthenticated = true)
            scheduler.runImmediate()
            controller.authenticationChanged(true, restoreGeneration = 2L)
            controller.authenticationChanged(false)
            scheduler.runImmediate()
            assertEquals(listOf(true to null), cleanups)
        }
    }

    @Test
    fun `disposal never hands on a restore generation`() {
        // Disposed while a refused login's cleanup is still to run.
        val scheduler = ManualScheduler()
        val cleanups = mutableListOf<Pair<Boolean, Long?>>()
        val controller = restoreController(scheduler, cleanups)
        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        controller.authenticationChanged(false, restoreGeneration = 4L)
        controller.dispose()
        scheduler.runImmediate()
        assertEquals(listOf(true to null), cleanups)
        assertTrue(scheduler.disposed)

        // A plain disposal.
        val plainScheduler = ManualScheduler()
        val plain = mutableListOf<Pair<Boolean, Long?>>()
        val plainController = restoreController(plainScheduler, plain)
        plainController.start(initiallyAuthenticated = true)
        plainScheduler.runImmediate()
        plainController.dispose()
        assertEquals(listOf(false to null), plain)
    }

    /**
     * Issue 26 item 2: once the stored login is marked expired the preparation ends (no sticky
     * balloon) and the reconciliation asks the server nothing more: a retry waiting is cancelled
     * and session readiness does not start one. The same login stored again starts it again (a
     * new token does, as before, through its token event).
     */
    @Test
    fun `an expired login ends the preparation and the retries until the login is stored again`() {
        val scheduler = ManualScheduler()
        val feedback = mutableListOf<Boolean>()
        var attempts = 0
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = { attempts++; ReconciliationAttemptResult.RETRY },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1L),
            onPreparingChanged = feedback::add,
        )
        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        assertEquals(1, scheduler.activeDelayedCount())

        controller.loginExpired()

        assertEquals(0, scheduler.activeDelayedCount(), "the retry waiting is cancelled")
        assertEquals(listOf(true, false), feedback, "the preparation ends")
        controller.trigger()
        assertFalse(scheduler.hasImmediate(), "session readiness asks nothing while the login is expired")
        assertEquals(1, attempts)

        controller.loginConfirmed()

        assertEquals(listOf(true, false, true), feedback)
        scheduler.runImmediate()
        assertEquals(2, attempts)
    }

    @Test
    fun `an attempt with an expired login asks the server nothing, and one whose session request finds it expired completes`() {
        var acquired = 0
        assertEquals(
            ReconciliationAttemptResult.COMPLETE,
            reconcileUnlessLoginExpired(loginExpired = { true }, acquireSession = { acquired++ }) { ReconciliationAttemptResult.RETRY },
        )
        assertEquals(0, acquired, "nothing is asked with a refused login")

        var expired = false
        assertEquals(
            ReconciliationAttemptResult.COMPLETE,
            reconcileUnlessLoginExpired(
                loginExpired = { expired },
                acquireSession = {
                    expired = true // the request marked the login expired
                    throw me.code4me.api.generated.infrastructure.ClientException("Client error : 401", 401)
                },
            ) { ReconciliationAttemptResult.RETRY },
        )

        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
            reconcileUnlessLoginExpired(loginExpired = { false }, acquireSession = { throw java.io.IOException("offline") }) {
                ReconciliationAttemptResult.COMPLETE
            }
        }
        assertEquals(
            ReconciliationAttemptResult.RETRY,
            reconcileUnlessLoginExpired(loginExpired = { false }, acquireSession = { }) { ReconciliationAttemptResult.RETRY },
        )
    }

    private fun expiryEvent(expired: Boolean) =
        java.beans.PropertyChangeEvent(this, me.code4me.services.state.LOGIN_EXPIRED_PROPERTY, !expired, expired)

    /** Runs everything the scheduler holds, delays included, until it is idle (bounded). */
    private fun ManualScheduler.drain() {
        repeat(100) {
            when {
                hasImmediate() -> runImmediate()
                activeDelayedCount() > 0 -> runNextDelay()
                else -> return
            }
        }
        error("the reconciliation never went idle")
    }

    /**
     * Issue 27 item 1 (Gemini M1): an attempt that found the login expired completes; when the same
     * login is confirmed (its expiry event delivered) before that result is taken, one more attempt
     * must run, not the completion of the expired one.
     */
    @Test
    fun `a confirmation that arrives while an attempt runs leads to one more attempt`() {
        val scheduler = ManualScheduler()
        val feedback = mutableListOf<Boolean>()
        var expired = true
        var attempts = 0
        lateinit var listener: java.beans.PropertyChangeListener
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = {
                attempts++
                if (attempts == 1) {
                    // This attempt found the login expired and completes without asking; before its result is
                    // taken the participant signs in again and gets the same, still valid login back.
                    expired = false
                    listener.propertyChange(expiryEvent(false))
                }
                ReconciliationAttemptResult.COMPLETE
            },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1L),
            onPreparingChanged = feedback::add,
            isLoginExpired = { expired },
        )
        listener = loginExpiryListenerFor(controller)

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()

        assertTrue(scheduler.hasImmediate(), "the confirmation that arrived during the attempt starts no attempt")
        scheduler.drain()
        assertEquals(2, attempts)
        assertEquals(false, feedback.last(), "the preparation ends")
        controller.trigger()
        assertFalse(scheduler.hasImmediate(), "the reconciliation completed")
    }

    /**
     * Issue 27 items 1 and 2 (Gemini M1, M2): whatever order the expiry events ("expired" true,
     * "confirmed" false) reach the reconciliation in, relative to the state changes and a new
     * token, it ends as the live state says: signed in and not expired, it ran at least once after
     * the last change and completed; expired, it is stopped (no attempt waiting, no preparation
     * shown, and session readiness starts none). No event value is trusted on its own.
     */
    @Test
    fun `after any order of expiry events and a new token the reconciliation ends as the live state says`() {
        val changes = listOf("expire", "confirm", "newToken")
        fun <T> permutations(items: List<T>): List<List<T>> =
            if (items.size <= 1) listOf(items) else items.flatMap { item -> permutations(items - item).map { listOf(item) + it } }

        for (order in permutations(changes)) {
            // Each expiry event is delivered either at once or only after every change (a late delivery).
            for (lateMask in 0 until 4) {
                val scheduler = ManualScheduler()
                val feedback = mutableListOf<Boolean>()
                var expired = false
                var attemptsSinceChange = 0
                val controller = AcpLoginReconciliationController(
                    scheduler,
                    attempt = {
                        if (!expired) attemptsSinceChange++
                        ReconciliationAttemptResult.COMPLETE
                    },
                    cleanup = { _, _ -> },
                    retryDelaysMs = listOf(1L),
                    onPreparingChanged = feedback::add,
                    isLoginExpired = { expired },
                )
                val listener = loginExpiryListenerFor(controller)
                controller.start(initiallyAuthenticated = true)
                scheduler.drain()

                val late = mutableListOf<Boolean>()
                var expiryEvents = 0
                for (change in order) {
                    attemptsSinceChange = 0
                    when (change) {
                        "expire", "confirm" -> {
                            val value = change == "expire"
                            if (expired == value) continue // no change, no event
                            expired = value
                            val isLate = (lateMask shr expiryEvents) and 1 == 1
                            expiryEvents++
                            if (isLate) late += value else listener.propertyChange(expiryEvent(value))
                        }
                        "newToken" -> {
                            expired = false // a new token is a new login, never marked
                            controller.authenticationChanged(true, null)
                        }
                    }
                    scheduler.drain()
                }
                attemptsSinceChange = 0
                late.forEach { listener.propertyChange(expiryEvent(it)) }
                scheduler.drain()

                val case = "order=$order late=$lateMask"
                controller.trigger()
                assertFalse(scheduler.hasImmediate(), "$case: session readiness started an attempt")
                assertEquals(false, feedback.last(), "$case: the preparation is still shown")
                if (!expired) {
                    assertTrue(attemptsSinceChange >= 1 || late.isEmpty(), "$case: a late event left the live login without an attempt")
                }
            }
        }
    }

    /**
     * Issue 28 item 3 (Gemini L1): an attempt that fails for another reason after the login was
     * marked expired (its expiry delivered while it ran) ends the generation; no retry is scheduled
     * for a login the server refused.
     */
    @Test
    fun `an attempt that fails after the login was marked expired ends the generation instead of retrying`() {
        val scheduler = ManualScheduler()
        val feedback = mutableListOf<Boolean>()
        var expired = false
        var attempts = 0
        lateinit var listener: java.beans.PropertyChangeListener
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = {
                attempts++
                expired = true // a request of another part of the plugin found the login refused meanwhile
                listener.propertyChange(expiryEvent(true))
                ReconciliationAttemptResult.RETRY // this attempt failed for its own reason
            },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1L),
            onPreparingChanged = feedback::add,
            isLoginExpired = { expired },
        )
        listener = loginExpiryListenerFor(controller)

        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()

        assertEquals(0, scheduler.activeDelayedCount(), "a retry was scheduled for a login the server refused")
        controller.trigger()
        assertFalse(scheduler.hasImmediate(), "session readiness started an attempt for an expired login")
        assertEquals(1, attempts)
        assertEquals(false, feedback.last())
    }

    /**
     * Issue 28 item 2: a login that is only marked expired never runs the cleanup (no quarantine, and
     * the project's enrollment hint stays: it is what shows the participant the expiry).
     */
    @Test
    fun `expiry events never run the cleanup`() {
        val scheduler = ManualScheduler()
        var expired = false
        var cleanups = 0
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = { ReconciliationAttemptResult.COMPLETE },
            cleanup = { _, _ -> cleanups++ },
            retryDelaysMs = listOf(1L),
            isLoginExpired = { expired },
        )
        val listener = loginExpiryListenerFor(controller)
        controller.start(initiallyAuthenticated = true)
        scheduler.drain()

        expired = true
        listener.propertyChange(expiryEvent(true))
        scheduler.drain()
        expired = false
        listener.propertyChange(expiryEvent(false))
        scheduler.drain()

        assertEquals(0, cleanups)
    }

    /** Issue 27 item 2: a "confirmed" event delivered while the login is expired again leaves it stopped. */
    @Test
    fun `a confirmation event that arrives after the login expired again starts nothing`() {
        val scheduler = ManualScheduler()
        var expired = true
        var asked = 0
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = {
                if (!expired) asked++
                ReconciliationAttemptResult.COMPLETE
            },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1L),
            isLoginExpired = { expired },
        )
        val listener = loginExpiryListenerFor(controller)
        controller.start(initiallyAuthenticated = true)
        scheduler.drain()

        listener.propertyChange(expiryEvent(false)) // stale: the login was confirmed, then refused again

        assertFalse(scheduler.hasImmediate(), "an attempt started for a login that is expired")
        assertEquals(0, asked)
    }

    /** Issue 27 item 2 (Gemini M2): an "expired" event delivered after a new sign-in never stops its reconciliation. */
    @Test
    fun `an expiry event delivered after a new sign-in does not stop its reconciliation`() {
        val scheduler = ManualScheduler()
        var attempts = 0
        val controller = AcpLoginReconciliationController(
            scheduler,
            attempt = {
                attempts++
                if (attempts == 1) ReconciliationAttemptResult.RETRY else ReconciliationAttemptResult.COMPLETE
            },
            cleanup = { _, _ -> },
            retryDelaysMs = listOf(1L),
            isLoginExpired = { false }, // the new sign-in is not expired
        )
        val listener = loginExpiryListenerFor(controller)
        controller.start(initiallyAuthenticated = true)
        scheduler.runImmediate()
        assertEquals(1, scheduler.activeDelayedCount(), "a retry waits after a transient failure")

        listener.propertyChange(expiryEvent(true)) // the old login's refusal, announced only now

        scheduler.drain()
        assertEquals(2, attempts, "the new sign-in's reconciliation was stopped by a stale event")
    }

    private class ManualScheduler : ReconciliationScheduler {
        private val immediate = ArrayDeque<() -> Unit>()
        private val delayed = ArrayDeque<Scheduled>()
        val recordedDelays = mutableListOf<Long>()
        var disposed = false
            private set

        override fun execute(task: () -> Unit) {
            if (!disposed) immediate.addLast(task)
        }

        override fun schedule(delayMs: Long, task: () -> Unit): ReconciliationTask {
            recordedDelays += delayMs
            val scheduled = Scheduled(task)
            delayed.addLast(scheduled)
            return ReconciliationTask { scheduled.cancelled = true }
        }

        override fun dispose() {
            disposed = true
            delayed.forEach { it.cancelled = true }
            immediate.clear()
        }

        fun runImmediate() {
            immediate.removeFirst().invoke()
        }

        fun runNextDelay() {
            while (true) {
                val scheduled = delayed.removeFirst()
                if (!scheduled.cancelled) {
                    scheduled.task()
                    runImmediate()
                    return
                }
            }
        }

        fun hasImmediate(): Boolean = immediate.isNotEmpty()

        fun activeDelayedCount(): Int = delayed.count { !it.cancelled }

        private data class Scheduled(
            val task: () -> Unit,
            var cancelled: Boolean = false,
        )
    }
}

/**
 * Issue 17 claim 1: every ACP grant needs the project activated in the current server session.
 * The optimization overlapped that activation (on the common ForkJoinPool) with the research
 * reconciliation, which registers the research ACP entry and starts the study session; when the
 * activation failed, the attempt returned RETRY with the entry already registered, so a chat
 * started before the retry got its grants refused (HTTP 401).
 */
class ReconcileProjectThenResearchTest {
    @Test
    fun `a project activation that fails leaves research setup untouched and retries`() {
        var researchRuns = 0
        val result =
            reconcileProjectThenResearch(
                activateProject = { false },
                reconcileResearch = {
                    researchRuns++
                    me.code4me.research.session.ResearchReconciliationResult.NoEnrollment
                },
            )

        assertNull(result, "the attempt must retry")
        assertEquals(0, researchRuns, "nothing may be registered while grants would be refused")
    }

    @Test
    fun `research setup runs once the project is activated, and the activation never runs on the common pool`() {
        val activationThread = java.util.concurrent.atomic.AtomicReference<Thread>()
        val order = mutableListOf<String>()
        val result =
            reconcileProjectThenResearch(
                activateProject = {
                    activationThread.set(Thread.currentThread())
                    synchronized(order) { order += "activate" }
                    true
                },
                reconcileResearch = {
                    synchronized(order) { order += "research" }
                    me.code4me.research.session.ResearchReconciliationResult.NoEnrollment
                },
            )

        assertEquals(me.code4me.research.session.ResearchReconciliationResult.NoEnrollment, result)
        assertEquals(listOf("activate", "research"), order)
        assertFalse(activationThread.get() is java.util.concurrent.ForkJoinWorkerThread, "${activationThread.get()}")
    }
}
