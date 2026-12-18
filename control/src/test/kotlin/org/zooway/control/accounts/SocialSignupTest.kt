package org.zooway.control.accounts

import com.sun.net.httpserver.HttpExchange
import org.zooway.common.access.WebAudience
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.idp.IdentityProviderService
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.ProviderLoginService
import org.zooway.control.accounts.login.AuthorizationCallbackInput
import org.zooway.control.accounts.login.AuthorizationStartInput
import org.zooway.control.accounts.login.EnterpriseLoginFacade
import org.zooway.control.accounts.login.ExternalAuthenticationService
import org.zooway.control.accounts.login.OidcLoginService
import org.zooway.control.accounts.login.PublicLoginAttempts
import org.zooway.control.accounts.login.VendorOAuthService
import org.zooway.control.accounts.state.ExternalAuthStateRepo
import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.directory.VendorHttpsFixture
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.respond
import org.zooway.control.referral.ReferralRepo
import jakarta.servlet.http.Cookie
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException

internal class SocialSignupTest {
    @TempDir lateinit var temp: Path

    private class Idp(dir: Path) : AutoCloseable {
        val tls = VendorHttpsFixture(dir, "wecom", CloudDirectoryConfig("unused","1"), ::serve)
        val secret = UUID.randomUUID().toString() + "+&=/"
        val challenges = ConcurrentHashMap<String,String>()
        val exchanges = AtomicInteger()
        @Volatile var login = "github-member"
        @Volatile var githubId = 71233L
        @Volatile var linuxId = 81422L
        @Volatile var active = true
        @Volatile var silenced = false
        @Volatile var trust = 2
        @Volatile var verified = true
        private val token = UUID.randomUUID().toString()

        private fun serve(e: HttpExchange) {
            val path = e.requestURI.path
            if (path.endsWith("/token") || path.endsWith("/access_token")) {
                grant(e)
                return
            }
            if (e.requestHeaders.getFirst("Authorization") != "Bearer $token") {
                respond(e,mapOf("error" to "credentials"),401)
                return
            }
            val body: Any = when (path) {
                "/user" -> mapOf("id" to githubId, "login" to login, "name" to "Git Hub","email" to "unverified@example.org")
                "/user/emails" -> {
                    check(e.requestHeaders.getFirst("Accept") == "application/vnd.github+json")
                    listOf(mapOf("primary" to false,"verified" to true,"email" to "other@example.org"),
                        mapOf("primary" to true,"verified" to verified,"email" to "real@example.org"))
                }
                "/api/user" -> mapOf("id" to linuxId,"username" to "linux-member","name" to "Linux DO",
                    "active" to active,"silenced" to silenced,"trust_level" to trust)
                else -> error("Unexpected OAuth resource")
            }
            respond(e,body)
        }

        private fun grant(e: HttpExchange) {
            check(e.requestMethod == "POST")
            check(e.requestHeaders.getFirst("Content-Type").startsWith("application/x-www-form-urlencoded"))
            check(e.requestHeaders.getFirst("Accept") == "application/json")
            val fields = form(e.requestBody.readAllBytes().toString(UTF_8))
            val code = fields.getValue("code")
            val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(fields.getValue("code_verifier").toByteArray(UTF_8)))
            check(challenges.remove(code) == expected && fields["redirect_uri"] == REDIRECT)
            if (e.requestURI.path == "/oauth2/token") {
                val auth = "Basic " + Base64.getEncoder().encodeToString(("local-app:" + secret).toByteArray(UTF_8))
                check(e.requestHeaders.getFirst("Authorization") == auth && fields["grant_type"] == "authorization_code")
                check("client_secret" !in fields)
            } else {
                check(fields["client_id"] == "local-app" && fields["client_secret"] == secret)
            }
            exchanges.incrementAndGet()
            respond(e,mapOf("access_token" to token, "token_type" to "bearer"))
        }

        override fun close() = tls.close()
    }

    private class Flow(val pg: PostgresFixture, val idp: Idp) {
        val actor = OperatorIdentity(UUID.randomUUID(), "ops", setOf("security"), 1)
        private val components = AccountFixture(pg.db, pg.tx)
        val providers = components.providerService
        val refs = ReferralRepo(pg.db)
        val managed = ManagedCredentials(CredentialKeyring.parse("12".repeat(32)), SystemConfigRepo(pg.db)::registerKey)
        val logins = components.providerLogins(idp.tls.network, managed)
        private val env = MockEnvironment().withProperty("control.accounts.admin-token",UUID.randomUUID().toString())
            .withProperty("control.accounts.service-token",UUID.randomUUID().toString())
        val accounts = components.credentials(env)
        val sessions = components.externalSessions(pg, refs)
        val codes = ExternalAuthenticationService(ExternalAuthStateRepo(pg.db), LdapLoginClient(idp.tls.network.endpoints))
        val vendor = VendorOAuthService(idp.tls.network, idp.tls.origin) { it.secret(managed) }
        val web = EnterpriseLoginFacade(logins, codes, OidcLoginService(idp.tls.network), vendor, sessions, PublicLoginAttempts(env))

        init {
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')",actor.userId,actor.login)
            pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
                VALUES (?,?,'test',ARRAY['security'],false)""",actor.userId,actor.login)
            refs.ensure(actor.userId)
        }

        fun configure(preset: String) {
            val cfg = mutableMapOf<String,Any>("clientId" to "local-app", "portalRedirectUris" to listOf(REDIRECT))
            if (preset == "linuxdo") cfg["minTrustLevel"] = 2
            pg.tx.executeWithoutResult {
                providers.save(actor,preset,IdentityProviderService.Metadata(preset,"oauth2",preset,true,true,false))
                logins.configure(actor,preset,ProviderLoginService.Settings(config=pg.mapper.valueToTree(cfg),clientSecret=idp.secret,jitProvision=true))
            }
        }

        fun begin(preset: String, invite: String? = null): Pair<AuthorizationCallbackInput,Cookie> {
            val result = web.start(WebAudience.PORTAL,"oauth2",MockHttpServletRequest(),AuthorizationStartInput(preset,REDIRECT,invite))
            val uri = URI.create(result.body!!.getValue("authorizationUrl"))
            val fields = form(uri.rawQuery)
            assertEquals("S256", fields["code_challenge_method"])
            assertEquals("local-app", fields["client_id"])
            if (preset == "github") assertEquals("read:user user:email", fields["scope"])
            assertFalse(uri.toString().contains(idp.secret))
            val code = UUID.randomUUID().toString()
            idp.challenges[code] = fields.getValue("code_challenge")
            val cookie = result.headers.getFirst("Set-Cookie")!!
            assertTrue(cookie.contains("HttpOnly") && cookie.contains("Secure") && cookie.contains("SameSite=Lax"))
            return AuthorizationCallbackInput(preset, fields.getValue("state"), code) to
                Cookie(cookie.substringBefore('='), cookie.substringAfter('=').substringBefore(';'))
        }

        fun finish(callback: Pair<AuthorizationCallbackInput,Cookie>): UUID {
            val request = MockHttpServletRequest().apply { method = "POST"; setCookies(callback.second) }
            val result = web.callback(WebAudience.PORTAL, "oauth2", request, callback.first)
            assertEquals("no-store",result.headers.cacheControl)
            return accounts.lookup(WebAudience.PORTAL, credentialDigest(result.body!!["sessionToken"] as String)).userId
        }

        fun invite() = pg.db.queryForObject("SELECT code FROM referral_profile WHERE user_id=?", String::class.java,actor.userId)!!
    }

    @Test fun `both verified social callbacks create one personal prepaid wallet and keep the original invitation`() {
        PostgresFixture.open().use { pg ->
            Idp(temp).use { idp ->
                val f = Flow(pg,idp)
                for (preset in listOf("github","linuxdo")) verifySignup(f,preset)
                assertEquals(4, idp.exchanges.get())
                assertTrue(f.logins.discover("admin").isEmpty())
                assertEquals(setOf("github","linuxdo"),f.logins.discover("portal").map { it["preset"] }.toSet())
                f.pg.tx.executeWithoutResult {
                    f.logins.configure(f.actor,"github",ProviderLoginService.Settings(clearClientSecret=true))
                }
                assertEquals("none", f.logins.describe(f.actor,"github")["credentialMode"])
                assertEquals(listOf("linuxdo"), f.logins.discover("portal").map { it["preset"] })
                denied(401) { f.logins.active("github","portal","oauth2") }
            }
        }
    }

    private fun verifySignup(f: Flow,preset: String) {
        f.configure(preset)
        denied(400) { f.providers.save(f.actor,preset,IdentityProviderService.Metadata(adminEnabled=true)) }
        val description = f.logins.describe(f.actor,preset)
        assertEquals("managed",description["credentialMode"])
        assertEquals(CredentialKeyring.mask(f.idp.secret),description["clientSecretMask"])
        assertFalse(description.toString().contains(f.idp.secret))
        val start = f.begin(preset,f.invite())
        denied(401) { f.web.callback(WebAudience.PORTAL,"oauth2",MockHttpServletRequest(),start.first) }
        val user = f.finish(start)
        denied(401) { f.finish(start) }
        f.idp.login = "github-renamed"
        assertEquals(user,f.finish(f.begin(preset,"other-code")))
        val row = f.pg.db.queryForMap("""SELECT u.email,e.external_subject,t.billing_mode,m.team_admin,w.currency,r.inviter_id
            FROM account_user u JOIN external_identity e ON e.user_id=u.id JOIN referral_profile r ON r.user_id=u.id
            JOIN account_team t ON t.id=r.personal_team_id JOIN account_member m ON m.team_id=t.id AND m.user_id=u.id
            JOIN billing_wallet w ON w.team_id=t.id WHERE u.id=?""",user)
        assertEquals(if (preset=="github") "real@example.org" else "",row["email"])
        assertEquals(if (preset=="github") f.idp.githubId.toString() else f.idp.linuxId.toString(),row["external_subject"])
        assertEquals(listOf("PREPAID",true,"CNY",f.actor.userId),listOf(row["billing_mode"],row["team_admin"],row["currency"],row["inviter_id"]))
        assertEquals(1, f.pg.db.queryForObject("SELECT count(*) FROM account_member WHERE user_id=?",Int::class.java,user))
        assertEquals(true, f.pg.db.queryForObject("""SELECT v.snapshot->>'name'=t.name AND v.snapshot->>'billingMode'='PREPAID'
            AND v.org_path='/' FROM referral_profile r JOIN account_team t ON t.id=r.personal_team_id
            JOIN account_team_version v ON v.team_id=t.id WHERE r.user_id=?""", Boolean::class.java, user))
        denied(401) { f.logins.active(preset,"admin","oauth2") }
        assertFalse(f.pg.db.queryForList("SELECT row_to_json(p)::text FROM external_identity_provider p",String::class.java).any { it!!.contains(f.idp.secret) })
    }

    @Test fun `bad invitations roll back signup and Linux DO enforces account state and trust before binding`() {
        PostgresFixture.open().use { pg ->
            Idp(temp).use { idp ->
                val f = Flow(pg,idp)
                f.configure("linuxdo")
                f.configure("github")
                val versions = pg.db.queryForObject("SELECT count(*) FROM account_team_version", Int::class.java)
                denied(400) { f.finish(f.begin("linuxdo","no-such-inviter")) }
                idp.active=false
                denied(403) { f.finish(f.begin("linuxdo")) }
                idp.active=true
                idp.silenced=true
                denied(403) { f.finish(f.begin("linuxdo")) }
                idp.silenced=false
                idp.trust=1
                denied(403) { f.finish(f.begin("linuxdo")) }
                assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM external_identity",Int::class.java))
                assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM account_session",Int::class.java))
                assertEquals(versions, pg.db.queryForObject("SELECT count(*) FROM account_team_version", Int::class.java))
                idp.verified=false
                val github = f.finish(f.begin("github"))
                assertEquals("",pg.db.queryForObject("SELECT email FROM account_user WHERE id=?",String::class.java,github))
            }
        }
    }

    companion object {
        private const val REDIRECT = "https://portal.example.org/auth/return"
        private fun form(raw: String) = raw.split('&').associate {
            URLDecoder.decode(it.substringBefore('='),UTF_8) to URLDecoder.decode(it.substringAfter('='),UTF_8)
        }
        private fun denied(status: Int, operation: () -> Unit) {
            val error = assertThrows(ResponseStatusException::class.java,operation)
            assertEquals(status,error.statusCode.value())
        }
    }
}
