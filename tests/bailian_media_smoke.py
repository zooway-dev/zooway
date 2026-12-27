"""Real media Gateways and Protocol, with a loopback DashScope fixture and disposable PostgreSQL."""
import http.client
import json
import secrets
import threading
import time
import traceback
import unittest
import uuid
from contextlib import ExitStack, closing, contextmanager
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlencode, urlsplit

from accounts_smoke import call, history_url, issue_model_key, wait_for_catalog_revision, wait_for_model_key
from smoke_postgres import case_database
from chat_chain_smoke import HOST, ROOT, gateway_pair, jsonl_rows, service, start_node
from runtime_catalog_fixture import control_connection, factory_endpoints
from local_mode_smoke import wait_for


NATIVE_OPENAI = "/v1/images/generations"
OPENAI = "/gateway" + NATIVE_OPENAI
NATIVE_SYNC = "/api/v1/services/aigc/multimodal-generation/generation"
SYNC = "/gateway" + NATIVE_SYNC
NATIVE_ASYNC = "/api/v1/services/aigc/image-generation/generation"
ASYNC = "/gateway" + NATIVE_ASYNC
NATIVE_VIDEO = "/api/v1/services/aigc/video-generation/video-synthesis"
VIDEO = "/gateway" + NATIVE_VIDEO
NATIVE_TASKS = "/api/v1/tasks"
TASKS = "/gateway" + NATIVE_TASKS
VIDEO_MODEL = "wan3.0-video"
IMAGE_MODEL = "qwen-image-3.0-pro"
PRIVATE = "private-prompt-that-must-not-be-in-the-usage-log"
SIGNED = "https://assets.invalid/result.png?Signature=private-signature"
VIDEO_USAGE = {"video_count": 1, "duration": 7.63, "input_video_duration": 4.63, "output_video_duration": 3,
               "reference_type": "video", "size": "940*940", "fps": 24, "audio": True, "SR": "720"}
IMAGE_USAGE = {"output_image_count": 1, "input_image_count": 0, "output_image_type": "qima_output_1k", "output_width": 1024}


def image_usage(model):
    return {"image_count": 1, "width": 1024, "height": 1024} if model.startswith("qwen-image-2.1") else IMAGE_USAGE


def failed_video_create(gateway, prompt, expected_status, key=None):
    headers = {"Content-Type": "application/json"}
    if key:
        headers["Authorization"] = "Bearer " + key
    with closing(http.client.HTTPConnection(HOST, gateway, timeout=10)) as client:
        client.request("POST", VIDEO, json.dumps({"model": VIDEO_MODEL, "input": {"prompt": prompt}}), headers)
        with client.getresponse() as response:
            response.read()
            if response.status != expected_status:
                raise AssertionError(f"Expected HTTP {expected_status} for {prompt}, got {response.status}")
            return str(uuid.UUID(response.headers["X-Request-Id"]))


class DashScope(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        chunks = []
        while size := int(self.rfile.readline().split(b";")[0].strip(), 16):
            chunks.append(self.rfile.read(size))
            self.rfile.readline()
        self.rfile.readline()
        return json.loads(b"".join(chunks))

    def send(self, obj, code=200, request_id="vendor-request"):
        data = obj if isinstance(obj, bytes) else json.dumps(obj, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        if request_id is not None:
            self.send_header("x-request-id", request_id)
        self.send_header("X-Gateway-Media-Acceptance", "spoofed-by-provider")
        self.end_headers()
        self.wfile.write(data)

    def do_POST(self):
        body = self.body()
        self.server.calls.append((self.command, self.path, body, self.headers))
        assert self.headers["Authorization"] == "Bearer fixture-media"
        assert self.headers.get("X-Gateway-Media-Owner") is None and self.headers.get("Cookie") is None
        assert not any(self.headers.get(name) for name in ("X-Gateway-Media-Started-At", "X-Gateway-Media-Acceptance",
                                                           "X-Gateway-Media-Submission", "X-Gateway-Media-Prepaid-Limits"))
        if body.get("prompt") == "upstream failure":
            return self.send({"error": {"code": "Throttling", "message": "vendor detail"}}, 429)
        if body.get("prompt") == "batch backend failure":
            return self.send({"error": {"code": "ServiceUnavailable", "message": "generation rejected"}}, 503)
        if body.get("prompt") == "batch request timeout":
            self.server.release.wait(20)
            self.close_connection = True
            return
        if self.path == "/compatible-mode" + NATIVE_OPENAI:
            assert self.headers.get("X-DashScope-Async") is None
            image = {"b64_json": "aGVsbG8="} if body.get("response_format") == "b64_json" else {"url": SIGNED}
            if body["prompt"] == "hold image":
                self.server.image_accepted.set()
                self.server.release_image.wait(15)
                try:
                    return self.send({"request_id": "detached-image", "data": [image], "usage": {**IMAGE_USAGE, "output_height": None}})
                except (ConnectionResetError, BrokenPipeError):
                    return  # A lost-delegation test terminates Protocol after this POST reaches the supplier.
            if body["prompt"] == "invalid measurements":
                return self.send({"request_id": "invalid-count", "data": [image],
                                  "usage": {"output_image_count": -1, "input_image_count": PRIVATE, "output_width": 1024}})
            return self.send({"data": [image], "usage": image_usage(body["model"])})
        if self.path == NATIVE_SYNC:
            assert self.headers.get("X-DashScope-Async") is None
            return self.send({"output": {"choices": [{"message": {"content": [{"image": SIGNED}]}}]},
                              "usage": image_usage(body["model"]), "request_id": "provider-sync"})
        if self.path not in (NATIVE_ASYNC, NATIVE_VIDEO) or self.headers.get("X-DashScope-Async") != "enable":
            return self.send({"code": "InvalidInput"}, 400)
        prompt = body.get("input", {}).get("prompt")
        if self.path == NATIVE_ASYNC:
            for message in body.get("input", {}).get("messages", []):
                for part in message.get("content", []):
                    if part.get("text") == "hold running task":
                        prompt = "hold running task"
        if prompt == "throttle once" and sum((data or {}).get("input", {}).get("prompt") == prompt
                                              for _, _, data, _ in self.server.calls) == 1:
            return self.send({"code": "Throttling"}, 429)
        if prompt == "reject create":
            return self.send({"code": "Throttling"}, 429)
        if prompt in ("queue warming", "unrelated 504"):
            count = sum((data or {}).get("input", {}).get("prompt") == prompt for _, _, data, _ in self.server.calls)
            if count == 1 or prompt == "unrelated 504":
                detail = prompt + " " + self.headers["Authorization"] if prompt == "queue warming" else prompt
                return self.send({"error": {"message": detail}}, 504, request_id=None)
        native = (next(reversed(self.server.tasks)) if body.get("input", {}).get("prompt") == "duplicate task"
                  else "vendor-" + secrets.token_hex(8))
        self.server.tasks.setdefault(native, (self.path, body["model"]))
        if prompt == "hold running task":
            self.server.running.add(native)
        if prompt in ("drop connection", "wait past deadline"):
            if prompt == "wait past deadline":
                self.server.accepted.set()
                self.server.release.wait(12)
            self.close_connection = True
            return
        if prompt == "ambiguous service error":
            return self.send({"code": "ServiceUnavailable"}, 503, request_id=None)
        if prompt in ("lost create receipt", "lost after headers"):
            request_id = "create-" + secrets.token_hex(12)
            row = {"task_id": native, "request_id": request_id, "model_name": body["model"], "gmt_create": int(time.time() * 1000)}
            self.server.list_rows = [{**row, "task_id": "other-team", "request_id": "unrelated"},
                                     {**row, "task_id": "stale", "gmt_create": row["gmt_create"] - 3600000},
                                     {**row, "task_id": "wrong-model", "model_name": IMAGE_MODEL}, row]
            if prompt == "lost after headers":
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("x-request-id", request_id)
                self.send_header("Content-Length", "100")
                self.end_headers()
                self.server.accepted.set()
                self.server.release.wait(18)
                self.close_connection = True
                return
            # This provider got our POST but returned no job ID. Only the body has its request ID.
            return self.send({"output": {}, "request_id": request_id}, request_id=None)
        if body.get("input", {}).get("prompt") == "expired":
            self.server.expired.add(native)
        if body.get("input", {}).get("prompt") == "pause":
            self.server.accepted.set()
            self.server.release.wait(12)
        self.send({"output": {"task_id": native, "task_status": "PENDING"}, "request_id": "provider-create"})

    def do_GET(self):
        self.server.calls.append((self.command, self.path, None, self.headers))
        assert self.headers["Authorization"] == "Bearer fixture-media"
        if urlsplit(self.path).path == NATIVE_TASKS:
            query = parse_qs(urlsplit(self.path).query)
            for name in ("X-Request-Id", "X-Attempt-Id", "X-DashScope-Async", "Cookie"):
                assert self.headers.get(name) is None
            assert query["model_name"] == [VIDEO_MODEL]
            beijing = timezone(timedelta(hours=8))
            bounds = [datetime.strptime(query[k][0], "%Y%m%d%H%M%S").replace(tzinfo=beijing).timestamp()
                      for k in ("start_time", "end_time")]
            assert 0 <= bounds[1] - bounds[0] <= 421
            number = int(query["page_no"][0])
            rows = self.server.list_rows
            for row in rows:
                if row["task_id"] in self.server.tasks:
                    assert bounds[0] <= row["gmt_create"] / 1000 <= bounds[1] + 1
            return self.send({"data": rows[number-1:number], "page_no": number, "total_page": max(1, len(rows)),
                              "request_id": "id-of-list-request"})
        native = self.path.rsplit("/", 1)[-1]
        if native not in self.server.tasks or self.path != NATIVE_TASKS + "/" + native:
            return self.send({"code": "Forbidden"}, 403)
        if native in self.server.expired:
            return self.send({"output": {"task_id": native, "task_status": "UNKNOWN"}, "request_id": "provider-expired"})
        if native in self.server.running:
            return self.send({"output": {"task_id": native, "task_status": "RUNNING"}})
        if self.server.mismatch:
            return self.send({"output": {"task_id": "foreign-task", "task_status": "SUCCEEDED", "video_url": SIGNED}})
        if native in self.server.video_replies:
            return self.send(self.server.video_replies[native])
        path, model = self.server.tasks[native]
        if path == NATIVE_ASYNC:
            result, usage = {"choices": [{"message":{"content":[{"image":SIGNED}]}}]}, image_usage(model)
        else:
            result = {"video_url": SIGNED, "orig_prompt": PRIVATE}
            usage = {"duration":5,"input_seconds":0,"output_seconds":5,"total_seconds":5,"video_count":1,"image_count":0,"SR":"768"} if model.startswith("MiniMax/") else VIDEO_USAGE
        self.send({"request_id": "provider-query", "output": {"task_id": native, "task_status": "SUCCEEDED", **result},
                   "usage": {**usage, "extension": SIGNED}})


def reset_upstream(server):
    server.calls, server.tasks, server.mismatch, server.expired, server.list_rows, server.running = [], {}, False, set(), [], set()
    server.video_replies = {}
    server.accepted, server.release = threading.Event(), threading.Event()
    server.image_accepted, server.release_image = threading.Event(), threading.Event()


@contextmanager
def upstream():
    with ThreadingHTTPServer((HOST, 0), DashScope) as server:
        reset_upstream(server)
        server.env = {"BAILIAN_BASE_URL": f"http://{HOST}:{server.server_port}", "DASHSCOPE_API_KEY": "fixture-media"}
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.release.set()
            server.release_image.set()
            server.shutdown()
            thread.join()


def launch(stack, root, module, label, config, *, controlled_shutdown=False, port=None):
    folder = root / label
    folder.mkdir()
    return stack.enter_context(service(module, config, folder, controlled_shutdown=controlled_shutdown, port=port))

def media_rows(root):
    return [row for row in jsonl_rows(root, "billing") if row["event"] in ("native_delivery", "media_upstream_result")]


def instant(value):
    # datetime.fromisoformat only accepts fixed-width fractional seconds on Python 3.10.
    before, _, fraction = value.removesuffix("Z").partition(".")
    return datetime.fromisoformat(before + "." + (fraction + "000000")[:6] + "+00:00")

def submission(create):
    return {k: create[k] for k in ("api", "requestId", "attemptId", "gatewayStartedAt")} | {
        "attemptStartedAt": create["startedAt"], "hasInputVideo": create.get("hasInputVideo"), "webSearchRequested": None}


class MediaFixture(unittest.TestCase):
    @contextmanager
    def cluster(self):
        root = ROOT / "logs" / "bailian-media" / uuid.uuid4().hex[:12]
        root.mkdir(parents=True)
        print("Bailian media artifacts:", root, flush=True)
        try:
            with ExitStack() as stack:
                vendor = stack.enter_context(upstream())
                db, self.container, self.docker = stack.enter_context(case_database(self, root, disposable=True))
                admin, system = secrets.token_urlsafe(36), secrets.token_urlsafe(36)
                control = start_node(stack, root, "control", "control", {**db, "CONTROL_ACCOUNTS_ENABLED": "true",
                                     "CONTROL_ACCOUNTS_ADMIN_TOKEN": admin, "CONTROL_ACCOUNTS_SERVICE_TOKEN": system})
                yield stack, root, vendor, control, admin, system
        except BaseException:
            (root / "failure.txt").write_text(traceback.format_exc(), encoding="utf-8")
            raise

    def sql(self, statement):
        return self.docker("exec", self.container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                           "-d", "llm_gateway", "-c", statement)

    def age_retry(self, rid):
        sql = ("UPDATE async_task_resource SET next_recovery_at=now(),status_observed_at=now()-interval '301 seconds' "
               f"WHERE submission_request_id='{rid}' AND task_status='retry_pending'")
        self.assertEqual(self.sql(sql), "UPDATE 1")


class MediaEndpoints(MediaFixture):
    def test_local_retry_restores_body_and_obeys_changed_rule(self):
        with self.cluster() as (_, root, vendor, control, admin, system):
            key = issue_model_key(control, admin, [VIDEO_MODEL], wait_for_gateway=False)
            rules = [{"status": 429, "maxRetries": 2}, {"status": 504, "messageContains": "warming", "maxRetries": 1}]
            path = "/admin/catalog/task-retry-rules"
            call(control, "PUT", path, admin, rules, expect=204)
            config = {**control_connection(control, system), **vendor.env, "GATEWAY_TASKS_RECOVERY_INTERVAL": "250ms",
                      "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms"}
            with ExitStack() as first:
                gateway = start_node(first, root, "gateway", "first", config)
                wait_for_model_key(gateway, key, [VIDEO_MODEL])
                limited = failed_video_create(gateway, "reject create", 429, key)
                warming = failed_video_create(gateway, "queue warming", 504, key)
            for rid, prompt in ((limited, "reject create"), (warming, "queue warming")):
                # Control owns the submission journal. Verify the real five-minute gate before advancing it.
                row = self.sql(f"""SELECT json_build_array(task_status,convert_from(submission_body,'UTF8')::json,
                    next_recovery_at >= dispatch_started_at + interval '5 minutes')
                    FROM async_task_resource WHERE submission_request_id='{rid}'""")
                status, saved, grace = json.loads(row)
                self.assertEqual(status, "retry_pending")
                self.assertEqual(saved, {"model": VIDEO_MODEL, "input": {"prompt": prompt}})
                self.assertTrue(grace)
                self.age_retry(rid)
            call(control, "PUT", path, admin, [rules[1]], expect=204)
            with ExitStack() as second:
                start_node(second, root, "gateway", "second", config)
                for rid, status, retries in ((limited, "rejected", 0), (warming, "accepted", 1)):
                    # The task may have advanced to succeeded. Its individual attempt keeps the acceptance result.
                    attempts = wait_for(lambda: call(control, "GET", f"/admin/billing/tasks/{rid}/attempts", admin),
                                        lambda rows: rows and rows[-1]["outcome"] == status,
                                        "retry disposition after Gateway restart")
                    self.assertEqual((attempts[-1]["outcome"], attempts[-1]["retry_number"]), (status, retries))
                    self.assertEqual(len(attempts), retries + 1)
                    self.assertEqual(self.sql("SELECT submission_retries,octet_length(submission_body) "
                                             f"FROM async_task_resource WHERE submission_request_id='{rid}'"), f"{retries}|0")
            creates = [data for method, path, data, _ in vendor.calls if method == "POST" and path == NATIVE_VIDEO]
            self.assertEqual([row["input"]["prompt"] for row in creates], ["reject create", "queue warming", "queue warming"])
            self.assertEqual(creates[1], creates[2])

    def test_remote_gateway_waits_for_detached_create_at_shutdown(self):
        self.detached_shutdown(release_during_grace=True)

    def test_remote_gateway_records_unknown_at_end_of_grace(self):
        self.detached_shutdown(release_during_grace=False)

    def detached_shutdown(self, release_during_grace):
        with self.cluster() as (stack, root, vendor, control, admin, system):
            key = issue_model_key(control, admin, [VIDEO_MODEL], wait_for_gateway=False)
            catalog = control_connection(control, system)
            protocol = start_node(stack, root, "protocol", "protocol", {**catalog, **vendor.env})
            config = {**catalog, "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}",
                      "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms",
                      "LOGGING_LEVEL_ORG_ZOOWAY_GATEWAY_OBSERVABILITY": "DEBUG",
                      "SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE": "12s" if release_during_grace else "1s"}
            gateway, process = start_node(stack, root, "gateway", "gateway", config, controlled_shutdown=True)
            wait_for_model_key(gateway, key, [VIDEO_MODEL])
            with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as client:
                prompt = "pause" if release_during_grace else "wait past deadline"
                client.request("POST", VIDEO, json.dumps({"model": VIDEO_MODEL, "input": {"prompt": prompt}}),
                               {"Content-Type": "application/json", "Authorization": "Bearer " + key})
                self.assertTrue(vendor.accepted.wait(8))
            def log():
                return (root / "gateway" / "gateway.log").read_text(encoding="utf-8", errors="replace")
            wait_for(log, lambda text: "gateway_request_finished api=dashscope-video signal=cancel" in text,
                     "client disconnect before Gateway shutdown")
            rid, = self.sql("""SELECT submission_request_id FROM async_task_resource WHERE kind='media'
                               AND task_status='pending_submission' AND octet_length(submission_body)>0""").splitlines()
            process.stdin.close()
            try:
                wait_for(log, lambda text: "gateway_draining" in text, "Gateway entering graceful shutdown")
                if release_during_grace:
                    vendor.release.set()
                self.assertEqual(process.wait(timeout=15), 0)
            finally:
                vendor.release.set()
            outcome, size = self.sql(f"""SELECT task_status,octet_length(submission_body) FROM async_task_resource
                                         WHERE submission_request_id='{rid}'""").split("|")
            self.assertEqual(outcome, "accepted" if release_during_grace else "acceptance_unknown")
            self.assertEqual(size, "0")
            self.assertEqual(sum(method == "POST" for method, _, _, _ in vendor.calls), 1)
            if release_during_grace:
                team, task = self.sql(f"SELECT team_id,id FROM async_task_resource WHERE submission_request_id='{rid}'").split("|")
                receipt = call(control, "GET", f"/internal/accounts/teams/{team}/batch-resources/media/{task}", system)
                self.assertIn(receipt["upstreamId"], vendor.tasks)
                self.assertEqual(receipt["mediaSubmission"]["requestId"], rid)
            else:
                self.assertIn("gateway_forcing_shutdown", log())
                row, = call(control, "GET", f"/admin/billing/tasks/{rid}/attempts", admin)
                self.assertEqual(row["outcome"], "acceptance_unknown")

    def test_read_deadline_records_unknown_without_recovery_worker(self):
        with self.cluster() as (stack, root, vendor, control, admin, system):
            key = issue_model_key(control, admin, [VIDEO_MODEL], wait_for_gateway=False)
            call(control, "PUT", "/admin/catalog/task-retry-rules", admin, [{"status": 504, "maxRetries": 2}], expect=204)
            config = {**control_connection(control, system), **vendor.env, "GATEWAY_REQUEST_TIMEOUT": "2s",
                      "GATEWAY_TASKS_RECOVERY_INTERVAL": "1h", "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms"}
            gateway = start_node(stack, root, "gateway", "gateway", config)
            wait_for_model_key(gateway, key, [VIDEO_MODEL])
            try:
                rid = failed_video_create(gateway, "wait past deadline", 504, key)
                row, = wait_for(lambda: call(control, "GET", f"/admin/billing/tasks/{rid}/attempts", admin),
                                lambda rows: rows and rows[0]["outcome"] == "acceptance_unknown",
                                "recording the original timeout", timeout=5)
                self.assertEqual((row["outcome"], row["provider_status"]), ("acceptance_unknown", -1))
                self.assertEqual(self.sql("SELECT task_status,octet_length(submission_body) FROM async_task_resource "
                                         f"WHERE submission_request_id='{rid}'"), "acceptance_unknown|0")
                self.assertEqual([(method, path) for method, path, _, _ in vendor.calls], [("POST", NATIVE_VIDEO)])
            finally:
                vendor.release.set()

    def exercise(self, mode):
        with self.cluster() as (stack, root, vendor, control, admin, system):
            entries = [(model["id"], ep.get("upstreamModel", model["id"]), ep["protocols"]) for model, ep in factory_endpoints("bailian-beijing")
                       if ep["profile"] in ("qwen-image", "dashscope-video")]
            self.assertGreaterEqual(len(entries), 12)
            models = [model for model, _, _ in entries]
            key = issue_model_key(control, admin, models, wait_for_gateway=False)
            base = {**control_connection(control, system), "ZOOWAY_LOG_DIR": str(root / "logs")}
            env = {**base, "GATEWAY_PROTOCOL_MODE": mode, "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms"}
            if mode == "remote":
                port = start_node(stack, root, "protocol", "protocol", {**vendor.env, **base})
                env["GATEWAY_PROTOCOL_BASE_URL"] = f"http://{HOST}:{port}"
            else:
                env.update(vendor.env)
            gateway = start_node(stack, root, "gateway", "gateway", env)
            wait_for_model_key(gateway, key, models)
            headers = {"Content-Type": "application/json", "Authorization": "Bearer " + key}
            for model, wire_model, apis in entries:
                for api in apis:
                    path = {"openai-images": OPENAI, "dashscope-image-sync": SYNC, "dashscope-image-async": ASYNC, "dashscope-video": VIDEO}[api]
                    body = {"model": model}
                    if api == "openai-images":
                        body.update(prompt=PRIVATE, image="data:image/png;base64,AA==",
                                    response_format="b64_json" if model.startswith("qwen-image-3.0") else "url")
                    elif api == "dashscope-video":
                        body.update(input={"prompt": PRIVATE}, parameters={"duration": 5})
                        if model.startswith("wan2.7-r2v"):
                            body["input"]["media"] = [{"type":"reference_image", "url":"https://assets.invalid/scene.jpg"}]
                        if model.startswith("kling/"):
                            body["parameters"].update(mode="std", aspect_ratio="16:9")
                    else:
                        body.update(input={"messages": [{"role": "user", "content": [{"text": PRIVATE}]}]})
                    reply = call(gateway, "POST", path, key, body=body, headers={"Cookie": "test=private", "X-Gateway-Media-Owner": "spoofed",
                                 "X-Gateway-Media-Started-At": "1990-01-01T00:00:00Z", "X-Gateway-Media-Submission": "spoofed-by-client"})
                    self.assertEqual(vendor.calls[-1][2]["model"], wire_model)
                    if api == "openai-images":
                        self.assertEqual(reply["data"][0], {"b64_json":"aGVsbG8="} if body["response_format"] == "b64_json" else {"url":SIGNED})
                        self.assertEqual(reply["usage"], image_usage(model))
                    elif api == "dashscope-image-sync":
                        self.assertEqual(reply["output"]["choices"][0]["message"]["content"][0]["image"], SIGNED)
                    else:
                        task = reply["output"]["task_id"]
                        self.assertTrue(task.startswith("task_") and len(task) == 69 and all(c in "0123456789abcdef" for c in task[5:]))
                        output = call(gateway, "GET", f"{TASKS}/{task}", key)
                        self.assertEqual(output["output"]["task_id"], task)
                        if path == ASYNC:
                            self.assertEqual(output["output"]["choices"][0]["message"]["content"][0]["image"], SIGNED)
                        else:
                            self.assertEqual(output["output"]["video_url"], SIGNED)
                        self.assertEqual(vendor.calls[-1][1].split("/")[-1], list(vendor.tasks)[-1])
            before = len(vendor.calls)
            call(gateway, "GET", TASKS + "/" + next(iter(vendor.tasks)), key, expect=404)
            call(gateway, "POST", VIDEO, key, body={"model": IMAGE_MODEL, "input": {"prompt": "test"}}, expect=404)
            call(gateway, "POST", OPENAI, key, body={"model": IMAGE_MODEL, "prompt": "text", "image": "oss://shared-account/private"}, expect=400)
            call(gateway, "POST", SYNC, key, body={"model": IMAGE_MODEL, "input": {"messages": [{"role": "user", "content": [{"text": "test"}]}]}},
                 headers={"X-DashScope-Async": "enable"}, expect=400)
            self.assertEqual(len(vendor.calls), before)
            last = call(gateway, "GET", TASKS + "?page_size=1", key)
            self.assertTrue(last["has_more"])
            task = last["data"][0]["task_id"]
            self.assertNotEqual(task, call(gateway, "GET", TASKS + "?after=" + task + "&page_size=1", key)["data"][0]["task_id"])
            vendor.mismatch = True
            self.assertNotIn(SIGNED, str(call(gateway, "GET", TASKS + "/" + task, key, expect=502)))
            vendor.mismatch = False
            with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as connection:
                connection.request("POST", VIDEO, json.dumps({"model": VIDEO_MODEL, "input": {"prompt": "pause"}}), headers)
                self.assertTrue(vendor.accepted.wait(8))
            vendor.release.set()
            recovered = wait_for(lambda: call(gateway, "GET", TASKS + "?page_size=1", key),
                                 lambda page: page["data"][0]["task_id"] != task, "detached task became visible")
            found = call(gateway, "GET", TASKS + "/" + recovered["data"][0]["task_id"], key)
            self.assertEqual(found["output"]["task_status"], "SUCCEEDED")
            self.assertEqual(sum((body or {}).get("input", {}).get("prompt") == "pause" for _, _, body, _ in vendor.calls), 1)
            rows = wait_for(lambda: jsonl_rows(root / "logs", "billing"),
                            lambda items: any(e.get("event") == "media_upstream_result" and e.get("usage") == VIDEO_USAGE for e in items),
                            "non-token video result in Protocol billing log")
            evidence = [e for e in rows if e.get("event") == "media_upstream_result"]
            self.assertTrue(any(e["api"] == "openai-images" and e["providerRequestId"] == "vendor-request" for e in evidence))
            self.assertTrue(all(e["requestId"] and e["attemptId"] for e in evidence))
            self.assertNotIn(PRIVATE, str(evidence))
            self.assertNotIn("private-signature", str(evidence))
            self.verify_delivery(root, gateway, vendor, headers)
            native = next(reversed(vendor.tasks))
            original = next(e for e in evidence if e.get("nativeTaskId") == native and e["operation"] == "create")
            binding = f"/internal/accounts/teams/{original['teamId']}/batch-resources/media/{found['output']['task_id']}"
            bound = call(control, "GET", binding, system)
            self.assertEqual(bound["upstreamId"], native)
            self.assertEqual(bound["mediaSubmission"], submission(original))
            self.assertLessEqual(instant(original["gatewayStartedAt"]), instant(original["startedAt"]))
            self.assertGreater(instant(original["gatewayStartedAt"]).year, 2000)
            call(gateway, "POST", VIDEO, key, body={"model": VIDEO_MODEL, "input": {"prompt": "duplicate task"}}, expect=502)
            self.assertEqual(call(control, "GET", binding, system), bound)
            # A real Control records the 429 cooldown. Keep the intentional rejection after the image delivery checks.
            self.assertEqual(call(gateway, "POST", OPENAI, key, body={"model": IMAGE_MODEL, "prompt": "upstream failure"}, expect=429)["error"]["code"], "Throttling")

    def verify_delivery(self, root, gateway, vendor, headers):
        known = {row["requestId"] for row in media_rows(root)}
        with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as connection:
            connection.request("POST", OPENAI, json.dumps({"model": IMAGE_MODEL, "prompt": "hold image"}), headers)
            self.assertTrue(vendor.image_accepted.wait(8))
        # Observe the actual public cancellation before allowing the same paid supplier request to finish.
        rows = wait_for(lambda: media_rows(root), lambda rs: any(r["event"] == "native_delivery" and r["requestId"] not in known for r in rs),
                        "public HTTP cancellation before image completion")
        detached = next(r for r in rows if r["event"] == "native_delivery" and r["requestId"] not in known)
        self.assertEqual(detached["delivery"], "undelivered")
        vendor.release_image.set()
        rows = wait_for(lambda: media_rows(root), lambda rs: any(r.get("providerRequestId") == "detached-image" for r in rs),
                        "same supplier image attempt finished after public cancellation")
        paid = next(r for r in rows if r.get("providerRequestId") == "detached-image")
        self.assertEqual(paid["usage"], IMAGE_USAGE)
        self.assertEqual([detached[k] for k in ("requestId", "attemptId", "endpointId", "publicModel", "api")],
                         [paid[k] for k in ("requestId", "attemptId", "endpointId", "publicModel", "api")])
        self.assertEqual(paid["gatewayStartedAt"], detached["startedAt"])
        self.assertEqual(sum(r["event"] == "native_delivery" and r["requestId"] == detached["requestId"] for r in rows), 1)
        self.assertEqual(sum((body or {}).get("prompt") == "hold image" for _, _, body, _ in vendor.calls), 1)
        with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as connection:
            connection.request("POST", OPENAI, json.dumps({"model": IMAGE_MODEL, "prompt": "invalid measurements"}), headers)
            with connection.getresponse() as reply:
                request_id = reply.headers["X-Request-Id"]
                self.assertIsNone(reply.headers["X-Gateway-Media-Acceptance"])
                self.assertEqual(json.loads(reply.read())["usage"]["input_image_count"], PRIVATE)
        joined = wait_for(lambda: [r for r in media_rows(root) if r["requestId"] == request_id],
                          lambda rs: len(rs) == 2, "completed HTTP write and supplier evidence")
        outcome = next(r for r in joined if r["event"] == "native_delivery")
        invalid = next(r for r in joined if r["event"] == "media_upstream_result")
        self.assertEqual((outcome["httpStatus"], outcome["delivery"], outcome["attemptId"]), (200, "delivered", invalid["attemptId"]))
        self.assertEqual(invalid["usage"], {"_invalidMetering": True, "output_width": 1024})

    def test_embedded(self):
        self.exercise("embedded")

    def test_remote(self):
        self.exercise("remote")


class ManagedMedia(MediaFixture):
    def test_retired_video_still_completes_while_a_slow_image_batch_leaves_catalog_refresh_free(self):
        with self.cluster() as (stack, root, vendor, control, admin, system):
            key = issue_model_key(control, admin, [VIDEO_MODEL, IMAGE_MODEL], wait_for_gateway=False)
            config = {**control_connection(control, system), **vendor.env, "GATEWAY_PROTOCOL_MODE": "embedded",
                      "GATEWAY_ACCOUNTS_CONTROL_URL": f"http://{HOST}:{control}", "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "300ms",
                      "GATEWAY_MEDIA_BATCH_POLL_INTERVAL": "150ms"}
            gateway = start_node(stack, root, "gateway", "first", config)
            wait_for_model_key(gateway, key)
            self.wait_for_catalog(gateway, key, {VIDEO_MODEL, IMAGE_MODEL})
            body = {"model": VIDEO_MODEL, "input": {"prompt": "hold running task"}}
            handle = call(gateway, "POST", VIDEO, key, body)["output"]["task_id"]
            self.assertEqual("RUNNING", call(gateway, "GET", TASKS + "/" + handle, key)["output"]["task_status"])
            endpoint = "/admin/catalog/endpoints/bl-" + VIDEO_MODEL
            identity = {"modelId": VIDEO_MODEL, "providerId": "bailian-beijing"}
            call(control, "PUT", endpoint, admin, {**identity, "protocols": ["openai-chat"], "enabled": False}, expect=409)
            item = {"custom_id": "img", "url": OPENAI, "body": {"model": IMAGE_MODEL, "prompt": "hold image"}}
            call(gateway, "POST", "/gateway/v1/media/batches", key, {"items": [item]},
                 headers={"Idempotency-Key": str(uuid.uuid4())}, expect=202)
            self.assertTrue(vendor.image_accepted.wait(6))
            try:
                call(control, "PUT", endpoint, admin, {**identity, "protocols": ["dashscope-video"], "enabled": False}, expect=204)
                call(control, "PUT", endpoint, admin, {**identity, "protocols": ["openai-chat"], "enabled": False}, expect=204)
                state = lambda: call(control, "GET", endpoint, admin)
                wait_for(state, lambda row: row["validationStatus"] == "passed", "offline candidate checked during image generation", timeout=5)
                wait_for_catalog_revision(control, system, root / "first" / "gateway.log", timeout=5)
                self.assertFalse(vendor.release_image.is_set())
            finally:
                vendor.release_image.set()
            # A fresh JVM can recover the original task protocol from Control after the edit.
            second = start_node(stack, root, "gateway", "second", config)
            wait_for_model_key(second, key)
            vendor.running.clear()
            self.assertEqual("SUCCEEDED", call(second, "GET", TASKS + "/" + handle, key)["output"]["task_status"])

    def wait_for_catalog(self, gateway, key, required=None):
        required = {IMAGE_MODEL} if required is None else required
        def models():
            with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as client:
                client.request("GET", "/gateway/v1/models", headers={"Authorization": "Bearer " + key})
                with client.getresponse() as response:
                    body = response.read()
                    if response.status == 503:
                        return []
                    self.assertEqual(response.status, 200)
                    return [row["id"] for row in json.loads(body)["data"]]
        wait_for(models, required.issubset, "team authorization and model catalog ready")

    def test_team_ownership_two_pods_and_durable_usage_without_polling(self):
        with self.cluster() as (stack, root, vendor, control, admin, system):
            def put(path, body=None):
                call(control, "PUT", path, admin, body, expect=204)
            def team(label):
                password = secrets.token_urlsafe(30)
                user = call(control, "POST", "/admin/accounts/users", admin, {"login":label, "password":password}, expect=201)["id"]
                team_id = call(control, "POST", "/admin/accounts/teams", admin, {"name": label, "billingMode": "POSTPAID"}, expect=201)["id"]
                put(f"/admin/accounts/teams/{team_id}/members/{user}")
                put(f"/admin/accounts/teams/{team_id}/models", {"models":[VIDEO_MODEL, IMAGE_MODEL]})
                session = call(control, "POST", "/portal/v1/api/account/login", body={"login":label, "password":password})["sessionToken"]
                key = call(control, "POST", "/portal/v1/api/account/keys", session, {"teamId":team_id, "name":"test"}, expect=201)["apiKey"]
                return team_id, session, key
            endpoint = "bl-" + VIDEO_MODEL
            image_endpoint = "bl-" + IMAGE_MODEL
            catalog_endpoint = "/admin/catalog/endpoints/" + endpoint
            identity = {"modelId":VIDEO_MODEL,"providerId":"bailian-beijing", "profile":"dashscope-video"}
            call(control, "PUT", catalog_endpoint, admin, {**identity, "protocols":["openai-chat"]}, expect=409)
            put(catalog_endpoint, {**identity, "protocols":["dashscope-video"], "enabled":False})
            put(catalog_endpoint, {**identity, "protocols":["openai-chat"]})
            owner, session, key = team("media-owner")
            _, _, other = team("media-other")
            catalog = control_connection(control, system)
            config = {**catalog, "GATEWAY_ACCOUNTS_ENABLED":"true", "GATEWAY_ACCOUNTS_CONTROL_URL":f"http://{HOST}:{control}",
                      "CONTROL_ACCOUNTS_SERVICE_TOKEN":system, "GATEWAY_ACCOUNTS_REFRESH_INTERVAL":"150ms",
                      "GATEWAY_ACCOUNTS_SNAPSHOT_TTL":"10s", "GATEWAY_MEDIA_POLL_INTERVAL":"250ms",
                      "GATEWAY_TASKS_RECOVERY_INTERVAL":"250ms"}
            a, b, _ = stack.enter_context(gateway_pair(
                root, {**vendor.env, **catalog}, {**config, **vendor.env, "GATEWAY_PROTOCOL_MODE": "embedded"}, config))
            def synced():
                wait_for_catalog_revision(control, system, root / "protocol" / "protocol.log",
                                          root / "embedded" / "gateway.log", root / "remote" / "gateway.log")
            body = {"model":VIDEO_MODEL, "input":{"prompt":PRIVATE}}
            call(a, "POST", VIDEO, body=body, expect=401)
            self.wait_for_catalog(a, key)
            call(a, "POST", VIDEO, key, body, expect=404)
            self.assertEqual(vendor.calls, [])
            put(catalog_endpoint, {**identity, "protocols":["openai-chat"], "enabled":False})
            put(catalog_endpoint, {**identity, "protocols":["dashscope-video"], "enabled":True})
            wait_for(lambda: call(control, "GET", catalog_endpoint, admin), lambda ep: ep["validationStatus"] == "passed",
                     "Protocol validated the re-enabled video endpoint")
            synced()
            for gateway in (a, b):
                self.wait_for_catalog(gateway, key, {IMAGE_MODEL, VIDEO_MODEL})
            task = call(a, "POST", VIDEO, key, body)["output"]["task_id"]
            binding = call(control, "GET", f"/internal/accounts/teams/{owner}/batch-resources/media/{task}", system)
            original = next(r for r in media_rows(root) if r.get("nativeTaskId") == binding["upstreamId"] and r["operation"] == "create")
            self.assertEqual(binding["mediaSubmission"], submission(original))
            call(b, "POST", OPENAI, key, {"model": IMAGE_MODEL, "prompt": PRIVATE})
            events = wait_for(lambda: media_rows(root), lambda rs: any(r["event"] == "native_delivery" for r in rs),
                              "managed image result delivered")
            delivered = next(r for r in events if r["event"] == "native_delivery")
            self.assertEqual((delivered["teamId"], delivered["endpointId"], delivered["delivery"]), (owner, image_endpoint, "delivered"))
            self.assertEqual(call(b, "GET", TASKS, other)["data"], [])
            call(b, "GET", TASKS + "/" + task, other, expect=404)
            call(b, "GET", TASKS + "/" + next(iter(vendor.tasks)), key, expect=404)
            # No client polls the task before billing is durably observed in the isolated Control DB.
            path = history_url("/admin/billing/native-usage?endpointId=" + endpoint)
            rows = wait_for(lambda: call(control, "GET", path, admin),
                            lambda rs: any(r["status"] == "missing_price" for r in rs), "background media receipt", timeout=35)
            self.assertEqual(len(rows), 1)
            self.assertEqual(rows[0]["payload"]["teamId"], owner)
            # The billing API serializes all second-based fields, including whole seconds, as decimals.
            seconds = ("duration", "input_video_duration", "output_video_duration")
            self.assertEqual(rows[0]["payload"]["usage"], {**VIDEO_USAGE, **{k: str(VIDEO_USAGE[k]) for k in seconds}})
            self.assertNotIn("private-signature", str(rows))
            self.assertNotIn(PRIVATE, str(rows))
            ack = "/internal/accounts/media-meter/" + task + "/complete"
            receipt = {**rows[0]["payload"], "usage": VIDEO_USAGE}
            call(control, "POST", ack, system, receipt, expect=204)
            self.assertEqual(len(call(control, "GET", path, admin)), 1)
            call(control, "POST", ack, system, {**receipt, "nativeTaskId": "unrelated-task"}, expect=404)
            call(a, "POST", VIDEO, key, {"model":VIDEO_MODEL, "input":{"prompt":"expired"}})
            rows = wait_for(lambda: call(control, "GET", path, admin),
                            lambda rs: any(r["payload"]["taskStatus"] == "UNKNOWN" for r in rs), "unavailable vendor usage", timeout=35)
            expired = next(row for row in rows if row["payload"]["taskStatus"] == "UNKNOWN")
            self.assertIn(expired["status"], ("awaiting_usage", "missing_usage"))
            self.assertFalse(expired["payload"]["usageFinal"])
            self.assertIsNone(expired["payload"]["usage"])
            def make_due():
                sql = "UPDATE async_task_resource SET next_recovery_at=now() WHERE kind='media' AND task_status='pending_submission'"
                self.assertEqual(self.sql(sql), "UPDATE 1")
            self.verify_priced_detached_video(control, admin, b, vendor, endpoint, owner, session, key, make_due)
            self.verify_list_recovery(control, admin, b, key, other, owner, system, endpoint, vendor)
            self.verify_live_failures(a, b, control, admin, key, vendor, synced)
            put(f"/admin/accounts/teams/{owner}/models", {"models":[]})
            wait_for(lambda: call(b, "GET", "/gateway/v1/models", key)["data"],
                     lambda models: all(model["id"] != VIDEO_MODEL for model in models), "video authorization revoked")
            call(b, "POST", VIDEO, key, body, expect=403)
            self.assertEqual(call(b, "GET", TASKS + "/" + task, key)["output"]["task_id"], task)
            self.assertIn(task, [row["task_id"] for row in call(a, "GET", TASKS, key)["data"]])
            self.assertEqual(sum(method == "POST" and path == NATIVE_VIDEO for method, path, _, _ in vendor.calls), 13)

    def verify_live_failures(self, embedded, remote, control, admin, key, vendor, synced):
        def lookups():
            return sum(urlsplit(path).path == NATIVE_TASKS for _, path, _, _ in vendor.calls)
        before = lookups()
        cases = ((embedded, "drop connection", 502, "acceptance_unknown"),
                 (remote, "ambiguous service error", 503, "acceptance_unknown"),
                 (remote, "reject create", 429, "retry_pending"))
        for gateway, prompt, status, outcome in cases:
            rid = failed_video_create(gateway, prompt, status, key)
            rows = call(control, "GET", history_url("/admin/billing/tasks?status=" + outcome), admin)
            self.assertIn(rid, [row["submission_request_id"] for row in rows])
            sql = f"SELECT next_recovery_at=TIMESTAMPTZ 'epoch' FROM async_task_resource WHERE submission_request_id='{rid}'"
            self.assertEqual(self.sql(sql), "f" if outcome == "retry_pending" else "t")
        self.assertEqual(lookups(), before)
        self.verify_task_retries(embedded, remote, control, admin, key, rid, synced)

    def verify_task_retries(self, embedded, remote, control, admin, key, throttled, synced):
        def attempts(rid, count, last):
            return wait_for(lambda: call(control, "GET", f"/admin/billing/tasks/{rid}/attempts", admin),
                            lambda rows: len(rows) == count and rows[-1]["outcome"] == last, "durable retry outcome")

        attempts(throttled, 1, "retry_pending")
        self.age_retry(throttled)
        attempts(throttled, 2, "retry_pending")
        self.age_retry(throttled)
        history = attempts(throttled, 3, "rejected")
        self.assertEqual([row["retry_number"] for row in history], [0, 1, 2])
        self.assertEqual([row["provider_status"] for row in history], [429] * 3)
        self.assertEqual(len({row["attempt_id"] for row in history}), 3)

        rules = [{"status": 429, "maxRetries": 2},
                 {"providerId": "bailian-beijing", "status": 504, "messageContains": "warming", "maxRetries": 1},
                 {"status": 502, "maxRetries": 1}]
        url = "/admin/catalog/task-retry-rules"
        call(embedded, "PUT", url, admin, rules, expect=204)
        synced()
        rid = failed_video_create(remote, "queue warming", 504, key)
        attempts(rid, 1, "retry_pending")
        self.age_retry(rid)
        retried = attempts(rid, 2, "accepted")
        self.assertEqual(retried[0]["provider_message"], "queue warming Bearer …")
        for prompt, code, provider_status in (("unrelated 504", 504, 504), ("drop connection", 502, -1)):
            rid = failed_video_create(remote, prompt, code, key)
            row, = attempts(rid, 1, "acceptance_unknown")
            self.assertEqual(row["provider_status"], provider_status)

    def verify_list_recovery(self, control, admin, gateway, key, other, owner, system, endpoint, vendor):
        rid = failed_video_create(gateway, "lost create receipt", 502, key)
        rows = call(control, "GET", history_url("/admin/billing/tasks?status=acceptance_unknown"), admin)
        self.assertIn(rid, [row["submission_request_id"] for row in rows])
        original = vendor.list_rows[-1]
        vendor.list_rows.append({**original, "task_id": "conflicting-job"})

        def due():
            self.assertEqual(self.sql(f"UPDATE async_task_resource SET next_recovery_at=now() "
                                      f"WHERE submission_request_id='{rid}' AND upstream_id=''"), "UPDATE 1")

        due()
        # This row was already unknown before lookup. Wait for the lookup itself to finish and reschedule.
        sql = f"SELECT task_status, next_recovery_at > now() + interval '4 minutes' FROM async_task_resource WHERE submission_request_id='{rid}'"
        wait_for(lambda: self.sql(sql),
                 lambda value: value == "acceptance_unknown|t", "two vendor jobs match, neither is claimed")
        self.assertFalse(any(p.endswith("/conflicting-job") or p.endswith("/other-team") for _, p, _, _ in vendor.calls))
        vendor.list_rows.pop()
        due()
        found = wait_for(lambda: call(control, "GET", history_url("/admin/billing/tasks?status=succeeded"), admin),
                         lambda rows: any(row["submission_request_id"] == rid for row in rows), "unique matching job billed")
        public = next(row["id"] for row in found if row["submission_request_id"] == rid)
        binding = call(control, "GET", f"/internal/accounts/teams/{owner}/batch-resources/media/{public}", system)
        self.assertEqual((binding["upstreamId"], binding["mediaSubmission"]["requestId"]), (original["task_id"], rid))
        call(gateway, "GET", TASKS + "/" + public, other, expect=404)
        usage = call(control, "GET", history_url("/admin/billing/native-usage?endpointId=" + endpoint), admin)
        self.assertEqual(sum(row["payload"].get("nativeTaskId") == original["task_id"] and row["status"] == "priced" for row in usage), 1)
        self.assertEqual(sum((body or {}).get("input", {}).get("prompt") == "lost create receipt" for _, _, body, _ in vendor.calls), 1)

    def verify_priced_detached_video(self, control, admin, gateway, vendor, endpoint, owner, session, key, make_due):
        def price(path, value):
            call(control, "POST", "/admin/pricing/" + path, admin, value, expect=201)

        card = "cards?id=video-buy"
        price(card, {"currency": "CNY", "rates": {"native": {"videoSecond": "0.10"}}})
        price("endpoints?id=" + endpoint + "&purpose=PURCHASE", {"cardId": "video-buy"})
        price("endpoints?id=" + endpoint + "&purpose=SALE", {"mode": "COST_PLUS", "currency": "CNY", "multiplier": "2"})
        price("models?id=" + VIDEO_MODEL, {"rules": [{"id": "standard", "mode": "ENDPOINT_LIST"}]})
        previous = set(vendor.tasks)
        with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as conn:
            conn.request("POST", VIDEO, json.dumps({"model": VIDEO_MODEL, "input": {"prompt": "pause"}}),
                         {"Authorization": "Bearer " + key, "Content-Type": "application/json"})
            self.assertTrue(vendor.accepted.wait(8))
        native_id, = set(vendor.tasks) - previous
        make_due()
        unknown = wait_for(lambda: call(control,"GET",history_url("/admin/billing/tasks?status=acceptance_unknown"),admin),
                           bool, "overdue create without an idempotency guarantee", timeout=6)
        self.assertEqual(len(unknown), 1)
        self.assertEqual(sum((body or {}).get("input",{}).get("prompt") == "pause" for _,_,body,_ in vendor.calls),1)
        # The client has closed its socket. A new price takes effect before the vendor acknowledges
        # submission and the background worker can make its first status query.
        price(card, {"currency": "CNY", "rates": {"native": {"videoSecond": "9"}}})
        vendor.release.set()
        path = history_url("/admin/billing/native-usage?endpointId=" + endpoint)
        rows = wait_for(lambda: [row for row in call(control, "GET", path, admin) if row["payload"].get("nativeTaskId") == native_id],
                        lambda rs: any(row["status"] == "priced" for row in rs), "detached video priced at submission", timeout=35)
        self.assertEqual(len(rows), 1)
        receipt = rows[0]
        self.assertEqual(receipt["request_id"], unknown[0]["submission_request_id"])
        final = call(control, "GET", history_url("/admin/billing/tasks?status=succeeded"), admin)
        self.assertEqual(sum(row["submission_request_id"] == receipt["request_id"] for row in final), 1)
        self.assertEqual((receipt["purchase_amount"], receipt["sale_amount"]), ("0.763", "1.526"))
        self.assertEqual(receipt["payload"]["usage"]["duration"], "7.63")
        when = datetime.now(timezone.utc)
        window = urlencode({"from": (when - timedelta(days=1)).isoformat(), "to": (when + timedelta(days=1)).isoformat()})
        base = f"/portal/v1/api/account/teams/{owner}/billing/"
        team = call(control, "GET", base + "requests?" + window, session)
        item, = [item for item in team if item["sourceRequestId"] == receipt["request_id"]]
        self.assertEqual((item["status"], item["amount"], item["nativeLines"]["videoSecond"]["quantity"]), ("priced", "1.526", "7.63"))
        total, = call(control, "GET", base + "statement?" + window, session)["totals"]
        self.assertEqual((total["currency"], total["exact"], total["rounded"]), ("CNY", "1.526", "1.53"))


if __name__ == "__main__":
    unittest.main()
