package org.zooway.control.accounts

import org.zooway.common.access.AuditOrigin
import org.zooway.common.access.WebAudience
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.referral.ReferralRepo
import org.zooway.control.referral.PersonalSignupManager
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.idp.loginProvider
import org.zooway.control.accounts.login.ExternalSessionManager
import org.zooway.control.accounts.login.ExternalSessionService
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import org.springframework.web.servlet.HandlerMapping

internal fun AccountFixture.externalSessions(pg: PostgresFixture, referrals: ReferralRepo): ExternalSessionService {
    val manager = ExternalSessionManager(pg.tx, providerRepo, accounts, operators)
    val personals = PersonalSignupManager(teams, WalletRepo(pg.db), referrals)
    return ExternalSessionService(manager, sessionManager, providers, personals, referrals, teams, memberships)
}

internal class ExternalSessionsTest {
    private class Fixture(val pg: PostgresFixture) {
        val db = pg.db
        val components = AccountFixture(db, pg.tx)
        val accounts = components.credentials(MockEnvironment().withProperty("control.accounts.admin-token",UUID.randomUUID().toString())
            .withProperty("control.accounts.service-token",UUID.randomUUID().toString()))
        val referrals = ReferralRepo(db)
        val sessions = components.externalSessions(pg, referrals)
        val team = UUID.randomUUID()
        val alice = ExternalPrincipal("stable-subject","person","person@example.org","Example")

        init {
            db.update("INSERT INTO account_team(id,name) VALUES (?,'Employees')",team)
            db.update("""INSERT INTO external_identity_provider(id,name,kind,enabled,portal_enabled,admin_enabled,jit_provision,default_team_id,config)
                VALUES ('corp','Company','oidc',true,true,true,true,?,'{"issuer":"https://identity.example.org"}')""",team)
        }

        fun source() = db.loginProvider("corp")!!
        fun count(sql: String, vararg args: Any) = db.queryForObject(sql,Int::class.java,*args)!!
        fun issue(audience: String, person: ExternalPrincipal = alice, provider: LoginProvider = source(),
                  rid: String = UUID.randomUUID().toString()) = sessions.issue(provider,audience,person,MockHttpServletRequest().apply {
            method = "POST"
            setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,"/external/callback/{source}")
            setAttribute(AuditOrigin.HEADER,"192.0.2.8")
            addHeader("X-Request-Id",rid)
        })

        fun portalOwner(result: Map<String,Any?>): UUID =
            accounts.lookup(WebAudience.PORTAL,credentialDigest(result["sessionToken"] as String)).userId

        fun prepareOperator(): UUID {
            val id = portalOwner(issue("portal"))
            db.update("""INSERT INTO operator_account(user_id,login,password_hash,local_password_enabled,permissions,must_change_password)
                VALUES (?,'reviewer','',false,ARRAY['audit'],false)""",id)
            return id
        }
    }

    @Test fun `racing first callbacks with different profile hints yield one owner and one ordinary membership`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            val people = listOf(f.alice, f.alice.copy(username="renamed",email="changed@example.org"))
            val owners = raceFirstCallbacks(f,people)
            assertEquals(owners[0],owners[1])
            val owner = owners.first()
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE login IN ('person','renamed') AND NOT local_password_enabled AND password_hash=''"))
            assertEquals(1,f.count("SELECT count(*) FROM external_identity WHERE user_id=? AND NOT admin_login_approved",owner))
            assertEquals(1,f.count("""SELECT count(*) FROM account_member m JOIN account_member_source s USING(team_id,user_id)
                WHERE m.user_id=? AND m.team_id=? AND m.portal_access AND NOT m.team_admin AND NOT m.deleted AND s.source_id='corp' AND NOT s.deleted""",owner,f.team))
            assertEquals(2,f.count("""SELECT count(*) FROM operator_audit WHERE action='auth.login' AND user_id=? AND actor_type='portal_user'
                AND source_ip='192.0.2.8' AND summary->>'providerId'='corp'""",owner))
            assertEquals(1,f.count("SELECT count(*) FROM operator_audit WHERE user_id=? AND summary->>'jitProvisioned'='true'",owner))
            pg.tx.executeWithoutResult { f.components.memberships.remove(f.team,owner,"corp") }
            assertEquals(owner,f.portalOwner(f.issue("portal")))
            assertEquals(0,f.count("SELECT count(*) FROM account_member WHERE user_id=? AND NOT deleted",owner))
            assertEquals(0,f.count("SELECT count(*) FROM operator_account WHERE user_id=?",owner))
            val noProfile = ExternalPrincipal("opaque-id-without-profile","")
            val anonymous = raceFirstCallbacks(f,listOf(noProfile,noProfile)).distinct().single()
            assertEquals("sso-$anonymous",f.db.queryForObject("SELECT login FROM account_user WHERE id=? AND email=''",String::class.java,anonymous))
            f.db.update("""INSERT INTO external_identity_provider(id,name,kind,enabled,portal_enabled,jit_provision,config)
                VALUES ('peer','A different issuer','oidc',true,true,true,'{"issuer":"https://peer.example.org"}')""")
            val peer = f.db.loginProvider("peer")!!
            assertNotEquals(anonymous,f.portalOwner(f.issue("portal",noProfile,peer)))
        }
    }

    @Test fun `unusable optional profile fields still allow a portal account and session`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            val principal = ExternalPrincipal.fromProviderProfile("staff-id", "worker", "N/A", "x".repeat(121))
            val owner = f.portalOwner(f.issue("portal", principal))
            assertEquals(1, f.count("""SELECT count(*) FROM account_user WHERE id=? AND login='worker'
                AND email='' AND display_name='' AND NOT local_password_enabled""", owner))
            val updated = ExternalPrincipal.fromProviderProfile("staff-id", "new-name", "staff@example.org", "Staff")
            assertEquals(owner, f.portalOwner(f.issue("portal", updated)))
        }
    }

    @Test fun `a new corporate OAuth2 source issues its own JIT binding and cannot inherit an OIDC account`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            val oldOwner = f.portalOwner(f.issue("portal"))
            f.db.update("""INSERT INTO external_identity_provider(id,name,kind,preset,enabled,portal_enabled,admin_enabled,
                jit_provision,secret_env,config) VALUES ('qr','Corporate QR','oauth2','dingtalk',true,true,true,true,
                'ZOOWAY_IDP_SECRET_QR','{"appId":"app","portalRedirectUris":["https://p.example/cb"],
                "adminRedirectUris":["https://a.example/cb"]}')""")
            val qr = requireNotNull(f.db.loginProvider("qr"))
            val conflict = assertThrows(ResponseStatusException::class.java) { f.issue("portal", f.alice, qr) }
            assertEquals(409, conflict.statusCode.value())
            val employee = f.alice.copy(username="qr-employee", email="")
            val newOwner = f.portalOwner(f.issue("portal", employee, qr))
            assertNotEquals(oldOwner, newOwner)
            assertEquals(newOwner, f.portalOwner(f.issue("portal", employee, qr)))
            denied { f.issue("admin", employee, qr) }
            assertEquals(1, f.count("SELECT count(*) FROM external_identity WHERE provider_id='qr' AND NOT admin_login_approved"))
            assertEquals(0, f.count("SELECT count(*) FROM operator_session WHERE user_id=?", newOwner))
        }
    }

    @Test fun `admin sessions require a live approved operator and keep their own token and response contract`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            denied("尚未获准登录运营后台") { f.issue("admin") }
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='person'"))
            val user = f.prepareOperator()
            denied("尚未获准登录运营后台") { f.issue("admin") }
            f.db.update("UPDATE external_identity SET admin_login_approved=true WHERE user_id=?",user)
            val current = f.issue("admin",f.alice.copy(username="untrusted-name"),rid="external-admin")
            val token = current["sessionToken"] as String
            assertTrue(token.startsWith("lgo_"))
            assertEquals(user,f.accounts.operatorSession(token).userId)
            assertEquals(user,current["userId"])
            assertEquals("reviewer",current["login"])
            assertEquals(setOf("audit"),current["permissions"])
            assertEquals(false,current["passwordChangeRequired"])
            assertThrows(ResponseStatusException::class.java) { f.accounts.lookup(WebAudience.PORTAL,credentialDigest(token)) }
            assertEquals(1,f.count("""SELECT count(*) FROM operator_audit WHERE request_id='external-admin' AND user_id=?
                AND action='auth.login' AND login='reviewer' AND actor_type='operator' AND summary->>'providerId'='corp'""",user))
            f.db.update("UPDATE operator_account SET must_change_password=true WHERE user_id=?",user)
            denied("需要先更新密码") { f.issue("admin") }
            f.db.update("UPDATE operator_account SET must_change_password=false,enabled=false WHERE user_id=?",user)
            denied("运营资格已停用") { f.issue("admin") }
            f.db.update("UPDATE operator_account SET enabled=true,permissions='{}' WHERE user_id=?",user)
            denied("尚未分配权限") { f.issue("admin") }
            f.db.update("UPDATE operator_account SET permissions=ARRAY['audit'] WHERE user_id=?",user)
            val stale = f.source()
            f.db.update("UPDATE external_identity_provider SET last_update_time=clock_timestamp() WHERE id='corp'")
            denied("企业登录配置已变更或停用") { f.issue("admin",provider=stale) }
            f.db.update("UPDATE external_identity_provider SET admin_enabled=false WHERE id='corp'")
            denied { f.issue("admin") }
            f.db.update("UPDATE external_identity_provider SET enabled=false WHERE id='corp'")
            denied { f.issue("portal") }
            assertEquals(1,f.count("SELECT count(*) FROM operator_session WHERE user_id=?",user))
        }
    }

    @Test fun `JIT rejects collisions retired subjects and diagnostic teams and rolls back if audit cannot persist`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            f.db.update("INSERT INTO account_user(id,login,password_hash,email) VALUES (?,'local','private','same@example.org')",UUID.randomUUID())
            for (hint in listOf(f.alice.copy(username="LOCAL"),f.alice.copy(email="Same@Example.org"),f.alice.copy(username="same@example.org"))) {
                val error = assertThrows(ResponseStatusException::class.java) { f.issue("portal",hint) }
                assertEquals(409,error.statusCode.value())
                assertEquals("无法自动绑定此企业身份，请联系管理员核对账号绑定。",error.reason)
            }
            f.db.update("UPDATE external_identity_provider SET jit_provision=false WHERE id='corp'")
            denied("未开启自动建号") { f.issue("portal") }
            f.db.update("UPDATE external_identity_provider SET jit_provision=true,default_team_id=(SELECT diagnostic_team_id FROM operator_system_state) WHERE id='corp'")
            denied { f.issue("portal") }
            f.db.update("UPDATE external_identity_provider SET default_team_id='00000000-0000-0000-0000-000000000000' WHERE id='corp'")
            f.db.execute("ALTER TABLE operator_audit ADD CONSTRAINT reject_failed_audit CHECK(request_id<>'failed-audit')")
            assertThrows(DataIntegrityViolationException::class.java) { f.issue("portal",rid="failed-audit") }
            assertEquals(0,f.count("SELECT count(*) FROM external_identity"))
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='person'"))
            assertEquals(0,f.count("SELECT count(*) FROM account_session"))
            val owner = f.portalOwner(f.issue("portal"))
            f.db.update("UPDATE external_identity SET deleted=true WHERE user_id=?",owner)
            denied("账号绑定不可用") { f.issue("portal",f.alice.copy(username="new-login",email="new@example.org")) }
            assertEquals(1,f.count("SELECT count(*) FROM external_identity WHERE user_id=?",owner))
        }
    }

    @Test fun `callbacks queued behind user disablement and admin binding revocation cannot issue a session`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            val user = f.prepareOperator()
            f.db.update("UPDATE external_identity SET admin_login_approved=true WHERE user_id=?",user)
            for ((audience,statement) in listOf(
                "admin" to "UPDATE external_identity SET admin_login_approved=false WHERE user_id=?",
                "portal" to "UPDATE account_user SET status='disabled' WHERE id=?")) {
                assertEquals(403,callbackAfterRevocation(f,user,audience,statement).statusCode.value())
            }
            assertEquals(0,f.count("SELECT count(*) FROM operator_session WHERE user_id=?",user))
            assertEquals(1,f.count("SELECT count(*) FROM account_session WHERE user_id=?",user))
            for (audience in listOf("portal","admin")) denied("账号已停用") { f.issue(audience) }
            val unbound = callbackAfterRevocation(f,user,"portal","UPDATE account_user SET status='disabled' WHERE id=?",unbind=true)
            assertEquals(403,unbound.statusCode.value())
            assertTrue(unbound.reason.orEmpty().contains("账号绑定不可用"),unbound.reason)
            assertEquals(0,f.count("SELECT count(*) FROM operator_audit WHERE request_id IN ('revoked-admin','revoked-portal')"))
        }
    }

    @Test fun `generic JIT plan uses both account indexes and deleted users still reserve both cross field names`() {
        PostgresFixture.open().use { pg ->
            val f = Fixture(pg)
            f.db.update("""INSERT INTO account_user(id,login,email,password_hash,deleted)
                SELECT gen_random_uuid(),'login-'||n||'@example.org',
                CASE WHEN n%3=0 THEN '' ELSE 'mail-'||n||'@example.org' END,'',n%10=0
                FROM generate_series(1,10000) n""")
            f.db.execute("ANALYZE account_user")
            pg.tx.executeWithoutResult {
                f.db.execute(ConnectionCallback { c -> c.unwrap(PGConnection::class.java).prepareThreshold = 1 })
                f.db.execute("SET LOCAL plan_cache_mode=force_generic_plan")
                assertTrue("sessionToken" in f.issue("portal"))
                // Explain the prepared INSERT issued by createPortal with its actual JDBC parameter types.
                val explain = f.db.queryForObject("""SELECT format('EXPLAIN (COSTS OFF) EXECUTE %I(%s)',name,
                    array_to_string(array_fill('NULL'::text,ARRAY[cardinality(parameter_types)]),',')) FROM pg_prepared_statements
                    WHERE starts_with(statement,'INSERT INTO account_user(id,login,email,display_name,password_hash,local_password_enabled)')
                    AND generic_plans>0""",String::class.java)!!
                val lines = f.db.queryForList(explain,String::class.java).requireNoNulls()
                val plan = lines.joinToString("\n")
                assertFalse("Seq Scan on account_user" in plan,plan)
                for ((index,slot) in listOf("account_user_email" to "\$5","account_user_login_key" to "\$6")) {
                    assertTrue(lines.zipWithNext().any { (scan,condition) ->
                        index in scan && "Index Cond:" in condition && slot in condition
                    }, plan)
                }
            }
            val hints = listOf(ExternalPrincipal("old-email","mail-10@example.org"),
                ExternalPrincipal("old-login","new-portal-user","login-10@example.org"))
            for (hint in hints) {
                assertEquals(409,assertThrows(ResponseStatusException::class.java) { f.issue("portal",hint) }.statusCode.value())
            }
        }
    }

    private fun raceFirstCallbacks(f: Fixture, people: List<ExternalPrincipal>) = Executors.newVirtualThreadPerTaskExecutor().use { workers ->
        val source = f.source()
        val results = mutableListOf<Future<UUID>>()
        f.pg.tx.executeWithoutResult {
            // Both connections already decided this immutable subject was new before INSERT can proceed.
            f.db.execute("LOCK TABLE account_user IN SHARE MODE")
            for (person in people) results += workers.submit<UUID> { f.portalOwner(f.issue("portal",person,source)) }
            awaitWaiters(f.pg,2)
        }
        results.map { it.get(12,TimeUnit.SECONDS) }
    }

    private fun callbackAfterRevocation(f: Fixture, user: UUID, audience: String, statement: String,
                                        unbind: Boolean = false): ResponseStatusException =
        Executors.newVirtualThreadPerTaskExecutor().use { workers ->
            val source = f.source()
            lateinit var result: Future<ResponseStatusException>
            f.pg.tx.executeWithoutResult {
                f.db.update(statement,user)
                result = workers.submit<ResponseStatusException> {
                    assertThrows(ResponseStatusException::class.java) { f.issue(audience,provider=source,rid="revoked-$audience") }
                }
                awaitWaiters(f.pg,1)
                if (unbind) f.db.update("UPDATE external_identity SET deleted=true WHERE user_id=?",user)
            }
            result.get(12,TimeUnit.SECONDS)
        }

    private fun denied(detail: String? = null, action: () -> Unit) {
        val error = assertThrows(ResponseStatusException::class.java) { action() }
        assertEquals(403,error.statusCode.value())
        if (detail != null) assertTrue(error.reason.orEmpty().contains(detail),error.reason)
    }

    private fun awaitWaiters(pg: PostgresFixture, expected: Int) {
        val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (System.nanoTime() < until) {
            val blocked = pg.db.queryForObject("""SELECT count(*) FROM pg_stat_activity
                WHERE pg_backend_pid()=ANY(pg_blocking_pids(pid))""",Int::class.java)!!
            if (blocked >= expected) return
            Thread.sleep(10)
            pg.db.execute("SELECT pg_stat_clear_snapshot()")
        }
        fail<Unit>("Expected ${expected} callbacks waiting on PostgreSQL locks")
    }
}
