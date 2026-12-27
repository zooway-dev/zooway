package org.zooway.control.storage

import org.zooway.control.PostgresFixture
import org.zooway.control.billing.ledger.ledgerLeafNames
import org.zooway.control.config.RepackSettings
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.maintenance.prepareLedgerWeek
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import tools.jackson.databind.JsonNode

class LedgerStorageTest {
    @Test fun `archive rechecks after preflight, concurrent operators carry once, only detached verified files can be dropped`() {
        PostgresFixture.open().retainingOnFailure { fixture ->
            val service = fixture.postgresStorage()
            val week = LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY).minusWeeks(10)
            prepareLedgerWeek(fixture.db,fixture.tx,week)
            assertTrue(fixture.mapper.valueToTree<JsonNode>(service.weeks()).first { it["week"].asString()==week.toString() }["lastCheck"].isEmpty)
            assertTrue(fixture.mapper.valueToTree<JsonNode>(service.precheck(week)).at("/check/eligible").asBoolean())
            val id = "storage-postpaid"
            val team = UUID.randomUUID()
            fixture.db.update("""INSERT INTO account_team(id,name) VALUES (?,'storage')""",team)
            fixture.db.update("INSERT INTO billing_request(ledger_week,request_id,first_seen_at,team_id,hold_state) VALUES (?,?,now(),?,'held')",week,id,team)
            val blocked = assertThrows(ControlProblem::class.java) { service.archive(week,true) }
            assertEquals("LEDGER_ARCHIVE_BLOCKED",blocked.body.properties?.get("code"))
            assertThrows(ControlProblem::class.java) { service.dropDetached(week,true) }
            fixture.db.update("""UPDATE billing_request SET hold_state='none',sale_status='priced',sale_currency='CNY',sale_amount=1.000000000000000001
                WHERE ledger_week=? AND request_id=?""",week,id)
            val gate=CountDownLatch(1)
            fun archive(): String {
                gate.await()
                return try { service.archive(week,true).getValue("state").toString() }
                catch (e: ControlProblem) { e.body.properties?.get("code").toString() }
            }
            Executors.newFixedThreadPool(2).use { pool ->
                val calls=(1..2).map { pool.submit<String> { archive() } }
                gate.countDown()
                val results=calls.map { it.get(15,TimeUnit.SECONDS) }
                assertTrue("detached" in results && results.all { it in setOf("detached","STORAGE_LOCK_BUSY") },results.toString())
            }
            assertEquals("1.000000000000000001",fixture.db.queryForObject("""SELECT amount::text FROM billing_archived_receivable
                WHERE team_id=? AND ledger_week=? AND NOT deleted""",String::class.java,team,week))
            assertThrows(ControlProblem::class.java) { service.dropDetached(week,false) }
            val dropped=service.dropDetached(week,true)
            assertEquals(4,(dropped["removed"] as List<*>).size)
            assertTrue((dropped["releasedBytes"] as Long)>0)
            assertEquals(0L,service.dropDetached(week,true)["releasedBytes"])
        }
    }

    @Test fun `missing utility and missing space are explicit, an orphan command cannot be resubmitted`() {
        PostgresFixture.open().retainingOnFailure { fixture ->
            val week=LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY).minusWeeks(2)
            prepareLedgerWeek(fixture.db,fixture.tx,week)
            val repack=repack(fixture,"does-not-exist-pg-repack")
            try {
                assertEquals(false,repack.preflight()["repackSupported"])
                val denied=assertThrows(ControlProblem::class.java) { repack.submit(week,true,UUID.randomUUID()) }
                assertEquals("REPACK_UNSUPPORTED",denied.body.properties?.get("code"))
                val id=UUID.randomUUID()
                fixture.db.update("""INSERT INTO storage_repack_job(id,ledger_week,operator_id,status)
                    VALUES (?,?,?,'running')""",id,week,UUID.randomUUID())
                repack.wake()
                await { repack.job(id)["status"]=="interrupted" }
                assertEquals(0,fixture.db.update("""INSERT INTO storage_repack_job(id,ledger_week,operator_id)
                    VALUES (?,?,?) ON CONFLICT DO NOTHING""",UUID.randomUUID(),week,UUID.randomUUID()))
                assertThrows(ControlProblem::class.java) { repack.acknowledgeStopped(id,false) }
                assertEquals("failed",repack.acknowledgeStopped(id,true)["status"])
            } finally { repack.stop() }
            val settings = databaseSettings()
            val jobs = RepackRepo(fixture.db, settings, fixture.mapper)
            val lowSpace = object : LedgerRepackService(
                jobs, RepackQuery(fixture.db), RepackManager(jobs, fixture.tx), fixture.weekStorage(),
                LedgerStorageQuery(fixture.db, fixture.mapper), RepackClient(settings, RepackSettings()),
            ) {
                override fun probe(): Map<String,Any> = mapOf("repackSupported" to true,"availableDiskBytes" to 1L)
            }
            try {
                val refused=assertThrows(ControlProblem::class.java) { lowSpace.submit(week,true,UUID.randomUUID()) }
                assertEquals("REPACK_INSUFFICIENT_DISK",refused.body.properties?.get("code"))
                assertTrue((refused.body.properties?.get("shortfallBytes") as Long)>0)
                assertEquals(0,fixture.db.queryForObject("SELECT count(*) FROM storage_repack_job WHERE status='queued'",Int::class.java))
            } finally { lowSpace.stop() }
        }
        assertDoesNotThrow { requireRepackSpace(-1,100,true) }
        assertEquals("REPACK_DISK_ACK_REQUIRED",assertThrows(ControlProblem::class.java) {
            requireRepackSpace(-1,100,false) }.body.properties?.get("code"))
        val low=assertThrows(ControlProblem::class.java) { requireRepackSpace(90,100,true) }
        assertEquals(10L,low.body.properties?.get("shortfallBytes"))
    }

    @Test fun `installed utility rewrites the free leaves and reports the leaf held by a reader as skipped`() {
        val bin=System.getenv("CONTROL_TEST_REPACK_BIN")
        assumeTrue(!bin.isNullOrBlank(),"Set CONTROL_TEST_REPACK_BIN and install the matching PG15 extension")
        PostgresFixture.open().retainingOnFailure { fixture ->
            val repack=repack(fixture,bin!!)
            val peer=repack(fixture,bin)
            try {
                assertEquals(true,repack.preflight()["repackSupported"],repack.preflight().toString())
                val week=LocalDate.now(ZoneOffset.UTC).with(DayOfWeek.MONDAY).minusWeeks(2)
                prepareLedgerWeek(fixture.db,fixture.tx,week)
                val leaves = ledgerLeafNames(week)
                val request = leaves.first()
                fun files() = leaves.map { table ->
                    fixture.db.queryForObject("SELECT pg_relation_filenode(?::regclass)::bigint", Long::class.java, table)
                }
                val before = files()
                val entered=CountDownLatch(1)
                val release=CountDownLatch(1)
                fun submitWhileLocked(): UUID {
                    val id=UUID.fromString(repack.submit(week,true,UUID.randomUUID()).getValue("id").toString())
                    peer.wake()
                    val busy=assertThrows(ControlProblem::class.java) { peer.submit(week,true,UUID.randomUUID()) }
                    assertEquals("REPACK_BUSY",busy.body.properties?.get("code"))
                    await(45) { fixture.mapper.valueToTree<JsonNode>(repack.job(id)).at("/tables/0/status").asString("")=="skipped_lock_timeout" }
                    return id
                }
                val job=Executors.newSingleThreadExecutor().use { executor ->
                    val reader=executor.submit { holdReader(fixture,request,entered,release) }
                    assertTrue(entered.await(5,TimeUnit.SECONDS))
                    try {
                        submitWhileLocked()
                    } finally { release.countDown(); reader.get(5,TimeUnit.SECONDS) }
                }
                await(100) { repack.job(job)["status"] !in setOf("queued","running") }
                val done = fixture.mapper.valueToTree<JsonNode>(repack.job(job))
                assertEquals("skipped_lock_timeout",done["status"].asString(),done.toString())
                assertEquals(listOf("skipped_lock_timeout","completed","completed","completed"),done["tables"].toList().map { it["status"].asString() },done.toString())
                val after = files()
                assertEquals(before.first(), after.first(), "The active reader's leaf must not be rewritten")
                for (index in 1 until leaves.size) assertNotEquals(before[index], after[index], leaves[index])
                val history = fixture.mapper.valueToTree<JsonNode>(
                    RepackQuery(fixture.db).jobs(week, "skipped_lock_timeout", null, 1, 10))
                assertEquals(listOf(job.toString()), history.path("items").toList().map { it.path("id").asString() })
            } finally { repack.stop(); peer.stop() }
        }
    }

    private fun repack(f: PostgresFixture, bin: String): LedgerRepackService {
        val settings = databaseSettings()
        val jobs = RepackRepo(f.db, settings, f.mapper)
        return LedgerRepackService(jobs, RepackQuery(f.db), RepackManager(jobs, f.tx), f.weekStorage(),
            LedgerStorageQuery(f.db, f.mapper), RepackClient(settings, RepackSettings(bin)))
    }

    private fun databaseSettings() = ControlDatabaseSettings(System.getenv("CONTROL_TEST_JDBC_URL"),System.getenv("CONTROL_TEST_DB_USER")?:"postgres",
        System.getenv("CONTROL_TEST_DB_PASSWORD").orEmpty())

    private fun holdReader(fixture: PostgresFixture, name: String, entered: CountDownLatch, release: CountDownLatch) {
        fixture.tx.executeWithoutResult {
            fixture.db.execute("LOCK TABLE $name IN ACCESS SHARE MODE")
            entered.countDown()
            check(release.await(60,TimeUnit.SECONDS))
        }
    }

    private fun await(seconds: Int=12, result: () -> Boolean) {
        val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds.toLong())
        while (!result() && System.nanoTime()<end) Thread.sleep(70)
        assertTrue(result(),"Timed out waiting for durable job state")
    }
}
