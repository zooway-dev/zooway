package org.zooway.control.directory

import org.zooway.control.PostgresFixture
import org.zooway.control.directory.store.DUE_DIRECTORIES
import org.zooway.control.directory.store.DirectoryObjectQuery
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate

internal class DirectoryStorageTest {
    @Test fun `monthly details expire after twelve UTC months and the original audit survives`() {
        PostgresFixture.open().use { pg ->
            val day = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1)
            val format = DateTimeFormatter.ofPattern("uuuuMM")
            val old = day.minusMonths(12)
            val keep = day.minusMonths(11)
            fun child(parent: String, date: LocalDate) = parent + "_m_" + date.format(format)
            fun exists(parent: String, date: LocalDate) = pg.db.queryForObject(
                "SELECT to_regclass(?) IS NOT NULL", Boolean::class.java, child(parent,date))
            for (parent in listOf("operator_audit","directory_sync_run")) {
                for (month in listOf(old,keep)) pg.db.queryForList("SELECT prepare_history_month(?,?::date)",parent,month)
            }
            pg.db.update("INSERT INTO external_identity_provider(id,name,kind) VALUES('corp','Employees','ldap')")
            pg.db.update("INSERT INTO directory_sync_source(id,name,kind,identity_provider_id) VALUES('hq','HQ','ldap','corp')")
            val at = java.sql.Timestamp.from(old.atStartOfDay(ZoneOffset.UTC).toInstant())
            val audit = pg.db.queryForObject("""INSERT INTO operator_audit(create_time,login,actor_type,action,method,route,target)
                VALUES(?,'hq','sync_job','directory_sync.run','SYNC','directory_sync','hq') RETURNING id""",
                Long::class.java, at)!!
            pg.db.update("""INSERT INTO directory_sync_run(id,create_time,source_id,mode,config_version,audit_id,audit_time)
                VALUES(gen_random_uuid(),?,'hq','scheduled',1,?,?)""",at,audit,at)
            pg.partitions().auditMonths(day)
            assertEquals(false,exists("directory_sync_run",old))
            for (month in listOf(keep,day,day.plusMonths(1),day.plusMonths(2))) assertEquals(true,exists("directory_sync_run",month))
            assertEquals(true,exists("operator_audit",old))
            assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM operator_audit WHERE create_time=? AND id=?",Int::class.java,at,audit))
        }
    }

    @Test fun `generic plans seek source queues identity lookups and a page of run history`() {
        PostgresFixture.open().use { pg ->
            val db = pg.db
            db.update("INSERT INTO external_identity_provider(id,name,kind) VALUES('corp','Employees','ldap')")
            db.update("""INSERT INTO directory_sync_source(id,name,kind,identity_provider_id,enabled,next_run_at)
                SELECT 's'||n,'dept',(ARRAY['ldap','feishu','dingtalk','wecom','scim'])[1+n%5],'corp',n%4=0,
                CASE WHEN n%799=0 THEN 'epoch'::timestamptz ELSE clock_timestamp()+interval '1 day' END
                FROM generate_series(1,2400) n""")
            db.update("""INSERT INTO directory_sync_object(source_id,object_type,external_id,local_id,payload)
                SELECT 's'||(1+n%2),'user','upstream-'||n,gen_random_uuid(),
                    jsonb_build_object('username','name'||n,'displayName','Employee '||n,'groups',jsonb_build_array('g'||(n%997)))
                FROM generate_series(1,24000) n""")
            db.update("""INSERT INTO directory_sync_object(source_id,object_type,external_id,local_id,payload)
                SELECT 's'||(1+n%2),'group','g'||n,gen_random_uuid(),jsonb_build_object('name','Department '||n)
                FROM generate_series(1,12000) n""")
            db.update("""INSERT INTO directory_sync_run(id,source_id,mode,config_version,audit_id,audit_time)
                SELECT gen_random_uuid(),'s'||(1+n%1200),'scim',1,n,CURRENT_TIMESTAMP FROM generate_series(1,12000) n""")
            for (table in listOf("directory_sync_source","directory_sync_object","directory_sync_run")) db.execute("ANALYZE $table")
            pg.tx.executeWithoutResult {
                db.execute(ConnectionCallback { c -> c.unwrap(PGConnection::class.java).prepareThreshold = 1 })
                db.execute("SET LOCAL plan_cache_mode=force_generic_plan")
                val objects = DirectoryObjectQuery(db,pg.mapper)
                val hit = objects.byExternal("s2","user","upstream-1")!!
                assertEquals(hit.id,objects.get("s2","user",hit.id)?.id)
                assertEquals(hit.id,objects.page("s2","user",0,1,"userName","NAME1").second.single().id)
                assertEquals(hit.id,objects.page("s2","user",0,1,"displayName","EMPLOYEE 1").second.single().id)
                assertEquals("g1",objects.page("s2","group",0,1,"displayName","DEPARTMENT 1").second.single().externalId)
                assertTrue(objects.membersFor("s2",setOf("g1")).isNotEmpty())
                assertPlan(db,"FROM directory_sync_object WHERE source_id=", "external_id=", "directory_sync_object_pkey")
                assertPlan(db,"FROM directory_sync_object WHERE source_id=", "local_id=", "local_id")
                assertPlan(db,"SELECT count(*) FROM directory_sync_object", "lower(payload->>'username')", "directory_sync_user_name")
                for ((field,index) in listOf("displayName" to "directory_sync_user_display_name","name" to "directory_sync_group_name")) {
                    val predicate = "lower(payload->>'$field')"
                    assertPlan(db,"SELECT count(*) FROM directory_sync_object",predicate,index)
                    assertPlan(db,"SELECT object_type,external_id,local_id,payload,scope_id FROM directory_sync_object",predicate,index)
                }
                assertPlan(db,"FROM directory_sync_object WHERE source_id=", "payload->'groups'", "directory_sync_user_groups")
                db.queryForList(DUE_DIRECTORIES,String::class.java,16)
                assertPlan(db,"SELECT id FROM directory_sync_source","next_run_at<=","directory_sync_due")
                db.queryForList("""SELECT source_id FROM directory_sync_run WHERE source_id=? AND NOT deleted
                    ORDER BY create_time DESC,id DESC LIMIT 50""","s12")
                assertPlan(db,"SELECT source_id FROM directory_sync_run", "ORDER BY", "source_id_create_time_id")
            }
        }
    }

    private fun assertPlan(db: JdbcTemplate, token: String, discriminator: String, index: String) {
        val explain = db.queryForObject("""SELECT format('EXPLAIN (COSTS OFF) EXECUTE %I(%s)',name,
            array_to_string(array_fill('NULL'::text,ARRAY[cardinality(parameter_types)]),',')) FROM pg_prepared_statements
            WHERE strpos(statement,?)>0 AND strpos(statement,?)>0 AND generic_plans>0
            ORDER BY prepare_time DESC LIMIT 1""",String::class.java,token,discriminator)!!
        val plan = db.queryForList(explain,String::class.java).joinToString("\n")
        assertTrue(index in plan && "Index Cond:" in plan,plan)
    }
}
