"""Offline deployment and JSONL integration checks. Package gateway, protocol and control first."""

import base64
import http.client
import json
import secrets
import shutil
import socket
import tempfile
import time
import unittest
from contextlib import ExitStack, closing
from pathlib import Path

from chat_chain_smoke import (
    CALLER_CONTEXT, ERROR_MESSAGE, HOST, NATIVE_USAGE, PUBLIC_MODEL, STREAM_USAGE, VENDOR_MODEL,
    AttemptLogChecks, fake_deepseek, jsonl_rows, native_reply, native_request, post, run_report, service,
)
from runtime_catalog_fixture import fixture_headers


def make_local_submission_due(path):
    """Advance the stopped Gateway's queue clock while preserving the real provider lookup window."""
    entry = json.loads(path.read_bytes())
    if entry["eligibleAt"] < entry["task"]["dispatchedAt"] + 300_000:
        raise AssertionError("Task was eligible before the five-minute grace period")
    entry["eligibleAt"] = entry["nextCheck"] = int(time.time() * 1000) - 1
    path.write_text(json.dumps(entry), encoding="utf-8")


def get_json(port, path, headers=None):
    with closing(http.client.HTTPConnection(HOST, port, timeout=5)) as connection:
        connection.request("GET", path, headers={"Accept": "application/json", **(headers or {})})
        with connection.getresponse() as response:
            return response.status, json.load(response)


def wait_for(read, ready, description, timeout=12, interval=0.05):
    until = time.monotonic() + timeout
    while True:
        result = read()
        if ready(result):
            return result
        if time.monotonic() >= until:
            raise AssertionError(f"Timed out waiting for {description}")
        time.sleep(interval)


class OpenSourceDeploymentSmoke(AttemptLogChecks):
    def setUp(self):
        self.stack = ExitStack()
        self.addCleanup(self.stack.close)
        self.directory = Path(self.stack.enter_context(tempfile.TemporaryDirectory()))
        self.log_dir = self.directory / "events"
        self.upstream = self.stack.enter_context(fake_deepseek())
        self.key = "offline-" + secrets.token_hex(16)
        self.vendor_config = {"DEEPSEEK_BASE_URL": f"http://{HOST}:{self.upstream.server_port}",
                              "DEEPSEEK_API_KEY": self.key, "DEEPSEEK_MODEL": VENDOR_MODEL}
        self.public_config = {"GATEWAY_CHAT_MODEL": PUBLIC_MODEL, "GATEWAY_REQUEST_TIMEOUT": "30s",
                              "SMOKE_POLICY_ENABLED": "true"}
        self.log_config = {"ZOOWAY_LOG_DIR": str(self.log_dir), "ZOOWAY_INSTANCE_ID": "smoke"}

    def test_embedded_native_routes_and_detached_usage_during_shutdown(self):
        # Leave the mode unset and point the remote URL at a port without a listener to exercise the packaged default.
        unused = self.stack.enter_context(socket.socket())
        unused.bind((HOST, 0))
        rule_file = self.directory / "short-responses.json"
        rule_file.write_text(json.dumps({"properties": {"max_output_tokens": {"maximum": 64}}}), encoding="utf-8")
        profiles = {"validation-profiles": {"short-responses": rule_file.as_uri()},
                    "public-models": [{"name": PUBLIC_MODEL, "request-profiles": {"openai-responses": "short-responses"}}]}
        config = {**self.public_config, **self.vendor_config, **self.log_config,
                  "SPRING_APPLICATION_JSON": json.dumps({"protocol": profiles}),
                  "LOGGING_LEVEL_ORG_ZOOWAY_GATEWAY_OBSERVABILITY": "DEBUG",
                  "LOGGING_LEVEL_ORG_ZOOWAY_PROTOCOL_LLM": "DEBUG",
                  "SPRING_LIFECYCLE_TIMEOUTPERSHUTDOWNPHASE": "15s",
                  "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{unused.getsockname()[1]}"}
        gateway, process = self.stack.enter_context(service("gateway", config, self.directory, controlled_shutdown=True))
        self.protocol_log = self.directory / "gateway.log"
        oversized = {**native_request("responses", "embedded limit"), "max_output_tokens": 65}
        with post(gateway, "/gateway/v1/responses", oversized, CALLER_CONTEXT) as response:
            self.assertEqual(response.status, 400)
            self.assertIn("/max_output_tokens", json.load(response)["error"]["message"])
        request = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "embedded limit"}], "top_p": 0}
        with post(gateway, "/gateway/v1/chat/completions", request, CALLER_CONTEXT) as response:
            self.assertEqual(response.status, 503)  # This legacy alias only publishes the base Chat contract.
            self.assertEqual(json.load(response)["error"]["type"], "server_error")
            self.assertFalse(self.protocol_records("attempt_started", response.headers["X-Request-Id"]))
        self.assertTrue(self.upstream.calls.empty())
        for api in ("responses", "messages"):
            with self.subTest(api=api):
                body = native_request(api, "private-embedded-prompt")
                self.upstream.json_reply = (200, native_reply(api))
                with post(gateway, f"/gateway/v1/{api}", body, CALLER_CONTEXT) as response:
                    self.assertEqual(response.status, 200)
                    self.assertIsNone(response.headers.get("X-Attempt-Id"))
                    self.assertEqual(response.headers.get("X-Smoke-Policy"), "applied")
                    self.assertNotEqual(response.headers["X-Request-Id"], CALLER_CONTEXT["X-Request-Id"])
                    self.assertEqual(json.load(response), {**native_reply(api), "model": PUBLIC_MODEL})
                sent = {**body, "metadata": {"user_id": "smoke-policy"}} if api == "messages" else body
                self.check_upstream_call(self.upstream.calls.get(timeout=2), sent, VENDOR_MODEL, self.key, api,
                                         {"anthropic-beta": "smoke-policy"})

        self.upstream.json_reply = None
        body = {"model": PUBLIC_MODEL, "messages": [{"role": "user", "content": "private-embedded-prompt"}]}
        with post(gateway, "/internal/chat/completions", {**body, "model": "ds-flash"}, CALLER_CONTEXT) as response:
            self.assertEqual(response.status, 404)
            response.read()
        self.assertTrue(self.upstream.calls.empty())
        with post(gateway, "/gateway/v1/chat/completions", {**body, "stream": True}, CALLER_CONTEXT) as response:
            request_id = self.first_chat_frame(response)
            self.assertIsNone(response.headers.get("X-Attempt-Id"))
        self.wait_protocol_record("sse_downstream_detached", request_id, time.monotonic() + 6)
        upstream_http_id, _ = self.check_upstream_call(
            self.upstream.calls.get(timeout=2), {**body, "stream": True}, VENDOR_MODEL, self.key,
        )

        # This second request entered Gateway before shutdown but cannot enter Protocol until
        # its final JSON byte arrives. Admission belongs at the public boundary in this mode.
        def started():
            return self.protocol_log.read_text(encoding="utf-8", errors="replace").count("gateway_request_started api=")

        before = started()
        pending = self.stack.enter_context(closing(http.client.HTTPConnection(HOST, gateway, timeout=8)))
        payload = json.dumps(body).encode()
        pending.putrequest("POST", "/gateway/v1/chat/completions")
        for name, value in fixture_headers(gateway).items():
            pending.putheader(name, value)
        pending.putheader("Content-Type", "application/json")
        pending.putheader("Content-Length", str(len(payload)))
        pending.endheaders(payload[:-1])
        wait_for(started, lambda n: n > before, "public admission of a partial request")
        process.stdin.close()
        wait_for(lambda: self.protocol_log.read_text(encoding="utf-8", errors="replace"),
                 lambda log: "gateway_draining" in log, "embedded graceful drain")
        self.assertIsNone(process.poll())
        self.assertFalse(any(e["event"] == "attempt_finished" and e["requestId"] == request_id
                             for e in jsonl_rows(self.log_dir, "billing")))
        pending.send(payload[-1:])
        with pending.getresponse() as response:
            self.assertEqual(response.status, 200)
            self.assertEqual(json.load(response)["usage"]["total_tokens"], 112)
        self.check_upstream_call(self.upstream.calls.get(timeout=2), body, VENDOR_MODEL, self.key)
        self.upstream.stream.allow_usage.set()
        self.assertEqual(process.wait(timeout=12), 0)
        billing = [e for e in jsonl_rows(self.log_dir, "billing") if e["requestId"] == request_id]
        self.assertCountEqual([e["event"] for e in billing], ["attempt_started", "request_outcome", "attempt_finished"])
        final, = (e for e in billing if e["event"] == "attempt_finished")
        outcome, = (e for e in billing if e["event"] == "request_outcome")
        self.assertEqual((outcome["delivery"], outcome["deliveredAttemptId"]), ("delivered", final["attemptId"]))
        self.assertEqual(final["reconciliation"]["cacheHitTokens"], 80)
        self.assertEqual(final["reconciliation"]["totalTokens"], 112)
        self.assertEqual(final["reason"], "done")
        self.assertNotIn("usage", final)
        trace = [e for e in jsonl_rows(self.log_dir, "trace") if e["requestId"] == request_id]
        self.assertEqual({e["attemptId"] for e in billing + trace}, {final["attemptId"]})
        self.assertIn("gateway_request_finished", {e["event"] for e in trace})
        self.assertIn("sse_downstream_detached", {e["event"] for e in trace})
        end, = [e for e in trace if e["event"] == "upstream_attempt_finished"]
        self.assertEqual(end["providerRequestId"], upstream_http_id)
        self.assertGreaterEqual(end["upstreamHeadersMs"], 0)
        self.assertLessEqual(end["upstreamHeadersMs"], end["durationMs"])
        self.assertEqual(end["usage"], STREAM_USAGE)
        self.assertTrue(self.upstream.calls.empty())
        for path in self.log_dir.rglob("*.jsonl"):
            data = path.read_bytes()
            self.assertNotIn(self.key.encode(), data)
            if not path.name.startswith("inference"):
                self.assertNotIn(b"private-embedded-prompt", data)
        archive = jsonl_rows(self.log_dir, "inference")
        self.assertTrue(any(b"private-embedded-prompt" in base64.b64decode(event["body"]) for event in archive))

    def test_remote_jsonl_replay_from_control(self):
        # Start the reader before either producer creates its directory.
        from accounts_smoke import postgres
        db, _, _ = self.stack.enter_context(postgres())
        settings = {**db, "CONTROL_ACCOUNTS_ADMIN_TOKEN": secrets.token_urlsafe(32), "CONTROL_ACCOUNTS_SERVICE_TOKEN": secrets.token_urlsafe(32)}
        reader_config = {**settings, "CONTROL_LOCAL_OBSERVABILITY_ENABLED": "true", "CONTROL_LOCAL_OBSERVABILITY_POLL_INTERVAL": "100ms",
                         "ZOOWAY_LOG_DIR": str(self.log_dir)}
        summary_path = "/internal/observability/summary"
        requests_path = "/internal/observability/requests/"
        with service("control", reader_config, self.directory) as control:
            self.assertEqual(get_json(control, summary_path)[1]["attempts"], 0)
            self.assertEqual(get_json(control, summary_path, {"X-Forwarded-For": "192.0.2.10"})[0], 403)
            protocol = self.stack.enter_context(
                service("protocol", {**self.log_config, **self.vendor_config}, self.directory)
            )
            gateway = self.stack.enter_context(service("gateway", {**self.log_config, **self.public_config,
                "GATEWAY_PROTOCOL_MODE": "remote", "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"},
                self.directory, include_test_classes=True))
            body = native_request("messages", "private-remote-prompt")
            self.upstream.json_reply = (200, native_reply("messages"))
            with post(gateway, "/gateway/v1/messages", body) as response:
                self.assertEqual(response.status, 200)
                self.assertEqual(response.headers.get("X-Smoke-Policy"), "applied")
                self.assertEqual(json.load(response)["usage"], NATIVE_USAGE["messages"])
                success_id = response.headers["X-Request-Id"]
            sent = {**body, "metadata": {"user_id": "smoke-policy"}}
            self.check_upstream_call(self.upstream.calls.get(timeout=2), sent, VENDOR_MODEL, self.key, "messages",
                                     {"anthropic-beta": "smoke-policy"})
            self.upstream.json_reply = None
            error_body = {"model": PUBLIC_MODEL, "messages": ERROR_MESSAGE}
            with post(gateway, "/gateway/v1/chat/completions", error_body) as response:
                self.assertEqual(response.status, 429)
                response.read()
                failed_id = response.headers["X-Request-Id"]
            with post(gateway, "/gateway/v1/chat/completions", {**error_body, "model": "unpublished"}) as response:
                self.assertEqual(response.status, 403)
                response.read()
                rejected_id = response.headers["X-Request-Id"]

            def complete(summary):
                return summary["finishedRequests"] == 3 and summary["finishedAttempts"] == 2

            summary = wait_for(lambda: get_json(control, summary_path)[1], complete, "both producers in Control")
            self.assertEqual(summary["confirmedAttempts"], 1)
            self.assertEqual(summary["pendingAttempts"], 1)
            self.assertEqual(summary["requestsWithoutBilling"], 1)
            self.assertEqual(summary["tokens"], {"inputTokens": 24, "cacheHitTokens": 13, "cacheMissTokens": 11,
                             "cacheWriteTokens": 3, "outputTokens": 7, "totalTokens": 31})
            self.assertEqual(summary["requestDurationMs"]["count"], 3)
            self.assertEqual(summary["attemptDurationMs"]["count"], 2)
            for request_id, status in ((success_id, "consistent"), (failed_id, "unknown"), (rejected_id, None)):
                code, detail = get_json(control, requests_path + request_id)
                self.assertEqual(code, 200)
                self.assertEqual(detail["requestId"], request_id)
                self.assertEqual(len(detail["attempts"]), 0 if status is None else 1)
                if status is not None:
                    self.assertEqual(detail["attempts"][0]["reconciliation"]["status"], status)
            self.assertEqual(get_json(control, requests_path + "absent")[0], 404)

        billing_file = next(path for path in (self.log_dir / "protocol").rglob("billing*.jsonl") if path.stat().st_size)
        outcomes = {e["requestId"]: e for e in jsonl_rows(self.log_dir, "billing") if e["event"] == "request_outcome"}
        self.assertEqual((outcomes[success_id]["delivery"], outcomes[failed_id]["delivery"]), ("delivered", "undelivered"))
        self.assertIsNone(outcomes[failed_id]["deliveredAttemptId"])
        trace_paths = list(self.log_dir.rglob("trace.jsonl"))
        self.assertEqual({p.parent.parent.name for p in trace_paths}, {"gateway", "protocol"})
        self.assertEqual(billing_file.parent.parent.name, "protocol")
        finished = [e for e in jsonl_rows(self.log_dir, "billing") if e["event"] == "attempt_finished"]
        self.assertEqual({e["requestId"] for e in finished}, {success_id, failed_id})
        self.assertFalse(any("usage" in e for e in finished))
        trace = jsonl_rows(self.log_dir, "trace")
        self.assertTrue(all(e["event"] not in ("attempt_started", "attempt_finished") for e in trace))
        for service_name in ("gateway", "protocol"):
            lines = (self.directory / (service_name + ".log")).read_text(encoding="utf-8", errors="replace").splitlines()
            self.assertFalse(any(success_id in line for line in lines), f"{service_name} printed a successful request at INFO")
            self.assertTrue(any(failed_id in line and "WARN" in line for line in lines), f"{service_name} omitted a failed request")
        report = run_report(trace_paths, (13, 11, 7), 1)
        self.assertEqual(report["confirmedAttempts"], 1)
        self.assertEqual(report["pendingAttempts"], [{"requestId": failed_id, "attemptId": next(
            e["attemptId"] for e in finished if e["requestId"] == failed_id), "status": "unknown"}])

        # Replay on a separate volume: the live sender must never pick up the synthetic segment.
        replay_dir = self.directory / "replay"
        for source in self.log_dir.glob("*/*/*.jsonl"):
            if source.name.startswith(("billing.", "billing-", "trace.")):
                copy = replay_dir / source.relative_to(self.log_dir)
                copy.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(source, copy)
        archive = (replay_dir / billing_file.relative_to(self.log_dir)).with_name("billing.1.jsonl")
        extra = next(e.copy() for e in finished if e["requestId"] == success_id)
        extra["attemptId"] = "second-confirmed-attempt"
        archive.write_bytes(billing_file.read_bytes() + json.dumps(extra).encode("utf-8"))
        with service("control", {**reader_config, "CONTROL_LOCAL_OBSERVABILITY_DIR": str(replay_dir)}, self.directory) as control:
            replay = wait_for(lambda: get_json(control, summary_path)[1], complete, "replayed window")
            self.assertEqual(replay["tokens"], summary["tokens"])
            self.assertEqual(replay["confirmedAttempts"], 1)
            with archive.open("ab") as output:
                output.write(b"\n")
            revised = wait_for(lambda: get_json(control, summary_path)[1], lambda s: s["finishedAttempts"] == 3,
                               "completion of an appended final line")
            self.assertEqual(revised["tokens"]["totalTokens"], 62)
            self.assertEqual(len(get_json(control, requests_path + success_id)[1]["attempts"]), 2)
            # With contradictory observations the same attempt moves from confirmed to pending.
            conflict = {**extra, "reconciliation": {**extra["reconciliation"], "status": "inconsistent"}}
            archive = archive.rename(archive.with_name("billing.2.jsonl"))
            with archive.open("ab") as output:
                output.write(json.dumps(conflict).encode("utf-8") + b"\n")
            disputed = wait_for(lambda: get_json(control, summary_path)[1], lambda s: s["conflictingAttempts"] == 1,
                                "conflicting evidence after rotation")
            self.assertEqual(disputed["tokens"]["totalTokens"], 31)
            self.assertEqual(disputed["pendingAttempts"], 2)

        with service("control", settings, self.directory) as control:
            self.assertEqual(get_json(control, summary_path)[0], 404)


if __name__ == "__main__":
    unittest.main()
