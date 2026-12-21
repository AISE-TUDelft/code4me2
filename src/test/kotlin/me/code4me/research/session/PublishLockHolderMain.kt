package me.code4me.research.session

import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Another process holding the research proxies' publish lock the way every party takes it
 * (issue 22): an exclusive OS lock on byte 0 of `<status file>.lock`. Prints `held` (or `busy`
 * when it could not take it within the second argument's milliseconds, default 10 s) and keeps the lock until its stdin closes or it is
 * killed. Started by [ProxyDeliveryStatusTest] in a separate JVM: an OS file lock belongs to a
 * whole process, so only another process can show what the IDE does while someone else holds it.
 */
object PublishLockHolderMain {
    @JvmStatic
    fun main(args: Array<String>) {
        FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val waitMs = args.getOrNull(1)?.toLong() ?: 10_000L
            val end = System.nanoTime() + waitMs * 1_000_000L
            var lock = channel.tryLock(0, 1, false)
            while (lock == null && System.nanoTime() < end) {
                Thread.sleep(10)
                lock = channel.tryLock(0, 1, false)
            }
            println(if (lock != null) "held" else "busy")
            System.out.flush()
            while (System.`in`.read() >= 0) {
                // hold until stdin closes
            }
        }
    }
}
