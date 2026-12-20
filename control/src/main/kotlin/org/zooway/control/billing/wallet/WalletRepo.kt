package org.zooway.control.billing.wallet

import org.zooway.common.i18n.uiText
import org.zooway.common.billing.PrepaidLease
import org.zooway.common.billing.WalletReservation
import org.zooway.control.billing.Adjustment
import org.zooway.control.billing.ledger.HoldRelease
import org.zooway.control.billing.ledger.RELEASE_BATCH_ROWS
import org.zooway.control.billing.ledger.WalletHold
import org.zooway.control.billing.ledger.billingWeek
import org.zooway.control.billing.ledger.prepaidLeaseWeek
import org.zooway.control.billing.ledger.releaseHolds
import org.zooway.control.billing.ledger.requireOpenBillingWeek
import org.zooway.control.billing.ledger.writeLedgerHistory
import org.zooway.control.billing.task.activeFileTask
import org.zooway.control.billing.task.hasPendingMediaTask
import org.zooway.control.catalog.endpointContextWindow
import org.zooway.control.db.ReceiptRows
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.zooway.control.pricing.PrepaidChatQuote
import org.zooway.control.pricing.lockLeaseQuotation
import org.zooway.control.slots.checkPrepaidSlot
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.core.Ordered
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.web.server.ResponseStatusException

@Repository
internal class WalletRepo(private val db: JdbcTemplate) {
    fun collectInReceipt(leases: Set<UUID>) = WalletPostings.collectInReceipt(db, leases)

    fun possibleOwners(teams: Collection<UUID>) = WalletPostings.possibleOwners(db, teams)

    fun flushReceipt() = WalletPostings.flushReceipt(db)

    fun createPersonal(team: UUID, currency: String) {
        db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?,?)", team, currency)
    }

    fun currencies(teams: List<UUID>): Map<UUID,String> =
        db.query("""SELECT team_id,currency FROM billing_wallet WHERE team_id=ANY(?) AND NOT deleted
            ORDER BY team_id FOR UPDATE""", { row, _ -> row.getObject(1,UUID::class.java) to row.getString(2) },
            teams.toTypedArray()).toMap()

    fun credit(team: UUID, currency: String, order: UUID, kind: String, amount: BigDecimal) {
        require(amount.signum() > 0 && kind in setOf("recharge", "bonus", "referral_bonus", "checkin_bonus"))
        val week = db.billingWeek(kind,order.toString(),Instant.now())
        db.requireOpenBillingWeek(week)
        // Recharge holds its order lock. Check-in first claims its unique (user, day) in this transaction.
        val added = db.writeLedgerHistory("create_time", """INSERT INTO billing_wallet_entry
            (ledger_week,team_id,kind,reference,amount,reason,operator_id) VALUES (?,?,?,?,?,?,'SYSTEM')
            ON CONFLICT DO NOTHING""", week,team,kind,order.toString(),amount,if (kind == "checkin_bonus") "Daily check-in" else "Online recharge: $kind")
        if (added != 1) conflict(uiText("wallet.conflict"))
        if (db.update("""UPDATE billing_wallet SET balance=balance+?,last_update_time=clock_timestamp()
                WHERE team_id=? AND currency=? AND NOT deleted""", amount,team,currency) != 1)
            conflict(uiText("wallet.wrongCurrency"))
    }

    fun view(team: UUID) = db.walletView(team)
    fun hasOtherExposure(team: UUID, creditCurrency: String) = db.hasOtherExposure(team, creditCurrency)
    fun openWallet(team: UUID, currency: String?) {
        db.update("INSERT INTO billing_wallet(team_id,currency) VALUES (?,?) ON CONFLICT DO NOTHING", team, currency ?: "CNY")
    }

    fun bookFunding(team: UUID, kind: String, entry: UUID, amount: BigDecimal, reason: String, actor: UUID?): Int {
        val week = db.billingWeek(kind,entry.toString(),Instant.now())
        db.requireOpenBillingWeek(week)
        val added = db.writeLedgerHistory("create_time", """INSERT INTO billing_wallet_entry(ledger_week,team_id,kind,reference,amount,reason,operator_id)
            VALUES (?,?,?,?,?,?,?) ON CONFLICT DO NOTHING""", week,team, kind, entry.toString(), amount, reason, actor?.toString() ?: "SYSTEM")
        if (added == 0) {
            val same = db.queryForObject("""SELECT EXISTS(SELECT FROM billing_wallet_entry WHERE team_id=?
                AND kind=? AND reference=? AND amount=? AND reason=?)""", Boolean::class.java, team, kind, entry.toString(), amount, reason)
            if (same != true) conflict("Funding reference already belongs to a different entry")
        } else if (db.update("""UPDATE billing_wallet SET last_update_time=clock_timestamp(), balance=balance+? WHERE team_id=? AND NOT deleted
            AND balance+?>=reserved""", amount, team, amount) == 0) throw WalletFundsUnavailable()
        return added
    }

    fun admissionTerms(team: UUID) = db.admissionTerms(team)
    fun walletKeyPolicy(key: UUID, team: UUID) = db.walletKeyPolicy(key, team)
    fun hasBudget(team: UUID) = db.hasBudget(team)
    fun usedBudget(key: UUID, period: String, currency: String, accepted: Timestamp) =
        db.keyBudgetUsed(key, period, currency, accepted)
    fun modelWindow(endpoint: String) = db.endpointContextWindow(endpoint)
    fun pendingMedia(request: UUID?) = db.hasPendingMediaTask(request)
    fun activeBatch(id: String) = db.activeFileTask(id)

    fun freezeBalance(team: UUID, amount: BigDecimal) {
        if (db.update("""UPDATE billing_wallet SET last_update_time=clock_timestamp(),reserved=reserved+?
            WHERE team_id=? AND NOT deleted AND balance-reserved>=?""",amount,team,amount)==0) throw WalletFundsUnavailable()
    }

    fun postReleased(amounts: List<Pair<UUID, BigDecimal>>) = db.postReleased(amounts)

    fun postSale(hold: WalletHold, billWeek: LocalDate, billingId: String, amount: BigDecimal): Boolean {
        if (hold.walletBacked) WalletPostings.post(db, hold.team, amount, hold.amount)
        else {
            WalletPostings.prepareLateDebit(db,hold.team)
            if (db.update("""UPDATE billing_wallet SET balance=balance-?,last_update_time=clock_timestamp()
                WHERE team_id=? AND NOT deleted AND balance-reserved>=?""",amount,hold.team,amount)!=1)
                return false
        }
        WalletPostings.recordSale(db,billWeek,hold.team,billingId,hold.request,amount)
        return true
    }

    /** An accounting adjustment applies to cash only if the original customer charge was actually posted to this wallet. */
    fun postWalletAdjustment(request: String, id: UUID, correction: Adjustment, actor: UUID) {
        val team = db.queryForList("""SELECT team_id FROM billing_wallet_entry WHERE kind='sale' AND reference=? AND NOT deleted""",
            UUID::class.java, request).singleOrNull() ?: return
        val delta = correction.amount.negate()
        if (db.update("""UPDATE billing_wallet SET balance=balance+?,last_update_time=clock_timestamp() WHERE team_id=? AND currency=? AND NOT deleted
            AND balance+?>=reserved""", delta, team, correction.currency, delta) == 0) {
            conflict("Customer adjustment would spend funds reserved by another request")
        }
        val week = db.billingWeek("adjustment",id.toString(), Instant.now())
        db.requireOpenBillingWeek(week)
        db.writeLedgerHistory("create_time", """INSERT INTO billing_wallet_entry(ledger_week,team_id,kind,reference,request_id,amount,reason,operator_id)
            VALUES (?,?,'adjustment',?,?,?,?,?)""",week,team, id.toString(), request, delta, correction.reason.trim(),actor.toString())
    }

    fun checkLeaseSlot(holder: String, epoch: Long, fence: String?) = db.checkPrepaidSlot(holder, epoch, fence)

    fun lockLeaseQuotation() = db.lockLeaseQuotation()

    fun leaseTime(holder: String, currency: String, lockPod: Boolean): Instant {
        if (lockPod) db.queryForList(
            "SELECT pg_advisory_xact_lock(hashtextextended(?, 1731))", "$holder/$currency")
        return db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()
    }

    fun lockLeaseBalance(team: UUID): BigDecimal = db.queryForObject("""SELECT balance-reserved FROM billing_wallet
            WHERE team_id=? AND NOT deleted FOR NO KEY UPDATE""", BigDecimal::class.java, team)!!

    fun replayLease(id: UUID, week: LocalDate, holder: String, epoch: Long, team: UUID,
                    input: WalletReservation.Request, endpoints: List<String>, requested: Long,
                    now: Instant, closed: () -> PrepaidLease.Grant): PrepaidLease.Grant? =
        db.query("SELECT * FROM billing_prepaid_lease WHERE ledger_week=? AND id=?", { r,_ ->
            if (r.getLong("holder_epoch") != epoch || r.getString("holder") != holder || r.getObject("team_id") != team || r.getString("public_model") != input.publicModel()
                || r.getString("api") != input.api() || (r.getArray("endpoints").array as Array<*>).toList() != endpoints
                || r.getLong("requested_output") != requested) conflict("Lease ID belongs to another request shape")
            if (r.getBigDecimal("returned").signum() >= 0 || r.getBoolean("forced") || !now.isBefore(r.getTimestamp("valid_until").toInstant()))
                return@query closed()
            if (!coversChatInput(input, r.getLong("max_input"), db::endpointContextWindow)) conflict("Chat input exceeds the existing lease")
            grant(r,now)
        }, week,id).singleOrNull()

    private fun grant(row: ResultSet, serverTime: Instant) = PrepaidLease.Grant("leased",row.getObject("id",UUID::class.java),
        row.getString("currency"),row.getBigDecimal("amount"),row.getBigDecimal("per_request"),row.getLong("max_output"),
        row.getTimestamp("valid_until").toInstant(),serverTime)

    fun leaseExposure(team: UUID, holder: String) = db.query("""SELECT count(*),coalesce(sum(amount-transferred-released),0)
        FROM billing_prepaid_lease WHERE team_id=? AND holder=? AND $OUTSTANDING_LEASE""",
        { r,_ -> r.getInt(1) to r.getBigDecimal(2) },team,holder).single()

    fun podExposure(holder: String, currency: String): BigDecimal =
        db.queryForObject("""SELECT coalesce(sum(amount-transferred-released),0) FROM billing_prepaid_lease
                WHERE holder=? AND currency=? AND $OUTSTANDING_LEASE""",BigDecimal::class.java,holder,currency)!!

    /** Called after an insufficient strict reserve rolled back, or under the issuing transaction's wallet lock. */
    fun requestRecall(team: UUID): Boolean = db.update("""UPDATE billing_wallet SET lease_recall_at=clock_timestamp(),
        last_update_time=clock_timestamp() WHERE team_id=? AND EXISTS (SELECT FROM billing_prepaid_lease
        WHERE team_id=? AND returned<0 AND $OUTSTANDING_LEASE)""",team,team)>0

    fun storeLease(id: UUID, team: UUID, holder: String, week: LocalDate, currency: String,
                   input: WalletReservation.Request, endpoints: List<String>, requested: Long,
                   quote: PrepaidChatQuote, amount: BigDecimal, now: Instant, until: Instant, grace: Duration, epoch: Long) {
        db.update("""INSERT INTO billing_prepaid_lease(id,team_id,holder,ledger_week,currency,public_model,api,endpoints,
            requested_output,max_input,max_output,per_request,amount,quote_at,valid_until,recover_at,holder_epoch)
            VALUES (?,?,?,?,?,?,?,?::text[],?,?,?,?,?,?,?,?,?)""",id,team,holder,week,currency,input.publicModel(),input.api(),
            endpoints.toTypedArray(),requested,quote.maxInputTokens,quote.maxOutputTokens,quote.amount,amount,Timestamp.from(now),
            Timestamp.from(until),Timestamp.from(until.plus(grace)),epoch)
        check(db.update("""UPDATE billing_wallet SET reserved=reserved+?,last_update_time=clock_timestamp()
            WHERE team_id=? AND NOT deleted AND balance-reserved>=?""",amount,team,amount)==1)
    }

    fun recalledLeases(holder: String, epoch: Long): List<UUID?> =
        db.queryForList("""SELECT l.id FROM billing_prepaid_lease l
            JOIN billing_wallet w ON w.team_id=l.team_id JOIN account_team t ON t.id=l.team_id
            WHERE l.holder=? AND l.holder_epoch=? AND NOT l.deleted AND NOT l.forced AND l.returned<0 AND l.amount>l.transferred+l.released
            AND (NOT ? OR t.billing_mode<>'PREPAID' OR t.prepaid_reserve_mode='strict' OR w.lease_recall_at>=l.quote_at
            OR l.valid_until<=clock_timestamp()) ORDER BY l.id""", UUID::class.java, holder, epoch, PrepaidLease.enabled())

    fun lockReturningLeases(week: LocalDate, holder: String, epoch: Long, ids: List<UUID>): List<ClosingLease> =
        db.query("""SELECT id,team_id,holder,currency,ledger_week,returned,forced,
            amount-transferred AS returnable,amount-transferred-released AS remaining
            FROM billing_prepaid_lease WHERE ledger_week=? AND holder=? AND holder_epoch=? AND id=ANY(?::uuid[]) AND NOT deleted
            ORDER BY id FOR UPDATE""", { row, _ -> ClosingLease(row) }, week, holder, epoch, ids.toTypedArray())

    fun returnLeases(releases: List<Array<Any>>) {
        db.batchUpdate("""UPDATE billing_prepaid_lease SET returned=?,released=released+?,
            last_update_time=clock_timestamp() WHERE ledger_week=? AND id=?""", releases)
    }

    fun lockExpiredLeases(): List<ClosingLease> =
        db.query("""SELECT id,team_id,holder,currency,ledger_week,returned,forced,
                amount-transferred AS returnable,amount-transferred-released AS remaining
                FROM billing_prepaid_lease WHERE $OUTSTANDING_LEASE AND recover_at<=clock_timestamp()
                ORDER BY recover_at,ledger_week,id LIMIT 256 FOR UPDATE SKIP LOCKED""", { row, _ -> ClosingLease(row) })

    fun forceLeaseRelease(due: List<ClosingLease>) {
        db.batchUpdate("""UPDATE billing_prepaid_lease SET forced=true,released=released+?,
                    last_update_time=clock_timestamp() WHERE ledger_week=? AND id=?""",
            due.map { arrayOf<Any>(it.remaining, it.week, it.id) })
    }

    fun postLeaseRelease(team: UUID, amount: BigDecimal) = WalletPostings.post(db, team, BigDecimal.ZERO, amount)

    fun transferLease(week: LocalDate, id: UUID, amount: BigDecimal) = WalletPostings.transfer(db, week, id, amount)

    fun receiptLeases(week: LocalDate, ids: Set<UUID>) =
        db.queryForList("""SELECT * FROM billing_prepaid_lease WHERE ledger_week=? AND id=ANY(?::uuid[])
            AND NOT deleted""",week,ids.toTypedArray()).associateBy { it["id"] as UUID }

    fun issueRedemptionCodes(rows: List<Array<Any?>>) {
        db.batchUpdate("INSERT INTO redemption_code(id,code,label,amount,currency,expires_at) VALUES (?,?,?,?,?,?)", rows)
    }

    fun revokeRedemptionCode(key: String): UUID? = db.queryForList("""UPDATE redemption_code SET last_update_time=clock_timestamp(), revoked_at=coalesce(nullif(revoked_at,TIMESTAMPTZ 'epoch'),statement_timestamp())
            WHERE code=? AND NOT deleted AND redeemed_at=TIMESTAMPTZ 'epoch' RETURNING id""", UUID::class.java, key).singleOrNull()

    fun redeemCode(team: UUID, user: UUID, key: String): Map<String,Any?>? =
        db.queryForList("""UPDATE redemption_code SET last_update_time=clock_timestamp(), redeemed_team=?,redeemed_user=?,redeemed_at=statement_timestamp()
            WHERE code=? AND NOT deleted AND revoked_at=TIMESTAMPTZ 'epoch' AND redeemed_at=TIMESTAMPTZ 'epoch'
              AND (expires_at=TIMESTAMPTZ 'epoch' OR expires_at>clock_timestamp()) RETURNING id,label,amount,currency""", team, user, key).singleOrNull()
}

private const val OUTSTANDING_LEASE = "NOT forced AND NOT deleted AND amount>transferred+released"

internal class ClosingLease(row: ResultSet) {
    val id: UUID = row.getObject("id", UUID::class.java)
    val team: UUID = row.getObject("team_id", UUID::class.java)
    val week: LocalDate = row.getObject("ledger_week", LocalDate::class.java)
    val holder: String = row.getString("holder")
    val currency: String = row.getString("currency")
    val returned: BigDecimal = row.getBigDecimal("returned")
    val forced = row.getBoolean("forced")
    val returnable: BigDecimal = row.getBigDecimal("returnable")
    val remaining: BigDecimal = row.getBigDecimal("remaining")
}

/** Receipts own the request locks and individual ledger entries. Only additive wallet totals can be combined. */
internal class WalletPostings private constructor(private val db: JdbcTemplate, private val leases: MutableSet<UUID>) : TransactionSynchronization {
    private data class Delta(var debit: BigDecimal = BigDecimal.ZERO, var release: BigDecimal = BigDecimal.ZERO)
    private val teams = sortedMapOf<UUID, Delta>(compareBy { it.toString() })

    private val candidateTeams = mutableSetOf<UUID>()
    private val earlyWallets = mutableSetOf<UUID>()
    private val transferred = mutableMapOf<Pair<LocalDate,UUID>,BigDecimal>()
    private val entries = mutableListOf<List<Any?>>()

    // A late posting records its date in the weekly manifest after all wallet locks have been acquired.
    override fun getOrder(): Int = Ordered.LOWEST_PRECEDENCE - 2

    private fun writeEntries() {
        if (transferred.isNotEmpty()) {
            val shares = ReceiptRows("date,uuid,numeric",transferred.map { (lease,value) -> listOf(lease.first,lease.second,value) })
            val count = db.update("""UPDATE billing_prepaid_lease l SET transferred=l.transferred+s.amount,last_update_time=clock_timestamp()
                FROM unnest(${shares.bindings}) s(week,id,amount) WHERE l.ledger_week=s.week AND l.id=s.id AND l.ledger_week=ANY(?::date[])
                AND l.transferred+s.amount<=l.amount-greatest(l.returned,0)""",*shares.args,transferred.keys.map { it.first.toString() }.distinct().toTypedArray())
            if (count!=transferred.size) conflict("Prepaid lease exhausted")
            transferred.clear()
        }
        if (entries.isNotEmpty()) {
            val v = ReceiptRows("date,uuid,text,text,numeric",entries)
            db.writeLedgerHistory("create_time","""INSERT INTO billing_wallet_entry(ledger_week,team_id,kind,reference,request_id,amount)
                SELECT w,team,'sale',ref,req,charge FROM unnest(${v.bindings}) v(w,team,ref,req,charge)""",*v.args)
        }
        entries.clear()
    }

    override fun beforeCommit(readOnly: Boolean) {
        // Release and debit across wallets in one UPDATE only after all source/financial mutations.
        check(entries.isEmpty() && transferred.isEmpty())
        if (teams.isEmpty()) return
        val ids = teams.keys.toTypedArray()
        val locked = lockWallets(ids)
        check(locked.size==teams.size) { "Missing settlement wallet" }
        val v = ReceiptRows("uuid,numeric,numeric",teams.map { (team,d) -> listOf(team,d.debit,d.release) })
        check(db.update("""UPDATE billing_wallet w SET balance=w.balance-v.debit,reserved=w.reserved-v.back,
            last_update_time=clock_timestamp() FROM unnest(${v.bindings}) v(team,debit,back) WHERE w.team_id=v.team AND NOT w.deleted""",
            *v.args)==teams.size) { "Missing settlement wallet" }
    }

    private fun lockWallets(ids: Array<UUID>): List<UUID?> {
        // After an exceptional late debit this transaction already holds some wallet locks. A newly
        // discovered owner must never wait in the reverse order. The unacknowledged source retries.
        val noWait = if (earlyWallets.isEmpty()) "" else " NOWAIT"
        return try {
            db.queryForList("""SELECT team_id FROM billing_wallet WHERE team_id=ANY(?::uuid[])
                AND NOT deleted ORDER BY team_id FOR NO KEY UPDATE$noWait""",UUID::class.java,ids)
        } catch (busy: org.springframework.dao.CannotAcquireLockException) {
            throw org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                "Settlement wallet is busy. Retry the unacknowledged receipt.",busy)
        }
    }

    companion object {
        fun possibleOwners(db: JdbcTemplate, owners: Collection<UUID>) { current(db)?.candidateTeams?.addAll(owners) }

        fun prepareLateDebit(db: JdbcTemplate, owner: UUID) {
            val batch = current(db) ?: return
            val wanted = (batch.candidateTeams + batch.teams.keys + owner) - batch.earlyWallets
            if (wanted.isNotEmpty()) batch.earlyWallets.addAll(batch.lockWallets(wanted.toTypedArray()).filterNotNull())
        }

        fun collectInReceipt(db: JdbcTemplate, leases: Set<UUID> = emptySet()) {
            check(TransactionSynchronizationManager.isActualTransactionActive())
            val pending = current(db)
            val missing = if (pending==null) leases else leases-pending.leases
            if (pending!=null && missing.isEmpty()) return
            // Two report sources can contain overlapping blocks in opposite request order. Acquire all block
            // rows by ID before any request rows. Heartbeat returns and forced expiry also take the block first.
            for ((week, ids) in missing.groupBy(::prepaidLeaseWeek).toSortedMap()) db.queryForList(
                "SELECT id FROM billing_prepaid_lease WHERE ledger_week=? AND id=ANY(?::uuid[]) ORDER BY id FOR UPDATE",
                UUID::class.java,week,ids.toTypedArray())
            if (pending==null) TransactionSynchronizationManager.registerSynchronization(WalletPostings(db,leases.toMutableSet()))
            else pending.leases.addAll(missing)
        }

        fun transfer(db: JdbcTemplate, week: LocalDate, id: UUID, amount: BigDecimal) {
            val batch = checkNotNull(current(db))
            batch.transferred.merge(week to id,amount,BigDecimal::add)
        }

        fun flushReceipt(db: JdbcTemplate) { current(db)?.writeEntries() }

        fun recordSale(db: JdbcTemplate, week: LocalDate, team: UUID, bill: String, request: String, amount: BigDecimal) {
            val batch = current(db)
            if (batch!=null) {
                batch.entries.add(listOf(week,team,bill,request,amount.negate()))
                return
            }
            db.writeLedgerHistory("create_time","""INSERT INTO billing_wallet_entry(ledger_week,team_id,kind,reference,request_id,amount)
                VALUES (?,?,'sale',?,?,?)""",
                week,team,bill,request,amount.negate())
        }

        fun post(db: JdbcTemplate, team: UUID, debit: BigDecimal, release: BigDecimal) {
            val batch = current(db)
            if (batch == null) {
                db.postToWallet(team, debit, release)
                return
            }
            val delta = batch.teams.getOrPut(team) { Delta() }
            delta.debit += debit
            delta.release += release
        }

        private fun current(db: JdbcTemplate): WalletPostings? {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) return null
            return TransactionSynchronizationManager.getSynchronizations().firstOrNull { it is WalletPostings && it.db === db } as? WalletPostings
        }
    }
}

private fun JdbcTemplate.postToWallet(team: UUID, debit: BigDecimal, release: BigDecimal) {
    check(update("""UPDATE billing_wallet SET balance=balance-?,reserved=reserved-?,last_update_time=clock_timestamp()
        WHERE team_id=? AND NOT deleted""", debit, release, team) == 1) { "Missing settlement wallet for team $team" }
}

private fun JdbcTemplate.postReleased(amounts: List<Pair<UUID, BigDecimal>>, collectWallets: Boolean = false) {
    if (collectWallets && amounts.isNotEmpty()) WalletPostings.collectInReceipt(this)
    for ((team, amount) in amounts) WalletPostings.post(this,team,BigDecimal.ZERO,amount)
}

internal fun JdbcTemplate.releaseUnprocessedBatch(parent: UUID, job: String, reason: String) {
    // A metered row without final usage keeps its own hold for reconciliation. Only unexecuted rows can be waived.
    update("""WITH released AS ($RELEASE_BATCH_ROWS)
        UPDATE billing_wallet w SET last_update_time=clock_timestamp(), reserved=w.reserved-r.amount FROM
            (SELECT hold_team_id,sum(hold_amount) AS amount FROM released WHERE hold_wallet_backed GROUP BY hold_team_id) r
            WHERE w.team_id=r.hold_team_id""",
        reason,parent,job)
}

/** The task transaction already proved that these jobs expired before dispatch. Only money actually
 * released by this UPDATE goes back to the wallet, once per team, in the normal settlement lock order. */
internal fun JdbcTemplate.releaseUnsentMediaHolds(requests: List<UUID>) {
    if (requests.isEmpty()) return
    postReleased(releaseHolds(requests.map { HoldRelease(it.toString(),"not_dispatched") }), collectWallets = true)
}
