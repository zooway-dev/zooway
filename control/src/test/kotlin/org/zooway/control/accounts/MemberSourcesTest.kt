package org.zooway.control.accounts

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.management.AccountAdministrationService
import org.zooway.control.accounts.management.TeamMembersQuery
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class MemberSourcesTest {
    private class Members(val pg: PostgresFixture) {
        val team = UUID.randomUUID()
        val user = UUID.randomUUID()
        val keys = AccountFixture(pg.db, pg.tx).portalKeys
        fun control() = AccountFixture(pg.db, pg.tx).administration
        init {
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'membership')", team)
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'member','test')", user)
        }

        fun key(diagnostic: Boolean = false): UUID {
            val id = UUID.randomUUID()
            pg.db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id,diagnostic)
                VALUES (?,?,'key',?,?,?)""", id, credentialDigest(id.toString()), user, team, diagnostic)
            pg.db.update("INSERT INTO account_affinity(key_id,model,api,endpoint,revision) VALUES (?,'model','chat','endpoint',1)", id)
            return id
        }

        fun sources() = pg.db.queryForList("""SELECT source_id FROM account_member_source WHERE user_id=? AND team_id=?
            AND NOT deleted ORDER BY source_id""", String::class.java, user, team)
        fun member() = pg.db.queryForMap("SELECT portal_access,team_admin,deleted FROM account_member WHERE team_id=? AND user_id=?", team, user)
        fun keyState(id: UUID) = pg.db.queryForMap("""SELECT k.deleted AS revoked, a.deleted AS forgotten
            FROM account_api_key k JOIN account_affinity a ON a.key_id=k.id WHERE k.id=?""", id)
    }

    @Test fun `account lists and team details identify a disabled directory user`() {
        PostgresFixture.dml().use { pg ->
            val m = Members(pg)
            val directory = m.control()
            directory.addMember(m.team, m.user, AccountAdministrationService.MemberRole(true))
            pg.db.update("""UPDATE account_user SET status='disabled',display_name='Former member',
                external_id='staff-37',local_password_enabled=false WHERE id=?""", m.user)

            val user = mapOf("id" to m.user, "login" to "member", "email" to null, "phone" to null,
                "status" to "disabled", "displayName" to "Former member", "externalId" to "staff-37", "localPasswordEnabled" to false)
            assertEquals(user, directory.users().single { it["id"] == m.user })
            assertTrue(user in (directory.usersPage(1, 50)["items"] as List<*>))
            val member = mapOf("id" to m.user, "login" to "member", "status" to "disabled",
                "displayName" to "Former member", "teamAdmin" to true)
            assertEquals(listOf(member), directory.team(m.team)["members"])
        }
    }

    @Test fun `team members page bounds the database query and preserves the team's member visibility`() {
        PostgresFixture.dml().use { pg ->
            val m = Members(pg)
            val source = TeamMembersQuery(pg.db)
            val team2 = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'other')", team2)
            fun member(login: String, name: String, team: UUID = m.team, portal: Boolean = true, deleted: Boolean = false): UUID {
                val id = UUID.randomUUID()
                pg.db.update("INSERT INTO account_user(id,login,display_name,password_hash,deleted) VALUES (?,?,?,'fixture',?)",
                    id, login, name, deleted)
                pg.db.update("INSERT INTO account_member(team_id,user_id,portal_access) VALUES (?,?,?)", team, id, portal)
                return id
            }
            m.control().addMember(m.team, m.user, AccountAdministrationService.MemberRole(true))
            pg.db.update("UPDATE account_user SET status='disabled',display_name='Office 100%_exact' WHERE id=?", m.user)
            val first = member("a-user", "Office Admin")
            member("foreign", "Office", team2)
            member("diagnostic", "Office", portal = false)
            member("gone", "Office", deleted = true)
            val removed = member("former", "Office")
            pg.db.update("UPDATE account_member SET deleted=true WHERE team_id=? AND user_id=?", m.team, removed)

            val page1 = source.page(m.team, 1, 1, " ofFIce ")
            assertEquals(2L, page1["total"])
            assertEquals(1, page1["page"])
            assertEquals(1, page1["size"])
            val firstRow = (page1["items"] as List<*>).single() as Map<*,*>
            assertEquals(first, firstRow["id"])
            val member = mapOf("id" to m.user, "login" to "member", "status" to "disabled",
                "displayName" to "Office 100%_exact", "teamAdmin" to true)
            assertEquals(listOf(member), source.page(m.team, 2, 1, null)["items"])
            for (q in listOf("%_", "MEMBER", m.user.toString().uppercase())) {
                val result = source.page(m.team, 1, 50, q)
                assertEquals(1L, result["total"])
                assertEquals(listOf(member), result["items"])
            }
            assertEquals(emptyList<Any>(), source.page(m.team, 10_001, 1, null)["items"])
            for ((page, size) in listOf(10_002 to 1, Int.MAX_VALUE to 200, 0 to 50, 1 to 201)) {
                assertEquals(400, assertThrows(ResponseStatusException::class.java) { source.page(m.team, page, size, null) }.statusCode.value())
            }
            assertEquals(404, assertThrows(ResponseStatusException::class.java) { source.page(UUID.randomUUID(), 1, 50, null) }.statusCode.value())
        }
    }

    @Test fun `independent sources survive removals and role edits until the last grant is revoked`() {
        PostgresFixture.dml().use { pg ->
            val m = Members(pg)
            val admin = m.control()
            assertTrue(admin.importMember(m.team, m.user, "hr", false))
            assertFalse(admin.importMember(m.team, m.user, "hr", false))
            assertTrue(admin.importMember(m.team, m.user, "directory", false))
            admin.addMember(m.team, m.user, AccountAdministrationService.MemberRole(true))
            assertEquals(listOf("directory", "hr"), m.sources())
            val normal = m.key()
            val diagnostic = m.key(diagnostic = true)
            assertTrue(admin.importMember(m.team, m.user, "directory", true))
            assertFalse(admin.importMember(m.team, m.user, "directory", true))
            assertEquals(true, m.member()["team_admin"])
            assertEquals(mapOf("revoked" to false,"forgotten" to false), m.keyState(normal))
            assertTrue(admin.importMember(m.team, m.user, "hr", true))
            assertEquals(mapOf("portal_access" to false, "team_admin" to false, "deleted" to false), m.member())
            assertEquals(mapOf("revoked" to true,"forgotten" to true), m.keyState(normal))
            assertEquals(mapOf("revoked" to false,"forgotten" to false), m.keyState(diagnostic))
            val before = pg.db.queryForObject("SELECT last_update_time FROM account_member WHERE user_id=?", java.sql.Timestamp::class.java, m.user)
            assertEquals(409, assertThrows(ResponseStatusException::class.java) { admin.importMember(m.team, m.user, "hr", false) }.statusCode.value())
            assertFalse(admin.importMember(m.team, m.user, "hr", true))
            admin.removeMember(m.team, m.user)
            assertEquals(before, pg.db.queryForObject("SELECT last_update_time FROM account_member WHERE user_id=?", java.sql.Timestamp::class.java, m.user))
            assertTrue(m.sources().isEmpty())
        }
    }

    @Test fun `a pre-source member is adopted as manual and two concurrent controls cannot both retain the last grant`() {
        PostgresFixture.dml().use { pg ->
            val m = Members(pg)
            val admin = m.control()
            val second = m.control()
            pg.db.update("INSERT INTO account_member(team_id,user_id,team_admin) VALUES (?,?,true)", m.team, m.user)
            assertTrue(admin.importMember(m.team, m.user, "hr", false))
            assertEquals(listOf("hr","manual"), m.sources())
            val key = m.key()
            concurrentChange(pg, first = {
                admin.removeMember(m.team, m.user)
                assertEquals(mapOf("revoked" to false,"forgotten" to false), m.keyState(key))
            }, second = { assertTrue(second.importMember(m.team, m.user, "hr", true)) })
            assertEquals(mapOf("revoked" to true,"forgotten" to true), m.keyState(key))
            assertEquals(true, m.member()["deleted"])
            assertTrue(m.sources().isEmpty())
        }
    }

    @Test fun `imports leave a diagnostic-only member and its key untouched without creating any source history`() {
        PostgresFixture.dml().use { pg ->
            val m = Members(pg)
            val admin = m.control()
            pg.db.update("INSERT INTO account_member(team_id,user_id,portal_access) VALUES (?,?,false)", m.team, m.user)
            val diagnostic = m.key(diagnostic = true)
            assertEquals(409, assertThrows(ResponseStatusException::class.java) { admin.importMember(m.team, m.user, "hr", false) }.statusCode.value())
            assertFalse(admin.importMember(m.team, m.user, "hr", true))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_member_source WHERE user_id=?", Int::class.java, m.user))
            assertEquals(mapOf("portal_access" to false, "team_admin" to false, "deleted" to false), m.member())
            assertEquals(mapOf("revoked" to false, "forgotten" to false), m.keyState(diagnostic))
        }
    }

    @Test fun `key issuance queued behind final source removal rechecks the effective membership`() {
        PostgresFixture.dml().use { pg ->
            val m = Members(pg)
            val admin = m.control()
            admin.importMember(m.team, m.user, "hr", false)
            val refused = assertThrows(ResponseStatusException::class.java) {
                concurrentChange(pg, first = { admin.importMember(m.team, m.user, "hr", true) },
                    second = { m.keys.issue(m.user, KeyRequest(m.team, "after-remove")) })
            }
            assertEquals(403, refused.statusCode.value())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_api_key WHERE user_id=?", Int::class.java, m.user))
        }
    }

    private fun concurrentChange(pg: PostgresFixture, first: () -> Unit, second: () -> Unit) {
        val backend = CompletableFuture<Int>()
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            val waiting = pg.tx.execute {
                first()
                val future = workers.submit {
                    pg.tx.executeWithoutResult {
                        backend.complete(pg.db.queryForObject("SELECT pg_backend_pid()", Int::class.java)!!)
                        second()
                    }
                }
                val pid = backend.get(10, TimeUnit.SECONDS)
                val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (pg.db.queryForObject("SELECT pg_backend_pid()=ANY(pg_blocking_pids(?))", Boolean::class.java, pid) != true) {
                    if (System.nanoTime() >= until || future.isDone) fail<Unit>("Second transaction did not wait on the first")
                    Thread.sleep(10)
                }
                future
            }!!
            try {
                waiting.get(10, TimeUnit.SECONDS)
            } catch (e: java.util.concurrent.ExecutionException) {
                throw e.cause ?: e
            }
        }
    }
}
