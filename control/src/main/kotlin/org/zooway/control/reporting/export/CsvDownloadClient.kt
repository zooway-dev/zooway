package org.zooway.control.reporting.export

import org.zooway.common.i18n.uiText
import jakarta.servlet.http.HttpServletResponse
import java.io.Writer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.*
import java.util.concurrent.atomic.AtomicInteger
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException

@Component
internal class CsvDownloadClient {
    private val running = AtomicInteger()

    /** A slow client never holds a PG connection. The four slots bound database cursors and live temp files per replica. */
    fun stream(name: String, response: HttpServletResponse, authorized: () -> Unit, write: (Writer) -> Unit) {
        if (running.getAndUpdate { if (it < 4) it + 1 else it } >= 4)
            throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, uiText("export.busy"))
        try {
            snapshotFile(name, response, authorized, write)
        } finally {
            running.decrementAndGet()
        }
    }

    private fun snapshotFile(name: String, response: HttpServletResponse, authorized: () -> Unit, write: (Writer) -> Unit) {
        val file = Files.createTempFile("llmgw-finance-", ".csv")
        try {
            FileChannel.open(file, READ, WRITE, DELETE_ON_CLOSE).use { channel ->
                val out = Channels.newWriter(channel, Charsets.UTF_8).buffered()
                write(out)
                out.flush()
                authorized()
                response.contentType = "text/csv; charset=utf-8"
                response.setHeader("Content-Disposition", "attachment; filename=\"$name.csv\"")
                response.setHeader("Cache-Control", "no-store")
                response.setContentLengthLong(channel.size())
                channel.position(0)
                Channels.newInputStream(channel).copyTo(response.outputStream)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
