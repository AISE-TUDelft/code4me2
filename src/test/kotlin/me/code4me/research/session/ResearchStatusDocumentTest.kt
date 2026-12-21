package me.code4me.research.session

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Issue 15 claim 3: every chat of a window runs its own proxy with the same status file. Each
 * proxy writes its own counters to `<status file>.d/<random>.json` and the shared file is their
 * sum at a proxy's start and end; the plugin sums the per-chat documents, so a drop by one chat
 * is never hidden by another chat's zero (the proxy side is tested in
 * `telemetry-acp-proxy/tests/test_status_file.py`).
 */
class ResearchStatusDocumentTest {
    private fun document(
        path: Path,
        dropped: Int,
    ): Path {
        Files.createDirectories(path.parent)
        Files.writeString(path, """{"dropped":$dropped,"dropped_error":$dropped,"healthy":${dropped == 0}}""")
        return path
    }

    @Test
    fun `the drops of every chat of the window are summed, whatever the shared document says`() {
        val root = Files.createTempDirectory("status-documents")
        val shared = document(root.resolve("telemetry-status-abc.json"), 0) // the other chat wrote its zero last
        val sidecars = root.resolve("telemetry-status-abc.json.d")
        document(sidecars.resolve("1111.json"), 3)
        document(sidecars.resolve("2222.json"), 0)
        document(sidecars.resolve("legacy.json"), 2)
        Files.writeString(sidecars.resolve("3333.json.x1y2.tmp"), """{"dropped":100}""") // a write in progress

        assertEquals(5, ResearchSessionManager.droppedTelemetryCount(shared))
        assertEquals(3, ResearchSessionManager.statusSidecarsOf(shared).size, "the write in progress (.tmp) is not a document")
    }

    @Test
    fun `without per-chat documents the shared document counts, as written by an older proxy`() {
        val root = Files.createTempDirectory("status-documents-shared")
        val shared = document(root.resolve("telemetry-status-abc.json"), 7)

        assertEquals(7, ResearchSessionManager.droppedTelemetryCount(shared))

        // Every chat ended without loss and removed its own document.
        Files.createDirectories(root.resolve("telemetry-status-abc.json.d"))
        assertEquals(7, ResearchSessionManager.droppedTelemetryCount(shared))
    }

    @Test
    fun `an unreadable per-chat document makes the loss unknown, never a smaller number`() {
        val root = Files.createTempDirectory("status-documents-unreadable")
        val shared = document(root.resolve("telemetry-status-abc.json"), 0)
        val sidecars = root.resolve("telemetry-status-abc.json.d")
        document(sidecars.resolve("1111.json"), 3)
        Files.writeString(sidecars.resolve("2222.json"), "{not json")

        assertNull(runCatching { ResearchSessionManager.droppedTelemetryCount(shared) }.getOrNull())
    }
}
