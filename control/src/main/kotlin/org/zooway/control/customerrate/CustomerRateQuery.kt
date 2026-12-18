package org.zooway.control.customerrate

import org.zooway.common.access.CustomerRates.Bound
import org.zooway.common.access.CustomerRates.Limits
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class CustomerRateQuery(private val db: JdbcTemplate) {
    fun activeTpm(): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM account_team WHERE NOT deleted AND customer_tpm_limit>0)
            OR EXISTS(SELECT FROM account_member m JOIN account_user u ON u.id=m.user_id JOIN account_team t ON t.id=m.team_id
                WHERE NOT m.deleted AND NOT u.deleted AND NOT t.deleted AND m.customer_tpm_limit>0)
            OR EXISTS(SELECT FROM account_api_key k JOIN account_team t ON t.id=k.team_id JOIN account_user u ON u.id=k.user_id
                WHERE NOT k.deleted AND NOT t.deleted AND NOT u.deleted AND k.expires_at>now() AND k.tpm_limit>0)""", Boolean::class.java) == true
}

// Allocation reads both sets on the publishing transaction's connection after locking the epoch.
internal fun JdbcTemplate.rateRules(): Map<String, Limits> =
    query("""SELECT 'team/'||id,customer_rpm_limit,customer_tpm_limit FROM account_team WHERE NOT deleted AND (customer_rpm_limit>0 OR customer_tpm_limit>0)
        UNION ALL SELECT 'member/'||team_id||'/'||user_id,customer_rpm_limit,customer_tpm_limit FROM account_member WHERE NOT deleted AND (customer_rpm_limit>0 OR customer_tpm_limit>0)
        UNION ALL SELECT 'key/'||id,rpm_limit,tpm_limit FROM account_api_key WHERE NOT deleted AND expires_at>statement_timestamp() AND (rpm_limit>0 OR tpm_limit>0)""") {
        r,_ -> r.getString(1) to Limits(r.getLong(2),r.getLong(3))
    }.toMap()

internal fun JdbcTemplate.rateBounds(): Map<String, Bound> =
    query("""SELECT e.id,m.context_window,m.max_output_tokens,
        coalesce((e.prepaid_media_limits #>> '{ark-video,maxVideoTokens}')::bigint,-1)
        FROM catalog_endpoint e JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted WHERE NOT e.deleted""") {
        r,_ -> r.getString(1) to Bound(r.getLong(2),r.getLong(3),r.getLong(4))
    }.toMap()
