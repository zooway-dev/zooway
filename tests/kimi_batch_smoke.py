"""Offline OpenAI-format Batch checks through real packaged Gateways and a loopback Kimi fixture."""

import http.client
import itertools
import json
import secrets
import uuid
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing, contextmanager
from email import policy
from email.parser import BytesParser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, urlsplit

from accounts_smoke import call as control_call, history_url, issue_model_key, wait_for_model_key
from smoke_postgres import case_database
from chat_chain_smoke import HOST, ROOT, service
from local_mode_smoke import wait_for
from runtime_catalog_fixture import control_connection


USAGE = {"prompt_tokens": 100, "prompt_tokens_details": {"cached_tokens": 80},
         "completion_tokens": 12, "total_tokens": 112}
PUBLIC = "工作室/kimi+%2F"
CHAT_PATH = "/v1/chat/completions"


def batch_row(model, custom_id="row-one", text="batch input"):
    return {"custom_id": custom_id, "method": "POST", "url": CHAT_PATH,
            "body": {"model": model, "messages": [{"role": "user", "content": text}]}}


def jsonl(rows):
    return b"".join(json.dumps(row, ensure_ascii=False).encode() + b"\n" for row in rows)


def request(port, method, path, data=None, token=None, content_type=None, expect=200):
    headers = {"Cookie": "client-only=batch", "X-Gateway-Public-Model": "spoofed"}
    if token:
        headers["Authorization"] = "Bearer " + token
    if content_type:
        headers["Content-Type"] = content_type
    with closing(http.client.HTTPConnection(HOST, port, timeout=20)) as conn:
        conn.request(method, path, data, headers)
        with conn.getresponse() as response:
            raw = response.read()
            if response.status != expect:
                raise AssertionError(f"{method} {path}: expected {expect}, got {response.status}: {raw[:300]!r}")
            if response.getheader("X-Gateway-Batch-Provider") or response.getheader("X-Attempt-Id"):
                raise AssertionError("Internal header exposed in batch response")
            if response.status < 300 and path.endswith("/content"):
                return raw
            return json.loads(raw) if raw else None


def call(port, method, path, body=None, token=None, expect=200):
    return request(port, method, path, json.dumps(body).encode() if body is not None else None, token,
                   "application/json" if body is not None else None, expect)


def upload(port, rows, token=None, filename="input.jsonl", expect=200, purpose="batch"):
    boundary = "test-" + secrets.token_hex(12)
    form = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"purpose\"\r\n\r\n{purpose}\r\n"
            f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n").encode()
    payload = rows if isinstance(rows, bytes) else jsonl(rows)
    return request(port, "POST", "/gateway/v1/files", form + payload + f"\r\n--{boundary}--\r\n".encode(), token,
                   f"multipart/form-data; boundary={boundary}", expect)


class KimiBatchHandler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def read_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers.get("Content-Length", "0")))
        chunks = []
        while True:
            size = int(self.rfile.readline().partition(b";")[0].strip(), 16)
            if not size:
                while self.rfile.readline() not in (b"", b"\r\n"):
                    pass
                return b"".join(chunks)
            chunks.append(self.rfile.read(size))
            if self.rfile.read(2) != b"\r\n":
                raise ValueError("Malformed HTTP chunk")

    def reply(self, status, value, content_type="application/json"):
        payload = value if isinstance(value, bytes) else json.dumps(value).encode()
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("X-Gateway-Batch-Provider", "forged-vendor-header")
        try:
            self.end_headers()
            self.wfile.write(payload)
        except (BrokenPipeError, ConnectionResetError):
            # A recovery test intentionally kills the caller after the provider has accepted its POST.
            pass

    def route(self):
        server = self.server
        headers = {k.lower(): v for k, v in self.headers.items()}
        server.calls.append((self.command, self.path, headers))
        if headers.get("authorization") != "Bearer " + server.key or "cookie" in headers:
            return self.reply(401, {"error": {"message": "unexpected vendor credentials"}})
        parts = self.path.strip("/").split("/")
        if parts[:1] != ["v1"] or len(parts) < 2:
            return self.reply(404, {"error": {"message": "unknown vendor path"}})
        if self.command == "POST" and self.path == CHAT_PATH:
            body = json.loads(self.read_body())
            return self.reply(200, {"id": "chat-mock", "object": "chat.completion", "model": body["model"],
                "choices": [{"index": 0, "message": {"role": "assistant", "content": "online"}, "finish_reason": "stop"}], "usage": USAGE})
        if self.command == "POST" and parts[1:] == ["files"]:
            return self.accept_file(self.read_body())
        if self.command == "POST" and parts[1:] == ["batches"]:
            return self.create_batch(json.loads(self.read_body()))
        if self.command == "GET" and urlsplit(self.path).path == "/v1/batches" and getattr(server, "allow_recovery_list", False):
            jobs = list(server.jobs.values())
            cursor = parse_qs(urlsplit(self.path).query).get("after", [None])[0]
            start = next((i + 1 for i, job in enumerate(jobs) if job["id"] == cursor), 0)
            return self.reply(200, {"data": jobs[start:start + 1], "has_more": start + 1 < len(jobs)})
        if len(parts) < 3:
            return self.reply(403, {"error": {"message": "vendor-wide listings are forbidden in this fixture"}})
        native_id = parts[2]
        if parts[1] == "files" and native_id in server.files:
            metadata, content = server.files[native_id]
            if self.command == "DELETE" and len(parts) == 3:
                del server.files[native_id]
                return self.reply(200, {"id": native_id, "object": "file.deleted", "deleted": True})
            if self.command == "GET":
                return self.reply(200, content, "application/x-ndjson") if parts[3:] == ["content"] else self.reply(200, metadata)
        if parts[1] == "batches" and native_id in server.jobs:
            job = server.jobs[native_id]
            if self.command == "GET" and len(parts) == 3:
                if job.get("metadata", {}).get("pause_poll") == "yes" and not server.release_reply.wait(15):
                    raise AssertionError("Timed out releasing the Batch collection response")
                return self.reply(200, {**job, "input_file_id": "file-wrong-owner"} if server.wrong_input else job)
            if self.command == "POST" and parts[3:] == ["cancel"]:
                job["status"] = "cancelled"
                return self.reply(200, job)
        return self.reply(404, {"error": {"message": "unknown vendor object"}})

    do_GET = do_POST = do_DELETE = route

    def store_file(self, content, name, purpose):
        native = "file-native-" + str(next(self.server.counter))
        metadata = {"id": native, "object": "file", "bytes": len(content), "created_at": int(time.time()),
                    "filename": name, "purpose": purpose, "status": "processed"}
        self.server.files[native] = (metadata, content)
        return native

    def accept_file(self, payload):
        headers = ("Content-Type: " + self.headers.get("Content-Type", "") + "\r\nMIME-Version: 1.0\r\n\r\n").encode()
        message = BytesParser(policy=policy.default).parsebytes(headers + payload)
        parts = {part.get_param("name", header="content-disposition"): part for part in message.iter_parts()}
        if set(parts) != {"file", "purpose"} or parts["purpose"].get_payload(decode=True) != b"batch":
            return self.reply(400, {"error": {"message": "expected vendor multipart upload"}})
        file = parts["file"]
        native = self.store_file(file.get_payload(decode=True), file.get_filename(), "batch")
        self.server.inputs.append(native)
        return self.reply(200, self.server.files[native][0])

    def create_batch(self, body):
        if self.server.fail_next_create:
            self.server.fail_next_create = False
            return self.reply(503, {"error": {"type": "server_error", "message": "mock overloaded"}})
        source = self.server.files.get(body["input_file_id"])
        if source is None or body.get("endpoint") != CHAT_PATH:
            return self.reply(400, {"error": {"message": "missing native file or endpoint"}})
        if body.get("metadata", {}).get("reject") == "yes":
            return self.reply(400, {"error": {"message": "mock rejected before acceptance"}})
        native = "batch-native-" + str(next(self.server.counter))
        records = [json.loads(line) for line in source[1].splitlines()]
        ok = records[0]
        output = {"custom_id": ok["custom_id"], "response": {"status_code": 200, "request_id": "req-mock",
                  "body": {"id": "completion-mock", "model": ok["body"]["model"], "usage": USAGE,
                           "extension": {"model": "preserve-me"}}}, "error": None}
        errors = [{"custom_id": row["custom_id"], "response": {"status_code": 400, "body": {"error": {"message": "mock failure"}}},
                   "error": None} for row in records[1:]]
        pending = body.get("metadata", {}).get("hold") == "yes"
        job = {**body, "id": native, "object": "batch", "created_at": int(time.time()),
               "status": "in_progress" if pending else "completed", "input_file_id": source[0]["id"],
               "output_file_id": None if pending else self.store_file(jsonl([output]), "output.jsonl", "batch_output"),
               "error_file_id": self.store_file(jsonl(errors), "errors.jsonl", "batch_output") if errors and not pending else None,
               "request_counts": {"total": len(records), "completed": 0 if pending else 1, "failed": 0 if pending else len(errors)}}
        if body.get("metadata", {}).get("partial") == "yes":
            job["output_file_id"] = self.store_file(jsonl([output]), "partial.jsonl", "batch_output")
            job["request_counts"]["completed"] = 1
        self.server.jobs[native] = job
        if body.get("metadata", {}).get("pause_reply") == "yes":
            self.server.accepted.set()
            if not self.server.release_reply.wait(15):
                raise AssertionError("Timed out releasing the accepted job reply")
        return self.reply(200, {**job, "input_file_id": "file-wrong-owner"} if self.server.wrong_input else job)


def reset_kimi(server):
    # Keep native IDs unique across cases in the same isolated database.
    server.calls, server.files, server.jobs, server.inputs = [], {}, {}, []
    server.fail_next_create = False
    server.wrong_input = False
    server.allow_recovery_list = False
    server.accepted, server.release_reply = threading.Event(), threading.Event()


@contextmanager
def fake_kimi_batch():
    with ThreadingHTTPServer((HOST, 0), KimiBatchHandler) as server:
        server.key = "test-vendor-" + secrets.token_hex(16)
        server.env = {"KIMI_BASE_URL": f"http://{HOST}:{server.server_port}", "MOONSHOT_API_KEY": server.key}
        server.counter = itertools.count(1)
        reset_kimi(server)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.release_reply.set()
            server.shutdown()
            thread.join()


class KimiBatchSmoke(unittest.TestCase):
    def setUp(self):
        self.root = ROOT / "logs" / "kimi-client" / uuid.uuid4().hex[:12]
        self.root.mkdir(parents=True)

    def control_fixture(self, stack, public, model, *, endpoint="kimi-k3", chat_only=False):
        db, self.database, self.docker = stack.enter_context(case_database(self, self.root))
        self.admin, internal = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        self.control = stack.enter_context(service("control", {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin,
            "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal}, self.root))
        publications = {public: [endpoint, endpoint + "-batch"]}
        if chat_only:
            publications["chat-only"] = [endpoint]
        for name, endpoints in publications.items():
            control_call(self.control, "PUT", "/admin/v1/api/catalog/publications/" + quote(name, safe="/"), self.admin,
                         {"modelId": model, "endpoints": [{"endpointId": ep} for ep in endpoints]}, expect=204)
        self.key = issue_model_key(self.control, self.admin, list(publications), wait_for_gateway=False)
        return {**control_connection(self.control, internal), "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms",
                "GATEWAY_BATCH_POLL_INTERVAL": "300ms"}

    def call(self, port, method, path, body=None, expect=200):
        return call(port, method, path, body=body, token=self.key, expect=expect)

    def upload(self, port, rows, **options):
        return upload(port, rows, token=self.key, **options)

    def test_local_restart_after_provider_acceptance(self):
        with ExitStack() as stack, fake_kimi_batch() as vendor:
            root = self.root
            settings = self.control_fixture(stack, "kimi-k3", "kimi-k3")
            first, second = root / "first", root / "second"
            first.mkdir()
            second.mkdir()
            config = {**settings, **vendor.env, "GATEWAY_TASKS_RECOVERY_INTERVAL": "300ms"}
            vendor.allow_recovery_list = True
            with service("gateway",config,first,controlled_shutdown=True) as (gateway,process):
                wait_for_model_key(gateway, self.key, ["kimi-k3"])
                file = self.upload(gateway,[batch_row("kimi-k3")])
                body = {"input_file_id":file["id"],"endpoint":CHAT_PATH,"completion_window":"24h","metadata":{"pause_reply":"yes"}}
                with ThreadPoolExecutor(max_workers=1) as pool:
                    reply = pool.submit(self.call,gateway,"POST","/gateway/v1/batches",body)
                    try:
                        self.assertTrue(vendor.accepted.wait(10))
                        process.kill()
                        process.wait(timeout=8)
                    finally:
                        vendor.release_reply.set()
                    with self.assertRaises((OSError,http.client.HTTPException)):
                        reply.result(timeout=10)
            self.assertFalse(any("/batches?" in path for _, path, _ in vendor.calls))
            waiting, = control_call(self.control, "GET", history_url("/admin/v1/api/billing/tasks?status=pending_submission"), self.admin)
            request_id = uuid.UUID(waiting["submission_request_id"])
            self.docker("exec", self.database, "psql", "-U", "postgres", "-d", "llm_gateway", "-c",
                        f"UPDATE async_task_resource SET next_recovery_at=now(),status_observed_at=now()-interval '301 seconds' WHERE submission_request_id='{request_id}'")
            with service("gateway",config,second) as gateway:
                wait_for_model_key(gateway, self.key, ["kimi-k3"])
                rows = wait_for(lambda: self.call(gateway,"GET","/gateway/v1/batches")["data"], bool, "original task recovered from Control after restart")
                self.assertEqual(rows[0]["metadata"],body["metadata"])
                self.assertEqual(sum(m == "POST" and p == "/v1/batches" for m,p,_ in vendor.calls),1)

    def run_mode(self, mode):
        with ExitStack() as stack:
            root = self.root
            vendor = stack.enter_context(fake_kimi_batch())
            settings = self.control_fixture(stack, PUBLIC, "kimi-k3", chat_only=True)
            config = {**settings, "GATEWAY_PROTOCOL_MODE": mode, "GATEWAY_REQUEST_TIMEOUT": "20s"}
            if mode == "remote":
                port = stack.enter_context(service("protocol", {**settings, **vendor.env}, root))
                config["GATEWAY_PROTOCOL_BASE_URL"] = f"http://{HOST}:{port}"
            else:
                config.update(vendor.env)
            with service("gateway", {**config, "LOGGING_LEVEL_ORG_ZOOWAY_GATEWAY_OBSERVABILITY": "DEBUG"}, root) as gateway:
                wait_for_model_key(gateway, self.key, [PUBLIC])
                ids = self.roundtrip(gateway, vendor)
                unknown = control_call(self.control, "GET", history_url("/admin/v1/api/billing/tasks?status=acceptance_unknown"), self.admin)
                self.assertEqual(2, len(unknown))
                self.abandon_create(gateway, vendor, root / "gateway.log", ids["input_file_id"])
            # A new Gateway reads the original team's binding from Control.
            restored = root / "restored"
            restored.mkdir()
            with service("gateway", config, restored) as gateway:
                wait_for_model_key(gateway, self.key, [PUBLIC])
                self.assertEqual(self.call(gateway, "GET", "/gateway/v1/batches/" + ids["id"])["output_file_id"], ids["output_file_id"])
                # The same input also has submissions of unknown acceptance. Keep its result evidence.
                self.call(gateway, "DELETE", "/gateway/v1/files/" + ids["error_file_id"], expect=409)
                clean = self.upload(gateway, [batch_row(PUBLIC, "ok"), batch_row(PUBLIC, "bad")])
                settled = self.call(gateway, "POST", "/gateway/v1/batches", {
                    "input_file_id": clean["id"], "endpoint": CHAT_PATH, "completion_window": "24h"})
                wait_for(lambda: control_call(self.control, "GET", "/admin/v1/api/billing/batches/" + settled["id"], self.admin),
                         lambda row: row["meter_status"] == "collected", "both result rows collected", timeout=30)
                error_file = settled["error_file_id"]
                removed = self.call(gateway, "DELETE", "/gateway/v1/files/" + error_file)
                self.assertEqual((removed["id"], removed["deleted"]), (error_file, True))
                self.assertEqual(self.call(gateway, "GET", "/gateway/v1/batches/" + settled["id"])["error_file_id"], error_file)
                self.call(gateway, "GET", "/gateway/v1/files/" + error_file, expect=404)
                listed = self.call(gateway, "GET", "/gateway/v1/files?purpose=batch_output")
                self.assertIn(ids["output_file_id"], [entry["id"] for entry in listed["data"]])
                self.assertNotIn(error_file, [entry["id"] for entry in listed["data"]])
                self.call(gateway, "DELETE", "/gateway/v1/files/" + ids["input_file_id"])
                self.assertEqual(self.call(gateway, "GET", "/gateway/v1/batches/" + ids["id"])["input_file_id"], ids["input_file_id"])

    def abandon_create(self, gateway, vendor, log, input_id):
        metadata = {"pause_reply": "yes"}
        definition = {"input_file_id": input_id, "endpoint": CHAT_PATH, "completion_window": "24h", "metadata": metadata}
        offset = log.stat().st_size
        before = len(vendor.jobs)
        with closing(http.client.HTTPConnection(HOST, gateway, timeout=10)) as client:
            client.request("POST", "/gateway/v1/batches", json.dumps(definition), {"Content-Type": "application/json", "Authorization": "Bearer " + self.key})
            self.assertTrue(vendor.accepted.wait(8), "vendor accepted the job")
        try:
            wait_for(lambda: log.read_bytes()[offset:], lambda text: b"gateway_request_finished api=batches signal=cancel" in text,
                     "Gateway cancellation before vendor sends its accepted job ID", timeout=8)
        finally:
            vendor.release_reply.set()
        jobs = wait_for(lambda: self.call(gateway, "GET", "/gateway/v1/batches")["data"],
                        lambda items: any(item["metadata"] == metadata for item in items), "ownership of the abandoned creation")
        self.assertEqual(len(vendor.jobs), before + 1)
        self.assertTrue(any(item["status"] == "completed" and item["metadata"] == metadata for item in jobs))

    def roundtrip(self, gateway, vendor):
        rows = [batch_row(PUBLIC, "ok", "x" * 350000), batch_row(PUBLIC, "bad")]
        file = self.upload(gateway, rows)
        native = vendor.inputs[-1]
        self.assertNotEqual(file["id"], native)
        self.assertEqual(file["filename"], "input.jsonl")
        self.assertEqual([json.loads(line)["body"]["model"] for line in vendor.files[native][1].splitlines()], ["kimi-k3"] * 2)
        self.assertEqual([json.loads(line) for line in self.call(gateway, "GET", f"/gateway/v1/files/{file['id']}/content").splitlines()], rows)
        definition = {"input_file_id": file["id"], "endpoint": CHAT_PATH, "completion_window": "24h", "metadata": {"test": "retained"}}
        job = self.call(gateway, "POST", "/gateway/v1/batches", definition)
        self.assertEqual((job["status"], job["input_file_id"], job["metadata"]), ("completed", file["id"], definition["metadata"]))
        raw_job = next(iter(vendor.jobs.values()))
        self.assertEqual(raw_job["input_file_id"], native)
        self.assertNotEqual(job["output_file_id"], raw_job["output_file_id"])
        output = json.loads(self.call(gateway, "GET", f"/gateway/v1/files/{job['output_file_id']}/content"))
        self.assertEqual(output["custom_id"], "ok")
        self.assertEqual((output["response"]["body"]["model"], output["response"]["body"]["extension"]["model"]), (PUBLIC, "preserve-me"))
        self.assertEqual(output["response"]["body"]["usage"], USAGE)
        error = json.loads(self.call(gateway, "GET", f"/gateway/v1/files/{job['error_file_id']}/content"))
        self.assertEqual((error["custom_id"], error["response"]["status_code"]), ("bad", 400))
        self.assertEqual(self.call(gateway, "GET", "/gateway/v1/batches/" + job["id"])["error_file_id"], job["error_file_id"])
        page = self.call(gateway, "GET", "/gateway/v1/files?purpose=batch_output&limit=1")
        self.assertTrue(page["has_more"])
        rest = self.call(gateway, "GET", "/gateway/v1/files?purpose=batch_output&limit=1&after=" + page["last_id"])
        self.assertEqual({page["first_id"], rest["last_id"]}, {job["output_file_id"], job["error_file_id"]})
        self.assertFalse(rest["has_more"])

        pending = self.call(gateway, "POST", "/gateway/v1/batches", {**definition, "metadata": {"hold": "yes"}})
        self.assertEqual(self.call(gateway, "POST", "/gateway/v1/batches/" + pending["id"] + "/cancel")["status"], "cancelled")
        self.assertEqual({item["id"] for item in self.call(gateway, "GET", "/gateway/v1/batches")["data"]}, {pending["id"], job["id"]})
        def writes():
            return sum(m in ("POST", "DELETE") for m, _, _ in vendor.calls)
        before = writes()
        self.upload(gateway, [rows[0], batch_row("other", "other")], expect=400)
        self.upload(gateway, [batch_row("chat-only")], expect=404)
        self.upload(gateway, [batch_row(PUBLIC)], purpose="assistants", expect=400)
        self.call(gateway, "GET", "/gateway/v1/files/" + native + "/content", expect=404)
        self.call(gateway, "POST", "/gateway/v1/batches/" + raw_job["id"] + "/cancel", expect=404)
        self.call(gateway, "POST", "/gateway/v1/batches", {**definition, "input_file_id": job["output_file_id"]}, expect=400)
        self.assertEqual(writes(), before)
        vendor.fail_next_create = True
        failure = self.call(gateway, "POST", "/gateway/v1/batches", definition, expect=503)
        self.assertEqual(failure["error"]["message"], "mock overloaded")
        self.assertEqual(writes(), before + 1)
        vendor.wrong_input = True
        try:
            self.call(gateway, "GET", "/gateway/v1/batches/" + job["id"], expect=502)
            self.call(gateway, "POST", "/gateway/v1/batches", definition, expect=502)
        finally:
            vendor.wrong_input = False
        self.assertEqual({item["id"] for item in self.call(gateway, "GET", "/gateway/v1/batches")["data"]}, {pending["id"], job["id"]})
        self.assertTrue(all(h["authorization"] == "Bearer " + vendor.key and "cookie" not in h for _, _, h in vendor.calls))
        self.assertTrue(all(path not in ("/v1/files", "/v1/batches") for method, path, _ in vendor.calls if method == "GET"))
        return job

    def test_embedded(self):
        self.run_mode("embedded")

    def test_remote(self):
        self.run_mode("remote")

    def test_reuse_rejected_input_then_delete_collected_output(self):
        with ExitStack() as stack, fake_kimi_batch() as vendor:
            config = self.control_fixture(stack, PUBLIC, "kimi-k3")
            gateway = stack.enter_context(service("gateway", {**config, **vendor.env}, self.root))
            wait_for_model_key(gateway, self.key, [PUBLIC])
            source = self.upload(gateway, [batch_row(PUBLIC)])
            body = {"input_file_id": source["id"], "endpoint": CHAT_PATH, "completion_window": "24h"}
            rejected = self.call(gateway, "POST", "/gateway/v1/batches",
                                 {**body, "metadata": {"reject": "yes"}}, expect=400)
            self.assertEqual("mock rejected before acceptance", rejected["error"]["message"])
            self.assertFalse(vendor.jobs)

            # The file exists before Control has accounted for it. Hold the first poll until DELETE is checked.
            job = self.call(gateway, "POST", "/gateway/v1/batches", {**body, "metadata": {"pause_poll": "yes"}})
            self.assertEqual(source["id"], job["input_file_id"])
            result = "/gateway/v1/files/" + job["output_file_id"]
            self.call(gateway, "DELETE", result, expect=409)
            native, = vendor.jobs.values()
            self.assertIn(native["output_file_id"], vendor.files)
            vendor.release_reply.set()
            wait_for(lambda: control_call(self.control, "GET", "/admin/v1/api/billing/batches/" + job["id"], self.admin),
                     lambda row: row["meter_status"] == "collected", "retried Batch output collected", timeout=30)
            removed = self.call(gateway, "DELETE", result)
            self.assertEqual((job["output_file_id"], True), (removed["id"], removed["deleted"]))
            self.assertNotIn(native["output_file_id"], vendor.files)
            self.call(gateway, "GET", result, expect=404)

    def test_single_pro_model_inherits_its_batch_route(self):
        model = "kimi-k3.1-pro"
        with ExitStack() as stack, fake_kimi_batch() as vendor:
            config = self.control_fixture(stack, model, model, endpoint="kimi-k31-pro")
            with service("gateway", {**config, **vendor.env}, self.root) as gateway:
                wait_for_model_key(gateway, self.key, [model])
                self.assertEqual([m["id"] for m in self.call(gateway, "GET", "/gateway/v1/models")["data"]], [model])
                file = self.upload(gateway, [batch_row(model)])
                job = self.call(gateway, "POST", "/gateway/v1/batches", {"input_file_id": file["id"], "endpoint": CHAT_PATH,
                                                           "completion_window": "24h"})
                result = json.loads(self.call(gateway, "GET", "/gateway/v1/files/" + job["output_file_id"] + "/content"))
                self.assertEqual(result["response"]["body"]["model"], model)
                self.assertEqual(json.loads(vendor.files[vendor.inputs[-1]][1])["body"]["model"], model)


if __name__ == "__main__":
    unittest.main()
