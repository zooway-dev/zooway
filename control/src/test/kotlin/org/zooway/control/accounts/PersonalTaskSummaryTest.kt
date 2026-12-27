package org.zooway.control.accounts

import java.time.Instant
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.operations.TeamOperationsQuery
import org.zooway.control.http.HistoryWindow
import tools.jackson.databind.JsonNode

internal class PersonalTaskSummaryTest {
    @Test fun `personal status counts cover the filtered window and match the original key owner even after revocation`() {
        PostgresFixture.dml().use { pg ->
            val team = UUID.randomUUID()
            val otherTeam = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'one'),(?,'two')", team, otherTeam)
            val key = pg.apiKey(team)
            val colleague = pg.apiKey(team)
            val user = checkNotNull(pg.db.queryForObject("SELECT user_id FROM account_api_key WHERE id=?", UUID::class.java, key))
            val from = Instant.ofEpochMilli(System.currentTimeMillis() - 60_000)
            val window = HistoryWindow.require(from, from.plusSeconds(120))
            fun task(keyId: UUID, kind: String, status: String, time: Instant): UUID {
                val id = UUID.randomUUID()
                pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,
                    created_at_ms,submission_request_id,concurrency_key_id,task_status)
                    VALUES (?,?,?,'src','model',?,?,?,?,?)""", id.toString(), team, kind,
                    if (kind == "media") "media_task" else "batch", time.toEpochMilli(), id, keyId, status)
                return id
            }
            val media = task(key, "media", "running", window.from)
            val batch = task(key, "batch", "failed", from.plusSeconds(1))
            task(key, "batch", "failed", window.to)
            task(colleague, "batch", "succeeded", from.plusSeconds(2))
            val child = task(key, "media", "accepted", from.plusSeconds(3))
            val group = UUID.randomUUID()
            pg.db.update("""INSERT INTO media_batch(id,team_id,api_key_id,idempotency_key,fingerprint)
                VALUES (?,?,?,'one','test')""", group, team, key)
            pg.db.update("""INSERT INTO media_batch_item(request_id,attempt_id,batch_id,position,custom_id,
                public_model,endpoint_id,state) VALUES (?,?,?,1,'test','model','src','queued')""", child, UUID.randomUUID(), group)
            pg.db.update("UPDATE account_api_key SET deleted=true,last_update_time=clock_timestamp() WHERE id=?", key)
            val query = TeamOperationsQuery(pg.db)
            fun page(number: Int, kind: String = "", scope: String = "own"): JsonNode =
                pg.mapper.valueToTree(query.tasks(user, team, kind, number, 1, window, scope))
            val first = page(1)
            assertEquals(3, first["total"].asInt())
            assertEquals(mapOf("queued" to 1, "running" to 1, "failed" to 1),
                first["summary"].associate { it["status"].asString() to it["tasks"].asInt() })
            assertEquals(group.toString(), first["items"][0]["id"].asString())
            assertEquals(batch.toString(), page(2)["items"][0]["id"].asString())
            assertEquals(media.toString(), page(3)["items"][0]["id"].asString())
            val onlyBatch = page(1, kind = "batch")
            assertEquals(1, onlyBatch["total"].asInt())
            assertEquals("failed", onlyBatch["summary"].single()["status"].asString())
            val teamPage = page(1, scope = "team")
            assertEquals(5, teamPage["total"].asInt())
            assertFalse(teamPage.has("summary"))
            assertThrows(ResponseStatusException::class.java) { page(1, scope = "anyone") }
            val denied = assertThrows(ResponseStatusException::class.java) {
                query.tasks(user, otherTeam, "", 1, 1, window, "own")
            }
            assertEquals(HttpStatus.NOT_FOUND, denied.statusCode)
        }
    }
}
