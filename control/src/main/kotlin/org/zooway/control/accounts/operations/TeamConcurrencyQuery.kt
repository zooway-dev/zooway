package org.zooway.control.accounts.operations

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.teamConcurrency(team: UUID): List<Map<String, Any?>> = queryForList("""
    SELECT r.scope,nullif(r.target,'') AS target,r.max_concurrent AS "maxConcurrent",
        CASE WHEN count(l.lease_id) FILTER (WHERE l.reusable AND
            (l.sampled_in_flight=-1 OR l.sampled_at=TIMESTAMPTZ 'epoch' OR l.sampled_at < statement_timestamp()-interval '45 seconds'))=0 THEN
            coalesce(sum(CASE WHEN l.reusable THEN least(l.sampled_in_flight,l.remaining) ELSE l.remaining END),0)
        ELSE -1 END AS "currentInFlight",
        CASE WHEN count(l.lease_id) FILTER (WHERE l.reusable AND l.sampled_at=TIMESTAMPTZ 'epoch')=0 THEN
            coalesce(min(l.sampled_at) FILTER (WHERE l.reusable),statement_timestamp())
        ELSE TIMESTAMPTZ 'epoch' END AS "sampledAt"
    FROM customer_concurrency_limit r LEFT JOIN customer_concurrency_lease l
        ON l.rule_id=r.rule_id AND NOT l.deleted AND l.remaining>0
        AND l.operation_expires_at_ms>floor(extract(epoch FROM statement_timestamp())*1000)::bigint
        AND l.expires_at_ms>floor(extract(epoch FROM statement_timestamp())*1000)::bigint
    WHERE r.team_id=? AND NOT r.deleted GROUP BY r.rule_id ORDER BY r.scope,r.target""", team)
