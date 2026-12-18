package org.zooway.control.providerconcurrency

import org.zooway.control.PostgresFixture
import org.zooway.control.config.DeploymentTime
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class ProviderConcurrencyRetentionTest {
    @Test fun `a second Control replays yesterday's grant and reissues its slot only at 305 seconds`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
            val start = midnight.minusSeconds(1)
            var clock = start
            ProviderConcurrencyAllocatorTest.Control(pg) { clock }.use { a ->
                a.withReplica { b ->
                    a.save(total=1,base=0)
                    val round = a.report("one",80).round()
                    b.refresh("two")
                    val id = UUID.randomUUID().toString()
                    val original = a.grant("one",round,id).share().leases().single()
                    clock = midnight.plusSeconds(1)
                    b.report("one",80)
                    b.report("two",0)
                    assertEquals(2,pg.db.queryForObject("SELECT count(*) FROM provider_concurrency_pod WHERE pod_id='one'",Int::class.java))
                    assertEquals("2|80",pg.db.queryForObject("""SELECT count(*)||'|'||sum((in_flight->>'supplier-account')::int)
                        FROM provider_concurrency_latest_pod""",String::class.java))
                    assertEquals(2,pg.db.queryForObject("SELECT cardinality(members) FROM provider_concurrency WHERE provider_concurrency_key='supplier-account'",Int::class.java))
                    assertEquals(original,b.grant("one",round,id).share().leases().single())
                    clock = start.plusMillis(304_999)
                    assertEquals("exhausted",b.grant("two",b.refresh("two").round()).status())
                    clock = start.plusSeconds(305)
                    assertEquals("stale",a.grant("one",round,id).status())
                    val next = b.grant("two",b.refresh("two").round()).share().leases().single()
                    assertNotEquals(grantDay(pg,id),grantDay(pg,next.requestId()))
                    assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM provider_concurrency_grant WHERE request_id=?::uuid",Int::class.java,id))
                    clock = midnight.plus(Duration.ofDays(3))
                    pg.partitions().providerGrants(clock)
                    assertEquals("stale",b.grant("one",round,id).status())
                    assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM provider_concurrency_grant",Int::class.java))
                }
            }
        }
    }

    private fun grantDay(pg: PostgresFixture,id: String) = pg.db.queryForObject(
        "SELECT tableoid::regclass::text FROM provider_concurrency_grant WHERE request_id=?::uuid", String::class.java,id)

    @Test fun `an old heartbeat partition drops independently of a locked grant and of today's heartbeat`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val now = Instant.now()
            val old = now.minus(Duration.ofDays(4))
            pg.partitions().providerGrants(old)
            pg.partitions().accounts(old,dropExpired=false)
            pg.db.update("INSERT INTO provider_concurrency(provider_concurrency_key,total) VALUES ('s',2)")
            pg.db.update("""INSERT INTO provider_concurrency_pod(pod_id,heartbeat_day,seen_round,last_update_time)
                SELECT unnest(ARRAY['referenced','idle','returning']),?,0,?""",
                old.atZone(DeploymentTime.zone).toLocalDate(),java.sql.Timestamp.from(old))
            pg.db.update("INSERT INTO provider_concurrency_pod(pod_id,heartbeat_day,seen_round) VALUES ('returning',?,1)",
                now.atZone(DeploymentTime.zone).toLocalDate())
            val id = UUID.randomUUID()
            pg.db.update("""INSERT INTO provider_concurrency_grant
                (request_id,provider_concurrency_key,pod_id,allocation_round,granted,remaining,granted_at_ms,expires_at_ms)
                VALUES (?,'s','referenced',?,1,0,?,?)""",id,old.toEpochMilli()/60_000,old.toEpochMilli(),old.toEpochMilli()+305_000)
            // Prepare the current days first, so the blocked drop can be deferred independently of creation.
            org.zooway.control.maintenance.partition.DailyPartitions.PROVIDER_GRANTS.maintain(pg.db,pg.tx,old.atZone(DeploymentTime.zone).toLocalDate(),now.atZone(DeploymentTime.zone).toLocalDate())
            val child = grantDay(pg,id.toString())
            Executors.newSingleThreadExecutor().use { worker ->
                pg.tx.executeWithoutResult {
                    pg.db.queryForList("SELECT request_id FROM $child FOR UPDATE")
                    worker.submit { pg.partitions().providerGrants(now) }.get(5, TimeUnit.SECONDS)
                    worker.submit { pg.partitions().accounts(now) }.get(5,TimeUnit.SECONDS)
                    assertEquals(setOf("returning"),pods(pg))
                    assertEquals(1,pg.db.queryForObject("SELECT count(*) FROM provider_concurrency_grant WHERE request_id=?",Int::class.java,id))
                }
            }
            pg.partitions().providerGrants(now)
            assertEquals(setOf("returning"),pods(pg))
            assertNull(pg.db.queryForObject("SELECT to_regclass(?)::text",String::class.java,child))
        }
    }

    private fun pods(pg: PostgresFixture) = pg.db.queryForList("SELECT pod_id FROM provider_concurrency_pod",String::class.java).toSet()
}
