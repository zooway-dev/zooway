package org.zooway.control.pricing

import org.zooway.common.i18n.uiText
import org.zooway.control.http.ControlProblem
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate

internal enum class PriceChange { TEAM, GROUP, MODEL, SALE_ENDPOINT, PURCHASE_ENDPOINT, CARD, DIAGNOSTIC }
internal data class LeasedPrice(val team: UUID, val model: String, val endpoints: List<String>, val quotedAt: Instant, val until: Instant)

internal data class PublishedCard(val versionId: UUID, val currency: String, val rates: Rates, val multiplier: BigDecimal)

internal fun JdbcTemplate.publicationTime(): Instant =
    queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()

internal fun JdbcTemplate.activePriceIds(table: String, ids: List<String>) =
    queryForList("SELECT id FROM $table WHERE id IN (${ids.joinToString { "?" }}) AND NOT deleted",
        String::class.java, *ids.toTypedArray()).toSet()

internal fun JdbcTemplate.publishedCards(ids: Collection<String>, effectiveAt: Instant?): Map<String, PublishedCard> {
    if (ids.isEmpty()) return emptyMap()
    return query("""SELECT c.id,v.version_id,v.currency,v.cache_hit,v.cache_miss,v.cache_write,v.cache_write_1h,
        v.output,v.native_rates,v.multiplier FROM pricing_card c JOIN LATERAL (
            SELECT * FROM pricing_card_version v WHERE v.card_id=c.id AND NOT v.deleted
            AND v.effective_at<=coalesce(?::timestamptz,statement_timestamp()) ORDER BY v.effective_at DESC LIMIT 1
        ) v ON true WHERE NOT c.deleted AND c.id=ANY(?::text[])""", { row,_ ->
        row.getString("id") to PublishedCard(row.getObject("version_id",UUID::class.java),row.getString("currency"),
            row.cardRates(),row.getBigDecimal("multiplier"))
    },effectiveAt?.let(Timestamp::from),ids.toTypedArray()).toMap()
}

internal fun JdbcTemplate.requireSchedulablePrice(start: Instant, change: PriceChange, id: String, affected: (LeasedPrice) -> Boolean) {
    val scope = when (change) {
        PriceChange.TEAM -> " AND team_id=?::uuid"
        PriceChange.MODEL -> " AND public_model=?"
        PriceChange.SALE_ENDPOINT, PriceChange.PURCHASE_ENDPOINT -> " AND ?=ANY(endpoints)"
        else -> ""
    }
    val args: Array<Any> = if (scope.isEmpty()) arrayOf(cutoff(start)) else arrayOf(cutoff(start),id)
    val windows = query("""SELECT team_id,public_model,endpoints,quote_at,valid_until FROM billing_prepaid_lease
        WHERE NOT forced AND NOT deleted AND amount>transferred+released AND returned<0 AND valid_until>? $scope
        ORDER BY valid_until DESC""", { r,_ -> LeasedPrice(r.getObject(1,UUID::class.java),r.getString(2),
        (r.getArray(3).array as Array<*>).map { it as String },r.getTimestamp(4).toInstant(),r.getTimestamp(5).toInstant()) },*args)
    val latest = windows.firstOrNull(affected)?.until ?: return
    val problem = ControlProblem(HttpStatus.CONFLICT,"PREPAID_LEASE_PRICE_WINDOW","effectiveAt",
        uiText("pricing.leases", latest))
    problem.body.setProperty("earliestEffectiveAt",latest.toString())
    throw problem
}
