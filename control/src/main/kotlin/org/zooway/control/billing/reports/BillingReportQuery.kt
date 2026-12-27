package org.zooway.control.billing.reports

import org.zooway.control.accounts.portal.requirePortalMember
import org.zooway.control.billing.SupplierStatement
import org.zooway.control.billing.ledger.BillingEvidenceJournal
import org.zooway.control.billing.ledger.ChatBillingFacts
import org.zooway.control.billing.ledger.readAttempts
import org.zooway.control.billing.ledger.readEvidence
import org.zooway.control.billing.ledgerRequest
import org.zooway.control.config.DeploymentTime
import org.zooway.control.db.ControlListPage
import org.zooway.control.db.UNASSIGNED_UUID
import org.zooway.control.db.listPage
import org.zooway.control.http.HistoryWindow
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Instant
import java.util.Currency
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode

private fun invoiceAmount(amount: BigDecimal, currency: String): BigDecimal? {
    val places = try { Currency.getInstance(currency).defaultFractionDigits } catch (_: IllegalArgumentException) { -1 }
    return if (places >= 0) amount.setScale(places, RoundingMode.HALF_UP) else null
}

@Component
internal class BillingReportQuery(
    private val db: JdbcTemplate,
    tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    private val journal: BillingEvidenceJournal = BillingEvidenceJournal(mapper),
) {
    private val auditJson = mapper.readerFor(JsonNode::class.java).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    private val facts = ChatBillingFacts(mapper)
    private val read = TransactionTemplate(tx.transactionManager!!).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
    }

    fun requireMember(user: UUID, team: UUID) = db.requirePortalMember(user, team)

    /** Portal receipts are scoped to the caller's own requests. A hold can arrive before the outcome. */
    fun receipt(user: UUID, team: UUID, request: String): Map<String, Any?> = read.execute {
        requireMember(user, team)
        // A revoked Key still identifies its historical owner. A hold can fill only an unassigned owner.
        // Read the original debit and reservation, never the team's current billing mode. A forced
        // lease release is still prepaid. A native bill can have its hold on the originating request.
        val row = db.queryForList("""SELECT true AS ready,r.request_id AS "requestId",r.sale_status AS "saleStatus",
            k.team_id AS "teamId",k.id AS "keyId",facts.credential_kind AS "credentialKind",facts.protocol,facts.delivered,
            CASE WHEN r.public_model='' AND r.hold_key_id=k.id AND r.hold_team_id=k.team_id AND NOT r.hold_deleted
                THEN r.hold_public_model ELSE r.public_model END AS "publicModel",
            nullif(r.accepted_at,TIMESTAMPTZ 'epoch') AS "acceptedAt",$DELIVERED_TOKENS,
            coalesce(a.cache_write_1h,-1) AS "cacheWrite1hTokens",
            CASE WHEN r.sale_status='priced' AND r.hold_state<>'review' AND r.sale_quote->>'unit' IN ('NATIVE','MIXED')
                THEN r.sale_quote END AS "unitQuote",
            $HISTORICAL_BILLING_MODE AS "billingMode",
            CASE WHEN e.amount<=0 THEN (-e.amount)::text ELSE '-1' END AS "debitedAmount",
            coalesce(w.currency,'') AS "debitedCurrency",
            CASE WHEN r.sale_status='priced' AND r.hold_state<>'review' THEN r.sale_amount::text ELSE '-1' END AS "saleAmount",
            coalesce(nullif(r.sale_currency,''),r.hold_currency) AS "saleCurrency",
            r.hold_state AS "holdState",r.hold_amount::text AS "holdAmount",r.hold_reason AS "holdReason",
            r.hold_currency AS "holdCurrency",r.hold_wallet_backed AS "holdWalletBacked"
            FROM billing_request r JOIN account_api_key k ON k.id=coalesce(nullif(r.key_id,'$UNASSIGNED_UUID'),
                CASE WHEN NOT r.hold_deleted THEN r.hold_key_id END)
            LEFT JOIN billing_attempt a ON $DELIVERED_ATTEMPT
            LEFT JOIN billing_wallet_entry e ON e.ledger_week=r.ledger_week AND e.kind='sale'
                AND e.reference=r.request_id AND e.team_id=k.team_id AND NOT e.deleted
            LEFT JOIN billing_wallet w ON w.team_id=e.team_id AND NOT w.deleted
            ${customerDelivery(journal.oldestDay())}
            WHERE ${ledgerRequest("r")} AND NOT r.deleted AND k.user_id=? AND k.team_id=? AND NOT k.diagnostic
            AND (r.team_id=k.team_id OR (r.team_id='$UNASSIGNED_UUID' AND r.hold_team_id=k.team_id AND NOT r.hold_deleted))
            AND (r.hold_state='none' OR (r.hold_team_id=k.team_id AND r.hold_key_id IN ('$UNASSIGNED_UUID',k.id)))""",
            request, user, team).singleOrNull() ?: return@execute mapOf("ready" to false)
        val receipt = row - "unitQuote" + ("nativeLines" to receiptLines(row["unitQuote"]))
        if (receipt["credentialKind"] == "playground") receipt - "keyId" else receipt
    }

    // Include only metered units (e.g. a web search alongside tokens). The cost basis and
    // candidate identifiers in the historical quote are for operators only.
    private fun receiptLines(value: Any?): Map<String, Map<String, String>> {
        if (value == null) return emptyMap()
        val quote = db.expandBookedQuotes(mapper, auditJson, listOf(value), listOf(null)).single()
        return quote.path("lines").properties().filter { it.value.hasNonNull("quantity") }.associate { (name, line) ->
            name to mapOf("unit" to line.path("unit").asString(),
                "quantity" to line.path("quantity").decimalValue().toPlainString(),
                "amount" to line.path("amount").decimalValue().toPlainString())
        }
    }

    fun request(id: String): Map<String, Any?> = read.execute { billDetails(id) }

    private fun billDetails(id: String): Map<String, Any?> {
        val request = db.queryForList("""SELECT first_seen_at,request_id,accepted_at,team_id,public_model,delivered_attempt_id,
            sale_status,sale_currency,sale_amount,sale_quote,hold_state,outcome_fact->'_review' AS outcome_conflict
            FROM billing_request WHERE ${ledgerRequest()} AND NOT deleted""", id).singleOrNull() ?: missing()
        val attempts = db.queryForList("""SELECT request_id,attempt_id,started_at,provider_id,endpoint_id,public_model,usage_status,
            cache_hit,cache_miss,cache_write,cache_write_1h,output_tokens,
            purchase_status,purchase_currency,purchase_amount,purchase_quote,create_time,last_update_time,deleted
            FROM billing_attempt WHERE ${ledgerRequest()} AND NOT deleted ORDER BY started_at,attempt_id""", id)
        val native = db.queryForList("""SELECT request_id,attempt_id,item_id,payload,origin,delivery,conflict_payload
            FROM billing_native_usage WHERE billing_id=? AND NOT deleted""", id)
            .singleOrNull()?.let { row -> listOf("payload", "origin", "delivery", "conflict_payload").fold(row.toMap()) { acc, key -> withJson(acc, key) } }
        val adjustments = db.queryForList("SELECT * FROM billing_adjustment WHERE request_id=? AND NOT deleted ORDER BY recorded_at,id", id)
        val quantities = attempts.map { row -> BookedTokenRow(row["endpoint_id"] as String,row["public_model"] as String,
            row["cache_hit"] as Long,row["cache_miss"] as Long,row["output_tokens"] as Long) }
        val delivered = attempts.indexOfFirst { it["attempt_id"] == request["delivered_attempt_id"] }
        val priced = db.expandBookedQuotes(mapper, auditJson, listOf(request["sale_quote"]) + attempts.map { it["purchase_quote"] },
            listOf(quantities.getOrNull(delivered)) + quantities)
        val conflictRows = if (attempts.any { it["usage_status"]=="conflicting_records" }) db.readAttempts(facts, id, conflictsOnly=true) else emptyMap()
        val details = attempts.mapIndexed { i,row ->
            val attempt = withJson(row + ("purchase_quote" to priced[i+1]),"purchase_quote")
            if (row["usage_status"] != "conflicting_records") return@mapIndexed attempt
            val attemptId = row.getValue("attempt_id") as String
            val rowFacts = conflictRows[attemptId] ?: return@mapIndexed attempt
            val conflict = listOfNotNull(rowFacts.start?.let { "start" to reviewFact(it) },
                rowFacts.finish?.let { "finish" to reviewFact(it) }).toMap()
            if (conflict.isEmpty()) attempt else attempt + ("receiptReview" to conflict)
        }
        val fields = withJson(request - setOf("first_seen_at","outcome_conflict") + ("sale_quote" to priced.first()), "sale_quote") + mapOf("attempts" to details,
            "adjustments" to adjustments) + if (native == null) emptyMap() else mapOf("nativeEvidence" to native)
        val evidence = db.readEvidence(journal, id, (request.getValue("first_seen_at") as Timestamp).toInstant())
        val outcome = request["outcome_conflict"]?.let { mapOf("outcomeConflict" to auditJson.readTree(it.toString())) }.orEmpty()
        return fields + outcome + mapOf("evidence" to evidence.records, "evidenceExpired" to evidence.expired)
    }

    private fun reviewFact(fact: ObjectNode): ObjectNode {
        if (fact.has("_booked")) return mapper.createObjectNode().put("fingerprint",fact.path("_digest").asString())
        fact.put("fingerprint", fact.remove("_digest").asString())
        fact.remove("_conflict")
        fact.remove("_review")?.let { fact.set("conflict", it) }
        return fact
    }

    private fun withJson(row: Map<String, Any?>, key: String): Map<String, Any?> {
        val value = row[key]?.let { if (it is JsonNode) it else auditJson.readTree(it.toString()) }
        when (key) {
            "payableRates" -> displayRates(value)
            "purchase_quote", "sale_quote" -> if (value != null) {
                for (name in listOf("baseRates", "unitRatesBeforeDiscount", "payableRates")) displayRates(value.get(name))
                displayRates(value.path("purchaseBasis").get("rates"))
                for (line in value.path("lines").values()) {
                    if (line is ObjectNode && line.get("baseRate")?.isNull == true) line.put("baseRate", -1)
                }
            }
        }
        return row + (key to value)
    }

    fun nativeUsage(endpointId: String?, limit: Int, offset: Int, requestId: String? = null,
                    from: Instant? = null, to: Instant? = null): List<Map<String, Any?>> {
        checkBillingPage(limit, offset)
        val window = if (!requestId.isNullOrBlank() && from == null && to == null) null else HistoryWindow.require(from,to)
        val filter = listOfNotNull("NOT n.deleted", endpointId?.let { "n.endpoint_id=?" }, requestId?.let { "n.request_id=?" },
            window?.let { "n.observed_at>=? AND n.observed_at<?" })
            .joinToString(" AND ", prefix = "WHERE ")
        val args = listOfNotNull<Any>(endpointId, requestId,window?.fromSql,window?.toSql, limit, offset).toTypedArray()
        return db.queryForList("""SELECT n.endpoint_id,n.event_kind,n.item_id,n.request_id,n.attempt_id,n.observed_at,n.billing_id,
            CASE WHEN n.conflict_payload<>'{}'::jsonb THEN 'conflicting_records' WHEN a.purchase_status<>'priced' THEN a.purchase_status
                 ELSE r.sale_status END AS status,a.purchase_status,a.purchase_amount,a.purchase_currency,r.sale_status,
            r.sale_amount,r.sale_currency,n.payload,n.conflict_payload FROM billing_native_usage n
            JOIN billing_reference_week ref ON ref.kind='request' AND ref.reference=n.billing_id
            JOIN LATERAL (SELECT sale_amount,sale_currency,sale_status FROM billing_request
                WHERE ledger_week=ref.ledger_week AND request_id=n.billing_id AND NOT deleted LIMIT 1) r ON true
            JOIN LATERAL (SELECT purchase_status,purchase_amount,purchase_currency FROM billing_attempt
                WHERE ledger_week=ref.ledger_week AND request_id=n.billing_id AND attempt_id=n.billing_id AND NOT deleted LIMIT 1) a ON true
            $filter ORDER BY n.observed_at DESC,n.endpoint_id,n.event_kind,n.item_id LIMIT ? OFFSET ?""", *args)
            .map { withJson(withJson(it, "payload"), "conflict_payload") }
    }

    fun pending(limit: Int, offset: Int): List<Map<String, Any?>> {
        checkBillingPage(limit, offset)
        return db.queryForList("SELECT * $pendingRows $pendingOrder LIMIT ? OFFSET ?", limit, offset)
    }

    fun pendingPage(number: Int, size: Int): Map<String, Any> = read.execute {
        db.listPage(ControlListPage(number, size), "SELECT count(*) $pendingRows", "SELECT * $pendingRows $pendingOrder")
    }

    private val pendingOrder = "ORDER BY event_time NULLS FIRST,request_id,side,attempt_id"
    private val pendingRows = """FROM (
            SELECT a.request_id,a.attempt_id,'purchase' AS side,a.purchase_status AS status,a.started_at AS event_time
            FROM billing_attempt a JOIN billing_request r ON r.ledger_week=a.ledger_week AND r.request_id=a.request_id AND NOT r.deleted
            WHERE NOT a.deleted AND a.purchase_status NOT IN ('priced','not_billable') UNION ALL
            SELECT r.request_id,NULL,'sale',r.sale_status,coalesce(nullif(r.accepted_at,TIMESTAMPTZ 'epoch'),r.first_seen_at) FROM billing_request r
            WHERE NOT r.deleted AND r.sale_status NOT IN ('priced','not_billable') AND $CUSTOMER_BILLING_ROW) p"""

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    fun teamRequests(team: UUID, from: Instant, to: Instant, limit: Int, offset: Int): List<Map<String, Any?>> =
        db.teamRequestRows(mapper, auditJson, team, from, to, limit, offset)

    fun portalStatement(user: UUID, team: UUID, window: HistoryWindow): Map<String, Any> = read.execute {
        requireMember(user, team)
        statement(team, window.from, window.to)
    }

    fun statement(team: UUID, from: Instant, to: Instant): Map<String, Any> {
        val window = HistoryWindow.require(from,to)
        return read.execute {
            val weeks = db.historyWeeks(window)
            val args = arrayOf<Any>(team, window.fromSql, window.toSql)
            val totals = db.query("""SELECT sale_currency,sum(sale_amount) AS base,sum(coalesce(x.amount,0)) AS corrections
                FROM billing_request r LEFT JOIN LATERAL (SELECT sum(amount) AS amount FROM billing_adjustment
                WHERE request_id=r.request_id AND attempt_id='' AND NOT deleted) x ON true
                WHERE NOT r.deleted AND r.ledger_week IN $weeks AND team_id=? AND accepted_at>=? AND accepted_at<? AND sale_status='priced' AND sale_amount>=0 AND $CUSTOMER_BILLING_ROW
                GROUP BY sale_currency ORDER BY sale_currency""",
                { r, _ ->
                    val currency = r.getString("sale_currency")
                    val base = r.getBigDecimal("base")
                    val corrections = r.getBigDecimal("corrections")
                    val exact = base + corrections
                    mapOf("currency" to currency, "charges" to base, "adjustments" to corrections, "exact" to exact,
                        "rounded" to invoiceAmount(exact, currency))
                }, *args)
            val statuses = db.queryForList("""SELECT sale_status AS status,count(*) AS requests FROM billing_request r
                WHERE NOT r.deleted AND r.ledger_week IN $weeks AND r.team_id=? AND r.accepted_at>=? AND r.accepted_at<? AND $CUSTOMER_BILLING_ROW
                GROUP BY sale_status ORDER BY sale_status""", *args)
            val breakdown = db.queryForList("""WITH charges AS (
                SELECT (r.accepted_at AT TIME ZONE ?)::date AS day,r.public_model,r.sale_currency,r.sale_status,
                    nullif(r.sale_amount,-1)+coalesce((SELECT sum(amount) FROM billing_adjustment x WHERE x.request_id=r.request_id
                        AND x.attempt_id='' AND NOT x.deleted),0) AS amount,nullif(a.cache_hit,-1) AS cache_hit,nullif(a.cache_miss,-1) AS cache_miss
                FROM billing_request r LEFT JOIN billing_attempt a ON a.ledger_week IN $weeks AND a.ledger_week=r.ledger_week AND a.request_id=r.request_id AND a.attempt_id=r.delivered_attempt_id
                    AND a.usage_status='consistent' AND NOT a.deleted
                WHERE r.ledger_week IN $weeks AND r.team_id=? AND r.accepted_at>=? AND r.accepted_at<? AND NOT r.deleted AND $CUSTOMER_BILLING_ROW
            ) SELECT grouping(day) AS model_group,day,public_model AS "publicModel",sale_currency AS currency,count(*) AS requests,
                count(*) FILTER(WHERE sale_status NOT IN ('priced','not_billable')) AS "pendingRequests",
                sum(amount) FILTER (WHERE sale_status='priced') AS amount,
                coalesce(sum(cache_hit) FILTER(WHERE cache_miss IS NOT NULL),-1) AS "cacheHitTokens",
                coalesce(sum(cache_hit::numeric+cache_miss),-1) AS "inputTokens",
                coalesce(sum(cache_hit) FILTER(WHERE cache_miss IS NOT NULL)/nullif(sum(cache_hit::numeric+cache_miss),0),-1) AS "cacheHitRate"
            FROM charges GROUP BY GROUPING SETS ((day,sale_currency),(public_model,sale_currency)) ORDER BY day,amount DESC NULLS LAST,"publicModel",currency""",DeploymentTime.postgresZone,*args)
            val daily = breakdown.filter { it["model_group"]==0 }.map { it-"model_group"-"publicModel" }
            val models = breakdown.filter { it["model_group"]==1 }.map { it-"model_group"-"day" }
            mapOf("from" to from, "to" to to, "timeZone" to DeploymentTime.zone.id, "totals" to totals,
                "statuses" to statuses, "dailyTrend" to daily, "topModels" to models,
                "settlements" to db.teamSettlements(team, window, weeks))
        }
    }

    fun compare(s: SupplierStatement): Map<String, Any?> = read.execute { compareSnapshot(s) }

    private fun compareSnapshot(s: SupplierStatement): Map<String, Any?> {
        val window = HistoryWindow.require(s.from,s.to)
        val weeks = db.historyWeeks(window)
        val quantities = mapOf("cacheHitTokens" to s.cacheHitTokens, "cacheMissTokens" to s.cacheMissTokens, "outputTokens" to s.outputTokens,
            "cacheWriteTokens" to s.cacheWriteTokens, "cacheWrite1hTokens" to s.cacheWrite1hTokens)
        if (s.endpointId.isBlank() || quantities.values.filterNotNull().any { it.signum() < 0 }) {
            badInput("Expected an endpoint and nonnegative supplier token counts")
        }
        if ((s.currency == null) != (s.amount == null) || s.amount?.signum() == -1) badInput("Provide currency and nonnegative amount together")
        if (s.amount == null && s.nativeUsage.isEmpty() && quantities.values.all { it == null }) badInput("Provide at least one supplier quantity or an amount")
        // A native charge can have a known amount with no text-token buckets. Any missing
        // applicable observation makes that supplier quantity incomparable for this period.
        validateSupplierUnits(s.nativeUsage)
        // A confirmed rejection contributes zero billable units. Keep the original, unreported token counters unknown.
        val rejected = "a.usage_status='not_billable' AND a.purchase_status='priced' AND a.purchase_amount=0"
        val checked = """WITH observations AS (
            SELECT a.request_id,a.attempt_id,a.started_at=TIMESTAMPTZ 'epoch' AS time_unknown,
                CASE WHEN $rejected THEN 0 WHEN usage_status='consistent' THEN nullif(cache_hit,-1) END AS hit,
                CASE WHEN $rejected THEN 0 WHEN usage_status='consistent' THEN nullif(cache_miss,-1) END AS miss,
                CASE WHEN $rejected THEN 0 WHEN usage_status='consistent' THEN nullif(output_tokens,-1) END AS output,
                CASE WHEN $rejected THEN 0 WHEN usage_status='consistent' THEN nullif(cache_write,-1) END AS writes,
                CASE WHEN $rejected THEN 0 WHEN usage_status='consistent' THEN coalesce(nullif(cache_write_1h,-1),CASE WHEN cache_write=0 THEN 0 END) END AS writes_1h,
                purchase_status,purchase_currency,nullif(purchase_amount,-1)+coalesce(x.amount,0) AS adjusted_cost
            FROM billing_attempt a JOIN billing_request r ON r.ledger_week=a.ledger_week AND r.request_id=a.request_id AND NOT r.deleted
            LEFT JOIN LATERAL (SELECT sum(amount) AS amount FROM billing_adjustment
                WHERE request_id=a.request_id AND attempt_id=a.attempt_id AND NOT deleted) x ON true
            WHERE NOT a.deleted AND a.ledger_week IN $weeks AND r.ledger_week IN $weeks AND a.endpoint_id=? AND ((a.started_at>=? AND a.started_at<?) OR
                (? AND a.started_at=TIMESTAMPTZ 'epoch' AND r.first_seen_at>=? AND r.first_seen_at<? AND EXISTS (SELECT FROM billing_native_usage n
                    WHERE n.billing_id=a.request_id AND n.billing_id=a.attempt_id AND NOT n.deleted
                        AND (a.purchase_status<>'not_billable' OR n.conflict_payload<>'{}'::jsonb))))), checked AS (
            SELECT observations.*, ((? AND hit IS NULL) OR (? AND miss IS NULL) OR (? AND output IS NULL)
                OR (? AND writes IS NULL) OR (? AND writes_1h IS NULL)) AS missing_usage,
                (time_unknown OR purchase_status NOT IN ('priced','not_billable') OR
                    (purchase_status='priced' AND purchase_currency IS DISTINCT FROM ?)) AS missing_price
            FROM observations)"""
        val start = window.fromSql
        val end = window.toSql
        val args = arrayOf<Any?>(s.endpointId, start, end, s.nativeUsage.isNotEmpty(), start, end, s.cacheHitTokens != null,
            s.cacheMissTokens != null, s.outputTokens != null, s.cacheWriteTokens != null, s.cacheWrite1hTokens != null, s.currency)
        val result = db.queryForMap("""$checked SELECT count(*) AS attempts,
            count(*) FILTER (WHERE missing_usage) AS pending,
            count(*) FILTER (WHERE missing_usage OR (? AND missing_price)) AS pending_attempts,
            CASE WHEN count(hit)=count(*) THEN coalesce(sum(hit),0) END AS "cacheHitTokens",
            CASE WHEN count(miss)=count(*) THEN coalesce(sum(miss),0) END AS "cacheMissTokens",
            CASE WHEN count(output)=count(*) THEN coalesce(sum(output),0) END AS "outputTokens",
            CASE WHEN count(writes)=count(*) THEN coalesce(sum(writes),0) END AS "cacheWriteTokens",
            CASE WHEN count(writes_1h)=count(*) THEN coalesce(sum(writes_1h),0) END AS "cacheWrite1hTokens",
            count(*) FILTER (WHERE time_unknown OR purchase_status NOT IN ('priced','not_billable')) AS pending_cost,
            count(*) FILTER (WHERE purchase_status='priced' AND purchase_currency IS DISTINCT FROM ?) AS other_currency,
            coalesce(sum(adjusted_cost) FILTER (WHERE NOT time_unknown AND purchase_status='priced' AND purchase_currency=?),0) AS cost FROM checked""",
            *args, s.amount != null, s.currency, s.currency)
        val native = compareSupplierUnits(db, checked, args, s, auditJson)
        fun number(key: String) = result.getValue(key).toString().toBigInteger()
        val delta = buildMap<String, BigInteger?> {
            for ((key, reported) in quantities) if (reported != null) put(key, result[key]?.toString()?.toBigInteger()?.minus(reported))
        }
        val pendingCost = s.amount != null && (number("pending_cost").signum() > 0 || number("other_currency").signum() > 0)
        val cost = result["cost"] as BigDecimal
        val amountDelta = if (s.amount == null || s.currency == null || pendingCost) null else {
            (invoiceAmount(cost, s.currency) ?: cost) - s.amount
        }
        val status = when {
            number("attempts").signum() == 0 -> "no_records"
            number("pending").signum() > 0 || pendingCost || native.units.values.any { it.status == "pending" } -> "pending"
            native.units.values.any { it.status == "no_records" } -> "no_records"
            native.units.values.any { it.status == "mismatch" } -> "mismatch"
            delta.values.any { it?.signum() != 0 } || (amountDelta != null && amountDelta.signum() != 0) -> "mismatch"
            else -> "matched"
        }
        val pending = number("pending_attempts") + native.additionalPending.toBigInteger()
        return mapOf("status" to status, "attempts" to number("attempts"), "pendingUsageAttempts" to number("pending") + native.additionalUsage.toBigInteger(),
            "pendingCostAttempts" to number("pending_cost"), "confirmedAttempts" to number("attempts") - pending, "pendingAttempts" to pending,
            "nativeComparison" to native.units,
            "tokenDelta" to delta, "currency" to s.currency, "knownCost" to cost.takeIf { s.amount != null }, "amountDelta" to amountDelta)
    }

    fun supplier(endpoint: String, reference: String): Map<String, Any?> = read.execute {
        val ref = label(reference, 256)
        val row = db.queryForList("""SELECT received_at,statement,first_comparison,operator_id FROM billing_supplier_statement
            WHERE endpoint_id=? AND reference=? AND NOT deleted""", endpoint, ref).singleOrNull() ?: missing()
        val statement = mapper.readValue(row.getValue("statement").toString(), SupplierStatement::class.java)
        val first = auditJson.readTree(row.getValue("first_comparison").toString())
        for (unit in first.path("nativeComparison").values()) {
            if (unit is ObjectNode && unit.get("observed")?.isNull == true) unit.put("observed", -1)
        }
        mapOf("reference" to ref, "receivedAt" to row["received_at"], "operatorId" to row["operator_id"], "statement" to statement,
            "firstComparison" to first, "currentComparison" to compare(statement))
    }
}
