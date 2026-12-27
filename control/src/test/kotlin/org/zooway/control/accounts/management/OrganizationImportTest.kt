package org.zooway.control.accounts.management

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.api.admin.accounts.OrgImportController
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.pageFailure
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class OrganizationImportTest {
    private class Imports(val pg: PostgresFixture) {
        val root = pg.db.queryForObject("SELECT user_id FROM operator_system_state", UUID::class.java)!!
        val actor = OperatorIdentity(root, "admin", setOf("accounts", "finance"),
            pg.db.queryForObject("SELECT session_epoch FROM operator_account WHERE user_id=?", Long::class.java, root)!!)
        val passwordChecks = mutableListOf<Boolean>()
        val auth = object : PasswordHashClient() {
            override fun importPassword(password: String, dryRun: Boolean): String {
                passwordChecks += dryRun
                return super.importPassword(password, dryRun)
            }
        }
        val accounts = AccountFixture(pg.db, pg.tx, auth)
        val wallets = accounts.wallets
        val administration = accounts.administration
        val endpoint = OrgImportController(AccountImportInput(pg.mapper), accounts.organizationImport)

        init {
            pg.db.update("UPDATE operator_account SET must_change_password=false WHERE user_id=?", root)
        }

        fun json(rows: List<Map<String, Any>>, dryRun: Boolean = false, operator: OperatorIdentity = actor) =
            send("application/json", pg.mapper.writeValueAsBytes(rows), dryRun, operator)

        fun send(contentType: String, data: ByteArray, dryRun: Boolean, operator: OperatorIdentity): AccountImportResult {
            val request = MockHttpServletRequest("POST", "/admin/accounts/org/import")
            request.contentType = contentType
            request.setContent(data)
            request.setAttribute(OperatorIdentity::class.java.name, operator)
            return endpoint.apply(request, dryRun)
        }
    }

    private fun team(id: UUID, name: String, parent: UUID? = null): Map<String, Any> =
        mapOf("type" to "team", "teamId" to id, "name" to name) + if (parent == null) emptyMap() else mapOf("parentTeamId" to parent)

    private fun status(code: Int, message: String? = null, action: () -> Unit) {
        val failure = assertThrows(ResponseStatusException::class.java) { action() }
        assertEquals(code, failure.statusCode.value())
        if (message != null) assertEquals(message, pageFailure(MockHttpServletRequest(), failure, 500).message)
    }

    @Test fun `children can precede parents and moving a subtree preserves finances and grants`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val (east, west, child, sibling, leaf) = List(5) { UUID.randomUUID() }
            val rows = listOf(team(leaf, "Lab", child), team(child, "Engineering", east),
                team(sibling, "Engineering", west), team(west, "West"), team(east, "East"))
            assertTrue(api.json(rows, dryRun = true).items.all { it.changed })
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id=?", Int::class.java, east))
            assertEquals(listOf(leaf, child, sibling, west, east), api.json(rows).items.map { it.id })
            assertTrue(api.json(rows).items.none { it.changed })
            assertEquals("PREPAID", pg.db.queryForObject("SELECT billing_mode FROM account_team WHERE id=?", String::class.java, child))
            assertEquals("CNY", api.wallets.query.view(child).currency)
            assertEquals(0, api.wallets.query.view(child).balance!!.signum())
            pg.db.update("UPDATE billing_wallet SET balance=19,reserved=3 WHERE team_id=?", child)
            pg.db.update("UPDATE account_team SET granted_models=ARRAY['existing'] WHERE id=?", child)
            status(409) { api.json(listOf(team(child, "Engineering", west))) }
            status(409) { api.json(listOf(team(east, "East", leaf))) }
            val move = listOf(team(child, "Platform", west) + ("costCenter" to "R01"))
            assertTrue(api.json(move).items.single().changed)
            assertFalse(api.json(move).items.single().changed)
            fun path(id: UUID) = pg.db.queryForObject("SELECT org_path FROM account_team WHERE id=?", String::class.java, id)
            assertEquals("/$west/$child/", path(leaf))
            assertEquals("/$west/", path(sibling))
            assertEquals("R01", pg.db.queryForObject("SELECT cost_center FROM account_team WHERE id=?", String::class.java, child))
            assertEquals("existing", pg.db.queryForObject("SELECT granted_models[1] FROM account_team WHERE id=?", String::class.java, child))
            assertEquals(19, api.wallets.query.view(child).balance!!.toInt())
            assertEquals(3, api.wallets.query.view(child).reserved!!.toInt())
            api.json(listOf(team(child, "Platform", UUID(0, 0))))
            assertEquals("/$child/", path(leaf))
            assertEquals(1, pg.db.queryForObject("SELECT org_depth FROM account_team WHERE id=?", Int::class.java, leaf))
        }
    }

    @Test fun `internal departments require an explicit manual choice and the current internal site on apply`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val config = SystemConfigRepo(pg.db)
            val junior = api.actor.copy(permissions = setOf("accounts"))
            val id = UUID.randomUUID()
            val ordinary = UUID.randomUUID()
            val rows = listOf(team(ordinary, "Child", id), team(id, "Engineering") + ("internalUse" to true))
            status(403) { api.json(rows, operator = junior) }
            config.patchSite(mapOf("sitePreset" to "internal"))
            val preview = api.json(rows, dryRun = true, operator = junior)
            assertEquals(listOf(false, true), preview.items.map { it.internalUse })
            assertEquals(listOf("PREPAID", "POSTPAID"), preview.items.map { it.billingMode })
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id IN (?,?)", Int::class.java, id, ordinary))
            config.patchSite(mapOf("sitePreset" to "full"))
            status(403) { api.json(rows, operator = junior) }
            config.patchSite(mapOf("sitePreset" to "internal"))
            status(403) { api.json(rows, operator = junior.copy(permissions = setOf("security"))) }
            status(400) { api.json(listOf(rows.last() + ("billingMode" to "PREPAID")), operator = junior) }
            status(400) { api.json(listOf(rows.last() + ("creditLimit" to "0")), operator = junior) }
            status(403) { api.json(listOf(rows.last(), rows.first() + ("billingMode" to "POSTPAID")), operator = junior) }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id=?", Int::class.java, id))
            assertEquals(preview.items, api.json(rows, operator = junior).items)
            assertTrue(api.json(rows, operator = junior).items.none { it.changed })
            assertEquals(1, pg.db.queryForObject("""SELECT count(*) FROM account_team WHERE id=? AND internal_use
                AND billing_mode='POSTPAID' AND credit_limit=-1 AND credit_currency='' AND cardinality(granted_models)=0""",
                Int::class.java, id))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet WHERE team_id=?", Int::class.java, id))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_member WHERE team_id=?", Int::class.java, id))
            assertEquals("CNY", api.wallets.query.view(ordinary).currency)
            assertEquals(listOf("true"), pg.db.queryForList("SELECT snapshot->>'internalUse' FROM account_team_version WHERE team_id=?",
                String::class.java, id))
            status(409) { api.json(listOf(rows.first() + ("internalUse" to true)), operator = junior) }
            status(409) { api.json(listOf(rows.last() + ("internalUse" to false)), operator = junior) }
            config.patchSite(mapOf("sitePreset" to "b2b"))
            assertFalse(api.json(listOf(rows.last()), operator = junior).items.single().changed)
            assertEquals(true, api.json(listOf(team(id, "Renamed")), operator = junior).items.single().internalUse)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM billing_wallet WHERE team_id=?", Int::class.java, id))
        }
    }

    @Test fun `CSV internal departments never opt directory groups or unmarked peers into the exemption`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            SystemConfigRepo(pg.db).patchSite(mapOf("sitePreset" to "internal"))
            val junior = api.actor.copy(permissions = setOf("accounts"))
            val csv = """type,externalSourceId,externalDeptId,name,internalUse
                |team,hr,lab,Lab,true
                |team,hr,ops,Operations,
                """.trimMargin().toByteArray()
            assertEquals(listOf(true, false), api.send("text/csv", csv, true, junior).items.map { it.internalUse })
            val saved = api.send("text/csv", csv, false, junior)
            assertEquals(listOf(true, false), saved.items.map { it.internalUse })
            assertTrue(api.send("text/csv", csv, false, junior).items.none { it.changed })
            pg.tx.executeWithoutResult {
                val plan = api.accounts.teamQuery.directoryGroup("corp", "external", "Directory", UUID(0, 0), null, null, true)
                val department = api.accounts.teamChanges.save(plan)
                assertEquals(false, department.internalUse)
                assertEquals("PREPAID", department.billingMode)
                assertEquals("CNY", api.wallets.query.view(department.id).currency)
                assertEquals(0, pg.db.queryForObject("SELECT cardinality(granted_models) FROM account_team WHERE id=?",
                    Int::class.java, department.id))
            }
        }
    }

    @Test fun `a subtree changes history in one batch and failed imports roll it all back`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val (east, west, branch, child, leaf) = List(5) { UUID.randomUUID() }
            api.json(listOf(team(east, "East"), team(west, "West"), team(branch, "Engineering", east),
                team(child, "Lab", branch), team(leaf, "Project", child)))
            fun versions() = pg.db.queryForList("""SELECT team_id,version_id,effective_at,org_path,
                snapshot->>'name' AS name,snapshot->>'costCenter' AS cost,snapshot->>'parentTeamId' AS parent
                FROM account_team_version WHERE team_id=ANY(?) ORDER BY effective_at,version_id""",
                arrayOf(east, west, branch, child, leaf))
            val before = versions()
            assertEquals(5, before.size)
            val move = team(branch, "Platform", west) + ("costCenter" to "CC-West")
            assertTrue(api.json(listOf(move), dryRun = true).items.single().changed)
            assertEquals(before, versions())
            // The first row moves all three teams. A later row with an unknown parent must undo both writes.
            status(400) { api.json(listOf(move, team(UUID.randomUUID(), "Invalid", UUID.randomUUID()))) }
            assertEquals(before, versions())
            assertEquals("/$east/$branch/$child/", api.administration.team(leaf)["orgPath"])
            assertTrue(api.json(listOf(move)).items.single().changed)
            val moved = versions()
            assertEquals(before, moved.take(5))
            val after = moved.drop(5)
            assertEquals(3, after.size)
            assertEquals(1, after.map { it["effective_at"] }.distinct().size)
            assertEquals(mapOf(branch to "/$west/", child to "/$west/$branch/", leaf to "/$west/$branch/$child/"),
                after.associate { it["team_id"] to it["org_path"] })
            val renamed = after.single { it["team_id"] == branch }
            assertEquals("Platform", renamed["name"])
            assertEquals("CC-West", renamed["cost"])
            assertEquals(west.toString(), renamed["parent"])
            assertFalse(api.json(listOf(move)).items.single().changed)
            val binding = move + mapOf("externalSourceId" to "hr", "externalDeptId" to "platform")
            assertTrue(api.json(listOf(binding)).items.single().changed)
            assertEquals(moved, versions(), "A source binding alone is not an organization change")
        }
    }

    @Test fun `depth applies to all descendants and concurrent opposite moves cannot form a cycle`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val levels = List(17) { UUID.randomUUID() }
            api.json(levels.mapIndexed { index, id -> team(id, "level-$index", levels.getOrNull(index - 1)) }.reversed())
            val (a, b, child) = List(3) { UUID.randomUUID() }
            api.json(listOf(team(a, "A"), team(b, "B"), team(child, "child", a)))
            status(409) { api.json(listOf(team(a, "A", levels[15]))) }
            status(409) { api.json(listOf(team(UUID.randomUUID(), "too deep", levels[16]))) }
            fun moveStatus(row: Map<String, Any>): Int = try {
                api.json(listOf(row))
                200
            } catch (e: ResponseStatusException) {
                e.statusCode.value()
            }
            val gate = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { workers ->
                val tasks = listOf(team(a, "A", b), team(b, "B", a)).map { row ->
                    workers.submit(Callable {
                        gate.await(5, TimeUnit.SECONDS)
                        moveStatus(row)
                    })
                }
                assertEquals(listOf(200, 409), tasks.map { it.get(10, TimeUnit.SECONDS) }.sorted())
            }
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id IN (?,?) AND org_depth=0", Int::class.java, a, b))
        }
    }

    @Test fun `CSV and JSON import only stable identities and a conflicting row rolls the batch back`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind,portal_enabled) VALUES ('corp','Corporate','oidc',true)")
            val csv = """type,externalSourceId,externalDeptId,parentExternalDeptId,name,sourceId,login,providerId,externalSubject
                |member,hr,lab,,,hr,,corp,employee-7
                |team,hr,lab,root,Lab,,,,
                |user,,,,,,employee,corp,employee-7
                |team,hr,root,,Division,,,,
                """.trimMargin().toByteArray()
            val preview = api.send("text/csv", csv, true, api.actor)
            assertEquals(4, preview.rowCount)
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM external_identity", Int::class.java))
            val result = api.send("text/csv", csv, false, api.actor)
            assertTrue(result.items.all { it.changed })
            assertTrue(api.send("text/csv", csv, false, api.actor).items.none { it.changed })
            val user = result.items[2].id
            val leaf = result.items[1].id
            val parent = result.items[3].id
            assertEquals("/$parent/", pg.db.queryForObject("SELECT org_path FROM account_team WHERE id=?", String::class.java, leaf))
            assertFalse(pg.db.queryForObject("SELECT local_password_enabled FROM account_user WHERE id=?", Boolean::class.java, user)!!)
            assertFalse(pg.db.queryForObject("SELECT admin_login_approved FROM external_identity WHERE user_id=?", Boolean::class.java, user)!!)
            val junior = api.actor.copy(permissions = setOf("accounts"))
            val more = team(UUID.randomUUID(), "Not committed")
            status(403) { api.json(listOf(more + ("billingMode" to "POSTPAID")), operator = junior) }
            val wrongUser = mapOf("type" to "user", "userId" to UUID.randomUUID(), "login" to "employee", "password" to "new-portal-example")
            status(409) { api.json(listOf(more, wrongUser)) }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id=?", Int::class.java, more["teamId"]))
            status(400) { api.json(listOf(mapOf("type" to "user", "login" to "employee"))) }
            val hijack = wrongUser + mapOf("providerId" to "corp", "externalSubject" to "employee-7")
            status(409) { api.json(listOf(hijack)) }
            val local = wrongUser + mapOf("login" to "local-employee", "password" to "first-password-test")
            api.json(listOf(local))
            val hash = pg.db.queryForObject("SELECT password_hash FROM account_user WHERE id=?", String::class.java, local["userId"])
            assertFalse(api.json(listOf(local + ("password" to "replacement-password"))).items.single().changed)
            assertEquals(hash, pg.db.queryForObject("SELECT password_hash FROM account_user WHERE id=?", String::class.java, local["userId"]))
        }
    }

    @Test fun `organization imports cannot assign roles change existing financial terms or claim an operator`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val team = UUID.randomUUID()
            val row = team(team, "Documents")
            api.json(listOf(row))
            val member = mapOf("type" to "member", "teamId" to team, "userId" to api.root, "sourceId" to "hr")
            status(403) { api.json(listOf(member + ("teamAdmin" to true))) }
            status(403) { api.json(listOf(mapOf("type" to "user", "userId" to api.root, "adminLoginApproved" to true))) }
            status(403) { api.json(listOf(mapOf("type" to "user", "userId" to api.root, "displayName" to "reassigned"))) }
            status(403) { api.json(listOf(mapOf("type" to "user", "userId" to api.root, "providerId" to "corp", "externalSubject" to "new"))) }
            status(409) { api.json(listOf(row + ("billingMode" to "POSTPAID"))) }
            status(400) { api.json(listOf(row + ("creditLimit" to 99))) }
            val diagnostic = pg.db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state", UUID::class.java)!!
            val teamNotice = "系统诊断团队由平台维护，请选择其他团队或上级部门。"
            status(403, teamNotice) { api.json(listOf(member + ("teamId" to diagnostic))) }
            status(403, teamNotice) { api.json(listOf(team(diagnostic, "Renamed"))) }
            status(403, teamNotice) { api.json(listOf(team(UUID.randomUUID(), "Child", diagnostic))) }
            status(403, teamNotice) {
                val plan = api.accounts.teamQuery.directoryGroup("corp", "child", "Child", diagnostic, null, null, true)
                api.accounts.teamChanges.save(plan)
            }
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_member_source WHERE source_id='hr'", Int::class.java))
        }
    }

    @Test fun `source handoff in a single import preserves already issued keys in either row order`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val team = UUID.randomUUID()
            val user = UUID.randomUUID()
            val account = mapOf("type" to "user", "userId" to user, "login" to "transfer", "password" to "initial-password-test")
            val original = mapOf("type" to "member", "teamId" to team, "userId" to user, "sourceId" to "old")
            val replacement = original + ("sourceId" to "new")
            api.json(listOf(team(team, "Transfer"), account, original))
            val key = UUID.randomUUID()
            pg.db.update("""INSERT INTO account_api_key(id,digest,name,user_id,team_id)
                VALUES (?,?,'Keep across reassignment',?,?)""", key, key.toString().replace("-", "").repeat(2), user, team)
            fun enabled() = pg.db.queryForObject("SELECT NOT deleted FROM account_api_key WHERE id=?", Boolean::class.java, key)!!
            fun transfer(from: Map<String, Any>, to: Map<String, Any>) = listOf(from + ("remove" to true), to)
            assertTrue(api.json(transfer(original, replacement)).items.all { it.changed })
            assertTrue(enabled())
            assertTrue(api.json(transfer(original, replacement)).items.none { it.changed })
            assertTrue(api.json(transfer(replacement, original).reversed()).items.all { it.changed })
            assertTrue(enabled())
            status(409) { api.json(transfer(original, original)) }
            assertTrue(enabled())
            api.json(listOf(original + ("remove" to true)))
            assertFalse(enabled())
        }
    }

    @Test fun `disabled users replay an unchanged binding only while the portal provider is still available`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind,portal_enabled) VALUES ('corp','Corporate','oidc',true)")
            val user = UUID.randomUUID()
            val original = mapOf("type" to "user", "userId" to user, "login" to "employee", "providerId" to "corp",
                "externalSubject" to "employee-2", "externalUsername" to "original-name")
            val colleague = original + mapOf("userId" to UUID.randomUUID(), "login" to "colleague", "externalSubject" to "employee-3")
            val batch = listOf(original, colleague)
            api.json(batch)
            pg.db.update("UPDATE account_user SET status='disabled',last_update_time=clock_timestamp() WHERE id=?", user)
            fun state() = pg.db.queryForMap("""SELECT u.status,u.last_update_time AS owner_time,e.id,e.external_username,
                e.admin_login_approved,e.last_update_time AS binding_time FROM account_user u JOIN external_identity e ON e.user_id=u.id
                WHERE u.id=? AND NOT e.deleted""", user)
            val disabled = state()
            for (dryRun in listOf(true, false)) {
                assertEquals(listOf(false, false), api.json(batch, dryRun).items.map { it.changed })
                status(409) { api.json(listOf(original + ("externalUsername" to "different")), dryRun) }
                status(409) { api.json(listOf(original + ("externalSubject" to "other-subject")), dryRun) }
            }
            assertEquals(disabled, state())
            val uncommitted = UUID.randomUUID()
            for ((portal, deleted) in listOf(false to false, true to true)) {
                pg.db.update("UPDATE external_identity_provider SET portal_enabled=?,deleted=? WHERE id='corp'", portal, deleted)
                status(400) { api.json(listOf(team(uncommitted, "Rolled back"), original)) }
                status(400) { api.json(listOf(original + ("externalUsername" to "different"))) }
                assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_team WHERE id=?", Int::class.java, uncommitted))
            }
            assertEquals(disabled, state())
        }
    }

    @Test fun `duplicate users are rejected before password work even across existing subject aliases`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind,portal_enabled) VALUES ('corp','Corporate','oidc',true)")
            val user = UUID.randomUUID()
            val identity = mapOf("type" to "user", "userId" to user, "providerId" to "corp", "externalSubject" to "first")
            val alias = identity + ("externalSubject" to "second")
            api.json(listOf(identity + ("login" to "owner")))
            api.json(listOf(alias))
            // A row without login inherits the stored name, including legacy capitalization.
            pg.db.update("UPDATE account_user SET login='Owner' WHERE id=?", user)
            val first = mapOf("type" to "user", "userId" to UUID.randomUUID(), "login" to "new-local", "password" to "import-test-password")
            val another = mapOf("type" to "user", "userId" to UUID.randomUUID(), "login" to "another")
            val subject = mapOf("type" to "user", "providerId" to "corp", "externalSubject" to "unbound")
            val duplicates = listOf(
                listOf(another, another + ("login" to "different")),
                listOf(another, another + mapOf("userId" to UUID.randomUUID(), "login" to " Another ")),
                listOf(subject + ("login" to "one"), subject + ("login" to "two")),
                listOf(identity - "userId", alias - "userId"),
                listOf(mapOf("type" to "user", "userId" to user), alias - "userId"),
                listOf(identity - "userId", another + ("login" to "OWNER")),
            )
            for (pair in duplicates) {
                for (dryRun in listOf(true, false)) status(400) { api.json(listOf(first) + pair, dryRun) }
            }
            assertTrue(api.passwordChecks.isEmpty())
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_user WHERE id=?", Int::class.java, first["userId"]))
            val separate = api.json(listOf(subject + ("login" to "one"), subject + mapOf("externalSubject" to "Unbound", "login" to "two")))
            assertEquals(2, separate.items.map { it.id }.distinct().size)
        }
    }

    @Test fun `new local password is validated in preview and only persisted on apply`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val api = Imports(pg)
            val user = UUID.randomUUID()
            val row = mapOf("type" to "user", "userId" to user, "login" to "new-local", "password" to "initial-password-test")
            fun stored() = pg.db.queryForList("SELECT password_hash FROM account_user WHERE id=?", String::class.java, user).singleOrNull()
            assertTrue(api.json(listOf(row), dryRun = true).items.single().changed)
            assertNull(stored())
            assertEquals(listOf(true), api.passwordChecks)
            for (dryRun in listOf(true, false)) status(400) { api.json(listOf(row + ("password" to "short")), dryRun) }
            assertNull(stored())
            assertTrue(api.json(listOf(row)).items.single().changed)
            assertTrue(api.auth.matchesPassword("initial-password-test", stored()))
            assertFalse(api.json(listOf(row + ("password" to "different-password"))).items.single().changed)
            assertTrue(api.auth.matchesPassword("initial-password-test", stored()))
            assertEquals(listOf(true, true, false, false), api.passwordChecks)
        }
    }
}
