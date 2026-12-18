package org.zooway.control.providerconcurrency

import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.providerLimits(): Map<String, ProviderConcurrencyConfig> {
    val limits = linkedMapOf<String, ProviderConcurrencyConfig>()
    query("""WITH pods AS (SELECT pod_id,in_flight,sampled_at FROM provider_concurrency_latest_pod
          WHERE seen_round>=floor(extract(epoch FROM now())/60)::bigint-1)
        SELECT q.provider_concurrency_key,q.total,q.base_percent,q.grant_percent,
        ARRAY(SELECT e.id FROM catalog_endpoint e WHERE e.provider_concurrency_key<>'' AND e.provider_concurrency_key=q.provider_concurrency_key AND NOT e.deleted ORDER BY e.id),
        ARRAY(SELECT pod_id FROM pods ORDER BY pod_id),q.allocation_round,q.base_budget,
        (SELECT coalesce(sum(g.remaining),0) FROM provider_concurrency_grant g WHERE NOT g.deleted
            AND g.provider_concurrency_key=q.provider_concurrency_key AND g.expires_at_ms>extract(epoch FROM now())*1000),
        (SELECT count(*) FROM async_task_resource b WHERE b.concurrency_provider_key<>'' AND b.concurrency_provider_key=q.provider_concurrency_key AND b.concurrency_released_at=TIMESTAMPTZ 'epoch'),
        (SELECT CASE WHEN count(*)>0 AND bool_and(sampled_at<>TIMESTAMPTZ 'epoch')
            THEN sum(coalesce((in_flight->>q.provider_concurrency_key)::bigint,0)) END FROM pods),
        (SELECT min(sampled_at) FROM pods),q.allocation_round>=floor(extract(epoch FROM now())/60)::bigint-1
        FROM provider_concurrency q WHERE NOT q.deleted ORDER BY q.provider_concurrency_key""") { row ->
        val endpoints = (row.getArray(5).array as Array<*>).map { it as String }
        val pods = (row.getArray(6).array as Array<*>).toList()
        val jobs = row.getLong(10)
        val usage = mapOf("podIds" to pods, "pods" to pods.size, "allocationRound" to row.getLong(7),
            "baseAllocated" to if (row.getBoolean(13)) row.getInt(8) else 0, "mobileGranted" to row.getLong(9),
            "durableTasks" to jobs, "inFlight" to ((row.getObject(11) as? Number)?.let { it.toLong()+jobs } ?: -1L),
            "sampledAt" to (row.getTimestamp(12)?.toInstant() ?: java.time.Instant.EPOCH))
        limits[row.getString(1)] = ProviderConcurrencyConfig(row.getInt(2), row.getInt(3), row.getInt(4), endpoints, usage)
    }
    return limits
}

internal fun JdbcTemplate.poolBindings(resources: Map<String, *>): Map<String, String> {
    val endpoints = mutableMapOf<String, String>()
    query("""SELECT id,provider_concurrency_key FROM catalog_endpoint
        WHERE NOT deleted AND provider_concurrency_key<>''""") { row ->
        val key = row.getString(2)
        if (key in resources) endpoints[row.getString(1)] = key
    }
    return endpoints
}

internal fun JdbcTemplate.tasksOnly(key: String): Boolean =
    queryForObject("""SELECT coalesce(bool_and(c.protocols <@ ARRAY[
            'openai-batch','ark-video','dashscope-video','dashscope-image-async']::text[]),false)
            FROM catalog_endpoint c WHERE c.provider_concurrency_key<>'' AND c.provider_concurrency_key=? AND NOT c.deleted AND c.enabled""", Boolean::class.java, key) == true
