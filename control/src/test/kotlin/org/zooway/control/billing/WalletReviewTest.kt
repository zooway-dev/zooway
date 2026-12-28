package org.zooway.control.billing

import org.zooway.control.PostgresFixture
import org.zooway.control.audit.beginOperatorAudit
import org.zooway.control.audit.finishOperatorAudit
import org.zooway.control.billing.reports.WalletHistoryPage
import org.zooway.control.billing.wallet.WalletFunding
import org.zooway.control.pricing.PricingQuery
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes

internal class WalletReviewTest {
    private fun team(pg: PostgresFixture): UUID = UUID.randomUUID().also {
        pg.db.update("INSERT INTO account_team(id,name,billing_mode) VALUES (?,?,'POSTPAID')", it, "client-$it")
    }

    @Test fun `exact lookup verifies each posting by book and team without depending on a prepaid wallet`() {
        PostgresFixture.dml().use { pg ->
            val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
            val client = team(pg)
            val other = team(pg)
            val first = UUID.randomUUID()
            val second = UUID.randomUUID()
            val payment = WalletFunding("USD", BigDecimal("1.00000000000000000001"), "transfer")
            fun entries(id: UUID, ref: UUID, from: Instant? = null, to: Instant? = null): List<Map<*, *>> {
                val page = wallets.history.adminEntries(id, WalletHistoryPage(), from, to, ref) as Map<*, *>
                val rows = page["items"] as List<*>
                assertEquals(rows.size.toLong(), page["total"])
                return rows.map { it as Map<*, *> }
            }
            for (ref in listOf(first, second)) {
                repeat(2) { wallets.funding.creditReceipt(client, ref, payment, pg.financeActor) }
                val receipt = entries(client, ref).single()
                assertEquals("receipt", receipt["kind"])
                assertEquals(ref.toString(), receipt["reference"])
                assertEquals(payment.amount, receipt["amount"])
                assertTrue(entries(other, ref).isEmpty())
            }
            val later = Instant.now().plusSeconds(3600)
            assertTrue(entries(client, first, later, later.plusSeconds(600)).isEmpty())
            wallets.funding.creditReceipt(other, first, payment.copy(reason = "other"), pg.financeActor)
            assertEquals("other", entries(other, first).single()["reason"])
            assertEquals("transfer", entries(client, first).single()["reason"])

            wallets.funding.configure(client, "PREPAID", "USD")
            repeat(2) { wallets.funding.fund(client, first, payment, pg.financeActor) }
            assertEquals(payment.amount, wallets.query.view(client).balance)
            assertEquals(listOf("funding", "receipt"), entries(client, first).map { it["kind"].toString() }.sorted())
            assertEquals("receipt", entries(client, second).single()["kind"])
            val debit = UUID.randomUUID()
            wallets.funding.fund(client, debit, payment.copy(amount = BigDecimal.ONE.negate()), pg.financeActor)
            assertEquals(BigDecimal.ONE.negate(), entries(client, debit).single()["amount"])
        }
    }

    @Test fun `only operators see the last verified credit change and audit retains both exact values`() {
        PostgresFixture.dml().use { pg ->
            val wallets = WalletFixture(pg.db, pg.tx, PricingQuery(pg.db))
            val client = team(pg)
            fun change(amount: String, expected: String) {
                val route = "/admin/billing/wallets/{team}"
                val request = MockHttpServletRequest("PUT", route)
                val previous = RequestContextHolder.getRequestAttributes()
                val attributes = ServletRequestAttributes(request)
                RequestContextHolder.setRequestAttributes(attributes)
                try {
                    val attempt = pg.db.beginOperatorAudit(request, pg.financeActor, "finance", route, "")
                    wallets.funding.configure(client, "POSTPAID", if (amount == "-1") null else "USD", BigDecimal(amount))
                    pg.db.finishOperatorAudit(attempt, 204)
                    val row = pg.db.queryForMap("""SELECT summary->>'previousCreditLimit' AS old_limit,
                        summary->>'creditLimit' AS new_limit, summary->>'currency' AS currency FROM operator_audit
                        WHERE team_id=? AND id=? AND action='wallet.terms_updated'""",client,attempt.id)
                    assertEquals(expected, row["old_limit"])
                    assertEquals(amount, row["new_limit"])
                    assertEquals("USD", row["currency"])
                } finally {
                    attributes.requestCompleted()
                    RequestContextHolder.setRequestAttributes(previous)
                }
                assertEquals(expected, wallets.history.adminWallet(client).previousCreditLimit)
                assertFalse(pg.mapper.writeValueAsString(wallets.query.view(client).forDisplay()).contains("previousCreditLimit"))
            }
            assertNull(wallets.history.adminWallet(client).previousCreditLimit)
            change("0", "-1")
            change("2.00000000000000000001", "0")
            change("2.00000000000000000002", "2.00000000000000000001")
            change("-1", "2.00000000000000000002")
            assertNull(wallets.history.adminWallet(team(pg)).previousCreditLimit)
        }
    }
}
