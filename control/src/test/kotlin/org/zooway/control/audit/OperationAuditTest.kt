package org.zooway.control.audit

import org.zooway.common.access.OperatorDenial
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.operator.OperatorQuery
import org.zooway.control.accounts.operator.OperatorSessionAccessService
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.HistoryWindow
import org.zooway.control.reporting.AuditFilters
import org.zooway.control.reporting.OperatorAuditHistoryQuery
import org.zooway.control.reporting.TeamAuditHistoryQuery
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException

internal class OperationAuditTest {
    private fun withRequest(method: String, work: (MockHttpServletRequest) -> Unit) {
        val request = MockHttpServletRequest().also { it.method = method }
        val attributes = ServletRequestAttributes(request)
        val previous = RequestContextHolder.getRequestAttributes()
        RequestContextHolder.setRequestAttributes(attributes)
        try {
            work(request)
        } finally {
            attributes.requestCompleted()
            RequestContextHolder.setRequestAttributes(previous)
        }
    }

    @Test fun `operator rollback preserves the attempted row and the actual outcome`() {
        PostgresFixture.open().use { pg ->
            val actor = UUID.randomUUID()
            withRequest("PATCH") { request ->
                val attempt = pg.db.beginOperatorAudit(request,actor,"editor","/admin/fixture","id=original")
                pg.tx.executeWithoutResult { tx ->
                    pg.db.auditChange("team.member_removed","team",actor,summary=mapOf("revokedKeys" to 9))
                    tx.setRollbackOnly()
                }
                pg.db.finishOperatorAudit(attempt,403)
            }
            val row = pg.db.queryForMap("SELECT action,summary::text,http_status,target FROM operator_audit")
            assertEquals("",row["action"])
            assertEquals("{}",row["summary"])
            assertEquals(403,row["http_status"])
            assertEquals("id=original",row["target"])
            withRequest("POST") {
                pg.tx.executeWithoutResult { tx ->
                    pg.db.auditChange("api_key.created","api_key",actor,actor=actor)
                    tx.setRollbackOnly()
                }
            }
            assertEquals(1L,pg.db.queryForObject("SELECT count(*) FROM operator_audit",Long::class.java))
        }
    }

    @Test fun `old UTC months remain independently writable and page in original ID order`() {
        PostgresFixture.open().use { pg ->
            pg.tx.executeWithoutResult {
                pg.db.execute("SET LOCAL TIME ZONE 'America/Los_Angeles'")
                pg.partitions().auditMonths(LocalDate.parse("2023-12-01"))
                pg.db.update("""INSERT INTO operator_audit(actor_type,method,route,target,create_time)
                    VALUES ('operator','POST','/admin/old','old field','2023-12-31 23:59:59.999999Z'),
                           ('system','POST','/internal/new','','2024-01-01 00:00:00Z')""")
            }
            pg.partitions().auditMonths(LocalDate.parse("2025-06-01"))
            val partitions = pg.db.queryForList("SELECT c.relname FROM operator_audit a JOIN pg_class c ON c.oid=a.tableoid ORDER BY id",String::class.java)
            assertEquals(listOf("operator_audit_m_202312","operator_audit_m_202401"),partitions)
            val window = HistoryWindow(Instant.parse("2023-12-31T00:00:00Z"),Instant.parse("2024-01-02T00:00:00Z"))
            val history = OperatorAuditHistoryQuery(pg.reporting)
            val first = history.rows(AuditFilters(),1,null,window.from,window.to).single()
            val next = history.rows(AuditFilters(),1,first["id"] as Long,window.from,window.to).single()
            assertEquals("system",first["actorType"])
            assertEquals("old field",next["target"])
            assertEquals("",next["action"])
            assertEquals(next,history.rows(AuditFilters(q="OLD FIELD"),10,null,window.from,window.to).single())
            val sevenDays = window.from.plusSeconds(7L * 86400)
            assertEquals(next,history.rows(AuditFilters(q=" old field "),10,null,window.from,sevenDays).single())
            val wide = assertThrows<ControlProblem> {
                history.rows(AuditFilters(q="field"),10,null,window.from,sevenDays.plusNanos(1))
            }
            assertEquals("HISTORY_RANGE_TOO_LONG",wide.body.properties?.get("code"))
            assertEquals(2,history.rows(AuditFilters(q="  "),10,null,window.from,window.from.plusSeconds(90L * 86400)).size)
        }
    }

    @Test fun `team admins see allowlisted actions and summaries in their team only`() {
        PostgresFixture.open().use { pg ->
            val actor = pg.financeActor
            val team = UUID.randomUUID()
            val other = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'audit-team'),(?,'other-team')",team,other)
            pg.db.update("INSERT INTO account_member(user_id,team_id,team_admin) VALUES (?,?,true),(?,?,false)",actor,team,actor,other)
            withRequest("PUT") {
                pg.tx.executeWithoutResult {
                    pg.db.auditChange("api_key.created","api_key",UUID.randomUUID(),team,actor,mapOf("allowedIpCount" to 4,"rawKey" to "private"))
                    pg.db.auditChange("team.member_added","user",actor,team,actor,mapOf("teamAdmin" to true,"currency" to "private"),"operator")
                    pg.db.auditChange("wallet.adjusted","wallet",team,team,actor,mapOf("amount" to 999),"operator")
                    pg.db.auditChange("redemption.redeemed","redemption",1,other,actor,mapOf("currency" to "private"))
                }
            }
            val history = TeamAuditHistoryQuery(pg.db,pg.reporting)
            val window = HistoryWindow(Instant.now().minusSeconds(30),Instant.now().plusSeconds(30))
            val rows = history.page(actor,team,null,null,window,1,10)["items"] as List<*>
            assertEquals(2,rows.size)
            val member = rows[0] as Map<*,*>
            assertNull(member["userId"])
            assertEquals("true",(member["summary"] as Map<*,*>)["teamAdmin"].toString())
            assertFalse(listOf("route","login","sourceIp","requestId","target").any(member::containsKey))
            assertFalse(rows.toString().contains("private"))
            assertEquals(1L,history.page(actor,team,actor,null,window,1,10)["total"])
            assertEquals(emptyList<Any>(),history.page(actor,team,null,null,window,101,100)["items"])
            val deep = assertThrows<ResponseStatusException> { history.page(actor,team,null,null,window,10002,1) }
            assertEquals(400,deep.statusCode.value())
            assertTrue(deep.reason.orEmpty().contains("time window"))
            assertEquals(403,assertThrows<ResponseStatusException> { history.page(actor,other,null,null,window,1,10) }.statusCode.value())
            assertEquals(403,assertThrows<ResponseStatusException> { history.page(UUID.randomUUID(),team,null,null,window,1,10) }.statusCode.value())
        }
    }

    @Test fun `gateway permission denial preserves the source and excludes the redemption secret`() {
        PostgresFixture.open().use { pg ->
            OperatorSessionAccessService(OperatorQuery(pg.db), OperatorAuditRepo(pg.db)).denied("denied",OperatorDenial(UUID.randomUUID(),"operator","POST",
                "/admin/v1/api/%72edemptions/private-code/revoke/","192.0.2.8"))
            val row = pg.db.queryForMap("SELECT route,source_ip,http_status FROM operator_audit")
            assertEquals("/admin/v1/api/redemptions/{code}/revoke",row["route"])
            assertEquals("192.0.2.8",row["source_ip"])
            assertEquals(403,row["http_status"])
        }
    }
}
