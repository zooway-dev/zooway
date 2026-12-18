package org.zooway.control.customerrate

import org.zooway.common.access.CustomerRates
import org.zooway.common.access.CustomerRates.Limits
import org.zooway.control.customerrate.CustomerRateAllocator.allowance
import org.zooway.control.customerrate.CustomerRateAllocator.share
import org.zooway.control.http.conflict
import java.time.Instant
import java.util.UUID
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.ObjectMapper

@Service
internal class CustomerRateManager(
    private val rates: CustomerRateRepo,
    private val tx: TransactionTemplate,
    private val json: ObjectMapper,
) {
    internal fun nowMs() = rates.nowMs()

    fun register(pod: CustomerRates.Heartbeat, url: String): String {
        val seen = Instant.ofEpochMilli(nowMs())
        // A heartbeat can refresh an existing binding without making (or changing) an address choice.
        return rates.refresh(pod, seen, url) ?: bindAddress(pod, url)
    }

    private fun bindAddress(pod: CustomerRates.Heartbeat, url: String): String = tx.execute {
        // First registration or first heartbeat of a new day can race on two Controls before either row exists.
        // Serialize the address choice for just this boot, and read the time after acquiring the lock.
        rates.lockNode(pod.boot)
        val seen = Instant.ofEpochMilli(nowMs())
        val previous = rates.previous(pod.boot, seen)
        val pinned = previous?.first?.ifEmpty { url } ?: url
        if (previous?.second == true || (pod.callbackUrl.isNotEmpty() && pinned != url))
            conflict("Different Gateway address for the same process")
        rates.bind(pod.boot, seen, pinned)
        pinned
    }

    fun window(pod: CustomerRates.Heartbeat, callbackAvailable: Boolean): CustomerRates.Snapshot {
        return tx.execute {
            var bucket = nowMs() / CustomerRates.WINDOW_MS
            var frozen = rates.read(bucket, json)
            if (frozen == null) {
                // Only Control publishers compete on a missing window. Re-read time and the committed allocation
                // after waiting so a slow publisher cannot issue two shares or miss the preceding window.
                rates.lockEpoch()
                bucket = nowMs() / CustomerRates.WINDOW_MS
                frozen = rates.read(bucket, json) ?: freeze(bucket)
            }
            val (owners, epoch) = frozen
            val index = owners.indexOf(pod.boot)
            val slices = epoch.grants.mapValues { (_, rule) ->
                Limits(share(rule.rpm, owners.size, index, bucket), share(rule.tpm, owners.size, index, bucket))
            }
            CustomerRates.Snapshot(bucket, nowMs(), slices, epoch.bounds, callbackAvailable)
        }
    }

    private fun freeze(bucket: Long): Pair<List<UUID>, RateEpoch> {
        val owners = rates.activeOwners(nowMs() - 25_000)
        val rules = rates.rules()
        val recent = rates.recent(bucket, json)
        val grants = rules.mapValues { (scope, rule) ->
            val prior = recent.mapNotNull { it[scope] }
            Limits(allowance(rule.rpm, bucket, prior.map { it.rpm }), allowance(rule.tpm, bucket, prior.map { it.tpm }))
        }
        val bounds = if (rules.values.any { it.tpm > 0 }) rates.bounds() else emptyMap()
        val epoch = RateEpoch(grants, bounds)
        rates.publish(bucket, owners, epoch, json)
        return owners to epoch
    }
}
