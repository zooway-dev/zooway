package org.zooway.control.billing.reports

import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

/** Build from typed dates only. Literal week keys let PG prune the actual leaves at plan
 * time on both custom and generic prepared plans. The caller reads the manifest and rows in
 * one repeatable snapshot, so a late posting cannot appear before its partition is included. */
internal fun JdbcTemplate.historyWeeks(window: HistoryWindow): String {
    val start = window.from.atZone(UTC).toLocalDate()
    val end = window.to.minusNanos(1).atZone(UTC).toLocalDate()
    val first = start.with(java.time.DayOfWeek.MONDAY)
    val last = end.with(java.time.DayOfWeek.MONDAY)
    val weeks = generateSequence(first) { it.plusWeeks(1) }.takeWhile { it <= last }.toMutableList()
    weeks += query("""SELECT ledger_week FROM billing_ledger_week m
        WHERE NOT archived AND ledger_week NOT BETWEEN ? AND ?
          AND EXISTS (SELECT FROM unnest(m.history_extra_days) d WHERE d BETWEEN ? AND ?)""",
        { row, _ -> row.getObject(1, LocalDate::class.java) }, first,last,start,end)
    return weeks.joinToString(",", "(", ")") { "DATE '$it'" }
}

internal fun reservationWindow(state: String?, from: Instant?, to: Instant?): HistoryWindow? {
    if (state in setOf("held","review") && from == null && to == null) return null
    return HistoryWindow.require(from,to)
}

internal data class WalletHistory(val clause: String, val args: List<Any>)

internal fun JdbcTemplate.walletHistory(window: HistoryWindow?, alias: String, time: String): WalletHistory {
    if (window == null) return WalletHistory("", emptyList())
    return WalletHistory(" AND $alias.ledger_week IN ${historyWeeks(window)} AND $alias.$time>=? AND $alias.$time<?",
        listOf(window.fromSql,window.toSql))
}

private const val HOLD_JOINS = """
    FROM billing_request h JOIN billing_wallet w ON w.team_id=h.hold_team_id AND NOT w.deleted
    LEFT JOIN billing_reference_week ref ON ref.kind='request' AND ref.reference=h.hold_native_billing_id
    LEFT JOIN LATERAL (SELECT request_id,sale_status,deleted FROM billing_request native
        WHERE native.ledger_week=ref.ledger_week AND native.request_id=h.hold_native_billing_id LIMIT 1) n
        ON h.hold_native_billing_id<>''
    WHERE h.hold_team_id=? AND (h.hold_wallet_backed OR h.hold_lease_id<>'00000000-0000-0000-0000-000000000000')
        AND h.hold_state<>'none' AND NOT h.hold_deleted AND NOT h.deleted
        AND (h.hold_native_billing_id='' OR (n.request_id IS NOT NULL AND NOT n.deleted))
"""

internal fun JdbcTemplate.teamHoldHistory(team: UUID, state: String?, window: HistoryWindow?): WalletHistory {
    val active = state == "held" || state == "review"
    if (state != null && !active && state !in setOf("released","settled")) badInput("Unknown reservation state")
    val range = walletHistory(window,"h","hold_created_at")
    val args = mutableListOf<Any>(team)
    var clause = HOLD_JOINS
    if (active) clause += " AND h.hold_state IN ('held','review')"
    if (state != null) {
        clause += " AND h.hold_state=?"
        args.add(state)
    }
    if (!active) {
        requireNotNull(window)
        // A release before admission or an independent native settlement need not have the sale's team/date.
        // Normal rows use the team/time index; the sparse exception index covers the other owners and days.
        val exception = "(h.hold_team_id<>h.team_id OR (h.hold_created_at AT TIME ZONE 'UTC')::date<>(h.accepted_at AT TIME ZONE 'UTC')::date)"
        val open = if (state == null) " OR (h.hold_team_id=? AND h.hold_state IN ('held','review'))" else ""
        clause += """ AND ((h.team_id=? AND h.accepted_at>=? AND h.accepted_at<? AND NOT $exception)
            OR (h.hold_team_id=? AND h.hold_state IN ('settled','released') AND $exception)$open)"""
        val utc = java.time.ZoneOffset.UTC
        val first = window.from.atZone(utc).toLocalDate()
        val end = window.to.minusNanos(1).atZone(utc).toLocalDate().plusDays(1)
        args.addAll(listOf(team,Timestamp.from(first.atStartOfDay(utc).toInstant()),Timestamp.from(end.atStartOfDay(utc).toInstant()),team))
        if (state == null) args.add(team)
    }
    return WalletHistory(clause+range.clause,args+range.args)
}

internal fun JdbcTemplate.walletEntries(team: UUID, limit: Int, offset: Int, window: HistoryWindow): List<Map<String, Any?>> {
    walletPage(limit, offset)
    val filter = walletHistory(window,"e","create_time")
    return queryForList("""SELECT e.kind,e.reference,e.request_id,w.currency,e.amount,e.reason,e.operator_id,e.create_time
        FROM billing_wallet_entry e JOIN billing_wallet w USING(team_id) WHERE e.team_id=? AND NOT e.deleted AND NOT w.deleted
        ${filter.clause} ORDER BY e.create_time DESC,e.kind,e.reference LIMIT ? OFFSET ?""", team, *filter.args.toTypedArray(), limit, offset)
}

internal fun JdbcTemplate.walletReservations(team: UUID, state: String?, limit: Int, offset: Int, window: HistoryWindow?): List<Map<String, Any?>> {
    walletPage(limit, offset)
    val filter = teamHoldHistory(team,state,window)
    return queryForList("""SELECT h.request_id,h.hold_native_billing_id AS native_billing_id,h.hold_batch_parent AS batch_parent,
        h.hold_batch_custom_hash AS batch_custom_hash,h.hold_realtime_session AS realtime_session,h.hold_realtime_armed AS realtime_armed,
        h.hold_public_model AS public_model,h.hold_api AS api,h.hold_accepted_at AS accepted_at,h.hold_gateway_instance AS gateway_instance,
        w.currency,h.hold_amount AS amount,h.hold_state AS state,nullif(h.hold_reason,'') AS reason,coalesce(n.sale_status,h.sale_status) AS sale_status,
        h.hold_review_amount AS review_amount,h.hold_review_currency AS review_currency,h.hold_created_at AS create_time,
        h.hold_updated_at AS last_update_time ${filter.clause}
        ORDER BY h.hold_created_at DESC,h.request_id LIMIT ? OFFSET ?""", *filter.args.toTypedArray(), limit, offset)
}

private fun walletPage(limit: Int, offset: Int) {
    if (limit !in 1..200 || offset < 0) badInput("Expected limit 1..200 and a nonnegative offset")
}

@Repository
internal class WalletHistoryQuery(private val db: JdbcTemplate) {
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun entries(team: UUID, limit: Int, offset: Int, window: HistoryWindow): List<Map<String, Any?>>
        = db.walletEntries(team, limit, offset, window)

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun reservations(team: UUID, state: String?, limit: Int, offset: Int, window: HistoryWindow?): List<Map<String, Any?>>
        = db.walletReservations(team, state, limit, offset, window)
}
