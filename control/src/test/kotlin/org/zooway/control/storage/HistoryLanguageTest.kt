package org.zooway.control.storage

import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import org.zooway.common.access.operatorAllows
import org.zooway.common.i18n.UiLanguage
import org.zooway.control.PostgresFixture
import org.zooway.control.alerts.alertSummary
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.http.HistoryWindow
import tools.jackson.databind.JsonNode

internal class HistoryLanguageTest {
    @Test fun `repack history and detail require both finance and operations`() {
        val jobs = "/admin/operations/storage/repack/jobs"
        for (path in listOf(jobs, "$jobs/{id}", "$jobs/${UUID.randomUUID()}")) {
            assertTrue(operatorAllows(setOf("operations", "finance"), path, "GET"))
            for (role in listOf("operations", "finance", "audit", "security", "catalog"))
                assertFalse(operatorAllows(setOf(role), path, "GET"))
        }
    }

    @Test fun `repack history pages immutable summaries in creation order with private details excluded`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            // Static rows only. No worker, preflight probe, external command or job transition is involved.
            val query = RepackQuery(pg.db)
            val actor = UUID.randomUUID()
            val week = LocalDate.parse("2026-12-07")
            val from = Instant.parse("2026-12-21T01:00:00Z")
            val to = from.plusSeconds(60)
            fun insert(n: Long, day: LocalDate, status: String, at: Instant, deleted: Boolean = false) {
                pg.db.update("""INSERT INTO storage_repack_job(id,ledger_week,operator_id,status,create_time,deleted,results)
                    VALUES (?,?,?,?,?,?,'[{"table":"example_leaf","detail":"private","manualCommand":"example"}]'::jsonb)""",
                    UUID(0, n), day, actor, status, HistoryWindow.sqlBound(at), deleted)
            }
            insert(1, week, "completed", from)
            insert(2, week, "failed", from)
            insert(3, week.plusWeeks(1), "completed", from.minusSeconds(1))
            insert(4, week, "failed", to)
            insert(5, week, "failed", from, deleted = true)
            fun rows(number: Int, status: String? = null, window: HistoryWindow? = null, day: LocalDate? = null) =
                pg.mapper.valueToTree<JsonNode>(query.jobs(day, status, window, number, 2))
            fun ids(page: JsonNode) = page.path("items").toList().map { it.path("id").asString() }
            val first = rows(1)
            assertEquals(4, first.path("total").asInt())
            assertEquals(1, first.path("page").asInt())
            assertEquals(2, first.path("size").asInt())
            assertEquals(listOf(UUID(0, 4).toString(), UUID(0, 2).toString()), ids(first))
            assertEquals(listOf(UUID(0, 1).toString(), UUID(0, 3).toString()), ids(rows(2)))
            assertEquals(4, rows(3).path("total").asInt())
            assertTrue(ids(rows(3)).isEmpty())
            val filtered = rows(1, "failed", HistoryWindow.observation(from, to), week)
            assertEquals(listOf(UUID(0, 2).toString()), ids(filtered))
            assertEquals(1, filtered.path("total").asInt())
            assertEquals(setOf("id", "week", "status", "createdAt"), filtered.at("/items/0").propertyNames().toSet())
            assertEquals(listOf(UUID(0, 3).toString()), ids(rows(1, day = week.plusWeeks(1))))
            assertThrows(ResponseStatusException::class.java) { rows(1, status = "invalid") }
            assertThrows(ResponseStatusException::class.java) { rows(1, day = week.plusDays(1)) }
            assertThrows(ResponseStatusException::class.java) { rows(0) }
            assertThrows(ResponseStatusException::class.java) { query.jobs(null, null, null, 1, 201) }
        }
    }

    @Test fun `repack results are localized at read time without rewriting past records`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val id = UUID.randomUUID()
            val repo = RepackRepo(pg.db, ControlDatabaseSettings("", "", ""), pg.mapper)
            pg.db.update("""INSERT INTO storage_repack_job(id,ledger_week,operator_id,status,results)
                VALUES (?,date '2026-12-07',?,'failed',
                  '[{"detail":"pg_repack 退出码 9","exitCode":9},{"detail":"等待叶表锁超时，已跳过"},
                    {"detail":"other text"},{"status":"queued"}]'::jsonb)""", id, UUID.randomUUID())
            fun results() = repo.job(id).getValue("tables") as JsonNode
            val before = results()
            val localized = UiLanguage.EN.inContext { results() }
            assertEquals("pg_repack exit code 9", localized.at("/0/detail").asString())
            assertEquals(9, localized.at("/0/exitCode").asInt())
            assertEquals(UiLanguage.EN.text("repack.lock"), localized.at("/1/detail").asString())
            assertEquals(before[2], localized[2])
            assertEquals(before[3], localized[3])
            assertEquals(before, results())
            assertEquals("pg_repack 退出码 9", before.at("/0/detail").asString())
        }
    }

    @Test fun `known alert templates preserve model labels and exact amounts and unknown summaries stay verbatim`() {
        val raw = "模型 x/{0} 的 USD 毛利为 -0.00006350，低于配置的毛利率阈值"
        val en = UiLanguage.EN.inContext { alertSummary("rule-margin", raw) }
        assertEquals("Gross profit for model x/{0} is -0.00006350 USD. Its margin is below the configured threshold", en)
        assertEquals(raw, alertSummary("rule-margin", en))
        UiLanguage.EN.inContext {
            assertEquals(raw, alertSummary("test", raw))
            assertEquals(raw + " other", alertSummary("rule-margin", raw + " other"))
            val cooldown = "供应商欠费，endpoint：ep-test，冷却至 2026-12-07T01:00:00Z"
            assertEquals("Overdue provider balance, endpoint ep-test, cooling down until 2026-12-07T01:00:00Z",
                alertSummary("rule-provider-billing", cooldown))
        }
    }
}
