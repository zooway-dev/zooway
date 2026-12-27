"""Two real Gateway modes, three provider presets, synchronous inference and per-request wallet settlement."""
import base64
import hashlib
import http.client
import json
from decimal import Decimal
import os
import secrets
import struct
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from email import policy
from email.parser import BytesParser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread

from accounts_smoke import call, issue_model_key, postgres, wait_for_model_key
from archive_checks import wire
from chat_chain_smoke import HOST, ROOT, jsonl_rows, parallel_gateways, service, start_node
from http_report_smoke import transfer
from local_mode_smoke import wait_for
from runtime_catalog_fixture import control_connection


MODELS = {
    "bedrock": ("amazon-bedrock", "openai-chat", "openai.gpt-oss-120b-1:0"),
    "vertex": ("google-vertex", "google-gemini", "gemini-3.5-flash"),
    "router": ("openrouter", "openai-chat", "openai/gpt-oss-120b"),
    "vec": ("openrouter", "openai-embeddings", "openai/text-embedding-3-small"),
    "rank": ("openrouter", "cohere-rerank", "cohere/rerank-v3.5"),
    "tts": ("openrouter", "openai-audio-speech", "openai/gpt-4o-mini-tts-2025-12-15"),
    "stt": ("openrouter", "openai-audio-transcriptions", "openai/whisper-large-v3"),
    "translate": ("compatible", "openai-audio-translations", "whisper-1"),
}
AUDIO = b"RIFF\x00\xffsynthetic\x80WAVE"
PCM_DATA = bytes(26000)
PCM = struct.pack("<4sI4s4sIHHIIHH4sI", b"RIFF", 36 + len(PCM_DATA), b"WAVE", b"fmt ", 16, 1,
                  1, 8000, 8000, 1, 8, b"data", len(PCM_DATA)) + PCM_DATA


class Supplier(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers["Content-Length"]))
        parts = []
        while True:
            size = int(self.rfile.readline().split(b";", 1)[0], 16)
            if not size:
                self.rfile.readline()
                return b"".join(parts)
            parts.append(self.rfile.read(size))
            self.rfile.readline()

    def do_POST(self):
        data = self.body()
        auth = self.headers.get("Authorization") or self.headers.get("x-goog-api-key")
        self.server.calls.append((self.path, auth, data))
        mime = "application/json"
        if self.path.endswith("/speech"):
            self.server.test.assertEqual(json.loads(data)["model"], MODELS["tts"][2])
            result, mime = AUDIO, "audio/mpeg"
        elif self.path.endswith(("/translations", "/transcriptions")):
            header = self.headers["Content-Type"].encode()
            message = BytesParser(policy=policy.default).parsebytes(b"Content-Type: " + header + b"\r\n\r\n" + data)
            values = {p.get_param("name", header="Content-Disposition"): p.get_payload(decode=True) for p in message.iter_parts()}
            key = "translate" if self.path.endswith("/translations") else "stt"
            self.server.test.assertEqual(values.get("model"), MODELS[key][2].encode())
            self.server.test.assertIn(values.get("file"), (AUDIO, PCM))
            result = {"text": "mock transcript", "duration": 3.25}
            if values.get("prompt") == b"single-block":
                result = {"text":"mock transcript", "usage":{"type":"tokens","input_tokens":6,
                          "input_token_details":{"audio_tokens":4,"text_tokens":2},"output_tokens":2}}
        elif self.path.endswith("/embeddings"):
            body = json.loads(data)
            self.server.test.assertEqual(body["model"], MODELS["vec"][2])
            result = {"model": "native-vec", "data": [{"embedding": [.5, .125], "index": 0}]}
            if body["input"] != "missing-usage":
                result["usage"] = {"prompt_tokens": 16, "total_tokens": 16, "prompt_tokens_details": {"cached_tokens": 4}}
        elif self.path.endswith("/rerank"):
            result = {"results": [{"index": 0, "relevance_score": .9}], "meta": {"billed_units": {"search_units": 1}}}
        elif self.path.endswith(":generateContent"):
            result = {"candidates": [{"content": {"parts": [{"text": "vertex"}]}, "finishReason": "STOP"}], "modelVersion": "physical",
                      "usageMetadata": {"promptTokenCount": 2, "candidatesTokenCount": 1, "totalTokenCount": 3}}
        elif self.path.endswith("/responses"):
            result = {"object":"response","status":"completed","model":"physical","output":[],
                      "usage":{"input_tokens":2,"output_tokens":1,"total_tokens":3}}
        elif self.path.endswith("/messages"):
            result = {"type":"message","model":"physical","content":[{"type":"text","text":"cloud"}],
                      "usage":{"input_tokens":2,"output_tokens":1}}
        elif self.path.endswith("/chat/completions"):
            result = {"model": "physical", "choices": [{"message": {"role": "assistant", "content": "cloud"}}],
                      "usage": {"prompt_tokens": 2, "completion_tokens": 1, "total_tokens": 3}}
        else:
            self.send_error(404)
            return
        content = result if isinstance(result, bytes) else json.dumps(result).encode()
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(content)))
        self.end_headers()
        self.wfile.write(content)


class SpecializedInference(unittest.TestCase):
    def test_cloud_routes_managed_endpoints_and_wallet(self):
        default = ROOT / "logs" / "specialized-inference" / (time.strftime("%Y%m%d-%H%M%S") + "-" + uuid.uuid4().hex[:6])
        root = Path(os.environ.get("SPECIALIZED_INFERENCE_TEST_LOGS") or default)
        root.mkdir(parents=True, exist_ok=True)
        print("Artifacts:", root, flush=True)
        with ExitStack() as stack:
            self.exercise(stack, root)

    def exercise(self, stack, root):
        vendor = ThreadingHTTPServer((HOST, 0), Supplier)
        vendor.calls, vendor.test = [], self
        worker = Thread(target=vendor.serve_forever, daemon=True)
        worker.start()
        stack.callback(vendor.server_close)
        stack.callback(worker.join)
        stack.callback(vendor.shutdown)
        db, container, docker = stack.enter_context(postgres(retain_on_failure=root))
        admin, internal, log_token = (secrets.token_urlsafe(32) for _ in range(3))
        self.report_token = log_token
        (root / "control").mkdir()
        control_env = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal,
                       "ZOOWAY_LOG_REPORT_TOKEN": log_token}
        control = stack.enter_context(service("control", control_env, root / "control", real_catalog=True))
        origin = f"http://{HOST}:{vendor.server_port}"
        def catalog(path, value):
            call(control, "PUT", "/admin/catalog/" + path, admin, value, expect=204)
        catalog("vendors/testvendor", {"name": "Synthetic"})
        catalog("providers/compatible", {"name": "Compatible", "baseUrl": origin + "/v1", "apiKeyEnv": "FIXTURE_SPEECH_KEY"})
        for name, (provider, api, wire_model) in MODELS.items():
            catalog("models/" + name, {"vendorId": "testvendor", "displayName": name, "category": "test",
                                       "contextWindow":64, "maxOutputTokens":8})
            protocols = [api, "openai-responses", "anthropic-messages"] if name == "router" else [api]
            catalog("endpoints/" + name, {"modelId": name, "providerId": provider, "upstreamModel": wire_model, "protocols": protocols})
            publication = {"modelId": name, "endpoints": [{"endpointId": name}]}
            if name == "router":
                publication["requestProfiles"] = {protocol: "openrouter-chat" for protocol in protocols}
            catalog("publications/" + name, publication)
        unmetered = issue_model_key(control, admin, list(MODELS), wait_for_gateway=False)
        service_env = {**control_connection(control, internal), "ZOOWAY_LOG_REPORT_TOKEN": log_token,
                       "GATEWAY_ACCOUNTS_TIMEOUT": "10s", "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "30s",
                       "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "400ms",
                       "ZOOWAY_LOG_REPORT_INTERVAL": "200ms", "BEDROCK_BASE_URL": origin + "/openai/v1",
                       "VERTEX_BASE_URL": origin + "/v1/publishers/google", "OPENROUTER_BASE_URL": origin + "/api/v1",
                       "AWS_BEARER_TOKEN_BEDROCK": "synthetic-aws", "VERTEX_API_KEY": "synthetic-google",
                       "OPENROUTER_API_KEY": "synthetic-router", "FIXTURE_SPEECH_KEY": "synthetic-compatible"}
        def start(resources, module, label, env):
            return start_node(resources, root, module, label, env, real_catalog=True, wait_ready=False)

        embedded, remote, _ = stack.enter_context(parallel_gateways(
            lambda group: start(group, "gateway", "embedded", service_env),
            lambda group: start(group, "protocol", "protocol", service_env),
            lambda group, protocol: start(group, "gateway", "remote", {
                **service_env, "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"})))
        gateways = [embedded, remote]
        for port in gateways:
            wait_for_model_key(port, unmetered)
            for path in ("/internal/chat/completions", "/internal/inference/vec/openai-embeddings",
                         "/internal/media/vec/ark-images", "/internal/batch/vec/v1/files", "/internal/provider-diagnostics"):
                call(port, "POST", path, unmetered, {}, expect=404)
            call(port, "GET", "/internal/realtime", unmetered, expect=404)
        self.check_clouds(gateways, vendor, unmetered)
        self.check_accounted_calls(control, gateways, admin, vendor, container, docker, root)

    def check_clouds(self, gateways, vendor, key):
        for port in gateways:
            for model, path, secret in (("bedrock", "/openai/v1/chat/completions", "Bearer synthetic-aws"),
                                        ("router", "/api/v1/chat/completions", "Bearer synthetic-router")):
                result = call(port, "POST", "/gateway/v1/chat/completions", key, {"model": model, "messages": [{"role":"user","content":"hello"}]})
                self.assertEqual(model, result["model"])
                route, auth, raw = vendor.calls[-1]
                self.assertEqual((path, secret, MODELS[model][2]), (route, auth, json.loads(raw)["model"]))
            result = call(port, "POST", "/gateway/v1beta/models/vertex:generateContent", key, {"contents": [{"parts": [{"text":"hello"}]}]})
            self.assertEqual("vertex", result["modelVersion"])
            self.assertEqual(("/v1/publishers/google/models/gemini-3.5-flash:generateContent", "synthetic-google"), vendor.calls[-1][:2])
            for suffix, fields in (("messages", {"messages":[{"role":"user","content":"hello"}], "max_tokens":8}),
                                   ("responses", {"input":"hello"})):
                result = call(port, "POST", "/gateway/v1/" + suffix, key, {"model":"router", **fields})
                self.assertEqual("router", result["model"])
                path, auth, raw = vendor.calls[-1]
                self.assertEqual(("/api/v1/" + suffix, "Bearer synthetic-router", MODELS["router"][2]),
                                 (path, auth, json.loads(raw)["model"]))
            sent = len(vendor.calls)
            call(port, "POST", "/gateway/v1/chat/completions", key, {"model":"router", "models":["another/model"],
                 "messages":[{"role":"user","content":"hello"}]}, expect=400)
            self.assertEqual(sent, len(vendor.calls))

    def check_accounted_calls(self, control, gateways, admin, vendor, container, docker, root):
        def price(path, value):
            call(control, "POST", "/admin/pricing/" + path, admin, value, expect=201)
        price("cards?id=flat", {"currency": "CNY", "rates": {"native": {"inferenceCall": "2"}}})
        price("cards?id=cost", {"currency": "CNY", "rates": {"native": {"textInput": "1000000", "rerankSearchUnit": "3",
                                                        "speechCharacter": "1", "transcriptionSecond": "4"}}})
        for name in ("vec", "rank", "tts", "stt", "translate"):
            api = MODELS[name][1]
            price("endpoints?id=" + name + "&purpose=PURCHASE", {"cardId": "cost"})
            price("models?id=" + name, {"rules": [{"id":"retail","mode":"FIXED_LIST","cardId":"flat"}]})
            if name != "vec":
                call(control, "PUT", f"/admin/pricing/prepaid-media/{name}/{api}", admin, {}, expect=204)
        uid = call(control, "POST", "/admin/accounts/users", admin, {"login":"buyer", "password":"synthetic-only-password"}, expect=201)["id"]
        team = call(control, "POST", "/admin/accounts/teams", admin, {"name":"buyer"}, expect=201)["id"]
        call(control, "PUT", f"/admin/accounts/teams/{team}/members/{uid}", admin, expect=204)
        call(control, "PUT", f"/admin/accounts/teams/{team}/models", admin, {"models": ["vec","rank","stt","tts","translate"]}, expect=204)
        token = call(control, "POST", "/portal/v1/api/account/login", body={"login":"buyer","password":"synthetic-only-password"})["sessionToken"]
        key = call(control, "POST", "/portal/v1/api/account/keys", token, {"teamId":team, "name":"test"}, expect=201)["apiKey"]
        for port in gateways:
            wait_for_model_key(port, key)
        wallet = f"/admin/billing/wallets/{team}"
        before = len(vendor.calls)
        call(gateways[0], "POST", "/gateway/v1/embeddings", body={"model":"vec","input":"abc"}, expect=401)
        call(gateways[0], "POST", "/gateway/v1/embeddings", key, {"model":"vec","input":"abc"}, expect=503)
        call(control, "PUT", "/admin/pricing/prepaid-media/vec/openai-embeddings", admin, {}, expect=204)
        call(gateways[0], "POST", "/gateway/v1/embeddings", key, {"model":"vec","input":"abc"}, expect=402)
        self.assertEqual(before, len(vendor.calls))
        call(control, "PUT", wallet + "/entries/" + str(uuid.uuid4()), admin, {"currency":"CNY","amount":"20","reason":"test"}, expect=204)
        ids = {}
        remote_operations = {}
        for path, model, extra, cost in (
                ("embeddings", "vec", {"input":"abc"}, 16), ("rerank", "rank", {"query":"one","documents":["one","two"]}, 3),
                ("audio/speech", "tts", {"input":"a😀b","voice":"default"}, 3),
                ("audio/transcriptions", "stt", {"input_audio":{"format":"wav","data":base64.b64encode(AUDIO).decode()}}, 13),
                ("audio/translations", "translate", {}, 13)):
            data, mime = json.dumps({"model": model, **extra}).encode(), "application/json"
            if model == "translate":
                mime = "multipart/form-data; boundary=mock"
                data = (b'--mock\r\nContent-Disposition: form-data; name="model"\r\n\r\ntranslate\r\n'
                        b'--mock\r\nContent-Disposition: form-data; name="response_format"\r\n\r\nverbose_json\r\n'
                        b'--mock\r\nContent-Disposition: form-data; name="file"; filename="data.wav"\r\n\r\n' + AUDIO + b'\r\n--mock--\r\n')
            for port in gateways:
                headers, raw = wire(port, "POST", "/gateway/v1/" + path, key, data, mime)
                if model == "tts":
                    self.assertEqual(("audio/mpeg", AUDIO), (headers.get_content_type(), raw))
                elif model == "vec":
                    self.assertEqual("vec", json.loads(raw)["model"])
                rid = str(uuid.UUID(headers["X-Request-Id"]))
                ids[rid] = cost
                if port == gateways[1]:
                    remote_operations[rid] = MODELS[model][1]
        wait_for(lambda: call(control, "GET", wallet, admin), lambda row: Decimal(row["balance"]) == Decimal(row["reserved"]) == 0, "ten wallet settlements", timeout=25)
        def finished_operations():
            trace = jsonl_rows(root / "protocol", "trace")
            results = {(e["requestId"], e["attemptId"]): e["api"] for e in trace
                       if e["event"] == "inference_upstream_result" and e["requestId"] in remote_operations}
            return {e["requestId"]: e["api"] for e in trace if e["event"] == "protocol_request_finished"
                    and e["requestId"] in remote_operations
                    and results.get((e["requestId"], e["attemptId"])) == remote_operations[e["requestId"]]}
        wait_for(finished_operations, lambda observed: observed == remote_operations, "remote operation identities", timeout=10)
        for rid, expected in ids.items():
            sql = f"""SELECT b.sale_status,b.sale_amount::float8,a.purchase_amount::float8,h.hold_state,
                (SELECT count(*) FROM billing_wallet_entry WHERE request_id=h.request_id AND kind='sale')
                FROM billing_request h JOIN billing_request b ON b.request_id=h.hold_native_billing_id
                JOIN billing_attempt a ON a.request_id=b.request_id WHERE h.request_id='{rid}'"""
            self.assertEqual(f"priced|2|{expected}|settled|1", docker("exec", container, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc", sql))
        self.check_metered_calls(control, gateways, admin, vendor, team, key, uid, token, container, docker, root)

    def check_metered_calls(self, control, gateways, admin, vendor, team, key, user, session, container, docker, root):
        wallet = f"/admin/billing/wallets/{team}"
        def cash(amount):
            call(control, "PUT", wallet + "/entries/" + str(uuid.uuid4()), admin, {"currency":"CNY","amount":str(amount),"reason":"metered test"}, expect=204)
        def statement(rid):
            sql = f"""SELECT h.hold_amount::float8,h.hold_state,b.sale_status,b.sale_amount::float8,
                (SELECT count(*) FROM billing_wallet_entry WHERE request_id=h.request_id AND kind='sale')
                FROM billing_request h LEFT JOIN billing_request b ON b.request_id=h.hold_native_billing_id
                WHERE h.request_id='{uuid.UUID(rid)}'"""
            return docker("exec", container, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc", sql)
        def verify(rid, expected):
            row = wait_for(lambda: statement(rid), lambda actual: actual == expected,
                           f"wallet {rid} expected {expected}", timeout=25)
            with (root / "metered-results.jsonl").open("a", encoding="utf-8") as out:
                print(json.dumps({"requestId":rid,"reservationAndSale":row}), file=out)
        rates = {"textInput":1000000,"cachedTextInput":500000,"rerankSearchUnit":3,"speechCharacter":1,"transcriptionSecond":4}
        call(control, "POST", "/admin/pricing/cards?id=metered", admin, {"currency":"CNY","rates":{"native":{k: str(v) for k, v in rates.items()}}}, expect=201)
        for model in ("vec","rank","tts","stt","translate"):
            call(control, "POST", "/admin/pricing/models?id="+model, admin,
                 {"rules":[{"id":"units","mode":"FIXED_LIST","cardId":"metered"}]}, expect=201)
        for model, meter in (("vec","byte-bpe"),("rank","cohere-search")):
            call(control,"PUT",f"/admin/pricing/prepaid-media/{model}/{MODELS[model][1]}",admin,{"inferenceMeter":meter},expect=204)

        phrase = "测试并发钱包🙂"
        bound = len(phrase.encode())
        cash(bound)
        def concurrent_call(port):
            conn = http.client.HTTPConnection(HOST, port, timeout=15)
            try:
                conn.request("POST","/gateway/v1/embeddings",json.dumps({"model":"vec","input":phrase}).encode(),
                             {"Authorization":"Bearer "+key,"Content-Type":"application/json"})
                response = conn.getresponse()
                response.read()
                return response.status, response.headers["X-Request-Id"]
            finally:
                conn.close()
        sent = len(vendor.calls)
        with ThreadPoolExecutor(max_workers=2) as workers:
            replies = sorted(workers.map(concurrent_call, gateways))
        self.assertEqual([200,402], [status for status,_ in replies])
        self.assertEqual("", statement(replies[1][1]))
        self.assertEqual(sent + 1, len(vendor.calls))
        verify(replies[0][1], f"{bound}|settled|priced|14|1")
        self.assertEqual(bound-14, Decimal(call(control,"GET",wallet,admin)["available"]))

        cash(128)
        audio = {"input_audio":{"format":"wav","data":base64.b64encode(PCM).decode()}}
        for i,(path,model,fields,hold,sale) in enumerate((
                ("rerank","rank",{"query":"文","documents":["中文"] * 101},6,3),
                ("audio/speech","tts",{"input":"你🙂好","voice":"default"},3,3),
                ("audio/transcriptions","stt",audio,16,13),
                ("audio/translations","translate",audio,16,13))):
            headers,_ = wire(gateways[i % 2],"POST","/gateway/v1/"+path,key,json.dumps({"model":model,**fields}).encode())
            verify(headers["X-Request-Id"],f"{hold}|settled|priced|{sale}|1")
        sent = len(vendor.calls)
        call(gateways[0],"POST","/gateway/v1/audio/transcriptions",key,
             {"model":"stt","input_audio":{"format":"wav","data":base64.b64encode(AUDIO).decode()}},expect=422)
        self.assertEqual(sent,len(vendor.calls))
        for index, (value, held, state) in enumerate((("missing-usage",13,"missing_usage"),([1,2,3],3,"wallet_quantity_above_limit"))):
            headers,_ = wire(gateways[index],"POST","/gateway/v1/embeddings",key,json.dumps({"model":"vec","input":value}).encode())
            rid = headers["X-Request-Id"]
            verify(rid,f"{held}|review|{state}|-1|0")
            if value == "missing-usage":
                event = next(e for e in jsonl_rows(root, "billing") if e.get("requestId") == rid and e["event"] == "inference_upstream_result")
                event["usage"]["reported"] = {"prompt_tokens":6,"total_tokens":6,"prompt_tokens_details":{"cached_tokens":2}}
                line = (json.dumps(event) + "\n").encode()
                # Independent batch positions exercise settlement idempotence as well as upload replay.
                segment = hashlib.sha256(line).hexdigest()
                url = "/internal/observability/logs/protocol/meter-supplement/billing/" + segment
                for offset in (0,len(line)):
                    self.assertEqual((204,offset+len(line)),transfer(control,"PUT",url,self.report_token,offset,line))
                verify(rid,"13|settled|priced|5|1")
        call(control,"POST","/admin/pricing/cards?id=audio-tokens",admin,{"currency":"CNY","rates":{"native":{
             "audioInput":"500000","textInput":"250000","textOutput":"1000000"}}},expect=201)
        call(control,"POST","/admin/pricing/models?id=stt",admin,
             {"rules":[{"id":"tokens","mode":"FIXED_LIST","cardId":"audio-tokens"}]},expect=201)
        token_audio = {"model":"stt","prompt":"single-block",**audio}
        sent = len(vendor.calls)
        call(gateways[0],"POST","/gateway/v1/audio/transcriptions",key,token_audio,expect=503)
        self.assertEqual(sent,len(vendor.calls))
        call(control,"PUT","/admin/pricing/prepaid-media/stt/openai-audio-transcriptions",admin,
             {"inferenceMeter":"single-block-tokens"},expect=204)
        headers,_ = wire(gateways[1],"POST","/gateway/v1/audio/transcriptions",key,json.dumps(token_audio).encode())
        verify(headers["X-Request-Id"],"40|settled|priced|4.5|1")

        # Credit-capped postpaid and a money-budgeted postpaid key use the same native bound
        # but book an invoice, not a prepaid cash debit. A second cross-Pod call cannot pass.
        for i,policy in enumerate(("credit","budget")):
            postpaid = call(control,"POST","/admin/accounts/teams",admin,{"name":"metered-"+policy,"billingMode":"POSTPAID"},expect=201)["id"]
            call(control,"PUT",f"/admin/accounts/teams/{postpaid}/members/{user}",admin,expect=204)
            call(control,"PUT",f"/admin/accounts/teams/{postpaid}/models",admin,{"models":["tts"]},expect=204)
            guard = {"budgetLimit":"3","budgetCurrency":"CNY","budgetPeriod":"daily"} if policy == "budget" else {}
            limited = call(control,"POST","/portal/v1/api/account/keys",session,{"teamId":postpaid,"name":"metered",**guard},expect=201)["apiKey"]
            if policy == "credit":
                call(control,"PUT",f"/admin/billing/wallets/{postpaid}",admin,{"billingMode":"POSTPAID","currency":"CNY","creditLimit":"3"},expect=204)
            for port in gateways:
                wait_for_model_key(port,limited)
            speech = {"model":"tts","voice":"default","input":"你🙂好"}
            headers,_ = wire(gateways[i],"POST","/gateway/v1/audio/speech",limited,json.dumps(speech).encode())
            verify(headers["X-Request-Id"],"3|settled|priced|3|0")
            sent = len(vendor.calls)
            call(gateways[1-i],"POST","/gateway/v1/audio/speech",limited,speech,expect=402)
            self.assertEqual(sent,len(vendor.calls))


if __name__ == "__main__":
    unittest.main()
