package org.zooway.control.directory

import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchEntry
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchResult
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor
import com.unboundid.ldap.sdk.Attribute
import com.unboundid.ldap.sdk.Entry
import com.unboundid.ldap.sdk.LDAPResult
import com.unboundid.ldap.sdk.Modification
import com.unboundid.ldap.sdk.ModificationType
import com.unboundid.ldap.sdk.ResultCode
import com.unboundid.ldap.sdk.controls.SimplePagedResultsControl
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.LdapsFixture
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.IdentityNetworkClient
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.keys.KeyRequest
import org.zooway.control.accounts.keys.PortalKeyService
import org.zooway.control.accounts.ldapGuid
import org.zooway.control.accounts.management.directorySourceKey
import org.zooway.control.directory.connector.DirectoryHttpService
import org.zooway.control.directory.sync.DirectoryChangeService
import org.zooway.control.directory.sync.DirectoryRunFacade
import org.zooway.control.directory.sync.DirectorySourceService
import java.math.BigDecimal
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal class DirectoryLdapRunTest {
    private val base = "ou=staff,${LdapsFixture.BASE}"
    private val west = "ou=west,$base"
    private val east = "ou=east,$base"
    private val actor = OperatorIdentity(UUID.randomUUID(), "sync-admin", setOf("security"), 1)
    private val wire = object : InMemoryOperationInterceptor() {
        @Volatile var hidden = ""
        @Volatile var onPage: ((InMemoryInterceptedSearchResult, Int) -> Unit)? = null
        val count = AtomicInteger()
        override fun processSearchEntry(entry: InMemoryInterceptedSearchEntry) {
            if (entry.searchEntry.dn.equals(hidden,ignoreCase = true)) entry.setSearchEntry(null)
        }
        override fun processSearchResult(result: InMemoryInterceptedSearchResult) {
            if (result.request.getControl(SimplePagedResultsControl.PAGED_RESULTS_OID) == null) return
            val page = count.incrementAndGet()
            onPage?.invoke(result,page)
        }
    }
    private lateinit var pg: PostgresFixture
    private lateinit var ldap: LdapsFixture
    private lateinit var network: IdentityNetworkClient
    private lateinit var reader: LdapLoginClient
    private lateinit var components: DirectoryComponents
    private lateinit var sources: DirectorySourceService
    private lateinit var changes: DirectoryChangeService
    private lateinit var runs: DirectoryRunFacade
    private lateinit var keys: PortalKeyService

    @BeforeEach fun open(@TempDir dir: Path) {
        pg = PostgresFixture.dml()
        val password = UUID.randomUUID().toString()
        ldap = LdapsFixture(dir,password,UUID.randomUUID().toString(),interceptor = wire)
        val env = MockEnvironment().withProperty("ZOOWAY_IDP_ALLOWED_ORIGINS",ldap.url)
            .withProperty("ZOOWAY_IDP_PRIVATE_ADDRESSES","127.0.0.1,::1")
            .withProperty("control.accounts.admin-token",UUID.randomUUID().toString())
            .withProperty("control.accounts.service-token",UUID.randomUUID().toString())
        network = IdentityNetworkClient(env)
        reader = LdapLoginClient(network.endpoints,ldap.clientTls.socketFactory) { password }
        components = DirectoryComponents(pg)
        keys = components.accounts.portalKeys
        sources = components.sources
        changes = components.changes()
        runs = replica()
        val config = pg.mapper.createObjectNode().put("url",ldap.url).put("baseDn",base).put("bindDn",LdapsFixture.BIND_DN)
            .put("loginAttribute","sAMAccountName").put("subjectAttribute","objectGUID")
        pg.db.update("""INSERT INTO external_identity_provider(id,name,kind,enabled,portal_enabled,config)
            VALUES ('corp','Company','ldap',true,true,?::jsonb)""",config.toString())
        pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')",actor.userId,actor.login)
        pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
            VALUES (?,?,'test',ARRAY['security'],false)""",actor.userId,actor.login)
        createSource("staff",true)
        for ((name,dn) in listOf("staff" to base,"west" to west,"east" to east)) {
            ldap.directory.add(Entry(dn,Attribute("objectClass","top","organizationalUnit"),
                Attribute("ou",name),Attribute("objectGUID",ldapGuid(UUID.randomUUID()))))
        }
    }

    @AfterEach fun close() {
        if (::network.isInitialized) network.close()
        if (::ldap.isInitialized) ldap.close()
        if (::pg.isInitialized) pg.close()
    }

    private fun replica() = components.runs(reader, DirectoryHttpService(network), changes)

    private fun createSource(id: String, authoritative: Boolean) = pg.tx.executeWithoutResult {
        sources.save(actor,id,DirectorySourceInput(kind="ldap",identityProviderId="corp",authoritativeForDisable=authoritative,
            enabled=true,maxDisableRatio=BigDecimal.ONE,maxDisableMinCount=20,config=pg.mapper.createObjectNode().put("pageSize",2)))
    }

    private fun person(name: String, teamDn: String = west): UUID {
        val guid = UUID.randomUUID()
        ldap.directory.add(Entry("cn=$name,$teamDn",Attribute("objectClass","top","person","user"),Attribute("cn",name),
            Attribute("objectGUID",ldapGuid(guid)),Attribute("sAMAccountName",name),Attribute("userAccountControl","512"),
            Attribute("mail","$name@example.test"),Attribute("displayName",name)))
        return guid
    }

    private fun run(id: String = "staff", preview: Boolean = false, approval: DirectoryConfirmation? = null) =
        runs.manual(actor,id,DirectoryRunRequest(preview,approval))

    private fun key(user: UUID, team: UUID) = pg.tx.execute { keys.issue(user,KeyRequest(team,"staff key")).id }
    private fun teamId(name: String) = pg.db.queryForObject("SELECT id FROM account_team WHERE name=? AND NOT deleted",UUID::class.java,name)!!
    private fun userId(name: String) = pg.db.queryForObject("SELECT id FROM account_user WHERE login=? AND NOT deleted",UUID::class.java,name)!!
    private fun status(user: UUID) = pg.db.queryForObject("SELECT status FROM account_user WHERE id=?",String::class.java,user)
    private fun revoked(key: UUID) = pg.db.queryForObject("SELECT deleted FROM account_api_key WHERE id=?",Boolean::class.java,key)!!
    private fun count(sql: String, vararg args: Any) = pg.db.queryForObject(sql,Int::class.java,*args)!!
    private fun approval(run: Map<String,Any?>) = DirectoryConfirmation(run.getValue("runId") as UUID,
        run.getValue("configVersion") as Long,run.getValue("diffDigest") as String)

    @Test fun `paged AD run revokes confirmed disabled accounts and transfers only its own team grant`() {
        for (name in listOf("mover","leaver","stays","another")) person(name)
        assertEquals("succeeded",run()["status"])
        assertEquals(4,wire.count.get())
        assertEquals(4,count("SELECT count(*) FROM external_identity WHERE provider_id='corp' AND NOT deleted"))
        createSource("partner",false)
        assertEquals("succeeded",run("partner")["status"])
        val mover = userId("mover")
        val leaver = userId("leaver")
        val old = teamId("west")
        val next = teamId("east")
        val memberships = components.accounts.memberships
        pg.tx.executeWithoutResult {
            memberships.grant(old,mover,"manual")
            memberships.grant(old,mover,"manual",true)
        }
        val movingKey = key(mover,old)
        val revokedKey = key(leaver,old)
        ldap.directory.modify("cn=leaver,$west",Modification(ModificationType.REPLACE,"userAccountControl","514"))
        ldap.directory.modifyDN("cn=mover,$west","cn=mover",true,east)
        val done = run()
        assertEquals("succeeded",done["status"])
        assertEquals(1,(done.getValue("stats") as JsonNode).path("explicitDisabled").intValue())
        assertEquals("disabled",status(leaver))
        assertTrue(revoked(revokedKey))
        assertFalse(revoked(movingKey))
        assertEquals(setOf("manual",directorySourceKey("partner")),pg.db.queryForList("""SELECT source_id FROM account_member_source
            WHERE user_id=? AND team_id=? AND NOT deleted""",String::class.java,mover,old).toSet())
        assertEquals(1,count("SELECT count(*) FROM account_member WHERE user_id=? AND team_id=? AND team_admin AND NOT deleted",mover,old))
        assertEquals(1,count("SELECT count(*) FROM account_member WHERE user_id=? AND team_id=? AND NOT team_admin AND NOT deleted",mover,next))
    }

    @Test fun `hidden subject stays active and unchanged incomplete authority needs a matching one-use preview for departure`() {
        val subject = person("missing")
        person("other")
        person("visible")
        run()
        val local = userId("missing")
        val key = key(local,teamId("west"))
        wire.hidden = "cn=missing,$west"
        val unconfirmed = run()
        val details = (unconfirmed.getValue("details") as JsonNode).path("missing_candidates")
        assertEquals(listOf(subject.toString()),details.values().map { it.path("subject").asString() })
        assertEquals("active",status(local))
        assertFalse(revoked(key))
        val candidate = approval(run(preview=true))
        wire.hidden = ""
        val drift = assertThrows(ResponseStatusException::class.java) { run(approval=candidate) }
        assertEquals(409,drift.statusCode.value())
        assertEquals("active",status(local))
        assertFalse(revoked(key))
        ldap.directory.delete("cn=missing,$west")
        val latest = approval(run(preview=true))
        assertEquals("succeeded",run(approval=latest)["status"])
        assertEquals("disabled",status(local))
        assertTrue(revoked(key))
        assertEquals(409,assertThrows(ResponseStatusException::class.java) { run(approval=latest) }.statusCode.value())
    }

    @Test fun `late page failure and a second Control taking the lease both leave all prior pages unapplied`() {
        repeat(5) { person("employee$it") }
        wire.onPage = { reply,n -> if (n == 2) reply.result = LDAPResult(reply.messageID,ResultCode.SUCCESS) }
        assertEquals(503,assertThrows(ResponseStatusException::class.java) { run() }.statusCode.value())
        assertNoApplication()
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        wire.count.set(0)
        wire.onPage = { _,n -> if (n == 2) {
            wire.onPage = null
            arrived.countDown()
            check(release.await(10,TimeUnit.SECONDS))
        } }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val stale = pool.submit<ResponseStatusException> { assertThrows(ResponseStatusException::class.java) { run() } }
            assertTrue(arrived.await(10,TimeUnit.SECONDS))
            val epoch = pg.db.queryForObject("SELECT lease_epoch FROM directory_sync_source WHERE id='staff'",Long::class.java)!!
            pg.db.update("UPDATE directory_sync_source SET lease_until='epoch' WHERE id='staff'")
            val second = pool.submit<Map<String,Any?>> { replica().manual(actor,"staff",DirectoryRunRequest(true)) }
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (System.nanoTime() < until && count("SELECT count(*) FROM directory_sync_source WHERE id='staff' AND lease_epoch>?",epoch) == 0)
                Thread.sleep(10)
            assertEquals(1,count("SELECT count(*) FROM directory_sync_source WHERE id='staff' AND lease_epoch>?",epoch))
            release.countDown()
            assertEquals(409,stale.get(10,TimeUnit.SECONDS).statusCode.value())
            assertEquals("succeeded",second.get(10,TimeUnit.SECONDS)["status"])
        } finally { release.countDown(); pool.shutdownNow() }
        assertNoApplication()
        assertEquals(2,count("SELECT count(*) FROM directory_sync_run WHERE source_id='staff' AND status='failed'"))
    }

    private fun assertNoApplication() {
        assertEquals(0,count("SELECT count(*) FROM directory_sync_object WHERE source_id='staff'"))
        assertEquals(0,count("SELECT count(*) FROM external_identity WHERE provider_id='corp'"))
        assertEquals(0,count("SELECT count(*) FROM account_user WHERE login LIKE 'employee%'"))
        assertEquals(0,count("SELECT count(*) FROM account_team WHERE name IN ('staff','west','east')"))
        assertEquals(0,count("SELECT count(*) FROM directory_sync_run WHERE source_id='staff' AND status='failed' AND jsonb_exists(details,'missing_candidates')"))
    }
}
