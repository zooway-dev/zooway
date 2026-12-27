package org.zooway.control.pricing.admin

import org.zooway.common.media.MediaPrepaidLimits
import org.zooway.control.catalog.EFFECTIVE_TEAM_MODELS
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.controlRow
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import org.zooway.control.pricing.cardRates
import org.zooway.control.pricing.cutoff
import org.zooway.control.pricing.fields
import org.zooway.control.pricing.mediaLimitJson
import org.zooway.control.pricing.quoteRules
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.jdbc.core.ColumnMapRowMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Component
internal class PricingAdminQuery(private val db: JdbcTemplate) {
    fun mediaLimits(): List<Map<String, Any?>> = db.query("""SELECT e.id,b.api,b.limits-'target' FROM catalog_endpoint e
        CROSS JOIN LATERAL jsonb_each(e.prepaid_media_limits) b(api,limits) ORDER BY e.id,b.api""") { row, _ ->
        mapOf("endpointId" to row.getString(1),"api" to row.getString(2),"limits" to mediaLimitJson.readTree(row.getString(3)))
    }
    fun mediaLimits(endpoint: String, api: String): MediaPrepaidLimits {
        val limits = db.queryForList("""SELECT (prepaid_media_limits->?::text)-'target' FROM catalog_endpoint
            WHERE id=?""", String::class.java, api, endpoint).singleOrNull() ?: missing()
        return mediaLimitJson.readValue(limits, MediaPrepaidLimits::class.java)
    }

    fun diagnosticAccess(team: UUID, model: String, currency: String, at: Instant): Boolean =
        db.queryForObject("""SELECT EXISTS (
            SELECT FROM $EFFECTIVE_TEAM_MODELS g JOIN account_team t ON t.id=g.team_id
            JOIN catalog_publication p ON p.public_model=g.model AND p.active AND NOT p.deleted
            LEFT JOIN billing_wallet w ON w.team_id=t.id AND NOT w.deleted
            WHERE g.diagnostic AND t.id=? AND t.expires_at>? AND g.model=? AND
                CASE WHEN t.billing_mode='PREPAID' THEN w.currency=? ELSE t.credit_limit<0 OR t.credit_currency=? END
            )""", Boolean::class.java, team, cutoff(at), model, currency, currency) == true

    private fun versionSource(resource: String): Pair<String,String> {
        val (table, column, parent) = when (resource) {
            "groups" -> Triple("pricing_group_version", "group_id", "pricing_group")
            "teams" -> Triple("pricing_team_terms", "team_id", "account_team")
            "cards" -> Triple("pricing_card_version", "card_id", "pricing_card")
            "endpoints" -> Triple("pricing_endpoint_version", "endpoint_id", "catalog_endpoint")
            "models" -> Triple("pricing_policy_version", "public_model", "catalog_publication")
            "diagnostics" -> Triple("pricing_diagnostic_version", "public_model", "catalog_publication")
            else -> badInput("Unknown pricing resource")
        }
        val parentId = if (column == "public_model") "public_model" else "id"
        val from = "FROM $table v JOIN $parent p ON p.$parentId=v.$column WHERE NOT v.deleted AND NOT p.deleted" +
            if (resource == "diagnostics") " AND v.team_id IN (SELECT diagnostic_team_id FROM operator_system_state WHERE singleton AND NOT deleted)" else ""
        return column to from
    }

    private fun resourceId(resource: String, key: String): Any =
        if (resource == "teams") try { UUID.fromString(key) } catch (_: IllegalArgumentException) { badInput("Invalid team ID") } else key

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun page(resource: String, key: String?, number: Int, size: Int): Map<String, Any> {
        val page = ControlListPage(number, size)
        val (column,from) = versionSource(resource)
        val args = listOfNotNull(key?.let { resourceId(resource,it) }).toTypedArray()
        val total = db.queryForObject("SELECT count(*) $from" + if (key == null) "" else " AND v.$column=?", Long::class.java,*args)!!
        val rows = if (page.offset >= total) emptyList() else versionRows(resource,key,from,column,page)
        return page.result(rows.map { row ->
            val result = controlRow(row)
            if (resource != "models") result else result + ("rules" to (row["rules"] as List<*>).map { rule ->
                @Suppress("UNCHECKED_CAST") controlRow(rule as Map<String,Any?>)
            })
        },total)
    }

    fun history(resource: String, key: String?): List<Map<String, Any?>> {
        val (column,from) = versionSource(resource)
        if (key == null) return db.queryForList("SELECT DISTINCT v.$column AS id $from ORDER BY id")
        return versionRows(resource,key,from,column,null)
    }

    private fun versionRows(resource: String, key: String?, from: String, column: String, page: ControlListPage?): List<Map<String,Any?>> {
        val args = listOfNotNull<Any>(key?.let { resourceId(resource,it) },page?.size,page?.offset)
        val rowMapper = ColumnMapRowMapper()
        val started = if (resource == "cards" || resource == "teams") ", v.effective_at <= statement_timestamp() AS started" else ""
        val sql = "SELECT v.*$started $from" + (if (key == null) "" else " AND v.$column=?") +
            " ORDER BY v.effective_at DESC,v.version_id" + if (page == null) "" else " LIMIT ? OFFSET ?"
        return db.query(sql, { row, index ->
            val fields = rowMapper.mapRow(row, index)
            fields.keys.removeIf { it.endsWith("_ref") }
            if (resource == "models") fields["rules"] = row.quoteRules().map { it.fields() }
            if (resource == "cards") {
                fields.remove("native_rates")
                fields["rates"] = row.cardRates().forDisplay()
            }
            fields.mapValues { (_, value) -> when (value) {
                is java.sql.Array -> (value.array as Array<*>).toList()
                is Timestamp -> value.toInstant()
                else -> value
            } }
        }, *args.toTypedArray())
    }
}
