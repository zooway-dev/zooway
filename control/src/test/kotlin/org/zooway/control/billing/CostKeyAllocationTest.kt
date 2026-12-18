package org.zooway.control.billing

import org.zooway.common.access.financialDownloadPath
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.store.recordTeamVersions
import org.zooway.control.api.admin.billing.CostAnalyticsController
import org.zooway.control.asTestOperator
import org.zooway.control.config.InferenceRetention
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.reporting.OperationsReportFacade
import org.zooway.control.reporting.export.CsvDownloadClient
import org.zooway.control.reporting.export.FinancialExportQuery
import org.zooway.control.reporting.export.FinancialExportService
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.server.ResponseStatusException

internal class CostKeyAllocationTest {
    private fun rows(report: Map<String, Any?>, field: String = "byKey") =
        (report.getValue(field) as List<*>).map { it as Map<*, *> }

    @Test fun `same-name rotation playground and unassigned keys reconcile per team and currency including retries`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val a = BillingLedgerTest.Accounts(pg)
            val department = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'Engineering')", department)
            pg.db.update("UPDATE account_team SET parent_team_id=?,org_path=?,org_depth=1 WHERE id=?", department, "/$department/", a.team)
            pg.db.recordTeamVersions(listOf(department, a.team))
            val old = pg.apiKey(a.team)
            val current = pg.apiKey(a.team)
            val other = pg.apiKey(a.team)
            val hidden = pg.apiKey(a.team)
            pg.db.update("UPDATE account_api_key SET name='=same,name',key_prefix='sk-userapi-dev-A--B••••cdef' WHERE id IN (?,?)", old, current)
            pg.db.update("UPDATE account_api_key SET key_prefix='sk-userapi-dev-qa-AbcD••••1234' WHERE id=?", other)
            pg.db.update("UPDATE account_api_key SET playground=true,name='hidden',key_prefix='hidden' WHERE id=?", hidden)
            // Accounts.accepted predates the department assignment in this fixture.
            val accepted = pg.db.queryForObject("SELECT clock_timestamp()",java.sql.Timestamp::class.java)!!.toInstant()
            val keys = listOf(old, current, other, hidden, null)
            for ((index, key) in keys.withIndex()) {
                val id = "by-key-$index"
                if (key == old) a.events.accept(a.finish(id, "first", "A", 0, 1000000, 0).put("startedAt", accepted.toString()))
                a.events.accept(a.finish(id, "last", "B", 1000, 0, 0).put("startedAt", accepted.toString()))
                val outcome = a.outcome(id, "last").put("startedAt", accepted.toString())
                if (key != null) outcome.put("keyId", key.toString())
                a.events.accept(outcome)
            }
            pg.db.update("UPDATE account_api_key SET deleted=true WHERE id=?", old)
            pg.db.update("UPDATE billing_attempt SET purchase_currency='USD' WHERE request_id='by-key-2'")
            val reports = OperationsReportFacade(pg.reporting, ExternalObservability(MockEnvironment(), pg.mapper, InferenceRetention(Duration.ofDays(7))))
            val controller = CostAnalyticsController(a.credentials, reports)
            val request = MockHttpServletRequest().asTestOperator()
            fun read(currency: String = "CNY", tag: String? = null, model: String? = null, team: UUID? = null) =
                controller.read(request, "7d", null, null, currency, department, team, model, tag,
                    accepted.minusSeconds(1), accepted.plusSeconds(10))
            for (currency in listOf("CNY", "USD")) {
                val report = read(currency)
                val team = rows(report, "byTeam").single()
                for (field in listOf("requests", "revenue", "cost", "pending")) {
                    val sum = rows(report).sumOf { it[field].toString().toBigDecimal() }
                    assertEquals(0, sum.compareTo(team[field].toString().toBigDecimal()), "$currency $field")
                }
            }
            val all = rows(read()).associateBy { it["keyId"] }
            assertEquals(keys.toSet(), all.keys)
            assertEquals(true, all.getValue(old)["deleted"])
            assertEquals(false, all.getValue(current)["deleted"])
            assertEquals(0, BigDecimal("4.001").compareTo(all.getValue(old)["cost"] as BigDecimal))
            assertEquals("在线体验", all.getValue(hidden)["keyName"])
            assertEquals(true, all.getValue(hidden)["playground"])
            assertNull(all.getValue(hidden)["keyPrefix"])
            assertEquals("未归属 Key", all.getValue(null)["keyName"])
            assertTrue(rows(read(team = department)).isEmpty())
            assertTrue(rows(read(model = "not-this-model")).isEmpty())
            assertTrue(rows(read(tag = "userapi")).isEmpty())
            assertThrows(ResponseStatusException::class.java) { read(tag = "bad_tag") }
            val filtered = read(tag = "userapi-dev", model = a.customer, team = a.team)
            assertEquals(setOf(old, current), rows(filtered).map { it["keyId"] }.toSet())
            assertEquals(2L, rows(filtered, "byTeam").single()["requests"])
            val exports = FinancialExportService(FinancialExportQuery(pg.reporting), CsvDownloadClient())
            val response = MockHttpServletResponse()
            var authorized = 0
            exports.costKeys(response, { authorized++ }) { filtered }
            assertEquals(2, authorized)
            assertTrue(financialDownloadPath("GET", "/admin/v1/api/analytics/cost/keys/export"))
            val csv = response.contentAsByteArray.toString(Charsets.UTF_8)
            assertEquals(3, csv.trimEnd().lines().size)
            assertTrue(csv.contains(old.toString()) && csv.contains(current.toString()))
            assertTrue(csv.contains("\"'=same,name\"") && csv.contains("sk-userapi-dev-A--B••••cdef"))
            assertFalse(csv.contains("hidden") || csv.contains(other.toString()))
        }
    }
}
