package org.zooway.control.slots.runtime

import org.zooway.common.slots.SlotBoot
import org.zooway.common.slots.SlotGrant
import org.zooway.common.slots.SlotManifest
import org.zooway.control.config.BillingBufferSettings
import java.time.Duration
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service

@Service
internal class RuntimeSlotService(
    private val manager: RuntimeSlotManager, env: Environment, buffers: BillingBufferSettings = BillingBufferSettings(env),
) {
    private val count = env.getProperty("ZOOWAY_SLOT_COUNT",Int::class.java,128).also { require(it in 1..1024) }
    private val ttl = env.getProperty("ZOOWAY_SLOT_TTL",Duration::class.java,Duration.ofSeconds(20)).toMillis()
    private val grace = env.getProperty("ZOOWAY_SLOT_GRACE",Duration::class.java,Duration.ofMinutes(2)).toMillis()
    private val auditDelay = env.getProperty("ZOOWAY_SLOT_AUDIT_INTERVAL",Duration::class.java,Duration.ofMinutes(5)).toMillis()
    private val archiveMs = Duration.ofDays(buffers.slotDays.toLong()).toMillis()
    init { require(archiveMs > 0); require(ttl > 0 && grace >= 0 && auditDelay > 0) }

    fun acquire(b: SlotBoot) = manager.acquire(b, count, ttl, grace, archiveMs)
    fun bound(g: SlotGrant) = manager.bound(g)
    fun renew(g: SlotGrant) = manager.renew(g, ttl, grace)
    fun claim(b: SlotBoot) = manager.claim(b, ttl, grace, archiveMs)
    fun prepare(input: SlotManifest) = manager.prepare(input, grace)
    fun finish(input: SlotManifest) = manager.finish(input, auditDelay)
}
