package org.zooway.control.diagnostics

import org.zooway.common.delegation.DIAGNOSTIC_AUTHORIZATION_PATH
import org.zooway.common.delegation.DIAGNOSTIC_OPERATOR_HEADER
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorAccountsTest.AdminHttp
import org.zooway.control.billing.BillingLedgerTest
import org.zooway.control.billing.NativeSettlementTest
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.ledger.ChatBillingEvidence
import org.zooway.control.billing.ledger.ChatBillingFacts
import org.zooway.control.billing.ledger.ChatSnapshot
import org.zooway.control.billing.ledger.OpenChatRow
import org.zooway.control.billing.ledger.RequestFacts
import org.zooway.control.events.ReportedEvent
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class ModelTrialTest {
    private fun revision(pg: PostgresFixture) =
        pg.db.queryForObject("SELECT revision FROM catalog_global_policy WHERE id=1", Long::class.java)!!

    private fun trial(http: AdminHttp, endpoint: String, revision: Long, parent: String, status: Int = 200) =
        http.call(post(DIAGNOSTIC_AUTHORIZATION_PATH, "trial").param("target", endpoint)
            .param("expectedRevision", revision.toString()).header("X-Request-Id", parent)
            .header(DIAGNOSTIC_OPERATOR_HEADER, "Bearer ${http.root}"), http.service, expected = status)

    @Test fun trialChecksExclusionsAndRateAcrossRequestsWithoutPublishing() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            NativeSettlementTest.Account(pg, "openai-chat", emptyMap())
            val http = AdminHttp(pg)
            val version = revision(pg)
            trial(http, "ep", version + 1, "stale", 409)
            pg.db.update("""UPDATE account_team SET denied_models=ARRAY['public']
                WHERE id=(SELECT diagnostic_team_id FROM operator_system_state)""")
            trial(http, "ep", version, "excluded", 403)
            pg.db.update("""UPDATE account_team SET denied_models='{}',billing_mode='PREPAID'
                WHERE id=(SELECT diagnostic_team_id FROM operator_system_state)""")
            assertTrue(trial(http, "ep", version, "already-listed").at("/target/published").booleanValue())
            pg.db.update("UPDATE catalog_publication SET active=false WHERE public_model='public'")
            val fresh = trial(http, "ep", version, "unlisted")
            assertFalse(fresh.at("/target/published").booleanValue())
            assertFalse(fresh.at("/target/purchaseConfigured").booleanValue())
            assertEquals("native", fresh.at("/target/publicModel").asString())
            trial(http, "ep", version, "third")
            trial(http, "ep", version, "over-limit", 429)
            assertEquals(3, pg.db.queryForObject("SELECT count(*) FROM operator_audit WHERE action='diagnostics.trial_authorized'", Int::class.java))
            assertEquals(false, pg.db.queryForObject("SELECT active FROM catalog_publication WHERE public_model='public'", Boolean::class.java))
        }
    }

    @Test fun changedOrMissingAttemptCountConflictsOnlyForTrialOutcomes() {
        val mapper = JsonMapper.shared()
        val journal = BillingEvidenceJournal(mapper)
        val facts = ChatBillingFacts(mapper)
        val opened = OpenChatRow(LocalDate.of(2026, 1, 5), Instant.parse("2026-01-05T00:00:00Z"))
        val ordinary = mapper.createObjectNode().put("event", "request_outcome").put("schemaVersion", 2)
            .put("service", "gateway").put("timestamp", opened.firstSeen.toString()).put("requestId", "child")
            .put("attemptId", "first").put("attemptCount", 1)
        val trial = ordinary.deepCopy()
        trial.putObject("siteTrial").put("requestId", "parent").put("endpointId", "A").put("authorizedAt", opened.firstSeen.toString())
        fun evidence(data: ObjectNode): ChatBillingEvidence {
            val event = requireNotNull(ReportedEvent.read(data))
            return ChatBillingEvidence(event, journal.fingerprint(event), opened)
        }
        for (payload in listOf(ordinary, trial)) {
            val first = evidence(payload)
            val saved = payload.deepCopy().put("_digest", first.fingerprint)
            val snapshot = ChatSnapshot(mapOf("child" to RequestFacts(saved, true, null)), emptyMap())
            assertNull(facts.merge(first, snapshot) { null })
            for (replay in listOf(payload.deepCopy().put("attemptCount", 2), payload.deepCopy().apply { remove("attemptCount") })) {
                val change = facts.merge(evidence(replay), snapshot) { null }
                if (payload === ordinary) assertNull(change) else {
                    val conflict = requireNotNull(change).fact
                    assertTrue(conflict.path("_conflict").asBoolean())
                    val difference = conflict.at("/_review/differences/attemptCount")
                    assertEquals(1, difference.path("first").asInt())
                    assertEquals(replay.path("attemptCount"), difference.path("conflicting"))
                }
            }
        }
    }

    @Test fun actualUsageAndPurchaseSurviveLateArrivalButOnlyTheAuthorizedEndpointIsExempt() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val account = BillingLedgerTest.Accounts(pg)
            val grant = trial(AdminHttp(pg), "A", revision(pg), "trial-parent")
            val authorizedAt = pg.mapper.treeToValue(grant.path("authorizedAt"), Instant::class.java)
            val outcome = account.outcome("trial-child", "a").put("attemptCount", 1)
                .put("teamId", grant.at("/identity/teamId").asString()).put("keyId", grant.at("/identity/keyId").asString())
            outcome.putObject("siteTrial").put("requestId", "trial-parent").put("authorizedAt", authorizedAt.toString()).put("endpointId", "A")
            val finish = account.finish("trial-child", "a", "A", 0, 1, 1)
            account.events.accept(outcome)
            assertEquals("awaiting_usage", account.reports.request("trial-child")["sale_status"])
            account.events.accept(finish)
            account.events.accept(outcome)
            account.ledger.recheck("trial-child")
            assertEquals("not_billable", account.reports.request("trial-child")["sale_status"])
            val cost = pg.db.queryForObject("SELECT purchase_amount FROM billing_attempt WHERE request_id='trial-child'", BigDecimal::class.java)!!
            assertEquals(0, BigDecimal("0.000012").compareTo(cost))
            assertEquals("site_trial", pg.db.queryForObject("SELECT sale_quote->>'reason' FROM billing_request WHERE request_id='trial-child'", String::class.java))
            account.events.accept(account.finish("mismatch", "a", "B", 0, 1, 1))
            account.events.accept(outcome.deepCopy().put("requestId", "mismatch"))
            assertEquals("conflicting_records", account.reports.request("mismatch")["sale_status"])
        }
    }
}
