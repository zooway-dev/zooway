package org.zooway.control.accounts

import org.zooway.control.PostgresFixture
import org.zooway.control.directory.DirectoryComponents
import org.zooway.control.directory.DirectorySourceInput
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.IdentityProviderService
import org.zooway.control.accounts.idp.ProviderLoginService
import org.zooway.control.accounts.idp.loginProvider
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException

internal class CorporateProviderSettingsTest {
    private val portal = mapOf("portalRedirectUris" to listOf("https://portal.example.test/login/return"))
    private val admin = mapOf("adminRedirectUris" to listOf("https://ops.example.test/login/return"))

    @Test fun `only a configured preset with the requested audience callback is advertised and usable`() = withProviders { f ->
        f.register("suite","feishu")
        f.register("work","wecom")
        f.register("company","dingtalk")
        assertTrue(f.logins.discover("portal").isEmpty())
        f.configure("suite",portal + mapOf("appId" to "app-f","tenantKey" to "tenant-1"))
        f.configure("work",admin + mapOf("corpId" to "corp-w","agentId" to "15"))
        f.configure("company",portal + admin + mapOf("appId" to "app-d","corpId" to "corp-d"))

        val visible = f.logins.discover("portal")
        assertEquals(setOf("suite","company"),visible.map { it["id"] }.toSet())
        assertTrue(visible.all { it.keys == setOf("id","name","kind","preset") })
        assertEquals(setOf("dingtalk","wecom"),f.logins.discover("admin").map { it["preset"] }.toSet())
        assertEquals("feishu",f.logins.describe(f.actor,"suite")["preset"])
        assertEquals("wecom",f.logins.active("work","admin","oauth2").preset)
        denied(401) { f.logins.active("work","portal","oauth2") }
        denied(401) { f.logins.active("absent","portal","oauth2") }
        denied(401) { f.logins.active("suite","admin","oauth2") }
        denied(400) { f.register("unregistered","generic") }
        denied(400) { f.register("missing","") }
        denied(409) { f.register("company","wecom") }
        // Previous releases allowed inert registrations without an OAuth2 implementation.
        f.pg.db.update("""INSERT INTO external_identity_provider(id,name,kind,preset,enabled,portal_enabled,secret_env,config)
            SELECT 'old','Old','oauth2','generic',true,true,secret_env,config FROM external_identity_provider WHERE id='suite'""")
        assertFalse(f.logins.discover("portal").any { it["id"] == "old" })
        denied(401) { f.logins.active("old","portal","oauth2") }
    }

    @Test fun `only fixed corporate settings and exact HTTPS callbacks can be persisted`() = withProviders { f ->
        f.register("d","dingtalk")
        val cfg = portal + mapOf("appId" to "corp-app")
        denied(400) { f.configure("d",cfg,secret="") }
        denied(400) { f.configure("d",cfg,secret="ZOOWAY_IDP_SECRET_SCIM_HR") }
        denied(400) { f.configure("d",mapOf("appId" to "corp-app")) }
        denied(400) { f.configure("d",cfg + mapOf("tokenEndpoint" to "https://example.test/token")) }
        denied(400) { f.configure("d",cfg + mapOf("appSecret" to "unaccepted")) }
        denied(400) { f.configure("d",cfg + mapOf("tenantKey" to "wrong-preset")) }
        for (uri in listOf("http://corp.test/cb","https://user@corp.test/cb","https://corp.test/cb?q=1",
                "https://corp.test/cb#frag","https://corp.test/*","/relative")) {
            denied(400) { f.configure("d",cfg + mapOf("portalRedirectUris" to listOf(uri))) }
        }
        assertTrue(f.pg.db.loginProvider("d")!!.config.isEmpty)
        f.configure("d",cfg)
        denied(409) { f.configure("d",mapOf("corpId" to "new-constraint")) }
        denied(409) { f.configure("d",mapOf("appId" to "other-app")) }
        val oldVersion = f.pg.db.loginProvider("d")!!.version
        f.configure("d",admin,secret="ZOOWAY_IDP_SECRET_ROTATED")
        assertTrue(f.pg.db.loginProvider("d")!!.version > oldVersion)
        assertTrue(f.logins.active("d","portal","oauth2").allows("admin"))
        f.register("f","feishu")
        f.configure("f",portal + mapOf("appId" to "f-app","tenantKey" to "tenant"))
        denied(409) { f.configure("f",mapOf("tenantKey" to "another-tenant")) }
        denied(400) { f.configure("f",mapOf("tenantKey" to "")) }
        f.configure("f",mapOf("tenantKey" to null))
        assertEquals("tenant",f.pg.db.loginProvider("f")!!.config.path("tenantKey").asString())
        f.register("w","wecom")
        denied(400) { f.configure("w",portal + mapOf("corpId" to "corp")) }
        denied(400) { f.configure("w",portal + mapOf("corpId" to "corp","agentId" to "0")) }
        f.configure("w",portal + mapOf("corpId" to "corp","agentId" to "12"))
        denied(409) { f.configure("w",mapOf("corpId" to "other-corp")) }
        f.configure("w",mapOf("agentId" to "13"))
        assertEquals("13",f.pg.db.loginProvider("w")!!.config.path("agentId").asString())
    }

    @Test fun `directory and login share a corporate subject namespace while OIDC retains its original bindings`() = withProviders { f ->
        for (preset in listOf("feishu","dingtalk","wecom")) {
            val app = if (preset == "wecom") mapOf("corpId" to "corp","agentId" to "17") else mapOf("appId" to "app")
            f.register(preset,preset)
            denied(400) { f.directory("premature",preset,preset,app) }
            f.configure(preset,portal + app)
            val dir = if (preset == "wecom") app + mapOf("agentId" to "21") else app
            f.directory("d-$preset",preset,preset,dir)
            val field = if (preset == "wecom") "corpId" else "appId"
            denied(400) { f.directory("foreign-$preset",preset,preset,dir + mapOf(field to "other")) }
        }
        denied(400) { f.directory("alias","dingtalk","feishu",mapOf("appId" to "app")) }
        f.register("legacy","",kind="oidc")
        f.directory("old-directory","dingtalk","legacy",mapOf("appId" to "app"))
        f.pg.db.update("""INSERT INTO external_identity(provider_id,external_subject,user_id)
            VALUES ('legacy','existing-subject',?)""",f.actor.userId)
        denied(409) { f.register("legacy","dingtalk") }
        assertEquals(f.actor.userId,f.providers.binding("legacy","existing-subject")?.user)
        assertEquals("oidc",f.pg.db.loginProvider("legacy")!!.kind)
        assertEquals(4,f.pg.db.queryForObject("SELECT count(*) FROM directory_sync_source",Int::class.java))
    }

    private fun denied(status: Int, block: () -> Unit) {
        val failure = assertThrows(ResponseStatusException::class.java, block)
        assertEquals(status, failure.statusCode.value())
        if (status == 401) assertEquals("当前企业登录方式不可用，请返回登录页重新选择或联系管理员。", failure.reason)
    }

    private fun withProviders(run: (Fixture) -> Unit) = PostgresFixture.dml().use { pg ->
        val network = IdentityNetworkClient(MockEnvironment())
        try { run(Fixture(pg,network)) } finally { network.close() }
    }

    private class Fixture(val pg: PostgresFixture, network: IdentityNetworkClient) {
        val actor = OperatorIdentity(UUID.randomUUID(),"identity-admin",setOf("security"),1)
        private val components = AccountFixture(pg.db, pg.tx)
        val providers = components.providers
        val logins = components.providerLogins(network)
        val directories = DirectoryComponents(pg).sources

        init {
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')",actor.userId,actor.login)
            pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
                VALUES (?,?,'test',ARRAY['security'],false)""",actor.userId,actor.login)
        }

        fun register(id: String, preset: String, kind: String = "oauth2") = pg.tx.executeWithoutResult {
            components.providerService.save(actor,id,IdentityProviderService.Metadata(id,kind,preset,true,true,true))
        }

        fun configure(id: String, config: Map<String,Any?>, secret: String = "ZOOWAY_IDP_SECRET_QR") =
            pg.tx.executeWithoutResult {
                logins.configure(actor,id,ProviderLoginService.Settings(secretEnv=secret,config=pg.mapper.valueToTree(config)))
            }

        fun directory(id: String, kind: String, provider: String, config: Map<String,String>) = pg.tx.executeWithoutResult {
            directories.save(actor,id,DirectorySourceInput(kind=kind,identityProviderId=provider,enabled=true,
                secretEnv="ZOOWAY_IDP_SECRET_DIRECTORY",config=pg.mapper.valueToTree(config)))
        }
    }
}
