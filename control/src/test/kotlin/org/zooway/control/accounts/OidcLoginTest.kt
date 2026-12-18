package org.zooway.control.accounts

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OidcTestIssuer.Companion.ADMIN
import org.zooway.control.accounts.OidcTestIssuer.Companion.PORTAL
import org.zooway.control.accounts.idp.ExternalPrincipal
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.LoginProvider
import org.zooway.control.accounts.idp.loginProvider
import org.zooway.control.accounts.login.AuthorizationStart
import org.zooway.control.accounts.login.EnterpriseLoginFacade
import org.zooway.control.accounts.login.ExternalAuthenticationService
import org.zooway.control.accounts.login.OidcLoginService
import org.zooway.control.accounts.login.PublicLoginAttempts
import org.zooway.control.accounts.login.VendorOAuthService
import org.zooway.control.accounts.state.ExternalAuthStateRepo
import org.zooway.control.referral.ReferralRepo
import java.net.URI
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.postgresql.PGConnection
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper

class OidcLoginTest {
    @TempDir lateinit var temp: Path

    @Test fun `QR attempts bind to the original browser audience and provider version before any exchange`() {
        PostgresFixture.open().use { pg ->
            val config = pg.mapper.writeValueAsString(mapOf("appId" to "app", "portalRedirectUris" to listOf(PORTAL),
                "adminRedirectUris" to listOf(ADMIN)))
            pg.db.update("""INSERT INTO external_identity_provider(id,name,kind,preset,secret_env,config,enabled,portal_enabled,admin_enabled)
                VALUES ('qr','Company','oauth2','feishu','ZOOWAY_IDP_SECRET_QR_TEST',?::jsonb,true,true,true)""", config)
            val provider = requireNotNull(pg.db.loginProvider("qr"))
            val env = MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS", "https://accounts.feishu.cn")
            val network = IdentityNetworkClient(env)
            try {
                val first = authorization(pg, network)
                val second = authorization(pg, network)
                val start = first.start(provider, "portal", PORTAL, null)
                val state = start.state()
                assertEquals("accounts.feishu.cn", URI(start.authorizationUrl).host)
                val errors = listOf(
                    { second.callback(provider, "portal", state, "code", null) },
                    { second.callback(provider, "portal", state, "code", "b".repeat(43)) },
                    { second.callback(provider, "admin", state, "code", start.binding) },
                    { second.callback(provider.copy(version=provider.version.plusSeconds(1)), "portal", state, "code", start.binding) })
                for (submit in errors) assertCallbackDenied { submit() }
                assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM external_auth_state WHERE NOT consumed", Int::class.java))
            } finally {
                network.close()
            }
        }
    }

    @Test fun `two replicas accept one code exchange and keep other browser intents independent`() {
        PostgresFixture.open().use { pg ->
            OidcTestIssuer(temp).use { idp ->
                val provider = idp.register(pg)
                val one = authorization(pg, idp.network)
                val two = authorization(pg, idp.network)
                one.test(provider)
                assertThrows(ResponseStatusException::class.java) { one.start(provider, "portal", ADMIN, null) }
                val expired = one.start(provider, "portal", PORTAL, null)
                pg.db.update("UPDATE external_auth_state SET expires_at=clock_timestamp()-interval '1 second'")
                val oldCode = idp.issue(expired)
                assertCallbackDenied { two.callback(provider, "portal", expired.state(), oldCode, expired.binding) }
                val start = one.start(provider, "portal", PORTAL, expired.binding)
                val otherTab = two.start(provider, "admin", ADMIN, start.binding)
                assertEquals(start.binding, otherTab.binding)
                assertNotEquals(start.state(), otherTab.state())
                val code = idp.issue(start)
                val otherCode = idp.issue(otherTab)
                assertThrows(ResponseStatusException::class.java) { two.callback(provider, "portal", start.state(), code, null) }
                assertThrows(ResponseStatusException::class.java) { two.callback(provider, "portal", start.state(), code, "b".repeat(43)) }
                assertThrows(ResponseStatusException::class.java) { two.callback(provider, "admin", start.state(), code, start.binding) }
                assertThrows(ResponseStatusException::class.java) { two.callback(provider.copy(id="other"), "portal", start.state(), code, start.binding) }
                assertThrows(ResponseStatusException::class.java) { two.callback(provider.copy(version=provider.version.plusSeconds(1)), "portal", start.state(), code, start.binding) }
                assertEquals(0, idp.exchanges.get())
                val results = race(one, two) { instance ->
                    assertEquals(ExternalPrincipal("subject", "worker", "verified@example.test", "Example"),
                        instance.callback(provider, "portal", start.state(), code, start.binding))
                }
                assertEquals(1, results.count { it })
                assertEquals(1, idp.exchanges.get())
                assertEquals("subject", one.callback(provider, "admin", otherTab.state(), otherCode, otherTab.binding).subject)
                assertEquals(2, idp.exchanges.get())
                assertEquals(2, pg.db.queryForObject("SELECT count(*) FROM external_auth_state WHERE consumed", Int::class.java))
            }
        }
    }

    @Test fun `state issued yesterday survives UTC midnight and the abandoned day is dropped`() {
        PostgresFixture.open().use { pg ->
            OidcTestIssuer(temp).use { idp ->
                val provider = idp.register(pg)
                val service = authorization(pg, idp.network)
                val start = service.start(provider, "portal", PORTAL, null)
                val code = idp.issue(start)
                pg.db.update("UPDATE external_auth_state SET issued_day=(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date-1")
                assertEquals("subject", service.callback(provider, "portal", start.state(), code, start.binding).subject)
                val yesterday = pg.db.queryForObject("SELECT tableoid::regclass::text FROM external_auth_state", String::class.java)
                // A stopped deployment must retire stale login intents on its first start as well.
                pg.partitions().accounts(Instant.now().plusSeconds(2 * 86400), dropExpired = false)
                assertEquals(true, pg.db.queryForObject("SELECT to_regclass(?) IS NULL", Boolean::class.java, yesterday))
            }
        }
    }

    @Test fun `malformed discovery documents and advertised endpoints fail before storing state`() {
        PostgresFixture.open().use { pg ->
            OidcTestIssuer(temp).use { idp ->
                val provider = idp.register(pg)
                val service = authorization(pg, idp.network)
                val original = idp.discovery
                val authorize = original.getValue("authorization_endpoint")
                val documents = listOf(original - "issuer", original + ("issuer" to 123),
                    original + ("token_endpoint_auth_methods_supported" to "none"),
                    original + ("token_endpoint_auth_methods_supported" to listOf("none", 42)),
                    original + ("jwks_uri" to false), original + ("token_endpoint" to "https://unapproved.example.test/token"),
                    original + ("authorization_endpoint" to "$authorize?bad%=1"),
                    original + ("authorization_endpoint" to "$authorize?%73tate=duplicate"))
                val bodies = documents.map { pg.mapper.writeValueAsString(it) } + listOf("[1]", "{")
                for (body in bodies) {
                    idp.discoveryBody = body
                    assertEquals(502, assertThrows(ResponseStatusException::class.java) {
                        service.start(provider, "portal", PORTAL, null)
                    }.statusCode.value())
                }
                assertEquals(0, pg.db.queryForObject("SELECT count(*) FROM external_auth_state", Int::class.java))
                assertEquals(0, idp.exchanges.get())
            }
        }
    }

    @Test fun `only an explicit invalid_grant from the token endpoint denotes rejected credentials`() {
        PostgresFixture.open().use { pg ->
            OidcTestIssuer(temp).use { idp ->
                val provider = idp.register(pg)
                val service = authorization(pg, idp.network)
                val cases = listOf("""{"error":"invalid_grant"}""" to 401, """{"error":"invalid_client"}""" to 503,
                    """{"error":42}""" to 503, """{"error":null}""" to 503, "{}" to 503, "[]" to 503, "{" to 503)
                for ((error, expected) in cases) {
                    val start = service.start(provider, "portal", PORTAL, null)
                    val code = idp.issue(start)
                    idp.tokenErrorBody = error
                    val submit = { service.callback(provider, "portal", start.state(), code, start.binding) }
                    if (expected == 401) assertCallbackDenied { submit() }
                    else assertEquals(expected, assertThrows(ResponseStatusException::class.java) { submit() }.statusCode.value())
                }
                assertEquals(cases.size, idp.exchanges.get())
                idp.tokenErrorBody = null
                val start = service.start(provider, "portal", PORTAL, null)
                val code = idp.issue(start)
                pg.db.update("UPDATE external_auth_state SET nonce='different' WHERE state_digest=?", credentialDigest(start.state()))
                assertCallbackDenied { service.callback(provider, "portal", start.state(), code, start.binding) }
            }
        }
    }

    @Test fun `generic callback plan seeks the digest in both populated UTC partitions`() {
        PostgresFixture.open().use { pg ->
            OidcTestIssuer(temp).use { idp ->
                val provider = idp.register(pg)
                pg.db.update("""INSERT INTO external_auth_state(issued_day,state_digest,provider_id,provider_version,
                    audience,browser_digest,nonce,code_verifier,redirect_uri)
                    SELECT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC')::date-d, repeat(md5(n::text),2),
                        'local',now(),'portal',repeat('a',64),'nonce','verifier','https://example.test/callback'
                    FROM generate_series(0,1) d CROSS JOIN generate_series(1,10000) n""")
                pg.db.execute("ANALYZE external_auth_state")
                val keys = pg.db.queryForList("""SELECT indexrelid::regclass::text FROM pg_index WHERE indisprimary
                    AND indrelid IN (SELECT DISTINCT tableoid FROM external_auth_state)""", String::class.java).requireNoNulls()
                assertEquals(2, keys.size)
                val login = authorization(pg, idp.network)
                pg.tx.executeWithoutResult {
                    pg.db.execute(ConnectionCallback { c -> c.unwrap(PGConnection::class.java).prepareThreshold = 1 })
                    pg.db.execute("SET LOCAL plan_cache_mode=force_generic_plan")
                    assertEquals(401, assertThrows(ResponseStatusException::class.java) {
                        login.callback(provider, "portal", "s".repeat(43), "code", "b".repeat(43))
                    }.statusCode.value())
                    // Inspect the actual JDBC UPDATE, including its parameter types, without disabling sequential scans.
                    val explain = pg.db.queryForObject("""SELECT format('EXPLAIN (COSTS OFF) EXECUTE %I(NULL,NULL,NULL,NULL,NULL)',name)
                        FROM pg_prepared_statements WHERE starts_with(statement,'UPDATE external_auth_state SET consumed=')
                        AND generic_plans>0""", String::class.java)!!
                    val lines = pg.db.queryForList(explain, String::class.java).requireNoNulls()
                    for (key in keys) assertTrue(lines.zipWithNext().any { (scan, cond) ->
                        key in scan && "Index Cond:" in cond && "state_digest =" in cond && '$' in cond
                    }, lines.joinToString("\n"))
                }
            }
        }
    }

    private fun authorization(pg: PostgresFixture, network: IdentityNetworkClient): EnterpriseLoginFacade {
        val accounts = AccountFixture(pg.db, pg.tx)
        val codes = ExternalAuthenticationService(ExternalAuthStateRepo(pg.db), LdapLoginClient(network.endpoints))
        return EnterpriseLoginFacade(accounts.providerLogins(network), codes, OidcLoginService(network), VendorOAuthService(network),
            accounts.externalSessions(pg, ReferralRepo(pg.db)), PublicLoginAttempts())
    }

    private fun assertCallbackDenied(submit: () -> Unit) {
        val failure = assertThrows(ResponseStatusException::class.java, submit)
        assertEquals(401, failure.statusCode.value())
        assertEquals("企业登录验证未通过，请返回登录页重新发起授权或扫码。", failure.reason)
        assertNull(failure.cause)
    }

    private fun AuthorizationStart.state() = OidcTestIssuer.params(URI(authorizationUrl).rawQuery).getValue("state")

    private fun OidcTestIssuer.register(pg: PostgresFixture): LoginProvider {
        val config = JsonMapper.shared().writeValueAsString(mapOf("issuer" to issuer, "clientId" to "client",
            "portalRedirectUris" to listOf(PORTAL), "adminRedirectUris" to listOf(ADMIN)))
        pg.db.update("""INSERT INTO external_identity_provider(id,name,kind,config,enabled,portal_enabled,admin_enabled)
            VALUES ('local','Local OIDC','oidc',?::jsonb,true,true,true)""", config)
        return requireNotNull(pg.db.loginProvider("local"))
    }

    private fun race(one: EnterpriseLoginFacade, two: EnterpriseLoginFacade, callback: (EnterpriseLoginFacade) -> Unit): List<Boolean> =
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val start = CountDownLatch(1)
            val calls = listOf(one, two).map { replica -> pool.submit<Boolean> {
                start.await()
                try {
                    callback(replica)
                    true
                } catch (failure: ResponseStatusException) {
                    assertEquals(401, failure.statusCode.value())
                    assertEquals("企业登录验证未通过，请返回登录页重新发起授权或扫码。", failure.reason)
                    false
                }
            } }
            start.countDown()
            calls.map { it.get(15, TimeUnit.SECONDS) }
        }

}
