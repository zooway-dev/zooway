"""Post-load checks over the request IDs actually returned by the SSE driver."""
import uuid
from decimal import Decimal

LEDGERS = ("billing_request", "billing_attempt", "billing_wallet_entry", "billing_prepaid_lease",
           "billing_wallet", "billing_evidence", "report_model_request", "report_trace_event",
           "report_inference_piece")


def ledger_snapshot(sql):
    result = {}
    for name in LEDGERS:
        stats = sql(f"""WITH relations AS (
            SELECT '{name}'::regclass AS relid UNION SELECT relid FROM pg_partition_tree('{name}'::regclass))
            SELECT (SELECT count(*) FROM {name}),coalesce(sum(n_tup_ins),0),coalesce(sum(n_tup_upd),0),
                   coalesce(sum(n_tup_del),0) FROM pg_stat_user_tables JOIN relations USING(relid)""")
        result[name] = dict(zip(("online", "inserts", "updates", "deletes"), map(int, stats.split("|"))))
    return result


def incomplete_response_ids(rows):
    return [r["id"] for r in rows if not r["ok"] and r.get("httpStatus") == 200 and r["id"]]


def incomplete_sales(sql, team, ids):
    if not ids:
        return []
    request_ids=",".join("'" + str(uuid.UUID(rid)) + "'" for rid in ids)
    records=sql(f"""SELECT e.request_id,e.amount,r.hold_amount,r.hold_state,r.sale_status,
                     a.purchase_status,a.cache_hit,a.cache_miss,a.output_tokens
                 FROM billing_wallet_entry e JOIN billing_request r USING (ledger_week,request_id)
                 JOIN billing_attempt a ON a.ledger_week=r.ledger_week AND a.request_id=r.request_id
                                       AND a.attempt_id=r.delivered_attempt_id
                 WHERE e.team_id='{uuid.UUID(team)}' AND e.request_id IN ({request_ids})
                   AND e.kind='sale' AND NOT e.deleted""")
    charged=[]
    for line in records.splitlines():
        rid,amount,hold,*facts=line.split("|")
        assert Decimal(amount)==Decimal("-.000168") and Decimal(hold)==Decimal(".000640"), line
        assert facts==["settled","priced","priced","80","20","12"], line
        charged.append(rid)
    assert len(charged)==len(set(charged))
    return charged


def diagnostic_events(sql, label, sales):
    assert label.isalnum()
    result = {}
    for table in ("report_inference_piece", "report_trace_event"):
        counts = sql(f"""SELECT event_name,count(DISTINCT r.request_id) FROM {table} r
            JOIN bench.accepted b ON b.request_id=r.request_id AND b.stage='{label}'
            WHERE NOT r.deleted GROUP BY event_name ORDER BY event_name""")
        result[table] = {n:int(k) for n,k in (line.split("|") for line in counts.splitlines())}
    body=("chat_requesting","send_to_provider","sse_answer")
    trace=("gateway_request_finished","gateway_request_started","gateway_route_selected",
           "protocol_request_finished","upstream_attempt_finished","upstream_attempt_started")
    checks=[result[table].get(event,0) for table,events in
            (("report_inference_piece",body),("report_trace_event",trace)) for event in events]
    if all(n==sales for n in checks):
        result["requestsWithAllNineEvents"]=sales
    else:
        # Aggregate after the timed load; missing events can overlap on the same request.
        eligible=f"SELECT request_id FROM bench.accepted WHERE stage='{label}'"
        included=f"""SELECT r.request_id,r.event_name FROM report_inference_piece r JOIN ids USING(request_id)
                     WHERE NOT r.deleted AND r.event_name IN {body}
                     UNION ALL
                     SELECT r.request_id,r.event_name FROM report_trace_event r JOIN ids USING(request_id)
                     WHERE NOT r.deleted AND r.event_name IN {trace}"""
        complete=f"SELECT request_id FROM ({included}) e GROUP BY request_id HAVING count(DISTINCT event_name)=9"
        result["requestsWithAllNineEvents"]=int(sql(f"WITH ids AS MATERIALIZED ({eligible}) SELECT count(*) FROM ({complete}) f"))
    return result


def check_wallet(sql, team, training_sales, stages):
    count, delta = sql(f"""SELECT count(*),sum(amount) FROM billing_wallet_entry
        WHERE team_id='{team}' AND kind='sale' AND NOT deleted""").split("|")
    balance, reserved = sql(f"SELECT balance,reserved FROM billing_wallet WHERE team_id='{team}'").split("|")
    successful = int(sql("SELECT count(*) FROM bench.accepted"))
    recorded = {rid for score in stages.values() for rid in score.get("accounts", {}).get("chargedIncomplete", [])}
    candidates = {rid for score in stages.values() for rid in score.get("accounts", {}).get("incompleteHttp200Ids", [])}
    incomplete = set(incomplete_sales(sql, team, recorded | candidates))
    assert recorded <= incomplete, (recorded, incomplete)
    charged = int(count)
    assert charged == training_sales + successful + len(incomplete), (charged, training_sales, successful, incomplete)
    assert Decimal(delta or "0") == -Decimal(".000168") * charged, (charged, delta)
    assert Decimal(balance) == Decimal(1000) + Decimal(delta or "0") and Decimal(reserved) == 0, (balance, delta, reserved)
    return dict(successful=successful, trainingSales=training_sales, chargedIncomplete=len(incomplete),
                chargedIncompleteRequestIds=sorted(incomplete), lateIncompleteCharges=sorted(incomplete-recorded),
                charges=charged, debited=str(-Decimal(delta or "0")), balance=balance, reserved=reserved)
