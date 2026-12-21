package me.code4me.services.agent

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps the IDE's virtual file system in step with `~/.jetbrains/acp.json`.
 *
 * The registry is written with NIO, which the VFS does not see. JetBrains AI Assistant (2026.2
 * and 2026.3) watches the file itself (`LocalFileSystem.addRootToWatch` on the file's path) and
 * reloads its agents on a VFS event whose `VFileEvent.getFile()` is that file, read in an async
 * file listener, that is before the event is applied. A create event has no file then (its
 * `getFile()` looks the child up in the parent, where it does not exist yet), so a file the
 * plugin created after the assistant started was never seen: a new participant had no Code4Me
 * agent until the file changed again or the IDE restarted (issue 25, part B). Whether this IDE's
 * VFS already knows the file cannot be told reliably (another process may have created it, a
 * lookup may have loaded it without an event; issue 26), so after a write that replaced the file
 * ([noteWritten], by `AcpRegistryWriter`) the file is loaded into the VFS and announced with a
 * content change, which the assistant does see: its modification time is set to the present (or,
 * when the file system gives back the time the VFS recorded, a little before it, never into the
 * future) and it is refreshed. A call that wrote nothing (the entry was already right) announces
 * nothing, or every reconciliation and project close would make the assistant reload its agents,
 * except the first time this IDE run finds the file (another process may have created it; a call
 * that found no file does not count, issue 28); and the file is refreshed even when its time
 * cannot be moved (issue 27).
 *
 * Best effort: outside an IDE (unit tests) or on any failure nothing happens.
 *
 * Never touches VFS, nor the file system, on the caller's thread (see [onPooledThread]).
 */
internal object AcpRegistryVfs {
    /**
     * Load the registry's directory into the VFS. Runs on a pooled thread: callers may hold locks
     * the EDT waits on, and one of them is the UI thread at project close.
     */
    fun beforeWrite(registryPath: Path?) {
        val parent = registryPath?.parent ?: return
        onPooledThread { LocalFileSystem.getInstance().refreshAndFindFileByNioFile(parent)?.children }
    }

    /** Registry paths replaced since their last [afterWrite]. */
    private val written: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Registry paths this IDE run found (and so announced) at least once. */
    private val announcedOnce: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The registry at [registryPath] was replaced (`AcpRegistryWriter`); its next [afterWrite] announces it. */
    fun noteWritten(registryPath: Path) {
        written += key(registryPath)
    }

    /** Refresh the directory and the written file, and announce the write (see the class comment). */
    fun afterWrite(registryPath: Path?) {
        if (registryPath == null) return
        // A real write; the first sight of the file in this IDE run is decided once it is found.
        val announce = written.remove(key(registryPath))
        onPooledThread { refreshWritten(registryPath, announce) }
    }

    /**
     * The VFS part of [afterWrite], on the calling thread (never the EDT inside a read action,
     * never a thread holding a lock the EDT waits on).
     */
    internal fun refreshWritten(
        registryPath: Path,
        announce: Boolean = true,
        setModified: (Path, FileTime) -> Unit = { path, time -> Files.setLastModifiedTime(path, time) },
    ) {
        val fs = LocalFileSystem.getInstance()
        registryPath.parent?.let { fs.refreshAndFindFileByNioFile(it) }
        val file = fs.refreshAndFindFileByNioFile(registryPath) ?: return
        // The first time this IDE run finds the file (another process may have created it, and the
        // assistant has never seen it from here). Recorded only now: a call that found no file (an
        // unregister on a machine without acp.json) does not use it up (issue 28).
        val firstSight = announcedOnce.add(key(registryPath))
        if (announce || firstSight) {
            val recorded = file.timeStamp
            runCatching {
                LockedFileRetry.run { setModified(registryPath, FileTime.fromMillis(System.currentTimeMillis())) }
                if (LockedFileRetry.run { Files.getLastModifiedTime(registryPath) }.toMillis() == recorded) {
                    // The file system gave back the time the VFS recorded (its clock or granularity): step back.
                    LockedFileRetry.run { setModified(registryPath, FileTime.fromMillis(recorded - TIMESTAMP_STEP_MS)) }
                }
            }
        }
        // Always: a file the VFS already knew is only found above, not refreshed, and a write
        // whose time could not be moved still changed the file.
        file.refresh(false, false)
    }

    private fun key(registryPath: Path): String = registryPath.toAbsolutePath().normalize().toString()

    /**
     * Every VFS access happens here, never on the caller's thread. Research
     * activation calls this while holding the session manager lock; a VFS read
     * or refresh on that thread waits for the EDT, and the EDT (disposing the
     * project inside a write action) waits for that lock: the IDE froze.
     */
    private fun onPooledThread(action: () -> Unit) {
        try {
            val application = ApplicationManager.getApplication() ?: return
            application.executeOnPooledThread {
                try {
                    action()
                } catch (_: Throwable) {
                    // Never let a VFS problem affect the registry or the IDE.
                }
            }
        } catch (_: Throwable) {
            // Outside a running IDE (unit tests) there is nothing to refresh.
        }
    }

    /**
     * How far back the announced modification time goes when the present one is the time the VFS
     * recorded: more than the coarsest file-system timestamp (2 s on FAT), so it is a change.
     */
    private const val TIMESTAMP_STEP_MS = 2_000L
}
