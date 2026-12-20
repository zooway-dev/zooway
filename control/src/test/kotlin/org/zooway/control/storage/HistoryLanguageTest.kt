package org.zooway.control.storage

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.zooway.common.i18n.UiLanguage
import org.zooway.control.PostgresFixture
import org.zooway.control.alerts.alertSummary
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import tools.jackson.databind.JsonNode

internal class HistoryLanguageTest {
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
