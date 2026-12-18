package me.code4me.research.spool

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Removal and move-aside of spool directories by path, never through a link.
 *
 * A spool directory and its spill inbox sit where another process of the same
 * user can create entries. [Files.walk] reports a Windows directory junction as
 * a plain directory and descends into it, so deleting "the inbox" could delete
 * whatever a planted junction points at. Here an entry whose attributes, read
 * without following links, report [BasicFileAttributes.isSymbolicLink] or
 * [BasicFileAttributes.isOther] (a junction or another reparse point) is
 * unlinked itself and never entered, and nothing outside the directory being
 * removed is ever visited.
 */
internal object SpoolDirectories {
    /** True for an entry that must be unlinked, never entered: a symbolic link, a junction, another reparse point. */
    fun isLinkLike(attributes: BasicFileAttributes): Boolean = attributes.isSymbolicLink || attributes.isOther

    /** The attributes of [path] itself (a link is not followed), or `null` when nothing is there. */
    fun attributesOf(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            null
        }

    /** True when [path] is a real directory: not a link, not a junction. */
    fun isPlainDirectory(path: Path): Boolean = attributesOf(path)?.let { it.isDirectory && !isLinkLike(it) } == true

    /**
     * Delete [root] and what is inside it. A link or junction (the root
     * included) is removed itself, never followed. Best effort; never throws.
     * `true` once nothing is left at [root].
     *
     * [linkLike] classifies an entry; tests use it to simulate a junction,
     * which only Windows can create. [unlink] deletes one entry; tests use it
     * to simulate a file another process holds open (Windows refuses to delete
     * it, and so the directory holding it).
     */
    fun deleteTree(
        root: Path,
        linkLike: (Path, BasicFileAttributes) -> Boolean = { _, attributes -> isLinkLike(attributes) },
        unlink: (Path) -> Unit = { path -> Files.deleteIfExists(path) },
    ): Boolean {
        val attributes = attributesOf(root) ?: return true
        try {
            if (!attributes.isDirectory || linkLike(root, attributes)) {
                unlink(root)
            } else {
                // No FOLLOW_LINKS: links are reported as entries, not walked.
                Files.walkFileTree(root, emptySet(), Int.MAX_VALUE, DeletingVisitor(linkLike, unlink))
            }
        } catch (_: Exception) {
        }
        return attributesOf(root) == null
    }

    /**
     * Move [directory] aside to a fresh `<name>-quarantine-<stamp>[-n]` sibling,
     * so nothing in it can be read where it was. `null` when nothing was there
     * or it could not be moved (Windows refuses while a file in it is open).
     * [move] renames one entry; tests stand in that refusal. Never throws.
     */
    fun quarantine(
        directory: Path,
        stamp: Long,
        move: (Path, Path) -> Unit = ::moveAside,
    ): Path? =
        try {
            if (attributesOf(directory) == null) {
                null
            } else {
                val base = directory.resolveSibling("${directory.fileName}-quarantine-$stamp")
                var candidate = base
                var counter = 1
                while (attributesOf(candidate) != null) {
                    candidate = directory.resolveSibling("${base.fileName}-$counter")
                    counter++
                }
                move(directory, candidate)
                candidate
            }
        } catch (_: Exception) {
            null
        }

    /** Rename [source] to [target], in one step where the file system can. */
    fun moveAside(
        source: Path,
        target: Path,
    ) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            Files.move(source, target)
        }
    }

    /**
     * Replace [target] with [content] atomically and durably: a fresh sibling
     * temporary file is written and `fsync`ed, renamed over [target], and the
     * directory is `fsync`ed where the platform allows ([syncDirectory]). A
     * reader sees the old or the new content, never a mix. Throws on failure;
     * [target] then keeps its old content.
     */
    fun writeDurably(
        target: Path,
        content: String,
    ) {
        val temporary = target.resolveSibling("${target.fileName}.tmp")
        // Never written through an entry planted there: it is removed (a link itself, not its target).
        Files.deleteIfExists(temporary)
        try {
            FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(content.toByteArray(StandardCharsets.UTF_8))
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
        target.parent?.let { syncDirectory(it) }
    }

    /**
     * `fsync` [directory], so a rename or a delete in it survives a power loss.
     * Best effort: Windows cannot open a directory for this (NTFS journals the
     * change itself). Never throws.
     */
    fun syncDirectory(directory: Path) {
        try {
            FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
        }
    }

    /** Deletes what it visits; a link-like directory is unlinked and its subtree skipped. */
    internal class DeletingVisitor(
        private val linkLike: (Path, BasicFileAttributes) -> Boolean = { _, attributes -> isLinkLike(attributes) },
        private val delete: (Path) -> Unit = { path -> Files.deleteIfExists(path) },
    ) : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(
            dir: Path,
            attrs: BasicFileAttributes,
        ): FileVisitResult {
            if (linkLike(dir, attrs)) {
                // A junction (or a directory link): remove the link, never what it points at.
                unlink(dir)
                return FileVisitResult.SKIP_SUBTREE
            }
            return FileVisitResult.CONTINUE
        }

        override fun visitFile(
            file: Path,
            attrs: BasicFileAttributes,
        ): FileVisitResult {
            unlink(file)
            return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(
            file: Path,
            exc: IOException,
        ): FileVisitResult {
            unlink(file)
            return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(
            dir: Path,
            exc: IOException?,
        ): FileVisitResult {
            unlink(dir)
            return FileVisitResult.CONTINUE
        }

        private fun unlink(path: Path) {
            runCatching { delete(path) }
        }
    }
}
