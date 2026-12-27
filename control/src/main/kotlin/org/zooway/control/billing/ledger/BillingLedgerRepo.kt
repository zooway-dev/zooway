package org.zooway.control.billing.ledger

import org.zooway.common.i18n.uiText
import org.zooway.common.billing.RealtimeFunding
import org.zooway.common.billing.WalletReservation
import org.zooway.common.observability.GatewayRequestId
import org.zooway.control.batch.manifest.BATCH_HOLD_ROWS
import org.zooway.control.billing.ledgerRequest
import org.zooway.control.billing.task.METERED_BATCH_ROW
import org.zooway.control.billing.task.bindMediaOwner
import org.zooway.control.billing.task.dispatchedHolds
import org.zooway.control.billing.task.hasMediaSubmission
import org.zooway.control.billing.task.nativeProviderMismatch
import org.zooway.control.db.ReceiptRows
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.events.ReportedEvent
import org.zooway.control.events.id
import org.zooway.control.events.string
import org.zooway.control.events.time
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.conflict
import org.zooway.control.http.missing
import org.zooway.control.pricing.Charge
import org.zooway.control.pricing.mediaLimitJson
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.ResultSetExtractor
import org.springframework.stereotype.Repository
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.node.ObjectNode

@Repository
internal class BillingLedgerRepo(private val db: JdbcTemplate) {
    fun saveWeekCheck(week: LocalDate, check: String): String =
        db.queryForObject("""UPDATE billing_ledger_week SET
            last_check=?::jsonb||jsonb_build_object('checkedAt',clock_timestamp()),last_update_time=statement_timestamp()
            WHERE ledger_week=? RETURNING last_check::text""",String::class.java,check,week)!!

    fun lockWeekForStorage(sql: LedgerWeekSql): Boolean? =
        db.query(sql["read_lock"], { row, _ -> row.getBoolean(1) }).singleOrNull()

    fun lockArchiveInputs(sql: LedgerWeekSql) {
        db.execute(sql["lock_rows"])
        db.execute(sql["lock_adjustments"])
    }

    fun archiveBlockers(sql: LedgerWeekSql) =
        db.query(sql["blockers"], { row, _ -> mapOf("code" to row.getString(1), "detail" to row.getString(2)) })

    fun carryAndMarkArchived(sql: LedgerWeekSql) {
        db.execute(sql["carry"])
        db.execute(sql["mark_archived"])
    }

    fun ownsDetachedLeaf(week: LocalDate, index: Int, oid: Long, name: String): Boolean =
        db.queryForObject("""SELECT archived_relids[?]=?::oid AND
            to_regclass(?)::oid=?::oid AND NOT EXISTS(SELECT FROM pg_inherits WHERE inhrelid=?::oid OR inhparent=?::oid)
            FROM billing_ledger_week WHERE ledger_week=?""", Boolean::class.javaObjectType, index+1,oid,name,oid,oid,oid,week) == true

    fun lockBillingRequest(id: String, week: LocalDate?) = lockBillingRequest(db, id, week)
    fun openChatRows(events: List<ReportedEvent>) = db.openChatRows(events)
    fun checkKnownBillingRequest(request: String) = db.checkKnownBillingRequest(request)
    fun billingWeek(kind: String, reference: String, firstSeen: Instant) = db.billingWeek(kind, reference, firstSeen)
    fun requireOpenBillingWeek(week: LocalDate) = db.requireOpenBillingWeek(week)
    fun openBillingRequest(request: String, firstSeen: Instant) = db.openBillingRequest(request, firstSeen)
    fun bindNativeHold(billingId: String, request: String) = db.bindNativeHold(billingId, request)
    fun touchPostedUsage(request: String) = db.touchPostedUsage(request)

    fun bookCreditReceipt(team: UUID, reference: UUID, currency: String, amount: BigDecimal, reason: String, actor: UUID): Int {
        val added = db.update("""INSERT INTO billing_credit_receipt(team_id,reference,currency,amount,reason,operator_id)
            VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING""",team,reference,currency,amount,reason,actor)
        if (added == 0 &&
            db.queryForObject("""SELECT EXISTS(SELECT FROM billing_credit_receipt WHERE team_id=? AND reference=? AND
                currency=? AND amount=? AND reason=? AND NOT deleted)""",Boolean::class.java,team,reference,currency,amount,reason)!=true)
            conflict("Receipt reference already used")
        return added
    }

    fun lockRequest(id: String, firstSeen: Timestamp): OpenedBillingRequest {
        val opened = db.openBillingRequestRow(id,firstSeen.toInstant())
        if (!opened.created && !lockBillingRequest(id, opened.week)) conflict("Archived billing request")
        return opened
    }

    fun registerNativeOwner(id: String, key: UUID) {
        // Background jobs and individual realtime rounds can outlive the 30-day HTTP trace.
        db.update("INSERT INTO billing_native_owner(request_id,key_id) VALUES (?,?) ON CONFLICT DO NOTHING", id,key)
        if (db.queryForObject("SELECT key_id FROM billing_native_owner WHERE request_id=?", UUID::class.java,id) != key)
            conflict("Request belongs to another key")
    }

    fun hasFacts(id: String, opened: OpenedBillingRequest) =
        db.queryForObject("""SELECT EXISTS(SELECT FROM billing_request WHERE request_id=? AND ledger_week=? AND octet_length(outcome_fingerprint)>0)
                    OR EXISTS(SELECT FROM billing_attempt WHERE request_id=? AND ledger_week=? AND (octet_length(start_fingerprint)>0 OR octet_length(finish_fingerprint)>0))""",
                    Boolean::class.java,id,opened.week,id,opened.week)

    fun attachWalletKey(id: String, key: UUID, currency: String?) {
        db.update("UPDATE billing_request SET last_update_time=clock_timestamp(),hold_updated_at=clock_timestamp(),hold_key_id=?,hold_currency=? WHERE ${ledgerRequest()}",key,currency,id)
    }

    fun insertReservation(
        team: UUID, model: String, api: String, endpoints: List<String>, accepted: Timestamp, grant: WalletReservation.Grant,
        inputLimit: Long?, input: WalletReservation.Request, key: UUID?, prepaid: Boolean, tokensOnly: Boolean,
        id: String, opened: OpenedBillingRequest,
    ): Int =
        db.writeLedgerHistory("hold_created_at", """UPDATE billing_request SET hold_team_id=?,hold_public_model=?,hold_api=?,hold_endpoints=?::text[],
            hold_accepted_at=?,hold_amount=?,hold_max_input_tokens=?,hold_max_output_tokens=?,hold_gateway_instance=?,hold_media_limits=?::jsonb,
            hold_state='held',hold_key_id=?,hold_wallet_backed=?,hold_currency=?,hold_tokens_only=?,hold_catalog_revision=?,
            hold_created_at=statement_timestamp(),hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp()
            WHERE request_id=? AND ledger_week=? AND hold_state='none' AND NOT deleted""",
            team, model, api, endpoints.toTypedArray(), accepted, grant.amount(), inputLimit ?: -1L, grant.maxOutputTokens() ?: -1L,
            input.gatewayInstance().orEmpty(), grant.mediaLimits()?.let(mediaLimitJson::writeValueAsString) ?: "{}", key ?: UUID(0, 0),
            prepaid,grant.currency().orEmpty(),tokensOnly,input.catalogRevision() ?: -1L,id,opened.week)

    fun fenceRelease(team: UUID, prepaid: Boolean, id: String) =
        db.writeLedgerHistory("hold_created_at", """UPDATE billing_request SET hold_team_id=?,hold_state='released',hold_reason='not_dispatched',
            hold_wallet_backed=?,hold_created_at=statement_timestamp(),hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp()
            WHERE ${ledgerRequest()} AND hold_state='none' AND NOT deleted
            AND octet_length(outcome_fingerprint)=0 AND NOT EXISTS(SELECT FROM billing_attempt WHERE ${ledgerRequest()} AND (octet_length(start_fingerprint)>0 OR octet_length(finish_fingerprint)>0))""", team, prepaid,id,id)

    fun waiveUndispatched(id: String) {
        db.update("UPDATE billing_request SET last_update_time=clock_timestamp(), sale_status='not_billable' WHERE ${ledgerRequest()} AND sale_status='awaiting_outcome' AND NOT deleted", id)
    }

    fun walletHold(request: String) = db.walletHold(request)
    fun lockWalletHold(request: String) = db.lockWalletHold(request)
    fun hasWalletDispatchEvidence(request: String, ignoreNewTask: Boolean = false) =
        db.hasWalletDispatchEvidence(request, ignoreNewTask)
    fun encumbered(request: String) = db.encumbered(request)

    fun markHoldSettled(request: String) {
        db.update("UPDATE billing_request SET hold_state='settled',hold_reason='',hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp() WHERE ${ledgerRequest()}", request)
    }

    fun releaseHolds(releases: List<HoldRelease>) = db.releaseHolds(releases)

    fun writeHoldChanges(changes: ReceiptHoldChanges): List<Pair<UUID, BigDecimal>> {
        val reviews = changes.reviews
        if (reviews.isNotEmpty()) {
            val rows = ReceiptRows("date,text,text,numeric,text",reviews)
            db.update("""UPDATE billing_request h SET hold_state=CASE WHEN hold_state='held' THEN 'review' ELSE hold_state END,
                hold_reason=CASE WHEN hold_state IN ('held','review') THEN v.reason ELSE hold_reason END,
                hold_review_amount=v.amount,hold_review_currency=v.currency,hold_updated_at=statement_timestamp(),
                last_update_time=statement_timestamp() FROM unnest(${rows.bindings}) v(week,id,reason,amount,currency)
                WHERE h.ledger_week=v.week AND h.request_id=v.id AND NOT h.hold_deleted AND NOT h.deleted""",*rows.args)
        }
        return releaseHolds(changes.releases)
    }

    /** Wallet has been conditionally reserved once. Materialize row shares in the same submission transaction. */
    fun createFileHolds(input: WalletReservation.Request, quote: FileQuote, backed: Boolean) {
        val parent = UUID.fromString(input.requestId())
        val at = Timestamp.from(input.acceptedAt())
        val week = billingWeek("request",input.requestId(),input.acceptedAt())
        // Register all opaque line IDs under the original job's transaction so later Controls can find their week.
        db.update("""INSERT INTO billing_reference_week(kind,reference,ledger_week)
            SELECT 'request',$BATCH_LINE_ID_SQL,? $BATCH_HOLD_ROWS ON CONFLICT DO NOTHING""",
            parent.toString(),week,quote.endpoint,quote.file)
        db.writeLedgerHistory("accepted_at,hold_created_at", """WITH rows AS (SELECT $BATCH_LINE_ID_SQL AS id,custom_hash,least(input_bound,?) AS i,output_bound AS o
                $BATCH_HOLD_ROWS)
            INSERT INTO billing_request(ledger_week,request_id,first_seen_at,accepted_at,team_id,public_model,key_id,
                hold_batch_parent,hold_batch_custom_hash,hold_team_id,hold_public_model,hold_api,hold_endpoints,hold_accepted_at,
                hold_amount,hold_max_input_tokens,hold_max_output_tokens,hold_gateway_instance,hold_state,hold_key_id,hold_wallet_backed,
                hold_currency,hold_created_at,hold_updated_at)
            SELECT ref.ledger_week,id,?,?,?,?,?, ?,custom_hash,?,?,'openai-batch',ARRAY[?]::text[],?,i*?+o*?,i,o,?,'held',?,?,?,
                statement_timestamp(),statement_timestamp() FROM rows JOIN billing_reference_week ref
                ON ref.kind='request' AND ref.reference=rows.id""",
            parent.toString(),quote.window,quote.endpoint,quote.file,at,at,input.teamId(),input.publicModel(),input.keyId(),
            parent,input.teamId(),input.publicModel(),quote.endpoint,at,quote.inputPrice,quote.outputPrice,input.gatewayInstance().orEmpty(),input.keyId(),backed,quote.grant.currency())
    }

    fun bookRejectedTask(hold: WalletHold, accepted: Instant, reason: String) {
        db.writeLedgerHistory("accepted_at", """UPDATE billing_request SET last_update_time=clock_timestamp(), accepted_at=?,team_id=?,public_model=?,sale_status=?
            WHERE ${ledgerRequest()} AND sale_amount = -1 AND NOT deleted""", Timestamp.from(accepted), hold.team, hold.model, reason, hold.request)
    }

    fun mediaSaleStatus(id: String): String? =
        db.queryForList("""SELECT r.sale_status FROM billing_request r JOIN billing_attempt a
            ON a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND a.attempt_id=r.request_id AND NOT a.deleted WHERE ${ledgerRequest("r")} AND NOT r.deleted""",
            String::class.java, id).singleOrNull()

    fun bindMediaItem(id: String, request: String) {
        bindNativeHold(id, request)
        db.update("UPDATE billing_request SET last_update_time=statement_timestamp(),hold_updated_at=statement_timestamp(),hold_native_billing_id=? WHERE ${ledgerRequest()}", id, request)
    }

    fun changeMediaSaleStatus(id: String, status: String) {
        db.update("UPDATE billing_request SET last_update_time=clock_timestamp(), sale_status=?,sale_amount=-1 WHERE ${ledgerRequest()} AND NOT deleted", status, id)
    }

    fun recordRealtimeOwner(session: RealtimeFunding) {
        db.update("INSERT INTO billing_native_owner(request_id,key_id) VALUES (?,?) ON CONFLICT DO NOTHING",session.requestId(),session.key())
    }

    fun saveRealtimeLimits(session: RealtimeFunding, limits: RealtimeFunding.Limits) =
        db.queryForObject("""UPDATE billing_request SET last_update_time=statement_timestamp(),hold_updated_at=statement_timestamp(),hold_realtime_session=?,
                hold_realtime_limits=COALESCE(NULLIF(hold_realtime_limits,'{}'::integer[]), ARRAY[?,?,?]) WHERE ${ledgerRequest()} RETURNING hold_realtime_limits""",
                { row, _ -> (row.getArray(1).array as Array<*>).let { RealtimeFunding.Limits(it[0] as Int,it[1] as Int,it[2] as Int) } },
                session.requestId(),limits.pendingAudioSeconds(),limits.sessionAudioSeconds(),limits.maxRounds(),session.holdId(1))

    fun realtimeRoundLimit(s: RealtimeFunding) =
        db.queryForObject("SELECT hold_realtime_limits[3] FROM billing_request WHERE ${ledgerRequest()}",Int::class.java,s.holdId(1))

    // All Realtime round IDs are opaque and route through the durable reference directory.
    fun heldRealtimeRounds(ids: Array<String>) =
        db.queryForList("""SELECT b.request_id FROM billing_request b JOIN billing_reference_week ref
                ON ref.kind='request' AND ref.reference=b.request_id AND ref.ledger_week=b.ledger_week
                WHERE ref.reference=ANY(?::text[]) AND b.hold_state<>'none' AND NOT b.hold_deleted AND NOT b.deleted""",
                String::class.java,ids).toSet()

    fun armRealtimeRounds(s: RealtimeFunding, ids: Array<String>): Int {
        val fromRounds = """FROM billing_reference_week ref WHERE ref.kind='request' AND ref.reference=ANY(?::text[])
                AND b.request_id=ref.reference AND b.ledger_week=ref.ledger_week"""
        return db.update("""UPDATE billing_request b SET last_update_time=statement_timestamp(),hold_updated_at=statement_timestamp(),
                hold_realtime_armed=true,hold_realtime_session=? $fromRounds AND b.hold_state='held' AND NOT b.hold_deleted AND NOT b.deleted
                AND EXISTS(SELECT FROM billing_request WHERE ${ledgerRequest()} AND hold_realtime_session=?)""",
                s.requestId(),ids,s.holdId(1),s.requestId())
    }

    fun lockLeaseWeek(week: LocalDate) {
        val open = db.queryForList("SELECT archived FROM billing_ledger_week WHERE ledger_week=? FOR SHARE", Boolean::class.java, week)
        if (open.singleOrNull() != false) db.requireOpenBillingWeek(week)
    }

    fun bindLeaseHolds(week: LocalDate, requests: ReceiptRows): Int =
        db.writeLedgerHistory("hold_created_at","""UPDATE billing_request h SET hold_lease_id=l.id,hold_team_id=l.team_id,
            hold_public_model=l.public_model,hold_api=l.api,hold_endpoints=l.endpoints,hold_accepted_at=v.accepted,
            hold_amount=l.per_request,hold_max_input_tokens=l.max_input,hold_max_output_tokens=l.max_output,
            hold_gateway_instance=l.holder,hold_state='held',hold_key_id=v.kid,hold_wallet_backed=NOT l.forced,hold_currency=l.currency,
            hold_created_at=v.used,hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp()
            FROM unnest(${requests.bindings}) v(req,lid,kid,accepted,used)
            JOIN billing_prepaid_lease l ON l.id=v.lid AND l.ledger_week=?
            JOIN account_api_key k ON k.id=v.kid AND k.team_id=l.team_id
            WHERE h.request_id=v.req AND h.ledger_week=? AND h.hold_state='none' AND NOT h.deleted""",*requests.args,week,week,alias="h")

    fun storeEvidence(journal: BillingEvidenceJournal, records: List<ChatBillingEvidence>) {
        val recordsInWindow = journal.recordsInWindow(records)
        if (recordsInWindow.isEmpty()) return
        val rows = ReceiptRows("date,text,text,text,text,json",recordsInWindow)
        db.update("""INSERT INTO billing_evidence(evidence_day,request_id,event,attempt_key,fingerprint,payload)
            SELECT day,req,kind,att,decode(digest,'hex'),body FROM unnest(${rows.bindings}) x(day,req,kind,att,digest,body)
            ON CONFLICT DO NOTHING""",*rows.args)
    }

    fun originalEvidence(journal: BillingEvidenceJournal, event: ReportedEvent, firstSeen: Instant, fingerprint: String): JsonNode? {
        val day = journal.activeDay(event.requestId, firstSeen) ?: return null
        return db.query("""SELECT payload FROM billing_evidence WHERE evidence_day=? AND request_id=? AND event=?
            AND attempt_key=? AND fingerprint=decode(?,'hex') AND NOT deleted""",{ row,_ -> journal.decode(row.getString(1)) },
            day,event.requestId,event.kind,if (event.kind=="request_outcome") "" else event.attemptId,fingerprint).singleOrNull()
    }

    fun snapshot(facts: ChatBillingFacts, weeks: Map<String,OpenChatRow>): ChatSnapshot {
        val requests = mutableMapOf<String,RequestFacts>()
        val attempts = mutableMapOf<Pair<String,String>,AttemptFacts>()
        for ((week,group) in weeks.keys.groupBy { weeks.getValue(it).week }.toSortedMap()) {
            val ids = group.toTypedArray()
            db.query("""SELECT h.request_id,h.outcome_fingerprint,h.outcome_fact,h.accepted_at,h.team_id,h.public_model,
                h.delivered_attempt_id,h.hold_deleted,$HOLD_COLUMNS FROM billing_request h $HOLD_SETTLEMENT_JOINS
                WHERE h.ledger_week=? AND h.request_id=ANY(?::text[]) AND NOT h.deleted""", { r,_ ->
                val id = r.getString("request_id")
                val paid = r.getBoolean("sale_posted")
                val fact = facts.outcomeFact(r, paid)
                val hold = if (r.getString("hold_state")!="none" && !r.getBoolean("hold_deleted")) r.readHold(id) else null
                id to RequestFacts(fact,paid,hold)
            },week,ids).toMap(requests)
            db.query("""SELECT a.* FROM billing_attempt a WHERE ledger_week=? AND request_id=ANY(?::text[])
                ORDER BY request_id COLLATE "C",attempt_id COLLATE "C" FOR UPDATE""", { r,_ ->
                (r.getString("request_id") to r.getString("attempt_id")) to facts.attemptRow(r)
            },week,ids).toMap(attempts)
        }
        return ChatSnapshot(requests,attempts)
    }

    fun writeFacts(changes: List<ChatBillingFacts.Change>) {
        for ((kind, group) in changes.groupBy { it.event.kind }) {
            fun rows(types: String, extra: (ChatBillingFacts.Change) -> List<Any?> = { emptyList() }) = ReceiptRows(
                "date,text,text,jsonb,text"+types,group.map { listOf(it.week,it.event.requestId,it.event.attemptId,it.fact,it.digest)+extra(it) })
            when (kind) {
                "request_outcome" -> {
                    val v=rows("")
                    db.update("""UPDATE billing_request r SET outcome_fact=v.fact,outcome_fingerprint=decode(v.f,'hex'),
                        last_update_time=clock_timestamp() FROM unnest(${v.bindings}) v(w,id,att,fact,f)
                        WHERE r.ledger_week=v.w AND r.request_id=v.id AND NOT r.deleted""",*v.args)
                }
                "attempt_started" -> {
                    val v=rows(",timestamptz,text,text,text") { listOf(it.fact.time("timestamp") ?: Instant.EPOCH,
                        it.fact.string("endpointId").orEmpty(),it.fact.string("providerId").orEmpty(),it.fact.string("publicModel").orEmpty()) }
                    db.writeLedgerHistory("started_at","""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,
                        usage_status,purchase_status,start_fact,start_fingerprint,started_at,endpoint_id,provider_id,public_model)
                        SELECT w,id,att,'awaiting_usage','awaiting_usage',fact,decode(f,'hex'),at,ep,provider,model
                        FROM unnest(${v.bindings}) v(w,id,att,fact,f,at,ep,provider,model) ON CONFLICT(request_id,attempt_id,ledger_week)
                        DO UPDATE SET start_fact=excluded.start_fact,start_fingerprint=excluded.start_fingerprint,
                        last_update_time=clock_timestamp() WHERE NOT billing_attempt.deleted""",*v.args)
                }
                else -> {
                    val v=rows(",bigint,text,timestamptz") { listOf(it.ttft ?: -1L,
                        if(it.ttft==null) "" else it.event.data.id("api").orEmpty(),if(it.ttft==null) Instant.EPOCH else it.event.timestamp) }
                    db.update("""INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,usage_status,purchase_status,
                        finish_fact,finish_fingerprint,ttft_ms,ttft_api,ttft_at)
                        SELECT w,id,att,'awaiting_usage','awaiting_usage',fact,decode(f,'hex'),ms,api,at
                        FROM unnest(${v.bindings}) v(w,id,att,fact,f,ms,api,at) ON CONFLICT(request_id,attempt_id,ledger_week) DO UPDATE SET
                        finish_fact=excluded.finish_fact,finish_fingerprint=excluded.finish_fingerprint,last_update_time=clock_timestamp(),
                        ttft_ms=CASE WHEN octet_length(billing_attempt.finish_fingerprint)=0 THEN excluded.ttft_ms ELSE billing_attempt.ttft_ms END,
                        ttft_api=CASE WHEN octet_length(billing_attempt.finish_fingerprint)=0 THEN excluded.ttft_api ELSE billing_attempt.ttft_api END,
                        ttft_at=CASE WHEN octet_length(billing_attempt.finish_fingerprint)=0 THEN excluded.ttft_at ELSE billing_attempt.ttft_at END
                        WHERE NOT billing_attempt.deleted""",*v.args)
                    for (change in group) change.ttft?.let {
                        db.recordRoutingOutput(change.event.data.id("endpointId").orEmpty(),change.event.data.id("api").orEmpty(),change.event.timestamp,it)
                    }
                }
            }
        }
    }

    fun dispatchedHolds(candidates: Map<String, LocalDate?>) = db.dispatchedHolds(candidates)

    fun writeChatAttempts(
        open: Map<String, OpenChatRow>,
        attemptConflicts: List<Pair<String, String>>,
        purchases: List<List<Any?>>,
    ) {
        if (attemptConflicts.isNotEmpty()) {
            val v = ReceiptRows("date,text,text",attemptConflicts.map { (r,a) -> listOf(open.getValue(r).week,r,a) })
            db.update("""UPDATE billing_attempt t SET purchase_status='conflicting_records',usage_status='conflicting_records',
                last_update_time=clock_timestamp() FROM unnest(${v.bindings}) v(w,req,att) WHERE (t.ledger_week,t.request_id,t.attempt_id)=(v.w,v.req,v.att)
                AND NOT t.deleted AND (t.purchase_status<>'conflicting_records' OR t.usage_status<>'conflicting_records')""",*v.args)
        }
        if (purchases.isEmpty()) return
        val v = ReceiptRows("date,text,text,timestamptz,text,text,text,text,bigint,bigint,bigint,bigint,bigint,text,text,numeric,jsonb,jsonb,jsonb",purchases)
        db.writeLedgerHistory("started_at","""UPDATE billing_attempt t SET started_at=v.ts,provider_id=v.p,endpoint_id=v.ep,
            public_model=v.m,usage_status=v.usage,cache_hit=v.hit,cache_miss=v.miss,cache_write=v.wr,cache_write_1h=v.hr,
            output_tokens=v.out,purchase_status=v.status,purchase_currency=v.cur,purchase_amount=v.price,purchase_quote=v.quote,
            start_fact=v.start_data,finish_fact=v.finish_data,last_update_time=clock_timestamp()
            FROM unnest(${v.bindings}) v(w,req,att,ts,p,ep,m,usage,hit,miss,wr,hr,out,status,cur,price,quote,start_data,finish_data)
            WHERE t.ledger_week=v.w AND t.request_id=v.req AND t.attempt_id=v.att AND NOT t.deleted AND t.purchase_amount=-1""",*v.args,alias="t")
    }

    fun writeChatSales(
        open: Map<String, OpenChatRow>,
        saleConflicts: Map<String, Boolean>,
        clear: List<List<Any?>>,
        sales: List<List<Any?>>,
        postedUsage: Set<String>,
    ) {
        if (saleConflicts.isNotEmpty()) {
            val v = ReceiptRows("date,text,boolean",saleConflicts.map { (id,owner) -> listOf(open.getValue(id).week,id,owner) })
            db.update("""UPDATE billing_request r SET sale_status='conflicting_records',last_update_time=clock_timestamp(),
                team_id=CASE WHEN v.owner_changed THEN '00000000-0000-0000-0000-000000000000'::uuid ELSE r.team_id END
                FROM unnest(${v.bindings}) v(w,req,owner_changed) WHERE r.ledger_week=v.w AND r.request_id=v.req AND NOT r.deleted""",*v.args)
        }
        if (clear.isNotEmpty()) {
            val v = ReceiptRows("date,text,text",clear)
            check(db.update("""UPDATE billing_attempt a SET start_fact='{}',finish_fact='{}',last_update_time=clock_timestamp()
                FROM unnest(${v.bindings}) v(w,req,att) WHERE (a.ledger_week,a.request_id,a.attempt_id)=(v.w,v.req,v.att)
                AND NOT a.deleted AND a.purchase_status='priced' AND a.usage_status='consistent'""",*v.args)==clear.size)
        }
        if (sales.isNotEmpty()) {
            val v = ReceiptRows("date,text,uuid,uuid,timestamptz,text,text,text,text,numeric,jsonb,jsonb,boolean",sales)
            val changed = db.writeLedgerHistory("accepted_at","""UPDATE billing_request r SET accepted_at=v.ts,
                team_id=coalesce(v.team,'00000000-0000-0000-0000-000000000000'::uuid),public_model=v.model,
                delivered_attempt_id=v.att,key_id=coalesce(k.id,'00000000-0000-0000-0000-000000000000'::uuid),
                hold_state=CASE WHEN v.close_hold THEN 'settled' ELSE r.hold_state END,
                hold_reason=CASE WHEN v.close_hold THEN '' ELSE r.hold_reason END,
                hold_review_amount=CASE WHEN v.close_hold THEN -1 ELSE r.hold_review_amount END,
                hold_review_currency=CASE WHEN v.close_hold THEN '' ELSE r.hold_review_currency END,
                hold_updated_at=CASE WHEN v.close_hold THEN statement_timestamp() ELSE r.hold_updated_at END,
                sale_status=v.status,sale_currency=v.cur,sale_amount=v.amount,sale_quote=v.quote,outcome_fact=v.fact,last_update_time=clock_timestamp()
                FROM unnest(${v.bindings}) v(w,req,team,kid,ts,model,att,status,cur,amount,quote,fact,close_hold)
                LEFT JOIN account_api_key k ON k.id=v.kid AND k.team_id=v.team WHERE r.ledger_week=v.w AND r.request_id=v.req
                AND NOT r.deleted AND r.sale_amount=-1""",*v.args,alias="r")
            check(changed==sales.size) { "Missing locked request during settlement" }
        }
        if (postedUsage.isNotEmpty()) db.dirtyRateBuckets(db.queryForList("""SELECT DISTINCT floor(extract(epoch FROM accepted_at)/10)::bigint
            FROM billing_request WHERE ledger_week=ANY(?::date[]) AND request_id=ANY(?::text[]) AND NOT deleted
            AND key_id<>'00000000-0000-0000-0000-000000000000'""",Long::class.java,
            postedUsage.map { open.getValue(it).week.toString() }.distinct().toTypedArray(),postedUsage.toTypedArray()).filterNotNull())
    }

    fun hasMediaSubmission(request: UUID, attempt: UUID, team: UUID, endpoint: String, model: String?, api: String?) =
        db.hasMediaSubmission(request, attempt, team, endpoint, model, api)

    fun lockNativeUsage(key: NativeItem, request: String, attempt: String, time: Instant, reader: ObjectReader): NativeFacts? {
        db.update("""INSERT INTO billing_native_usage(endpoint_id,event_kind,item_id,request_id,attempt_id,observed_at,evidence_rank,payload)
            VALUES (?,?,?,?,?,?,0,'{}') ON CONFLICT DO NOTHING""", key.endpoint, key.kind, key.item, request, attempt, Timestamp.from(time))
        // Two Control Pods can receive a task poll, a delivery receipt or a JSONL replay concurrently.
        // Hold just this item's database row until its evidence and both ledger sides are committed.
        return db.query("""SELECT * FROM billing_native_usage WHERE endpoint_id=? AND event_kind=? AND item_id=?
            AND NOT deleted FOR UPDATE""", { row, _ -> reader.nativeFacts(row) }, key.endpoint, key.kind, key.item).singleOrNull()
    }

    fun lockNativeRecheck(id: String, reader: ObjectReader): Triple<NativeItem, NativeFacts, Instant>? =
        db.query("SELECT * FROM billing_native_usage WHERE billing_id=? FOR UPDATE", { r, _ ->
            if (r.getBoolean("deleted")) missing()
            Triple(NativeItem(r.getString("endpoint_id"), r.getString("event_kind"), r.getString("item_id")),
                reader.nativeFacts(r), r.getTimestamp("observed_at").toInstant())
        }, id).singleOrNull()

    fun bindNativeTask(endpoint: String, taskId: String, facts: NativeFacts, reader: ObjectReader): Boolean =
        db.bindMediaOwner(endpoint, taskId) { r ->
            facts.bindOwner(reader.createObjectNode().put("teamId", r.getString(1)).put("publicModel", r.getString(2)))
            r.getString(3).takeUnless { it == "{}" }?.let { facts.bindOrigin(reader.nativeObject(it)) }
        }

    fun saveNativeUsage(facts: NativeFacts, observed: Instant) {
        db.update("""UPDATE billing_native_usage SET last_update_time=clock_timestamp(), payload=?::jsonb,origin=?::jsonb,delivery=?::jsonb,conflict_payload=?::jsonb,
            evidence_rank=?,observed_at=greatest(observed_at,?),request_id=coalesce(?,request_id),attempt_id=coalesce(?,attempt_id)
            WHERE billing_id=? AND NOT deleted""", facts.payload.toString(), facts.origin.toString(), facts.delivery.toString(), facts.conflict?.toString() ?: "{}",
            facts.rank, Timestamp.from(observed), facts.origin.id("requestId"), facts.origin.id("attemptId"), facts.billingId)
    }

    fun matchNativeRound(facts: NativeFacts, id: String): Boolean =
        db.update("""UPDATE billing_request SET last_update_time=statement_timestamp(),hold_updated_at=statement_timestamp(),hold_native_billing_id=?
        WHERE ${ledgerRequest()} AND hold_realtime_session=? AND hold_realtime_armed AND (hold_native_billing_id='' OR hold_native_billing_id=?)""",facts.billingId,id,facts.origin.id("requestId"),facts.billingId) == 1

    fun settleTokenHold(request: String) {
        db.update("UPDATE billing_request SET last_update_time=statement_timestamp(),hold_updated_at=statement_timestamp(),hold_state='settled' WHERE ${ledgerRequest()} AND hold_state='held'",request)
    }

    fun nativeProviderMismatch(endpoint: String, provider: String?) = db.nativeProviderMismatch(endpoint, provider)

    fun bookNative(
        key: NativeItem, facts: NativeFacts, delivery: String, purchase: Charge, sale: Charge,
        acceptedAt: Instant?, usageStatus: String, mapper: ObjectMapper,
    ) {
        val id = facts.billingId
        db.writeLedgerHistory("started_at", """INSERT INTO billing_attempt(ledger_week,request_id,attempt_id,started_at,provider_id,endpoint_id,public_model,
            usage_status,purchase_status,purchase_currency,purchase_amount,purchase_quote)
            SELECT r.ledger_week,r.request_id,r.request_id,?,?,?,?,?,?,?,?,?::jsonb FROM billing_request r WHERE ${ledgerRequest("r")} AND NOT r.deleted
            ON CONFLICT(request_id,attempt_id,ledger_week) DO UPDATE SET last_update_time=clock_timestamp(), started_at=excluded.started_at,provider_id=excluded.provider_id,
            public_model=excluded.public_model,usage_status=excluded.usage_status,purchase_status=excluded.purchase_status,
            purchase_currency=excluded.purchase_currency,purchase_amount=excluded.purchase_amount,purchase_quote=excluded.purchase_quote
            WHERE NOT billing_attempt.deleted AND billing_attempt.purchase_amount = -1""", facts.started?.let(Timestamp::from) ?: Timestamp(0), facts.provider.orEmpty(), key.endpoint, facts.model.orEmpty(),
            usageStatus, purchase.status, purchase.currency.orEmpty(), purchase.amount ?: -1, mapper.writeValueAsString(bookedQuote(purchase.detail)),id)
        val updated = db.writeLedgerHistory("accepted_at", """UPDATE billing_request r SET last_update_time=clock_timestamp(), accepted_at=?,team_id=coalesce(?::uuid,'$UNASSIGNED_UUID'),public_model=?,delivered_attempt_id=?,sale_status=?,
            key_id=coalesce((SELECT k.id FROM billing_native_owner o JOIN account_api_key k ON k.id=o.key_id
                WHERE o.request_id=? AND k.team_id=? AND NOT o.deleted),'$UNASSIGNED_UUID'),
            sale_currency=?,sale_amount=?,sale_quote=?::jsonb WHERE ${ledgerRequest("r")} AND NOT r.deleted AND r.sale_amount = -1
            AND EXISTS (SELECT FROM billing_attempt a WHERE a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND a.attempt_id=r.request_id AND NOT a.deleted)""",
            acceptedAt?.let(Timestamp::from) ?: Timestamp(0), facts.team, facts.model.orEmpty(), if (delivery == "delivered") id else "", sale.status,
            facts.origin.id("requestId"),facts.team,sale.currency.orEmpty(),
            sale.amount ?: -1, mapper.writeValueAsString(bookedQuote(sale.detail)), id)
        if (updated == 0) touchPostedUsage(id)
    }

    fun nativeBookedAmountChanged(id: String, purchase: Charge, sale: Charge) =
        db.queryForObject("""SELECT EXISTS(SELECT FROM billing_request r JOIN billing_attempt a USING(request_id,ledger_week)
            WHERE ${ledgerRequest("r")} AND NOT r.deleted AND NOT a.deleted AND
            ((a.purchase_amount >= 0 AND a.purchase_amount IS DISTINCT FROM ?::numeric)
            OR (r.sale_amount >= 0 AND r.sale_amount IS DISTINCT FROM ?::numeric)))""",
            Boolean::class.java, id, purchase.amount, sale.amount) == true

    fun restoreNativeUsage(id: String, previous: ObjectNode, facts: NativeFacts) {
        db.update("UPDATE billing_native_usage SET last_update_time=clock_timestamp(), payload=?::jsonb,conflict_payload=?::jsonb WHERE billing_id=? AND NOT deleted",
            previous.toString(), facts.payload.toString(), id)
    }

    fun flagNativeConflict(id: String, otherTeam: String?) {
        db.update("UPDATE billing_attempt SET last_update_time=clock_timestamp(), purchase_status='conflicting_records',usage_status='conflicting_records' WHERE ${ledgerRequest()} AND NOT deleted", id)
        db.update("""UPDATE billing_request SET last_update_time=clock_timestamp(), sale_status='conflicting_records',
            team_id=CASE WHEN ?::text IS NULL OR team_id::text=? THEN team_id ELSE '$UNASSIGNED_UUID' END WHERE ${ledgerRequest()} AND NOT deleted""", otherTeam, otherTeam, id)
    }

    fun recordedSupplier(endpoint: String, reference: String, source: String): Boolean? =
        db.query("SELECT statement=?::jsonb FROM billing_supplier_statement WHERE endpoint_id=? AND reference=?",
            { row,_ -> row.getBoolean(1) }, source, endpoint, reference).singleOrNull()

    fun insertSupplier(endpoint: String, reference: String, source: String, comparison: String, actor: UUID): Int =
        db.update("""INSERT INTO billing_supplier_statement(endpoint_id,reference,statement,first_comparison,operator_id)
            VALUES (?,?,?::jsonb,?::jsonb,?) ON CONFLICT DO NOTHING""", endpoint, reference, source, comparison, actor)
}

// Several Pods can deliver facts for one charge concurrently. The request row serializes pricing and
// closure inside the existing receipt transaction. No network operation runs while this row is held.
internal fun lockBillingRequest(db: JdbcTemplate, id: String, week: LocalDate?): Boolean {
    if (week == null) return false
    return db.queryForList("SELECT request_id FROM billing_request WHERE request_id=? AND ledger_week=? AND NOT deleted FOR UPDATE",
        String::class.java,id,week).isNotEmpty()
}

// An additional attempt can change the original Key window after the sale has already posted.
internal fun JdbcTemplate.touchPostedUsage(request: String) {
    dirtyRateBuckets(queryForList("""SELECT floor(extract(epoch FROM accepted_at)/10)::bigint FROM billing_request
        WHERE request_id=? AND ledger_week=coalesce(billing_uuid_week(?),(SELECT ledger_week FROM billing_reference_week
            WHERE kind='request' AND reference=?)) AND key_id<>'00000000-0000-0000-0000-000000000000' AND NOT deleted""",
        Long::class.java,request,request,request).filterNotNull())
}

/** Called in the financial transaction. UUIDv7 routes without allocating a global key per chat.
 * For an opaque reference, concurrent writers racing at midnight must observe the first committed week.
 * The second SELECT takes a fresh READ COMMITTED snapshot after a concurrent INSERT won the unique key. */
internal fun JdbcTemplate.billingWeek(kind: String, reference: String, firstSeen: Instant): LocalDate {
    if (kind == "request") GatewayRequestId.createdAt(reference)?.let { return it.utcWeek() }
    fun existing() = query("SELECT ledger_week FROM billing_reference_week WHERE kind=? AND reference=?",
        { row, _ -> row.getObject(1, LocalDate::class.java) }, kind, reference).singleOrNull()
    existing()?.let { return it }
    val week = firstSeen.utcWeek()
    val inserted = update("""INSERT INTO billing_reference_week(kind,reference,ledger_week) VALUES (?,?,?)
        ON CONFLICT (kind,reference) DO NOTHING""", kind, reference, week)
    return if (inserted == 1) week else requireNotNull(existing())
}

private fun weekUnavailable(week: LocalDate, archived: Boolean?): Nothing {
    val period = week.toString()
    if (archived == true) throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "BILLING_WEEK_ARCHIVED", "ledgerWeek",
        uiText("ledger.archived", period))
    throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "BILLING_WEEK_UNPREPARED", "ledgerWeek",
        uiText("ledger.noPartition", period))
}

internal fun JdbcTemplate.requireOpenBillingWeek(week: LocalDate) {
    val archived = queryForList("SELECT archived FROM billing_ledger_week WHERE ledger_week=?", Boolean::class.java, week).singleOrNull()
    if (archived != false) weekUnavailable(week, archived)
}

internal fun JdbcTemplate.checkKnownBillingRequest(request: String): LocalDate? {
    val week = GatewayRequestId.createdAt(request)?.utcWeek() ?: query(
        "SELECT ledger_week FROM billing_reference_week WHERE kind='request' AND reference=?",
        { row,_ -> row.getObject(1,LocalDate::class.java) }, request).singleOrNull() ?: return null
    requireOpenBillingWeek(week)
    return week
}

internal fun JdbcTemplate.openBillingRequest(request: String, firstSeen: Instant): LocalDate =
    openBillingRequestRow(request,firstSeen).week

internal fun JdbcTemplate.openBillingRequestRow(request: String, firstSeen: Instant): OpenedBillingRequest {
    val week = billingWeek("request", request, firstSeen)
    val opened = query("""WITH m AS MATERIALIZED (SELECT archived,history_extra_days FROM billing_ledger_week WHERE ledger_week=?),
        opened AS (INSERT INTO billing_request(ledger_week,request_id,first_seen_at)
            SELECT ?,?,? FROM m WHERE NOT archived ON CONFLICT DO NOTHING RETURNING (first_seen_at AT TIME ZONE 'UTC')::date AS day)
        SELECT m.archived,opened.day,NOT opened.day=ANY(m.history_extra_days) AS unlisted FROM m LEFT JOIN opened ON true""",
        { row,_ ->
            if (row.getBoolean("archived")) weekUnavailable(week,true)
            val day = row.getObject("day", LocalDate::class.java)
            if (day != null && day.with(java.time.DayOfWeek.MONDAY)!=week && row.getBoolean("unlisted")) rememberLatePostingDay(week,day)
            OpenedBillingRequest(week,day != null)
        },week,week,request,Timestamp.from(firstSeen)).singleOrNull()
    return opened ?: weekUnavailable(week,null)
}

/** billing_native_usage.billing_id is globally unique, including when the originating week is detached. */
internal fun JdbcTemplate.bindNativeHold(billingId: String, request: String) {
    val matched = update("""UPDATE billing_native_usage SET bound_hold_request=?,last_update_time=statement_timestamp()
        WHERE billing_id=? AND bound_hold_request='' AND NOT deleted""", request, billingId)
    if (matched == 1) return
    if (queryForList("SELECT bound_hold_request FROM billing_native_usage WHERE billing_id=? AND NOT deleted",
            String::class.java, billingId).singleOrNull() != request)
        throw ControlProblem(HttpStatus.CONFLICT, "NATIVE_BILL_ALREADY_BOUND", "requestId",
            uiText("ledger.duplicateHold"))
}

internal fun JdbcTemplate.openChatRows(events: List<ReportedEvent>): Map<String,OpenChatRow> {
    val starts = events.distinctBy { it.requestId }.sortedBy { it.requestId }
    val opaque = starts.filter { GatewayRequestId.createdAt(it.requestId) == null }
    val weeks = mutableMapOf<String,LocalDate>()
    if (opaque.isNotEmpty()) {
        val rows = ReceiptRows("text,date", opaque.map { listOf(it.requestId,it.timestamp.atZone(UTC).toLocalDate().with(DayOfWeek.MONDAY)) })
        update("""INSERT INTO billing_reference_week(kind,reference,ledger_week)
            SELECT 'request',id,w FROM unnest(${rows.bindings}) x(id,w) ORDER BY id COLLATE "C" ON CONFLICT DO NOTHING""",*rows.args)
        query("SELECT reference,ledger_week FROM billing_reference_week WHERE kind='request' AND reference=ANY(?::text[])",
            { r,_ -> r.getString(1) to r.getObject(2,LocalDate::class.java) },opaque.map { it.requestId }.toTypedArray()).toMap(weeks)
    }
    for (event in starts) if (event.requestId !in weeks)
        weeks[event.requestId] = requireNotNull(GatewayRequestId.createdAt(event.requestId)).atZone(UTC).toLocalDate().with(DayOfWeek.MONDAY)
    val byWeek = starts.groupBy { weeks.getValue(it.requestId) }.toSortedMap()
    val result = mutableMapOf<String,OpenChatRow>()
    for ((week, group) in byWeek) {
        requireOpenBillingWeek(week)
        val rows = ReceiptRows("text,timestamptz",group.map { listOf(it.requestId,it.timestamp) })
        writeLedgerHistory("first_seen_at","""INSERT INTO billing_request(ledger_week,request_id,first_seen_at)
            SELECT ?,id,at FROM unnest(${rows.bindings}) x(id,at) ORDER BY id COLLATE "C" ON CONFLICT DO NOTHING""",week,*rows.args)
        // A concurrent receiver can have won the first INSERT. READ COMMITTED observes its row in this next statement.
        query("""SELECT request_id,first_seen_at FROM billing_request WHERE ledger_week=? AND request_id=ANY(?::text[])
            AND NOT deleted ORDER BY request_id COLLATE "C" FOR UPDATE""", { row,_ ->
            row.getString(1) to OpenChatRow(week,row.getTimestamp(2).toInstant())
        },week,group.map { it.requestId }.toTypedArray()).toMap(result)
    }
    return result
}

/** A late debit can be booked in the original request's partition. Keep the rare extra dates
 * in that week's manifest, in the same transaction as the row. Checking the stored timestamps
 * also covers opaque Batch IDs, the PG statement clock and a receipt crossing UTC midnight. */
private class LatePostingDays(val db: JdbcTemplate) : TransactionSynchronization {
    val days = sortedMapOf<LocalDate,MutableSet<LocalDate>>()
    override fun getOrder(): Int = org.springframework.core.Ordered.LOWEST_PRECEDENCE - 1

    override fun beforeCommit(readOnly: Boolean) {
        // Admissions may already hold a wallet; receipt batches post balances just before this callback.
        // Taking only manifest locks here, in week order, avoids a wallet/manifest lock inversion.
        if (days.isEmpty()) return
        val inputs = ReceiptRows("date,date",days.flatMap { (week, dates) -> dates.map { listOf(week,it) } })
        db.update("""WITH input AS (SELECT w,array_agg(d) AS extra FROM unnest(${inputs.bindings}) v(w,d) GROUP BY w),
            locked AS MATERIALIZED (
                SELECT m.ledger_week,i.extra FROM billing_ledger_week m JOIN input i ON i.w=m.ledger_week
                WHERE NOT m.history_extra_days @> i.extra ORDER BY m.ledger_week FOR UPDATE OF m)
            UPDATE billing_ledger_week m SET history_extra_days=ARRAY(
                SELECT DISTINCT d FROM unnest(m.history_extra_days || l.extra) d ORDER BY d),
                last_update_time=statement_timestamp() FROM locked l WHERE m.ledger_week=l.ledger_week""",*inputs.args)
    }
}

internal fun JdbcTemplate.rememberLatePostingDay(week: LocalDate, day: LocalDate) {
    check(TransactionSynchronizationManager.isActualTransactionActive())
    val existing = TransactionSynchronizationManager.getSynchronizations().filterIsInstance<LatePostingDays>().firstOrNull { it.db === this }
    val pending = existing ?: LatePostingDays(this).also(TransactionSynchronizationManager::registerSynchronization)
    pending.days.getOrPut(week) { mutableSetOf() }.add(day)
}

/** Arguments in columns are SQL column names fixed by the caller. */
internal fun JdbcTemplate.writeLedgerHistory(columns: String, sql: String, vararg args: Any?, alias: String = ""): Int {
    val p = if (alias.isEmpty()) "" else "$alias."
    val dates = columns.split(',').joinToString(",") { "(nullif($p$it,TIMESTAMPTZ 'epoch') AT TIME ZONE 'UTC')::date" }
    val hasKeyUsage = "accepted_at" in columns.split(',')
    val keyBucket = if (hasKeyUsage) ",CASE WHEN ${p}key_id<>'00000000-0000-0000-0000-000000000000' AND NOT ${p}deleted THEN floor(extract(epoch FROM ${p}accepted_at)/10)::bigint END AS bucket" else ""
    val bucketList = if (hasKeyUsage) "array_agg(DISTINCT bucket) FILTER (WHERE bucket IS NOT NULL)" else "NULL::bigint[]"
    return query("""WITH changed AS ($sql RETURNING ${p}ledger_week,ARRAY[$dates] AS event_days$keyBucket)
        SELECT tally.total,tally.buckets,extra.ledger_week,extra.day FROM (SELECT count(*) AS total,$bucketList AS buckets FROM changed) tally LEFT JOIN (
            SELECT DISTINCT c.ledger_week,d.day FROM changed c CROSS JOIN LATERAL unnest(c.event_days) d(day)
            JOIN billing_ledger_week m ON m.ledger_week=c.ledger_week AND NOT d.day=ANY(m.history_extra_days)
            WHERE d.day<c.ledger_week OR d.day>=c.ledger_week+INTERVAL '1 week'
        ) extra ON true""", ResultSetExtractor { rows ->
        var count = 0
        while (rows.next()) {
            count = rows.getInt("total")
            rows.getArray("buckets")?.let { dirtyRateBuckets((it.array as Array<*>).filterIsInstance<Long>()) }
            val week = rows.getObject("ledger_week",LocalDate::class.java) ?: continue
            rememberLatePostingDay(week,rows.getObject("day", LocalDate::class.java))
        }
        count
    }, *args)
}

private fun ObjectReader.nativeObject(value: String?): ObjectNode =
    value?.let { readValue<ObjectNode>(it) } ?: createObjectNode()

private fun ObjectReader.nativeFacts(r: ResultSet) = NativeFacts(
    r.getString("billing_id"), nativeObject(r.getString("payload")), r.getInt("evidence_rank"),
    nativeObject(r.getString("origin")), nativeObject(r.getString("delivery")),
    nativeObject(r.getString("conflict_payload")).takeUnless { it.isEmpty },
)

private const val HOLD_COLUMNS = """h.ledger_week,h.hold_team_id,h.hold_public_model,h.hold_api,h.hold_endpoints,h.hold_catalog_revision,h.hold_accepted_at,
    h.hold_amount,h.hold_max_input_tokens,h.hold_max_output_tokens,h.hold_state,h.hold_reason,h.hold_media_limits,h.hold_native_billing_id,
    h.hold_wallet_backed,h.hold_key_id,h.hold_tokens_only,h.sale_amount>=0 AS sale_posted,coalesce(nullif(h.hold_currency,''),w.currency,'') AS currency
    ,l.quote_at AS lease_quote_at"""
private const val HOLD_SETTLEMENT_JOINS = """LEFT JOIN billing_wallet w ON w.team_id=h.hold_team_id AND NOT w.deleted
    LEFT JOIN billing_prepaid_lease l ON l.ledger_week=h.ledger_week AND l.id=h.hold_lease_id"""

internal fun JdbcTemplate.walletHold(request: String): WalletHold? = query("""SELECT $HOLD_COLUMNS FROM billing_request h $HOLD_SETTLEMENT_JOINS
    WHERE ${ledgerRequest("h")} AND h.hold_state<>'none' AND NOT h.hold_deleted AND NOT h.deleted""",
    { r,_ -> r.readHold(request) }, request).singleOrNull()

internal fun JdbcTemplate.lockWalletHold(request: String): WalletHold? {
    // A native bill has its own billing ID. All writers of the original hold also lock this original request row.
    val locked = queryForList("""SELECT request_id FROM billing_request
        WHERE ${ledgerRequest()} AND hold_state<>'none' AND NOT hold_deleted AND NOT deleted FOR UPDATE""", String::class.java, request)
    return if (locked.isEmpty()) null else walletHold(request)
}

internal fun JdbcTemplate.hasWalletDispatchEvidence(request: String, ignoreNewTask: Boolean = false) =
    request in dispatchedHolds(mapOf(request to null),ignoreNewTask)

internal fun JdbcTemplate.encumbered(id: String) = queryForObject("""SELECT EXISTS(SELECT FROM billing_request
    WHERE ${ledgerRequest()} AND (hold_batch_parent<>'$UNASSIGNED_UUID' OR hold_realtime_armed))""", Boolean::class.java,id) == true

/** Releases from the locked rows are the only amounts that can return to a wallet or cancel an outstanding TPM estimate. */
internal fun JdbcTemplate.releaseHolds(releases: List<HoldRelease>): List<Pair<UUID, BigDecimal>> {
    if (releases.isEmpty()) return emptyList()
    val rows = ReceiptRows("text,date,text",releases.map { listOf(it.request,it.week,it.reason) })
    return query("""WITH locked AS MATERIALIZED (
        SELECT h.ledger_week,h.request_id,v.reason FROM unnest(${rows.bindings}) v(id,week,reason)
        JOIN billing_request h ON h.request_id=v.id AND h.ledger_week=coalesce(v.week,billing_uuid_week(v.id),
          (SELECT ref.ledger_week FROM billing_reference_week ref WHERE ref.kind='request' AND ref.reference=v.id))
        WHERE h.hold_state IN ('held','review') AND NOT h.deleted AND NOT h.hold_deleted
        ORDER BY h.ledger_week,h.request_id COLLATE "C" FOR UPDATE OF h
    ), released AS (
        UPDATE billing_request h SET hold_state='released',hold_reason=l.reason,
            hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp()
        FROM locked l WHERE (h.ledger_week,h.request_id)=(l.ledger_week,l.request_id)
        RETURNING h.request_id,h.hold_team_id,h.hold_amount,h.hold_wallet_backed,l.reason
    ), rates AS ($RELEASE_UNDISPATCHED_TOKENS
    ) SELECT hold_team_id,sum(hold_amount) FROM released WHERE hold_wallet_backed GROUP BY hold_team_id ORDER BY hold_team_id""",
        { row,_ -> row.getObject(1,UUID::class.java) to row.getBigDecimal(2) },*rows.args)
}

internal fun JdbcTemplate.reviewTimedOutMedia(requests: Array<String>) {
    update("""UPDATE billing_request b SET hold_state='review',hold_reason='media_result_timeout',hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp()
        FROM unnest(?::text[]) i(id) WHERE b.request_id=i.id AND b.ledger_week=coalesce(billing_uuid_week(i.id),
            (SELECT ledger_week FROM billing_reference_week WHERE kind='request' AND reference=i.id))
        AND b.hold_state='held' AND NOT b.hold_deleted AND NOT b.deleted""", requests)
}

internal fun JdbcTemplate.registerLedgerWeek(start: LocalDate) =
    update("INSERT INTO billing_ledger_week(ledger_week) VALUES (?) ON CONFLICT DO NOTHING", start)

internal fun JdbcTemplate.reviewTimedOutBatches(parents: List<UUID>) {
    update("""UPDATE billing_request SET hold_state='review',hold_reason='batch_result_timeout',hold_updated_at=statement_timestamp(),last_update_time=statement_timestamp()
        WHERE hold_batch_parent<>'$UNASSIGNED_UUID' AND hold_batch_parent=ANY(?::uuid[]) AND hold_state='held' AND NOT hold_deleted AND NOT deleted""", parents.toTypedArray())
}

// The wallet consumes only the rows returned by this update, in a single data-modifying CTE.
internal const val RELEASE_BATCH_ROWS = """UPDATE billing_request h SET last_update_time=statement_timestamp(),hold_updated_at=statement_timestamp(),
            hold_state='released',hold_reason=?,sale_status='not_billable'
            WHERE hold_batch_parent<>'$UNASSIGNED_UUID' AND hold_batch_parent=?
            AND (hold_state='held' OR (hold_state='review' AND hold_reason='batch_result_timeout')) AND NOT hold_deleted AND NOT deleted
            AND NOT EXISTS($METERED_BATCH_ROW)
            RETURNING hold_team_id,hold_amount,hold_wallet_backed"""
