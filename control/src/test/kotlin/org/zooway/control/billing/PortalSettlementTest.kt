package org.zooway.control.billing

import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.PostgresFixture
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.response.financialDecimals

internal class PortalSettlementTest {
    @Test fun `the portal separates proven wallet debits from historical receivables and unresolved requests`() {
        PostgresFixture.dml().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'test')", team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?,'CNY')", team)
            val key = pg.apiKey(team)
            val user = checkNotNull(pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key))
            val time = Instant.ofEpochMilli(System.currentTimeMillis())
            val window = HistoryWindow.require(time.minusSeconds(120), time.plusSeconds(60))
            fun bill(id: String, currency: String, amount: String, prepaid: Boolean,
                     status: String = "priced", accepted: Instant = time) {
                pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,key_id,
                    sale_status,sale_currency,sale_amount,hold_state,hold_wallet_backed,hold_currency,hold_team_id)
                    VALUES (?,now(),?,?,?,?,?,?,'settled',?,?,?)""", id, Timestamp.from(accepted), team, key,
                    status, currency, BigDecimal(amount), prepaid, currency, team)
            }
            bill("paid", "CNY", "2.00000000000000000001", true)
            bill("unpaid", "CNY", "5", true)
            bill("unproven", "CNY", "1", true)
            bill("unknown", "CNY", "-1", true, "awaiting_usage")
            bill("outside", "CNY", "9", true, accepted = window.to)
            bill("free", "CNY", "0", true)
            bill("department", "", "-1", false, "not_billable")
            bill("credit", "USD", "2.00000000000000000002", false)
            bill("credit-cny", "CNY", "3.1", false)
            pg.db.update("""INSERT INTO billing_wallet_entry(team_id,kind,reference,request_id,amount)
                VALUES (?,'sale','paid','paid',-2.00000000000000000001),
                    (?,'sale','unproven','unproven',-1)""", team, team)
            val correction = UUID.randomUUID()
            pg.db.update("""INSERT INTO billing_adjustment(id,request_id,currency,amount,reason,operator_id)
                VALUES (?,'paid','CNY',-0.1,'credit',?),(?,'credit','USD',0.2,'correction',?)""",
                correction, pg.financeActor, UUID.randomUUID(), pg.financeActor)
            // Two missing adjustment entries must not appear confirmed just because they net to zero.
            pg.db.update("""INSERT INTO billing_adjustment(id,request_id,currency,amount,reason,operator_id)
                VALUES (?,'unproven','CNY',-1,'credit',?),(?,'unproven','CNY',1,'correction',?)""",
                UUID.randomUUID(), pg.financeActor, UUID.randomUUID(), pg.financeActor)
            val reports = BillingReportQuery(pg.db, pg.tx, pg.mapper)
            fun summary() = financialDecimals(pg.mapper.valueToTree(reports.portalStatement(user, team, window)))["settlements"]
            assertFalse(summary().any { it["kind"].asString() == "debited" })
            pg.db.update("""INSERT INTO billing_wallet_entry(team_id,kind,reference,request_id,amount,operator_id)
                VALUES (?,'adjustment',?,'paid',0.1,?)""", team, correction.toString(), pg.financeActor.toString())
            val rows = summary()
            assertEquals(5, rows.size())
            fun row(currency: String, kind: String) =
                rows.single { it["currency"].asString() == currency && it["kind"].asString() == kind }
            assertEquals("1.90000000000000000001", row("CNY", "debited")["amount"].asString())
            assertEquals("2.20000000000000000002", row("USD", "receivable")["amount"].asString())
            assertEquals("3.1", row("CNY", "receivable")["amount"].asString())
            assertEquals("0", row("CNY", "free")["amount"].asString())
            assertEquals(3, row("CNY", "pending")["requests"].asInt())
            assertTrue(row("CNY", "pending")["amount"].isNull)
            assertThrows(ResponseStatusException::class.java) { reports.portalStatement(UUID.randomUUID(), team, window) }
        }
    }
}
