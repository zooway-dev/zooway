package org.zooway.control.accounts.management

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.portal.AccountProfileQuery
import org.zooway.control.accounts.management.AccountAdministrationService.NewTeam
import org.zooway.control.accounts.management.AccountAdministrationService.NewUser
import org.zooway.control.accounts.management.AccountAdministrationService.TeamExpiry
import org.zooway.control.api.admin.accounts.AccountAdminController
import org.zooway.control.api.portal.billing.TeamBillingController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.reports.BillingReportQuery
import org.zooway.control.billing.wallet.WalletFunding
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class TeamExpiryTest {
    @Test fun `the earlier team or key deadline applies to ordinary and Playground identities without changing billing terms`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val env = MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", UUID.randomUUID().toString())
            val accounts = AccountFixture(pg.db, pg.tx)
            val credentials = accounts.credentials(env)
            val wallets = accounts.wallets
            val admin = AccountAdminController(credentials, accounts.administration, accounts.pricingPreview)
            val operator = MockHttpServletRequest().asTestOperator()
            val deadline = Instant.ofEpochSecond(Instant.now().epochSecond + 3600)
            val earlier = deadline.minusSeconds(60)
            val team = admin.createTeam(operator, NewTeam("trial", "POSTPAID", "CNY", BigDecimal.TEN, deadline)).id
            fun versions() = pg.db.queryForList("""SELECT snapshot->>'billingMode' AS mode,
                (snapshot->>'expiresAt')::timestamptz AS deadline,(snapshot->>'active')::boolean AS active
                FROM account_team_version WHERE team_id=? ORDER BY effective_at,version_id""", team)
            assertEquals(mapOf("mode" to "POSTPAID", "deadline" to Timestamp.from(deadline), "active" to true), versions().single())
            val password = UUID.randomUUID().toString()
            val user = admin.createUser(operator, NewUser("trial-user", password)).getValue("id")
            admin.addMember(operator, team, user)
            val keys = accounts.portalKeys
            val short = keys.issue(user, KeyRequest(team, "short", expiresAt = earlier))
            val long = keys.issue(user, KeyRequest(team, "long"))
            val session = credentialDigest(credentials.login("trial-user", password))
            fun portalDeadline(): Instant? {
                val me = AccountProfileQuery(pg.db).me(session)
                val membership = (me["teams"] as List<*>).filterIsInstance<Map<*, *>>().single { it["id"] == team }
                assertTrue("expiresAt" in membership)
                return (membership["expiresAt"] as Timestamp?)?.toInstant()
            }
            assertEquals(deadline, portalDeadline())
            val playground = pg.tx.execute { keys.playground(session, team) }
            val snapshots = accounts.gatewayAccess
            fun deadlines() = snapshots.access().keys().values.filter { it.teamId() == team }
                .associate { it.keyId() to it.expiresAt() }
            val expected = mapOf(short.id to earlier, long.id to deadline, playground.keyId to deadline)
            assertEquals(expected, deadlines())
            assertEquals(deadline, (admin.team(operator, team)["expiresAt"] as Timestamp).toInstant())
            assertEquals(false, admin.teams(operator).single { it["id"] == team }["expired"])
            val diagnostic = admin.teams(operator).single { it["diagnostic"] == true }["id"] as UUID
            assertEquals(403, assertThrows(ResponseStatusException::class.java) {
                admin.updateTeam(operator, diagnostic, TeamExpiry(deadline))
            }.statusCode.value())
            assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                admin.updateTeam(operator, team, TeamExpiry(deadline, true))
            }.statusCode.value())
            assertEquals(400, assertThrows(ResponseStatusException::class.java) {
                admin.createTeam(operator, NewTeam("invalid", expiresAt = deadline, neverExpires = true))
            }.statusCode.value())
            admin.updateTeam(operator, team, TeamExpiry(expiresAt = null))
            admin.updateTeam(operator, team, TeamExpiry(deadline))
            wallets.funding.configure(team, "POSTPAID", "CNY", BigDecimal.TEN)
            assertEquals(1, versions().size)
            assertEquals(expected, deadlines())
            val past = deadline.minusSeconds(7200)
            admin.updateTeam(operator, team, TeamExpiry(past))
            assertEquals(past, portalDeadline())
            assertEquals(expected.keys.associateWith { past }, deadlines())
            assertEquals(true, admin.team(operator, team)["expired"])
            val page = (admin.teamsPage(operator, 1, 50)["items"] as List<*>).filterIsInstance<Map<*,*>>()
            assertEquals(true, page.single { it["id"] == team }["expired"])
            val reused = keys.playground(session, team)
            assertEquals(playground.keyId, reused.keyId)
            assertEquals(playground.teamId, reused.teamId)
            assertEquals(playground.userId, reused.userId)
            assertEquals(playground.digest, reused.digest)
            val fresh = credentials.login("trial-user", password)
            val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $fresh") }
            val billing = TeamBillingController(credentials, BillingReportQuery(pg.db, pg.tx, pg.mapper))
            assertTrue(billing.statement(request, team, past, deadline).containsKey("dailyTrend"))
            val receipt = UUID.randomUUID()
            repeat(2) {
                wallets.funding.creditReceipt(team, receipt, WalletFunding("CNY", BigDecimal.ONE, "trial settlement"), pg.financeActor)
            }
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM billing_credit_receipt WHERE team_id=?", Int::class.java, team))
            assertEquals("POSTPAID", wallets.query.view(team).billingMode)
            assertEquals(0, BigDecimal.TEN.compareTo(wallets.query.view(team).creditLimit))
            admin.updateTeam(operator, team, TeamExpiry(neverExpires = true))
            assertNull(portalDeadline())
            assertNull(admin.team(operator, team)["expiresAt"])
            assertEquals(mapOf(short.id to earlier, long.id to null, playground.keyId to null), deadlines())
            assertEquals(listOf(true, false, true), versions().map { it["active"] })
            assertEquals(listOf(Timestamp.from(deadline), Timestamp.from(past), null), versions().map { it["deadline"] })
            wallets.funding.configure(team, "PREPAID", "CNY")
            assertEquals(listOf("POSTPAID", "POSTPAID", "POSTPAID", "PREPAID"), versions().map { it["mode"] })
        }
    }
}
