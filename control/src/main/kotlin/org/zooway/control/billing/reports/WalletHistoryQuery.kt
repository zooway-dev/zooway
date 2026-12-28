package org.zooway.control.billing.reports

import org.zooway.common.i18n.uiText
import org.zooway.control.billing.ledgerRequest
import org.zooway.control.billing.wallet.WalletView
import org.zooway.control.billing.wallet.walletView
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.listPage
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.http.label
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

private fun JdbcTemplate.teamHoldHistory(team: UUID, state: String?, window: HistoryWindow?, requestId: String? = null): WalletHistory {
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
    if (requestId != null) {
        clause += " AND ${ledgerRequest("h")}"
        args.add(label(requestId,128))
    } else if (!active) {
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

private const val ENTRY_COLUMNS = "e.kind,e.reference,e.request_id,w.currency,e.amount,e.reason,e.operator_id,e.create_time"
private const val ENTRY_ORDER = "e.create_time DESC,e.kind,e.reference,e.ledger_week"
private const val ENTRY_JOINS = """FROM billing_wallet_entry e JOIN billing_wallet w USING(team_id)
    WHERE e.team_id=? AND NOT e.deleted AND NOT w.deleted"""

private const val HOLD_COLUMNS = """h.request_id,h.hold_native_billing_id AS native_billing_id,h.hold_batch_parent AS batch_parent,
        h.hold_batch_custom_hash AS batch_custom_hash,h.hold_realtime_session AS realtime_session,h.hold_realtime_armed AS realtime_armed,
        h.hold_public_model AS public_model,h.hold_api AS api,h.hold_accepted_at AS accepted_at,h.hold_gateway_instance AS gateway_instance,
        w.currency,h.hold_amount AS amount,h.hold_state AS state,nullif(h.hold_reason,'') AS reason,coalesce(n.sale_status,h.sale_status) AS sale_status,
        h.hold_review_amount AS review_amount,h.hold_review_currency AS review_currency,h.hold_created_at AS create_time,
        h.hold_updated_at AS last_update_time"""
private const val HOLD_ORDER = "h.hold_created_at DESC,h.request_id,h.ledger_week"

private fun JdbcTemplate.entryHistory(team: UUID, window: HistoryWindow): WalletHistory {
    val range = walletHistory(window,"e","create_time")
    return WalletHistory(ENTRY_JOINS + range.clause, listOf(team) + range.args)
}

// Only an exact admin lookup spans both books. A postpaid receipt needs neither a prepaid
// wallet nor a posting week. The same reference can independently identify one row in each book.
private fun JdbcTemplate.entryByReference(team: UUID, page: ControlListPage, window: HistoryWindow?, reference: UUID): Map<String, Any> {
    val range = if (window == null) "" else " WHERE create_time>=? AND create_time<?"
    val rows = """FROM (
        SELECT $ENTRY_COLUMNS $ENTRY_JOINS AND e.kind='funding' AND e.reference=? AND e.ledger_week=(
            SELECT ledger_week FROM billing_reference_week WHERE kind='funding' AND reference=? AND NOT deleted)
        UNION ALL
        SELECT 'receipt',reference::text,'',currency,amount,reason,operator_id::text,create_time
        FROM billing_credit_receipt WHERE team_id=? AND reference=? AND NOT deleted
    ) postings$range"""
    val args = mutableListOf<Any>(team, reference.toString(), reference.toString(), team, reference)
    if (window != null) args.addAll(listOf(window.fromSql, window.toSql))
    return listPage(page, "SELECT count(*) $rows", "SELECT * $rows ORDER BY create_time DESC,kind", args)
}

private fun JdbcTemplate.walletRows(columns: String, order: String, filter: WalletHistory, limit: Int, offset: Int): List<Map<String, Any?>> {
    walletPage(limit, offset)
    return queryForList("SELECT $columns ${filter.clause} ORDER BY $order LIMIT ? OFFSET ?", *filter.args.toTypedArray(), limit, offset)
}

internal fun JdbcTemplate.walletEntries(team: UUID, limit: Int, offset: Int, window: HistoryWindow) =
    walletRows(ENTRY_COLUMNS, ENTRY_ORDER, entryHistory(team,window), limit, offset)

internal fun JdbcTemplate.walletReservations(team: UUID, state: String?, limit: Int, offset: Int, window: HistoryWindow?) =
    walletRows(HOLD_COLUMNS, HOLD_ORDER, teamHoldHistory(team,state,window), limit, offset)

private fun JdbcTemplate.historyPage(page: ControlListPage, columns: String, order: String, filter: WalletHistory) =
    listPage(page,"SELECT count(*) ${filter.clause}","SELECT $columns ${filter.clause} ORDER BY $order",filter.args)

internal fun JdbcTemplate.walletEntryPage(team: UUID, page: ControlListPage, window: HistoryWindow?, reference: UUID? = null) =
    if (reference == null) historyPage(page,ENTRY_COLUMNS,ENTRY_ORDER,entryHistory(team,requireNotNull(window)))
    else entryByReference(team,page,window,reference)

internal fun JdbcTemplate.walletHoldPage(team: UUID, state: String?, page: ControlListPage, window: HistoryWindow?, requestId: String? = null) =
    historyPage(page,HOLD_COLUMNS,HOLD_ORDER,teamHoldHistory(team,state,window,requestId))

private fun walletPage(limit: Int, offset: Int) {
    if (limit !in 1..200 || offset < 0) badInput("Expected limit 1..200 and a nonnegative offset")
}

internal data class WalletHistoryPage(val page: Int? = null, val size: Int? = null, val limit: Int? = null, val offset: Int? = null) {
    fun numbered(exact: Boolean): ControlListPage? {
        if (page == null && size == null && !exact) return null
        if (limit != null || offset != null) badInput(uiText("wallet.pageConflict"))
        return ControlListPage(page ?: 1, size ?: 50)
    }
}

@Repository
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
internal class WalletHistoryQuery(private val db: JdbcTemplate) {
    fun adminWallet(team: UUID): WalletView {
        val wallet = db.walletView(team).forDisplay()
        if (wallet.prepaid) return wallet
        // The audit attempt starts before the team lock and may finish after another change.
        // Order by the actual team update, and never substitute an older, unmatched limit.
        val before = db.query("""SELECT summary->>'previousCreditLimit' FROM (
            SELECT summary FROM operator_audit WHERE team_id=? AND team_id<>'00000000-0000-0000-0000-000000000000'
                AND NOT deleted AND action='wallet.terms_updated' AND summary->>'creditChangedAt' IS NOT NULL
            ORDER BY (summary->>'creditChangedAt')::timestamptz DESC,id DESC LIMIT 1
        ) latest WHERE (summary->>'creditLimit')::numeric=? AND summary->>'currency'=?""",
            { row,_ -> row.getString(1) }, team, wallet.creditLimit, wallet.creditCurrency).singleOrNull()
        return wallet.copy(previousCreditLimit = before)
    }

    fun adminEntries(team: UUID, paging: WalletHistoryPage, from: Instant?, to: Instant?, reference: UUID?): Any {
        val page = paging.numbered(reference != null)
        if (page == null) return entries(team,paging.limit ?: 50,paging.offset ?: 0,HistoryWindow.require(from,to))
        val window = if (reference != null && from == null && to == null) null else HistoryWindow.require(from,to)
        return db.walletEntryPage(team,page,window,reference)
    }

    fun adminReservations(team: UUID, state: String?, paging: WalletHistoryPage, from: Instant?, to: Instant?, requestId: String?): Any {
        val page = paging.numbered(requestId != null)
        val window = if (requestId != null && from == null && to == null) null else reservationWindow(state,from,to)
        if (page == null) return reservations(team,state,paging.limit ?: 50,paging.offset ?: 0,window)
        return db.walletHoldPage(team,state,page,window,requestId)
    }

    fun entries(team: UUID, limit: Int, offset: Int, window: HistoryWindow): List<Map<String, Any?>>
        = db.walletEntries(team, limit, offset, window)

    fun reservations(team: UUID, state: String?, limit: Int, offset: Int, window: HistoryWindow?): List<Map<String, Any?>>
        = db.walletReservations(team, state, limit, offset, window)
}
