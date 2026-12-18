package org.zooway.control.reporting

import com.zaxxer.hikari.HikariDataSource
import org.zooway.control.PostgresFixture
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.server.ResponseStatusException

internal class AuditReportingTest {
    private val window = HistoryWindow(Instant.now().minusSeconds(60),Instant.now().plusSeconds(60))

    @Test fun `report scans run on the reader and a concurrent primary revocation wins over stale membership`() {
        PostgresFixture.open().use { primary ->
            PostgresFixture.open().use { reader ->
                val actor = UUID.randomUUID()
                val team = UUID.randomUUID()
                seedTeamAudit(primary.db,actor,team,"primary")
                seedTeamAudit(reader.db,actor,team,"reader")
                val portal = TeamAuditHistoryQuery(primary.db,reader.reporting)
                val admin = OperatorAuditHistoryQuery(reader.reporting)
                assertEquals("reader",admin.rows(AuditFilters(),10,null,window.from,window.to).single()["targetId"])
                assertTrue(portal.page(actor,team,null,null,window,1,10)["items"].toString().contains("reader"))
                val read = reader.tx.execute {
                    reader.db.execute("LOCK TABLE operator_audit IN ACCESS EXCLUSIVE MODE")
                    val result = CompletableFuture.supplyAsync { portal.page(actor,team,null,null,window,1,10) }
                    awaitAuditRead(reader.db)
                    assertEquals(0,(primary.db.dataSource as HikariDataSource).hikariPoolMXBean.activeConnections)
                    primary.db.update("UPDATE account_member SET team_admin=false WHERE user_id=? AND team_id=?",actor,team)
                    result
                }!!
                val denied = assertThrows<ExecutionException> { read.get(5,TimeUnit.SECONDS) }.cause as ResponseStatusException
                assertEquals(403,denied.statusCode.value())
                assertEquals(403,assertThrows<ResponseStatusException> { portal.page(actor,team,null,null,window,1,10) }.statusCode.value())
            }
        }
    }

    private fun seedTeamAudit(db: JdbcTemplate, actor: UUID, team: UUID, target: String) {
        db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'audit-admin','')",actor)
        db.update("INSERT INTO account_team(id,name) VALUES (?,'audit-team')",team)
        db.update("INSERT INTO account_member(user_id,team_id,team_admin) VALUES (?,?,true)",actor,team)
        db.update("""INSERT INTO operator_audit(team_id,actor_type,action,method,route,target_id)
            VALUES (?,'portal_user','api_key.revoked','DELETE','/fixture',?)""",team,target)
    }

    private fun awaitAuditRead(db: JdbcTemplate) {
        val deadline = System.nanoTime() + Duration.ofSeconds(4).toNanos()
        do {
            val waiting = db.queryForObject("""SELECT EXISTS(SELECT 1 FROM pg_locks WHERE relation='operator_audit'::regclass
                AND database=(SELECT oid FROM pg_database WHERE datname=current_database()) AND NOT granted
                AND mode='AccessShareLock')""",Boolean::class.java)
            if (waiting == true) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        fail<Unit>("The report did not reach its audit table")
    }

    @Test fun `main-pool fallback cancels a blocked audit report at the default five second deadline`() {
        PostgresFixture.open().use { pg ->
            val history = OperatorAuditHistoryQuery(pg.reporting)
            pg.tx.executeWithoutResult {
                pg.db.execute("LOCK TABLE operator_audit IN ACCESS EXCLUSIVE MODE")
                val started = System.nanoTime()
                val read = CompletableFuture.supplyAsync { history.rows(AuditFilters(),10,null,window.from,window.to) }
                val error = assertThrows<ExecutionException> { read.get(15,TimeUnit.SECONDS) }.cause as ControlProblem
                assertEquals(503,error.statusCode.value())
                assertEquals("REPORTING_DATABASE_UNAVAILABLE",error.body.properties?.get("code"))
                assertTrue(Duration.ofNanos(System.nanoTime()-started) >= Duration.ofSeconds(4))
                assertTrue(generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SQLException>().any { it.sqlState == "57014" })
            }
            assertTrue(history.rows(AuditFilters(),10,null,window.from,window.to).isEmpty())
        }
    }

    @Test fun `prepared action target and team searches use their UTC month indexes`() {
        PostgresFixture.open().use { pg ->
            val child = "operator_audit_m_202312"
            val team = UUID.randomUUID()
            pg.partitions().auditMonths(LocalDate.parse("2023-12-01"))
            pg.db.update("""INSERT INTO operator_audit(actor_type,method,route,team_id,action,target_id,create_time)
                SELECT 'portal_user','POST','/fixture',CASE WHEN n%100=0 THEN ?::uuid ELSE '00000000-0000-0000-0000-000000000000' END,
                CASE WHEN n%200=0 THEN 'rare' ELSE 'ordinary' END,'item-'||n,'2023-12-30Z'::timestamptz FROM generate_series(1,6000) n""",team)
            pg.db.execute("ANALYZE operator_audit")
            val sql = "FROM operator_audit WHERE NOT deleted AND create_time >= '2023-12-25Z' AND create_time < '2024-01-01Z'"
            pg.tx.executeWithoutResult {
                pg.db.execute("SET LOCAL plan_cache_mode=force_generic_plan")
                for ((column,value) in mapOf("action" to "rare","target_id" to "item-42")) {
                    pg.db.execute("PREPARE lookup_$column(text) AS SELECT id $sql AND $column<>'' AND $column=$1 ORDER BY id DESC LIMIT 5")
                    val plan = pg.db.queryForList("EXPLAIN (COSTS OFF) EXECUTE lookup_$column('$value')",String::class.java).joinToString()
                    assertTrue(plan.contains("${child}_${column}_id_idx"),plan)
                    assertFalse(plan.contains("operator_audit_m_202401"),plan)
                }
                val plan = pg.db.queryForList("""EXPLAIN (COSTS OFF) SELECT count(*) $sql AND team_id=?
                    AND team_id<>'00000000-0000-0000-0000-000000000000' AND action IN ('rare','other')
                    AND actor_type IN ('operator','portal_user')""",String::class.java,team).joinToString()
                assertTrue(plan.contains("${child}_team_id_action_id_idx"),plan)
            }
        }
    }
}
