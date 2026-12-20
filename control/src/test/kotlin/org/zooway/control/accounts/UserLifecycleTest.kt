package org.zooway.control.accounts

import org.zooway.common.access.WebAudience
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.accounts.recovery.UserLifecycleService
import org.zooway.control.accounts.state.lockOperatorChanges
import org.zooway.control.config.bootstrap.ControlBootstrapConfiguration
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.http.pageFailure
import java.sql.SQLException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.server.ResponseStatusException

internal class UserLifecycleTest {
    private val loginFailure = "账号或密码不正确，请核对后重试。"
    private val changeFailure = "账号或原密码不正确，请核对后重试。"
    private val sessionFailure = "请登录后重试。"

    private class Users(val pg: PostgresFixture) {
        val fixture = AccountFixture(pg.db, pg.tx)
        val credentials = fixture.credentials(MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
            .withProperty("control.accounts.service-token", UUID.randomUUID().toString()))
        val accounts = fixture.operatorAccounts
        val management = fixture.operatorAccounts
        val users = fixture.lifecycle
        val keys = fixture.portalKeys
        val portalPassword = "portal-test-credential"
        val operatorPassword = "operator-test-credential"
        private val temp = "temporary-test-credential"
        val root: OperatorIdentity
        init {
            accounts.initialize("root", temp, portalPassword, null, "installation")
            credentials.changeOperatorPassword("root", temp, operatorPassword, null, "/admin/auth/change-password")
            root = credentials.operatorSession(credentials.loginOperator("root", operatorPassword)!!)
        }

        fun operator(name: String, scopes: Set<String>): OperatorIdentity {
            accounts.create(OperatorAccountService.Create(name, temp, scopes, portalPassword=portalPassword))
            credentials.changeOperatorPassword(name, temp, operatorPassword, null, "/admin/auth/change-password")
            return credentials.operatorSession(credentials.loginOperator(name, operatorPassword)!!)
        }

        fun makeUser(name: String): UUID = UUID.randomUUID().also {
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,?)", it, name, fixture.passwords.hashPassword(portalPassword))
        }

        fun makeTeam(user: UUID): UUID = UUID.randomUUID().also {
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,?)", it, "team-$it")
            pg.db.update("INSERT INTO account_member(user_id,team_id) VALUES (?,?)", user, it)
        }

        fun status(user: UUID, value: String) = users.status(root, user, UserLifecycleService.Status(value, "manual review"))
        fun key(user: UUID, team: UUID) = pg.tx.execute { keys.issue(user, KeyRequest(team, "work")) }
        fun diagnostic(user: UUID): List<UUID> = pg.db.query("SELECT id FROM account_api_key WHERE user_id=? AND diagnostic AND NOT deleted",
            { row, _ -> row.getObject(1, UUID::class.java) }, user)
    }

    @Test fun `context refresh initializes both admin credentials once and respects subsequent changes`() {
        PostgresFixture.open().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val credentials = fixture.credentials(MockEnvironment()
                .withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
                .withProperty("control.accounts.service-token", UUID.randomUUID().toString()))
            val initial = UUID.randomUUID().toString()
            val portal = UUID.randomUUID().toString()
            val changed = UUID.randomUUID().toString()
            fun refresh(operatorPassword: String, portalPassword: String) {
                val settings = ControlDatabaseSettings("", "", "", operatorPassword, portalPassword)
                ControlBootstrapConfiguration().initializeOperator(settings, fixture.operatorAccounts).afterSingletonsInstantiated()
            }
            refresh("", "")
            assertTrue(fixture.system.operatorInitializationPending())
            refresh(initial, portal)
            assertFalse(fixture.system.operatorInitializationPending())
            assertNotNull(credentials.login("admin", portal))
            credentials.changeOperatorPassword("admin", initial, changed, null, "/admin/auth/change-password")
            refresh(initial, UUID.randomUUID().toString())
            assertNotNull(credentials.loginOperator("admin", changed))
            assertNotNull(credentials.login("admin", portal))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM operator_audit WHERE action='operator.initialized'", Int::class.java))
        }
    }

    @Test fun `operator password and sessions survive a rejected audit write`() {
        PostgresFixture.open().use { pg ->
            val ctx = Users(pg)
            val token = checkNotNull(ctx.credentials.loginOperator("root", ctx.operatorPassword))
            val actor = ctx.credentials.operatorSession(token)
            fun passwordState() = pg.db.queryForMap("""SELECT password_hash, session_epoch, must_change_password
                FROM operator_account WHERE user_id=?""", actor.userId)
            fun audits() = pg.db.queryForList("""SELECT id FROM operator_audit WHERE user_id=?
                AND action='auth.password_changed' ORDER BY id""", Long::class.java, actor.userId)
            val before = passwordState()
            val recorded = audits()
            assertTrue(recorded.isNotEmpty())
            // Only the second write has a varchar(128) request_id. Force that write to fail after RETURNING.
            val error = assertThrows(DataIntegrityViolationException::class.java) {
                ctx.credentials.changeOperatorPassword("root", ctx.operatorPassword, "replacement-credential",
                    "x".repeat(129), "/admin/auth/change-password")
            }
            assertEquals("22001", (error.mostSpecificCause as SQLException).sqlState)
            val after = passwordState()
            assertTrue(before["password_hash"] == after["password_hash"])
            assertEquals(before["session_epoch"], after["session_epoch"])
            assertEquals(before["must_change_password"], after["must_change_password"])
            assertEquals(actor, ctx.credentials.operatorSession(token))
            assertEquals(recorded, audits())
        }
    }

    @Test fun `operator provisioning performs BCrypt outside the transaction and checks the locked portal credential before linking`() {
        PostgresFixture.open().use { pg ->
            val ctx = Users(pg)
            val ids = listOf("hash", "flag", "status").associateWith { ctx.makeUser("employee-$it") }
            val replacement = ctx.fixture.passwords.hashPassword(ctx.operatorPassword)
            val observed = mutableListOf<String>()
            val encoder = object : BCryptPasswordEncoder(12) {
                override fun encodeNonNullPassword(rawPassword: String): String {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
                    observed.add("encode")
                    return super.encodeNonNullPassword(rawPassword)
                }
                override fun matchesNonNull(rawPassword: String, encodedPassword: String): Boolean {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
                    observed.add("match")
                    return super.matchesNonNull(rawPassword, encodedPassword)
                }
            }
            ReflectionTestUtils.setField(ctx.fixture.passwords, "encoder", encoder)
            ctx.accounts.create(OperatorAccountService.Create("new-both", ctx.operatorPassword, setOf("audit"), portalPassword=ctx.portalPassword))
            assertEquals(listOf("encode", "encode"), observed)
            for ((field, user) in ids) {
                observed.clear()
                val status = changeWhileLinkWaits(ctx, user) {
                    when (field) {
                        "hash" -> pg.db.update("UPDATE account_user SET password_hash=? WHERE id=?", replacement, user)
                        "flag" -> pg.db.update("UPDATE account_user SET local_password_enabled=false WHERE id=?", user)
                        "status" -> pg.db.update("UPDATE account_user SET status='disabled' WHERE id=?", user)
                        else -> error("Unexpected credential field: $field")
                    }
                }
                assertEquals(if (field == "status") 404 else 409, status)
                assertEquals(listOf("match", "encode"), observed)
                assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM operator_account WHERE user_id=?", Int::class.java, user))
                assertTrue(ctx.diagnostic(user).isEmpty())
            }
        }
    }

    private fun changeWhileLinkWaits(ctx: Users, user: UUID, change: () -> Unit): Int =
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            lateinit var result: Future<Int>
            ctx.pg.tx.executeWithoutResult {
                ctx.pg.db.lockOperatorChanges()
                val input = OperatorAccountService.Create("operator-$user", ctx.operatorPassword, setOf("audit"), userId=user)
                result = workers.submit<Int> { outcome { ctx.accounts.create(input) } }
                awaitBlocked(ctx.pg, 1)
                change()
            }
            result.get(10, TimeUnit.SECONDS)
        }

    @Test fun `linked users require both privileges through suspension and restoration never revives old credentials`() {
        PostgresFixture.open().use { pg ->
            val ctx = Users(pg)
            val limited = ctx.operator("accounts-only", setOf("accounts"))
            val linked = ctx.operator("linked", setOf("catalog"))
            val user = linked.userId
            val team = ctx.makeTeam(user)
            val key = ctx.key(user, team)
            val oldDiagnostic = ctx.diagnostic(user).single()
            val portalToken = ctx.credentials.login("linked", ctx.portalPassword)
            val adminToken = ctx.credentials.loginOperator("linked", ctx.operatorPassword)!!
            for (login in listOf("linked", "missing")) {
                assertEquals(loginFailure, page401 { ctx.credentials.login(login, "wrong") })
                assertEquals(loginFailure, page401 { ctx.credentials.loginOperator(login, "wrong") })
                assertEquals(changeFailure, page401 { ctx.credentials.changeOperatorPassword(login, "wrong", "replacement-credential", null, "/admin/auth/change-password") })
            }
            pg.db.update("INSERT INTO account_affinity(key_id,model,api,endpoint,revision) VALUES (?,'test','chat','upstream',1)", key.id)
            pg.tx.executeWithoutResult { ctx.management.status(user, false) }
            assertEquals(403, refusal { ctx.users.detail(limited, user) })
            assertEquals(403, refusal { ctx.users.patch(limited, user, UserLifecycleService.Profile(displayName="unauthorized")) })
            assertEquals(403, refusal { ctx.users.status(limited, user, UserLifecycleService.Status("disabled")) })
            pg.tx.executeWithoutResult { ctx.management.status(user, true) }
            val currentAdmin = ctx.credentials.loginOperator("linked", ctx.operatorPassword)!!
            ctx.users.patch(ctx.root, user, UserLifecycleService.Profile("Display", "external", "A@Example.org"))
            ctx.users.patch(ctx.root, user, UserLifecycleService.Profile(externalId=""))
            val updated = ctx.users.detail(ctx.root, user)
            assertEquals("Display", updated["displayName"])
            assertEquals("a@example.org", updated["email"])
            assertEquals("", updated["externalId"])

            ctx.status(user, "disabled")
            val saved = ctx.users.detail(ctx.root, user)
            assertEquals("manual review", saved["disabledReason"])
            assertNotNull(saved["disabledAt"])
            assertEquals(loginFailure, page401 { ctx.credentials.login("linked", ctx.portalPassword) })
            assertEquals(loginFailure, page401 { ctx.credentials.loginOperator("linked", ctx.operatorPassword) })
            assertEquals(loginFailure, page401 { ctx.fixture.sessionManager.issueOperator(user, "linked", linked.epoch) })
            assertEquals(changeFailure, page401 { ctx.credentials.changeOperatorPassword("linked", ctx.operatorPassword,
                "replacement-credential", null, "/admin/auth/change-password") })
            assertEquals(409, refusal { pg.tx.executeWithoutResult { ctx.management.status(user, true) } })
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_affinity WHERE key_id=? AND NOT deleted", Int::class.java, key.id))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_api_key WHERE user_id=? AND NOT deleted", Int::class.java, user))
            assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM operator_session WHERE user_id=? AND NOT deleted", Int::class.java, user))
            ctx.status(user, "active")
            assertNull(ctx.users.detail(ctx.root, user)["disabledAt"])
            assertEquals(emptyList<UUID>(), ctx.diagnostic(user))
            assertEquals(sessionFailure, page401 { ctx.credentials.lookup(WebAudience.PORTAL, credentialDigest(portalToken)) })
            assertEquals(sessionFailure, page401 { ctx.credentials.operatorSession(adminToken) })
            assertEquals(sessionFailure, page401 { ctx.credentials.operatorSession(currentAdmin) })
            assertEquals(loginFailure, page401 { ctx.credentials.operatorSession(currentAdmin, loginResponse = true) })
            assertEquals(loginFailure, page401 { ctx.credentials.loginOperator("linked", ctx.operatorPassword) })
            pg.tx.executeWithoutResult { ctx.management.status(user, true); ctx.management.status(user, true) }
            assertNotEquals(oldDiagnostic, ctx.diagnostic(user).single())
            assertTrue(pg.db.queryForObject("SELECT deleted FROM account_api_key WHERE id=?", Boolean::class.java, key.id)!!)
            assertFalse(pg.db.queryForObject("""SELECT portal_access FROM account_member m JOIN operator_system_state b
                ON b.diagnostic_team_id=m.team_id WHERE m.user_id=?""", Boolean::class.java, user)!!)
            assertNotNull(ctx.credentials.loginOperator("linked", ctx.operatorPassword))

            pg.db.update("UPDATE operator_account SET local_password_enabled=false WHERE user_id=?", user)
            pg.db.update("UPDATE account_user SET local_password_enabled=false WHERE id=?", user)
            assertEquals(loginFailure, page401 { ctx.credentials.loginOperator("linked", ctx.operatorPassword) })
            assertEquals(loginFailure, page401 { ctx.credentials.login("linked", ctx.portalPassword) })
        }
    }

    @Test fun `concurrent security removal preserves a local administrator and initialized bootstrap cannot be reopened`() {
        PostgresFixture.open().use { pg ->
            val ctx = Users(pg)
            val second = ctx.operator("second-security", setOf("security", "accounts"))
            val remote = ctx.operator("external-security", setOf("security", "accounts"))
            pg.db.update("UPDATE operator_account SET local_password_enabled=false,password_hash='' WHERE user_id=?", remote.userId)
            ctx.accounts.create(OperatorAccountService.Create("temporary-security", "unused-temporary-password",
                setOf("security"), portalPassword=ctx.portalPassword))
            fun revokeSecurity() = pg.tx.executeWithoutResult { ctx.management.grant(second.userId, "security", false) }
            val start = CountDownLatch(1)
            Executors.newVirtualThreadPerTaskExecutor().use { workers ->
                val first = workers.submit<Int> {
                    start.await()
                    outcome { ctx.users.status(ctx.root, ctx.root.userId, UserLifecycleService.Status("disabled")) }
                }
                val other = workers.submit<Int> {
                    start.await()
                    outcome { revokeSecurity() }
                }
                start.countDown()
                assertEquals(listOf(200,409), listOf(first, other).map { it.get(15, TimeUnit.SECONDS) }.sorted())
            }
            val survivor = pg.db.queryForObject("""SELECT o.login FROM operator_account o JOIN account_user u ON o.user_id=u.id
                WHERE u.status='active' AND o.enabled AND o.local_password_enabled AND NOT o.must_change_password
                AND 'security'=ANY(o.permissions)""", String::class.java)!!
            assertNotNull(ctx.credentials.loginOperator(survivor, ctx.operatorPassword))
            pg.db.update("UPDATE operator_account SET password_hash='' WHERE user_id=?", ctx.root.userId)
            assertNull(ctx.accounts.initialize("replacement", "unrelated-secret-password", ctx.portalPassword, null, "installation"))
        }
    }

    @Test fun `disable commits before waiting portal login and key issuance recheck the same user row`() {
        PostgresFixture.open().use { pg ->
            val ctx = Users(pg)
            val user = ctx.makeUser("employee")
            val team = ctx.makeTeam(user)
            fun loginWhileDisabled() = page401 { ctx.credentials.login("employee", ctx.portalPassword) }
            fun issueWhileDisabled() = outcome { ctx.key(user, team) }
            Executors.newVirtualThreadPerTaskExecutor().use { workers ->
                lateinit var login: Future<String>
                lateinit var issue: Future<Int>
                pg.tx.executeWithoutResult {
                    ctx.status(user, "disabled")
                    login = workers.submit<String> { loginWhileDisabled() }
                    issue = workers.submit<Int> { issueWhileDisabled() }
                    awaitBlocked(pg, 2)
                }
                assertEquals(loginFailure, login.get(10, TimeUnit.SECONDS))
                assertEquals(403, issue.get(10, TimeUnit.SECONDS))
            }
            assertNoLivePortalCredentials(pg, user)
        }
    }

    @Test fun `disable waits for already-issued session and key then revokes both`() {
        PostgresFixture.open().use { pg ->
            val ctx = Users(pg)
            val user = ctx.makeUser("employee")
            val team = ctx.makeTeam(user)
            Executors.newVirtualThreadPerTaskExecutor().use { workers ->
                lateinit var disable: Future<*>
                pg.tx.executeWithoutResult {
                    ctx.credentials.login("employee", ctx.portalPassword)
                    ctx.key(user, team)
                    disable = workers.submit { ctx.status(user, "disabled") }
                    awaitBlocked(pg, 1)
                }
                disable.get(10, TimeUnit.SECONDS)
            }
            assertNoLivePortalCredentials(pg, user)
        }
    }

    private fun awaitBlocked(pg: PostgresFixture, expected: Int) {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (System.nanoTime() < deadline) {
            val waits = pg.db.queryForObject("""WITH RECURSIVE blocked(pid) AS (
                SELECT pg_backend_pid() UNION
                SELECT a.pid FROM pg_stat_activity a JOIN blocked b ON b.pid=ANY(pg_blocking_pids(a.pid)))
                SELECT count(*)-1 FROM blocked""", Int::class.java)!!
            if (waits >= expected) return
            Thread.sleep(15)
            pg.db.execute("SELECT pg_stat_clear_snapshot()")
        }
        fail<Unit>("Expected $expected PostgreSQL sessions waiting on the transaction's row locks")
    }

    private fun assertNoLivePortalCredentials(pg: PostgresFixture, user: UUID) {
        assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_session WHERE user_id=? AND NOT deleted", Int::class.java, user))
        assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM account_api_key WHERE user_id=? AND NOT deleted", Int::class.java, user))
    }

    private fun page401(action: () -> Unit): String {
        val error = assertThrows(ResponseStatusException::class.java) { action() }
        val page = pageFailure(MockHttpServletRequest(), error, 500)
        assertEquals(401, page.code)
        return page.message
    }

    private fun refusal(action: () -> Unit): Int = assertThrows(ResponseStatusException::class.java) { action() }.statusCode.value()
    private fun outcome(action: () -> Unit): Int = try { action(); 200 } catch (failure: ResponseStatusException) { failure.statusCode.value() }
}
