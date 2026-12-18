"""Phase-four assertions on the same two real gateways as the routing regression."""
import http.client
import json
import secrets
import threading
import uuid
from contextlib import ExitStack, closing
from decimal import Decimal

from accounts_smoke import call, history_bounds, provision_operator
from chat_chain_smoke import HOST, post
from local_mode_smoke import wait_for


def scrape(cluster, port, label=None):
    with closing(http.client.HTTPConnection(HOST, port, timeout=5)) as client:
        client.request("GET", "/internal/metrics", headers={"Authorization": "Bearer " + cluster.metrics_token})
        response = client.getresponse()
        data = response.read().decode()
        assert response.status == 200, (port, response.status, data[:180])
    if label:
        (cluster.root / (label + ".prom")).write_text(data, encoding="utf-8")
    return {fields[0]: float(fields[1]) for line in data.splitlines()
            if line and not line.startswith("#") and len(fields := line.split()) == 2}


def check_invoice(first, second, admin, endpoint, quantities, expected, amount=None, *, items=1, since=None):
    wire_units = {k: str(v) if k == "videoSeconds" else v for k, v in quantities.items()}
    statement = {"endpointId":endpoint,**history_bounds(),
                 "nativeUsage":wire_units}
    if since is not None:
        statement["from"] = since  # Supplier reconciliation is endpoint-wide, even for different teams.
    if amount is not None:
        statement.update(currency="CNY",amount=str(amount))
    compare = call(first,"POST","/admin/billing/reconciliation",admin,statement)
    for unit, observed in expected.items():
        row = compare["nativeComparison"][unit]
        assert (row["items"], row["pendingItems"]) == (items, 0), (unit,row)
        if unit == "videoSeconds":
            assert isinstance(row["observed"], str) and isinstance(row["delta"], str), row
            assert Decimal(row["observed"]) == Decimal(str(observed))
            assert Decimal(row["delta"]) == Decimal(str(observed)) - Decimal(str(quantities[unit]))
        else:
            assert row["observed"] == observed and row["delta"] == observed - quantities[unit], row
    assert compare["status"] == ("matched" if expected==quantities else "mismatch"), compare
    reference = str(uuid.uuid4())
    path = "/admin/billing/supplier-statements?reference="+reference
    for gateway in (first,second):
        call(gateway,"PUT",path,admin,statement,expect=204)
    stored = call(second,"GET",path+"&endpointId="+endpoint,admin)
    assert stored["statement"]["nativeUsage"] == wire_units
    assert stored["operatorId"] and stored["firstComparison"] == stored["currentComparison"] == compare

def check_import(cluster):
    path = "/admin/catalog/channel-import"
    provider = {"kind":"provider","id":"import-smoke","config":{"name":"Import fixture", "apiKeyEnv":"MOCK_ROUTING_KEY",
                "baseUrl":f"http://{HOST}:{cluster.mock.server_port}/fast"}}
    endpoint = {"kind":"endpoint","id":"import-endpoint","config":{"modelId":"native","providerId":"import-smoke","protocols":["openai-chat"]}}
    rows = [endpoint, provider]
    read = lambda: cluster.query("SELECT count(*) FROM catalog_endpoint WHERE id='import-endpoint'")
    dry = call(cluster.a, "POST", path, cluster.admin, {"items": rows})
    assert dry["dryRun"] and not dry["applied"] and [r["valid"] for r in dry["items"]] == [True,True] and read() == "0"
    invalid = {**endpoint, "id":"invalid-import","config":{**endpoint["config"],"protocols":["bad"]}}
    report = call(cluster.b, "POST", path, cluster.admin, {"items":[*rows,invalid],"dryRun":False})
    assert [r["valid"] for r in report["items"]] == [True,True,False] and report["items"][2]["index"]==2 and read()=="0"
    password = secrets.token_urlsafe(24)
    owner = call(cluster.a, "POST", "/admin/accounts/users", cluster.admin, {"login":"import-operator","password":password},expect=201)
    actor = owner["id"]
    def grant(permission):
        cluster.put(f"accounts/operators/{actor}/{permission}",{"enabled":True})
    session = provision_operator(cluster.a,cluster.admin,"import-operator",["catalog"],actor)["sessionToken"]
    priced = {**endpoint, "purchaseCardId":"import-card"}
    call(cluster.b,"POST",path,session,{"items":[priced,provider]},expect=403)
    call(cluster.a,"POST","/admin/pricing/cards?id=import-card",cluster.admin,
         {"currency":"CNY","rates":{"cacheMiss":"1","output":"2"}},expect=201)
    grant("pricing")
    wrong_unit = {**priced,"id":"wrong-unit","config":{**priced["config"],"protocols":["dashscope-video"]}}
    preview = call(cluster.b, "POST", path, session, {"items": [
        provider, wrong_unit, {**wrong_unit, "id": "unknown-purchase", "purchaseCardId": "unknown-card"},
        {**wrong_unit, "id": "inapplicable-sale", "saleCardId": "import-card"},
    ]})
    cost_default, unknown_card, invalid_sale = preview["items"][1:]
    assert cost_default["valid"]
    assert not unknown_card["valid"] and "purchaseCardId" in unknown_card["error"]
    assert not invalid_sale["valid"] and "saleCardId" in invalid_sale["error"]
    actual = call(cluster.b,"POST",path,session,{"dryRun":False,"items":[priced,provider]})
    assert actual["applied"] and read()=="1"
    repeat = call(cluster.a,"POST",path,session,{"dryRun":False,"items":rows})
    assert not repeat["applied"] and all(not item["valid"] for item in repeat["items"])
    assert cluster.query("SELECT count(*) FROM pricing_endpoint_version WHERE endpoint_id='import-endpoint' AND card_id='import-card'")=="1"
    assert cluster.query("SELECT count(*) FROM operator_audit WHERE login='import-operator' AND route='/admin/catalog/channel-import' "
                         "AND http_status=200 AND target LIKE '%applied=true%import-endpoint%'")=="1"
    assert cluster.query("SELECT count(*) FROM operator_audit WHERE login='import-operator' AND route='/admin/catalog/channel-import' AND http_status=403")=="1"
    cluster.stats["channelImport"] = {"preview":dry["dryRun"],"commit":actual["applied"],"invalidIndex":2,"audited":True}


def business_metrics(cluster):
    team = cluster.query("SELECT id FROM account_team WHERE NOT deleted ORDER BY create_time DESC LIMIT 1")
    resource = "provider-concurrency/ops-probe"
    cluster.put(resource, {"total":1,"basePercent":0,"endpoints":["fast"]})
    rule = "accounts/customer-concurrency-limits/" + str(uuid.uuid4())
    cluster.put(rule, {"teamId":team,"scope":"endpoint","target":"slow","limit":1})
    cutoff = cluster.query("SELECT extract(epoch FROM clock_timestamp())")
    wait_for(lambda: cluster.query("SELECT count(DISTINCT pod_id) FROM provider_concurrency_pod WHERE NOT deleted AND "
                                   f"extract(epoch FROM last_update_time)>{cutoff}+0.6"),
             lambda count:count=="2","both gateways have refreshed the new allocation")
    for port, role in [(cluster.a,"embedded"),(cluster.b,"remote"),(cluster.protocol,"protocol"),(cluster.control,"control")]:
        readings = scrape(cluster,port,"initial-"+role)
        assert all('{' not in key for key in readings if key.startswith(('zooway_gateway_', 'zooway_protocol_', 'zooway_control_')))
        assert ("zooway_gateway_active_sse" in readings) == (port in (cluster.a,cluster.b))
        assert ("zooway_protocol_active_sse" in readings) == (port in (cluster.a,cluster.protocol))
        assert ("zooway_control_provider_grants_granted_total" in readings) == (port==cluster.control)
    results = {}
    for gateway, protocol, endpoint, dimension in [(cluster.a,cluster.a,"fast","provider"),(cluster.b,cluster.protocol,"slow","customer")]:
        other = cluster.b if gateway==cluster.a else cluster.a
        tag = "metrics-" + dimension
        gate = cluster.mock.tails[tag] = threading.Event()
        cluster.mock.delays[endpoint] = .15
        prefix = "zooway_gateway_"
        initial = scrape(cluster,protocol)
        before = initial["zooway_model_ttft_seconds_count"]
        try:
            body = {"model":"route-"+endpoint,"stream":True,"messages":[{"role":"user","content":tag}]}
            with post(gateway, "/gateway/v1/chat/completions", body, {"Authorization":"Bearer "+cluster.key}) as response:
                assert response.status == 200 and response.readline().startswith(b"data:"), (response.status,tag)
                data = scrape(cluster,gateway,tag+"-live")
                assert data[prefix+"active_sse"]==1 and data[prefix+dimension+"_in_flight"]==1, (tag,data.get(prefix+dimension+"_in_flight"))
                assert data[prefix+("provider_burst_slots" if dimension=="provider" else "customer_slots")]>=1
                before_skip = scrape(cluster,other)[prefix+dimension+"_full_skips_total"]
                cluster.send(other,"route-"+endpoint,tag+"-full",503 if dimension=="provider" else 429)
                assert not cluster.seen(tag+"-full") and scrape(cluster,other)[prefix+dimension+"_full_skips_total"]==before_skip+1
                upstream = scrape(cluster,protocol)
                assert upstream["zooway_protocol_active_sse"]==1 and upstream["zooway_model_ttft_seconds_count"]==before+1
                assert upstream["zooway_model_ttft_seconds_sum"]-initial["zooway_model_ttft_seconds_sum"]>=0.14
            wait_for(lambda: scrape(cluster,gateway)[prefix+"active_sse"],lambda n:n==0,"public SSE client detached")
            assert scrape(cluster,protocol,tag+"-draining")["zooway_protocol_active_sse"]==1
        finally:
            gate.set()
        wait_for(lambda: scrape(cluster,protocol),lambda m:m["zooway_model_ttft_seconds_count"]==before+1 and
                 m["zooway_protocol_active_sse"]==0,"provider final usage and TTFT")
        final = scrape(cluster,protocol,tag+"-final")
        assert any(name.startswith("zooway_model_ttft_seconds_bucket{le=") for name in final)
        cluster.send(gateway,"route-reserve","metrics-usage-only",stream=True)
        assert scrape(cluster,protocol)["zooway_model_ttft_seconds_count"]==before+1
        results[dimension] = {"skips":1,"observedAfterDetach":True,"ttftCount":final["zooway_model_ttft_seconds_count"]}
    counters = scrape(cluster,cluster.control,"control-grants")
    for source in ("customer","provider"):
        for result in ("exhausted","granted"):
            assert counters[f"zooway_control_{source}_grants_{result}_total"]>=1
    overview = wait_for(lambda: call(cluster.b,"GET","/admin/cluster/nodes",cluster.admin),
                        lambda body: len([n for n in body["nodes"] if n.get("business")])>=4,"four JVM node snapshots")
    assert set(n["instance"] for n in overview["nodes"]) >= {"gateway-a","gateway-b","control","protocol"}
    call(cluster.control,"DELETE","/admin/"+rule,cluster.admin,expect=204)
    call(cluster.control,"DELETE","/admin/"+resource,cluster.admin,expect=204)
    cluster.mock.delays.clear()
    cluster.stats["businessMetrics"] = results
    check_portal_usage(cluster, team)


def check_portal_usage(cluster, team):
    path = f"/portal/v1/api/account/teams/{team}/concurrency"
    login, password = "concurrency-reader", secrets.token_urlsafe(24)
    member = call(cluster.a, "POST", "/admin/accounts/users", cluster.admin, {"login":login,"password":password}, expect=201)["id"]
    session = call(cluster.b, "POST", "/portal/v1/api/account/login", body={"login":login,"password":password})["sessionToken"]
    call(cluster.b, "GET", path, session, expect=404)
    cluster.put(f"accounts/teams/{team}/members/{member}", {"teamAdmin":False})
    rule_id = str(uuid.uuid4())
    rule = "accounts/customer-concurrency-limits/" + rule_id
    model = "route-reserve"
    cluster.put(rule, {"scope":"public_model", "target":model, "teamId":team, "limit":6, "preallocatePercent":100, "batchSize":3})

    def grants():
        return int(cluster.query(f"SELECT coalesce(sum(remaining),0) FROM customer_concurrency_lease WHERE rule_id='{rule_id}' AND NOT deleted"))

    def current(port):
        rows = call(port, "GET", path, session)
        return next(row for row in rows if row["scope"]=="public_model" and row["target"]==model)

    for i, port in enumerate((cluster.a, cluster.b), 1):
        def warmup():
            cluster.send(port, model, "warm-portal-sample")
            return grants()
        wait_for(warmup, lambda n: n == 3*i, "two Gateway hot grants")
    with ExitStack() as streams:
        responses, gates = [], []
        try:
            for port in (cluster.a,cluster.b):
                tag = "portal-use-" + str(port)
                gate = cluster.mock.tails[tag] = threading.Event()
                gates.append(gate)
                body = {"model":model, "stream":True, "messages":[{"role":"user", "content":tag}]}
                res = streams.enter_context(post(port, "/gateway/v1/chat/completions", body, {"Authorization":"Bearer "+cluster.key}))
                responses.append(res)
                assert res.status == 200 and res.readline().startswith(b"data:")
            live = wait_for(lambda: current(cluster.a), lambda r: r.get("currentInFlight")==2, "one active caller on each Gateway")
            assert live["maxConcurrent"]==6 and live["sampledAt"] and grants()==6, live
        finally:
            for gate in gates:
                gate.set()
        for res in responses:
            assert b"[DONE]" in res.read()
    idle = wait_for(lambda: current(cluster.b), lambda r:r.get("currentInFlight")==0, "both hot grants idle")
    assert idle["sampledAt"] and grants()==6, idle
    stats = call(cluster.b, "GET", "/admin/analytics/overview?range=15m&publicModel="+model, cluster.admin)
    diagnosis = stats["diagnosis"]
    assert diagnosis["platform"]["requests"] >= diagnosis["selected"]["requests"] > 0 and diagnosis["source"]=="gateway-audit"
    assert "diagnosis" not in call(cluster.a, "GET", f"/portal/v1/api/account/teams/{team}/analytics/overview", session)
    call(cluster.b, "DELETE", "/admin/"+rule, cluster.admin, expect=204)
    cluster.stats["customerRuleSample"] = {"active":live, "idle":idle, "granted":6, "auditDiagnosis":diagnosis}
