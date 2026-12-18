package org.zooway.control.billing.ledger

import org.zooway.control.config.DeploymentTime
import org.zooway.control.customerrate.markDirtyRateBuckets
import org.zooway.control.db.ReceiptRows
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

private data class FirstOutput(val at: Instant, val ms: Long)

/** A receipt batch may touch the same export bucket or endpoint many times. Publish once per key,
 * after the wallet and week manifest. All Controls acquire the derived rows in the same order. */
private class LedgerObservations(val db: JdbcTemplate) : TransactionSynchronization {
    val buckets = sortedSetOf<Long>()
    val channels = sortedMapOf<Pair<String,String>,MutableList<FirstOutput>>(compareBy({ it.first }, { it.second }))

    override fun beforeCommit(readOnly: Boolean) {
        val now = Instant.now()
        val oldest = DeploymentTime.startOfDay(now, 2).epochSecond / 10
        val kept = buckets.filter { it in oldest..(now.epochSecond / 10) }
        if (kept.isNotEmpty()) db.markDirtyRateBuckets(kept)
        val fresh = channels.flatMap { (channel,samples) ->
            samples.filter { !it.at.isBefore(now.minusSeconds(300)) && !it.at.isAfter(now) }.map {
                listOf(channel.first,channel.second,it.at.epochSecond*1_000_000+it.at.nano/1_000,it.ms)
            }
        }
        if (fresh.isEmpty()) return
        val incoming = ReceiptRows("text,text,bigint,bigint",fresh)
        // Aggregation yields a single update per channel, sorted before acquiring conflicting channel rows.
        db.update("""INSERT INTO routing_ttft_recent(endpoint_id,api,samples)
            SELECT ep,api,jsonb_agg(jsonb_build_array(at,ms) ORDER BY at DESC,pos) FROM (
                SELECT *,row_number() OVER(PARTITION BY ep,api ORDER BY at DESC,pos) rank
                FROM unnest(${incoming.bindings}) WITH ORDINALITY v(ep,api,at,ms,pos)) channel
            WHERE rank<=16 GROUP BY ep,api ORDER BY ep,api
            ON CONFLICT(endpoint_id,api) DO UPDATE SET deleted=false,last_update_time=statement_timestamp(),
            samples=(SELECT jsonb_agg(v ORDER BY at DESC,pos) FROM (
                SELECT v,(v->>0)::bigint at,pos FROM jsonb_array_elements(routing_ttft_recent.samples || excluded.samples)
                WITH ORDINALITY s(v,pos) ORDER BY at DESC,pos LIMIT 16) latest)""",*incoming.args)
    }
}

private fun JdbcTemplate.pendingObservations(): LedgerObservations {
    check(TransactionSynchronizationManager.isActualTransactionActive())
    return TransactionSynchronizationManager.getSynchronizations().filterIsInstance<LedgerObservations>().firstOrNull { it.db === this }
        ?: LedgerObservations(this).also(TransactionSynchronizationManager::registerSynchronization)
}

internal fun JdbcTemplate.dirtyRateBuckets(buckets: Collection<Long>) {
    if (buckets.isNotEmpty()) pendingObservations().buckets.addAll(buckets)
}

internal fun JdbcTemplate.recordRoutingOutput(endpoint: String, api: String, at: Instant, ms: Long) {
    if (endpoint.isEmpty() || api.isEmpty()) return
    pendingObservations().channels.getOrPut(endpoint to api) { mutableListOf() }.add(FirstOutput(at,ms))
}
