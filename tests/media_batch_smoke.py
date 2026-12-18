"""Team-scoped media batches with two real Gateways, one prepaid wallet and a loopback image/video provider."""
import secrets
import time
import http.client
import json
import hashlib
from decimal import Decimal
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor

from accounts_smoke import call, history_url, wait_for_model_key
from bailian_media_smoke import ASYNC, IMAGE_MODEL, VIDEO_MODEL, OPENAI, NATIVE_VIDEO, SIGNED, TASKS, VIDEO, media_rows
from chat_chain_smoke import HOST, start_node
from http_report_smoke import transfer
from local_mode_smoke import wait_for
from media_prepaid_smoke import MediaPrepaidFixture


BATCH = "/gateway/v1/media/batches"


class MediaBatch(MediaPrepaidFixture):
    gateway_overrides = {"GATEWAY_REQUEST_TIMEOUT": "6s", "GATEWAY_MEDIA_BATCH_POLL_INTERVAL": "500ms"}
    control_overrides = {"CONTROL_MEDIA_TIMEOUT_SCAN_INTERVAL": "300ms"}

    def other_team_key(self):
        password = secrets.token_urlsafe(24)
        user = call(self.control, "POST", "/admin/accounts/users", self.admin,
                    {"login": "other", "password": password}, expect=201)["id"]
        team = call(self.control, "POST", "/admin/accounts/teams", self.admin, {"name": "other"}, expect=201)["id"]
        call(self.control, "PUT", f"/admin/accounts/teams/{team}/members/{user}", self.admin, expect=204)
        session = call(self.control, "POST", "/portal/v1/api/account/login", body={"login": "other", "password": password})["sessionToken"]
        return call(self.control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "batch-reader"}, expect=201)["apiKey"]

    def test_mixed_results_settle_each_delivered_item_once(self):
        other = self.other_team_key()
        self.credit(40)
        image = {"custom_id": "image", "url": OPENAI, "body": {"model": IMAGE_MODEL, "prompt": "batch image"}}
        video = {"custom_id": "video", "url": NATIVE_VIDEO, "body": {"model": VIDEO_MODEL, "input": {"prompt": "batch video",
                 "media": [{"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}, "parameters": {"duration": 3}}}
        invalid = {"custom_id": "over-cap", "url": OPENAI, "body": {"model": IMAGE_MODEL, "prompt": "must not dispatch", "n": 3}}
        batch = {"items": [image, video, invalid]}
        identity = {"Idempotency-Key": str(uuid.uuid4())}
        call(self.a, "POST", BATCH, self.key, batch, expect=400)
        call(self.a, "POST", BATCH, self.key, {"items": [image, image]}, headers=identity, expect=400)
        with ThreadPoolExecutor(max_workers=2) as submitters:
            submits = [submitters.submit(call, port, "POST", BATCH, self.key, batch, headers=identity, expect=202)
                       for port in (self.a, self.b)]
            result, replay = [future.result() for future in submits]
        self.assertEqual(result, replay)
        self.assertEqual(3, result["item_count"])
        path = BATCH + "/" + result["id"]
        call(self.b, "POST", BATCH, self.key, {"items": [image]}, headers=identity, expect=409)
        manifest = wait_for(lambda: call(self.a, "GET", path, self.key),
                            lambda m: m["counts"] == {"succeeded": 2, "failed": 1},
                            "two successful media items and one over its prepaid limit", timeout=40)
        receipt, task, denied = manifest["items"]
        self.assertEqual(["image", "video", "over-cap"], [i["custom_id"] for i in manifest["items"]])
        self.assertEqual(400, denied["http_status"])
        self.assertNotIn("result", receipt)
        item_url = path + "/items/" + receipt["id"]
        self.assertEqual(SIGNED, call(self.b, "GET", item_url, self.key)["result"]["data"][0]["url"])
        self.assertEqual(task["task_id"], call(self.b, "GET", task["task_url"], self.key)["output"]["task_id"])
        self.assertEqual([result["id"]], [r["id"] for r in call(self.b, "GET", BATCH, self.key)])
        self.assertEqual([], call(self.b, "GET", BATCH + "?after=" + result["id"], self.key))
        for gateway in (self.a, self.b):
            wait_for_model_key(gateway, other)
        self.assertEqual([], call(self.a, "GET", BATCH, other))
        call(self.b, "GET", path, other, expect=404)
        call(self.a, "GET", item_url, other, expect=404)
        separate = call(self.b, "POST", BATCH, other, {"items": [image]}, headers=identity, expect=202)
        self.assertNotEqual(result["id"], separate["id"])
        forbidden, = call(self.a, "GET", BATCH + "/" + separate["id"], other)["items"]
        self.assertEqual(403, forbidden["http_status"])
        permuted = {"items": [dict(reversed(row.items())) for row in batch["items"]]}
        self.assertEqual(result, call(self.a, "POST", BATCH, self.key, permuted, headers=identity, expect=202))
        sent = [body for method, _, body, _ in self.vendor.calls if method == "POST"]
        self.assertCountEqual(["batch image", "batch video"], [b.get("prompt") or b["input"]["prompt"] for b in sent])
        self.wallet_state(30.37, 0)
        entries = call(self.control, "GET", history_url(self.wallet + "/entries"), self.admin)
        self.assertEqual(2, sum(e["kind"] == "sale" for e in entries))
        self.credit(-30.37)
        empty = call(self.b, "POST", BATCH, self.key, {"items": [image]}, headers={"Idempotency-Key": "empty-wallet"}, expect=202)
        unpaid = wait_for(lambda: call(self.a, "GET", BATCH + "/" + empty["id"], self.key),
                          lambda m: m["counts"] == {"failed": 1}, "insufficient balance on one batch item", timeout=20)
        self.assertEqual(402, unpaid["items"][0]["http_status"])
        self.assertEqual(2, sum(method == "POST" for method, _, _, _ in self.vendor.calls))
        self.credit(10)
        errors = [{"custom_id": label, "url": OPENAI, "body": {"model": IMAGE_MODEL, "prompt": prompt}}
                  for label, prompt in (("explicit", "batch backend failure"), ("uncertain", "batch request timeout"))]
        submitted = call(self.a, "POST", BATCH, self.key, {"items": errors},
                         headers={"Idempotency-Key": "classify-provider-response"}, expect=202)
        try:
            completed = wait_for(lambda: call(self.b, "GET", BATCH + "/" + submitted["id"], self.key),
                                 lambda m: m["counts"] == {"failed": 1, "review": 1},
                                 "complete supplier error and an unanswered generation", timeout=18)
            self.assertEqual([503, 504], [row["http_status"] for row in completed["items"]])
            self.assertEqual("generation rejected", completed["items"][0]["error"])
        finally:
            self.vendor.release.set()


class MediaDeadlines(MediaPrepaidFixture):
    gateway_overrides = {"GATEWAY_REQUEST_TIMEOUT": "6s", "GATEWAY_MEDIA_BATCH_POLL_INTERVAL": "400ms"}
    control_overrides = {"CONTROL_MEDIA_TIMEOUT_SCAN_INTERVAL": "200ms", "CONTROL_MEDIA_BATCH_QUEUE_TIMEOUT": "3s",
                         "CONTROL_MEDIA_IMAGE_EXECUTION_TIMEOUT": "17s", "CONTROL_MEDIA_VIDEO_EXECUTION_TIMEOUT": "5s"}

    controlled_gateways = True

    def configure_models(self):
        super().configure_models()
        call(self.control,"PUT",f"/admin/pricing/prepaid-media/bl-{IMAGE_MODEL}/dashscope-image-async",self.admin,
             {"maxOutputImages":2,"maxInputImages":0},expect=204)

    def create_team(self):
        key = super().create_team()
        call(self.control,"PUT","/admin/accounts/customer-concurrency-limits/"+str(uuid.uuid4()),self.admin,
             {"teamId":self.team,"scope":"api_key","target":self.key_id,"limit":1},expect=204)
        return key

    def sql(self, statement):
        return self.docker("exec", self.container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                           "-U", "postgres", "-d", "llm_gateway", "-c", statement)

    def image(self, label, prompt=None):
        row = {"custom_id": label, "url": OPENAI, "body": {"model": IMAGE_MODEL, "prompt": prompt or label}}
        job = call(self.b, "POST", BATCH, self.key, {"items": [row]}, headers={"Idempotency-Key": label}, expect=202)
        return BATCH + "/" + job["id"]

    def test_media_deadlines_and_duplicate_receipts(self):
        self.credit(100)
        video = {"model": VIDEO_MODEL, "parameters": {"duration": 3}, "input": {"prompt": "hold running task", "media": [
            {"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}}
        task = call(self.a, "POST", VIDEO, self.key, video)["output"]["task_id"]
        self.assertEqual("RUNNING", call(self.b, "GET", TASKS + "/" + task, self.key)["output"]["task_status"])
        request = uuid.UUID(self.sql("SELECT submission_request_id FROM async_task_resource WHERE kind='media'"))
        queued = self.image("must-expire-unsent")
        failed = wait_for(lambda: call(self.a, "GET", queued, self.key),lambda m: m["counts"] == {"failed": 1}, "original queue deadline")
        self.assertEqual(504, failed["items"][0]["http_status"])
        self.assertTrue("before dispatch" in failed["items"][0]["error"])
        self.assertEqual("0", self.sql(f"SELECT count(*) FROM billing_request WHERE hold_state<>'none' AND request_id='{failed['items'][0]['id']}'"))
        wait_for(lambda: self.sql(f"SELECT meter_status FROM async_task_resource WHERE submission_request_id='{request}'"),
                 lambda state: state == "review","running video moved to review", interval=.25)
        self.assertEqual("t|t|5",self.sql(f"""SELECT next_poll_at=TIMESTAMPTZ 'epoch',next_recovery_at=TIMESTAMPTZ 'epoch',
            extract(epoch FROM poll_deadline-to_timestamp(created_at_ms/1000.0))::int FROM async_task_resource WHERE submission_request_id='{request}'"""))
        self.assertEqual("review",self.sql(f"SELECT hold_state FROM billing_request WHERE request_id='{request}'"))
        self.wallet_state(100,30)
        self.assertEqual(1,sum(m=="POST" for m,*_ in self.vendor.calls))
        self.vendor.running.clear()
        self.assertEqual("SUCCEEDED",call(self.b,"GET",TASKS+"/"+task,self.key)["output"]["task_status"])
        self.wallet_state(92.37,0)
        receipt = wait_for(lambda: next((r for r in media_rows(self.root) if r.get("operation")=="query" and r.get("taskStatus")=="SUCCEEDED"),None),
                           bool,"late terminal video receipt")
        line = (json.dumps(receipt)+"\n").encode()
        for source in ("late-one","late-two"):
            path = f"/internal/observability/logs/protocol/{source}/billing/{hashlib.sha256(line).hexdigest()}"
            self.assertEqual((204,len(line)),transfer(self.control,"PUT",path,self.report_token,0,line))
        self.assertEqual("collected",self.sql(f"SELECT meter_status FROM async_task_resource WHERE submission_request_id='{request}'"))
        sales = f"SELECT amount FROM billing_wallet_entry WHERE kind='sale' AND request_id='{request}'"
        self.assertEqual([Decimal("-7.63")],[Decimal(v) for v in self.sql(sales).splitlines()])
        self.check_missing_image_result()
        self.check_slow_upload()
        self.check_async_image()
        self.check_reported_refusal()
        (self.root/"verified-media-deadlines.json").write_text(json.dumps({
            "lateVideoRequestId":str(request),"lateVideoDebit":"7.63","videoDebitCount":1,
            "unsentQueueRequestId":failed["items"][0]["id"],"unsentProviderCalls":0,
            "restartImageRequestId":self.recovered_item,"restartImageDebit":"2","restartImageDebitCount":1,
            "slowUploadHttpStatus":504,"providerGenerationCalls":sum(m=="POST" for m,*_ in self.vendor.calls)
        },indent=2),encoding="utf-8")

    def check_reported_refusal(self):
        self.sql("""ALTER TABLE media_batch_item ADD CONSTRAINT fixture_lost_reject
            CHECK(custom_id<>'lost-reject' OR error<>'generation rejected')""")
        path = self.image("lost-reject","batch backend failure")
        manifest = wait_for(lambda:call(self.b,"GET",path,self.key),lambda m:m["counts"]=={"failed":1},
                            "Protocol refusal restored by original request and attempt",timeout=20)
        row, = manifest["items"]
        self.assertEqual((503,"Provider returned HTTP 503"),(row["http_status"],row["error"]))
        self.assertEqual(4,sum(m=="POST" for m,*_ in self.vendor.calls))

    def check_async_image(self):
        body = {"model":IMAGE_MODEL,"input":{"messages":[{"role":"user","content":[{"text":"hold running task"}]}]}}
        task = call(self.b,"POST",ASYNC,self.key,body)["output"]["task_id"]
        selected = " FROM async_task_resource WHERE kind='media' AND submission_api='dashscope-image-async'"
        self.assertEqual("17",self.sql("SELECT extract(epoch FROM poll_deadline-to_timestamp(created_at_ms/1000.0))::int"+selected))
        wait_for(lambda:self.sql("SELECT meter_status"+selected),lambda v:v=="review","async image absolute timeout",timeout=24,interval=.5)
        self.vendor.running.clear()
        self.assertEqual("SUCCEEDED",call(self.a,"GET",TASKS+"/"+task,self.key)["output"]["task_status"])
        self.wallet_state(88.37,0)
        self.assertEqual("collected",self.sql("SELECT meter_status"+selected))
        self.assertEqual(3,sum(m=="POST" for m,*_ in self.vendor.calls))

    def check_missing_image_result(self):
        # Only this disposable database rejects the result write. The upstream and its usage reporter remain live.
        self.sql("ALTER TABLE media_batch_item ADD CONSTRAINT fixture_lost_result CHECK(custom_id<>'lost-write' OR state<>'succeeded')")
        path = self.image("lost-write")
        item = call(self.a,"GET",path,self.key)["items"][0]["id"]
        self.recovered_item = item
        saved = wait_for(lambda: next(self.root.rglob(f"{item}.*.json"),None),bool,"durable Gateway result")
        original = saved.read_bytes()
        wait_for(lambda: call(self.b,"GET",path,self.key),lambda m: m["counts"] == {"review":1},"unacknowledged image moved to review",timeout=24)
        self.assertEqual("review",self.sql(f"SELECT hold_state FROM billing_request WHERE request_id='{item}'"))
        alarm = call(self.control,"GET","/admin/alerts/overview",self.admin)
        self.assertTrue(any(str(item) in h["summary"] and h["ruleId"]=="rule-media-timeout" for h in alarm["history"]))
        label = saved.relative_to(self.root).parts[0]
        port,process,config = self.nodes[label]
        process.kill()
        process.wait(timeout=10)
        self.sql("ALTER TABLE media_batch_item DROP CONSTRAINT fixture_lost_result")
        survivor = self.b if port==self.a else self.a
        self.assertEqual({"review":1},call(survivor,"GET",path,self.key)["counts"])
        # Keep the killed pod's identity and recovery volume. Its old TCP port is no longer ours.
        restarted = start_node(self.stack, self.root, "gateway", label + "-restart", config)
        if port == self.a:
            self.a = restarted
        else:
            self.b = restarted
        wait_for_model_key(restarted, self.key, [IMAGE_MODEL, VIDEO_MODEL])
        detail = path+"/items/"+item
        recovered = wait_for(lambda: call(self.a,"GET",detail,self.key),lambda r:r["status"]=="succeeded","replayed original result")
        self.assertEqual(SIGNED,recovered["result"]["data"][0]["url"])
        wait_for(lambda:saved.exists(),lambda exists:not exists,"result ack removed the local copy")
        staged = saved.with_suffix(".test-tmp")
        staged.write_bytes(original)
        staged.replace(saved)
        wait_for(lambda:saved.exists(),lambda exists:not exists,"duplicate result acknowledged")
        self.wallet_state(90.37,0)
        self.assertEqual([Decimal("-2")],[Decimal(v) for v in self.sql(
            f"SELECT amount FROM billing_wallet_entry WHERE kind='sale' AND request_id='{item}'").splitlines()])
        self.assertEqual(2,sum(m=="POST" for m,*_ in self.vendor.calls))

    def check_slow_upload(self):
        conn = http.client.HTTPConnection(HOST,self.b,timeout=12)
        try:
            started = time.monotonic()
            conn.putrequest("POST",BATCH)
            for key,value in {"Authorization":"Bearer "+self.key,"Content-Type":"application/json","Content-Length":"200",
                              "Idempotency-Key":"partial-upload"}.items():
                conn.putheader(key,value)
            conn.endheaders()
            conn.send(b'{"items":[')
            time.sleep(3)
            conn.send(b' ')
            self.assertEqual(504,conn.getresponse().status)
            self.assertLess(time.monotonic()-started,8.5)
        finally:
            conn.close()
        self.assertEqual("0",self.sql("SELECT count(*) FROM media_batch WHERE idempotency_key='partial-upload'"))


if __name__ == "__main__":
    unittest.main()
