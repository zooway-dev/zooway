"""Measure actual Gateway and Protocol JSONL for short, 10 KiB and 50 KiB prompts against a loopback provider."""
import argparse
import base64
import copy
import hashlib
import json
import queue
import secrets
import tempfile
import threading
from contextlib import ExitStack, contextmanager
from datetime import datetime, timedelta, timezone
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlencode
from unittest.mock import patch

import chat_chain_smoke
from accounts_smoke import call, history_bounds, wait_for_model_key
from answer_capture_pipeline import read_pages, request_id
from chat_chain_smoke import DeepSeekHandler, HOST, PUBLIC_MODEL, ROOT, inference_bytes, post, service
from conversation_conversion_smoke import PROFILES, PROMPT_VERSION, inputs, reply
from local_mode_smoke import get_json, wait_for
from runtime_catalog_fixture import CatalogHandler, FIXTURE_CREDENTIALS, runtime_snapshot


PRECISION = b"0.123456789012345678901234567891"
INSTRUCTION = "deployment orchard instruction"


def compact(obj):
    return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode()


class Provider(DeepSeekHandler):
    def do_POST(self):
        wire = self.read_body()
        target = "gemini" if ":generateContent" in self.path else "messages" if self.path.endswith("/messages") else "chat"
        self.server.wire.put((target, wire, self.headers.get("X-Gateway-Inference-Input-Attempt")))
        self.upstream_request_id = "loopback"
        self.send_json(200, reply(target))


@contextmanager
def provider():
    with ThreadingHTTPServer((HOST, 0), Provider) as server:
        server.wire, server.keep_alive = queue.Queue(), False
        server.content_types, server.request_id_headers = {}, {}
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


def lines(volume, request_id):
    result = {}
    for path in volume.rglob("inference*.jsonl"):
        for line in path.read_bytes().splitlines(keepends=True):
            if not line.endswith(b"\n"):
                continue
            event = json.loads(line)
            if event.get("requestId") == request_id:
                result[event["event"]] = (event, len(line))
    return result


def captured(gateway, server, volume, raw, expected_target, kind):
    with post(gateway, "/gateway/v1/chat/completions", raw, {"X-Gateway-Inference-Input-Attempt": "external"}) as response:
        payload = response.read()
        assert response.status == 200, (response.status, payload[:500])
        rid = response.headers["X-Request-Id"]
    target, wire, private_header = server.wire.get(timeout=5)
    assert target == expected_target and private_header is None, (target, expected_target, private_header)
    found = wait_for(lambda: lines(volume, rid), lambda events: "chat_requesting" in events and kind in events,
                     f"ingress and outbound capture for {rid}")
    (entry, entry_size), (out, out_size) = found["chat_requesting"], found[kind]
    stored = inference_bytes(out)
    assert inference_bytes(entry) == raw
    if kind == "send_to_provider":
        assert stored == wire
    else:
        delta = json.loads(stored)
        assert delta["sourceAttemptId"] == entry["attemptId"] != "external"
        assert delta["sha256"] == hashlib.sha256(wire).hexdigest() and delta["bytes"] == len(wire)
        assert len(stored) < len(wire)
    return (dict(requestId=rid, protocol=target, ingressBytes=len(raw), providerBytes=len(wire),
                 ingressLine=entry_size, outboundLine=out_size, outboundStoredBytes=len(stored), kind=kind),
            (entry, out, wire))


def sample(gateway, server, volume, length, expect_full):
    prompt = "hello" if length == 5 else "文A" * (length // 4)
    original = dict(model=PUBLIC_MODEL, messages=[dict(role="user", content=prompt)], max_tokens=8)
    kind = "send_to_provider" if expect_full or length == 5 else "send_to_provider_delta"
    stats, evidence = captured(gateway, server, volume, compact(original), "chat", kind)
    _, out, wire = evidence
    assert json.loads(wire)["messages"] == original["messages"]
    if kind == "send_to_provider_delta":
        delta = json.loads(inference_bytes(out))
        assert delta["set"] == {"model": "provider-model"}
        assert "文" not in str(delta)
        restored = {k: delta["set"].get(k, original.get(k)) for k in delta["fields"]}
        assert json.dumps(restored, ensure_ascii=False, separators=(",", ":")).encode() == wire
    return stats | {"promptBytes":len(prompt.encode())}, evidence


def conversion_catalog(env, settings):
    catalog = runtime_snapshot(env, settings)
    catalog["providers"].append({"id":"mock", "baseUrl":env["DEEPSEEK_BASE_URL"], "apiKeyEnv":"DEEPSEEK_API_KEY"})
    for target in ("messages", "gemini"):
        endpoint = "out-" + target
        profile = PROFILES[target]
        catalog["endpoints"].append({"id":endpoint, "providerId":"mock", "modelId":endpoint,
            "upstreamModel":"vendor-" + target, "enabled":True, "validationStatus":"passed", "maxOutputTokens":512,
            "protocols":[profile], "protocolConversions":{"openai-chat":profile}, "approvedProtocols":[profile,"openai-chat"],
            "requestProfiles":{}, "taskProtocols":[]})
        catalog["publications"].append({"publicModel":"public-" + target, "modelId":endpoint, "endpointIds":[endpoint],
            "requestProfiles":{}, "apiEndpoints":{"openai-chat":[endpoint]}})
    catalog["systemPromptPrefixes"] = [{"scope":"global", "target":"", "prefix":INSTRUCTION, "version":PROMPT_VERSION}]
    return catalog


def conversion_sample(gateway, server, volume, target, baseline):
    original = inputs("chat", False)
    original["model"] = "public-" + target
    prompt = ("sapphire customer text " + "文A" * 12800)
    original["messages"][0]["content"] = prompt
    schema = copy.deepcopy(original["tools"][0]["function"]["parameters"])
    schema["properties"]["ratio"] = {"type":"number", "minimum":"decimalPlaceholder", "description":"precise bounded ratio"}
    schema["$defs"] = {"note":{"type":"string"}}
    schema["properties"]["note"] = {"$ref":"#/$defs/note"}
    original["tools"][0]["function"]["parameters"] = schema
    raw = compact(original).replace(b'"decimalPlaceholder"', PRECISION)
    kind = "send_to_provider" if baseline else "send_to_provider_delta"
    stats, evidence = captured(gateway, server, volume, raw, target, kind)
    _, out, wire = evidence
    assert b'"$ref":"#/$defs/note"' in wire and INSTRUCTION.encode() in wire
    if not baseline:
        assert PRECISION in wire, (target, "provider wire rounded decimal")
        stored = inference_bytes(out)
        delta = json.loads(stored)
        assert delta["refs"] and "template" in delta and "sapphire" not in stored.decode()
    return stats | {"promptBytes":len(prompt.encode()), "exactDecimal":PRECISION in wire}, evidence


def verify_sink(mode, control, admin, session, team, user, key, submit, wait_for_collection):
    """Exercise retries and missing/late originals through the real PG, ES push and Filebeat reader."""
    now = datetime.now(timezone.utc)
    rid = request_id(now)
    other_id = request_id(now - timedelta(seconds=1))
    original = {"model": "public", "messages": [{"role": "user", "content": "记录" * 1900}], "stripped": 2}
    instruction = {"role": "system", "content": "native orchard prefix"}
    actual = {"model": "vendor", "messages": [instruction, *original["messages"]], "max_tokens": 47}
    def encode(obj):
        return json.dumps(obj, ensure_ascii=False, separators=(",", ":")).encode()

    # The wire digest must remain valid after Jackson reads a decimal outside IEEE-754 precision.
    tail = b',"temperature":0.123456789012345678901234567891}'
    raw, wire = encode(original)[:-1] + tail, encode(actual)[:-1] + tail
    original, actual = json.loads(raw), json.loads(wire)
    patch = dict(sourceAttemptId="first", outboundModel="vendor", bytes=len(wire),
                 sha256=hashlib.sha256(wire).hexdigest(), fields=list(actual), removed=["stripped"],
                 set=dict(model="vendor", max_tokens=47),
                 arrays={"messages":{"at":0, "remove":0, "items":[instruction]}})

    def record(role, attempt, kind, body):
        return dict(schemaVersion=2, service=role, event=kind, requestId=rid, attemptId=attempt, timestamp=now.isoformat(),
                    eventIndex=0, piece=0, complete=True, body=base64.b64encode(body).decode())

    source = record("gateway", "first", "chat_requesting", raw)
    delta = record("protocol", "retry", "send_to_provider_delta", encode(patch))
    corrupt = record("protocol", "wrong-digest", "send_to_provider_delta", encode(dict(patch, sha256="0" * 64)))
    owner = dict(schemaVersion=2, service="gateway", event="gateway_request_finished", requestId=rid, attemptId="retry",
                 timestamp=now.isoformat(), keyId=key, teamId=team, userId=user, api="chat/completions", httpStatus=200)
    submit("gateway", "trace", [owner], "prompt-owner")
    submit("gateway", "inference", [dict(source, requestId=other_id)], "prompt-other-id")
    submit("protocol", "inference", [delta, corrupt], "prompt-changes")
    submit("protocol", "inference", [delta], "prompt-replay")
    wait_for_collection(rid, 2)
    admin_path = f"/admin/observability/requests/{rid}/inference"

    def outbound():
        return {item["attemptId"]: item for item in read_pages(control, admin_path, admin, limit=13)
                if item["event"] == "send_to_provider"}

    waiting = wait_for(outbound, lambda rows: len(rows) == 2, f"{mode} prompt references to arrive", timeout=150)
    assert all(row["captureStatus"] == "source_unavailable" and not row["complete"] and "payload" not in row
               and row["outboundChanges"]["set"]["model"] == "vendor" for row in waiting.values())
    middle = len(raw) // 2
    first = dict(source, body=base64.b64encode(raw[:middle]).decode(), complete=False)
    last = dict(source, body=base64.b64encode(raw[middle:]).decode(), piece=1)
    # Independent sources and rotated segments may arrive out of order. The second half alone cannot prove anything.
    submit("gateway", "inference", [last], "prompt-last")
    submit("gateway", "inference", [first], "prompt-first")
    final = wait_for(outbound, lambda rows: rows.get("retry", {}).get("captureStatus") == "verified",
                     f"{mode} to restore exact provider body", timeout=150)
    assert len(final) == 2 and final["retry"]["logText"].encode() == wire and final["retry"]["payload"] == actual
    assert final["wrong-digest"]["captureStatus"] == "digest_mismatch" and "payload" not in final["wrong-digest"]

    def search(word):
        query = urlencode(history_bounds() | {"keyword": word, "teamId": team, "keyId": key})
        result = call(control, "GET", "/admin/observability/requests?" + query, admin)
        return {row["requestId"] for row in result["items"]}

    seam = '"model":"vendor","messages":'
    assert (rid in search(seam)) == (mode == "pg"), (mode, seam)
    for word in ("记录", "vendor", "47", "native orchard prefix"):
        assert rid in search(word), (mode, word)
    assert rid not in search('"sourceAttemptId"'), mode
    portal = f"/portal/v1/api/account/teams/{team}/inference-logs/{rid}"
    _, visible = wait_for(lambda: get_json(control, portal, {"Authorization": "Bearer " + session}),
                          lambda response: response[0] == 200 and bool(response[1].get("events")),
                          f"{mode} portal owner", timeout=150)
    assert [row["event"] for row in visible["events"]] == ["chat_requesting"] and visible["events"][0]["payload"] == original
    return portal


def verify_wire(mode, control, admin, session, team, user, key, submit, es, prefix, samples, query_db):
    for n, (stats, (source, out, wire)) in enumerate(samples):
        rid, target = stats["requestId"], stats["protocol"]
        delta_bytes = inference_bytes(out)
        delta = json.loads(delta_bytes)
        owner = dict(schemaVersion=2, service="gateway", event="gateway_request_finished", requestId=rid,
                     attemptId=out["attemptId"], timestamp=out["timestamp"], keyId=key, teamId=team, userId=user,
                     api="chat/completions", httpStatus=200)
        submit("gateway", "trace", [owner], f"wire-owner-{n}")
        submit("protocol", "inference", [out], f"wire-delta-{n}")
        path = f"/admin/observability/requests/{rid}/inference"

        def current(attempt=out["attemptId"]):
            return next((row for row in read_pages(control, path, admin, limit=256)
                         if row["event"] == "send_to_provider" and row["attemptId"] == attempt), {})

        wait_for(current, lambda row: row.get("captureStatus") == "source_unavailable",
                 f"{mode} {target} pending original", timeout=150)
        submit("gateway", "inference", [source], f"wire-source-{n}")
        submit("protocol", "inference", [out], f"wire-replay-{n}")
        final = wait_for(current, lambda row: row.get("captureStatus") == "verified",
                         f"{mode} {target} byte-for-byte restoration", timeout=150)
        assert final["logText"].encode() == wire and hashlib.sha256(wire).hexdigest() == delta["sha256"]
        mine = f"/portal/v1/api/account/teams/{team}/inference-logs/{rid}"
        portal = read_pages(control, mine, session, limit=3)
        assert [row["event"] for row in portal] == ["chat_requesting"]

        def search(word):
            bounds = history_bounds() | {"keyword":word, "teamId":team, "keyId":key}
            rows = call(control, "GET", "/admin/observability/requests?" + urlencode(bounds), admin)["items"]
            return rid in {row["requestId"] for row in rows}

        words = ["文", "provider-model"] if target == "chat" else ["sapphire customer text", INSTRUCTION, "weather"]
        # The native Gemini model is the HTTP path, so its literal is in the ES metadata, outside the PG wire body.
        if target != "chat" and (target != "gemini" or mode != "pg"):
            words.append("vendor-" + target)
        for word in words:
            assert search(word), (mode, target, word)
        for metadata in ("sourceAttemptId", delta["sha256"], "removed", "refs"):
            assert not search(metadata), (mode, target, metadata)
        if target == "gemini":
            changed = dict(delta, sha256="0" * 64)
            body = base64.b64encode(compact(changed)).decode()
            damaged_record = dict(out, attemptId="damaged-proof", body=body)
            damaged_record.pop("bodyEncoding", None)
            submit("protocol", "inference", [damaged_record], "wire-corrupt")
            damaged = wait_for(lambda: current("damaged-proof"), lambda row: row.get("captureStatus") == "digest_mismatch",
                               f"{mode} to reject corrupt template digest", timeout=150)
            assert "payload" not in damaged and not damaged["complete"]
        if mode == "pg":
            # Both identifiers in this fixture are generated by the Gateway. A duplicate yields a second hex value.
            evidence = query_db(f"""SELECT encode(body,'hex') FROM report_inference_piece WHERE request_id='{rid}'
                AND attempt_id='{out["attemptId"]}' AND event_name='send_to_provider_delta'""")
            assert evidence.strip() == delta_bytes.hex()
            continue
        if target != "chat":
            assert search(PROFILES[target]), (mode, target, PROFILES[target])
        query = {"bool":{"filter":[{"term":{"requestId":rid}}, {"term":{"event":"send_to_provider_delta"}}],
                         "must_not":[{"term":{"attemptId":"damaged-proof"}}]}}

        def documents():
            hits = call(es, "POST", f"/{prefix}-inference-*/_search", body={"size":2, "query":query})
            return [hit["_source"] for hit in hits["hits"]["hits"]]

        docs = wait_for(documents, bool, "outbound differences physically indexed")
        assert len(docs) == 1
        archived = docs[0]
        assert archived["utf8"].encode() == delta_bytes and archived["bodyPhraseReady"] is True
        values = archived["logText"]
        assert isinstance(values, list) and delta["outboundModel"] in values
        assert delta["sourceAttemptId"] not in values and delta["sha256"] not in values
        assert not any("sapphire customer text" in v or "文A" in v for v in values)
        if target != "chat":
            assert INSTRUCTION in values and PROFILES[target] in values
        if n == len(samples) - 1:
            copies = [dict(out, attemptId=f"indexed-extra-{i}") for i in range(129)]
            submit("protocol", "inference", copies, "indexed-extra")
            wait_for(lambda: call(es, "POST", f"/{prefix}-inference-*/_count", body={"query":query})["count"],
                     lambda count: count == 130, "129 additional indexed references", timeout=150)
            # A miss against these 130 attempts used to exceed the 128-row JVM reconstruction limit.
            assert not search("nophraseforthisindexedrequest")
    return mine


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jars", type=Path, default=ROOT)
    parser.add_argument("--baseline", action="store_true", help="Run historical jars and require full outbound JSONL.")
    parser.add_argument("--remote", action="store_true", help="Run Gateway and Protocol as separate JVMs.")
    parser.add_argument("--keyword", action="store_true", help="Check the producer format used for Elasticsearch phrase search.")
    parser.add_argument("--stores", action="store_true", help="Replay the same provider wire through PG, ES push and Filebeat/Logstash.")
    parser.add_argument("--output", type=Path, help="Directory for process logs, JSONL, measurements and test evidence.")
    args = parser.parse_args()
    chat_chain_smoke.ROOT = args.jars.resolve()
    directory = args.output.resolve() if args.output else Path(tempfile.mkdtemp(prefix="outbound-prompt-", dir=ROOT / "logs"))
    directory.mkdir(parents=True, exist_ok=True)
    volume = directory / "events"
    print(directory, flush=True)
    with ExitStack() as stack:
        server = stack.enter_context(provider())
        config = {"GATEWAY_CHAT_MODEL": PUBLIC_MODEL, "GATEWAY_CHAT_ENDPOINT": "ds-flash",
                  "DEEPSEEK_BASE_URL": f"http://{HOST}:{server.server_port}", "DEEPSEEK_MODEL": "provider-model",
                  "DEEPSEEK_API_KEY": secrets.token_urlsafe(20), "ZOOWAY_LOG_DIR": str(volume)}
        if args.keyword or args.stores:
            config["CONTROL_INFERENCE_KEYWORD_SEARCH"] = "true"
            config["ZOOWAY_LOG_REPORT_MODE"] = "pull"
        if args.remote:
            protocol = stack.enter_context(service("protocol", config, directory))
            config.update(GATEWAY_PROTOCOL_MODE="remote", GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}")
        gateway = stack.enter_context(service("gateway", config, directory))
        wait_for_model_key(gateway, FIXTURE_CREDENTIALS[gateway], [PUBLIC_MODEL])
        measured = [sample(gateway, server, volume, length, args.baseline) for length in (5, 10240, 51200)]
    conversion = directory / "converted"
    conversion.mkdir()
    with ExitStack() as stack:
        server = stack.enter_context(provider())
        stack.enter_context(patch("runtime_catalog_fixture.runtime_snapshot", conversion_catalog))
        handle = CatalogHandler.control_fixture

        def opted_in(handler):
            if handler.path == "/internal/accounts/access":
                for key in handler.server.access["keys"].values():
                    key["allowProtocolConversion"] = True
            return handle(handler)

        stack.enter_context(patch.object(CatalogHandler, "control_fixture", opted_in))
        cfg = {"DEEPSEEK_BASE_URL":f"http://{HOST}:{server.server_port}", "DEEPSEEK_API_KEY":secrets.token_urlsafe(20),
               "ZOOWAY_LOG_DIR":str(conversion / "events")}
        if args.keyword or args.stores:
            cfg.update(CONTROL_INFERENCE_KEYWORD_SEARCH="true", ZOOWAY_LOG_REPORT_MODE="pull")
        if args.remote:
            protocol = stack.enter_context(service("protocol", cfg, conversion))
            cfg.update(GATEWAY_PROTOCOL_MODE="remote", GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}")
        gateway = stack.enter_context(service("gateway", cfg, conversion))
        wait_for_model_key(gateway, FIXTURE_CREDENTIALS[gateway], ["public-messages", "public-gemini"])
        for target in ("messages", "gemini"):
            measured.append(conversion_sample(gateway, server, conversion / "events", target, args.baseline))
    output = json.dumps([row for row, _ in measured], indent=2)
    (directory / "sizes.json").write_text(output, encoding="utf-8")
    for stats, (_, _, wire) in measured:
        (directory / (stats["requestId"] + ".wire")).write_bytes(wire)
    print(output)
    if args.stores:
        from capture_pipeline_smoke import verify_sink as verify_stores
        from inference_transition_smoke import elasticsearch
        with elasticsearch(directory) as es:
            for mode in ("pg", "push", "pull"):
                verify_stores(directory / mode, mode, es, (), outbounds=measured[2:])
                print(mode, "outbound storage and search verified", flush=True)


if __name__ == "__main__":
    main()
