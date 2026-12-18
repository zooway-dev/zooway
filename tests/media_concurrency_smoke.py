"""Embedded and remote Gateways share real PostgreSQL quotas for image calls and long-running video jobs."""
import time
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor

from accounts_smoke import call, wait_for_model_key
from bailian_media_smoke import IMAGE_MODEL, VIDEO_MODEL, OPENAI, VIDEO, TASKS
from local_mode_smoke import wait_for
from media_batch_smoke import BATCH
from media_prepaid_smoke import MediaPrepaidFixture


class MediaConcurrency(MediaPrepaidFixture):
    deadline_seconds = 8
    gateway_overrides = {"GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "150ms", "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "30s",
                         "GATEWAY_REQUEST_TIMEOUT": f"{deadline_seconds}s",
                         "GATEWAY_ACCOUNTS_TIMEOUT": "5s", "GATEWAY_PROVIDER_CONCURRENCY_TIMEOUT": "3s",
                         "GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL": "500ms", "GATEWAY_MEDIA_BATCH_POLL_INTERVAL": "500ms"}
    image = {"model": IMAGE_MODEL, "prompt": "queued image"}

    def configure_models(self):
        super().configure_models()
        self.put("/admin/catalog/endpoints/alternate-video",
                 {"providerId": "bailian-beijing", "modelId": VIDEO_MODEL, "protocols": ["dashscope-video"], "profile": "dashscope-video"})
        self.put("/admin/catalog/publications/" + VIDEO_MODEL, {"modelId": VIDEO_MODEL,
                 "endpoints": [{"endpointId": "bl-" + VIDEO_MODEL}, {"endpointId": "alternate-video"}]})
        self.put("/admin/pricing/prepaid-media/alternate-video/dashscope-video",
                 {"maxVideoSeconds": 30, "maxInputImages": 0, "allowVideoInput": True})

    def setUp(self):
        super().setUp()
        for port in (self.a, self.b):
            def ready():
                try:
                    return [entry["id"] for entry in call(port, "GET", "/gateway/v1/models", self.key)["data"]]
                except (AssertionError, OSError):
                    return []
            wait_for(ready, lambda names: IMAGE_MODEL in names and VIDEO_MODEL in names, "media routes on both Gateways", timeout=20)

    def video(self, port, prompt="hold running task", expect=200):
        body = {"model": VIDEO_MODEL, "parameters": {"duration": 3}, "input": {"prompt": prompt, "media": [
            {"type": "reference_video", "url": "https://fixture.invalid/input.mp4"}]}}
        return call(port, "POST", VIDEO, self.key, body, expect=expect)

    def put(self, path, body):
        call(self.control, "PUT", path, self.admin, body, expect=204)

    def sql(self, statement):
        return self.docker("exec", self.container, "psql", "-At", "-U", "postgres", "-d", "llm_gateway", "-c", statement)

    def limit_key_to_one(self):
        rule = uuid.uuid4()
        self.put("/admin/accounts/customer-concurrency-limits/" + str(rule),
                 {"teamId": self.team, "scope": "api_key", "target": self.key_id, "limit": 1})
        # A Key issued after the limit proves that both pods loaded a newer access
        # snapshot (keys and limits are read together). Race only the original Key.
        marker = call(self.control, "POST", "/portal/v1/api/account/keys", self.portal_session,
                      {"teamId": self.team, "name": "limit-visible"}, expect=201)["apiKey"]
        for gateway in (self.a, self.b):
            wait_for_model_key(gateway, marker, [IMAGE_MODEL, VIDEO_MODEL])
        return rule

    def test_key_limit_spans_job_lifetime_and_queued_images_use_original_key(self):
        self.credit(100)
        self.limit_key_to_one()
        first = self.video(self.a)["output"]["task_id"]
        accepted = time.monotonic()
        self.assertEqual("RUNNING", call(self.b, "GET", TASKS + "/" + first, self.key)["output"]["task_status"])
        call(self.b, "POST", OPENAI, self.key, self.image, expect=429)
        job = call(self.b, "POST", BATCH, self.key, {"items": [{"custom_id": "image", "url": OPENAI, "body": self.image}]},
                   headers={"Idempotency-Key": "same-key-under-load"}, expect=202)
        batch_id = uuid.UUID(job["id"])
        def status():
            return self.sql(f"SELECT state FROM media_batch_item WHERE batch_id='{batch_id}' AND expires_at<>TIMESTAMPTZ 'epoch'")
        wait_for(status, lambda s: s == "queued", "claimed child requeued at its submitting Key limit")
        time.sleep(max(0, accepted + self.deadline_seconds + .1 - time.monotonic()))
        self.video(self.b, "must not be submitted", expect=429)
        self.assertEqual(1, sum(m == "POST" for m, *_ in self.vendor.calls))
        self.wallet_state(100, 30)
        self.vendor.running.clear()
        self.assertEqual("SUCCEEDED", call(self.b, "GET", TASKS + "/" + first, self.key)["output"]["task_status"])
        self.assertEqual("SUCCEEDED", call(self.a, "GET", TASKS + "/" + first, self.key)["output"]["task_status"])
        wait_for(lambda: call(self.b, "GET", BATCH + "/" + str(batch_id), self.key),
                 lambda result: result["counts"] == {"succeeded": 1}, "waiting image ran after video completion", timeout=45)
        self.assertEqual(2, sum(m == "POST" for m, *_ in self.vendor.calls))
        self.wallet_state(90.37, 0)

    def test_lost_protocol_reply_holds_synchronous_image_slot_until_original_deadline(self):
        self.credit(100)
        rule = self.limit_key_to_one()
        occupied = f"SELECT count(*) FROM customer_concurrency_lease WHERE rule_id='{rule}' AND remaining>0"
        with ThreadPoolExecutor(max_workers=1) as client:
            first = client.submit(call, self.b, "POST", OPENAI, self.key, {**self.image, "prompt": "hold image"}, expect=502)
            try:
                self.assertTrue(self.vendor.image_accepted.wait(6))
                received = time.monotonic()
                self.assertEqual("1", self.sql(occupied), "Protocol received the POST with the Key slot already reserved")
                self.protocol_process.kill()
                self.protocol_process.wait(timeout=5)
                first.result(timeout=5)
                self.assertEqual("1", self.sql(occupied), "a missing Protocol response must leave the lease with its deadline")
                call(self.a, "POST", OPENAI, self.key, self.image, expect=429)
                self.assertEqual(1, sum(m == "POST" for m, *_ in self.vendor.calls))
            finally:
                self.vendor.release_image.set()
        time.sleep(max(0, received + self.deadline_seconds + .2 - time.monotonic()))
        self.assertEqual(1, len(call(self.a, "POST", OPENAI, self.key, self.image)["data"]))

    def test_shared_provider_blocks_image_and_new_video_selects_next_endpoint(self):
        self.credit(100)
        original, alternate = "bl-" + VIDEO_MODEL, "alternate-video"
        self.put("/admin/provider-concurrency/one-provider-slot",
                 {"total": 1, "basePercent": 0, "endpoints": [original, "bl-" + IMAGE_MODEL]})
        self.put("/admin/provider-concurrency/other-provider-slot", {"total": 1, "endpoints": [alternate]})
        wait_for(lambda: self.sql("SELECT count(DISTINCT pod_id) FROM provider_concurrency_pod WHERE last_update_time > "
                                  "(SELECT max(create_time) FROM provider_concurrency WHERE provider_concurrency_key IN "
                                  "('one-provider-slot','other-provider-slot') HAVING count(*)=2)"),
                 lambda count: count == "2", "both Pods refreshed the newly configured provider resource")
        first = self.video(self.a)["output"]["task_id"]
        call(self.b, "POST", OPENAI, self.key, self.image, expect=503)
        self.assertEqual(1, sum(m == "POST" for m, *_ in self.vendor.calls))
        second = self.video(self.b)["output"]["task_id"]
        self.assertNotEqual(first, second)
        self.assertEqual("1", self.sql("SELECT count(*) FROM async_task_resource WHERE endpoint_id='alternate-video' AND upstream_id<>''"))
        self.video(self.a, "both full", expect=503)
        self.wallet_state(100, 60)
        self.vendor.running.clear()
        for task in (second, first, first):
            self.assertEqual("SUCCEEDED", call(self.b, "GET", TASKS + "/" + task, self.key)["output"]["task_status"])
        self.assertEqual(2, sum(m == "POST" for m, *_ in self.vendor.calls))
        self.wallet_state(84.74, 0)


if __name__ == "__main__":
    unittest.main()
