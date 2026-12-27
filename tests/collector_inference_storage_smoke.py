"""Read real Filebeat/Logstash output with keyword search disabled and with buffered Unicode boundaries."""
import base64
import gzip
import json
import hashlib
import secrets
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode
from unittest.mock import patch

from accounts_smoke import call, postgres
from chat_chain_smoke import HOST, ROOT, service
from collector_pull_smoke import start_collectors, write_segment
from inference_transition_smoke import elasticsearch
from local_mode_smoke import wait_for
from smoke_cluster import ClusterCase, SharedLast, share_cluster


class FullCaptureCollector(ClusterCase, unittest.TestCase):
    def empty_index_family(self, work, prefix):
        # The collector installs templates per UUID prefix. Only the ES process
        # may survive a case. Each volume, collector project and PG remains local.
        if not self.reusing:
            self.cluster.es = self.cluster.stack.enter_context(elasticsearch(work))
            self.cluster.logs = work
        print(f"Collector {work.name}, ES evidence {self.cluster.logs}", flush=True)
        es = self.cluster.es
        resolved = call(es, "GET", f"/_resolve/index/{prefix}-*?expand_wildcards=all")
        for kind in ("indices", "aliases", "data_streams"):
            self.assertEqual([], resolved[kind], kind)
        for kind in ("index_template", "component_template"):
            # Elasticsearch 9.5 returns 404 *and* an empty list for unmatched template names.
            templates = call(es, "GET", f"/_{kind}/{prefix}-*", expect=404)
            self.assertEqual([], templates[kind + "s"], kind)
        for family in ("inference", "audit", "requests", "archive", "customer-rates", "state"):
            name = f"{prefix}-{family}" + ("" if family == "state" else "-2026-01-01")
            self.assertEqual({}, call(es, "POST", "/_index_template/_simulate_index/" + name))
        print(f"Verified empty index family and no matching template: {prefix}", flush=True)
        return es

    @share_cluster
    def test_outbound_changes_index_only_actual_values_and_keep_original_bytes(self):
        work = ROOT / "logs/collector-outbound" / uuid.uuid4().hex[:12]
        spool = work / "volume/pull"
        spool.mkdir(parents=True)
        with ExitStack() as stack:
            prefix = "pull-delta-" + uuid.uuid4().hex[:10]
            es = self.empty_index_family(work, prefix)
            start_collectors(stack, spool, es, "", prefix=prefix)
            stamp = datetime.now(timezone(timedelta(hours=8)))
            rid = str(uuid.UUID(int=(int(stamp.timestamp() * 1000) << 80) | (7 << 76) | (2 << 62) | 1))
            head = dict(schemaVersion=2, service="protocol", event="send_to_provider_delta", eventIndex=0,
                        requestId=rid, piece=0, complete=True, timestamp=stamp.isoformat())
            patch_body = ('{"sourceAttemptId":"privateorigin","outboundModel":"samewire","sha256":"digestonly",'
                          '"fields":["neverindex"],"removed":["onlyremoved"],'
                          '"set":{"numberkey":1.20000000000000000011,"scale":0.1234500,"exponent":1.00e-15,"flat":{"somekey":"adjusted value"}},'
                          '"arrays":{"messages":{"at":0,"remove":21,"items":[{"content":"前置 指令"}]}}}').encode()
            cross_body = ('{"sourceAttemptId":"privateorigin","outboundModel":"crosswire","sha256":"digestonly",'
                          '"inboundProtocol":"inboundnative","outboundProtocol":"targetnative",'
                          '"template":{"system":"跨协议 指令","messages":[null],"enabled":false},'
                          '"refs":[{"to":["messages",0],"from":["pathonly"]}]}').encode()
            root_body = b'{"outboundModel":"rootwire","inboundProtocol":"rootincoming","outboundProtocol":"rootoutgoing","template":null,"refs":[{"to":[],"from":["rootpathonly"]}]}'
            cut = patch_body.index("前".encode()) + 1
            raw = [patch_body, cross_body, root_body, patch_body[:cut], patch_body[cut:]]
            trials = [("same", 0, True), ("cross", 0, True), ("root", 0, True), ("old", 0, False), ("old", 1, True)]
            rows = [dict(head, attemptId=a, piece=p, complete=c, body=base64.b64encode(value).decode("ascii"))
                    for (a, p, c), value in zip(trials, raw)]
            write_segment(spool / "protocol/pod/inference.fixture.jsonl", rows)
            target = f"/{prefix}-inference-{stamp.date()}/_search?allow_no_indices=true&ignore_unavailable=true"
            def search(query):
                try:
                    return call(es, "POST", target, body={"size": 10, "query": query})["hits"]["hits"]
                except AssertionError as error:
                    if "got 503" not in str(error):
                        raise
                    return []  # The very first _search can race allocation of the new primary.
            hits = wait_for(lambda: search({"term": {"requestId": rid}}), lambda h: len(h) == len(raw),
                            "outbound delta pieces in Elasticsearch", timeout=120)
            bodies = {(h["_source"]["attemptId"], h["_source"]["piece"]): h["_source"] for h in hits}
            for (attempt, piece, _), expected in zip(trials, raw):
                doc = bodies[attempt, piece]
                captured = doc["utf8"].encode() if "utf8" in doc else base64.b64decode(doc["body"], validate=True)
                self.assertEqual(expected, captured)
                self.assertEqual(attempt != "old", doc["bodyPhraseReady"])
                self.assertEqual(attempt != "old", doc.get("deltaValuesIndexed", False))
            self.assertEqual(["samewire","1.20000000000000000011","0.1234500","1.00e-15","adjusted value","前置 指令"], bodies["same",0]["logText"])
            self.assertEqual(["crosswire","inboundnative","targetnative","跨协议 指令","false"], bodies["cross",0]["logText"])
            self.assertEqual(["rootwire","rootincoming","rootoutgoing"], bodies["root",0]["logText"])
            for term in ["前置 指令", "adjusted value", "targetnative", "跨协议 指令", "1.20000000000000000011"]:
                self.assertEqual(1, len(search({"match_phrase": {"bodyPhrase": term}})), term)
            for term in ["digestonly","sourceAttemptId","privateorigin","sha256","removed","onlyremoved","numberkey","refs","pathonly","rootpathonly","messages","1.20000000000000000012"]:
                self.assertFalse(search({"match_phrase": {"bodyPhrase": term}}), term)

    def test_fresh_collector_installs_the_selected_analyzer_before_the_first_daily_index(self):
        work = ROOT / "logs" / "collector-body-search" / uuid.uuid4().hex[:12]
        spool = work / "volume/pull"
        spool.mkdir(parents=True)
        with ExitStack() as stack:
            es = stack.enter_context(elasticsearch(work))
            prefix = "collector-cjk-" + uuid.uuid4().hex[:10]
            with patch.dict("os.environ", CONTROL_ELASTICSEARCH_TEXT_ANALYZER="cjk"):
                start_collectors(stack, spool, es, "", prefix=prefix)
            settings = call(es, "POST", f"/_index_template/_simulate_index/{prefix}-inference-2026-01-01")
            mapped = settings["template"]["mappings"]["properties"]
            self.assertEqual("cjk", mapped["logText"]["analyzer"])
            self.assertEqual("frames.logText", mapped["frames"]["properties"]["bodyPhrase"]["path"])
            for family, count in (("inference",3),("audit",2),("requests",1),("archive",1),("customer-rates",1),("state",1)):
                name = f"{prefix}-{family}" + ("" if family == "state" else "-2026-01-01")
                template = call(es,"POST","/_index_template/_simulate_index/" + name)["template"]
                self.assertEqual(count,int(template["settings"]["index"]["number_of_shards"]), family)
                self.assertNotIn("number_of_replicas",template["settings"]["index"])
                self.assertEqual(family=="inference","logText" in template["mappings"]["properties"], family)

    @share_cluster
    def test_phrase_postings_and_original_bytes_survive_unordered_utf8_pieces(self):
        work = ROOT / "logs" / "collector-body-search" / uuid.uuid4().hex[:12]
        spool = work / "volume/pull"
        spool.mkdir(parents=True)
        with ExitStack() as stack:
            prefix = "collector-phrase-" + uuid.uuid4().hex[:10]
            es = self.empty_index_family(work, prefix)
            fixed = prefix + "-inference"
            call(es, "PUT", "/" + fixed, body={"mappings": {"properties": {"logText": {"type": "wildcard"}}}})
            start_collectors(stack, spool, es, "", prefix=prefix)
            stamp = datetime.now(timezone(timedelta(hours=8)))
            day = stamp.date()
            index = fixed + "-" + str(day)
            rid = str(uuid.UUID(int=(int(stamp.timestamp() * 1000) << 80) | (7 << 76) | (2 << 62) | 123))
            phrase = "𠀀" * 255 + "终"
            encoded = phrase.encode()
            limit = 192 * 1024
            left = b" " * (limit - len(encoded) + 1) + encoded[:-1]
            right = encoded[-1:] + " 网关 Gateway 超时".encode()
            head = dict(schemaVersion=2, service="gateway", event="chat_requesting", requestId=rid,
                        attemptId="try", eventIndex=0, timestamp=stamp.isoformat())
            b64 = lambda value: base64.b64encode(value).decode("ascii")
            first = dict(head, piece=0, body=b64(left), complete=False)
            last = dict(head, piece=1, body=b64(right), complete=True, searchPrefix=b64(b" " + encoded[:-1]))
            path = spool / "gateway" / "node"
            compressed = dict(first, body=b64(gzip.compress(left, compresslevel=1)), bodyEncoding="gzip")
            write_segment(path / "inference.reverse.jsonl", [last, compressed])
            rejected = [dict(first, bodyEncoding="unknown", piece=10),
                        dict(compressed, piece=11, body=b64(gzip.compress(left + b"x", compresslevel=1))),
                        dict(compressed, piece=12, body=b64(gzip.compress(left)[:-1]))]
            write_segment(path / "inference.invalid.jsonl", rejected)
            write_segment(path / "trace.summary.jsonl", [dict(head, event="gateway_request_finished",
                httpStatus=200, durationMs=20, api="chat/completions", publicModel="mock")])
            target = f"/{index}/_search?allow_no_indices=true&ignore_unavailable=true"
            def matches(word):
                try:
                    return call(es, "POST", target, body={"version": True, "query": {"match_phrase": {"bodyPhrase": word}}})["hits"]["hits"]
                except AssertionError as error:
                    if "got 503" not in str(error):
                        raise
                    return []  # The first search can race allocation of the new primary.
            found = wait_for(lambda: matches(phrase), lambda hits: len(hits) == 1, "entire 256-scalar phrase across a split UTF-8 character", timeout=120)
            self.assertEqual(1, found[0]["_source"]["piece"])
            self.assertEqual(1, len(matches("网关 gateway 超时")))
            def request_pieces(request_id):
                query = {"version": True, "query": {"term": {"requestId": request_id}}, "sort": ["piece"]}
                return call(es, "POST", target, body=query)["hits"]["hits"]
            wait_for(lambda: request_pieces(rid),lambda hits:len(hits)==2,"gzip and legacy pieces visible before replay",timeout=60)
            marker = dict(first,requestId=str(uuid.UUID(int=uuid.UUID(rid).int+2)),body=b64(b"replay"),complete=True)
            write_segment(path / "inference.replay.jsonl", [first, last, marker])
            wait_for(lambda: request_pieces(marker["requestId"]),bool,"legacy replay reached ES",timeout=60)
            rows = request_pieces(rid)
            self.assertEqual([1, 1], [hit["_version"] for hit in rows])
            original = bytearray()
            for hit in rows:
                raw = hit["_source"]
                self.assertTrue(raw["bodyPhraseReady"])
                self.assertFalse({"body", "bodyEncoding", "searchPrefix", "utf8"} & raw.keys())
                reconstructed = raw["logText"].encode() + base64.b64decode(raw.get("bodyTail", ""))
                original.extend(reconstructed[raw.get("prefixBytes", 0):])
            self.assertEqual(hashlib.sha256(left + right).hexdigest(), hashlib.sha256(original).hexdigest())
            invalid_utf8 = b"\xff\x00" * 800
            binary = dict(head,requestId=str(uuid.UUID(int=uuid.UUID(rid).int+1)),piece=0,complete=True,
                          bodyEncoding="gzip",body=b64(gzip.compress(invalid_utf8,compresslevel=1)))
            write_segment(path / "inference.binary.jsonl", [binary])
            (saved,) = wait_for(lambda: call(es,"POST",target,body={"query":{"term":{"requestId":binary["requestId"]}}})
                                ["hits"]["hits"],bool,"original binary bytes in ES",timeout=60)
            self.assertNotIn("bodyEncoding",saved["_source"])
            self.assertEqual(invalid_utf8,base64.b64decode(saved["_source"]["body"],validate=True))
            bad_ids = [hashlib.sha256(json.dumps(row, ensure_ascii=False).encode()).hexdigest() for row in rejected]
            wait_for(lambda: call(es,"POST",f"/{prefix}-audit-*/_count?allow_no_indices=true&ignore_unavailable=true",
                                  body={"query":{"ids":{"values":bad_ids}}})["count"], lambda n:n==len(bad_ids),
                     "invalid inference encodings recorded separately by the collector",timeout=60)
            current = call(es, "GET", f"/{index}/_mapping")[index]["mappings"]["properties"]
            legacy = call(es, "GET", f"/{fixed}/_mapping")[fixed]["mappings"]["properties"]
            self.assertEqual("text", current["logText"]["type"])
            self.assertEqual("standard", current["logText"]["analyzer"])
            self.assertEqual("logText.phrase", legacy["bodyPhrase"]["path"])
            db, _, _ = stack.enter_context(postgres(retain_on_failure=work))
            admin = secrets.token_urlsafe(32)
            config = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=secrets.token_urlsafe(32),
                          CONTROL_OBSERVABILITY_MODE="elk", ZOOWAY_LOG_REPORT_MODE="pull",
                          CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{es}", CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix,
                          CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL="1s")
            ctl = stack.enter_context(service("control", config, work))
            query = urlencode({"from":(stamp-timedelta(minutes=1)).isoformat(), "to":(stamp+timedelta(minutes=1)).isoformat(),
                               "keyword":phrase})
            items = wait_for(lambda: call(ctl, "GET", "/admin/observability/requests?" + query, admin)["items"],
                             lambda rows: any(row["requestId"] == rid for row in rows), "Control search of collector rows")
            self.assertEqual([rid], [row["requestId"] for row in items])
            (work / "result.json").write_text(json.dumps({"keywordScalars": len(phrase), "pieceBytes": [len(left),len(right)],
                "sha256": hashlib.sha256(original).hexdigest(), "adminSearch": rid, "indices": [index, fixed]}), encoding="utf-8")

    @share_cluster
    def test_single_copy_and_immutable_cross_midnight_replay(self):
        work = ROOT / "logs/collector-body-storage" / uuid.uuid4().hex[:12]
        spool = work / "volume/pull"
        spool.mkdir(parents=True)
        with ExitStack() as stack:
            prefix = "collector-body-" + uuid.uuid4().hex[:10]
            es = self.empty_index_family(work, prefix)
            start_collectors(stack,spool,es,"",prefix=prefix,keyword=False)
            midnight = datetime.now(timezone(timedelta(hours=8))).replace(hour=0,minute=0,second=0,microsecond=0)
            before = midnight-timedelta(seconds=1)
            request = str(uuid.UUID(int=(int(before.timestamp()*1000)<<80) | (7<<76) | (2<<62) | 123))
            text = "首个输出 [*?]"
            encoded = base64.b64encode(text.encode()).decode()
            frame = dict(schemaVersion=2, service="protocol", event="sse_chunk", requestId=request, attemptId="try",
                         eventIndex=0,piece=0,complete=True,timestamp=before.isoformat(),body=encoded,output=encoded)
            folder = spool/"protocol"/"node"
            write_segment(folder/"inference.first.jsonl",[frame, dict(frame,eventIndex=1)])
            write_segment(folder/"inference.retry.jsonl",[dict(frame,timestamp=midnight.isoformat()),dict(frame,eventIndex=2)])
            path = f"/{prefix}-inference-*/_search?allow_no_indices=true&ignore_unavailable=true"
            def hits():
                try:
                    return call(es,"POST",path,body={"version":True,"query":{"term":{"requestId":request}}})["hits"]["hits"]
                except AssertionError as error:
                    if "got 503" not in str(error):
                        raise
                    return []  # A new index name can appear before its primary shard is assigned.
            docs = wait_for(hits,lambda rows:len(rows)==3,"three unique frames through the collector",timeout=120)
            expected_index = f"{prefix}-inference-{before.date()}"
            for row in docs:
                self.assertEqual(expected_index,row["_index"])
                self.assertEqual(1,row["_version"])
                body = row["_source"]
                self.assertEqual(text,body["utf8"])
                self.assertFalse({"body","logText","collectorState","sseBlock"} & body.keys())
            index = call(es,"GET",f"/{expected_index}/_mapping")[expected_index]
            self.assertNotIn("logText",index["mappings"]["properties"])
            settings = call(es,"GET",f"/{expected_index}/_settings/index.codec")[expected_index]
            self.assertEqual("best_compression",settings["settings"]["index"]["codec"])
            (work/"result.json").write_text(json.dumps({"frames":3,"versions":[r["_version"] for r in docs],
                "index":expected_index,"codec":"best_compression"},indent=2),encoding="utf-8")


if __name__ == "__main__":
    unittest.main(testLoader=SharedLast())
