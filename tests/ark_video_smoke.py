"""Seedance task operations through real embedded/remote Gateways and a loopback Ark server."""
import http.client
import json
from decimal import Decimal
import secrets
import tempfile
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

from accounts_smoke import call, history_url, issue_model_key, postgres, wait_for_model_key
from bailian_media_smoke import DashScope, TASKS, VIDEO, VIDEO_MODEL, launch, media_rows, upstream
from chat_chain_smoke import HOST, service, service_directory
from local_mode_smoke import wait_for
from runtime_catalog_fixture import control_connection


NATIVE_PATH = "/api/v3/contents/generations/tasks"
PATH = "/gateway" + NATIVE_PATH
MODEL = "doubao-seedance-2-5-flash-261115"
ENDPOINT = "ark-" + MODEL
PROVIDER = "volcengine-ark-beijing"
SIGNED = "https://media.invalid/output.mp4?signature=private"
SECRET_PROMPT = "A lighthouse beyond the harbour; never put this prompt in billing."
METER = {"completion_tokens": 200000, "total_tokens": 200000, "tool_usage": {"web_search": 2}}


def prompt(text=SECRET_PROMPT, video=False):
    content = [{"type": "text", "text": text}]
    if video:
        content.append({"type": "video_url", "video_url": {"url": "https://input.invalid/clip.mp4"}, "role": "reference_video"})
    return {"model": MODEL, "content": content, "resolution": "720p", "tools": [{"type": "web_search"}]}


class Ark(DashScope):
    def wire(self):
        if (self.headers.get("Authorization") != "Bearer ark-video-fixture" or self.headers.get("Cookie")
                or self.headers.get("X-DashScope-Async") or self.headers.get("X-Gateway-Media-Submission")):
            raise AssertionError("unexpected headers sent to Ark")

    def do_POST(self):
        self.wire()
        body = self.body()
        if self.path != NATIVE_PATH or body["model"] != self.server.wire_model:
            return self.send({"error": {"code": "UnexpectedRoute"}}, 422)
        title = body["content"][0]["text"]
        native = "cgt-" + secrets.token_hex(12)
        self.server.tasks[native] = [title if title in ("queued", "failed", "running", "expired") else "succeeded", title]
        self.server.calls.append(("POST", native))
        if title == "unconfirmed":
            self.server.accepted.set()
            self.server.release.wait(20)
            self.close_connection = True
            return
        self.send({"id": native})

    def do_GET(self):
        self.wire()
        if urlsplit(self.path).path == NATIVE_PATH:
            query = parse_qs(urlsplit(self.path).query)
            assert query["filter.model"] == [self.server.wire_model] and query["page_num"] == ["1"]
            self.server.calls.append(("LIST", NATIVE_PATH))
            now = int(time.time())
            rows = [{"id": native, "created_at": now, "safety_identifier": "same-user"} for native in self.server.tasks]
            rows.append({"id": "second-job", "created_at": now, "safety_identifier": "same-user"})
            rows.append({"id": "stale-job", "created_at": now - 86400, "safety_identifier": "same-user"})
            return self.send({"total": len(rows), "items": rows})
        native = self.path.rsplit("/", 1)[-1]
        self.server.calls.append(("GET", native))
        if self.server.throttled:
            return self.send({"error": {"code": "Throttled"}}, 429)
        if self.path != NATIVE_PATH + "/" + native or native not in self.server.tasks:
            return self.send({"error": {"code": "TaskNotFound"}}, 404)
        status, title = self.server.tasks[native]
        result = {"id": native, "status": status, "model": MODEL}
        if status == "succeeded":
            result.update(usage={**METER, "private_extension": SECRET_PROMPT},
                          resolution="720p", service_tier="default", duration=5, tools=[{"type": "web_search"}])
            if not self.server.report_search:
                del result["tools"], result["usage"]["tool_usage"]
            if self.server.video_url is not None:
                result["content"] = {"video_url": self.server.video_url}
        elif status in ("failed", "expired"):
            result["error"] = {"code": "ContentRejected", "message": "native task failure"}
        if self.server.mismatch:
            result["id"] = "foreign-vendor-task"
        self.send(result)

    def do_DELETE(self):
        self.wire()
        native = self.path.rsplit("/", 1)[-1]
        self.server.calls.append(("DELETE", native))
        if native not in self.server.tasks:
            return self.send({"error": {"code": "TaskNotFound"}}, 404)
        status, title = self.server.tasks[native]
        if status == "running":
            return self.send({"error": {"code": "TaskRunning"}}, 409)
        if status == "queued" and not self.server.finish_during_delete:
            self.server.tasks[native][0] = "cancelled"
        else:
            del self.server.tasks[native]
            if self.server.fail_delete_after_removal:
                self.server.fail_delete_after_removal = False
                return self.send({"error": {"code": "LostDeleteConfirmation"}}, 503)
        self.send({})


@contextmanager
def ark():
    with ThreadingHTTPServer((HOST, 0), Ark) as server:
        server.tasks, server.calls = {}, []
        server.accepted, server.release = threading.Event(), threading.Event()
        server.wire_model = MODEL
        server.video_url = SIGNED
        server.report_search = True
        server.mismatch = server.finish_during_delete = server.throttled = False
        server.fail_delete_after_removal = False
        server.env = {"ARK_BASE_URL": f"http://{HOST}:{server.server_port}", "ARK_API_KEY": "ark-video-fixture"}
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


class SeedanceTasks(unittest.TestCase):
    def task_control(self, stack, root, models, wire_model=None):
        db, container, docker = stack.enter_context(postgres())
        admin, system = secrets.token_urlsafe(36), secrets.token_urlsafe(36)
        control = launch(stack, root, "control", "control", {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin,
                         "CONTROL_ACCOUNTS_SERVICE_TOKEN": system})
        if wire_model:
            call(control, "PUT", "/admin/catalog/endpoints/" + ENDPOINT, admin, {"providerEndpointId": wire_model}, expect=204)
        key = issue_model_key(control, admin, models, wait_for_gateway=False)

        def sql(statement):
            return docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                          "-d", "llm_gateway", "-c", statement).strip()

        return control_connection(control, system), key, sql

    def kill_during_creates(self, gateway, process, key, sql, seedance, bailian):
        with ThreadPoolExecutor(max_workers=2) as pool:
            ark_job = pool.submit(call, gateway, "POST", PATH, key, prompt("unconfirmed"))
            video = {"model": VIDEO_MODEL, "input": {"prompt": "lost after headers"}}
            bailian_job = pool.submit(call, gateway, "POST", VIDEO, key, video)
            try:
                self.assertTrue(seedance.accepted.wait(8))
                self.assertTrue(bailian.accepted.wait(8))
                wait_for(lambda: sql("SELECT count(*) FROM async_task_resource WHERE kind='media' "
                                     "AND task_status='pending_submission' AND submission_trace<>'{}'::jsonb"),
                         lambda count: count == "1", "provider ID saved before receiving the response body")
                process.kill()
                process.wait(timeout=8)
            finally:
                bailian.release.set()
                seedance.release.set()
            for pending in (ark_job, bailian_job):
                with self.assertRaises((OSError, http.client.HTTPException)):
                    pending.result(timeout=10)

    def test_lists_after_local_restart_without_binding_a_time_only_match(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            seedance = stack.enter_context(ark())
            bailian = stack.enter_context(upstream())
            models = [MODEL, VIDEO_MODEL]
            catalog, key, sql = self.task_control(stack, root, models)
            config = {**catalog, **seedance.env, **bailian.env, "GATEWAY_TASKS_RECOVERY_INTERVAL": "250ms"}
            first, second = root / "first", root / "second"
            first.mkdir()
            second.mkdir()
            with service("gateway", config, first, controlled_shutdown=True) as (gateway, process):
                wait_for_model_key(gateway, key, models)
                self.kill_during_creates(gateway, process, key, sql, seedance, bailian)
            # Advance only the recovery deadline in this disposable Control, keeping both real dispatch times.
            pending = "kind='media' AND task_status='pending_submission'"
            self.assertEqual(sql("SELECT count(*),bool_and(dispatch_started_at>timestamptz 'epoch' AND "
                                 "next_recovery_at>=dispatch_started_at+interval '5 minutes') "
                                 "FROM async_task_resource WHERE " + pending), "2|t")
            self.assertEqual(sql("UPDATE async_task_resource SET next_recovery_at=now() WHERE " + pending), "UPDATE 2")
            with service("gateway", config, second) as gateway:
                wait_for_model_key(gateway, key, models)
                found = wait_for(lambda: call(gateway, "GET", TASKS, key)["data"], bool, "original Bailian task after restart", timeout=80)
                self.assertEqual(len(found), 1)
                self.assertEqual(call(gateway, "GET", TASKS + "/" + found[0]["task_id"], key)["output"]["task_status"], "SUCCEEDED")
                wait_for(lambda: seedance.calls, lambda calls: ("LIST", NATIVE_PATH) in calls, "Ark ran a private provider list lookup")
                self.assertEqual(call(gateway, "GET", PATH, key), {"items": [], "total": 0})
                self.assertEqual(sum(method == "POST" for method, _ in seedance.calls), 1)
                self.assertEqual(sum(method == "POST" for method, _, _, _ in bailian.calls), 1)
                log = (second / "gateway.log").read_text(encoding="utf-8", errors="replace")
                self.assertTrue(any(ENDPOINT in line and "candidates=2" in line and "exactMatches=0" in line for line in log.splitlines()))

    def check_delete_replay(self, vendor, first, retry, task, key=None):
        vendor.fail_delete_after_removal = True
        path = PATH + "/" + task
        self.assertEqual(call(first, "DELETE", path, key, expect=503)["error"]["code"], "LostDeleteConfirmation")
        items = call(retry, "GET", PATH, key)["items"]
        self.assertTrue(next(item for item in items if item["id"] == task)["unavailable"])
        self.assertEqual(call(retry, "DELETE", path, key, expect=404)["error"]["code"], "TaskNotFound")
        self.assertNotIn(task, {item["id"] for item in call(first, "GET", PATH, key)["items"]})

    def exercise(self, mode):
        with ExitStack() as stack:
            root = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            vendor = stack.enter_context(ark())
            if mode == "remote":
                vendor.wire_model = "ep-seedance-local-fixture"
            catalog, key, _ = self.task_control(stack, root, [MODEL], vendor.wire_model if mode == "remote" else None)
            base = {**catalog, "ZOOWAY_LOG_DIR": str(root / "logs")}
            config = {**base, "GATEWAY_PROTOCOL_MODE": mode}
            if mode == "remote":
                port = launch(stack, root, "protocol", "protocol", {**vendor.env, **base,
                              "SPRING_JACKSON_SERIALIZATION_INDENT_OUTPUT": "true"})
                config["GATEWAY_PROTOCOL_BASE_URL"] = f"http://{HOST}:{port}"
            else:
                config.update(vendor.env)
            gw = launch(stack, root, "gateway", mode, config)
            wait_for_model_key(gw, key, [MODEL])
            headers = {"Content-Type": "application/json", "Cookie": "local=private", "Authorization": "Bearer " + key}
            call(gw, "POST", PATH, body=prompt(), expect=401)
            bad = prompt()
            bad["content"].append({"type": "image_url", "image_url": {"url": "asset://another-team-image"}})
            for payload in (bad, {**prompt(), "draft": True}, {**prompt(), "callback_url": "https://unscoped.invalid/events"},
                            {**prompt(), "service_tier": "flex"}, {**prompt(), "resolution": "1080p"}, {**prompt(), "duration": 31}):
                with self.subTest(mode=mode, payload=payload):
                    call(gw, "POST", PATH, key, body=payload, expect=400)
            self.assertFalse(vendor.calls)
            with closing(http.client.HTTPConnection(HOST, gw, timeout=12)) as client:
                client.request("POST", PATH, json.dumps(prompt(video=True)), headers)
                with client.getresponse() as response:
                    self.assertEqual(response.status, 200)
                    self.assertIsNone(response.getheader("X-Gateway-Media-Acceptance"))
                    task = json.load(response)["id"]
            native = next(iter(vendor.tasks))
            self.assertTrue(task.startswith("task_") and native != task)
            for method in ("GET", "DELETE"):
                call(gw, method, PATH + "/" + native, key, expect=404)
            self.assertEqual(vendor.calls, [("POST", native)])
            result = call(gw, "GET", PATH + "/" + task, key)
            self.assertEqual((result["id"], result["status"], result["content"]["video_url"]), (task, "succeeded", SIGNED))
            self.assertEqual(result["usage"]["completion_tokens"], 200000)
            for unusable in (None, "", "asset://provider-internal-video"):
                vendor.video_url = unusable
                self.assertEqual(call(gw, "GET", PATH + "/" + task, key, expect=502)["error"]["code"], "ServiceUnavailable")
            vendor.video_url = SIGNED
            vendor.mismatch = True
            self.assertNotIn(SIGNED, str(call(gw, "GET", PATH + "/" + task, key, expect=502)))
            vendor.mismatch = False
            queued = call(gw, "POST", PATH, key, body={**prompt("queued"), "duration": -1, "service_tier": "default"})["id"]
            self.assertEqual(call(gw, "GET", PATH + "?page_size=1&page_num=2", key)["items"][0]["id"], task)
            call(gw, "GET", PATH + "?filter.status=queued", key, expect=400)
            vendor.throttled = True
            call(gw, "GET", PATH, key, expect=502)
            vendor.throttled = False
            call(gw, "GET", "/gateway/api/v1/tasks/" + task, key, expect=404)
            self.assertEqual(call(gw, "GET", "/gateway/api/v1/tasks", key)["data"], [])
            self.assertEqual(call(gw, "DELETE", PATH + "/" + queued, key), {})
            self.assertEqual(call(gw, "GET", PATH + "/" + queued, key)["status"], "cancelled")
            self.assertEqual(call(gw, "DELETE", PATH + "/" + queued, key), {})
            call(gw, "GET", PATH + "/" + queued, key, expect=404)
            failed = call(gw, "POST", PATH, key, body=prompt("failed"))["id"]
            failure = call(gw, "GET", PATH + "/" + failed, key)
            self.assertEqual((failure["id"], failure["status"], failure["error"]["code"]), (failed, "failed", "ContentRejected"))
            running = call(gw, "POST", PATH, key, body=prompt("running"))["id"]
            self.assertEqual(call(gw, "DELETE", PATH + "/" + running, key, expect=409)["error"]["code"], "TaskRunning")
            self.check_delete_replay(vendor, gw, gw, task, key)
            call(gw, "GET", PATH + "/" + task, key, expect=404)
            rows = wait_for(lambda: media_rows(root / "logs"),
                            lambda rs: any(row.get("usage", {}) and row["usage"].get("completion_tokens") == 200000 for row in rs),
                            "Ark token evidence")
            terminal = next(row for row in rows if row["nativeTaskId"] == native and row["taskStatus"] == "SUCCEEDED")
            self.assertEqual(terminal["usage"], {**METER, "resolution": "720p", "service_tier": "default", "has_input_video": True})
            self.assertEqual((terminal["providerId"], terminal["outboundModel"], terminal["reportedModel"]), (PROVIDER, vendor.wire_model, MODEL))
            self.assertNotIn(SECRET_PROMPT, str(rows))
            self.assertNotIn("signature=private", str(rows))

    def test_embedded(self):
        self.exercise("embedded")

    def test_remote(self):
        self.exercise("remote")

    def test_managed_background_receipt_and_scoped_cancel_across_pods(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            vendor = stack.enter_context(ark())
            db, container, docker = stack.enter_context(postgres(retain_on_failure=root))
            admin, system = secrets.token_urlsafe(36), secrets.token_urlsafe(36)
            control = launch(stack, root, "control", "control", {**db, "CONTROL_ACCOUNTS_ENABLED": "true",
                             "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": system})

            def put(path, content=None):
                call(control, "PUT", path, admin, content, expect=204)

            def price(route, body):
                call(control, "POST", "/admin/pricing/" + route, admin, body, expect=201)
            # A relay can publish two asynchronous APIs on one endpoint. Each task keeps its submitting API.
            provider = "studio-relay"
            endpoint = "studio-video"
            put("/admin/catalog/providers/" + provider, {"name": "Studio relay", "baseUrl": vendor.env["ARK_BASE_URL"], "apiKeyEnv": "ARK_API_KEY"})
            put("/admin/catalog/endpoints/" + endpoint, {"providerId": provider, "modelId": MODEL, "protocols": ["ark-video", "dashscope-video"]})
            put("/admin/catalog/publications/" + MODEL, {"modelId": MODEL, "endpoints": [{"endpointId": endpoint}]})
            price("cards?id=video-card", {"currency": "CNY", "rates": {"native": {
                "videoOutputTokens.withVideo": "28", "videoOutputTokens.withoutVideo": "45", "searchCall": "0.1"}}})
            price("endpoints?id=" + endpoint + "&purpose=PURCHASE", {"cardId": "video-card"})
            price("endpoints?id=" + endpoint + "&purpose=SALE", {"mode": "COST_PLUS", "currency": "CNY", "multiplier": "1.5"})
            price("models?id=" + MODEL, {"rules": [{"id": "standard", "mode": "ENDPOINT_LIST"}]})

            def team(name):
                pw = secrets.token_urlsafe(30)
                user = call(control, "POST", "/admin/accounts/users", admin, {"login": name, "password": pw}, expect=201)["id"]
                owner = call(control, "POST", "/admin/accounts/teams", admin, {"name": name, "billingMode": "POSTPAID"}, expect=201)["id"]
                put(f"/admin/accounts/teams/{owner}/members/{user}")
                put(f"/admin/accounts/teams/{owner}/models", {"models": [MODEL]})
                session = call(control, "POST", "/portal/v1/api/account/login", body={"login": name, "password": pw})["sessionToken"]
                key = call(control, "POST", "/portal/v1/api/account/keys", session, {"teamId": owner, "name": "video-test"}, expect=201)["apiKey"]
                return owner, key

            owner, key = team("seedance-owner")
            _, other = team("seedance-other")
            catalog = control_connection(control, system)
            port = launch(stack, root, "protocol", "protocol", {**vendor.env, **catalog})
            env = {**catalog, "GATEWAY_ACCOUNTS_ENABLED": "true", "GATEWAY_ACCOUNTS_CONTROL_URL": f"http://{HOST}:{control}",
                   "CONTROL_ACCOUNTS_SERVICE_TOKEN": system, "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "500ms",
                   "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "30s", "GATEWAY_MEDIA_POLL_INTERVAL": "250ms"}
            a = launch(stack, root, "gateway", "embedded", {**env, **vendor.env, "GATEWAY_PROTOCOL_MODE": "embedded"})
            b = launch(stack, root, "gateway", "remote", {**env, "GATEWAY_PROTOCOL_MODE": "remote",
                       "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{port}"})
            for gateway in (a, b):
                wait_for_model_key(gateway, key, [MODEL])
            call(a, "POST", PATH, body=prompt(), expect=401)
            vendor.video_url = None
            vendor.report_search = False
            task = call(a, "POST", PATH, key, prompt(video=True))["id"]
            native = next(iter(vendor.tasks))
            evidence = history_url("/admin/billing/native-usage?endpointId=" + endpoint)
            def rows():
                return call(control, "GET", evidence, admin)
            def poll_again():
                # Make the minute lease due in the disposable DB. Control must still consider this task pending.
                count = docker("exec", container, "psql", "-U", "postgres", "-d", "llm_gateway", "-c",
                               "UPDATE async_task_resource SET next_poll_at=now() WHERE kind='media' AND meter_status='pending'")
                self.assertEqual(count, "UPDATE 1")
            # No public GET before this assertion. The second channel in Control must work with JSONL upload disabled.
            found = wait_for(rows, lambda rs: any(r["payload"].get("taskStatus") == "SUCCEEDED" for r in rs),
                             "durable Seedance worker receipt", timeout=35)
            self.assertEqual(len(found), 1)
            self.assertEqual((found[0]["purchase_status"], found[0]["purchase_amount"], found[0]["sale_amount"], found[0]["sale_status"]),
                             ("missing_usage", "-1", "-1", "unknown_delivery"))
            receipt = found[0]["payload"]
            self.assertEqual(receipt["providerId"], provider)
            self.assertEqual((receipt["teamId"], receipt["nativeTaskId"], receipt["usage"]["completion_tokens"]), (owner, native, 200000))
            self.assertTrue(receipt["webSearchRequested"])
            self.assertNotIn("tool_usage", receipt["usage"])
            self.assertTrue(receipt["usage"]["has_input_video"])
            self.assertIsNone(receipt.get("resultCount"))
            vendor.report_search = True
            poll_again()
            charged = wait_for(rows, lambda rs: any(Decimal(r["purchase_amount"]) >= 0 for r in rs), "late search usage")
            self.assertEqual([(r["billing_id"], Decimal(r["purchase_amount"]), Decimal(r["sale_amount"]), r["sale_status"]) for r in charged],
                             [(found[0]["billing_id"], Decimal("5.8"), -1, "unknown_delivery")])
            call(b, "GET", PATH + "/" + task, key, expect=502)
            vendor.video_url = SIGNED
            poll_again()
            delivered = wait_for(rows, lambda rs: any(Decimal(r["sale_amount"]) >= 0 for r in rs), "late video result")
            self.assertEqual([(r["billing_id"], r["payload"]["resultCount"], Decimal(r["purchase_amount"]), Decimal(r["sale_amount"])) for r in delivered],
                             [(found[0]["billing_id"], 1, Decimal("5.8"), Decimal("8.7"))])
            self.assertEqual(call(b, "GET", PATH, other), {"items": [], "total": 0})
            self.assertEqual([item["id"] for item in call(b, "GET", PATH, key)["items"]], [task])
            self.assertEqual(call(b, "GET", "/gateway/api/v1/tasks", key)["data"], [])
            call(b, "GET", "/gateway/api/v1/tasks?after=" + task, key, expect=404)
            before = len(vendor.calls)
            for method in ("GET", "DELETE"):
                call(b, method, PATH + "/" + task, other, expect=404)
                call(b, method, PATH + "/" + native, key, expect=404)
            self.assertEqual(len(vendor.calls), before)
            race = call(b, "POST", PATH, key, prompt("queued"))["id"]
            race_native = next(reversed(vendor.tasks))
            vendor.finish_during_delete = True
            call(a, "DELETE", PATH + "/" + race, key)
            lost = next(row for row in rows() if row["payload"].get("nativeTaskId") == race_native)
            self.assertEqual(lost["payload"]["taskStatus"], "UNKNOWN")
            self.assertFalse(lost["payload"]["usageFinal"])
            self.assertEqual("-1", lost["purchase_amount"])
            call(b, "GET", PATH + "/" + race, key, expect=404)
            put(f"/admin/accounts/teams/{owner}/models", {"models": []})
            wait_for(lambda: call(b, "GET", "/gateway/v1/models", key),
                     lambda page: all(row["id"] != MODEL for row in page["data"]), "model grant removal")
            call(b, "POST", PATH, key, prompt(), expect=403)
            self.assertEqual(call(b, "GET", PATH + "/" + task, key)["status"], "succeeded")
            self.check_delete_replay(vendor, b, a, task, key)
            call(a, "GET", PATH + "/" + task, key, expect=404)
            billed = [row for row in rows() if row["payload"].get("nativeTaskId") == native]
            self.assertEqual(len(billed), 1)
            self.assertEqual((billed[0]["payload"]["taskStatus"], Decimal(billed[0]["purchase_amount"]), Decimal(billed[0]["sale_amount"])),
                             ("SUCCEEDED", Decimal("5.8"), Decimal("8.7")))


if __name__ == "__main__":
    unittest.main()
