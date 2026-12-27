package org.zooway.control.accounts

import org.zooway.common.access.operatorAllows
import org.zooway.common.access.operatorPermissions
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorAccountsTest.AdminHttp
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*

internal class OperatorReadChoicesTest {
    private val teams = "/admin/accounts/choices/teams"
    private val users = "/admin/accounts/choices/users"
    private val tasks = "/admin/billing/tasks"

    private fun AdminHttp.session(scope: String): String {
        val name = "choices-$scope"
        provision(user(name), name, scope)
        return login(name)["sessionToken"].asString()
    }

    @Test fun `gateway paths and control templates only allow the exact choice and task operations`() {
        for (role in operatorPermissions) {
            val actor = setOf(role)
            assertEquals(role in setOf("pricing","catalog","finance","audit"), operatorAllows(actor, teams, "GET"))
            assertEquals(role == "audit", operatorAllows(actor, users, "GET"))
            assertFalse(operatorAllows(actor, "$teams/detail", "GET"))
            for (method in listOf("POST","HEAD","PATCH","DELETE")) {
                assertFalse(operatorAllows(actor, teams, method))
                assertFalse(operatorAllows(actor, users, method))
            }
            val readsTasks = role in setOf("operations","finance","audit")
            assertEquals(readsTasks, operatorAllows(actor, tasks, "GET"))
            for (id in listOf("{requestId}", UUID.randomUUID().toString())) {
                assertEquals(readsTasks, operatorAllows(actor, "$tasks/$id/attempts", "GET"))
                assertEquals(role == "operations", operatorAllows(actor, "$tasks/$id/release-concurrency", "POST"))
                assertFalse(operatorAllows(actor, "$tasks/$id/attempts", "POST"))
            }
        }
        val ops = setOf("operations")
        for (suffix in listOf("tasks/x/body","tasks/x/attempts/y","tasks/x/release-concurrency","batches","pending","requests","alerts","wallets")) {
            assertFalse(operatorAllows(ops, "/admin/billing/$suffix", "GET"))
        }
        for (suffix in listOf("accounts/business-pools","accounts/customer-concurrency-limits","outbound/security",
            "outbound/system-prompt-prefixes","redemptions")) {
            assertFalse(operatorAllows(setOf("audit"), "/admin/$suffix", "GET"))
        }
    }

    @Test fun `lookup projects names only and user lookup requires traffic and current membership in the selected team`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val team = UUID.randomUUID()
            val other = UUID.randomUUID()
            val now = Instant.now()
            pg.partitions().requests(now.atZone(ZoneOffset.UTC).toLocalDate())
            pg.db.update("""INSERT INTO account_team(id,name) VALUES (?,'Lab A'),(?,'Lab B'),(?,'Lab@example.invalid')""",
                team, other, UUID.randomUUID())
            pg.db.update("INSERT INTO account_team(id,name,deleted) VALUES (?,'Lab old',true)", UUID.randomUUID())
            pg.db.update("INSERT INTO account_team(id,name,expires_at) VALUES (?,'Lab expired',now())", UUID.randomUUID())
            fun member(name: String, used: Boolean): UUID {
                val id = UUID.randomUUID()
                pg.db.update("""INSERT INTO account_user(id,login,display_name,password_hash,email)
                    VALUES (?,?,?,'placeholder',?)""", id, "hidden-$id", name, "$id@example.invalid")
                pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?),(?,?)", id,team,id,other)
                if (used) pg.db.update("""INSERT INTO report_model_request(request_id,request_bucket,attempt_id,occurred_at,api,team_id,user_id)
                    VALUES (?,?,'first',now(),'chat',?,?)""", id.toString(), now.epochSecond / 10,team.toString(),id.toString())
                return id
            }
            val visible = member("Alex One", true)
            member("Alex Two", false)
            member("Alex@example.invalid", true)
            val audit = http.session("audit")
            for (token in listOf(audit, http.session("pricing"), http.session("catalog"), http.session("finance"))) {
                val page = http.call(get("$teams?q=Lab&page=2&size=1"),token)
                assertEquals(2,page["total"].asInt())
                assertEquals(pg.mapper.readTree("""{"id":"$other","name":"Lab B"}"""), page["items"].single())
                http.call(get("/admin/accounts/teams"),token,expected=403)
                http.call(get("/admin/accounts/users"),token,expected=403)
                http.call(get("/admin/accounts/teams/$team/members?page=1"),token,expected=403)
                if (token != audit) http.call(get("$users?q=Alex&page=1&teamId=$team"),token,expected=403)
            }
            for (query in listOf("q=", "q=a", "q=Lab&size=51", "q=Lab&size=0", "q=Lab&size=50&page=999")) {
                val params = if (query.contains("page=")) query else "$query&page=1"
                http.call(get("$teams?$params"),audit,expected=400)
            }
            http.call(get("$users?q=Alex&page=1"),audit,expected=400)
            fun find(id: UUID, q: String) = http.call(get("$users?q=$q&page=1&teamId=$id"),audit)["items"]
            assertEquals(pg.mapper.readTree("""{"id":"$visible","name":"Alex One"}"""),find(team,"Alex").single())
            assertTrue(find(other,"Alex").isEmpty)
            assertTrue(find(team,"hidden").isEmpty)
            pg.db.update("UPDATE account_member SET deleted=true WHERE team_id=? AND user_id=?",team,visible)
            assertTrue(find(team,"Alex").isEmpty)
        }
    }

    @Test fun `operations sees only job status and attempts while release rechecks the latest durable permit`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val http = AdminHttp(pg)
            val ops = http.session("operations")
            val finance = http.session("finance")
            val team = UUID.randomUUID()
            val request = UUID.randomUUID()
            val attempt = UUID.randomUUID()
            val now = Instant.now()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'Studio')", team)
            pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,created_at_ms,
                submission_request_id,submission_attempt_id,task_status,concurrency_provider_key,concurrency_key_id,upstream_id)
                VALUES ('public-job',?,'media','endpoint','model','media_task',?,?,?,'acceptance_unknown','private-slot',?,'private-job')""",
                team,now.toEpochMilli(),request,attempt,pg.apiKey(team))
            pg.db.update("""INSERT INTO async_task_attempt(request_id,attempt_id,retry_number,provider_status,provider_message,provider_task_id)
                VALUES (?,?,0,503,'private-message','private-job')""", request,attempt)
            val window = "from=${now.minusSeconds(60)}&to=${now.plusSeconds(60)}"
            fun row() = http.call(get("$tasks?$window&page=1"),ops)["items"].single()
            val visible = row()
            assertEquals(setOf("id","kind","endpointId","submissionRequestId","createdAtMs","submissionRetries",
                "taskStatus","concurrencyHeld","concurrencyReleased","concurrencyReleasable"),visible.propertyNames().toSet())
            assertTrue(visible["concurrencyHeld"].booleanValue())
            assertTrue(visible["concurrencyReleasable"].booleanValue())
            val list = http.call(get("$tasks?$window"),ops).single()
            assertEquals(10, list.size())
            assertFalse(list.toString().contains("private-"))
            http.call(get("$tasks?$window&team=$team"),ops,expected=403)
            val attempts = "$tasks/$request/attempts"
            val summary = http.call(get(attempts),ops).single()
            assertEquals(5,summary.size())
            assertFalse(summary.toString().contains("private-"))
            assertTrue(http.call(get(attempts),finance).toString().contains("private-message"))
            assertTrue(http.call(get("$tasks?$window&page=1"),finance)["items"].single().has("meterStatus"))
            val release = "$tasks/$request/release-concurrency"
            val reason = """{"reason":"verified with supplier"}"""
            http.call(post(release),finance,reason,403)
            pg.db.update("UPDATE async_task_resource SET task_status='running' WHERE submission_request_id=?",request)
            http.call(post(release),ops,reason,409)
            assertFalse(row()["concurrencyReleasable"].booleanValue())
            pg.db.update("UPDATE async_task_resource SET timed_out_at=now() WHERE submission_request_id=?",request)
            assertTrue(row()["concurrencyReleasable"].booleanValue())
            http.call(post(release),ops,reason,204)
            assertTrue(row()["concurrencyReleased"].booleanValue())
            assertFalse(row()["concurrencyReleasable"].booleanValue())
        }
    }
}
