package org.zooway.control.billing

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.accounts.management.AccountImportRow
import org.zooway.control.accounts.management.applyTeams
import org.zooway.control.accounts.newSecret
import org.zooway.control.accounts.store.recordTeamVersions
import org.zooway.control.api.admin.billing.CostAnalyticsController
import org.zooway.control.api.portal.billing.TeamBillingController
import org.zooway.control.api.portal.observability.TeamAuditController
import org.zooway.control.asTestOperator
import org.zooway.control.billing.reports.CostAnalyticsQuery
import org.zooway.control.billing.reports.CostSelection
import org.zooway.control.config.InferenceRetention
import org.zooway.control.http.HistoryWindow
import org.zooway.control.observability.external.ExternalObservability
import org.zooway.control.reporting.OperationsReportFacade
import org.zooway.control.reporting.TeamAuditHistoryQuery
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class OrganizationCostTest {
    @Test fun `generic plans bound the actual scoped report depth check and move between adjacent UUID paths`() {
        PostgresFixture.open().use { pg ->
            // A realistic spread of ancestor paths lets the planner choose without disabling sequential scans.
            pg.db.update("""WITH roots AS (INSERT INTO account_team(id,name)
                SELECT gen_random_uuid(),'root-'||n FROM generate_series(1,4096) n RETURNING id,name)
                INSERT INTO account_team(id,name,parent_team_id,org_path,org_depth)
                SELECT gen_random_uuid(),name||'-child',id,'/'||id||'/',1 FROM roots""")
            val left = UUID(0, 10)
            val selected = UUID(0, 11)
            val right = UUID(0, 12)
            val parent = UUID.randomUUID()
            for (id in listOf(left, selected, right, parent)) {
                pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", id, id.toString())
                pg.db.update("""INSERT INTO account_team(id,name,parent_team_id,org_path,org_depth)
                    VALUES (gen_random_uuid(),'direct',?,?,1)""", id, "/$id/")
            }
            pg.db.recordTeamVersions(pg.db.queryForList("SELECT id FROM account_team", UUID::class.java).requireNoNulls())
            pg.db.execute("ANALYZE account_team")
            pg.db.execute("ANALYZE account_team_version")
            pg.tx.executeWithoutResult {
                pg.db.execute(ConnectionCallback { c -> c.unwrap(PGConnection::class.java).prepareThreshold = 1 })
                pg.db.execute("SET LOCAL plan_cache_mode=force_generic_plan")
                val tree = AccountFixture(pg.db, pg.tx)
                val fields = pg.mapper.createObjectNode().put("teamId", selected.toString()).put("parentTeamId", parent.toString())
                val row = AccountImportRow(0, fields.properties().associate { it.key to it.value })
                applyTeams(tree.teamQuery, tree.teamChanges, listOf(row), false, UUID(0, 0))
                CostAnalyticsQuery(pg.reporting.named).overview("24h", null, null, "CNY", orgTeamId = selected)
                for (prefix in listOf("WITH org_teams AS", "SELECT EXISTS(SELECT FROM account_team WHERE NOT deleted", "UPDATE account_team SET org_depth")) {
                    assertIndexBounds(pg, prefix)
                }
            }
            fun childPath(id: UUID) = pg.db.queryForObject("SELECT org_path FROM account_team WHERE parent_team_id=? AND name='direct'",
                String::class.java, id)
            assertEquals("/$left/", childPath(left))
            assertEquals("/$parent/$selected/", childPath(selected))
            assertEquals("/$right/", childPath(right))
        }
    }

    private fun assertIndexBounds(pg: PostgresFixture, queryPrefix: String) {
        // Explain the server-side statement prepared by the real application on this connection.
        val explain = pg.db.queryForObject("""SELECT format('EXPLAIN (COSTS OFF) EXECUTE %I(%s)', name,
            array_to_string(array_fill('NULL'::text, ARRAY[cardinality(parameter_types)]), ',')) FROM pg_prepared_statements
            WHERE starts_with(statement,?) AND generic_plans>0""", String::class.java, queryPrefix)!!
        val lines = pg.db.queryForList(explain, String::class.java).requireNoNulls()
        val report = queryPrefix == "WITH org_teams AS"
        val index = if (report) "account_team_version_path" else "account_team_org_prefix"
        val bounded = lines.zipWithNext().any { (scan, condition) ->
            scan.contains(index) && condition.contains("Index Cond:") && condition.contains("org_path")
                && condition.contains(" >= ") && condition.contains(" < ") && condition.contains('$')
        }
        val plan = lines.joinToString("\n")
        assertTrue(bounded, "$queryPrefix\n$plan")
        if (report) {
            assertTrue(lines.any { it.contains("CTE Scan on org_teams g") }, "Team metadata must read the selected subtree\n$plan")
            assertTrue(lines.any { it.contains("account_team_version_at") }, "Acceptance lookup must use the team history index\n$plan")
        }
    }

    @Test fun `moving a department keeps existing sales and purchases under their old ancestor without granting portal access`() {
        PostgresFixture.open().use { pg ->
            val bill = BillingLedgerTest.Accounts(pg)
            pg.db.recordTeamVersions(listOf(bill.team))
            val tree = AccountFixture(pg.db, pg.tx)
            val teams = tree.administration
            val old = teams.createTeam(AccountAdministrationService.NewTeam("left"), false).id
            val new = teams.createTeam(AccountAdministrationService.NewTeam("right"), false).id
            val branch = teams.createTeam(AccountAdministrationService.NewTeam("subdepartment"), false).id
            val diagnostic = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state WHERE singleton", UUID::class.java)!!
            fun move(id: UUID, parent: UUID) {
                val fields = pg.mapper.createObjectNode().put("teamId", id.toString()).put("parentTeamId", parent.toString())
                val row = AccountImportRow(0, fields.properties().associate { it.key to it.value })
                pg.tx.executeWithoutResult { applyTeams(tree.teamQuery, tree.teamChanges, listOf(row), false, diagnostic) }
            }
            move(branch, old)
            move(bill.team, branch)
            fun sale(id: String) {
                // The shared ledger setup predates both moves. Capture the actual acceptance after each assignment.
                val accepted = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
                bill.events.accept(bill.finish(id, "one", "A", 0, 1_000_000, 0).put("startedAt", accepted.toString()))
                bill.events.accept(bill.outcome(id, "one").put("startedAt", accepted.toString()))
            }
            sale("organization-sale")
            val reports = OperationsReportFacade(pg.reporting, ExternalObservability(MockEnvironment(), pg.mapper, InferenceRetention(Duration.ofDays(7))))
            val controller = CostAnalyticsController(bill.credentials, reports)
            val admin = MockHttpServletRequest().asTestOperator()
            fun amounts(org: UUID?): Pair<BigDecimal,BigDecimal> {
                val report = controller.read(admin, "24h", null, null, "CNY", org)
                if (org != null) {
                    assertEquals(org, report["orgTeamId"])
                    assertEquals("historical", report["orgAttribution"])
                }
                val summary = report["summary"] as Map<*,*>
                return (summary["revenue"] as BigDecimal).stripTrailingZeros() to (summary["purchaseCost"] as BigDecimal).stripTrailingZeros()
            }
            val original = amounts(null)
            val zero = BigDecimal.ZERO to BigDecimal.ZERO
            assertTrue(original.first > BigDecimal.ZERO && original.second > BigDecimal.ZERO)
            assertEquals(original, amounts(bill.team))
            assertEquals(original, amounts(old))
            assertEquals(zero, amounts(new))
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { amounts(UUID.randomUUID()) }.statusCode.value())
            assertNoChildAccess(pg, bill, old)
            move(branch, new)
            assertEquals(original, amounts(old))
            assertEquals(zero, amounts(new))
            assertEquals(original, amounts(null))
            sale("organization-sale-new")
            assertEquals(original, amounts(old))
            assertEquals(original, amounts(new))
            assertEquals(original.first + original.first to original.second + original.second, amounts(branch))
            assertEquals(amounts(branch), amounts(null))
            assertEquals(branch, teams.team(bill.team)["parentTeamId"])
            assertEquals("/$new/$branch/", teams.team(bill.team)["orgPath"])
            val page = (teams.teamsPage(1, 200)["items"] as List<*>).filterIsInstance<Map<*,*>>()
            assertEquals("/$new/$branch/", page.single { it["id"] == bill.team }["orgPath"])
            assertNull(page.single { it["id"] == new }["parentTeamId"])
            assertNoChildAccess(pg, bill, new)
        }
    }

    @Test fun `month close retains 100 for the original department and 30 plus 20 after the split even for late charges`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val old = UUID.randomUUID()
            val new = UUID.randomUUID()
            val a = UUID.randomUUID()
            val b = UUID.randomUUID()
            val c = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'原部门'),(?,'新部门')", old, new)
            fun child(team: UUID, name: String, parent: UUID, cost: String) {
                pg.db.update("""INSERT INTO account_team(id,name,parent_team_id,org_path,org_depth,cost_center)
                    VALUES (?,?,?,?,1,?)""", team, name, parent, "/$parent/", cost)
            }
            child(a, "甲", old, "CC-A")
            pg.db.recordTeamVersions(listOf(old, new, a))
            val received = pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,public_model)
                VALUES ('late',?,?,?,'chat')""", received, received, a)
            pg.db.update("""UPDATE account_team SET name='甲现名',parent_team_id=?,org_path=?,cost_center='changed',
                billing_mode='POSTPAID' WHERE id=?""", new, "/$new/", a)
            pg.db.update("UPDATE account_team SET name='原部门现名' WHERE id=?", old)
            pg.db.recordTeamVersions(listOf(a, old))
            pg.db.update("UPDATE account_team SET deleted=true WHERE id IN (?,?)", a, old)
            child(b, "乙", new, "CC-B")
            child(c, "丙", new, "CC-C")
            pg.db.recordTeamVersions(listOf(a, old, b, c))
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,public_model,
                    sale_status,sale_currency,sale_amount) VALUES
                ('after-b',now(),now(),?,'chat','priced','CNY',30),('after-c',now(),now(),?,'chat','priced','CNY',20)""", b, c)
            pg.db.update("""UPDATE billing_request SET sale_status='priced',sale_currency='CNY',sale_amount=100
                WHERE request_id='late'""")
            pg.db.update("""INSERT INTO billing_attempt(request_id,attempt_id,started_at,usage_status,purchase_status,
                purchase_currency,purchase_amount) VALUES ('late','retry',now(),'final','priced','CNY',12)""")
            val query = CostAnalyticsQuery(pg.reporting.named)
            val window = HistoryWindow.require(received.toInstant().minusSeconds(1),
                pg.db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant().plusSeconds(1))
            fun read(root: UUID? = null, mode: String? = null) = query.overview("month", null, mode, "CNY",
                orgTeamId = root, selection = CostSelection(window = window))
            fun revenue(report: Map<String, Any?>) = ((report["summary"] as Map<*,*>)["revenue"] as BigDecimal).intValueExact()
            val report = read()
            assertEquals("historical", report["orgAttribution"])
            assertEquals(150, revenue(report))
            val rows = (report["byTeam"] as List<*>).filterIsInstance<Map<*, *>>()
            assertEquals(mapOf("甲" to 100, "乙" to 30, "丙" to 20), rows.associate {
                it["name"] to (it["revenue"] as BigDecimal).intValueExact()
            })
            val former = rows.single { it["id"] == a }
            assertEquals("CC-A", former["costCenter"])
            assertEquals("原部门", former["parentTeamName"])
            assertEquals(old, former["parentTeamId"])
            assertEquals("/$old/", former["orgPath"])
            assertEquals(1, former["orgDepth"])
            assertEquals(false, former["active"])
            assertEquals("PREPAID", former["billingMode"])
            assertEquals(12, (former["cost"] as BigDecimal).intValueExact())
            assertEquals(100, revenue(read(old, "PREPAID")))
            assertEquals(100, revenue(read(a)))
            assertEquals(50, revenue(read(new)))
            assertEquals(0, revenue(read(mode = "POSTPAID")))
        }
    }

    @Test fun `missing early version keeps only its original team and never infers a present ancestor`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val parent = UUID.randomUUID()
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'later parent')", parent)
            pg.db.update("""INSERT INTO account_team(id,name,parent_team_id,org_path,org_depth,cost_center)
                VALUES (?,'later name',?,?,1,'later cost center')""", team, parent, "/$parent/")
            pg.db.recordTeamVersions(listOf(parent, team))
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,public_model,
                sale_status,sale_currency,sale_amount) VALUES ('legacy',now(),now()-interval '1 hour',?,'chat','priced','CNY',42)""", team)
            fun rows(root: UUID?) = CostAnalyticsQuery(pg.reporting.named).overview("24h", null, null, "CNY",
                orgTeamId = root)["byTeam"] as List<*>
            val row = rows(null).single() as Map<*,*>
            assertEquals(team, row["id"])
            assertEquals("missing", row["orgAttribution"])
            for (field in listOf("name","parentTeamId","parentTeamName","orgPath","orgDepth","costCenter","billingMode","orgVersionId"))
                assertNull(row[field], field)
            assertEquals(42, (row["revenue"] as BigDecimal).intValueExact())
            assertEquals(row, rows(team).single())
            assertTrue(rows(parent).isEmpty())
        }
    }

    private fun assertNoChildAccess(pg: PostgresFixture, bill: BillingLedgerTest.Accounts, parent: UUID) {
        val actor = UUID.randomUUID()
        val token = newSecret("lgs_")
        pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')", actor, "manager-$actor")
        pg.db.update("INSERT INTO account_member(user_id,team_id,team_admin) VALUES (?,?,true)", actor, parent)
        pg.db.update("INSERT INTO account_session(digest,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')", credentialDigest(token), actor)
        val request = MockHttpServletRequest().apply { addHeader("Authorization", "Bearer $token") }
        val from = bill.accepted.minusSeconds(2)
        val to = bill.accepted.plusSeconds(10)
        val bills = TeamBillingController(bill.credentials, bill.reports)
        val audit = TeamAuditController(bill.credentials, TeamAuditHistoryQuery(pg.db, pg.reporting))
        bills.statement(request, parent, from, to)
        audit.page(request, parent, from, to, null, null, 1, 10)
        assertEquals(404, assertThrows(ResponseStatusException::class.java) { bills.statement(request, bill.team, from, to) }.statusCode.value())
        assertEquals(403, assertThrows(ResponseStatusException::class.java) {
            audit.page(request, bill.team, from, to, null, null, 1, 10)
        }.statusCode.value())
    }
}
