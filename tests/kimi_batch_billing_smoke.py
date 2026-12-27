"""Run two Gateway Pods, PostgreSQL Control, and a local Kimi batch fixture. No external model calls."""
import hashlib
import http.client
import json
import secrets
from decimal import Decimal
from threading import Barrier
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from urllib.parse import urlencode

from accounts_smoke import call as control_call, history_url, history_bounds, wait_for_catalog_revision
from smoke_postgres import case_database
from chat_chain_smoke import HOST, jsonl_rows, parallel_gateways, service, start_node
from http_report_smoke import transfer
from kimi_batch_smoke import CHAT_PATH, batch_row, call, fake_kimi_batch, reset_kimi, upload
from smoke_cluster import ClusterCase, SharedLast, share_cluster
from runtime_catalog_fixture import control_connection
from local_mode_smoke import wait_for
from operations_checks import scrape


MODEL = "kimi-k3"
ENDPOINT = "kimi-k3-batch"


class ManagedKimiBatch(ClusterCase, unittest.TestCase):
    @share_cluster
    def test_original_batch_upload_download_and_archives_follow_the_issuing_key(self):
        from archive_checks import manifest, original, wire
        raw = ("  " + json.dumps(batch_row(MODEL, "archive", "数据" * 42000), ensure_ascii=False) + "\r\n").encode()
        uploaded = upload(self.a, raw, self.key, filename="archive.jsonl")
        route = f"/portal/v1/api/account/teams/{self.team}/archives"
        owned = route + "?" + urlencode(history_bounds() | {"keyId": self.key_id})
        records = wait_for(lambda: control_call(self.b, "GET", owned, self.session),
                           lambda page: any(item["kind"] == "batch_upload" and item["complete"] for item in page["items"]),
                           "original upload in the team manifest")
        self.assertGreater(records["retentionSeconds"], 0)
        self.assertIn("batch_upload", records["captureKinds"])
        item, = (r for r in records["items"] if r["kind"] == "batch_upload")
        self.assertEqual((self.key_id, self.team, "archive.jsonl"), (item["keyId"], item["teamId"], item["filename"]))
        self.assertEqual(raw, original(self.b, self.admin, item))
        file_headers, result = wire(self.b, "GET", f"/gateway/v1/files/{uploaded['id']}/content", self.key)
        result_item, = manifest(self.a, self.admin, file_headers["X-Request-Id"], 1)
        self.assertEqual("batch_download", result_item["kind"])
        self.assertEqual(result, original(self.a, self.admin, result_item))
        content = route + "/" + item["id"] + "/content"
        wire(self.b, "GET", content, self.session, expect=404)
        control_call(self.a, "PUT", "/portal/v1/api/account/me/inference-visibility", self.session, {"visible": True}, expect=204)
        control_call(self.a, "DELETE", "/portal/v1/api/account/keys/" + self.key_id, self.session, expect=204)
        self.assertEqual(raw, wire(self.b, "GET", content, self.session)[1])
        by_key = "/admin/observability/archives?" + urlencode(history_bounds() | {"keyId": self.key_id})
        owner = control_call(self.b, "GET", "/portal/v1/api/account/me", self.session)["id"]
        key_rows = control_call(self.b, "GET", by_key, self.admin)["items"]
        self.assertIn(item["id"], {row["id"] for row in key_rows})
        self.assertEqual({(owner, self.team)}, {(row["userId"], row["teamId"]) for row in key_rows})
        wire(self.b, "GET", by_key, self.session, expect=401)
        other_team, foreign_session, _ = self.team_access("foreign archive reader")
        control_call(self.a, "PUT", "/portal/v1/api/account/me/inference-visibility", foreign_session, {"visible": True}, expect=204)
        other_base = f"/portal/v1/api/account/teams/{other_team}/archives"
        self.assertEqual([], control_call(self.b, "GET", other_base + "?" + urlencode(history_bounds() | {"keyId": self.key_id}), foreign_session)["items"])
        wire(self.b, "GET", other_base + "/" + item["id"] + "/content", foreign_session, expect=404)
        peer = control_call(self.a, "GET", "/portal/v1/api/account/me", foreign_session)["id"]
        self.admin_call("PUT", f"/admin/accounts/teams/{self.team}/members/{peer}")
        self.assertEqual([], control_call(self.b, "GET", owned, foreign_session)["items"])
        wire(self.b, "GET", content, foreign_session, expect=404)

    def keep_failure(self, result, trace):
        result.stop()
        (self.root / "failure.txt").write_text(trace, encoding="utf-8")
        if hasattr(self, "vendor"):
            (self.root / "supplier.json").write_text(json.dumps({
                "calls": [(method, path) for method, path, _ in self.vendor.calls], "jobs": self.vendor.jobs,
                "files": {name: meta for name, (meta, _) in self.vendor.files.items()}
            }, ensure_ascii=False), encoding="utf-8")
            for name, (_, content) in self.vendor.files.items():
                (self.root / (name + ".jsonl")).write_bytes(content)

    def can_reuse(self, previous):
        # A caller can explicitly reverse the two tests. No reuse after a submission
        # because a Gateway may still be collecting that job's receipt.
        return not previous.vendor.jobs

    def new_accounts(self):
        self.team, self.session, self.key = self.team_access("team A")
        self.other_team, _, self.other = self.team_access("team B")

    def setUp(self):
        stack = self.cluster.stack
        if self.reusing:
            self.root, self.vendor = self.cluster.root, self.cluster.vendor
            self.container, self.docker = self.cluster.database
            self.admin, self.system, self.metrics_token = self.cluster.tokens
            self.control, self.a, self.b = self.cluster.ports
            reset_kimi(self.vendor)
            self.new_accounts()
            self.wait_for_published_catalog()
            return
        self.root = root = Path(__file__).resolve().parents[1] / "logs" / "kimi-wallet" / uuid.uuid4().hex[:12]
        root.mkdir(parents=True)

        self.vendor = stack.enter_context(fake_kimi_batch())
        db, self.container, self.docker = stack.enter_context(case_database(self, root))
        self.admin, service_token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        self.system = service_token
        (root / "control").mkdir()
        control_env = {**db, "CONTROL_ACCOUNTS_ENABLED":"true", "CONTROL_ACCOUNTS_ADMIN_TOKEN":self.admin,
                       "CONTROL_ACCOUNTS_SERVICE_TOKEN":service_token, "CONTROL_BATCH_TIMEOUT_SCAN_INTERVAL":"500ms",
                       "LOGGING_LEVEL_ORG_ZOOWAY_CONTROL_OBSERVABILITY":"DEBUG"}
        self.control = stack.enter_context(service("control", control_env, root / "control"))
        self.publish([MODEL])
        self.new_accounts()
        self.admin_call("POST","/admin/pricing/cards?id=batch-buy",{"currency":"CNY","rates":{"cacheHit":"1","cacheMiss":"2","output":"4"}})
        self.admin_call("POST","/admin/pricing/endpoints?id=" + ENDPOINT + "&purpose=PURCHASE",{"cardId":"batch-buy"})
        self.admin_call("POST","/admin/pricing/endpoints?id=" + ENDPOINT + "&purpose=SALE",{"mode":"COST_PLUS","currency":"CNY","multiplier":"2"})
        self.admin_call("POST","/admin/pricing/models?id=" + MODEL,{"rules":[{"id":"standard","mode":"ENDPOINT_LIST"}]})
        catalog = control_connection(self.control, service_token)
        self.metrics_token = secrets.token_urlsafe(32)
        accounts = {**catalog, "ZOOWAY_METRICS_TOKEN": self.metrics_token,
                    "GATEWAY_ACCOUNTS_ENABLED":"true", "GATEWAY_ACCOUNTS_CONTROL_URL":f"http://{HOST}:{self.control}",
                    "CONTROL_ACCOUNTS_SERVICE_TOKEN": service_token, "GATEWAY_ACCOUNTS_REFRESH_INTERVAL":"150ms", "GATEWAY_ACCOUNTS_SNAPSHOT_TTL":"10s",
                    "GATEWAY_ACCOUNTS_TIMEOUT": "10s",
                    "GATEWAY_BATCH_POLL_INTERVAL":"300ms", "GATEWAY_TASKS_RECOVERY_INTERVAL":"300ms"}
        def start(resources, module, label, env, controlled=False):
            return start_node(resources, root, module, label, env, controlled_shutdown=controlled, wait_ready=False)

        embedded = {**accounts, **self.vendor.env}
        (self.a, self.process), self.b, _ = stack.enter_context(parallel_gateways(
            lambda group: start(group, "gateway", "a", embedded, controlled=True),
            lambda group: start(group, "protocol", "protocol", {**catalog, **self.vendor.env}),
            lambda group, protocol: start(group, "gateway", "b", {
                **accounts, "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"})))
        self.restart_a = lambda: start(stack, "gateway", "a-restarted", embedded)
        if self.shared:
            self.publish([MODEL, ENDPOINT])
            self.wait_for_published_catalog()
            self.cluster.root, self.cluster.vendor = root, self.vendor
            self.cluster.database = self.container, self.docker
            self.cluster.tokens = self.admin, self.system, self.metrics_token
            self.cluster.ports = self.control, self.a, self.b

    def admin_call(self, method, path, body=None, expect=None):
        return control_call(self.control, method, path, self.admin, body,
                            expect=expect if expect is not None else {"GET":200,"PUT":204,"POST":201}[method])

    def publish(self, endpoints):
        self.admin_call("PUT", "/admin/catalog/publications/" + MODEL,
                        {"modelId":MODEL,"endpoints":[{"endpointId":ep} for ep in endpoints]})

    def wait_for_published_catalog(self):
        # A new upload cannot be retried safely once it has reached the supplier.
        wait_for_catalog_revision(self.control, self.system, self.root / "protocol" / "protocol.log",
                                  self.root / "a" / "gateway.log", self.root / "b" / "gateway.log")

        # Batch candidates intersect the catalog with each Gateway's independent access snapshot.
        # The first installation may finish a pre-publication read. Refreshes are serial per Gateway.
        def installed():
            return [scrape(self, port)["zooway_gateway_access_snapshot_last_success_seconds"]
                    for port in (self.a, self.b)]

        previous = installed()
        for _ in range(2):
            previous = wait_for(installed, lambda stamps: min(stamps) > max(previous),
                                "both Gateways to refresh Batch publication access", interval=.15)

    def release_path(self, team, endpoint=ENDPOINT):
        return f"/admin/catalog/prepaid-batch/{team}?" + urlencode({"publicModel": MODEL, "endpointId": endpoint})

    def open_prepaid(self):
        path = self.release_path(self.team)
        wait_for(lambda: self.admin_call("GET", path), lambda result: result["ready"], "Batch release prerequisites")
        self.admin_call("PUT", path)

    def team_access(self, label):
        login, password = secrets.token_hex(8), secrets.token_urlsafe(20)
        user = self.admin_call("POST","/admin/accounts/users",{"login":login,"password":password})["id"]
        # Sibling team names are unique. Each case owns new teams even on a warm cluster.
        name = f"{label}-{login}" if self.shared else label
        team = self.admin_call("POST","/admin/accounts/teams",{"name":name, "billingMode":"POSTPAID"})["id"]
        self.admin_call("PUT", f"/admin/accounts/teams/{team}/members/{user}")
        self.admin_call("PUT", f"/admin/accounts/teams/{team}/models", {"models":[MODEL]})
        session = control_call(self.control,"POST","/portal/v1/api/account/login",body={"login":login,"password":password})["sessionToken"]
        key = control_call(self.control,"POST","/portal/v1/api/account/keys",session,{"teamId":team,"name":"test"},expect=201)
        if label == "team A":
            self.key_id = key["id"]
        return team, session, key["apiKey"]

    def collected(self, job):
        end = time.monotonic() + 30
        while time.monotonic() < end:
            row = self.admin_call("GET","/admin/billing/batches/" + job)
            if row["meter_status"] == "collected":
                self.assertEqual(row["imported_items"], 2)
                return
            time.sleep(.15)
        self.fail("Auto collection did not reach collected: " + str(row))

    def test_prepaid_publication_checks_each_team_and_batch_endpoint(self):
        self.admin_call("PUT", "/admin/catalog/models/" + MODEL, {"contextWindow": -1, "maxOutputTokens": -1})
        first = "kimi-batch-candidate-a"
        self.admin_call("PUT", "/admin/catalog/endpoints/" + first,
                        {"providerId":"kimi-official", "modelId":MODEL, "upstreamModel":MODEL, "protocols":["openai-batch"]})
        self.publish([MODEL, first, ENDPOINT])
        self.admin_call("PUT", "/admin/billing/wallets/" + self.team, {"billingMode":"PREPAID", "currency":"CNY"})
        draft = self.release_path(self.team, first)
        wait_for(lambda: control_call(self.b, "GET", draft, self.admin),
                 lambda result: "endpoint.approvedProtocols" not in result["missingFields"], "Protocol validates new Batch endpoint")
        invalid = control_call(self.a, "PUT", draft, self.admin, expect=422)
        for field in ("model.contextWindow", "model.maxOutputTokens", "sale.price"):
            self.assertIn(field, invalid["message"])
        self.assertFalse(control_call(self.b, "GET", draft, self.admin)["enabled"])
        control_call(self.a, "PUT", draft, self.key, expect=401)

        self.admin_call("PUT", "/admin/catalog/models/" + MODEL, {"vendorId":"moonshot", "displayName":MODEL,
                        "category":"chat", "contextWindow":128000, "maxOutputTokens":64})
        for purpose in ("PURCHASE", "SALE"):
            self.admin_call("POST", f"/admin/pricing/endpoints?id={MODEL}&purpose={purpose}", {"cardId":"batch-buy"})
        self.assertEqual({"sale.price"}, set(self.admin_call("GET", draft)["missingFields"]))
        wallet = "/admin/billing/wallets/" + self.team
        self.admin_call("PUT", wallet + "/entries/" + str(uuid.uuid4()), {"amount":"5","currency":"CNY","reason":"publication test"})
        self.wait_for_published_catalog()
        chat = call(self.a, "POST", "/gateway" + CHAT_PATH, {"model":MODEL,"max_tokens":32,"messages":[{"role":"user","content":"online?"}]}, self.key)
        self.assertEqual("online", chat["choices"][0]["message"]["content"])
        rows = [batch_row(MODEL, "one", "短文件")]
        upload(self.a, rows, self.key, expect=403)
        self.assertEqual([], self.vendor.inputs)
        postpaid = upload(self.b, rows, self.other)
        original = f"/internal/accounts/teams/{self.other_team}/batch-resources/file/" + postpaid["id"]
        self.assertEqual(first, control_call(self.control, "GET", original, self.system)["endpointId"])

        release = self.release_path(self.team)
        control_call(self.b, "PUT", release, self.admin, expect=204)
        self.assertTrue(control_call(self.a, "GET", release, self.admin)["enabled"])
        self.assertFalse(control_call(self.b, "GET", self.release_path(self.other_team), self.admin)["enabled"])
        self.admin_call("PUT", "/admin/billing/wallets/" + self.other_team, {"billingMode":"PREPAID","currency":"CNY"})
        upload(self.b, rows, self.other, expect=403)
        file = upload(self.a, rows, self.key)
        original = f"/internal/accounts/teams/{self.team}/batch-resources/file/" + file["id"]
        self.assertEqual(ENDPOINT, control_call(self.control, "GET", original, self.system)["endpointId"])
        body = {"input_file_id":file["id"], "endpoint":CHAT_PATH, "completion_window":"24h", "metadata":{"hold":"yes"}}
        job = call(self.b, "POST", "/gateway/v1/batches", body, self.key)
        def batch_holds():
            team = uuid.UUID(self.team)
            return self.docker("exec", self.container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway",
                "-c", f"""SELECT request_id,hold_amount,hold_state FROM billing_request
                          WHERE hold_team_id='{team}' AND hold_api='openai-batch' AND NOT hold_deleted AND NOT deleted ORDER BY request_id""")
        frozen = batch_holds()
        self.assertIn("|held", frozen)
        self.admin_call("POST", "/admin/pricing/cards?id=batch-buy", {"currency":"CNY","rates":{"cacheHit":"1","cacheMiss":"2"}})
        self.assertTrue(self.admin_call("GET", release)["ready"])
        self.admin_call("POST", "/admin/pricing/endpoints?id=" + ENDPOINT + "&purpose=SALE", {"cardId":"batch-buy"})
        self.assertEqual({"sale.rates.output"}, set(self.admin_call("GET", release)["missingFields"]))
        call(self.a, "POST", "/gateway/v1/batches", body, self.key, expect=503)
        control_call(self.b, "DELETE", release, self.admin, expect=204)
        call(self.a, "POST", "/gateway/v1/batches", body, self.key, expect=403)
        self.assertEqual(1, len(self.vendor.jobs))
        self.assertEqual(frozen, batch_holds())
        cancel = call(self.a, "POST", "/gateway/v1/batches/" + job["id"] + "/cancel", token=self.key)
        self.assertEqual("cancelled", cancel["status"])

        # This endpoint has never had a purchase card. The independent customer price still funds its Batch.
        self.admin_call("POST", "/admin/pricing/cards?id=customer-batch", {"currency":"CNY","rates":{"cacheHit":"1","cacheMiss":"2","output":"3"}})
        self.admin_call("POST", "/admin/pricing/endpoints?id=" + first + "&purpose=SALE", {"cardId":"customer-batch"})
        control_call(self.a, "PUT", draft, self.admin, expect=204)
        file = upload(self.b, [batch_row(MODEL, "settle", "分类" * 50)], self.key)
        ownership = f"/internal/accounts/teams/{self.team}/batch-resources/file/" + file["id"]
        self.assertEqual(first, control_call(self.control, "GET", ownership, self.system)["endpointId"])
        job = call(self.a, "POST", "/gateway/v1/batches", dict(body, input_file_id=file["id"], metadata={}), self.key)
        job_id = job["id"]
        def query(sql):
            return self.docker("exec", self.container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                               "-U", "postgres", "-d", "llm_gateway", "-c", sql)
        local_id, parent = query(f"""SELECT id,submission_request_id FROM async_task_resource WHERE team_id='{uuid.UUID(self.team)}'
                                   AND endpoint_id='kimi-batch-candidate-a' AND kind='batch'""").split("|")
        self.assertEqual(job_id, local_id)
        held = f" FROM billing_request h WHERE h.hold_batch_parent='{uuid.UUID(parent)}' AND h.hold_amount>0"
        row_id = query("SELECT h.request_id" + held)
        self.assertTrue(row_id.startswith("batch-"))
        for _ in range(2):
            self.admin_call("POST", f"/admin/billing/batches/{job_id}/recheck", expect=204)
            wait_for(lambda: self.admin_call("GET", f"/admin/billing/batches/{job_id}"),
                     lambda row: row["meter_status"] == "collected", "collect the zero-cost purchase")
            charge = self.admin_call("GET", "/admin/billing/requests/" + row_id)
            attempt, = charge["attempts"]
            self.assertEqual(("priced", 0, "DEFAULT_ZERO"),
                             (attempt["purchase_status"], Decimal(attempt["purchase_amount"]), attempt["purchase_quote"]["priceSource"]))
            self.assertEqual(Decimal(".000156"), Decimal(str(charge["sale_amount"])))
            self.assertEqual("1", query("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale' AND request_id IN (SELECT h.request_id" + held + ")"))
        (self.root / "default-cost.json").write_text(json.dumps({"jobId":str(job_id), "requestId":row_id,
            "purchase":attempt["purchase_amount"], "source":attempt["purchase_quote"]["priceSource"], "sale":charge["sale_amount"]}), encoding="utf-8")

    def test_protocol_receipt_recovers_an_unbound_prepaid_batch_and_replays_once(self):
        def sql(statement):
            return self.docker("exec", self.container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1",
                               "-U", "postgres", "-d", "llm_gateway", "-c", statement)

        self.admin_call("PUT", "/admin/catalog/models/" + MODEL, {"vendorId": "moonshot", "displayName": MODEL,
                        "category": "chat", "contextWindow": 128000, "maxOutputTokens": 64})
        self.publish([MODEL, ENDPOINT])
        self.admin_call("PUT", "/admin/provider-concurrency/receipt-jobs", {"total": 1, "endpoints": [ENDPOINT]})
        wallet = "/admin/billing/wallets/" + self.team
        self.admin_call("PUT", wallet, {"billingMode": "PREPAID", "currency": "CNY"})
        self.open_prepaid()
        self.admin_call("PUT", wallet + "/entries/" + str(uuid.uuid4()),
                        {"amount": "1", "currency": "CNY", "reason": "receipt replay"})
        row = batch_row(MODEL, "one", "分类" * 50)
        row["body"]["max_tokens"] = 32
        self.wait_for_published_catalog()
        file = upload(self.a, [row], self.key)
        # Only the disposable database rejects binding. Admission, the provider POST and its real JSONL still run.
        sql("ALTER TABLE async_task_resource ADD CONSTRAINT fixture_block_receipt CHECK (kind <> 'batch' OR upstream_id='')")
        body = {"input_file_id": file["id"], "endpoint": CHAT_PATH, "completion_window": "24h"}
        with closing(http.client.HTTPConnection(HOST, self.b, timeout=20)) as conn:
            conn.request("POST", "/gateway/v1/batches", json.dumps(body),
                         {"Authorization": "Bearer " + self.key, "Content-Type": "application/json"})
            with conn.getresponse() as response:
                self.assertEqual(503, response.status, response.read())
                parent = uuid.UUID(response.getheader("X-Request-Id"))
        self.assertEqual(1, len(self.vendor.jobs), "the forced failure must occur after the provider accepted")
        task = f" FROM async_task_resource WHERE submission_request_id='{parent}'"
        self.assertEqual("acceptance_unknown|t|receipt-jobs|t", sql(
            "SELECT task_status,upstream_id='',concurrency_provider_key,concurrency_released_at=TIMESTAMPTZ 'epoch'" + task))
        holds = f" FROM billing_request WHERE hold_batch_parent='{parent}'"
        self.assertEqual("held", sql("SELECT hold_state" + holds))
        frozen = Decimal(sql("SELECT hold_amount" + holds))
        self.assertGreater(frozen, Decimal(".000336"))
        self.assertEqual(frozen, Decimal(str(self.admin_call("GET", wallet)["reserved"])))

        def protocol_receipt():
            for path in (self.root / "protocol").rglob("billing*.jsonl"):
                for line in path.read_bytes().splitlines(keepends=True):
                    if not line.endswith(b"\n"):
                        continue
                    event = json.loads(line)
                    if event.get("event") == "batch_task_accepted" and event["requestId"] == str(parent):
                        return line
            return None

        line = wait_for(protocol_receipt, bool, "the original Protocol receipt on disk")
        segment = hashlib.sha256(line).hexdigest()
        path = "/internal/observability/logs/protocol/receipt-replay/billing/" + segment
        self.assertEqual(503, transfer(self.control, "PUT", path, self.system, 0, line)[0])
        self.assertEqual((404, None), transfer(self.control, "HEAD", path, self.system))
        # Releasing the fault lets the node's own reporter bind the task before the five-minute recovery scan.
        sql("ALTER TABLE async_task_resource DROP CONSTRAINT fixture_block_receipt")
        job = wait_for(lambda: sql("SELECT id" + task + " AND upstream_id<>''"), bool, "JSONL task binding")
        self.assertEqual("completed", call(self.a, "GET", "/gateway/v1/batches/" + job, token=self.key)["status"])
        for _ in range(2):
            self.assertEqual((204, len(line)), transfer(self.control, "PUT", path, self.system, 0, line))
            self.admin_call("POST", "/admin/billing/batches/" + job + "/recheck", expect=204)
            wait_for(lambda: self.admin_call("GET", "/admin/billing/batches/" + job),
                     lambda r: r["meter_status"] == "collected", "row-level settlement")
            self.assertEqual("settled", sql("SELECT hold_state" + holds))
            self.assertEqual([Decimal("-.000336")], [Decimal(v) for v in sql(
                "SELECT amount FROM billing_wallet_entry WHERE kind='sale' AND request_id IN (SELECT request_id" + holds + ")").splitlines()])
            self.assertEqual("t", sql("SELECT concurrency_released_at<>TIMESTAMPTZ 'epoch'" + task))
            balance = self.admin_call("GET", wallet)
            self.assertEqual((0, Decimal(".999664")), (Decimal(balance["reserved"]), Decimal(balance["balance"])))
        self.assertEqual(1, sum((m, p) == ("POST", "/v1/batches") for m, p, _ in self.vendor.calls))
        self.assertFalse(any("/batches?" in p for _, p, _ in self.vendor.calls))
        (self.root / "receipt-result.json").write_text(json.dumps({
            "requestId": str(parent), "attemptId": json.loads(line)["attemptId"], "job": job,
            "frozenCny": str(frozen), "debitCny": "0.000336", "walletEntries": 1, "ackBytes": len(line),
        }, indent=2), encoding="utf-8")

    def test_prepaid_file_race_partial_cancel_restart_and_replay(self):
        self.assertEqual(60000,control_call(self.control,"GET","/internal/routing/view",self.system)["graceMs"])
        self.admin_call("PUT","/admin/catalog/models/"+MODEL, {"vendorId":"moonshot","displayName":MODEL,
                        "category":"chat","contextWindow":128000,"maxOutputTokens":64})
        self.publish([MODEL,ENDPOINT])
        self.admin_call("PUT","/admin/provider-concurrency/batch-timeout",{"total":8,"basePercent":0,"endpoints":[ENDPOINT]})
        wallet = "/admin/billing/wallets/" + self.team
        self.admin_call("PUT",wallet,{"billingMode":"PREPAID","currency":"CNY"})
        self.open_prepaid()
        rows = [batch_row(MODEL,"已完成","中文"*19),batch_row(MODEL,"未执行","分类")]
        rows[0]["body"]["max_tokens"]=32
        self.wait_for_published_catalog()
        file = upload(self.b,rows,self.key)
        native = self.vendor.inputs[-1]
        stored = self.vendor.files[native][1]
        self.assertEqual([32,64],[json.loads(line)["body"]["max_tokens"] for line in stored.splitlines()])
        def sql(statement):
            return self.docker("exec",self.container,"psql","-U","postgres","-d","llm_gateway","-Atc",statement)
        self.assertEqual(hashlib.sha256(stored).hexdigest(),sql("SELECT sha256 FROM batch_file"))
        bounds = sql("SELECT input_bound,output_bound FROM batch_file_row ORDER BY output_bound").splitlines()
        shares = [tuple(map(int,line.split("|"))) for line in bounds]
        self.assertGreaterEqual(shares[0][0],len(("中文"*19).encode()))
        self.assertLess(max(i for i,_ in shares),1280)
        hold = sum(Decimal(i*4+o*8)/1000000 for i,o in shares)
        self.admin_call("PUT",wallet+"/entries/"+str(uuid.uuid4()),{"amount":str(hold),"currency":"CNY","reason":"one file"})
        body = {"input_file_id":file["id"],"endpoint":CHAT_PATH,"completion_window":"24h","metadata":{"hold":"yes","partial":"yes"}}
        total_tokens=sum(i+o for i,o in shares)
        rate_path=f"/admin/accounts/teams/{self.team}/customer-rate-limits"
        def change_tpm(per_pod):
            self.admin_call("PUT",rate_path,{"tpmLimit":per_pod*12})
            frozen=f"""SELECT quotas->'grants'->'team/{self.team}'->>'tpm' FROM customer_rate_epoch
                WHERE bucket=floor(extract(epoch FROM clock_timestamp())/10)::bigint AND cardinality(owners)=2"""
            wait_for(lambda:sql(frozen),lambda observed:observed==str(per_pod*2),"batch token shares on both Gateways",timeout=30)
        change_tpm(total_tokens-1)
        for port in (self.a,self.b):
            call(port,"POST","/gateway/v1/batches",body,self.key,expect=429)
        self.assertEqual(0,len(self.vendor.jobs))
        change_tpm(total_tokens*5)
        gate=Barrier(2)
        def create(port):
            gate.wait(timeout=5)
            with closing(http.client.HTTPConnection(HOST,port,timeout=15)) as conn:
                conn.request("POST","/gateway/v1/batches",json.dumps(body),{"Authorization":"Bearer "+self.key,"Content-Type":"application/json"})
                reply=conn.getresponse()
                return reply.status,json.loads(reply.read() or b"{}")
        with ThreadPoolExecutor(2) as workers:
            replies=list(workers.map(create,(self.a,self.b)))
        self.assertEqual([200,402],sorted(code for code,_ in replies),replies)
        self.assertEqual(1,len(self.vendor.jobs))
        self.assertEqual(hold,Decimal(str(self.admin_call("GET",wallet)["reserved"])))
        job=next(row["id"] for code,row in replies if code==200)
        parent=sql(f"SELECT submission_request_id FROM async_task_resource WHERE id='{job}'")
        self.assertEqual("96",sql(f"""SELECT (extract(epoch FROM poll_deadline)*1000-created_at_ms)::bigint/3600000
            FROM async_task_resource WHERE submission_request_id='{parent}'"""))
        self.assertEqual(str(total_tokens),sql(f"SELECT estimated FROM customer_rate_token_window WHERE request_id='{parent}'"))
        self.assertEqual("0",sql("SELECT count(*) FROM customer_rate_token_window WHERE request_id LIKE 'batch-%'"))
        def expire_and_check(job_id, release):
            row = "FROM async_task_resource WHERE id='" + job_id + "'"
            sql("UPDATE async_task_resource SET poll_deadline=clock_timestamp() WHERE id='" + job_id + "'")
            wait_for(lambda:sql("SELECT meter_status " + row),lambda state:state=="review","timeout to review")
            self.assertEqual("t", sql("SELECT timed_out_at>TIMESTAMPTZ 'epoch' AND next_poll_at=TIMESTAMPTZ 'epoch' AND concurrency_provider_key='batch-timeout' " + row))
            self.assertEqual("t" if release else "f",sql("SELECT concurrency_released_at>TIMESTAMPTZ 'epoch' " + row))
            states = sql("SELECT DISTINCT hold_state FROM billing_request WHERE hold_batch_parent=(SELECT submission_request_id " + row + ")")
            self.assertEqual("review",states)
            self.assertEqual(hold,Decimal(str(self.admin_call("GET",wallet)["reserved"])))
            history = self.admin_call("GET","/admin/alerts/overview")["history"]
            events = [event for event in history if event["ruleId"] == "rule-batch-timeout" and job_id in event["summary"]]
            self.assertEqual(["recorded"],[event["delivery"] for event in events])
        self.assertTrue(self.admin_call("GET", "/admin/catalog/endpoints/" + ENDPOINT)["batchTimeoutReleaseConcurrency"])
        self.admin_call("PUT", "/admin/catalog/endpoints/" + ENDPOINT, {"batchTimeoutReleaseConcurrency":False})
        expire_and_check(job,False)
        self.process.kill()
        self.process.wait(timeout=10)
        restored=self.restart_a()
        self.assertEqual("in_progress",call(restored,"GET","/gateway/v1/batches/"+job,token=self.key)["status"])
        self.assertEqual("cancelled",call(restored,"POST","/gateway/v1/batches/"+job+"/cancel",token=self.key)["status"])
        for _ in range(2):
            self.admin_call("POST",f"/admin/billing/batches/{job}/recheck",expect=204)
            wait_for(lambda:self.admin_call("GET","/admin/billing/batches/"+job),lambda x:x["meter_status"]=="collected","partial Batch terminal accounting")
            self.assertEqual(["released","settled"],sql("SELECT hold_state FROM billing_request WHERE hold_batch_parent<>'00000000-0000-0000-0000-000000000000' ORDER BY hold_state").splitlines())
            self.assertEqual("1",sql("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'"))
            current=self.admin_call("GET",wallet)
            self.assertEqual((0,hold-Decimal(".000336")),(Decimal(current["reserved"]), Decimal(current["balance"])))
        measured=control_call(self.control,"POST","/internal/accounts/customer-rates/actual",self.system,[parent])
        self.assertGreater(measured[parent],0)
        self.assertEqual(int(sql(f"""SELECT sum(a.cache_hit+a.cache_miss+a.output_tokens) FROM batch_meter_item m
            JOIN billing_attempt a ON a.request_id=m.request_id AND a.attempt_id=m.request_id WHERE m.batch_id='{job}'""")),measured[parent])
        self.admin_call("PUT",wallet+"/entries/"+str(uuid.uuid4()),{"amount":".000336","currency":"CNY","reason":"expiry fixture"})
        expired=call(self.b,"POST","/gateway/v1/batches",{**body,"metadata":{"hold":"yes"}},self.key)
        self.admin_call("PUT", "/admin/catalog/endpoints/" + ENDPOINT, {"batchTimeoutReleaseConcurrency":True})
        expire_and_check(expired["id"],True)
        native_job=next(j for j in self.vendor.jobs.values() if j["status"]=="in_progress")
        native_job["status"]="expired"
        native_job["request_counts"]["total"]=999
        self.admin_call("POST",f"/admin/billing/batches/{expired['id']}/recheck",expect=204)
        wait_for(lambda:self.admin_call("GET","/admin/billing/batches/"+expired["id"]),lambda row:row["meter_status"]=="review","contradictory terminal counts held for review")
        self.assertEqual(hold,Decimal(str(self.admin_call("GET",wallet)["reserved"])))
        native_job["request_counts"]["total"]=len(rows)
        self.admin_call("POST",f"/admin/billing/batches/{expired['id']}/recheck",expect=204)
        wait_for(lambda:self.admin_call("GET",wallet)["reserved"],lambda value:Decimal(value)==0,"expired Batch with zero completed rows released")
        self.assertEqual("1",sql("SELECT count(*) FROM billing_wallet_entry WHERE kind='sale'"))
        expired_request=sql(f"SELECT submission_request_id FROM async_task_resource WHERE id='{expired['id']}'")
        self.assertEqual(0,control_call(self.control,"POST","/internal/accounts/customer-rates/actual",self.system,[expired_request])[expired_request])

    def test_billing_without_download_and_team_bound_resources(self):
        rows = [batch_row(MODEL, "success"), batch_row(MODEL, "failure")]
        upload(self.a, rows, self.key, expect=404)
        self.assertEqual(self.vendor.calls, [])
        self.publish([MODEL, ENDPOINT])
        self.wait_for_published_catalog()
        file = upload(self.a, rows, self.key)
        definition = {"input_file_id":file["id"], "endpoint":CHAT_PATH, "completion_window":"24h"}
        call(self.b, "POST", "/gateway/v1/batches", definition, self.other, expect=404)
        job = call(self.b, "POST", "/gateway/v1/batches", definition, self.key)
        call(self.b,"GET","/gateway/v1/files/" + file["id"] + "/content",token=self.other,expect=404)
        call(self.a,"POST","/gateway/v1/batches/" + job["id"] + "/cancel",token=self.other,expect=404)
        for path in ("/gateway/v1/files", "/gateway/v1/batches"):
            self.assertEqual(call(self.a,"GET",path,token=self.other)["data"], [])
        self.assertEqual(call(self.a,"GET","/gateway/v1/batches",token=self.key)["data"][0]["id"],job["id"])
        self.collected(job["id"])
        self.admin_call("POST", f"/admin/billing/batches/{job['id']}/recheck", expect=204)
        self.collected(job["id"])
        parent = self.docker("exec", self.container, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc",
                             f"SELECT submission_request_id FROM async_task_resource WHERE id='{job['id']}'")
        def receipt_id(custom_id):
            item = hashlib.sha256(custom_id.encode()).hexdigest()
            return "batch-" + hashlib.sha256((parent + ":" + item).encode()).hexdigest()
        key = receipt_id("success")
        charge = self.admin_call("GET", "/admin/billing/requests/" + key)
        self.assertEqual(Decimal(charge["sale_amount"]), Decimal(".000336"))
        self.assertEqual(len(charge["attempts"]), 1)
        self.assertEqual(Decimal(charge["attempts"][0]["purchase_amount"]), Decimal(".000168"))
        self.assertEqual(charge["attempts"][0]["endpoint_id"], ENDPOINT)
        self.assertEqual(charge["attempts"][0]["provider_id"], "kimi-official")
        self.assertEqual(len(charge["evidence"]), 2)
        finish = next(event for event in charge["evidence"] if event["event"] == "attempt_finished")
        self.assertEqual(finish["providerResponseId"], "completion-mock")
        second = receipt_id("failure")
        self.assertEqual(self.admin_call("GET", "/admin/billing/requests/" + second)["sale_status"], "not_billable")
        calls = [(m,p) for m,p,_ in self.vendor.calls]
        self.assertEqual(calls.count(("POST","/v1/batches")), 1)

    def test_delisting_batch_keeps_original_files_and_jobs_on_their_bound_endpoint(self):
        self.publish([MODEL, ENDPOINT])
        rows = [batch_row(MODEL, "retired")]
        self.wait_for_published_catalog()
        file = upload(self.a, rows, self.key)
        self.assertEqual(1, sum(m == "POST" and p == "/v1/files" for m, p, _ in self.vendor.calls))
        definition = {"input_file_id": file["id"], "endpoint": CHAT_PATH, "completion_window": "24h", "metadata": {"hold": "yes"}}
        batch = call(self.a, "POST", "/gateway/v1/batches", definition, self.key)
        path = "/admin/catalog/endpoints/" + ENDPOINT
        original = {"providerId": "kimi-official", "modelId": MODEL, "protocols": ["openai-batch"], "enabled": False}
        self.admin_call("PUT", path, original)
        # Omitted profiles are preserved. Replace the old Batch profile when changing the offline channel to Chat.
        self.admin_call("PUT", path, {**original, "protocols": ["openai-chat"], "requestProfiles": {"openai-chat": "kimi-chat"}})
        wait_for(lambda: self.admin_call("GET", path), lambda ep: ep["validationStatus"] == "passed", "offline edit validated")
        revision = control_call(self.control, "GET", "/internal/catalog/snapshot", self.system)["revision"]
        log = self.root / "b" / "gateway.log"
        wait_for(lambda: log.read_text(encoding="utf-8", errors="replace"), lambda data: f"Loaded Control catalog revision={revision} " in data,
                 "remote Gateway installed the offline endpoint")
        upload(self.b, rows, self.key, expect=404)
        route = "/gateway/v1/batches/" + batch["id"]
        self.assertEqual("in_progress", call(self.b, "GET", route, token=self.key)["status"])
        self.assertEqual(rows, [json.loads(line) for line in call(self.b, "GET", "/gateway/v1/files/" + file["id"] + "/content", token=self.key).splitlines()])
        self.assertEqual("cancelled", call(self.b, "POST", route + "/cancel", token=self.key)["status"])
        self.assertEqual(1, sum((m, p) == ("POST", "/v1/batches") for m, p, _ in self.vendor.calls))

    def test_job_capacity_survives_creating_gateway_and_releases_on_remote_cancel(self):
        self.publish([MODEL, ENDPOINT])
        self.admin_call("PUT", "/admin/provider-concurrency/kimi-jobs",
                        {"total": 1, "endpoints": [ENDPOINT]})
        self.wait_for_published_catalog()
        rows = [batch_row(MODEL, "one"), batch_row(MODEL, "two")]
        files = [upload(port, rows, key) for port, key in ((self.a, self.key), (self.b, self.other))]
        def create(port, file, key, expect=200):
            return call(port, "POST", "/gateway/v1/batches", {"input_file_id": file["id"], "endpoint": CHAT_PATH,
                        "completion_window": "24h", "metadata": {"hold": "yes"}}, key, expect=expect)
        job = create(self.a, files[0], self.key)
        self.assertEqual("in_progress", job["status"])
        self.process.kill()
        self.process.wait(timeout=10)
        # A second team still competes for the same provider resource. Read and cancel use the original job.
        create(self.b, files[1], self.other, expect=503)
        self.assertEqual("in_progress", call(self.b, "GET", "/gateway/v1/batches/" + job["id"], token=self.key)["status"])
        self.assertEqual("cancelled", call(self.b, "POST", "/gateway/v1/batches/" + job["id"] + "/cancel", token=self.key)["status"])
        self.assertEqual("cancelled", call(self.b, "GET", "/gateway/v1/batches/" + job["id"], token=self.key)["status"])
        self.assertEqual("in_progress", create(self.b, files[1], self.other)["status"])
        self.assertEqual(2, sum((m, p) == ("POST", "/v1/batches") for m, p, _ in self.vendor.calls))

    def age(self, request_id):
        # Advance eligibility in this disposable database. Keep the actual send time used to match Kimi's receipt.
        sql = ("UPDATE async_task_resource SET next_recovery_at=now(),status_observed_at=now()-interval '301 seconds',"
               "created_at_ms=CASE WHEN dispatch_started_at=TIMESTAMPTZ 'epoch' THEN created_at_ms-301000 ELSE created_at_ms END "
               f"WHERE submission_request_id='{uuid.UUID(request_id)}' AND upstream_id=''")
        self.assertEqual(self.docker("exec", self.container, "psql", "-U", "postgres", "-d", "llm_gateway", "-c", sql), "UPDATE 1")

    def test_two_gateways_retry_a_configured_kimi_error_and_bind_the_original_file(self):
        rules = self.admin_call("GET", "/admin/catalog/task-retry-rules")
        rules.insert(0, {"providerId": "kimi-official", "status": 503, "messageContains": "mock overloaded", "maxRetries": 1})
        self.admin_call("PUT", "/admin/catalog/task-retry-rules", rules)
        self.publish([MODEL, ENDPOINT])
        self.wait_for_published_catalog()
        file = upload(self.b, [batch_row(MODEL)], self.key)
        body = {"input_file_id": file["id"], "endpoint": CHAT_PATH, "completion_window": "24h", "metadata": {"label": "customer"}}
        self.vendor.fail_next_create = True
        headers = {"Content-Type": "application/json", "Authorization": "Bearer " + self.key}
        with closing(http.client.HTTPConnection(HOST, self.b, timeout=10)) as conn:
            conn.request("POST", "/gateway/v1/batches", json.dumps(body).encode(), headers)
            with conn.getresponse() as response:
                self.assertEqual(response.status, 503)
                self.assertEqual(json.loads(response.read())["error"]["message"], "mock overloaded")
                request_id = str(uuid.UUID(response.getheader("X-Request-Id")))
        path = f"/admin/billing/tasks/{request_id}/attempts"
        pending = self.admin_call("GET", history_url("/admin/billing/tasks?status=retry_pending"))
        self.assertEqual([row["submission_request_id"] for row in pending], [request_id])
        self.assertEqual(pending[0]["endpoint_id"], ENDPOINT)
        def posts():
            return sum(method == "POST" and path == "/v1/batches" for method, path, _ in self.vendor.calls)
        self.assertEqual(posts(), 1)
        self.assertEqual(self.vendor.jobs, {})
        self.assertEqual(self.admin_call("GET", path)[0]["provider_status"], 503)
        self.assertEqual(call(self.a, "GET", "/gateway/v1/batches", token=self.key)["data"], [])

        self.age(request_id)
        def history():
            return self.admin_call("GET", path)
        audit = wait_for(history, lambda rows: len(rows) == 2 and rows[1]["outcome"] == "accepted", "retry accepted")
        self.assertEqual([row["retry_number"] for row in audit], [0, 1])
        self.assertEqual([row["request_id"] for row in audit], [request_id, request_id])
        self.assertNotEqual(audit[0]["attempt_id"], audit[1]["attempt_id"])
        self.assertEqual(audit[0]["provider_message"], "mock overloaded")
        native = self.vendor.jobs[audit[1]["provider_task_id"]]
        self.assertEqual(native["input_file_id"], self.vendor.inputs[0])
        self.assertEqual(native["metadata"]["_gateway_submission"], audit[1]["attempt_id"])

        items = call(self.a, "GET", "/gateway/v1/batches", token=self.key)["data"]
        self.assertEqual(len(items), 1)
        public = call(self.b, "GET", "/gateway/v1/batches/" + items[0]["id"], token=self.key)
        self.assertEqual(public["input_file_id"], file["id"])
        self.assertEqual(public["metadata"], {"label": "customer"})
        self.assertEqual(call(self.b, "GET", "/gateway/v1/batches", token=self.other)["data"], [])
        call(self.a, "GET", "/gateway/v1/batches/" + items[0]["id"], token=self.other, expect=404)
        self.assertEqual(posts(), 2)

    def test_restart_finds_original_batch_and_trace(self):
        self.publish([MODEL, ENDPOINT])
        self.wait_for_published_catalog()
        file = upload(self.a, [batch_row(MODEL)], self.key)
        body = {"input_file_id":file["id"], "endpoint":CHAT_PATH, "completion_window":"24h"}
        # Put a real, different batch on the first provider page, using the very same input file.
        call(self.b, "POST", "/gateway/v1/batches", body, self.key)
        with ThreadPoolExecutor(max_workers=1) as pool:
            original = pool.submit(call, self.a, "POST", "/gateway/v1/batches", {**body, "metadata":{"pause_reply":"yes"}}, self.key)
            try:
                self.assertTrue(self.vendor.accepted.wait(10))
                waiting = self.admin_call("GET", history_url("/admin/billing/tasks?status=pending_submission"))
                self.assertEqual(len(waiting), 1)
                request_id = waiting[0]["submission_request_id"]
                self.assertIsNone(waiting[0].get("meter_status"))
                self.assertFalse(any("/batches?" in path for _, path, _ in self.vendor.calls))
                self.process.kill()
                self.process.wait(timeout=8)
            finally:
                self.vendor.release_reply.set()
            with self.assertRaises((OSError, http.client.HTTPException)):
                original.result(timeout=10)
        self.age(request_id)
        unknown = wait_for(lambda: self.admin_call("GET", history_url("/admin/billing/tasks?status=acceptance_unknown")),
                           lambda rows: any(row["submission_request_id"] == request_id for row in rows),
                           "failed provider lookup leaves acceptance unknown")
        self.assertEqual(len(unknown), 1)
        self.assertEqual(sum(m == "POST" and p == "/v1/batches" for m, p, _ in self.vendor.calls), 2)
        self.vendor.allow_recovery_list = True
        original_job = next(row for row in self.vendor.jobs.values() if row["metadata"].get("pause_reply") == "yes")
        for label, timestamp in (("stale", original_job["created_at"] - 3600), ("future", original_job["created_at"] + 3600)):
            self.vendor.jobs[label] = {**original_job, "id": label, "created_at": timestamp}
        self.vendor.jobs["ambiguous"] = {**original_job, "id": "ambiguous"}
        calls_before = len(self.vendor.calls)
        self.age(request_id)
        wait_for(lambda: self.vendor.calls[calls_before:], lambda calls: any("after=future" in p for _, p, _ in calls),
                 "recovery reads all conflicting candidates")
        wait_for(lambda: self.docker("exec", self.container, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc",
                 f"SELECT next_recovery_at > now() + interval '4 minutes' FROM async_task_resource WHERE submission_request_id='{uuid.UUID(request_id)}'"),
                 lambda value: value == "t", "ambiguous match waits for another lookup")
        del self.vendor.jobs["ambiguous"]
        self.age(request_id)
        def rows():
            return self.admin_call("GET",history_url("/admin/billing/tasks?status=succeeded"))
        found = wait_for(rows, lambda rs: any(r["submission_request_id"] == request_id for r in rs), "recovered Kimi batch")
        recovered = next(r for r in found if r["submission_request_id"] == request_id)
        self.assertEqual(call(self.b, "GET", "/gateway/v1/batches/" + recovered["id"], token=self.key)["metadata"], {"pause_reply":"yes"})
        self.assertEqual(sum(m == "POST" and p == "/v1/batches" for m,p,_ in self.vendor.calls), 2)
        self.assertTrue(any("after=" in p for _,p,_ in self.vendor.calls))
        wait_for(lambda: jsonl_rows(self.root / "protocol", "trace"),
                 lambda rows: any(row.get("requestId") == request_id and row["event"] == "protocol_request_finished" for row in rows),
                 "recovered request ID in the Protocol completion trace")
        for label, module, message in (("b","gateway","Checking overdue task submission"),
                                       ("control","control","Control request PUT /internal/accounts/teams/")):
            log = (self.root / label / (module + ".log")).read_text(encoding="utf-8",errors="replace")
            self.assertTrue(any(request_id in line and message in line for line in log.splitlines()), (label, message))

    @share_cluster
    def test_only_one_pod_sends_a_durably_unsent_batch(self):
        file = upload(self.a, [batch_row(MODEL)], self.key)
        body = {"input_file_id":file["id"], "endpoint":CHAT_PATH, "completion_window":"24h"}
        rid, attempt = str(uuid.uuid4()), str(uuid.uuid4())
        path = (f"/internal/task-submissions/{rid}?attempt={attempt}&owner={self.team}&api=openai-batch"
                f"&endpoint={ENDPOINT}&model={MODEL}&file={file['id']}&createdAt={int(time.time()*1000)}"
                f"&keyId={self.key_id}&gatewayInstance=fixture-gateway")
        with closing(http.client.HTTPConnection(HOST,self.control,timeout=5)) as conn:
            conn.request("PUT",path,json.dumps(body).encode(),{"Content-Type":"application/octet-stream","Authorization":"Bearer " + self.system})
            with conn.getresponse() as response:
                self.assertEqual(response.status,200)
                self.assertFalse(json.loads(response.read())["prepaid"])
        with closing(http.client.HTTPConnection(HOST,self.control,timeout=5)) as duplicate:
            duplicate.request("PUT",path,json.dumps(body).encode(),{"Content-Type":"application/octet-stream","Authorization":"Bearer " + self.system})
            with duplicate.getresponse() as response:
                self.assertEqual(response.status,409)
                self.assertIsNone(response.getheader("X-Gateway-Task-Admission-Denied"))
        self.assertFalse(self.vendor.jobs)
        self.age(rid)
        wait_for(lambda: self.admin_call("GET",history_url("/admin/billing/tasks?status=succeeded")),
                 lambda rs: any(r["submission_request_id"] == rid for r in rs), "first dispatch after restart")
        self.assertEqual(sum(m == "POST" and p == "/v1/batches" for m,p,_ in self.vendor.calls),1)


if __name__ == "__main__":
    unittest.main(testLoader=SharedLast())
