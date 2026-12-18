package org.zooway.control.customerrate

internal const val RATE_CHAT_APIS = "('chat/completions','responses','messages','systemone','gemini/generateContent','gemini/streamGenerateContent')"

/** Summary days and accepted days can differ. The ID identifies exactly one ledger month even
 * for a non-UUID request first seen under a different date. Both arguments are fixed SQL column names. */
internal fun billingHasKeyCall(request: String, key: String) = """EXISTS(
    SELECT FROM billing_request b WHERE b.ledger_week=coalesce(billing_uuid_week($request),
        (SELECT ref.ledger_week FROM billing_reference_week ref WHERE ref.kind='request' AND ref.reference=$request))
    AND b.request_id=$request AND b.key_id::text=$key AND NOT b.deleted)"""

// The partition has already been validated and locked by the caller.
internal fun partitionCalls(child: String) = """
    SELECT r.request_bucket,r.key_id,jsonb_object_agg(r.request_id,jsonb_build_array(
        CASE WHEN r.http_status=429 THEN 1 WHEN r.http_status BETWEEN 200 AND 299 AND r.api IN $RATE_CHAT_APIS
            AND NOT ${billingHasKeyCall("r.request_id","r.key_id")}
            THEN 2 ELSE 0 END, CASE WHEN k.id IS NULL THEN 0 ELSE (extract(epoch FROM r.occurred_at)*1000000)::bigint END)) AS calls
    FROM $child r LEFT JOIN account_api_key k ON k.id::text=r.key_id AND k.team_id::text=r.team_id AND k.user_id::text=r.user_id
    WHERE r.request_bucket>=? AND r.finished AND NOT r.deleted AND r.key_id<>'' GROUP BY r.request_bucket,r.key_id"""

// The late-call INSERT checks the live summary in the same statement as archived ownership.
internal const val FINISHED_RATE_CALL = """EXISTS(SELECT FROM report_model_request r
    WHERE r.request_bucket=i.bucket AND r.request_id=i.request AND r.finished AND NOT r.deleted)"""
