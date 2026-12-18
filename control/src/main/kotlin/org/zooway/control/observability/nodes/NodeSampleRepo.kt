package org.zooway.control.observability.nodes

import org.zooway.common.observability.RuntimeNodeSample
import org.zooway.control.billing.ledger.recordRoutingOutput
import java.time.Instant
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class NodeSampleRepo(private val db: JdbcTemplate) {
    fun insert(rows: List<PreparedNodeSample>): List<RuntimeNodeSample> {
        val inserted = db.queryForList("""WITH samples AS (
                SELECT DISTINCT ON (boot,module,at) boot,module,at,body,ordinal
                FROM unnest(?::uuid[],?::text[],?::timestamptz[],?::text[]) WITH ORDINALITY i(boot,module,at,body,ordinal)
                ORDER BY boot,module,at,ordinal), fresh AS (
                INSERT INTO runtime_node_sample(boot_id,module,sampled_at,data)
                SELECT boot,module,at,body::jsonb FROM samples ORDER BY boot,module,at ON CONFLICT DO NOTHING
                RETURNING boot_id,module,sampled_at)
                SELECT s.ordinal FROM samples s JOIN fresh f ON (f.boot_id,f.module,f.sampled_at)=(s.boot,s.module,s.at)
                ORDER BY s.ordinal""", Int::class.java,
                rows.map { it.sample.bootId() }.toTypedArray(), rows.map { it.module }.toTypedArray(),
                rows.map { it.at.toString() }.toTypedArray(), rows.map { it.json }.toTypedArray())
        return inserted.map { rows[requireNotNull(it) - 1].sample }
    }

    // The existing transaction synchronization flushes routing samples in channel order before commit.
    fun recordRoutingOutput(endpoint: String, api: String, at: Instant, ms: Long) {
        db.recordRoutingOutput(endpoint, api, at, ms)
    }
}
