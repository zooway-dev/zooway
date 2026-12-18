package org.zooway.control.directory

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.idp.LdapLoginClient
import org.zooway.control.accounts.idp.loginProvider
import org.zooway.control.accounts.state.lockOperatorChanges
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.directory.connector.DingTalkDirectoryService
import org.zooway.control.directory.connector.DirectoryHttpService
import org.zooway.control.directory.connector.FeishuDirectoryService
import org.zooway.control.directory.connector.LdapDirectoryClient
import org.zooway.control.directory.connector.WeComDirectoryService
import org.zooway.control.directory.store.DirectoryHistoryQuery
import org.zooway.control.directory.store.DirectoryObjectQuery
import org.zooway.control.directory.store.DirectoryObjectRepo
import org.zooway.control.directory.store.DirectoryRunRepo
import org.zooway.control.directory.store.DirectorySourceQuery
import org.zooway.control.directory.store.DirectorySourceRepo
import org.zooway.control.directory.sync.DirectoryChangeService
import org.zooway.control.directory.sync.DirectoryDiff
import org.zooway.control.directory.sync.DirectoryHistoryManager
import org.zooway.control.directory.sync.DirectoryRunFacade
import org.zooway.control.directory.sync.DirectoryRunService
import org.zooway.control.directory.sync.DirectorySourceManager
import org.zooway.control.directory.sync.DirectorySourceService
import org.zooway.control.directory.sync.LdapDirectoryService
import org.zooway.control.directory.sync.MissingCandidate
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.web.server.ResponseStatusException

internal class DirectoryComponents(private val pg: PostgresFixture) {
    private val db = pg.db
    val accounts = AccountFixture(db, pg.tx)
    private val audit = accounts.audit
    private val history = DirectoryHistoryManager(DirectoryRunRepo(db), audit)
    private val repository = DirectorySourceRepo(db)
    private val query = DirectorySourceQuery(db)
    private val manager = DirectorySourceManager(pg.tx, repository, accounts.systemRepo, accounts.providerRepo)
    val objects = DirectoryObjectQuery(db, pg.mapper)
    val sources = DirectorySourceService(manager, repository, query, objects, accounts.providerRepo, history, audit)

    fun changes() = DirectoryChangeService(objects, DirectoryObjectRepo(db, pg.mapper), accounts.accounts,
        accounts.providers, accounts.bindings, accounts.lifecycleManager, accounts.operatorQuery,
        accounts.teamQuery, accounts.teamChanges, accounts.memberships, pg.mapper)

    fun runs(ldap: LdapLoginClient, http: DirectoryHttpService, changes: DirectoryChangeService = this.changes()) =
        DirectoryRunFacade(DirectoryRunService(manager, repository, query, accounts.providers, history), changes,
            LdapDirectoryService(ldap, LdapDirectoryClient(), accounts.providers), http,
            listOf(FeishuDirectoryService(), DingTalkDirectoryService(), WeComDirectoryService()),
            query, DirectoryHistoryQuery(db))
}

internal class DirectoryChangesTest {
    internal class Fixture(val pg: PostgresFixture) {
        val db = pg.db
        private val components = DirectoryComponents(pg)
        val objects = components.objects
        val memberships = components.accounts.memberships
        val changes = components.changes()

        init { db.update("INSERT INTO external_identity_provider(id,name,kind,enabled,portal_enabled) VALUES ('corp','Company','oidc',true,true)") }

        fun source(id: String, authoritative: Boolean = false, kind: String = "scim"): DirectorySource {
            db.update("INSERT INTO directory_sync_source(id,name,kind,identity_provider_id,enabled,authoritative_for_disable) VALUES (?,?,?,'corp',true,?)",
                id,id,kind,authoritative)
            return DirectorySource(id,kind,"corp",authoritative,true,1,"",pg.mapper.createObjectNode(),BigDecimal("0.20"),10)
        }

        fun <T: Any> run(source: DirectorySource, operation: () -> T): T = pg.tx.execute {
            db.queryForObject("SELECT id FROM directory_sync_source WHERE id=? FOR UPDATE",String::class.java,source.id)
            db.lockOperatorChanges()
            db.queryForObject("SELECT id FROM external_identity_provider WHERE id=? FOR SHARE",String::class.java,source.providerId)
            operation()
        }

        fun count(sql: String, vararg args: Any) = db.queryForObject(sql,Int::class.java,*args)!!

        fun confirmPreview(source: DirectorySource, snapshot: DirectorySnapshot): DirectoryDiff {
            val history = DirectoryHistoryManager(DirectoryRunRepo(db),OperatorAuditRepo(db))
            val approval = run(source) {
                val key = history.begin(source,"dry_run","snapshot")
                val diff = changes.plan(source,snapshot)
                history.finish(key,if (diff.tripped) "tripped_guardrail" else "succeeded",200,diff.stats,diff.digest)
                DirectoryConfirmation(key.id,source.version,diff.digest)
            }
            return run(source) {
                val key = history.begin(source,"manual","snapshot")
                val diff = changes.apply(source,snapshot,true) { history.confirm(source,approval,it.digest,key.id) }
                history.finish(key,"succeeded",200,diff.stats,diff.digest)
                diff
            }
        }

        fun key(user: UUID,team: UUID): UUID {
            val key = UUID.randomUUID()
            db.update("INSERT INTO account_api_key(id,digest,name,user_id,team_id) VALUES (?,?,'directory fixture',?,?)",
                key,credentialDigest(key.toString()),user,team)
            db.update("INSERT INTO account_affinity(key_id,model,api,endpoint,revision) VALUES (?,'x','fixture','x',1)",key)
            return key
        }
    }

    @Test fun `provisioning before SSO and a second source's initial inactive push cannot open login or disable another account`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val original = f.source("directory")
            val incoming = f.source("change",true)
            f.db.update("UPDATE external_identity_provider SET portal_enabled=false WHERE id='corp'")
            val employee = DirectoryPerson("stable","person")
            val id = f.run(original) { f.changes.upsertUser(original,employee) }
            assertFalse(f.db.loginProvider("corp")!!.allows("portal"))
            assertEquals(1,f.count("SELECT count(*) FROM external_identity WHERE user_id=? AND NOT admin_login_approved",id))
            val error = assertThrows(ResponseStatusException::class.java) {
                f.run(incoming) { f.changes.upsertUser(incoming,employee.copy(active=false)) }
            }
            assertEquals(409,error.statusCode.value())
            assertNull(f.objects.get(incoming.id,"user",id))
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'",id))
        }
    }

    @Test fun `two sources share stable identity and team but transfers only remove their own grants`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.source("directory-a")
            val b = f.source("directory-b")
            val west = DirectoryGroup("dept-w","West")
            val east = DirectoryGroup("dept-e","East")
            val person = DirectoryPerson("employee","employee",groups=setOf(west.externalId))
            val snapshot = DirectorySnapshot(listOf(person),listOf(west,east))
            f.run(a) { f.changes.apply(a,snapshot) }
            f.run(b) { f.changes.apply(b,snapshot) }
            val user = f.objects.byExternal(a.id,"user",person.subject)!!.id
            val team = f.objects.byExternal(a.id,"group",west.externalId)!!.id
            assertEquals(user,f.objects.byExternal(b.id,"user",person.subject)!!.id)
            assertEquals(team,f.objects.byExternal(b.id,"group",west.externalId)!!.id)
            val key = f.key(user,team)
            f.run(a) { f.changes.upsertUser(a,person.copy(groups=setOf(east.externalId))) }
            assertEquals(1,f.count("SELECT count(*) FROM account_member_source WHERE user_id=? AND team_id=? AND NOT deleted",user,team))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            f.run(b) { f.memberships.grant(team,user,"manual"); f.memberships.grant(team,user,"manual",true) }
            f.run(b) { f.changes.deleteUser(b,person.subject) }
            assertEquals(1,f.count("SELECT count(*) FROM account_member WHERE team_id=? AND user_id=? AND team_admin AND NOT deleted",team,user))
            assertEquals(1,f.count("SELECT count(*) FROM account_member_source WHERE team_id=? AND user_id=? AND source_id='manual' AND NOT deleted",team,user))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'",user))
            assertNull(f.objects.get(b.id,"user",user))
            assertNotNull(f.objects.get(a.id,"user",user))
        }
    }

    @Test fun `shared department renames and moves converge while stale reports and competing values cannot undo them`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val a = f.source("directory-a")
            val b = f.source("directory-b")
            val regions = listOf("west","east","south").map { DirectoryGroup(it,it) }
            val old = DirectoryGroup("dept","Product","west")
            val child = DirectoryGroup("child","Child","dept")
            val person = DirectoryPerson("member","member")
            val first = DirectorySnapshot(listOf(person),regions + listOf(old,child))
            f.run(a) { f.changes.apply(a,first) }
            f.run(b) { f.changes.apply(b,first) }
            val team = f.objects.byExternal(a.id,"group","dept")!!.id
            val east = f.objects.byExternal(a.id,"group","east")!!.id
            val renamed = old.copy(name="Platform")
            f.run(a) { f.changes.upsertGroup(a,renamed) }
            f.run(b) {
                f.changes.upsertGroup(b,old,managesParent=false)
                f.changes.groupMembers(b,"dept",setOf(person.subject))
            }
            assertEquals(1,f.count("SELECT count(*) FROM account_team WHERE id=? AND name='Platform'",team))
            val different = assertThrows(ResponseStatusException::class.java) {
                f.run(b) { f.changes.upsertGroup(b,old.copy(name="Conflicting")) }
            }
            assertEquals(409,different.statusCode.value())
            assertEquals(old,f.objects.byExternal(b.id,"group","dept")!!.group())
            f.run(b) { f.changes.upsertGroup(b,old.copy(parentId="east")) }
            val parentConflict = assertThrows(ResponseStatusException::class.java) {
                f.run(a) { f.changes.upsertGroup(a,renamed.copy(parentId="south")) }
            }
            assertEquals(409,parentConflict.statusCode.value())
            val oldView = first.copy(groups=regions + listOf(renamed,child))
            f.run(a) { f.changes.apply(a,oldView) }
            val final = renamed.copy(parentId="east")
            for (source in listOf(a,b)) f.run(source) { f.changes.upsertGroup(source,final) }
            assertEquals(final,f.objects.byExternal(a.id,"group","dept")!!.group())
            assertEquals(final,f.objects.byExternal(b.id,"group","dept")!!.group())
            assertEquals(1,f.count("SELECT count(*) FROM account_team WHERE id=? AND name='Platform' AND parent_team_id=?",team,east))
            assertEquals("/$east/$team/",pg.db.queryForObject("SELECT org_path FROM account_team WHERE id=?",String::class.java,
                f.objects.byExternal(a.id,"group","child")!!.id))
            val flat = f.source("flat")
            val initialConflict = assertThrows(ResponseStatusException::class.java) {
                f.run(flat) { f.changes.upsertGroup(flat,DirectoryGroup("dept","Contradictory"),managesParent=false) }
            }
            assertEquals(409,initialConflict.statusCode.value())
            assertEquals(team,f.run(flat) { f.changes.upsertGroup(flat,DirectoryGroup("dept","Platform"),managesParent=false) })
            assertEquals(1,f.count("SELECT count(*) FROM account_team WHERE id=? AND parent_team_id=?",team,east))
            assertEquals(1,f.count("SELECT count(*) FROM billing_wallet WHERE team_id=? AND NOT deleted",team))
            val upstream = final.copy(name="Services",parentId="south")
            val next = first.copy(groups=regions + listOf(upstream,child))
            for (source in listOf(a,b)) f.run(source) { f.changes.apply(source,next) }
            val south = f.objects.byExternal(a.id,"group","south")!!.id
            assertEquals(1,f.count("SELECT count(*) FROM account_team WHERE id=? AND name='Services' AND parent_team_id=?",team,south))
            assertEquals(upstream,f.objects.byExternal(a.id,"group","dept")!!.group())
            assertEquals(upstream,f.objects.byExternal(b.id,"group","dept")!!.group())
            val west = f.objects.byExternal(a.id,"group","west")!!.id
            val childId = f.objects.byExternal(a.id,"group","child")!!.id
            // Conflicts, stale observations and the second source agreeing must not append extra history.
            assertEquals(listOf("Product" to "/$west/", "Platform" to "/$west/", "Platform" to "/$east/", "Services" to "/$south/"),
                pg.db.query("""SELECT snapshot->>'name',org_path FROM account_team_version
                    WHERE team_id=? ORDER BY effective_at,version_id""", { row,_ -> row.getString(1) to row.getString(2) }, team))
            assertEquals(listOf("/$west/$team/", "/$east/$team/", "/$south/$team/"), pg.db.queryForList(
                "SELECT org_path FROM account_team_version WHERE team_id=? ORDER BY effective_at,version_id", String::class.java, childId))
        }
    }

    @Test fun `restored account accepts only requested SCIM profile fields without restoring keys or changing operator details`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val authority = f.source("authority",true)
            val other = f.source("another-source")
            val original = DirectoryPerson("subject","employee","Original","original@example.org")
            val team = f.run(authority) { f.changes.upsertGroup(authority,DirectoryGroup("group","Group")) }
            val user = f.run(authority) { f.changes.upsertUser(authority,original.copy(groups=setOf("group"))) }
            f.run(other) { f.changes.upsertUser(other,original) }
            val oldKey = f.key(user,team)
            val inactive = original.copy(active=false)
            f.run(authority) { f.changes.upsertUser(authority,inactive.copy(displayName="At disable"),profileFields=setOf("displayName")) }
            f.run(authority) { f.changes.upsertUser(authority,inactive.copy(displayName="While disabled"),
                explicitDisable=false,profileFields=setOf("displayName")) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled' AND display_name='Original'",user))
            pg.db.update("UPDATE account_user SET status='active',disabled_reason='',disabled_at='epoch' WHERE id=?",user)
            f.run(other) { f.changes.upsertUser(other,original.copy(email="other@example.org"),explicitDisable=false,profileFields=setOf("email")) }
            f.run(authority) { f.changes.upsertUser(authority,inactive.copy(displayName="After restore"),
                explicitDisable=false,profileFields=setOf("displayName")) }
            assertEquals(1,f.count("""SELECT count(*) FROM account_user WHERE id=? AND status='active'
                AND email='other@example.org' AND display_name='After restore'""",user))
            val stored = f.objects.get(authority.id,"user",user)!!.person()
            assertFalse(stored.active)
            assertTrue(stored.groups.isEmpty())
            assertEquals("After restore",stored.displayName)
            assertEquals(0,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",oldKey))
            f.run(other) { f.changes.upsertUser(other,original.copy(displayName="Newer name"),explicitDisable=false,
                profileFields=setOf("displayName")) }
            f.run(authority) { f.changes.upsertUser(authority,stored.copy(email="restored@example.org"),explicitDisable=false,
                profileFields=setOf("email")) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active' AND email='restored@example.org' AND display_name='Newer name'",user))
            f.run(other) { f.changes.upsertUser(other,original.copy(active=false,displayName="Reassigned"),profileFields=setOf("displayName")) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active' AND display_name='Reassigned'",user))
            pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,local_password_enabled,permissions)
                VALUES (?,'operator-profile','',false,ARRAY['audit'])""",user)
            f.run(authority) { f.changes.upsertUser(authority,stored.copy(displayName="Attempted",email="attempt@example.org"),
                explicitDisable=false,profileFields=setOf("displayName","email")) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND email='restored@example.org' AND display_name='Reassigned'",user))
            f.run(authority) { f.changes.upsertUser(authority,stored,explicitDisable=true,profileFields=emptySet()) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'",user))
            assertEquals(0,f.count("SELECT count(*) FROM operator_account WHERE user_id=? AND enabled",user))
        }
    }

    @Test fun `a malformed stored membership aborts a run and preserves the team and issued key`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val s = f.source("staff",true)
            val team = f.run(s) { f.changes.upsertGroup(s,DirectoryGroup("west","West")) }
            val user = f.run(s) { f.changes.upsertUser(s,DirectoryPerson("employee","staffer",groups=setOf("west"))) }
            val key = f.key(user,team)
            f.db.update("""UPDATE directory_sync_object SET payload=jsonb_set(payload,'{groups}','[17]'::jsonb)
                WHERE source_id=? AND object_type='user' AND local_id=?""",s.id,user)
            val error = assertThrows(ResponseStatusException::class.java) {
                f.run(s) { f.changes.apply(s,DirectorySnapshot(emptyList(),listOf(DirectoryGroup("west","West"))),confirmMissing=true) }
            }
            assertEquals(409,error.statusCode.value())
            assertEquals(1,f.count("SELECT count(*) FROM account_member WHERE user_id=? AND team_id=? AND NOT deleted",user,team))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
        }
    }

    @Test fun `one missing person trips their small scope and new hires cannot dilute the confirmed denominator`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val source = f.source("authority",true)
            val group = DirectoryGroup("group","Staff")
            val missing = DirectoryPerson("special","special",groups=setOf("group"),scope="small")
            val people = (1..8).map { DirectoryPerson("normal-$it","normal-$it") }
            val first = DirectorySnapshot(people + missing,listOf(group),setOf("small","default"))
            f.run(source) { f.changes.apply(source,first) }
            val user = f.objects.byExternal(source.id,"user",missing.subject)!!.id
            val team = f.objects.byExternal(source.id,"group",group.externalId)!!.id
            val key = f.key(user,team)
            pg.db.update("INSERT INTO account_session(digest,user_id,expires_at) VALUES (?,?,now()+interval '1 hour')",credentialDigest("session"),user)
            val next = first.copy(users=people + (1..20).map { DirectoryPerson("new-$it","new-$it") })
            val preview = f.run(source) { f.changes.plan(source,next) }
            assertEquals(9,preview.stats["previousActive"])
            assertEquals(20,preview.stats["usersCreated"])
            assertTrue(preview.tripped)
            assertEquals(listOf(MissingCandidate("small","special")),preview.missingCandidates)
            assertEquals(preview.digest,f.run(source) { f.changes.apply(source,next.copy(users=next.users.reversed())) }.digest)
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login LIKE 'new-%'"))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            f.run(source) { f.changes.apply(source,next,confirmMissing=true) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'",user))
            assertEquals(0,f.count("SELECT count(*) FROM account_session WHERE user_id=? AND NOT deleted",user))
            assertEquals(0,f.count("SELECT count(*) FROM account_affinity WHERE key_id=? AND NOT deleted",key))
            assertEquals(0,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
        }
    }

    @Test fun `absence below guard retains key and an explicit disable uses the protected lifecycle`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val s = f.source("hr",true)
            val group = DirectoryGroup("team","Staff")
            val people = (1..8).map { DirectoryPerson("person-$it","employee-$it",groups=setOf("team")) }
            val start = DirectorySnapshot(people,listOf(group))
            f.run(s) { f.changes.apply(s,start) }
            val user = f.objects.byExternal(s.id,"user",people.first().subject)!!.id
            val team = f.objects.byExternal(s.id,"group",group.externalId)!!.id
            val key = f.key(user,team)
            val diff = f.run(s) { f.changes.apply(s, start.copy(users=people.drop(1))) }
            assertFalse(diff.tripped)
            assertEquals(1,diff.missingCandidates.size)
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            pg.db.update("""INSERT INTO operator_account(user_id,login,password_hash,permissions,must_change_password)
                VALUES (?,'last-security','local-hash',ARRAY['security'],false)""",user)
            assertThrows(ResponseStatusException::class.java) { f.run(s) { f.changes.upsertUser(s,people.first().copy(active=false)) } }
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            assertEquals(1,f.count("SELECT count(*) FROM operator_account WHERE user_id=? AND enabled",user))
            val departed = people[1]
            val other = f.objects.byExternal(s.id,"user",departed.subject)!!.id
            f.run(s) { f.changes.upsertUser(s,departed.copy(active=false)) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'",other))
            val stable = start.copy(users=people.map { if (it.subject == departed.subject) it.copy(active=false) else it })
            assertEquals(0,f.run(s) { f.changes.plan(s,stable) }.stats["usersChanged"])
            pg.db.update("UPDATE account_user SET disabled_reason='manual decision' WHERE id=?",other)
            f.run(s) { f.changes.upsertUser(s,departed) }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled' AND disabled_reason='manual decision'",other))
        }
    }

    @Test fun `unbound SCIM never creates a login binding and a collision or revoked subject never changes owners`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val s = f.source("workforce")
            val internal = DirectoryPerson("~scim-local:" + UUID.randomUUID(),"no-binding")
            val user = f.run(s) { f.changes.upsertUser(s,internal) }
            assertEquals(0,f.count("SELECT count(*) FROM external_identity WHERE user_id=?",user))
            val row = DirectoryPerson("bound","bound","A Name","bound@example.org")
            val bound = f.run(s) { f.changes.upsertUser(s,row) }
            assertThrows(ResponseStatusException::class.java) { f.run(s) {
                f.changes.upsertUser(s,DirectoryPerson("another","bound@example.org")) } }
            pg.db.update("UPDATE external_identity SET deleted=true WHERE user_id=?",bound)
            assertThrows(ResponseStatusException::class.java) { f.run(s) { f.changes.upsertUser(s,row.copy(displayName="Changed")) } }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND display_name='A Name'",bound))
            assertEquals(0,f.count("SELECT count(*) FROM external_identity WHERE external_subject='another' OR user_id=? AND NOT deleted",bound))
        }
    }

    @Test fun `loss of a managed scope requires a matching preview even without disable authority and leaves the financial team intact`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val s = f.source("ldap-visible",false,"ldap")
            val group = DirectoryGroup("research","Research",scope="ou-research")
            val person = DirectoryPerson("member","member",groups=setOf("research"),scope="ou-research")
            f.run(s) { f.changes.apply(s,DirectorySnapshot(listOf(person),listOf(group),setOf("ou-research"))) }
            val team = f.objects.byExternal(s.id,"group","research")!!.id
            val user = f.objects.byExternal(s.id,"user","member")!!.id
            val key = f.key(user,team)
            val snapshot = DirectorySnapshot(listOf(person.copy(scope="default",groups=emptySet()),DirectoryPerson("new","new")),
                emptyList(),unreadMappedDepartments=setOf("research"))
            val preview = f.run(s) { f.changes.plan(s,snapshot) }
            assertTrue(preview.tripped)
            assertEquals(listOf("ou-research"),preview.missingScopes)
            assertEquals(preview,f.run(s) { f.changes.apply(s,snapshot) })
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE login='member' AND status='active'"))
            assertEquals(0,f.count("SELECT count(*) FROM account_user WHERE login='new'"))
            assertEquals(1,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            assertEquals(2,f.count("SELECT count(*) FROM directory_sync_object WHERE source_id=? AND NOT deleted",s.id))
            val unknown = snapshot.copy(unreadMappedDepartments=setOf("never-seen"))
            assertEquals(503,assertThrows(ResponseStatusException::class.java) { f.run(s) { f.changes.plan(s,unknown) } }.statusCode.value())
            assertEquals(503,assertThrows(ResponseStatusException::class.java) { f.run(s) { f.changes.apply(s,unknown,true) } }.statusCode.value())
            assertEquals(preview.digest,f.confirmPreview(s,snapshot).digest)
            assertNull(f.objects.byExternal(s.id,"group",group.externalId))
            assertEquals("default",f.objects.byExternal(s.id,"user","member")!!.scope)
            assertEquals(1,f.count("SELECT count(*) FROM account_team WHERE id=? AND NOT deleted",team))
            assertEquals(0,f.count("SELECT count(*) FROM account_api_key WHERE id=? AND NOT deleted",key))
            assertFalse(f.run(s) { f.changes.apply(s,snapshot) }.tripped)
        }
    }

    @Test fun `first inactive claim of another source's login is reviewable while unrelated work proceeds`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val existing = f.source("home")
            val authority = f.source("new-hr",true)
            val person = DirectoryPerson("colleague","colleague")
            val user = f.run(existing) { f.changes.upsertUser(existing,person) }
            val next = DirectorySnapshot(listOf(person.copy(active=false),DirectoryPerson("new","new")),emptyList())
            val first = f.run(authority) { f.changes.apply(authority,next) }
            assertEquals(listOf(MissingCandidate("default","colleague")),first.unownedDisableCandidates)
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE login='new'"))
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='active'",user))
            val preview = f.run(authority) { f.changes.plan(authority,next) }
            f.run(authority) { f.changes.apply(authority,next,true) { assertEquals(preview.digest,it.digest) } }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE id=? AND status='disabled'",user))
            assertTrue(f.run(authority) { f.changes.plan(authority,next) }.unownedDisableCandidates.isEmpty())
        }
    }

    @Test fun `concurrent Controls using different sources end up with one provider owner and isolated source grants`() {
        PostgresFixture.dml().use { pg ->
            val f = Fixture(pg)
            val sources = listOf(f.source("hr-one"),f.source("hr-two"))
            val person = DirectoryPerson("employee","employee",groups=setOf("sales"))
            val group = DirectoryGroup("sales","Sales")
            val ready = CountDownLatch(2)
            val start = CountDownLatch(1)
            fun sync(source: DirectorySource) = f.run(source) {
                f.changes.upsertGroup(source,group)
                f.changes.upsertUser(source,person)
            }
            Executors.newFixedThreadPool(2).use { pool ->
                val jobs = sources.map { s -> pool.submit<UUID> {
                    ready.countDown()
                    check(start.await(10,TimeUnit.SECONDS))
                    sync(s)
                } }
                assertTrue(ready.await(10,TimeUnit.SECONDS))
                start.countDown()
                assertEquals(1,jobs.map { it.get(20,TimeUnit.SECONDS) }.distinct().size)
            }
            assertEquals(1,f.count("SELECT count(*) FROM account_user WHERE login='employee'"))
            assertEquals(1,f.count("SELECT count(*) FROM external_identity WHERE external_subject='employee' AND NOT deleted"))
            assertEquals(2,f.count("SELECT count(*) FROM account_member_source WHERE source_id LIKE 'dir:%' AND NOT deleted"))
        }
    }
}
