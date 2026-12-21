package me.code4me.research.session

import me.code4me.research.bootstrap.BootstrapTransport
import me.code4me.research.bootstrap.BootstrapTransportResult
import me.code4me.research.bootstrap.VALID_NOW
import me.code4me.research.bootstrap.compatibility
import me.code4me.research.bootstrap.manifestJson
import me.code4me.research.spool.DurableSpool
import me.code4me.research.spool.SpoolDelivery
import me.code4me.research.spool.SpoolUploaderContext
import me.code4me.research.spool.SpoolUploaderState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Issue 17 claim 2: an uploader 401/403 asks for one immediate capability refresh, debounced to
 * one per 30 s. The debounce compared the clock with an initial 0, so a clock below 30 000 ms
 * (a test clock; never the epoch clock) skipped the very first refresh.
 */
class ResearchSessionManagerImmediateRefreshTest {
    private class IdleDelivery : SpoolDelivery {
        @Volatile private var running = false

        override fun start() {
            running = true
        }

        override fun close() {
            running = false
        }

        override val isRunning: Boolean
            get() = running

        override fun state(): SpoolUploaderState = SpoolUploaderState()
    }

    @Test
    fun `the first capability refusal refreshes at once, whatever the clock, and the next one within 30 s does not`() {
        val fetches = AtomicInteger()
        val context = AtomicReference<SpoolUploaderContext>()
        val clockMs = AtomicReference(1_000L) // a test clock that starts near zero
        val manager =
            ResearchSessionManager(
                projectKey = "immediate-refresh",
                transport =
                    BootstrapTransport { _, _ ->
                        fetches.incrementAndGet()
                        BootstrapTransportResult.Success(manifestJson())
                    },
                compatibility = compatibility(),
                spoolProvider = { DurableSpool(Files.createTempDirectory("immediate-refresh")) },
                serverBaseUrlProvider = { "http://localhost:9" },
                uploaderFactory = { captured ->
                    context.set(captured)
                    IdleDelivery()
                },
                clock = { clockMs.get() },
                instantClock = { VALID_NOW },
            )
        try {
            assertTrue(manager.activate("enrollment-1") is ResearchActivationResult.Activated)
            val refusal = context.get()?.onCapabilityRefused
            assertNotNull(refusal, "the uploader must be told how to ask for a refresh")
            val refused = refusal!!
            val afterActivation = fetches.get()

            refused()
            val deadline = System.nanoTime() + 5_000_000_000L
            while (fetches.get() == afterActivation && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(afterActivation + 1, fetches.get(), "the first refusal must refresh the capability at once")

            refused()
            // No pause: a refresh starts its thread before `refused()` returns, so once every refresh
            // thread has ended, a second refresh would have fetched already.
            joinRefreshThreads()
            assertEquals(afterActivation + 1, fetches.get(), "a second refusal within 30 s is debounced")

            clockMs.set(1_000L + 30_000L)
            refused()
            val later = System.nanoTime() + 5_000_000_000L
            while (fetches.get() == afterActivation + 1 && System.nanoTime() < later) Thread.sleep(10)
            assertEquals(afterActivation + 2, fetches.get(), "30 s later a refusal refreshes again")
        } finally {
            manager.stop()
        }
    }

    /** Waits for every immediate-refresh thread that is running (`requestImmediateCapabilityRefresh`). */
    private fun joinRefreshThreads() {
        Thread.getAllStackTraces().keys
            .filter { it.name == "code4me-research-capability-refresh" }
            .forEach { thread ->
                thread.join(TimeUnit.SECONDS.toMillis(20))
                assertTrue(!thread.isAlive, "a capability refresh did not end")
            }
    }
}
