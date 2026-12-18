package org.zooway.control.taskconcurrency

import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.providerTaskCount(key: String): Long = queryForObject("""SELECT count(*) FROM async_task_resource
    WHERE concurrency_provider_key<>'' AND concurrency_provider_key=? AND concurrency_released_at=TIMESTAMPTZ 'epoch'""", Long::class.java, key)!!

internal fun JdbcTemplate.providerOccupancy(endpoints: List<String>): Map<String,Double> = query("""
    WITH pods AS (SELECT in_flight,sampled_at FROM provider_concurrency_latest_pod
        WHERE seen_round>=floor(extract(epoch FROM now())/60)::bigint-1)
    SELECT e.id,least(1.0,(p.active + (SELECT count(*) FROM async_task_resource b
        WHERE b.concurrency_provider_key<>'' AND b.concurrency_provider_key=q.provider_concurrency_key
        AND b.concurrency_released_at=TIMESTAMPTZ 'epoch'))::float8 / q.total) AS busy
    FROM catalog_endpoint e JOIN provider_concurrency q USING(provider_concurrency_key)
    CROSS JOIN LATERAL (SELECT sum(coalesce((in_flight->>q.provider_concurrency_key)::bigint,0)) AS active
        FROM pods HAVING count(*)>0 AND bool_and(sampled_at<>TIMESTAMPTZ 'epoch')) p
    WHERE e.id=ANY(?) AND NOT e.deleted AND NOT q.deleted AND q.total>0""",
    { r, _ -> r.getString("id") to r.getDouble("busy") }, endpoints.toTypedArray()).toMap()

internal fun JdbcTemplate.providerLoanCount(key: String, now: Long): Long = queryForObject("""SELECT coalesce(sum(remaining),0)
    FROM provider_concurrency_grant WHERE provider_concurrency_key=? AND remaining>0 AND NOT deleted AND expires_at_ms>?""", Long::class.java, key, now)!!

internal fun JdbcTemplate.providerUnallocated(key: String, budget: Long, now: Long): Long =
    (budget - providerLoanCount(key, now) - providerTaskCount(key)).coerceAtLeast(0L)
