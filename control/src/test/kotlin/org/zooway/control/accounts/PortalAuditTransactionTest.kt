package org.zooway.control.accounts

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.auth.SessionQuery
import org.zooway.control.accounts.keys.KeyGuardrails
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.keys.PortalKeyManager
import org.zooway.control.accounts.keys.PortalKeyQuery
import org.zooway.control.accounts.keys.PortalKeyService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.ProxyFactory
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.servlet.HandlerMapping
import java.util.UUID

internal class PortalAuditTransactionTest {
    @Test fun `key changes record owner and team without the secret and roll back when their audit cannot commit`() {
        PostgresFixture.open().use { pg ->
            val team = UUID.randomUUID()
            val user = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'audit')", team)
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'key-owner','test')", user)
            pg.db.update("INSERT INTO account_member(team_id,user_id) VALUES (?,?)", team, user)
            val keys = transactionalKeys(pg)
            val issued = request("POST", "/account/keys") { keys.issue(user, KeyRequest(team, "private key label")) }
            request("PUT", "/account/keys/{key}/guardrails") {
                keys.guardrails(user, issued.id, KeyGuardrails(allowedIps = setOf("192.0.2.0/24"), rpmLimit = 50))
            }
            val rows = pg.db.queryForList("""SELECT action,summary::text AS summary FROM operator_audit
                WHERE user_id=? AND team_id=? AND target_id=? AND actor_type='portal_user' ORDER BY id""", user, team, issued.id.toString())
            assertEquals(listOf("api_key.created","api_key.guardrails_updated"), rows.map { it["action"] })
            val guards = pg.mapper.readTree(rows.last()["summary"] as String)
            assertEquals(1, guards["allowedIpCount"].intValue())
            assertEquals(50, guards["rpmLimit"].intValue())
            for (privateValue in listOf(issued.apiKey, "192.0.2.", "private key label")) assertFalse(rows.toString().contains(privateValue))

            pg.db.execute("ALTER TABLE operator_audit ADD CHECK (action <> 'api_key.revoked')")
            assertThrows(DataIntegrityViolationException::class.java) {
                request("DELETE", "/account/keys/{key}") { keys.revoke(user, issued.id) }
            }
            assertEquals(false, pg.db.queryForObject("SELECT deleted FROM account_api_key WHERE id=?", Boolean::class.java, issued.id))
            assertEquals(2, pg.db.queryForObject("SELECT count(*) FROM operator_audit WHERE user_id=?", Int::class.java, user))
        }
    }

    private fun transactionalKeys(pg: PostgresFixture): PortalKeyService {
        val fixture = AccountFixture(pg.db, pg.tx)
        val advice = TransactionInterceptor().apply {
            setTransactionManager(pg.tx.transactionManager)
            setTransactionAttributeSource(AnnotationTransactionAttributeSource())
        }
        val manager = ProxyFactory(fixture.keyManager).apply { addAdvice(advice) }.proxy as PortalKeyManager
        return PortalKeyService(manager, PortalKeyQuery(pg.db), SessionQuery(pg.db))
    }

    private fun <T> request(method: String, route: String, operation: () -> T): T {
        val previous = RequestContextHolder.getRequestAttributes()
        val attributes = ServletRequestAttributes(MockHttpServletRequest(method, route).apply {
            setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, route)
        })
        RequestContextHolder.setRequestAttributes(attributes)
        return try { operation() } finally {
            attributes.requestCompleted()
            RequestContextHolder.setRequestAttributes(previous)
        }
    }
}
