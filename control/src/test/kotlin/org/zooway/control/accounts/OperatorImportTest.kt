package org.zooway.control.accounts

import org.zooway.common.i18n.UiLanguage
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.idp.IdentityProviderService
import org.zooway.control.accounts.management.AccountImportInput
import org.zooway.control.accounts.management.ImportedRow
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.server.ResponseStatusException

internal class OperatorImportTest {
    private class Fixture(val pg: PostgresFixture) {
        val fixture = AccountFixture(pg.db, pg.tx)
        val credentials = fixture.credentials(MockEnvironment().withProperty("control.accounts.admin-token", UUID.randomUUID().toString())
            .withProperty("control.accounts.service-token", UUID.randomUUID().toString()))
        val accounts = fixture.operatorAccounts
        val providers = fixture.providers
        val importer = fixture.operatorImport
        val actor: OperatorIdentity
        val parser = AccountImportInput(pg.mapper)
        init {
            val id = pg.db.queryForObject("SELECT user_id FROM operator_system_state", UUID::class.java)!!
            pg.db.update("UPDATE operator_account SET must_change_password=false,password_hash='installed' WHERE user_id=?",id)
            actor = OperatorIdentity(id,"admin",setOf("security"),1)
            pg.tx.executeWithoutResult { fixture.providerService.save(actor,"staff",IdentityProviderService.Metadata("Staff","oidc",portalEnabled=true,adminEnabled=true)) }
        }

        fun rows(vararg items: Map<String,Any>) = parser.read(MockHttpServletRequest().apply {
            contentType = "application/json"
            setContent(pg.mapper.writeValueAsBytes(items.toList()))
        })

        fun sso(login: String, subject: String): Map<String,Any> = mapOf("login" to login,"permissions" to listOf("security"),
            "localPasswordEnabled" to false,"providerId" to "staff","externalSubject" to subject,"adminLoginApproved" to true)
        fun local(login: String): Map<String,Any> = mapOf("login" to login,"permissions" to listOf("audit"),
            "password" to "initial-operator-password","portalPassword" to "separate-portal-password")
        fun count(sql: String, vararg args: Any) = pg.db.queryForObject(sql,Int::class.java,*args)!!
    }

    @Test fun `identity source search finds names and IDs beyond the first hundred without returning credentials`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            pg.db.update("""INSERT INTO external_identity_provider(id,name,kind,portal_enabled)
                SELECT 'source-'||n,'Office '||n,'oidc',true FROM generate_series(100,200) n""")
            val service = f.fixture.providerService
            val firstPage = service.list(f.actor, 1, 100)
            assertEquals(102L, firstPage["total"])
            assertFalse((firstPage["items"] as List<*>).any { (it as Map<*, *>)["id"] == "source-200" })
            for (term in listOf(" OFFiCE 200 ", "SOURCE-200")) {
                val result = service.list(f.actor, 1, 100, term)
                assertEquals(1L, result["total"])
                val match = (result["items"] as List<*>).single() as Map<*, *>
                assertEquals("source-200", match["id"])
                assertEquals(setOf("id","name","kind","preset","enabled","portalEnabled","adminEnabled"), match.keys)
            }
            assertEquals(0L, service.list(f.actor, 1, 100, "%")["total"])
        }
    }

    @Test fun `SSO-only preview and concurrent repeat issue one diagnostic credential and cannot replace the last local admin`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val input = f.rows(f.sso("auditor","stable:01"))
            assertTrue(f.importer.apply(f.actor,input,true).items.single().changed)
            assertEquals(0,f.count("SELECT count(*) FROM external_identity"))
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='auditor'"))
            val go = CountDownLatch(1)
            val pairs = Executors.newFixedThreadPool(2).use { threads ->
                val jobs = (1..2).map { threads.submit<ImportedRow> {
                    check(go.await(10,TimeUnit.SECONDS))
                    f.importer.apply(f.actor,input,false).items.single()
                } }
                go.countDown()
                jobs.map { it.get(20,TimeUnit.SECONDS) }
            }
            assertEquals(1,pairs.count { it.changed })
            val owner = pairs.first().id
            assertEquals(owner,pairs.last().id)
            assertEquals(owner,f.providers.binding("staff","stable:01")?.user)
            assertEquals(true,f.providers.binding("staff","stable:01")?.approved)
            assertEquals(1,f.count("""SELECT count(*) FROM operator_account o JOIN account_user u ON u.id=o.user_id
                WHERE o.user_id=? AND NOT o.local_password_enabled AND NOT o.must_change_password AND o.password_hash=''
                AND NOT u.local_password_enabled AND u.password_hash=''""",owner))
            assertEquals(1,f.count("""SELECT count(*) FROM account_api_key k JOIN account_member m USING(user_id,team_id)
                WHERE k.user_id=? AND k.diagnostic AND NOT k.deleted AND NOT m.portal_access AND NOT m.deleted""",owner))
            assertEquals(401,assertThrows(ResponseStatusException::class.java) { f.credentials.loginOperator("auditor","irrelevant-password") }.statusCode.value())
            assertEquals(409,assertThrows(ResponseStatusException::class.java) {
                pg.tx.executeWithoutResult { f.accounts.status(f.actor.userId,false) }
            }.statusCode.value())
        }
    }

    @Test fun `an identical import committed just after the operator lookup is a replay`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val input = f.rows(f.sso("auditor","stable:01"))
            var created: ImportedRow? = null
            // Commit through the real importer between the other request's first lookup and its write transaction.
            val db = object : JdbcTemplate(checkNotNull(pg.db.dataSource)) {
                override fun <T> query(sql: String, rowMapper: RowMapper<T>, vararg args: Any?): List<T> {
                    val rows = super.query(sql,rowMapper,*args)
                    if (created == null && "auditor" in args) {
                        assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
                        assertTrue(rows.isEmpty())
                        created = f.importer.apply(f.actor,input,false).items.single()
                    }
                    return rows
                }
            }
            val replay = AccountFixture(db,pg.tx).operatorImport.apply(f.actor,input,false).items.single()
            val first = checkNotNull(created)
            assertTrue(first.changed)
            assertFalse(replay.changed)
            assertEquals(first.id,replay.id)
            assertEquals(first.id,f.providers.binding("staff","stable:01")?.user)
            assertEquals(1,f.count("SELECT count(*) FROM operator_account WHERE login='auditor'"))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE user_id=? AND diagnostic AND NOT deleted",first.id))
        }
    }

    @Test fun `explicit owners prevent implicit portal takeover and only security may approve the original subject`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val owner = UUID.randomUUID()
            val another = UUID.randomUUID()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'portal',''),(?,'other','')",owner,another)
            pg.tx.executeWithoutResult { f.fixture.bindings.bindPortal("staff","stable","portal-display",owner) }
            val request = f.sso("portal","stable")
            assertEquals(409,assertThrows(ResponseStatusException::class.java) {
                f.importer.apply(f.actor,f.rows(request),false)
            }.statusCode.value())
            val explicit = request + ("userId" to owner.toString())
            val accountsOnly = OperatorIdentity(f.actor.userId,"admin",setOf("accounts"),1)
            assertEquals(403,assertThrows(ResponseStatusException::class.java) {
                f.importer.apply(accountsOnly,f.rows(explicit),false)
            }.statusCode.value())
            assertFalse(f.providers.binding("staff","stable")!!.approved)
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(explicit - "adminLoginApproved"),false) }
            assertTrue(f.importer.apply(f.actor,f.rows(explicit),false).items.single().changed)
            pg.tx.executeWithoutResult { f.fixture.bindings.bindPortal("staff","stable","untrusted",owner) }
            val finalBinding = f.providers.binding("staff","stable")!!
            assertEquals("portal-display",finalBinding.username)
            assertTrue(finalBinding.approved)
            assertThrows(ResponseStatusException::class.java) { f.fixture.bindings.bindPortal("staff","stable","",another) }
            val other = f.sso("other","stable") + ("userId" to another.toString())
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(other),false) }
            assertThrows(ResponseStatusException::class.java) {
                f.importer.apply(f.actor,f.rows(explicit + ("externalSubject" to "different")),false)
            }
            assertEquals(0,f.count("SELECT count(*) FROM operator_account WHERE user_id=?",another))
            assertEquals(1,f.count("SELECT count(*) FROM external_identity WHERE user_id=? AND NOT deleted",owner))
            assertFalse(f.importer.apply(f.actor,f.rows(request),false).items.single().changed)
        }
    }

    @Test fun `local credentials remain separate and a later invalid source rolls back the whole batch`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val row = f.local("member")
            val wrong = f.sso("invalid","missing") + ("providerId" to "absent")
            val exception = assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(row,wrong),false) }
            assertTrue(exception.reason!!.startsWith("第 1 行："))
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='member'"))
            val english = UiLanguage.EN.inContext {
                assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(row,wrong),false) }
            }
            assertEquals(exception.statusCode, english.statusCode)
            assertTrue(english.reason!!.startsWith("Row 1: "))
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='member'"))
            val equal = row + ("portalPassword" to row.getValue("password"))
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(equal),false) }
            val user = UUID.randomUUID()
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'preexisting',?)",user,
                f.fixture.passwords.hashPassword("initial-operator-password"))
            val link = (row - "portalPassword") + ("userId" to user.toString())
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(link),false) }
            val id = f.importer.apply(f.actor,f.rows(row),false).items.single().id
            assertNotNull(f.credentials.login("member","separate-portal-password"))
            assertNull(f.credentials.loginOperator("member","initial-operator-password"))
            assertThrows(ResponseStatusException::class.java) { f.credentials.login("member","initial-operator-password") }
            assertThrows(ResponseStatusException::class.java) { f.credentials.loginOperator("member","separate-portal-password") }
            assertFalse(f.importer.apply(f.actor,f.rows(row + ("password" to "replace-me-at-replay")),false).items.single().changed)
            assertNull(f.credentials.loginOperator("member","initial-operator-password"))
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(row + ("permissions" to listOf("security"))),false) }
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE user_id=? AND diagnostic AND NOT deleted",id))
            val management = f.fixture.operatorQuery
            val page = management.operators(2,1)
            assertEquals(2L,page["total"])
            val item = (page["items"] as List<*>).single() as Map<*,*>
            assertEquals("member",item["login"])
            assertNotNull(item["diagnosticKeyId"])
            assertEquals(listOf("audit"),(item["permissions"] as Array<*>).toList())
            assertEquals(2,management.operators().size)
        }
    }

    @Test fun `preview validates both passwords without encoding and still checks an existing portal credential`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val user = UUID.randomUUID()
            val portal = "existing portal password"
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,'existing',?)",user,f.fixture.passwords.hashPassword(portal))
            val calls = mutableListOf<String>()
            val observer = object : BCryptPasswordEncoder(12) {
                override fun encodeNonNullPassword(rawPassword: String): String {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
                    calls += "encode"
                    return super.encodeNonNullPassword(rawPassword)
                }
                override fun matchesNonNull(rawPassword: String, encodedPassword: String): Boolean {
                    assertFalse(TransactionSynchronizationManager.isActualTransactionActive())
                    calls += "match"
                    return super.matchesNonNull(rawPassword,encodedPassword)
                }
            }
            ReflectionTestUtils.setField(f.fixture.passwords,"encoder",observer)
            val boundary = "密".repeat(24)
            val valid = f.local("imported") + mapOf("password" to boundary,"portalPassword" to "x".repeat(12))
            for (invalid in listOf("x".repeat(11), boundary + "a", "x".repeat(12) + '\u0000')) {
                for (field in listOf("password", "portalPassword")) {
                    assertEquals(400,assertThrows(ResponseStatusException::class.java) {
                        f.importer.apply(f.actor,f.rows(valid + (field to invalid)),true)
                    }.statusCode.value())
                }
                assertThrows(ResponseStatusException::class.java) { f.fixture.passwords.importPassword(invalid,false) }
            }
            assertThrows(ResponseStatusException::class.java) {
                f.importer.apply(f.actor,f.rows(valid + ("portalPassword" to boundary)),true)
            }
            assertTrue(f.importer.apply(f.actor,f.rows(valid),true).items.single().changed)
            assertFalse(f.fixture.passwords.importPassword(boundary,true).startsWith("\$2"))
            assertTrue(calls.isEmpty())
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='imported'"))
            f.importer.apply(f.actor,f.rows(valid),false)
            assertEquals(listOf("encode","encode"),calls)
            val link = f.local("promoted") - "portalPassword" + ("userId" to user.toString())
            calls.clear()
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(link + ("password" to portal)),true) }
            assertTrue(f.importer.apply(f.actor,f.rows(link),true).items.single().changed)
            assertEquals(listOf("match","match"),calls)
            calls.clear()
            f.importer.apply(f.actor,f.rows(link),false)
            assertEquals(listOf("match","encode"),calls)
        }
    }

    @Test fun `registry accepts staging audiences independently of activation and rejects secrets immutable source changes and stale grants`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val stage = IdentityProviderService.Metadata("Development","ldap")
            pg.tx.executeWithoutResult { f.fixture.providerService.save(f.actor,"staged",stage) }
            assertThrows(ResponseStatusException::class.java) { f.providers.checkSource("staged",false) }
            pg.tx.executeWithoutResult { f.fixture.providerService.save(f.actor,"staged",IdentityProviderService.Metadata(portalEnabled=true)) }
            f.providers.checkSource("staged",false)
            assertThrows(ResponseStatusException::class.java) { f.providers.checkSource("staged",true) }
            assertThrows(ResponseStatusException::class.java) { f.fixture.providerService.save(f.actor,"staged",IdentityProviderService.Metadata(kind="oidc")) }
            assertThrows(ResponseStatusException::class.java) { f.fixture.providerService.save(f.actor,"another",IdentityProviderService.Metadata("Another","ldap","a".repeat(81))) }
            assertThrows(Exception::class.java) {
                pg.mapper.readValue("""{"name":"Development","kind":"ldap","config":{"password":"example"}}""",IdentityProviderService.Metadata::class.java)
            }
            val page = f.fixture.providerService.list(f.actor,1,1)
            assertEquals(2L,page["total"])
            assertEquals(1,(page["items"] as List<*>).size)
            pg.db.update("UPDATE operator_account SET permissions=ARRAY['accounts'] WHERE user_id=?",f.actor.userId)
            assertThrows(ResponseStatusException::class.java) { f.fixture.providerService.list(f.actor,1,1) }
            assertThrows(ResponseStatusException::class.java) { f.importer.apply(f.actor,f.rows(f.sso("new","stable")),false) }
        }
    }
}
