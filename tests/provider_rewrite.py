"""Exercise new rules through real Gateway/Protocol hops, including the original grant and both APIs of a conversion."""
import http.client
import json
import secrets
import uuid
from contextlib import closing

from accounts_smoke import call, wait_for_model_key
from chat_chain_smoke import HOST
from local_mode_smoke import wait_for

LIMITS = {
    "openai-chat": "max_tokens",
    "openai-responses": "max_output_tokens",
    "anthropic-messages": "max_tokens",
    "google-gemini": "generationConfig.maxOutputTokens",
}


def body_rules(api):
    return [
        {"op": "delete", "path": "omit_me"},
        {"op": "default", "path": "vendorHint", "value": api},
        {"op": "set", "path": "metadata.trace_id", "generator": "uuid-v7"},
        {"op": "set", "path": "sentAt", "generator": "unix-millis"},
        {"op": "set", "path": "sentText", "template": "${unix_millis}"},
        {"op": "capOutput", "path": LIMITS[api], "value": 16},
    ]


def setup_routes(case):
    def put(path, payload):
        call(case.control, "PUT", "/admin/" + path, case.admin, payload, expect=204)

    put("catalog/providers/rw-multi", {"name": "Multi", "baseUrl": f"http://{HOST}:{case.vendor.server_port}",
                                       "apiKeyEnv": "FIXTURE_VENDOR_KEY"})
    put("catalog/models/rw-model", {"vendorId": "vendor", "displayName": "Rewrite", "category": "chat",
                                    "contextWindow": 8192, "maxOutputTokens": 128})
    put("outbound/providers/rw-multi", {"rewrite": {
        "body": {api: body_rules(api) for api in LIMITS},
        "requestHeaders": [{"name": "X-Partner-Trace", "from": "X-Client-Trace"},
                           {"name": "user-agent"}, {"name": "X-App"}, {"name": "X-Stainless-*"},
                           {"name": "X-Trace", "generator": "uuid-v7"},
                           {"name": "X-Logical", "template": "req_${request_id}"}],
        "responseHeaders": [{"name": "X-Upstream-Request-Id", "from": "x-request-id"},
                            {"name": "x-ratelimit-*"}, {"name": "anthropic-ratelimit-*"},
                            {"name": "X-Sent", "generator": "unix-millis"}]}})
    # Legacy partial edits must not clear the declarative program.
    put("outbound/providers/rw-multi", {"upstreamHeaderGenerators": {"X-Clock": "unix-millis"}})
    for name, native in (("rw-core", list(LIMITS)), ("rw-bridge", ["google-gemini"])):
        conversions = {"openai-chat": "google-gemini"} if name == "rw-bridge" else {}
        put("catalog/endpoints/" + name, {"modelId": "rw-model", "providerId": "rw-multi", "upstreamModel": "wire-native",
                                          "protocols": native, "protocolConversions": conversions})
        put("catalog/publications/" + name, {"modelId": "rw-model", "endpoints": [{"endpointId": name}],
                                            "apiEndpoints": {api: [name] for api in native + list(conversions)}})
        call(case.control, "POST", "/admin/pricing/models?id=" + name, case.admin,
             {"rules": [{"id": "rw", "mode": "FIXED_LIST", "cardId": "diagnostics"}]}, expect=201)
        wait_for(lambda: call(case.control, "GET", "/admin/catalog/endpoints/" + name, case.admin),
                 lambda row: row["validationStatus"] == "passed", "four-protocol rewrite route " + name)
    case.sync_catalog()


def funded_key(case):
    login, password = secrets.token_hex(8), secrets.token_urlsafe(24)
    user = call(case.control, "POST", "/admin/accounts/users", case.admin,
                {"login": login, "password": password}, expect=201)["id"]
    team = call(case.control, "POST", "/admin/accounts/teams", case.admin,
                {"name": login, "billingMode": "PREPAID", "currency": "CNY"}, expect=201)["id"]
    call(case.control, "PUT", f"/admin/accounts/teams/{team}/members/{user}", case.admin, expect=204)
    call(case.control, "PUT", f"/admin/accounts/teams/{team}/models", case.admin,
         {"models": ["rw-core", "rw-bridge"]}, expect=204)
    call(case.control, "PUT", f"/admin/billing/wallets/{team}/entries/{uuid.uuid4()}", case.admin,
         {"amount": "10000", "currency": "CNY", "reason": "Local header and body checks"}, expect=204)
    token = call(case.control, "POST", "/portal/v1/api/account/login",
                 body={"login": login, "password": password})["sessionToken"]
    return call(case.control, "POST", "/portal/v1/api/account/keys", token,
                {"teamId": team, "name": "rw-check"}, expect=201)["apiKey"]


def exchange(case, gateway, key, target, body):
    headers = {"Content-Type": "application/json", "Authorization": "Bearer " + key, "X-Client-Trace": "client-marker",
               "User-Agent": "SdkTest/1", "X-App": "agent", "X-STAINLESS-Sdk-Version": "client-sdk-v2",
               "x-stainless-platform": "workstation", "X-Stainless-Temp": "one-hop", "Connection": "x-STAINLESS-temp",
               "X-Unlisted": "u" * 2049, "X-Gateway-Rewrite-In-0": "do-not-trust"}
    with closing(http.client.HTTPConnection(HOST, gateway, timeout=12)) as conn:
        conn.request("POST", "/gateway/" + target, json.dumps(body).encode(), headers)
        with conn.getresponse() as response:
            raw = response.read()
            case.assertEqual(200, response.status, (target, raw[:240]))
            reply = {name.lower(): value for name, value in response.getheaders()}
            case.assertFalse(any(name.startswith("x-gateway-rewrite-") for name in reply))
            return raw, reply


def verify_wire(case, gateway, key, api, target, body):
    raw, reply = exchange(case, gateway, key, target, body)
    path, outgoing, headers = case.vendor.calls.get(timeout=2)
    case.assertNotIn("omit_me", outgoing)
    case.assertEqual(api, outgoing["vendorHint"])
    case.assertEqual("client-marker", headers.get("x-partner-trace"))
    case.assertEqual("SdkTest/1", headers.get("user-agent"))
    case.assertEqual("agent", headers.get("x-app"))
    case.assertEqual("client-sdk-v2", headers.get("x-stainless-sdk-version"))
    case.assertEqual("workstation", headers.get("x-stainless-platform"))
    case.assertNotIn("x-stainless-temp", headers)
    case.assertEqual("8", reply.get("x-ratelimit-remaining-new-units"))
    case.assertEqual("23", reply.get("anthropic-ratelimit-output-tokens"))
    case.assertNotIn("x-ratelimit-private", reply)
    case.assertNotIn("x-not-listed", reply)
    case.assertEqual("req_" + reply["x-request-id"], headers["x-logical"])
    case.assertEqual("synthetic-provider-id", reply.get("x-upstream-request-id"))
    case.assertNotEqual("synthetic-provider-id", reply["x-request-id"])
    case.assertEqual(headers["x-trace"], outgoing["metadata"]["trace_id"])
    case.assertEqual(7, uuid.UUID(headers["x-trace"]).version)
    case.assertIs(type(outgoing["sentAt"]), int)
    case.assertEqual(str(outgoing["sentAt"]), outgoing["sentText"])
    case.assertEqual(headers["x-clock"], outgoing["sentText"])
    case.assertEqual(headers["x-clock"], reply["x-sent"])
    case.assertFalse(any(k.startswith("x-gateway-") or k in ("x-unlisted", "x-client-trace") for k in headers))
    if api == "google-gemini":
        case.assertIn("/v1beta/models/wire-native:", path)
        case.assertEqual(16, outgoing["generationConfig"]["maxOutputTokens"])
    else:
        case.assertEqual(min(16, body[LIMITS[api]]), outgoing[LIMITS[api]])
    if api == "openai-responses":
        case.assertIs(outgoing["store"], False)
    if body.get("stream") or "?alt=sse" in target:
        case.assertIn(b"data:", raw)
    if body.get("model") == "rw-bridge":
        case.assertEqual("hello", json.loads(raw)["choices"][0]["message"]["content"])


def check_rewrites(case):
    setup_routes(case)
    key = funded_key(case)
    chat = {"model": "rw-core", "messages": [{"role": "user", "content": "check"}], "max_tokens": 40}
    gemini = {"contents": [{"parts": [{"text": "check"}]}], "generationConfig": {"maxOutputTokens": 40}}
    prefix = "v1beta/models/rw-core:"
    tests = [
        ("openai-chat", "v1/chat/completions", dict(chat, omit_me="old")),
        ("openai-chat", "v1/chat/completions", dict(chat, stream=True, max_tokens=8)),
        ("openai-responses", "v1/responses", {"model": "rw-core", "input": "hi", "max_output_tokens": 40}),
        ("anthropic-messages", "v1/messages", dict(chat, max_tokens=8)),
        ("google-gemini", prefix + "generateContent", gemini),
        ("google-gemini", prefix + "streamGenerateContent?alt=sse", gemini),
        ("google-gemini", "v1/chat/completions", dict(chat, model="rw-bridge")),
    ]
    for gateway in (case.embedded, case.remote):
        wait_for_model_key(gateway, key, ["rw-core", "rw-bridge"])
        for api, target, body in tests:
            with case.subTest(gateway=gateway, target=target, api=api, stream=body.get("stream")):
                verify_wire(case, gateway, key, api, target, body)
        for untrusted in ({"sentAt": 1}, {"metadata": {"trace_id": "forged"}}, {"hiddenFee": True}):
            call(gateway, "POST", "/gateway/v1/chat/completions", key, {**chat, **untrusted}, expect=400)
            case.assertTrue(case.vendor.calls.empty())
        _, result = exchange(case, gateway, key, prefix + "countTokens", {"contents": gemini["contents"]})
        _, outgoing, headers = case.vendor.calls.get(timeout=2)
        case.assertNotIn("x-sent", result)
        case.assertNotIn("x-partner-trace", headers)
        case.assertNotIn("x-stainless-platform", headers)
        case.assertNotIn("vendorHint", outgoing)

    def change(rules):
        call(case.control, "PUT", "/admin/outbound/endpoints/rw-core", case.admin, {"rewrite": rules}, expect=204)
        wait_for(lambda: call(case.control, "GET", "/admin/catalog/endpoints/rw-core", case.admin),
                 lambda row: row["validationStatus"] == "passed", "rewritten endpoint validation")
        case.sync_catalog()

    change({"body": {"openai-chat": []}, "requestHeaders": [], "responseHeaders": []})
    _, result = exchange(case, case.remote, key, "v1/chat/completions", chat)
    _, outgoing, headers = case.vendor.calls.get(timeout=2)
    case.assertEqual(40, outgoing["max_tokens"])
    case.assertNotIn("vendorHint", outgoing)
    case.assertNotIn("x-trace", headers)
    case.assertNotIn("x-stainless-platform", headers)
    case.assertNotIn("x-sent", result)
    change({})
    verify_wire(case, case.embedded, key, "openai-chat", "v1/chat/completions", chat)
