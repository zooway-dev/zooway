package org.zooway.control.directory

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.OperatorIdentity
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.directory.DirectoryChangesTest.Fixture
import org.zooway.control.directory.connector.CloudDirectoryConfig
import org.zooway.control.directory.connector.DirectoryHttpCall
import org.zooway.control.directory.connector.DirectoryHttpService
import org.zooway.control.directory.connector.cloudDirectoryConfig
import org.zooway.control.directory.sync.DirectoryImpact
import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode

internal class DirectoryPreviewTest {
    @Test fun `preview separates a transfer from loss of the last grant and binds the actual role and other grants`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val primary = f.source("hr")
            val backup = f.source("projects")
            val person = DirectoryPerson("worker","private-login","Private Name","user@example.test",groups=setOf("a","b"))
            val groups = listOf(DirectoryGroup("a","A"),DirectoryGroup("b","B"),DirectoryGroup("c","C"))
            val before = DirectorySnapshot(listOf(person),groups)
            f.run(primary) { f.changes.apply(primary,before) }
            f.run(backup) { f.changes.apply(backup,before.copy(users=listOf(person.copy(groups=setOf("a"))))) }
            val user = f.objects.byExternal(primary.id,"user","worker")!!.id
            val a = f.objects.byExternal(primary.id,"group","a")!!.id
            val b = f.objects.byExternal(primary.id,"group","b")!!.id
            val keep = f.key(user,a)
            val lose = f.key(user,b)
            val next = before.copy(users=listOf(person.copy(groups=setOf("c"))),
                groups=groups.take(2) + DirectoryGroup("c","Design","a"))
            val initial = f.changes.plan(primary,next)
            f.run(primary) { f.memberships.grant(a,user,"manual") }
            val manual = f.changes.plan(primary,next)
            assertNotEquals(initial.digest,manual.digest)
            f.run(primary) {
                f.memberships.grant(a,user,"manual",true)
                f.memberships.grant(b,user,"manual",true)
            }
            val preview = f.changes.plan(primary,next)
            assertNotEquals(manual.digest,preview.digest)
            val changes = preview.changes
            assertTrue(changes.any { it.kind == "department" && it.action == "move" && it.after == "a" })
            assertTrue(changes.any { it.kind == "department" && it.action == "rename" && it.after == "Design" })
            assertTrue(changes.any { it.kind == "person" && it.action == "transfer" && it.after == "c" })
            assertTrue(changes.any { it.action == "retained" && it.department == "a" && it.otherSources == listOf("directory","manual") })
            assertTrue(changes.any { it.kind == "admin" && it.action == "keep" && it.department == "a" })
            assertTrue(DirectoryImpact("admin","remove","worker","b") in changes)
            assertTrue(DirectoryImpact("grant","leave","worker","b") in changes)
            assertTrue(DirectoryImpact("grant","join","worker","c") in changes)
            assertFalse(changes.any { it.action == "disable" })
            val details = pg.mapper.writeValueAsString(changes)
            for (secret in listOf(person.username,person.displayName,person.email,"dir:")) assertFalse(secret in details)
            assertEquals(2,f.count("SELECT count(*) FROM account_api_key WHERE id IN (?,?) AND NOT deleted",keep,lose))
            val applied = f.confirmPreview(primary,next)
            assertEquals(preview.digest,applied.digest)
            assertEquals(1,f.count("SELECT count(*) FROM account_member WHERE team_id=? AND user_id=? AND team_admin AND NOT deleted",a,user))
            assertEquals(0,f.count("SELECT count(*) FROM account_member WHERE team_id=? AND user_id=? AND NOT deleted",b,user))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",keep))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND deleted",lose))
            assertTrue(f.changes.plan(primary,next).changes.isEmpty())
        }
    }

    @Test fun `missing authoritative user requires explicit review before the operator and all teams lose access`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val source = f.source("hr",true)
            val before = DirectorySnapshot(listOf(DirectoryPerson("worker","worker",groups=setOf("a"))),listOf(DirectoryGroup("a","A")))
            f.run(source) { f.changes.apply(source,before) }
            val user = f.objects.byExternal(source.id,"user","worker")!!.id
            val team = f.objects.byExternal(source.id,"group","a")!!.id
            val key = f.key(user,team)
            f.run(source) {
                f.memberships.grant(team,user,"manual")
                f.memberships.grant(team,user,"manual",true)
            }
            f.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
                VALUES (?,'worker','test',ARRAY['audit'],false)""",user)
            val next = before.copy(users=emptyList())
            val preview = f.changes.plan(source,next)
            assertTrue(preview.tripped)
            assertTrue(DirectoryImpact("person","disable","worker",review=true) in preview.changes)
            assertTrue(DirectoryImpact("admin","operatorDisabled","worker",review=true) in preview.changes)
            assertTrue(DirectoryImpact("admin","unavailable","worker","a",review=true) in preview.changes)
            assertFalse(preview.changes.any { it.action == "leave" })
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'",user))
            f.confirmPreview(source,next)
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'",user))
            assertEquals(1,f.count("SELECT count(*) FROM operator_account WHERE user_id=? AND NOT enabled",user))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND deleted",key))
        }
    }

    @Test fun `a standard apply preserves unverified memberships and a non-authoritative departure never disables an account`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val source = f.source("hr",kind="wecom")
            val person = DirectoryPerson("worker","employee",groups=setOf("a"))
            val before = DirectorySnapshot(listOf(person),listOf(DirectoryGroup("a","A")))
            f.run(source) { f.changes.apply(source,before) }
            val user = f.objects.byExternal(source.id,"user","worker")!!.id
            val team = f.objects.byExternal(source.id,"group","a")!!.id
            val key = f.key(user,team)
            val uncertain = before.copy(users=listOf(person.copy(groups=emptySet())),verifiedMembershipScopes=emptySet())
            val preview = f.changes.plan(source,uncertain)
            assertFalse(preview.tripped)
            assertTrue(DirectoryImpact("grant","leave","worker","a",review=true) in preview.changes)
            f.run(source) {
                f.changes.apply(source,uncertain,applyingPreview=true) { assertEquals(preview.digest,it.digest) }
            }
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            val inactive = before.copy(users=listOf(person.copy(active=false)))
            val change = f.changes.plan(source,inactive)
            assertTrue(DirectoryImpact("grant","leave","worker","a") in change.changes)
            assertFalse(change.changes.any { it.action == "disable" })
            f.run(source) { f.changes.apply(source,inactive) }
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND deleted",key))
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'",user))
        }
    }

    @Test fun `standard preview confirmation is fenced single use and cannot approve a contraction`(@TempDir dir: Path) {
        PostgresFixture.dml().use { pg ->
            val actor = OperatorIdentity(UUID.randomUUID(),"preview-admin",setOf("security"),1)
            pg.db.update("INSERT INTO account_user(id,login,password_hash) VALUES (?,?,'test')",actor.userId,actor.login)
            pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
                VALUES (?,?,'test',ARRAY['security'],false)""",actor.userId,actor.login)
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind,enabled) VALUES ('corp','Corp','oidc',true)")
            val components = DirectoryComponents(pg)
            val config = pg.mapper.createObjectNode().put("corpId","corp").put("agentId","33").put("rootDepartmentId","12")
            val source = DirectorySourceInput(kind="wecom",identityProviderId="corp",enabled=true,
                secretEnv="ZOOWAY_IDP_SECRET_WECHAT_DIR",config=config)
            pg.tx.executeWithoutResult { components.sources.save(actor,"hr",source) }
            var name = "Engineering"
            var access = listOf(12)
            VendorHttpsFixture(dir,"wecom",CloudDirectoryConfig("corp","12",agentId="33")) { exchange ->
                val department = mapOf("id" to 12,"parentid" to 1,"name" to name)
                val body = when (exchange.requestURI.path.substringAfter("/cgi-bin/")) {
                    "gettoken" -> mapOf("access_token" to "local")
                    "agent/get" -> mapOf("agentid" to 33,"close" to 0,"allow_partys" to mapOf("partyid" to access))
                    "department/simplelist" -> mapOf("department_id" to listOf(department))
                    "department/get" -> mapOf("department" to department)
                    "user/list" -> mapOf("userlist" to emptyList<Any>())
                    else -> error("Unexpected vendor call")
                }
                respond(exchange,body + ("errcode" to 0))
            }.use { fixture ->
                val runs = components.runs(LdapLoginClient(fixture.network.endpoints), DirectoryHttpService { src, page ->
                    DirectoryHttpCall(src.kind,cloudDirectoryConfig(src.kind,src.config),
                        fixture.secret,fixture.network,page,fixture.origin)
                })
                fun preview(): DirectoryConfirmation {
                    val row = runs.manual(actor,"hr",DirectoryRunRequest())
                    assertTrue((row["details"] as JsonNode).path("changes").isArray)
                    return DirectoryConfirmation(row["runId"] as UUID,row["configVersion"] as Long,row["diffDigest"] as String)
                }
                fun apply(proof: DirectoryConfirmation) =
                    runs.manual(actor,"hr",DirectoryRunRequest(false,expectedPreview=proof))
                val first = preview()
                assertNull(components.objects.byExternal("hr","group","12"))
                name = "Different"
                assertEquals(409,assertThrows(ResponseStatusException::class.java) { apply(first) }.statusCode.value())
                name = "Engineering"
                assertEquals("succeeded",apply(first)["status"])
                assertEquals(409,assertThrows(ResponseStatusException::class.java) { apply(first) }.statusCode.value())
                access = emptyList()
                name = "Business"
                val second = preview()
                assertEquals(409,assertThrows(ResponseStatusException::class.java) { apply(second) }.statusCode.value())
                assertEquals("Engineering",components.objects.byExternal("hr","group","12")!!.group().name)
                assertEquals("succeeded",runs.manual(actor,"hr",DirectoryRunRequest(false,second))["status"])
            }
        }
    }
}
