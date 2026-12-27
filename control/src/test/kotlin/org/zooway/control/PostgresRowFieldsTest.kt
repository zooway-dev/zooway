package org.zooway.control

import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.ledger.reconcileChatTokens
import org.zooway.control.pricing.GroupVersion
import org.zooway.control.pricing.pricingAdmin
import java.sql.Timestamp
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.JdbcTemplate

internal class PostgresRowFieldsTest {
    private fun checkTables(db: JdbcTemplate) {
        val missing = db.queryForList("""SELECT c.relname || '.' || v.name FROM pg_class c CROSS JOIN (VALUES
            ('create_time','timestamp with time zone','statement_timestamp()'),
            ('last_update_time','timestamp with time zone','statement_timestamp()'),('deleted','boolean','false')) AS v(name,kind,initial)
            WHERE c.relnamespace=current_schema()::regnamespace AND c.relkind IN ('r','p') AND c.relpersistence='p'
            AND NOT EXISTS (SELECT FROM pg_attribute a JOIN pg_attrdef d ON d.adrelid=a.attrelid AND d.adnum=a.attnum
                WHERE a.attrelid=c.oid AND a.attname=v.name AND a.attnotnull AND NOT a.attisdropped
                AND format_type(a.atttypid,a.atttypmod)=v.kind AND pg_get_expr(d.adbin,d.adrelid)=v.initial)""", String::class.java)
        assertEquals(emptyList<String>(), missing)
        assertFalse(db.queryForObject("""SELECT EXISTS (SELECT FROM pg_trigger t JOIN pg_class c ON c.oid=t.tgrelid
            WHERE c.relnamespace=current_schema()::regnamespace AND NOT t.tgisinternal)""", Boolean::class.java)!!)

        val nullable = db.queryForList("""SELECT c.relname || '.' || a.attname FROM pg_class c
            JOIN pg_attribute a ON a.attrelid=c.oid AND a.attnum>0 AND NOT a.attisdropped
            WHERE c.relnamespace=current_schema()::regnamespace AND c.relkind IN ('r','p')
              AND c.relname<>'flyway_schema_history' AND NOT a.attnotnull ORDER BY 1""", String::class.java)
        assertEquals(emptyList<String>(), nullable, "All project table columns must be NOT NULL")
    }

    @Test fun `empty bindings can coexist and each real submission or native bill binds once`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            val submission = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'bindings')", team)
            for (request in listOf("one", "two")) {
                pg.db.update("INSERT INTO billing_request(request_id,first_seen_at,hold_team_id,hold_state) VALUES (?,now(),?,'held')", request, team)
                pg.db.update("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,created_at_ms)
                    VALUES (?,?,'batch','endpoint','model','batch',1)""", request, team)
            }
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES ('native-bill',now())")
            fun bindBill(request: String) = pg.db.update("UPDATE billing_request SET hold_native_billing_id='native-bill' WHERE request_id=?", request)
            fun bindTask(request: String) = pg.db.update("UPDATE async_task_resource SET submission_request_id=? WHERE id=?", submission, request)
            assertEquals(1, bindBill("one"))
            assertEquals(1, bindTask("one"))
            assertThrows(DuplicateKeyException::class.java) { bindBill("two") }
            assertThrows(DuplicateKeyException::class.java) { bindTask("two") }
            assertEquals("", pg.db.queryForObject("SELECT hold_native_billing_id FROM billing_request WHERE request_id='two'", String::class.java))
            assertEquals(UUID(0, 0), pg.db.queryForObject("SELECT submission_request_id FROM async_task_resource WHERE id='two'", UUID::class.java))
        }
    }

    @Test fun `automated debits and named operators keep their identity and request references`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?, 'studio')", team)
            pg.db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?, 'CNY')", team)
            pg.db.update("INSERT INTO billing_request(request_id,first_seen_at) VALUES ('request', now())")
            pg.db.update("""INSERT INTO billing_wallet_entry(team_id,kind,reference,request_id,amount)
                VALUES (?,'sale','automatic','request',-1)""", team)
            val entry = pg.db.queryForMap("SELECT operator_id,request_id FROM billing_wallet_entry WHERE reference='automatic'")
            assertEquals("SYSTEM", entry["operator_id"])
            assertEquals("request", entry["request_id"])
            fun funding(actor: String) = pg.db.update("""INSERT INTO billing_wallet_entry(team_id,kind,reference,operator_id,amount)
                VALUES (?,'funding','manual',?,1)""", team, actor)
            for (invalid in listOf("SYSTEM", UUID(0, 0).toString())) {
                assertThrows(org.springframework.dao.DataIntegrityViolationException::class.java) { funding(invalid) }
            }
            val actor = pg.financeActor
            assertEquals(1, funding(actor.toString()))
            assertEquals(mapOf("operator_id" to actor.toString(), "request_id" to ""),
                pg.db.queryForMap("SELECT operator_id,request_id FROM billing_wallet_entry WHERE reference='manual'"))
        }
    }

    @Test fun `uploaded batch files have no task or concurrency owner`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'studio')", team)
            val file = pg.db.queryForMap("""INSERT INTO async_task_resource(id,team_id,kind,endpoint_id,public_model,purpose,created_at_ms)
                VALUES ('input',?,'file','endpoint','model','batch',1)
                RETURNING concurrency_key_id,concurrency_provider_key,concurrency_customer_operation_id,submission_request_id""", team)
            val zero = UUID(0, 0)
            assertEquals(mapOf("concurrency_key_id" to zero, "concurrency_provider_key" to "",
                "concurrency_customer_operation_id" to zero, "submission_request_id" to zero), file)
        }
    }

    @Test fun `unknown measurements prices and base amounts default to minus one`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val fields = mapOf(
                "customer_rate_token_window" to "actual", "pricing_card_version" to "cache_hit cache_miss cache_write cache_write_1h output",
                "billing_attempt" to "cache_hit cache_miss cache_write cache_write_1h output_tokens purchase_amount ttft_ms",
                "billing_request" to "sale_amount hold_max_input_tokens hold_max_output_tokens hold_review_amount",
                "catalog_model" to "context_window max_output_tokens",
                "customer_concurrency_lease" to "sampled_in_flight", "alert_rule" to "secondary_threshold",
                "operator_audit" to "http_status", "media_batch_item" to "http_status", "async_task_attempt" to "provider_status",
                "report_model_request" to "http_status duration_ms", "report_trace_event" to "http_status duration_ms", "report_archive" to "frame",
            )
            for ((table, names) in fields) {
                val columns = names.split(" ")
                val defaults = pg.db.queryForList("""SELECT column_default FROM information_schema.columns
                    WHERE table_schema=current_schema() AND table_name=? AND column_name=ANY(?::text[])
                      AND is_nullable='NO' AND column_default IS NOT NULL""", String::class.java, table, columns.toTypedArray())
                assertEquals(columns.size, defaults.size, table)
                val predicate = defaults.joinToString(" AND ") { "($it) = -1" }
                assertTrue(pg.db.queryForObject("SELECT $predicate", Boolean::class.java) == true, table)
            }
        }
    }

    @Test
    fun `two Control starters apply each migration exactly once to an empty schema`() {
        PostgresFixture.open { pg ->
            val start = CyclicBarrier(2)
            Executors.newFixedThreadPool(2).use { workers ->
                val starts = List(2) { workers.submit {
                    start.await(10, TimeUnit.SECONDS)
                    pg.migrate()
                } }
                starts.forEach { it.get(45, TimeUnit.SECONDS) }
            }
        }.retainingOnFailure { pg ->
            assertEquals(listOf("1", "2"), pg.db.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String::class.java))
            checkTables(pg.db)
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM operator_system_state", Int::class.java))
            assertEquals(1, pg.db.queryForObject("SELECT count(*) FROM catalog_provider WHERE id='kimi-official'", Int::class.java))
        }
    }

    @Test
    fun `only a newly seeded diagnostic team starts postpaid and restarting preserves prepaid choices`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val db = pg.db
            val id = db.queryForObject("SELECT diagnostic_team_id FROM operator_system_state WHERE singleton", UUID::class.java)!!
            fun versions() = db.queryForList("""SELECT snapshot->>'billingMode' FROM account_team_version
                WHERE team_id=? ORDER BY effective_at,version_id""", String::class.java, id)
            assertEquals(listOf("POSTPAID"), versions())
            assertEquals("POSTPAID", db.queryForObject("""SELECT t.billing_mode FROM account_team t
                JOIN billing_wallet w ON w.team_id=t.id WHERE t.id=? AND t.credit_limit=-1
                AND w.balance=0 AND w.reserved=0""", String::class.java, id))
            val customer = UUID.randomUUID()
            val parent = UUID.randomUUID()
            db.update("INSERT INTO account_team(id,name) VALUES (?,'Customer organization')", parent)
            db.update("""INSERT INTO account_team(id,name,parent_team_id,org_path,org_depth)
                VALUES (?,'Operator diagnostics',?,?,1)""", customer, parent, "/$parent/")
            pg.tx.executeWithoutResult { TeamRepo(db).applyBillingTerms(id, "PREPAID", null, null, null, true) }
            fun state() = db.queryForMap("SELECT billing_mode,last_update_time FROM account_team WHERE id=?", id)
            val prior = state()
            pg.migrate()
            assertEquals("PREPAID", prior["billing_mode"])
            assertEquals(prior, state())
            assertEquals(listOf("POSTPAID", "PREPAID"), versions())
            assertEquals("PREPAID", db.queryForObject("SELECT billing_mode FROM account_team WHERE id=?", String::class.java, customer))
        }
    }

    @Test
    fun `application tables preserve creation and refresh updates in one transaction`() {
        PostgresFixture.open().use { pg ->
            pg.migrate()
            assertEquals(listOf("1", "2"), pg.db.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success AND NOT deleted ORDER BY installed_rank", String::class.java))
            checkTables(pg.db)
            pg.tx.executeWithoutResult {
                val id = "stamp-test"
                val admin = pricingAdmin(pg.db,pg.tx)
                admin.group(id, GroupVersion())
                val inserted = pg.db.queryForMap("SELECT create_time,last_update_time,deleted FROM pricing_group WHERE id=?", id)
                assertEquals(inserted["create_time"], inserted["last_update_time"])
                assertEquals(false, inserted["deleted"])
                pg.db.update("UPDATE pricing_group SET deleted=true WHERE id=?", id)
                admin.group(id, GroupVersion(effectiveAt = java.time.Instant.now().plusSeconds(1)))
                val changed = pg.db.queryForMap("SELECT create_time,last_update_time FROM pricing_group WHERE id=?", id)
                assertEquals(inserted["create_time"], changed["create_time"])
                assertTrue((changed["last_update_time"] as Timestamp).after(inserted["last_update_time"] as Timestamp))
            }
        }
    }

    @Test
    fun `late usage updates the original receipt once and leaves its admission day unchanged`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'rate retention')", team)
            val key = pg.apiKey(team)
            for (id in listOf("recently-confirmed","expired")) {
                pg.db.update("""INSERT INTO customer_rate_token_window(request_id,key_id,estimated,create_time,last_update_time)
                    VALUES (?,?,10,now()-interval '11 minutes',now()-interval '11 minutes')""", id, key)
            }
            pg.db.update("""INSERT INTO billing_request(request_id,first_seen_at) VALUES ('recently-confirmed',now())""")
            pg.db.update("""UPDATE billing_request SET outcome_fingerprint=sha256('test rejected'::bytea),outcome_fact='{"dispatched":false}'
                WHERE request_id='recently-confirmed'""")
            fun confirmed() = pg.db.queryForMap("""SELECT actual,create_time,last_update_time FROM customer_rate_token_window
                WHERE request_id='recently-confirmed'""")
            val created = confirmed()["create_time"]
            pg.db.reconcileChatTokens("recently-confirmed")
            val receipt = confirmed()
            assertEquals(0L, receipt["actual"])
            assertEquals(created, receipt["create_time"])
            assertTrue((receipt["last_update_time"] as Timestamp).after(created as Timestamp))
            pg.db.reconcileChatTokens("recently-confirmed")
            assertEquals(receipt, confirmed())
            assertEquals(-1L, pg.db.queryForObject("SELECT actual FROM customer_rate_token_window WHERE request_id='expired'", Long::class.java))
        }
    }

    @Test
    fun `new team members and portal sessions have no operator privileges after restart`() {
        PostgresFixture.open().use { pg ->
            val team = UUID.randomUUID()
            pg.db.update("INSERT INTO account_team(id,name) VALUES (?,'studio')", team)
            val key = pg.apiKey(team)
            pg.db.update("""INSERT INTO account_session(digest,user_id,expires_at)
                SELECT repeat('b',64),user_id,now()+interval '1 hour' FROM account_api_key WHERE id=?""", key)
            pg.migrate()
            val original = pg.db.queryForMap("""SELECT m.team_admin, EXISTS (SELECT FROM operator_account WHERE user_id=u.id) AS operator
                FROM account_api_key k JOIN account_member m USING (team_id,user_id)
                JOIN account_user u ON u.id=k.user_id JOIN account_session s ON s.user_id=u.id
                WHERE k.id=? AND NOT k.deleted AND NOT s.deleted""", key)
            assertEquals(mapOf("team_admin" to false, "operator" to false), original)
        }
    }

    @Test
    fun `existing and future UTC partitions inherit non-null defaults and store the supplied dates`() {
        PostgresFixture.open().use { pg ->
            val first = LocalDate.of(2030, 3, 1)
            pg.partitions().traces(first)
            pg.db.update("""INSERT INTO report_trace_event(event_day,identity_hash,occurred_at,service,event_name,payload)
                VALUES (?,decode('01','hex'),now(),'gateway','test','{}')""", first)
            pg.partitions().traces(first.plusDays(1))
            pg.db.update("""INSERT INTO report_trace_d_20300304(event_day,identity_hash,occurred_at,service,event_name,payload)
                VALUES (?,decode('02','hex'),now(),'gateway','test','{}')""", first.plusDays(3))
            checkTables(pg.db)
            val days = pg.db.queryForList("""SELECT event_day FROM report_trace_event
                WHERE NOT deleted AND create_time=last_update_time ORDER BY event_day""", LocalDate::class.java)
            assertEquals(listOf(first, first.plusDays(3)), days)
        }
    }
}
