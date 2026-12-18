package org.zooway.control.observability

import org.zooway.control.observability.local.visibleReportSize
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class ReportSegmentsTest {
    @Test
    fun `directory reads stop at the confirmed offset only for receiver segments`(@TempDir root: Path) {
        val dir = Files.createDirectory(root.resolve("http-gateway"))
        val hash = "a".repeat(64)
        val file = Files.writeString(dir.resolve("billing.$hash.jsonl"), "one\ntwo\n")
        val marker = dir.resolve("billing.$hash.offset")
        assertEquals(0L, visibleReportSize(file, 8))
        Files.writeString(marker, "4\n")
        assertEquals(4L, visibleReportSize(file, 8))
        Files.writeString(marker, "9\n")
        assertThrows(IOException::class.java) { visibleReportSize(file, 8) }
        val local = Files.writeString(dir.resolve("billing.jsonl"), "one\ntwo\n")
        assertEquals(8L, visibleReportSize(local, Files.size(local)))
    }
}
