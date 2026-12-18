package org.zooway.control.accounts.access

import org.zooway.common.access.AccessSnapshot
import org.zooway.common.billing.PrepaidLease
import org.zooway.control.accounts.store.ACTIVE_KEY
import org.zooway.control.accounts.teams.poolPreferences
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.catalog.publicationEndpoints
import org.zooway.control.catalog.publishedEndpointAllowed
import org.zooway.control.catalog.teamBatchEndpoints
import org.zooway.control.customerconcurrency.store.customerConcurrencyLimits
import org.zooway.control.pricing.CURRENT_TEAM_TERMS
import org.zooway.control.routing.pools.businessPools
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

@Repository
internal class GatewayAccessQuery(private val db: JdbcTemplate, transactions: TransactionTemplate) {
    private val snapshotRead = TransactionTemplate(checkNotNull(transactions.transactionManager)).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    fun access(probeKey: () -> UUID, additionalHeaders: () -> List<String>): AccessSnapshot {
        val leases = PrepaidLease.enabled()
        val snapshot = snapshotRead.execute {
            // Gateway checks the deadline even on a cached snapshot. Keep the identity for Playground
            // so an expired team fails authentication instead of repeatedly refreshing a missing key.
            val keys = db.query("""SELECT k.digest,k.id,k.user_id,k.team_id,k.retry_enabled,k.affinity_enabled,k.revision,terms.group_id,
                nullif(least(k.expires_at,t.expires_at),'infinity'),k.allowed_models,nullif(k.rpm_limit,-1),(t.allow_protocol_conversion AND k.allow_protocol_conversion),k.allowed_ips,
                (k.rpm_limit>0)::int + 2*(p.customer_rpm_limit>0)::int + 4*(t.customer_rpm_limit>0)::int,
                (k.tpm_limit>0)::int + 2*(p.customer_tpm_limit>0)::int + 4*(t.customer_tpm_limit>0)::int,
                t.billing_mode='POSTPAID' AND t.credit_limit<0 AND k.budget_limit<0,
                t.billing_mode='PREPAID' AND t.prepaid_reserve_mode<>'strict' AND k.budget_limit<0 AND NOT k.diagnostic
                FROM account_api_key k JOIN account_team t ON t.id=k.team_id
                JOIN account_member p ON p.team_id=k.team_id AND p.user_id=k.user_id AND NOT p.deleted
                LEFT JOIN $CURRENT_TEAM_TERMS terms ON terms.team_id=k.team_id
                WHERE $ACTIVE_KEY AND k.expires_at>now()""") { r, _ ->
                r.getString(1) to AccessSnapshot.Client(r.getObject(2, UUID::class.java), r.getObject(3, UUID::class.java),
                    r.getObject(4, UUID::class.java), r.getBoolean(5), r.getBoolean(6), r.getLong(7), r.getString(8),
                    r.getTimestamp(9)?.toInstant(),(r.getArray(10).array as Array<*>).filterIsInstance<String>().toSet(),
                    r.getObject(11) as Int?, r.getBoolean(12), (r.getArray(13).array as Array<*>).filterIsInstance<String>().toSet(),
                    r.getInt(14), r.getInt(15), r.getBoolean(16) && r.getInt(15) == 0,
                    leases && r.getBoolean(17) && r.getInt(15) == 0)
            }.toMap()
            val models = db.query("SELECT team_id, model FROM $EFFECTIVE_TEAM_MODELS permitted") { r, _ ->
                r.getObject(1, UUID::class.java) to r.getString(2)
            }.groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }
            AccessSnapshot(keys, models, db.publicationEndpoints(), db.customerConcurrencyLimits(), db.businessPools(), db.poolPreferences(),
                probeKey(), additionalHeaders())
        }
        return checkNotNull(snapshot)
    }

    fun batchEndpoints(team: UUID, publicModel: String): List<String> {
        return db.query(teamBatchEndpoints("?", "?"), { row, _ -> row.getString(1) }, team, publicModel)
    }

    fun read(key: UUID, model: String, api: String, revision: Long, businessId: String): AccessSnapshot.Preference {
        val endpoint = db.queryForList("""SELECT a.endpoint FROM account_affinity a
            JOIN account_api_key k ON k.id=a.key_id AND k.revision=a.revision
            JOIN $EFFECTIVE_TEAM_MODELS m ON m.team_id=k.team_id AND m.model=a.model
                AND ${publishedEndpointAllowed("m.model", "a.api", "a.endpoint")}
            WHERE $ACTIVE_KEY AND NOT a.deleted AND k.affinity_enabled AND a.key_id=? AND a.model=? AND a.api=? AND a.revision=? AND a.business_id=?""",
            String::class.java, key, model, api, revision, businessId).singleOrNull()
        return AccessSnapshot.Preference(endpoint)
    }
}
