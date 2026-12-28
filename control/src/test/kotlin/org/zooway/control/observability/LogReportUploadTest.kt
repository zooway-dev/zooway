package org.zooway.control.observability

import org.zooway.control.PostgresFixture
import org.zooway.control.api.internal.observability.LogReportController
import org.zooway.control.config.InferenceRetention
import org.zooway.control.config.ReportReceiverSettings
import org.zooway.control.observability.fixture.RequestHistoryFixture
import org.zooway.control.observability.fixture.inferenceRecords
import org.zooway.control.observability.fixture.reportIngestion
import org.zooway.control.observability.fixture.requestArchives
import org.zooway.control.observability.fixture.traceService
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.mock.web.DelegatingServletInputStream
import org.springframework.mock.web.MockHttpServletRequest

internal class LogReportUploadTest {
    @Test fun `short reads preserve the exact billing range and malformed uploads never move the cursor`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val retention = InferenceRetention(Duration.ofDays(3))
            val accepted = mutableListOf<String>()
            val reports = reportIngestion(pg.db, pg.tx, pg.mapper, traceService(pg.db, pg.mapper),
                { events -> accepted.add(events.single().path("requestId").asString()) },
                inferenceRecords(pg.db, pg.mapper, retention, pg.tx), RequestHistoryFixture(pg.db, retention, pg.tx),
                requestArchives(pg.db, retention, pg.tx))
            val token = UUID.randomUUID().toString()
            val controller = LogReportController(ReportReceiverSettings(token), reports)
            fun put(length: Int, input: InputStream, offset: Long = 0) = controller.put(
                "gateway", "batch-pod", "billing", "a".repeat(64), object : MockHttpServletRequest() {
                    override fun getContentLengthLong() = length.toLong()
                    override fun getInputStream() = object : DelegatingServletInputStream(input) {
                        override fun read(bytes: ByteArray, off: Int, len: Int) = input.read(bytes, off, minOf(len, 4093))
                    }
                }.apply {
                    addHeader("Authorization", "Bearer $token")
                    addHeader("Upload-Offset", offset.toString())
                })

            val limit = 1024 * 1024
            val excess = ByteArray(limit + 1)
            val broken = object : InputStream() {
                override fun read(): Int = throw IOException("Interrupted upload")
            }
            assertEquals(413, put(limit + 1, broken).statusCode.value())
            assertEquals(413, put(-1, excess.inputStream()).statusCode.value())
            assertEquals(413, put(limit, excess.inputStream()).statusCode.value())
            assertEquals(413, put(64, excess.inputStream()).statusCode.value())
            assertEquals(503, put(32, broken).statusCode.value())
            assertEquals(400, put(4, "abc".byteInputStream()).statusCode.value())
            assertEquals(400, put(2, "abc".byteInputStream()).statusCode.value())
            assertEquals(400, put(3, "abc".byteInputStream(), Long.MAX_VALUE).statusCode.value())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM report_source", Int::class.java))

            val event = """{"service":"gateway","schemaVersion":2,"event":"sample","requestId":"计费"}""".toByteArray()
            val bytes = ByteArray(limit) { 32 }.also { event.copyInto(it); it[it.lastIndex] = 10 }
            val upload = put(limit, bytes.inputStream())
            assertEquals(204, upload.statusCode.value())
            assertEquals(limit.toString(), upload.headers.getFirst("Upload-Offset"))
            assertEquals(204, put(-1, bytes.inputStream()).statusCode.value())
            bytes[bytes.lastIndex - 1] = 13
            assertEquals(409, put(limit, bytes.inputStream()).statusCode.value())
            assertEquals(listOf("计费"), accepted)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM report_batch", Int::class.java))
        }
    }
}
