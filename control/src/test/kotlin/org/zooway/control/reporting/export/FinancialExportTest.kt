package org.zooway.control.reporting.export

import org.zooway.common.access.financialDownloadPath
import org.zooway.control.PostgresFixture
import org.zooway.control.http.HistoryWindow
import java.io.StringWriter
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.server.ResponseStatusException

internal class FinancialExportTest {
    private class Disconnected : MockHttpServletResponse() {
        override fun getOutputStream(): jakarta.servlet.ServletOutputStream = object : jakarta.servlet.ServletOutputStream() {
            override fun write(b: Int) { throw java.io.IOException("client disconnected") }
            override fun isReady() = true
            override fun setWriteListener(listener: jakarta.servlet.WriteListener?) {}
        }
    }

    @Test fun safeCellsPreserveExactNumericValuesAndEscapeText() {
        val text = StringWriter()
        text.csvRow(listOf("=formula", "-3", BigDecimal("-0.001234567800"), "a,\"b\"\r\nc", "\tfield", "@link", "+1"))
        assertEquals("'=formula,'-3,-0.001234567800,\"a,\"\"b\"\"\r\nc\",'\tfield,'@link,'+1\r\n",text.toString())
        assertTrue(financialDownloadPath("GET","/admin/v1/api/billing/requests/export"))
        assertTrue(financialDownloadPath("HEAD","/portal/v1/api/account/teams/abc/wallet/entries/export"))
        assertFalse(financialDownloadPath("POST","/admin/v1/api/billing/recharge/orders/export"))
        assertFalse(financialDownloadPath("GET","/portal/v1/api/account/teams/abc/extra/wallet/entries/export"))
    }

    @Test fun fourSlowDownloadsBoundTempStorageAndFailuresReturnSlots() {
        val files = CsvDownloadClient()
        val entered = java.util.concurrent.CountDownLatch(4)
        val resume = java.util.concurrent.CountDownLatch(1)
        java.util.concurrent.Executors.newFixedThreadPool(4).use { pool ->
            val pending = (1..4).map {
                pool.submit {
                    files.stream("held",MockHttpServletResponse(),{}) { entered.countDown(); resume.await(10,java.util.concurrent.TimeUnit.SECONDS) }
                }
            }
            try {
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS))
                val full = assertThrows(ResponseStatusException::class.java) { files.stream("excess",MockHttpServletResponse(),{}) {} }
                assertEquals(429,full.statusCode.value())
            } finally { resume.countDown() }
            pending.forEach { it.get(5,java.util.concurrent.TimeUnit.SECONDS) }
        }
        repeat(6) {
            assertThrows(IllegalStateException::class.java) {
                files.stream("revoked",MockHttpServletResponse(),{ error("permission revoked before delivery") }) { it.write("private") }
            }
        }
        repeat(6) {
            assertThrows(java.io.IOException::class.java) {
                files.stream("gone",Disconnected(),{}) { it.write("test") }
            }
        }
        val done = MockHttpServletResponse()
        files.stream("next",done,{}) { it.write("available") }
        assertEquals("available",done.contentAsString)
    }

    @Test fun countBoundaryAndLastMomentRevocation() {
        PostgresFixture.open().use { pg ->
            val team = UUID.randomUUID()
            val from = Instant.now().minusSeconds(60)
            val window = HistoryWindow.require(from, from.plusSeconds(600))
            pg.db.update("""INSERT INTO billing_request(request_id,team_id,accepted_at,first_seen_at) SELECT 'export-'||g,?,now(),now()
                FROM generate_series(1,50000) g""",team)
            val exports = FinancialExportService(FinancialExportQuery(pg.reporting),CsvDownloadClient())
            val okay = MockHttpServletResponse()
            var checks = 0
            exports.download(FinancialExport.TEAM_REQUESTS,window,team,okay) { checks++ }
            assertEquals(2,checks)
            assertEquals(50001,okay.contentAsByteArray.toString(Charsets.UTF_8).lineSequence().count { it.isNotEmpty() })
            val revoked = MockHttpServletResponse()
            var reads = 0
            assertThrows(IllegalStateException::class.java) {
                exports.download(FinancialExport.ADMIN_REQUESTS,window,team,revoked) { check(++reads < 2) }
            }
            assertEquals(0,revoked.contentAsByteArray.size)
            assertNull(revoked.getHeader("Content-Disposition"))
            pg.db.update("INSERT INTO billing_request(request_id,team_id,accepted_at,first_seen_at) VALUES ('too-many',?,now(),now())",team)
            val over = MockHttpServletResponse()
            val error = assertThrows(ResponseStatusException::class.java) {
                exports.download(FinancialExport.TEAM_REQUESTS,window,team,over) {}
            }
            assertEquals(400,error.statusCode.value())
            assertEquals(0,over.contentAsByteArray.size)
        }
    }
}
