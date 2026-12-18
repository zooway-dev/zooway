package org.zooway.control.routing

import org.zooway.common.routing.ChannelRouting.*
import org.zooway.common.routing.ChannelRouting.Target
import org.zooway.control.alerts.AlertRepo
import org.zooway.control.catalog.catalogJson
import org.zooway.control.config.ChannelHealthSettings
import org.zooway.control.http.missing
import org.zooway.control.routing.scope.ChannelCooldown
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
internal class ChannelHealthManager(
    private val health: ChannelHealthRepo,
    private val alerts: AlertRepo,
    private val policy: ChannelHealthSettings,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    init {
        require(policy.snapshotGrace.toMillis() in 1500..300_000)
        require(policy.serverThreshold in 1..16 && policy.probeTtl.toMillis() >= 1000)
        require(listOf(policy.credentialCooldown, policy.billingCooldown, policy.permissionCooldown, policy.rateCooldown, policy.serverCooldown, policy.serverWindow, policy.probeTtl).all { it.isPositive && it <= Duration.ofDays(30) })
    }

    // Error batches and competing probe claimants change the same epoch. Lock existing rows in the same
    // scope order in both paths. No network I/O is performed in these short Control JDBC transactions.
    @Transactional
    fun report(faults: List<Fault>) {
        if (faults.isEmpty()) return
        val groups = faults.groupBy { it.scope() }
        val scopes = groups.keys.toList()
        health.ensureScopes(scopes)
        val locked = health.locked(scopes)
        check(locked.size == scopes.size) { "Missing channel health scope" }
        val now = health.dbNow()
        val samples = mutableMapOf<String,String>()
        val cooldowns = mutableListOf<ChannelCooldown>()
        for (current in locked) {
            val valid = groups.getValue(current.scope).filter { fault ->
                fault.epoch() == current.epoch && fault.probe() == current.token &&
                    (fault.probe() == null || now < current.leaseUntil) && fault.atMs() >= now - Duration.ofDays(1).toMillis()
            }
            if (valid.isNotEmpty()) merge(current, valid, now, samples, cooldowns)
        }
        if (samples.isNotEmpty()) health.updateSamples(samples)
        if (cooldowns.isEmpty()) return
        health.cool(cooldowns)
        alerts.queueChannelAlerts(cooldowns)
    }

    private fun merge(row: ChannelHealthRow, group: List<Fault>, now: Long, changedSamples: MutableMap<String,String>,
                      cooldowns: MutableList<ChannelCooldown>) {
        val previous = catalogJson.readTree(row.samples).properties().associate { it.key to it.value.longValue() }
        val samples = previous.toMutableMap()
        samples.entries.removeIf { it.value < now - policy.serverWindow.toMillis() }
        group.filter { it.cause() == Cause.SERVER && it.atMs() >= now - policy.serverWindow.toMillis() }
            .forEach { samples[it.sample().toString()] = minOf(now, it.atMs()) }
        val probe = row.token != null
        val durations = group.mapNotNull { f ->
            val duration = when (f.cause()) {
                Cause.CREDENTIAL -> policy.credentialCooldown.toMillis()
                Cause.BILLING -> policy.billingCooldown.toMillis()
                Cause.PERMISSION -> policy.permissionCooldown.toMillis()
                Cause.RATE_LIMIT -> policy.rateCooldown.toMillis()
                Cause.SERVER -> if (probe || samples.size >= policy.serverThreshold) policy.serverCooldown.toMillis() else return@mapNotNull null
                else -> return@mapNotNull null
            }
            val base = minOf(f.atMs(), now)
            val backedOff = duration * (1L shl (if (probe) row.strikes else 0).coerceIn(0, 5))
            val retryAfter = if (f.cause() == Cause.RATE_LIMIT) f.retryAtMs().coerceIn(0, now + Duration.ofDays(30).toMillis()) else 0L
            val end = maxOf(base + backedOff, retryAfter)
            f.cause() to end
        }
        val worst = durations.maxByOrNull { it.second }
        if (worst == null) {
            if (row.until != 0L || samples.isEmpty() || samples == previous) return
            changedSamples[row.scope] = catalogJson.writeValueAsString(samples)
            return
        }
        // Even a short cooldown outlives every previously issued healthy view. An overlapping
        // failure burst is one transition; only a later full second of additional isolation writes again.
        val safetyFloor = if (row.until == 0L || probe) now + policy.snapshotGrace.toMillis() + 250 else row.until
        val until = ((maxOf(safetyFloor, worst.second) + 999) / 1000) * 1000
        if (until <= row.until && !probe) return
        cooldowns += ChannelCooldown(worst.first,row.scope,row.epoch,maxOf(until,row.until),
            if (probe) minOf(6,row.strikes+1) else maxOf(1,row.strikes))
        log.warn("routing_channel_cooling scope={} reason={} untilMs={} probe={}", row.scope, worst.first, until, probe)
    }

    @Transactional
    fun claim(input: Claim, resolve: () -> Target?): Lease {
        val target = resolve() ?: return Lease(false, 0)
        val active = health.locked(target.scopes()).filter { it.until > 0 }
        val now = health.dbNow()
        val wait = active.maxOfOrNull { maxOf(it.until, it.leaseUntil) } ?: return Lease(false, 0)
        if (wait > now) return Lease(false, wait)
        val until = now + minOf(policy.probeTtl.toMillis(), input.remainingMs() + 500)
        health.issueProbe(input.token(), until, active.map { it.scope })
        return Lease(true, until)
    }

    /** An operator replaced the value behind the same environment variable. Old callbacks belong to the old epoch. */
    @Transactional
    fun credentialRotated(expectedEpoch: Long, resolveScope: () -> String?) {
        val scope = resolveScope() ?: missing()
        health.ensureScope(scope)
        val row = health.locked(listOf(scope)).single()
        if (row.epoch != expectedEpoch) throw ResponseStatusException(HttpStatus.CONFLICT, "Credential generation changed")
        val after = maxOf(health.dbNow() + policy.snapshotGrace.toMillis() + 250, row.leaseUntil)
        health.rotate(scope, after)
    }
}
