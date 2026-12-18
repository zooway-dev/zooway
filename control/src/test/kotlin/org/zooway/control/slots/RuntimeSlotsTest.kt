package org.zooway.control.slots

import org.zooway.common.slots.*
import org.zooway.control.PostgresFixture
import org.zooway.control.observability.ingest.ReportSourceRepo
import org.zooway.control.slots.runtime.RuntimeSlotManager
import org.zooway.control.slots.runtime.RuntimeSlotService
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException

internal fun PostgresFixture.runtimeSlots(count: Int) = RuntimeSlotService(
    RuntimeSlotManager(SlotRepo(db, mapper), ReportSourceRepo(db), tx, mapper),
    MockEnvironment().withProperty("ZOOWAY_SLOT_COUNT", count.toString()),
)

internal class RuntimeSlotsTest {
    private val pool = SlotPool("cluster","gateway")
    private fun boot() = SlotBoot(pool,UUID.randomUUID(),UUID.randomUUID().toString())

    @Test fun `round robin takeover aborted recovery and late epoch are fenced in PostgreSQL`() {
        PostgresFixture.dml().use { pg ->
            val s = pg.runtimeSlots(128)
            fun take() = requireNotNull(s.acquire(boot()))
            take()
            pg.db.update("UPDATE runtime_node_slot_pool SET next_slot=16")
            pg.db.update("UPDATE runtime_node_slot SET writer_epoch=41 WHERE slot_id=17")
            val a = take()
            val old = boot()
            val b = requireNotNull(s.acquire(old))
            assertEquals(16,a.slot)
            assertEquals(17,b.slot)
            assertEquals(42,b.epoch)
            assertEquals(b,s.acquire(old))
            pg.db.update("UPDATE runtime_node_slot SET lease_until=clock_timestamp()-interval '1 second' WHERE slot_id=17")
            assertThrows(ResponseStatusException::class.java) { s.renew(b) }
            assertEquals(18,take().slot)
            val winners = Executors.newFixedThreadPool(2).use { executor ->
                val barrier = CyclicBarrier(2)
                executor.invokeAll(List(2) { Callable { barrier.await(); s.claim(boot()) } }).mapNotNull { it.get() }
            }
            val first = winners.single()
            assertFalse(first.tailReady)
            fun anchor() = pg.db.queryForObject("SELECT expired_at::text FROM runtime_node_slot WHERE slot_id=17",String::class.java)
            val original = anchor()
            pg.db.update("UPDATE runtime_node_slot SET recovery_until=clock_timestamp() WHERE slot_id=17")
            val second = requireNotNull(s.claim(boot()))
            assertEquals(original,anchor())
            assertEquals(first.generation+1,second.generation)
            assertThrows(ResponseStatusException::class.java) { s.prepare(SlotManifest(first,emptyList(),b.podUid)) }
            assertThrows(ResponseStatusException::class.java) { s.prepare(SlotManifest(second,emptyList(),"other-pod")) }
            assertThrows(ResponseStatusException::class.java) { s.prepare(SlotManifest(second,emptyList())) }
            val probe = PodTerminationProbe { it == old.podUid }
            val done = SlotManifest(second,emptyList(),second.podUid.takeIf(probe::terminated).orEmpty())
            s.prepare(done)
            assertEquals("cleanup_pending",pg.db.queryForObject("SELECT state FROM runtime_node_slot WHERE slot_id=17",String::class.java))
            s.finish(done)
            pg.db.update("UPDATE runtime_node_slot_pool SET next_slot=17")
            val next = take()
            assertEquals(43,next.epoch)
            pg.db.update("UPDATE runtime_node_slot_archive SET audit_after=clock_timestamp() WHERE slot_id=17")
            val audit = requireNotNull(s.claim(boot()))
            assertEquals(42,audit.epoch)
            pg.tx.executeWithoutResult { pg.db.checkSlot(audit) }
            assertThrows(ResponseStatusException::class.java) { pg.tx.executeWithoutResult { pg.db.checkSlot(audit.copy(epoch=43)) } }
            assertThrows(ResponseStatusException::class.java) { s.finish(done) }
            assertEquals(next,s.renew(next))
        }
    }

    @Test fun `take over unfinished recovery when its owners writer expires one heartbeat earlier`() {
        PostgresFixture.dml().use { pg ->
            val slots = pg.runtimeSlots(3)
            val owner = boot()
            val first = requireNotNull(slots.acquire(owner))
            val orphan = requireNotNull(slots.acquire(boot()))
            val survivor = boot()
            requireNotNull(slots.acquire(survivor))
            fun expire(column: String, id: Int) = pg.db.update(
                "UPDATE runtime_node_slot SET $column=clock_timestamp()-interval '1 second' WHERE slot_id=?",id)
            expire("lease_until",orphan.slot)
            val original = requireNotNull(slots.claim(owner))
            expire("lease_until",first.slot)
            assertNull(slots.claim(survivor))
            expire("recovery_until",orphan.slot)
            val resumed = requireNotNull(slots.claim(survivor))
            assertEquals(orphan.slot,resumed.slot)
            assertEquals(original.generation+1,resumed.generation)
            assertEquals(first.slot,slots.claim(boot())?.slot)
        }
    }

    @Test fun `recovery may finish an absent bound directory only after durable preparation`() {
        PostgresFixture.dml().use { pg ->
            val slots = pg.runtimeSlots(1)
            val writer = requireNotNull(slots.acquire(boot()))
            slots.bound(writer)
            pg.db.update("UPDATE runtime_node_slot SET lease_until=now()-interval '10 minutes'")
            val first = requireNotNull(slots.claim(boot()))
            assertTrue(first.directoryRequired)
            slots.prepare(SlotManifest(first, emptyList()))
            pg.db.update("UPDATE runtime_node_slot SET recovery_until=now()-interval '1 second'")
            val second = requireNotNull(slots.claim(boot()))
            assertFalse(second.directoryRequired)
            assertThrows(ResponseStatusException::class.java) { slots.finish(SlotManifest(first, emptyList())) }
            slots.prepare(SlotManifest(second, second.manifest))
            slots.finish(SlotManifest(second, second.manifest, directoryClean=true))
            assertEquals(writer.epoch + 1, slots.acquire(boot())?.epoch)
        }
    }

    @Test fun `single full pool allows an unready boot to recover without taking its own writer grant`() {
        PostgresFixture.dml().use { pg ->
            assertFalse(slotSource("nfs.local.writer"))
            assertFalse(slotHolder("nfs.local"))
            assertTrue(slotSource("nfs.cluster.gateway.0.1"))
            val s = pg.runtimeSlots(1)
            val old = requireNotNull(s.acquire(boot()))
            val standby = boot()
            assertNull(s.acquire(standby))
            assertNull(s.claim(standby))
            assertThrows(ResponseStatusException::class.java) { s.finish(SlotManifest(old,emptyList())) }
            pg.db.update("UPDATE runtime_node_slot SET lease_until=clock_timestamp()-interval '10 minutes'")
            val claim = requireNotNull(s.claim(standby))
            assertTrue(claim.tailReady)
            val unknown = SlotFile("billing-0.jsonl","a".repeat(64),2,2,"f".repeat(64))
            assertThrows(ResponseStatusException::class.java) { s.prepare(SlotManifest(claim,listOf(unknown))) }
            val done = SlotManifest(claim,emptyList())
            s.prepare(done)
            s.finish(done)
            assertEquals(old.epoch+1,s.acquire(standby)?.epoch)
        }
    }

    @Test fun `unfinished fragments survive recovery late growth audit and slot reuse without duplicate observations`() {
        PostgresFixture.dml().use { pg ->
            val slots = pg.runtimeSlots(1)
            val writer = requireNotNull(slots.acquire(boot()))
            val first = SlotFile("billing-0.jsonl", "", 5, 0, "a".repeat(64))
            fun evidence() = pg.db.queryForList("""SELECT (f->>'visibleLength')::bigint FROM runtime_node_slot_archive a
                CROSS JOIN jsonb_array_elements(a.fragments) f WHERE a.writer_epoch=1 ORDER BY 1""", Long::class.java)
            slots.prepare(SlotManifest(writer, listOf(first)))
            slots.prepare(SlotManifest(writer, listOf(first)))
            assertEquals(listOf(5L), evidence())
            assertNull(slots.claim(boot()))
            pg.db.update("UPDATE runtime_node_slot SET lease_until=now()-interval '10 minutes'")
            val recovery = requireNotNull(slots.claim(boot()))
            val grown = first.copy(length = 9, sha256 = "b".repeat(64))
            val resumed = SlotManifest(recovery, listOf(grown))
            slots.prepare(resumed)
            assertThrows(ResponseStatusException::class.java) { slots.finish(SlotManifest(writer, listOf(first))) }
            slots.finish(resumed)
            assertEquals(listOf(5L, 9L), evidence())
            assertEquals(2L, slots.acquire(boot())!!.epoch)
            pg.db.update("UPDATE runtime_node_slot_archive SET audit_after=now()")
            val audit = requireNotNull(slots.claim(boot()))
            val another = grown.copy(name = "billing-1.jsonl")
            val late = SlotManifest(audit, listOf(grown, another))
            slots.prepare(late)
            slots.prepare(late)
            slots.finish(late)
            assertEquals(listOf(5L, 9L, 9L), evidence())
            pg.db.update("UPDATE runtime_node_slot_archive SET purge_due=true,audit_after=now()")
            val purge = requireNotNull(slots.claim(boot()))
            slots.finish(SlotManifest(purge, purge.manifest, directoryClean = true))
            assertTrue(evidence().isEmpty())
        }
    }
}
