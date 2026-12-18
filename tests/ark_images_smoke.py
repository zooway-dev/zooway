"""Exercise native Seedream images using real services and a loopback image supplier."""
import hashlib
import http.client
import json
import secrets
import tempfile
import threading
import time
import unittest
import uuid
from contextlib import ExitStack, closing, contextmanager
from http.server import ThreadingHTTPServer
from pathlib import Path

from chat_chain_smoke import HOST, DeepSeekHandler, jsonl_rows, post, service
from local_mode_smoke import get_json, wait_for


NATIVE_PATH = "/api/v3/images/generations"
PATH = "/gateway" + NATIVE_PATH
FLASH = "doubao-seedream-5-0-flash-260915"
LAYER = "doubao-seedream-5-5-261028"
ALIAS = "studio/图层"
WIRE_ENDPOINT = "ep-fixture-seedream"
PRIVATE = "fixture-only-ocr-and-prompt"
PRODUCTS = [{"url": "https://output.invalid/base?private-signature", "size": "2048x2048", "z_index": 0},
            {"url": "https://output.invalid/layer", "size": "1024x768", "z_index": 1,
             "bounding_box": {"absolute": [10, 15, 800, 700]}, "text_recognition": {"lines": [{"text": PRIVATE}]}}]
COUNTS = {"input_images": 1, "generated_images": 2, "output_tokens": 19456, "total_tokens": 19456}


class Ark(DeepSeekHandler):
    def send_upstream_headers(self, default):
        self.send_header("Content-Type", default)
        self.send_header("X-Request-Id", "vendor-log-id")

    def do_GET(self):
        if self.path == "/internal/accounts/access" and self.headers["Authorization"] == "Bearer " + self.server.service_key:
            return self.send_json(200, self.server.access)
        self.send_json(404, {})

    def control_post(self):
        if self.path.partition("?")[0] == "/internal/media-batches/claim":
            result = b""
        elif self.path == "/internal/billing/wallet/reserve":
            result = {"prepaid": False}
        elif self.path == "/internal/provider-concurrency/refresh":
            now = int(time.time() * 1000)
            result = {"round": now // 60000, "version": 1, "validUntilMs": now + 60000, "endpoints": {}, "resources": {}}
        elif self.path in ("/internal/accounts/media-meter/claim", "/internal/batch-meter/claim", "/internal/task-submissions/claim"):
            result = []
        else:
            return False
        if self.headers.get("Authorization") != "Bearer " + self.server.service_key:
            self.send_json(401, {})
        else:
            self.send_json(200, result)
        return True

    def do_POST(self):
        body = json.loads(self.read_body() or b"null")
        if self.control_post():
            return
        self.server.calls.append((self.path, body, {k.lower(): v for k, v in self.headers.items()}))
        if self.path != NATIVE_PATH or self.headers["Authorization"] != "Bearer " + self.server.vendor_key:
            return self.send_json(403, {"error": {"code": "Denied"}})
        prompt = body.get("prompt")
        if prompt == "rejected":
            return self.send_json(429, {"error": {"code": "RateLimitExceeded", "message": "slow down"}})
        if prompt == "filtered":
            return self.send_json(200, {"error": {"code": "ImageRejected", "message": "no image generated"}})
        if body.get("layer_decomposition"):
            if prompt == "extra layers":
                count = 18 if body["model"] == FLASH else 3
                return self.send_json(200, {"model": body["model"], "data": [PRODUCTS[0]] * count,
                                            "usage": {"input_images": 1, "generated_images": count}})
            return self.send_json(200, {"model": LAYER, "created": 1, "data": PRODUCTS,
                                        "usage": {**COUNTS, "vendor_extension": PRIVATE}})
        if prompt == "hold":
            self.server.accepted.set()
            self.server.release.wait(15)
        size = PRIVATE if prompt == "bad evidence" else "1280x1024"
        image = {} if prompt == "missing artifact" else {"b64_json": "aW1hZ2U="}
        if prompt == "malformed artifact":
            image.update(url="not an image URL", b64_json="broken!")
        if prompt != "unreported size":
            image["size"] = size
        refs = body.get("image")
        inputs = len(refs) if isinstance(refs, list) else int(refs is not None)
        generated = 2 if prompt == "wrong generated count" else 1
        return self.send_json(200, {"model": body["model"], "data": [image],
                                    "usage": {"input_images": inputs, "generated_images": generated, "output_tokens": 5120, "total_tokens": 5120}})


@contextmanager
def supplier(handler=Ark):
    with ThreadingHTTPServer((HOST, 0), handler) as peer:
        peer.keep_alive, peer.calls = False, []
        peer.accepted, peer.release = threading.Event(), threading.Event()
        peer.vendor_key, peer.service_key = (secrets.token_urlsafe(32) for _ in range(2))
        peer.user_key = "sk-" + secrets.token_urlsafe(32)
        peer.team = str(uuid.uuid4())
        record = {"teamId": peer.team, "userId": str(uuid.uuid4()), "keyId": str(uuid.uuid4()),
                  "retryEnabled": True, "affinityEnabled": False, "revision": 1}
        peer.access = {"keys": {hashlib.sha256(peer.user_key.encode()).hexdigest(): record},
                       "teamModels": {peer.team: [ALIAS, FLASH]},
                       "publicationEndpoints": {m: {"ark-images": ["ark-" + target]} for m, target in ((ALIAS, LAYER), (FLASH, FLASH), (LAYER, LAYER))}}
        thread = threading.Thread(target=peer.serve_forever, daemon=True)
        thread.start()
        try:
            yield peer
        finally:
            peer.release.set()
            peer.shutdown()
            thread.join()


class ArkImages(unittest.TestCase):
    def exercise(self, managed):
        with ExitStack() as stack:
            folder = Path(stack.enter_context(tempfile.TemporaryDirectory()))
            peer = stack.enter_context(supplier())
            logdir = folder / "logs"
            base = f"http://{HOST}:{peer.server_port}"
            provider = {"ARK_BASE_URL": base, "ARK_API_KEY": peer.vendor_key, "ZOOWAY_LOG_DIR": str(logdir)}
            models = [{"name": public, "native-endpoints": {"ark-images": "ark-" + model}}
                      for public, model in ((FLASH, FLASH), (LAYER, LAYER), (ALIAS, LAYER))]
            settings = {"gateway": {"models": models}}
            env = {"SPRING_APPLICATION_JSON": json.dumps(settings), "ZOOWAY_LOG_DIR": str(logdir)}
            if managed:
                provider["SMOKE_CATALOG_ENDPOINT_IDS"] = json.dumps({"ark-" + LAYER: WIRE_ENDPOINT})
                protocol = stack.enter_context(service("protocol", provider, folder))
                env.update(GATEWAY_PROTOCOL_MODE="remote", GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}",
                           GATEWAY_ACCOUNTS_ENABLED="true", GATEWAY_ACCOUNTS_CONTROL_URL=base,
                           CONTROL_ACCOUNTS_SERVICE_TOKEN=peer.service_key)
            else:
                env.update(provider, GATEWAY_PROTOCOL_MODE="embedded")
            gateway = stack.enter_context(service("gateway", env, folder))
            headers = {"Authorization": "Bearer " + peer.user_key, "Cookie": "secret=private", "X-Gateway-Media-Owner": "forged"}
            status, listing = get_json(gateway, "/gateway/v1/models", headers)
            self.assertEqual(status, 200)
            visible = {item["id"] for item in listing["data"]}
            if managed:
                self.assertEqual(visible, {ALIAS, FLASH})
            else:
                self.assertTrue({ALIAS, FLASH, LAYER} <= visible)

            def send(body, expect, fields=headers):
                with post(gateway, PATH, body, fields) as response:
                    raw = json.loads(response.read())
                    self.assertEqual(response.status, expect, raw)
                    return response.getheader("X-Request-Id"), raw

            if managed:
                send({"model": FLASH, "prompt": PRIVATE}, 401, {})
                send({"model": LAYER, "prompt": PRIVATE}, 403)
            for model in (FLASH, ALIAS):
                self.assertIn("error", send({"model": model, "prompt": PRIVATE, "stream": True}, 400)[1])
            for model, options in ((ALIAS, {"max_images": 101}), (FLASH, {"max_images": 3})):
                send({"model": model, "layer_decomposition": True, "image": "https://input.invalid/base",
                      "layer_decomposition_options": options}, 400)
            send({"model": ALIAS, "layer_decomposition": True}, 400)
            for image in ("asset://account-resource", "fileid://shared-file", "data:text/plain;base64,YQ=="):
                send({"model": FLASH, "prompt": PRIVATE, "image": image}, 400)
            self.assertEqual(peer.calls, [])

            body = {"model": ALIAS, "layer_decomposition": True, "layer_decomposition_options": {"max_images": 4, "text_recognition": True},
                    "image": "https://input.invalid/product", "size": "auto", "response_format": "url", "output_format": "png"}
            request_id, reply = send(body, 200)
            self.assertEqual((reply["model"], reply["data"], reply["usage"]), (ALIAS, PRODUCTS, {**COUNTS, "vendor_extension": PRIVATE}))
            path, sent, upstream = peer.calls[-1]
            target = WIRE_ENDPOINT if managed else LAYER
            self.assertEqual((path, sent, upstream["authorization"]), (NATIVE_PATH, {**body, "model": target}, "Bearer " + peer.vendor_key))
            for name in ("cookie", "x-gateway-media-owner", "x-gateway-public-model", "x-dashscope-async"):
                self.assertNotIn(name, upstream)
            delivered, receipt = self.records(logdir, request_id)
            self.assertEqual((delivered["delivery"], receipt["resultCount"], receipt["usageFinal"]), ("delivered", 2, True))
            self.assertEqual(receipt["usage"], {**COUNTS, "output_sizes": ["2048x2048", "1024x768"], "layer_decomposition": True})
            self.assertEqual((receipt["providerId"], receipt["endpointId"], receipt["outboundModel"], receipt["reportedModel"], receipt["publicModel"]),
                             ("volcengine-ark-beijing", "ark-" + LAYER, target, LAYER, ALIAS))
            self.assertEqual((delivered["attemptId"], delivered.get("teamId"), receipt.get("teamId"), receipt["providerRequestId"]),
                             (receipt["attemptId"], peer.team if managed else None, peer.team if managed else None, "vendor-log-id"))
            self.assertEqual(send({"model": FLASH, "prompt": "rejected"}, 429)[1]["error"]["code"], "RateLimitExceeded")
            self.assertEqual(send({"model": FLASH, "prompt": "filtered"}, 502)[1]["error"]["code"], "ImageRejected")
            for prompt, generated, count in (("missing artifact", 1, None), ("malformed artifact", 1, None), ("wrong generated count", 2, 1)):
                failure_id, error = send({"model": FLASH, "prompt": prompt}, 502)
                self.assertIn("error", error)
                delivery, failed = self.records(logdir, failure_id)
                self.assertEqual((delivery["delivery"], delivery["attemptId"], failed["httpStatus"], failed["reason"]),
                                 ("undelivered", failed["attemptId"], 200, "invalid_output"))
                self.assertEqual((failed.get("resultCount"), failed["usageFinal"], failed["usage"]["generated_images"],
                                  failed["usage"]["output_sizes"], failed["usage"]["output_tokens"]),
                                 (count, True, generated, ["1280x1024"], 5120))
                self.assertEqual(bool(failed["usage"].get("_invalidMetering")), prompt == "wrong generated count")
                self.assertEqual(sum(body.get("prompt") == prompt for _, body, _ in peer.calls), 1)
            for model, cap, actual in ((FLASH, {}, 18), (ALIAS, {"layer_decomposition_options": {"max_images": 2}}, 3)):
                request_id, _ = send({**cap, "model": model, "prompt": "extra layers", "layer_decomposition": True,
                                      "image": "https://input.invalid/base"}, 502)
                delivery, receipt = self.records(logdir, request_id)
                self.assertEqual((delivery["delivery"], receipt["resultCount"], receipt["usage"]["generated_images"]),
                                 ("undelivered", actual, actual))
            malformed_id, public = send({"model": FLASH, "prompt": "bad evidence", "response_format": "b64_json"}, 200)
            self.assertEqual(public["data"][0], {"b64_json": "aW1hZ2U=", "size": PRIVATE})
            self.assertTrue(self.records(logdir, malformed_id)[1]["usage"]["_invalidMetering"])
            missing_id, _ = send({"model": FLASH, "prompt": "unreported size", "image": "data:image/png;base64,YQ=="}, 200)
            missing = self.records(logdir, missing_id)[1]["usage"]
            self.assertEqual((missing["input_images"], missing["generated_images"]), (1, 1))
            self.assertNotIn("output_sizes", missing)
            self.assertNotIn("_invalidMetering", missing)
            self.verify_detach(gateway, headers, peer, logdir)
            events = json.dumps(jsonl_rows(logdir, "billing") + jsonl_rows(logdir, "trace"))
            for private in (PRIVATE, "private-signature", "aW1hZ2U=", peer.vendor_key, peer.user_key):
                self.assertNotIn(private, events)

    def records(self, logdir, request_id):
        rows = wait_for(lambda: [r for r in jsonl_rows(logdir, "billing") if r["requestId"] == request_id and r["api"] == "ark-images"],
                        lambda rs: len(rs) >= 2, "one image delivery and one supplier receipt")
        self.assertCountEqual([r["event"] for r in rows], ["native_delivery", "media_upstream_result"])
        return tuple(next(r for r in rows if r["event"] == kind) for kind in ("native_delivery", "media_upstream_result"))

    def verify_detach(self, gateway, headers, peer, logdir):
        seen = {r["requestId"] for r in jsonl_rows(logdir, "billing")}
        with closing(http.client.HTTPConnection(HOST, gateway, timeout=8)) as connection:
            connection.request("POST", PATH, json.dumps({"model": FLASH, "prompt": "hold"}), {**headers, "Content-Type": "application/json"})
            self.assertTrue(peer.accepted.wait(8))
        detached, = wait_for(lambda: [r for r in jsonl_rows(logdir, "billing") if r["event"] == "native_delivery"
                                     and r["requestId"] not in seen and r["signal"] == "cancel"],
                             bool, "gateway observes client disconnect before Ark finishes")
        self.assertEqual(detached["delivery"], "undelivered")
        peer.release.set()
        delivery, receipt = self.records(logdir, detached["requestId"])
        self.assertEqual((receipt["attemptId"], receipt["usage"]["generated_images"], receipt["usage"]["output_sizes"]),
                         (delivery["attemptId"], 1, ["1280x1024"]))
        self.assertEqual(sum(body.get("prompt") == "hold" for _, body, _ in peer.calls), 1)

    def test_embedded(self):
        self.exercise(managed=False)

    def test_remote_team(self):
        self.exercise(managed=True)


if __name__ == "__main__":
    unittest.main()
