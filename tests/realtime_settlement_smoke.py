"""Race real Control HTTP requests on one prepaid Realtime wallet in PostgreSQL."""
import hashlib
import json
import secrets
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from datetime import datetime, timezone
from decimal import Decimal
from functools import partial

from accounts_smoke import call, issue_model_key, postgres
from bailian_media_smoke import launch
from chat_chain_smoke import ROOT
from http_report_smoke import transfer
from local_mode_smoke import wait_for
from provider_concurrency_smoke import hold_lock


MODEL = "qwen-audio-3.1-realtime-plus"
ENDPOINT = "bl-" + MODEL
HOLD = Decimal("5.177344")
COST = Decimal("0.000233")
SALE = 2 * COST


def prepare_wallet(control, operator, sql):
    # This test starts at Control's funding API, with one already validated factory endpoint.
    sql(f"UPDATE catalog_endpoint SET validation_status='passed',approved_protocols=protocols WHERE id='{ENDPOINT}'")
    key = issue_model_key(control, operator, [MODEL], wait_for_gateway=False)
    digest = hashlib.sha256(key.encode()).hexdigest()
    team, key_id = sql(f"SELECT team_id,id FROM account_api_key WHERE digest='{digest}'").split("|")
    wallet = f"/admin/v1/api/billing/wallets/{team}"
    call(control, "PUT", wallet, operator, {"billingMode": "PREPAID", "currency": "CNY"}, expect=204)
    call(control, "PUT", wallet + "/entries/" + str(uuid.uuid4()), operator,
         {"currency": "CNY", "amount": "20", "reason": "settlement regression"}, expect=204)
    price = partial(call, control, "POST", token=operator, expect=201)
    pricing = "/admin/v1/api/pricing/"
    price(pricing + "cards?id=voice", body={"currency": "CNY", "rates": {"native": {
        "textInput": "1", "audioInput": "10", "cachedTextInput": "0.5", "cachedAudioInput": "3", "textOutput": "2", "audioOutput": "8"}}})
    price(pricing + f"endpoints?id={ENDPOINT}&purpose=PURCHASE", body={"cardId": "voice"})
    price(pricing + f"endpoints?id={ENDPOINT}&purpose=SALE", body={"mode": "COST_PLUS", "currency": "CNY", "multiplier": "2"})
    price(pricing + "models?id=" + MODEL, body={"rules": [{"id": "default", "mode": "ENDPOINT_LIST"}]})
    # The delayed turns below must still be priced at the same published contract six minutes ago.
    sql(f"""UPDATE pricing_card_version SET effective_at=effective_at-interval '1 hour' WHERE card_id='voice';
        UPDATE pricing_endpoint_version SET effective_at=effective_at-interval '1 hour' WHERE endpoint_id='{ENDPOINT}';
        UPDATE pricing_policy_version SET effective_at=effective_at-interval '1 hour' WHERE public_model='{MODEL}'""")
    return team, key_id, wallet


def race(container, sql, hold, first, second):
    def waiting(application, blockers):
        statement = f"""SELECT count(*) FROM pg_stat_activity WHERE application_name='{application}'
            AND wait_event_type='Lock' AND pg_blocking_pids(pid) &&
            ARRAY(SELECT pid FROM pg_stat_activity WHERE application_name IN ({blockers}))"""
        wait_for(lambda: sql(statement), lambda count: count == "1", application + " waiting on the same turn", timeout=4)

    # Queue the two live HTTP transactions in a known order. Release the external lock only once both are waiting in PG.
    with ThreadPoolExecutor(2) as workers:
        with hold_lock(container, sql, "round-barrier", f"SELECT request_id FROM billing_request WHERE request_id='{hold}' FOR UPDATE"):
            left = workers.submit(first)
            waiting("round-control-a", "'round-barrier'")
            right = workers.submit(second)
            waiting("round-control-b", "'round-barrier','round-control-a'")
        left.result(timeout=12)
        right.result(timeout=12)


def post_usage(port, token, source, event):
    line = (json.dumps(event) + "\n").encode()
    path = f"/internal/observability/logs/protocol/{source}/billing/{hashlib.sha256(line).hexdigest()}"
    ack = transfer(port, "PUT", path, token, 0, line)
    assert ack == (204, len(line)), (source, ack)


def check_rounds(controls, sql, container, operator, internal, root):
    a, b = controls
    team, key, wallet = prepare_wallet(a, operator, sql)
    started = datetime.now(timezone.utc).isoformat()
    session = {"team": team, "key": key, "requestId": str(uuid.uuid4()), "attemptId": str(uuid.uuid4()),
               "model": MODEL, "endpoint": ENDPOINT, "startedAt": started}
    grant = call(a, "POST", "/internal/billing/realtime/open", internal, session)
    assert grant["prepaid"] and Decimal(str(grant["amount"])) == HOLD, grant
    call(b, "POST", "/internal/billing/realtime/arm/1/3", internal, session, expect=204)
    request, attempt = session["requestId"], session["attemptId"]
    holds = [f"rt-{attempt}-{n}" for n in (1, 2, 3)]
    reservations = sql(f"""SELECT request_id,hold_state,hold_amount FROM billing_request
        WHERE hold_realtime_session='{request}' AND hold_team_id='{team}' AND hold_key_id='{key}' AND hold_realtime_armed ORDER BY request_id""")
    observed = [line.split("|") for line in reservations.splitlines()]
    assert [(rid, state, Decimal(amount)) for rid, state, amount in observed] == [(rid, "held", HOLD) for rid in holds], observed

    def totals(balance, reserved):
        row = sql(f"SELECT balance,reserved FROM billing_wallet WHERE team_id='{team}'")
        assert tuple(map(Decimal, row.split("|"))) == (balance, reserved), row

    totals(20, 3 * HOLD)
    def release(port, hold, status):
        call(port, "PUT", f"{wallet}/reservations/{hold}/release", operator, {"reason": "operator review"}, expect=status)

    # A live armed turn cannot be released. Age only the two late holds in this disposable database.
    release(a, holds[1], 409)
    sql(f"""UPDATE billing_request SET hold_accepted_at=hold_accepted_at-interval '6 minutes'
        WHERE request_id IN ('{holds[1]}','{holds[2]}')""")
    results = []
    for n, hold in enumerate(holds, start=1):
        response = f"response-{n}"
        turn_start = sql(f"SELECT to_char(hold_accepted_at AT TIME ZONE 'UTC','YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') "
                         f"FROM billing_request WHERE request_id='{hold}'")
        event = {"schemaVersion": 2, "service": "protocol", "event": "realtime_response_usage", "api": "dashscope-realtime",
                 "teamId": team, "keyId": key, "publicModel": MODEL, "providerId": "bailian-beijing", "endpointId": ENDPOINT,
                 "requestId": request, "attemptId": attempt, "upstreamResponseId": response, "fundedRound": n,
                 "startedAt": turn_start, "timestamp": datetime.now(timezone.utc).isoformat(), "status": "completed", "usageFinal": True,
                 "usage": {"input_tokens": 31, "output_tokens": 7, "input_tokens_details": {"text_tokens": 11, "audio_tokens": 20,
                           "cached_tokens": 5, "cached_tokens_details": {"text_tokens": 2, "audio_tokens": 3}},
                           "output_tokens_details": {"text_tokens": 2, "audio_tokens": 5}}}
        supplier = partial(post_usage, token=internal, event=event)
        if n == 1:
            race(container, sql, hold, partial(supplier, a, source="one-a"), partial(supplier, b, source="one-b"))
        elif n == 2:
            race(container, sql, hold, partial(release, a, hold, 204), partial(supplier, b, source="two-b"))
        else:
            race(container, sql, hold, partial(supplier, a, source="three-a"), partial(release, b, hold, 409))
        # A fresh collector stream reaches the business transaction again even if the previous upload was acknowledged.
        supplier(b, source=f"replay-{n}")
        rows = sql(f"""SELECT h.hold_state,h.hold_amount,h.hold_review_amount,b.sale_status,b.sale_amount,p.purchase_amount,
                   (SELECT count(*) FROM billing_wallet_entry WHERE request_id=h.request_id AND kind='sale'),
                   (SELECT coalesce(sum(amount),0) FROM billing_wallet_entry WHERE request_id=h.request_id AND kind='sale'
                    AND reference=u.billing_id AND team_id=h.hold_team_id)
            FROM billing_native_usage u JOIN billing_request b ON b.request_id=u.billing_id
            JOIN billing_attempt p ON p.request_id=b.request_id AND p.attempt_id=b.request_id
            JOIN billing_request h ON h.hold_native_billing_id=u.billing_id
            WHERE u.request_id='{request}' AND u.attempt_id='{attempt}' AND u.payload->>'upstreamResponseId'='{response}'
              AND h.request_id='{hold}' AND h.hold_key_id='{key}' AND h.hold_realtime_session='{request}'""")
        state, frozen, review, status, sale, cost, count, debit = rows.split("|")
        actual = (state, Decimal(frozen), Decimal(review), status, Decimal(sale), Decimal(cost), int(count), Decimal(debit))
        expected = ("released", HOLD, SALE, "wallet_charge_after_release", -1, COST, 0, 0) if n == 2 else (
            "settled", HOLD, -1, "priced", SALE, COST, 1, -SALE)
        assert actual == expected, (hold, actual, expected)
        totals(20 - (1 if n < 3 else 2) * SALE, (3 - n) * HOLD)
        results.append(dict(round=n, requestId=request, holdId=hold, responseId=response, state=state, frozen=frozen,
                            saleStatus=status, sale=sale, review=review, purchase=cost, debitCount=count, debit=debit))
    assert sql(f"SELECT count(*) FROM billing_native_usage WHERE request_id='{request}'") == "3"
    assert sql(f"SELECT count(*) FROM billing_wallet_entry WHERE team_id='{team}' AND kind='sale'") == "2"
    (root / "settlements.json").write_text(json.dumps(results, indent=2), encoding="utf-8")


def main():
    root = ROOT / "logs" / "realtime-settlement" / uuid.uuid4().hex[:12]
    root.mkdir(parents=True)
    with ExitStack() as stack:
        db, container, docker = stack.enter_context(postgres(retain_on_failure=root))
        operator, internal = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        config = {**db, "CONTROL_ACCOUNTS_ENABLED": "true", "CONTROL_ACCOUNTS_ADMIN_TOKEN": operator,
                  "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal, "CONTROL_LOG_REPORT_STORAGE": "postgresql"}
        controls = [launch(stack, root, "control", name, {**config, "CONTROL_ACCOUNTS_JDBC_URL":
                    db["CONTROL_ACCOUNTS_JDBC_URL"] + "?ApplicationName=" + name}) for name in ("round-control-a", "round-control-b")]
        def sql(statement):
            return docker("exec", container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "llm_gateway", "-c", statement)
        check_rounds(controls, sql, container, operator, internal, root)
    print(f"Two-Control Realtime settlement passed: {root / 'settlements.json'}")


if __name__ == "__main__":
    main()
