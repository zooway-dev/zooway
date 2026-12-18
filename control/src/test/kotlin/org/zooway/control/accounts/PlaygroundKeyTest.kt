package org.zooway.control.accounts

import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.id.UuidV7
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.keys.KeyGuardrails
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.keys.KeyRetryPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

internal class PlaygroundKeyTest {
    private class Account(val pg: PostgresFixture) {
        val user = UuidV7.create()
        val team = UuidV7.create()
        val digest = credentialDigest(UuidV7.create().toString())
        val fixture = AccountFixture(pg.db, pg.tx)
        val keys = fixture.portalKeys
        val members = fixture.memberships

        init {
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'unused')", user, "online-$user")
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", team, "team-$team")
            pg.db.update("INSERT INTO account_session(digest,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')", digest, user)
            join()
        }

        fun join() = pg.tx.executeWithoutResult { members.grant(team, user, "manual", true) }
        fun experience() = pg.tx.execute { keys.playground(digest, team) }
        fun active() = pg.db.queryForObject("""SELECT count(*) FROM account_api_key
            WHERE user_id=? AND team_id=? AND playground AND NOT diagnostic AND NOT deleted""", Int::class.java, user, team)
    }

    private fun denied(status: HttpStatus, operation: () -> Unit) {
        val error = assertThrows(ResponseStatusException::class.java) { operation() }
        assertEquals(status, error.statusCode)
    }

    @Test fun `tagged and untagged keys have a fixed entropy suffix and only the masked display is listed`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = Account(pg)
            assertEquals("sk-aB12••••xY90", ModelKeyFormat.masked("sk-aB12" + "_".repeat(35) + "xY90"))
            for (tag in listOf(null, "0", "userapi-dev", "a--b", "0123456789abcdef")) {
                val key = pg.tx.execute { a.keys.issue(a.user, KeyRequest(a.team, "client", keyTag = tag)) }
                val prefix = if (tag == null) "sk-" else "sk-$tag-"
                assertTrue(key.apiKey.startsWith(prefix))
                val suffix = key.apiKey.removePrefix(prefix)
                assertEquals(43, suffix.length)
                assertEquals(32, java.util.Base64.getUrlDecoder().decode(suffix).size)
                val row = a.keys.list(a.user, a.team, "own").single { it["id"] == key.id }
                assertEquals(prefix + suffix.take(4) + "••••" + suffix.takeLast(4), row["keyPrefix"])
                assertFalse(row.toString().contains(key.apiKey))
                assertEquals(credentialDigest(key.apiKey), pg.db.queryForObject(
                    "SELECT digest FROM account_api_key WHERE id=?", String::class.java, key.id))
            }
            for (tag in listOf("", "-", "-a", "a-", "A", "_", "a b", "模型", "x".repeat(17))) {
                denied(HttpStatus.BAD_REQUEST) { a.keys.issue(a.user, KeyRequest(a.team, "invalid", keyTag = tag)) }
            }
            assertEquals(5, a.keys.list(a.user, a.team, "team").size)
            assertEquals(0, a.active())
        }
    }

    @Test fun `first calls in parallel transactions share a hidden identity that ordinary key actions cannot reach`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = Account(pg)
            assertEquals(0, a.active())
            val ready = CountDownLatch(4)
            val replies = Executors.newFixedThreadPool(4).use { workers ->
                val calls = List(4) {
                    workers.submit(java.util.concurrent.Callable {
                        ready.countDown()
                        check(ready.await(5, TimeUnit.SECONDS))
                        a.experience()
                    })
                }
                calls.map { it.get(12, TimeUnit.SECONDS) }
            }
            val id = replies.map { it.keyId }.distinct().single()
            assertEquals(1, replies.map { it.digest }.distinct().size)
            assertTrue(replies.all { it.teamId == a.team && it.userId == a.user })
            assertEquals(1, a.active())
            assertEquals(id, a.experience().keyId)
            assertEquals("", pg.db.queryForObject("SELECT key_prefix FROM account_api_key WHERE id=?", String::class.java, id))
            assertTrue(a.keys.list(a.user, null, "own").isEmpty())
            assertTrue(a.keys.list(a.user, a.team, "team").isEmpty())
            denied(HttpStatus.NOT_FOUND) { a.keys.policy(a.user, id, KeyRetryPolicy(false)) }
            denied(HttpStatus.NOT_FOUND) { a.keys.guardrails(a.user, id, KeyGuardrails(rpmLimit = 1)) }
            denied(HttpStatus.NOT_FOUND) { a.keys.conversion(a.user, id, true) }
            denied(HttpStatus.NOT_FOUND) { a.keys.revoke(a.user, id) }
            assertEquals(1, a.active())
            pg.db.update("UPDATE account_session SET deleted=true WHERE digest=?", a.digest)
            denied(HttpStatus.UNAUTHORIZED) { a.experience() }
        }
    }

    @Test fun `membership removal and user disable revoke hidden credentials in the same transaction`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val a = Account(pg)
            val b = Account(pg)
            val old = a.experience()
            denied(HttpStatus.FORBIDDEN) { pg.tx.execute { a.keys.playground(a.digest, b.team) } }
            pg.tx.executeWithoutResult {
                assertEquals(1, a.members.remove(a.team, a.user, "manual").revokedKeys)
                assertEquals(0, a.active())
            }
            denied(HttpStatus.FORBIDDEN) { a.experience() }
            a.join()
            val current = a.experience()
            assertNotEquals(old.keyId, current.keyId)
            assertNotEquals(old.digest, current.digest)
            assertEquals(1, a.active())
            pg.tx.executeWithoutResult {
                a.fixture.lifecycleManager.disable(a.user, "test", a.fixture.operatorQuery::retainLocalSecurity)
                assertEquals(0, a.active())
            }
            denied(HttpStatus.UNAUTHORIZED) { a.experience() }
        }
    }
}
