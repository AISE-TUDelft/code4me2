package me.code4me.services.agent

import com.intellij.openapi.vfs.AsyncFileListener
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Issue 25 part B: JetBrains AI Assistant (2026.2 and 2026.3) reloads its ACP agents when the
 * VFS reports an event whose `VFileEvent.getFile()` is `~/.jetbrains/acp.json` (an async file
 * listener, the file itself watched with `LocalFileSystem.addRootToWatch`). A first-time create
 * never matched that: the agent entry a new participant's plugin created after the assistant
 * started stayed invisible until the file changed again or the IDE restarted. The listener here
 * matches events exactly as the assistant's does, through public API only.
 */
class AcpRegistryVfsTest : BasePlatformTestCase() {
    private lateinit var home: Path
    private lateinit var registry: Path
    private val matched = AtomicInteger()

    override fun setUp() {
        super.setUp()
        // Canonicalize so Windows 8.3 temp paths (RUNNER~1) and macOS /var symlinks match VFS event paths,
        // and allow the canonical root in IntelliJ's test VFS sandbox (macOS /private/var differs from /var).
        home = Files.createTempDirectory("acp-registry-vfs").toRealPath()
        VfsRootAccess.allowRootAccess(testRootDisposable, home.toString())
        registry = home.resolve(".jetbrains").resolve("acp.json")
        // What the assistant does at its start, while the file (and here its directory) is missing.
        LocalFileSystem.getInstance().addRootToWatch(registry.toString(), false)
        VirtualFileManager.getInstance().addAsyncFileListener(
            AsyncFileListener { events ->
                if (events.any(::isRegistryEvent)) matched.incrementAndGet()
                null
            },
            testRootDisposable,
        )
    }

    override fun tearDown() {
        try {
            home.toFile().deleteRecursively()
        } finally {
            super.tearDown()
        }
    }

    private fun isRegistryEvent(event: VFileEvent): Boolean {
        val file = event.file ?: return false
        return file.isInLocalFileSystem && Path.of(file.path) == registry
    }

    /** A write as `AcpRegistryWriter` makes it: the file replaced, then noted as written. */
    private fun writeRegistry(text: String) {
        AcpRegistryVfs.beforeWrite(registry)
        Files.createDirectories(registry.parent)
        Files.writeString(registry, text)
        AcpRegistryVfs.noteWritten(registry)
        AcpRegistryVfs.afterWrite(registry)
    }

    /** Waits a while, dispatching events, so a pooled refresh that would announce something has done so. */
    private fun settle() {
        repeat(30) {
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(100)
        }
    }

    private fun awaitMatch(after: Int, message: String) {
        PlatformTestUtil.waitWithEventsDispatching(message, { matched.get() > after }, 20)
    }

    fun testARegistryCreatedAfterTheAssistantStartedReachesItsListener() {
        writeRegistry("{\"agent_servers\":{}}")

        awaitMatch(0, "AI Assistant's listener saw no event for the newly created acp.json")
    }

    fun testARegistryCreatedInAnExistingDirectoryReachesItsListener() {
        Files.createDirectories(registry.parent)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(registry.parent)

        writeRegistry("{\"agent_servers\":{}}")

        awaitMatch(0, "AI Assistant's listener saw no event for acp.json created in an existing directory")
    }

    fun testALaterChangeStillReachesItsListener() {
        writeRegistry("{\"agent_servers\":{}}")
        awaitMatch(0, "AI Assistant's listener saw no event for the newly created acp.json")
        val afterCreate = matched.get()

        writeRegistry("{\"agent_servers\":{\"Code4Me\":{}}}")

        awaitMatch(afterCreate, "AI Assistant's listener saw no event for a change of acp.json")
    }

    /**
     * Issue 26 item 6 (Opus L4): a registry another process created (a second JetBrains IDE with
     * the plugin) that this IDE's VFS never loaded is no "existing" file for the assistant: the
     * plugin's next write must still produce an event its listener matches.
     */
    fun testARegistryAnotherProcessCreatedReachesTheListenerAtThePluginsNextWrite() {
        Files.createDirectories(registry.parent)
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(registry.parent)?.children
        Files.writeString(registry, "{\"agent_servers\":{}}") // another process, after the assistant started

        writeRegistry("{\"agent_servers\":{\"Code4Me\":{}}}")

        awaitMatch(0, "AI Assistant's listener saw no event for acp.json another process had created")
    }

    /** Issue 26 item 6 (Gemini L2): the announcement never dates the file into the future. */
    fun testTheAnnouncementNeverDatesTheRegistryIntoTheFuture() {
        writeRegistry("{\"agent_servers\":{}}")
        awaitMatch(0, "AI Assistant's listener saw no event for the newly created acp.json")

        val modified = Files.getLastModifiedTime(registry).toMillis()
        assertTrue("acp.json is dated ${modified - System.currentTimeMillis()} ms into the future", modified <= System.currentTimeMillis())
    }

    /**
     * Issue 27 item 5 (Gemini L1): when the modification time cannot be moved (a reader holds the
     * file on Windows, a mount that refuses it), the write itself must still be refreshed into the
     * VFS, so a rewrite that changed the file still reaches the listener.
     */
    fun testAWriteIsStillRefreshedWhenItsTimeCannotBeMoved() {
        writeRegistry("{\"agent_servers\":{}}")
        awaitMatch(0, "AI Assistant's listener saw no event for the newly created acp.json")
        val afterCreate = matched.get()
        Files.writeString(registry, "{\"agent_servers\":{\"Code4Me\":{\"command\":\"agent\"}}}")

        com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread {
            AcpRegistryVfs.refreshWritten(registry, announce = true) { path, _ -> throw java.nio.file.FileSystemException(path.toString()) }
        }

        awaitMatch(afterCreate, "AI Assistant's listener saw no event for a rewrite whose time could not be moved")
    }

    /**
     * Issue 27 item 7 (Opus L3): the registry writers return early when the entry is already as it
     * should be; such a call writes nothing and must announce nothing, or every reconciliation and
     * project close would make AI Assistant reload its agents.
     */
    fun testACallThatWroteNothingAnnouncesNothing() {
        writeRegistry("{\"agent_servers\":{}}")
        awaitMatch(0, "AI Assistant's listener saw no event for the newly created acp.json")
        settle()
        val afterCreate = matched.get()

        AcpRegistryVfs.beforeWrite(registry)
        AcpRegistryVfs.afterWrite(registry) // nothing was written in between
        settle()

        assertEquals("a call that wrote nothing made AI Assistant reload", afterCreate, matched.get())
    }

    /**
     * Issue 27 item 7: a registry another process created (a second IDE with the plugin) that this
     * IDE has not announced yet is announced at this IDE's first call, also when that call finds
     * its entry already right and writes nothing.
     */
    fun testARegistryThisIdeNeverAnnouncedIsAnnouncedAtItsFirstCallEvenWithoutAWrite() {
        Files.createDirectories(registry.parent)
        Files.writeString(registry, "{\"agent_servers\":{\"Code4Me\":{}}}") // another process, after the assistant started

        AcpRegistryVfs.beforeWrite(registry)
        AcpRegistryVfs.afterWrite(registry) // the entry is already right: nothing written

        awaitMatch(0, "AI Assistant's listener saw no event for an acp.json this IDE never announced")
    }

    /**
     * Issue 28 item 1 (Gemini M1): a first call that finds no file (a teardown's unregister on a
     * machine without acp.json) does not use up the first announcement: when another IDE instance
     * creates the file afterwards, this IDE's next call announces it even though it writes nothing.
     */
    fun testAFirstCallThatFoundNoFileDoesNotUseUpTheFirstAnnouncement() {
        AcpRegistryVfs.beforeWrite(registry)
        AcpRegistryVfs.afterWrite(registry) // no acp.json: nothing written, nothing found
        settle()
        Files.createDirectories(registry.parent)
        Files.writeString(registry, "{\"agent_servers\":{\"Code4Me\":{}}}") // another IDE instance creates it

        AcpRegistryVfs.beforeWrite(registry)
        AcpRegistryVfs.afterWrite(registry) // this IDE's entry is already right: nothing written

        awaitMatch(0, "AI Assistant's listener saw no event for the acp.json another instance created")
    }
}
