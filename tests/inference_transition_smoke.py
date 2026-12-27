"""Read a single call and three split originals across both PostgreSQL / ES operating modes."""
import base64
import gzip
import hashlib
import json
import os
import secrets
import subprocess
import unittest
import uuid
from contextlib import ExitStack, contextmanager
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from urllib.parse import urlencode

from accounts_smoke import call, history_bounds, postgres
from archive_checks import original
from chat_chain_smoke import HOST, ROOT, service
from collector_pull_smoke import member
from http_report_smoke import transfer
from observability_backends_smoke import docker, ready


@contextmanager
def elasticsearch(work):
    if port := os.environ.get("INFERENCE_TEST_ELASTIC_PORT"):
        ready(int(port), "/_cluster/health?wait_for_status=yellow")
        yield int(port)
        return
    container = docker("run", "-d", "--rm", "--name", "llmgw-bodies-" + work.name,
                       "-p", "127.0.0.1::9200", "-e", "discovery.type=single-node", "-e", "xpack.security.enabled=false",
                       "-e", "ES_JAVA_OPTS=-Xms384m -Xmx384m -XX:ActiveProcessorCount=2",
                       "docker.elastic.co/elasticsearch/elasticsearch:9.5.5")
    try:
        port = int(docker("port", container, "9200").splitlines()[0].rsplit(":", 1)[1])
        ready(port, "/_cluster/health?wait_for_status=yellow")
        yield port
    except BaseException:
        (work / "elasticsearch-container.txt").write_text(container + "\n", encoding="utf-8")
        with (work / "elasticsearch.log").open("wb") as log:
            subprocess.run(["docker","logs", container],stdout=log,stderr=subprocess.STDOUT,timeout=20)
        raise
    else:
        docker("stop", "-t", "3", container)


class BodyTransition(unittest.TestCase):
    def test_one_request_and_multipart_originals_across_both_stores(self):
        work = ROOT / "logs" / "inference-transition" / uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Mixed body transition artifacts:", work, flush=True)
        with ExitStack() as stack:
            db, database, pg = stack.enter_context(postgres(retain_on_failure=work))
            es = stack.enter_context(elasticsearch(work))
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            config = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=secrets.token_urlsafe(32),
                          ZOOWAY_LOG_REPORT_TOKEN=token, CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{es}",
                          CONTROL_INFERENCE_KEYWORD_SEARCH="true",
                          CONTROL_ELASTICSEARCH_INDEX_PREFIX="transition-" + uuid.uuid4().hex[:10])
            (work / "elasticsearch-index.txt").write_text(f"{es} {config['CONTROL_ELASTICSEARCH_INDEX_PREFIX']}\n", encoding="utf-8")
            services = stack.enter_context(ExitStack())
            def launch(mode, label=None, **settings):
                log = work / (label or mode)
                log.mkdir()
                return services.enter_context(service("control", config | {"CONTROL_OBSERVABILITY_MODE":mode} | settings,
                                                      log, port=0, wait_ready=True))
            pg_control, es_control = launch("control"), launch("elk")
            def sql(statement):
                return pg("exec", database, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", "llm_gateway",
                          "-c", statement)
            team = call(pg_control, "POST", "/admin/accounts/teams", admin, {"name": "transition","billingMode":"POSTPAID"}, expect=201)["id"]
            user, session = member(pg_control, admin, team)
            _, colleague = member(pg_control, admin, team)
            key = call(pg_control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": "demo"}, expect=201)["id"]
            midnight = datetime.now().astimezone().replace(hour=0,minute=0,second=0,microsecond=0).astimezone(timezone.utc)
            start = midnight - timedelta(microseconds=2)
            issued = start - timedelta(seconds=30)
            # Index 1 is on the previous day; indices 2–5 are on the new day.
            rid = str(uuid.UUID(int=(int(issued.timestamp()*1000)<<80) | (7<<76) | (2<<62) | 123))
            aid = str(uuid.uuid4())
            base = dict(schemaVersion=2, requestId=rid, attemptId=aid, timestamp=start.isoformat(), api="chat/completions")
            owner = dict(base, service="gateway", teamId=team, userId=user, keyId=key)
            def send(port, stream, role, rows, label, status=204):
                data = b"".join(json.dumps(row, ensure_ascii=False).encode() + b"\n" for row in rows)
                uri = f"/internal/observability/logs/{role}/{label}/{stream}/" + hashlib.sha256(data).hexdigest()
                response, offset = transfer(port, "PUT", uri, token, 0, data, timeout=30)
                self.assertEqual(status, response)
                if status == 204:
                    self.assertEqual(len(data), offset)
            def sse(index, text, piece=0, complete=True):
                data = base64.b64encode(text).decode()
                return dict(base, service="protocol", event="sse_chunk", piece=piece, complete=complete, body=data, output=data,
                            eventIndex=index, timestamp=(start+timedelta(microseconds=index)).isoformat())
            def totals():
                return sql("""SELECT (SELECT count(*) FROM report_inference_piece),(SELECT count(*) FROM report_archive),
                                  (SELECT count(*) FROM report_archive_piece),(SELECT count(*) FROM report_trace_event)""")

            send(pg_control, "trace", "gateway", [dict(owner,event="gateway_request_finished",httpStatus=200)], "finish")
            send(pg_control, "inference", "protocol", [sse(3,b"three"), sse(1,b"one-",complete=False),
                                                       sse(4,b"bad") | {"attemptId":"failed"}], "old")
            old_cursor = sql(f"SELECT id FROM report_inference_frame WHERE request_id='{rid}' AND event_index=1")
            headers = []
            for kind in ("batch_upload","media_response","realtime_input"):
                head = dict(owner,event="archive_piece",api="files",archiveId=str(uuid.uuid4()),kind=kind)
                if kind.startswith("realtime_"):
                    head["frame"] = 0
                headers.append(head)
            def fragment(h, n, payload, final):
                return dict(h, piece=n, body=base64.b64encode(payload).decode(), complete=final)
            send(pg_control, "inference","gateway",[fragment(h,0,b"local-",False) for h in headers],"old-files")
            # Before daily indices, PostgreSQL also kept a locator for a raw ES document.
            fixed = config["CONTROL_ELASTICSEARCH_INDEX_PREFIX"] + "-inference"
            mappings = {field: {"type": "keyword"} for field in ("requestId","attemptId","event")}
            mappings.update(eventIndex={"type":"long"}, piece={"type":"long"}, timestamp={"type":"date_nanos"},
                            multipart={"type":"boolean"}, logText={"type":"wildcard"})
            call(es,"PUT","/"+fixed,body={"mappings":{"properties":mappings}})
            legacy_rid = str(uuid.UUID(int=uuid.UUID(rid).int + 77))
            legacy_marker = "旧索引 服务工单"
            send(pg_control,"trace","gateway",[dict(owner,requestId=legacy_rid,event="gateway_request_finished",httpStatus=200)],"legacy-summary")
            call(es,"PUT",f"/{fixed}/_doc/pre-phrase-record?refresh=wait_for",body=dict(base, requestId=legacy_rid,
                event="chat_requesting", service="gateway", eventIndex=0, piece=0, complete=True,
                storedBytes=len(legacy_marker.encode()), logText=legacy_marker),expect=201)
            daily = f"{fixed}-{issued.astimezone().date()}"
            today = f"{fixed}-{midnight.astimezone().date()}"
            # Two locators point to the fixed index and two only to dated indices. Replaying one ID
            # in each pair must neither hide its neighbor nor replace the original fixed-index bytes.
            legacy_chunks = [
                (5,"legacy-piece",b"legacy",fixed),
                (6,"legacy-second",b"second",fixed),
                (7,"daily-only",b"daily-first",daily),
                (8,"daily-second",b"daily-second",today),
            ]
            def locator_copy(index, doc_id, raw):
                encoded = base64.b64encode(raw).decode()
                call(es,"PUT",f"/{index}/_doc/{doc_id}?refresh=wait_for",body={"body":encoded,"output":encoded},expect=201)
            for n, doc_id, raw, index in legacy_chunks:
                locator_copy(index,doc_id,raw)
                occurred = sse(n,raw)["timestamp"]
                sql(f"""INSERT INTO report_inference_piece(request_id,attempt_id,event_name,event_index,piece,occurred_at,
                          elastic_id,stored_bytes,complete) VALUES ('{rid}','{aid}','sse_chunk',{n},0,'{occurred}',
                          '{doc_id}',{2*len(raw)},true)""")
            locator_copy(daily,"legacy-piece",b"different replay")
            locator_copy(today,"daily-only",b"daily-first")
            legacy_text = [raw.decode() for _,_,raw,_ in legacy_chunks]
            old_file = fragment(headers[0],0,b"local-",False)
            call(es,"PUT",f"/{fixed}/_doc/legacy-file?refresh=wait_for",body=old_file,expect=201)
            sql(f"""UPDATE report_archive_piece SET body=''::bytea,elastic_id='legacy-file'
                      WHERE archive_id='{headers[0]["archiveId"]}' AND piece=0""")
            initial = totals()
            new = [sse(1,b"remote",1),sse(2,b"two"),sse(3,b"three")]
            send(es_control, "inference","protocol",new,"es")
            send(es_control, "inference","protocol",new,"replay")
            send(es_control, "inference","gateway",[fragment(h,1,b"remote",True) for h in headers],"es-files")
            self.assertEqual(initial,totals())
            indices = call(es,"POST",f"/{fixed}-*/_search",body={"size":0,"query":{"term":{"requestId":rid}},
                           "aggs":{"days":{"terms":{"field":"_index"}}}})["aggregations"]["days"]["buckets"]
            self.assertEqual([f"{fixed}-{issued.astimezone().date()}"],[item["key"] for item in indices])
            path = f"/admin/observability/requests/{rid}"
            mine = f"/portal/v1/api/account/teams/{team}/inference-logs/{rid}"
            for ctl in (es_control, pg_control):
                whole = call(ctl, "GET", path+"/inference", admin)
                self.assertEqual(["one-remote","two","three","bad"]+legacy_text,[x["logText"] for x in whole["events"]])
                self.assertTrue(all(x["complete"] for x in whole["events"]))
                matched = call(ctl,"GET","/admin/observability/requests?"+urlencode(history_bounds() | {"keyword":"one-remote"}),admin)
                self.assertIn(rid,[item["requestId"] for item in matched["items"]])
                old = call(ctl,"GET","/admin/observability/requests?"+urlencode(history_bounds() | {"keyword":legacy_marker}),admin)
                self.assertIn(legacy_rid,[item["requestId"] for item in old["items"]])
                cursor = call(ctl, "GET", path+"/inference?limit=1", admin)["nextCursor"]
                for anchor in (cursor,old_cursor):
                    page = call(ctl,"GET",path+"/inference?"+urlencode({"after":anchor,"limit":1}),admin)
                    self.assertEqual(["two"],[x["logText"] for x in page["events"]])
                own = call(ctl, "GET", mine, session)["events"]
                self.assertEqual(["one-remote","two","three"]+legacy_text,[r["sseDelta"] for r in own])
                self.assertTrue(all("logText" not in r for r in own))
                call(ctl,"GET",mine,colleague,expect=404)
                items = call(ctl,"GET",path+"/archives",admin)["items"]
                self.assertEqual(3,len(items))
                for item in items:
                    self.assertEqual(b"local-remote",original(ctl,admin,item))
                own_list = f"/portal/v1/api/account/teams/{team}/archives?"
                self.assertFalse(call(ctl,"GET",own_list+urlencode({"requestId":rid}),colleague)["items"])
            call(pg_control,"PUT","/portal/v1/api/account/me/inference-visibility",session,{"visible":False},expect=204)
            call(es_control,"GET",mine,session,expect=404)
            call(es_control,"GET",f"/portal/v1/api/account/teams/{team}/archives/{headers[0]['archiveId']}/content",
                 session,expect=404)
            many = str(uuid.UUID(int=uuid.UUID(rid).int+1))
            reversed_frames = [sse(index,b"x") | {"requestId":many} for index in range(300,0,-1)]
            with ThreadPoolExecutor(max_workers=2) as pool:
                writes = [pool.submit(send,es_control,"inference","protocol",reversed_frames[j::2],f"partial-{j}") for j in range(2)]
                for pending in writes:
                    pending.result()
            send(es_control,"inference","protocol",reversed_frames,"full-replay")
            block_query = {"term":{"requestId":many}}
            def saved_blocks():
                raw = call(es,"POST",f"/{fixed}-*/_search",body={"size":20,"version":True,"query":block_query})["hits"]["hits"]
                return {r["_id"]:(r["_version"], r["_source"]["frameCount"]) for r in raw}
            blocks = saved_blocks()
            self.assertEqual(5,len(blocks))
            self.assertEqual(300,sum(size for _,size in blocks.values()))
            send(es_control,"inference","protocol",reversed_frames[::2],"replay-even")
            send(es_control,"inference","protocol",reversed_frames[1::2],"replay-odd")
            self.assertEqual(blocks,saved_blocks())
            frames = f"/admin/observability/requests/{many}/inference"
            page = call(es_control,"GET",frames,admin)
            self.assertEqual(list(range(1,257)),[r["sseIndex"] for r in page["events"]])
            rest = call(es_control,"GET",frames+"?"+urlencode({"after":page["nextCursor"]}),admin)
            self.assertEqual(list(range(257,301)),[r["sseIndex"] for r in rest["events"]])
            self.assertIsNone(rest["nextCursor"])
            single_page = call(es_control,"GET",frames+"?limit=512",admin)
            self.assertEqual(list(range(1,301)),[r["sseIndex"] for r in single_page["events"]])
            times = [datetime.fromisoformat(r["timestamp"].replace("Z","+00:00")) for r in single_page["events"]]
            self.assertEqual([start+timedelta(microseconds=i) for i in range(1,301)],times)
            self.assertIsNone(single_page["nextCursor"])
            self.assertEqual(initial,totals())
            send(es_control, "inference","gateway",[fragment(headers[0],0,b"conflict",False)],"old-conflict",422)
            # The previous PG manifest ceases to be queryable. ES still honors the original first receipt.
            media = headers[1]
            original_at = next(item["archivedAt"] for item in items if item["id"] == media["archiveId"])
            send(es_control,"inference","gateway",[fragment(media,0,b"local-",False)],"media-identical")
            sql(f"UPDATE report_archive SET deleted=true WHERE id='{media['archiveId']}'")
            item = next(r for r in call(es_control,"GET",path+"/archives",admin)["items"] if r["id"] == media["archiveId"])
            self.assertEqual(original_at,item["archivedAt"])
            self.assertEqual(b"local-remote", original(es_control,admin,item))
            manifests = config["CONTROL_ELASTICSEARCH_INDEX_PREFIX"] + "-archive-*"
            saved = call(es,"POST",f"/{manifests}/_search",body={"_source":["archivedAt","previouslyArchivedAt"],
                         "query":{"bool":{"filter":[{"term":{"archiveId":media["archiveId"]}},
                                                    {"term":{"event":"archive_manifest"}}]}}})["hits"]["hits"]
            self.assertEqual(1,len(saved))
            self.assertEqual(original_at,saved[0]["_source"]["archivedAt"])
            self.assertEqual(original_at,saved[0]["_source"]["previouslyArchivedAt"])

            services.close()
            # PG locators belong to one ES deployment. Exercise the default template on a fresh pair of stores.
            keyword_work = work / "keyword-db"
            keyword_work.mkdir()
            keyword_db, _, _ = stack.enter_context(postgres(retain_on_failure=keyword_work))
            config.update(keyword_db)
            keyword_prefix = config["CONTROL_ELASTICSEARCH_INDEX_PREFIX"]+"-keyword"
            off = launch("elk","search-off",CONTROL_INFERENCE_KEYWORD_SEARCH="false",CONTROL_ELASTICSEARCH_INDEX_PREFIX=keyword_prefix)
            sample = str(uuid.UUID(int=uuid.UUID(rid).int+2))
            send(off,"trace","gateway",[dict(base,service="gateway",requestId=sample,event="gateway_request_finished",httpStatus=200)],"search-summary")
            old_frames = [sse(10,b"before-switch-left") | {"requestId":sample}, sse(11,b"right") | {"requestId":sample}]
            send(off,"inference","protocol",old_frames,"not-indexed")
            def find(port, text, status=200):
                item = call(port,"GET","/admin/observability/requests?"+urlencode(history_bounds() | {"keyword":text}),admin,expect=status)
                return item if status != 200 else {r["requestId"] for r in item["items"]}
            self.assertIn("keyword",find(off,"left",409)["message"])
            day, = call(es,"GET",f"/{keyword_prefix}-inference-*/_mapping").values()
            self.assertNotIn("logText",day["mappings"]["properties"])
            settings, = call(es,"GET",f"/{keyword_prefix}-inference-*/_settings/index.codec").values()
            self.assertEqual("best_compression",settings["settings"]["index"]["codec"])
            def docs_in_sample():
                hits = call(es,"POST",f"/{keyword_prefix}-inference-*/_search",
                            body={"query":{"term":{"requestId":sample}},"size":10})["hits"]["hits"]
                return [row["_source"] for row in hits]
            old_doc, = docs_in_sample()
            self.assertEqual({"before-switch-left","right"},{f["utf8"] for f in old_doc["frames"]})
            self.assertTrue(all("body" not in f and "logText" not in f for f in old_doc["frames"]))
            services.close()
            enabled = launch("elk","search-on",CONTROL_ELASTICSEARCH_INDEX_PREFIX=keyword_prefix)
            send(enabled,"inference","protocol",[sse(12,"新[*?]回答".encode()) | {"requestId":sample}],"search-indexed")
            self.assertIn(sample,find(enabled,"before-switch"))
            self.assertNotIn(sample,find(enabled,"leftright"))
            self.assertIn(sample,find(enabled,"新[*?]回"))
            saved_frames = docs_in_sample()[0]["frames"]
            searched, = [f for f in saved_frames if f["i"] == 12]
            self.assertEqual("新[*?]回答",searched["logText"])
            self.assertTrue("body" not in searched and "utf8" not in searched)
            large = b"x"*600
            split = "分片中文".encode()
            singles = [sse(18,large), sse(19,split[:4],complete=False), sse(19,split[4:],piece=1)]
            send(enabled,"inference","protocol",[dict(row,requestId=sample) for row in singles],"large-and-split")
            self.assertIn(sample,find(enabled,"分片中"))
            rows = docs_in_sample()
            self.assertEqual(3,sum(1 for row in rows if not row.get("sseBlock")))
            oversize, = [row for row in rows if row.get("eventIndex") == 18]
            self.assertEqual(large.decode(),oversize["logText"])
            self.assertTrue("body" not in oversize and "utf8" not in oversize)
            fragments = sorted((row for row in rows if row.get("eventIndex") == 19),key=lambda r:r["piece"])
            def original_piece(row):
                if "body" in row:
                    return base64.b64decode(row["body"])
                data = row["logText"].encode() + base64.b64decode(row.get("bodyTail", ""))
                return data[row.get("prefixBytes", 0):]
            self.assertEqual(split,b"".join(original_piece(row) for row in fragments))
            self.assertFalse(fragments[1]["bodyPhraseReady"])  # Old producer spool, no search prefix.
            # New rows are independently searchable, including the 256th Unicode scalar and a split UTF-8 character.
            phrase = "𠀀" * 255 + "终"
            encoded = phrase.encode()
            left = b" " * (192 * 1024 - len(encoded) + 1) + encoded[:-1]
            right = encoded[-1:] + " 网关 Gateway 超时".encode()
            head = sse(42, left, complete=False)
            tail = sse(42, right, piece=1) | {"searchPrefix":base64.b64encode(b" " + encoded[:-1]).decode()}
            for row in (head, tail):
                row["requestId"] = sample
                row.pop("output")
            packed = dict(head,bodyEncoding="gzip",body=base64.b64encode(gzip.compress(left,compresslevel=1)).decode())
            send(enabled, "inference", "protocol", [tail, packed], "unicode-reversed")
            send(enabled, "inference", "protocol", [head, tail], "unicode-replay")
            send(enabled, "inference", "protocol", [dict(packed,bodyEncoding="invalid")], "wrong-encoding", 422)
            over = dict(packed,body=base64.b64encode(gzip.compress(left+b"x",compresslevel=1)).decode())
            send(enabled, "inference", "protocol", [over], "too-large", 422)
            self.assertIn(sample, find(enabled, phrase))
            self.assertIn(sample, find(enabled, "网关 gateway 超时"))
            events = call(enabled,"GET",f"/admin/observability/requests/{sample}/inference",admin)["events"]
            full, = [r for r in events if r["sseIndex"] == 42]
            self.assertEqual(hashlib.sha256(left + right).digest(), hashlib.sha256(full["logText"].encode()).digest())
            invalid_utf8 = b"\xff\x00" * 800
            binary = sse(43,invalid_utf8) | {"requestId":sample, "bodyEncoding":"gzip",
                "body":base64.b64encode(gzip.compress(invalid_utf8,compresslevel=1)).decode()}
            send(enabled,"inference","protocol",[binary],"binary-gzip")
            saved, = [r for r in docs_in_sample() if r.get("eventIndex") == 43]
            self.assertNotIn("bodyEncoding",saved)
            self.assertEqual(invalid_utf8,base64.b64decode(saved["body"]))


if __name__ == "__main__":
    unittest.main()
