"""Recover pending documents left by the original Filebeat collector when its Control was offline."""
import base64
import hashlib
import json
import os
import secrets
import time
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
from pathlib import Path

from accounts_smoke import call, postgres
from archive_checks import manifest, original
from chat_chain_smoke import HOST, ROOT, service, service_directory
from local_mode_smoke import wait_for
from observability_backends_smoke import docker, ready


def es_for_test(stack, work):
    port = os.environ.get("LEGACY_INFERENCE_TEST_ES_PORT")
    if port:
        return int(port)
    name = "preserved-pending-" + uuid.uuid4().hex[:12]
    docker("run", "-d", "--name", name, "-p", "127.0.0.1::9200", "-e", "discovery.type=single-node",
           "-e", "xpack.security.enabled=false", "-e", "ES_JAVA_OPTS=-Xms384m -Xmx384m -XX:ActiveProcessorCount=2",
           "docker.elastic.co/elasticsearch/elasticsearch:9.5.5")

    def close(error, *_):
        if error:
            (work / "elasticsearch.log").write_text(docker("logs", name), encoding="utf-8")
            (work / "elasticsearch-container.txt").write_text(name, encoding="ascii")
            docker("stop", "-t", "3", name)
        else:
            docker("rm", "-f", "-v", name)

    stack.push(close)
    es = int(docker("port", name, "9200").splitlines()[0].rsplit(":", 1)[1])
    ready(es, "/_cluster/health?wait_for_status=yellow")
    return es


def prepare(es, prefix):
    resources = ROOT / "control/src/main/resources/org/zooway/control"
    call(es, "PUT", f"/_component_template/{prefix}-collector-keyword", body={"template": {}})
    for path, resource in (("_ingest/pipeline/" + prefix + "-observation-clock", "collector-pipeline"),
                           ("_scripts/" + prefix + "-legacy-day", "collector-legacy-day"),
                           ("_index_template/" + prefix + "-collector", "collector-template")):
        body = (resources / (resource + ".json")).read_text(encoding="utf-8").replace("zooway", prefix)
        template = json.loads(body)
        if resource == "collector-template":
            # The historical collector installed one combined template covering all daily names.
            template.update(index_patterns=[prefix + "-" + family + "-*" for family in
                ("audit","inference","archive","requests","customer-rates")] + [prefix + "-state"])
        call(es, "PUT", "/" + path, body=template)
    fixed = prefix + "-inference"
    call(es, "PUT", "/" + fixed, body={"settings":{"index.number_of_shards":2},
         "mappings":{"properties":{"timestamp":{"type":"date"},"collectorState":{"type":"keyword"},
                                   "event":{"type":"keyword"},"requestId":{"type":"keyword"}}}})
    return fixed


def report(es, index, key, source, *, refresh=True):
    path = f"/{index}/_create/{key}" + ("?refresh=true" if refresh else "")
    return call(es, "PUT", path, body=source, expect=201)


def instant(wire):
    # JVM instants can have nanoseconds; Python 3.10 accepts only milliseconds or microseconds.
    text = wire.replace("Z", "+00:00")
    moment, offset = text[:-6], text[-6:]
    whole, dot, fraction = moment.partition(".")
    return datetime.fromisoformat(whole + (dot + fraction.ljust(6,"0")[:6] if dot else "") + offset)


def positions(es, fixed, state):
    info = call(es, "GET", f"/{fixed}/_stats/docs?level=shards")["indices"][fixed]
    markers = []
    for number, copies in info["shards"].items():
        primary = next(copy for copy in copies if copy["routing"]["primary"])
        if primary["seq_no"]["max_seq_no"] >= 0:
            markers.append((f"legacy-inference-{info['uuid']}-{number}", primary["seq_no"]["max_seq_no"]))
    docs = call(es, "POST", f"/{state}/_mget", body={"ids":[key for key, _ in markers]})["docs"]
    if len(markers) != 2 or any(not d.get("found") or d["_source"]["through"] < end for d, (_, end) in zip(docs,markers)):
        return {}
    return {doc["_id"]:doc["_seq_no"] for doc in docs}


class LegacyPending(unittest.TestCase):
    def test_pending_replay_and_retention_watermarks(self):
        with ExitStack() as stack:
            work = Path(stack.enter_context(service_directory()))
            db, database, pg = stack.enter_context(postgres(retain_on_failure=work))
            es = es_for_test(stack, work)
            suffix = uuid.uuid4().hex[:9]
            (work / "elasticsearch-indices.txt").write_text(f"port={es}\npending-{suffix}\nguard-{suffix}\n", encoding="ascii")
            admin = secrets.token_urlsafe(32)
            system = secrets.token_urlsafe(32)
            now = datetime.now(timezone.utc)
            old = now - timedelta(days=100)
            services = stack.enter_context(ExitStack())

            def start(prefix, label, mode, collection="push"):
                location = work / label
                location.mkdir()
                cfg = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=system,
                           CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{es}", CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix,
                           CONTROL_OBSERVABILITY_MODE=mode, ZOOWAY_LOG_REPORT_MODE=collection,
                           CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL="300ms",
                           JAVA_TOOL_OPTIONS="-Xms64m -Xmx384m -XX:ActiveProcessorCount=2 -Duser.timezone=UTC")
                return services.enter_context(service("control", cfg, location))

            def count_raw():
                return pg("exec", database, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc",
                          "SELECT (SELECT count(*) FROM report_inference_piece),(SELECT count(*) FROM report_archive),"
                          "(SELECT count(*) FROM report_archive_piece),(SELECT count(*) FROM report_trace_event)").strip()

            def header(request, aid):
                return {"schemaVersion":2,"event":"archive_piece","service":"gateway","requestId":request,
                        "attemptId":"original","archiveId":aid,"teamId":str(uuid.uuid4()),"userId":str(uuid.uuid4()),
                        "keyId":str(uuid.uuid4()),"api":"files","kind":"batch_upload","collectorState":"pending",
                        "capturedAt":old.isoformat(),"timestamp":now.isoformat()}

            prefix = "pending-" + suffix
            fixed = prepare(es,prefix)
            request = str(uuid.uuid4())
            folder = header(request,str(uuid.uuid4()))
            first_receipt = now - timedelta(days=4)
            folder["archivedAt"] = first_receipt.isoformat()
            archive = b'order-0:order-1'
            def part(index):
                body = (b'order-0:', b'order-1')[index]
                return dict(folder, piece=index,complete=index==1,body=base64.b64encode(body).decode())
            report(es,fixed,"old-piece-1",part(1))
            report(es,fixed,"old-piece-0",part(0))
            def frame(index, status="pending"):
                value = f"piece-{index}".encode()
                return {"schemaVersion":2,"event":"sse_chunk","service":"protocol","requestId":request,
                        "attemptId":"original","eventIndex":index,"piece":0,"complete":True,"collectorState":status,
                        "timestamp":(now+timedelta(microseconds=index)).isoformat(),"body":base64.b64encode(value).decode()}
            for i in range(18):
                report(es, fixed, f"frame-{i}", frame(i), refresh=False)
            report(es,fixed,"already-handled",frame(80,"indexed"))
            report(es,fixed,"previously-rejected",frame(81,"invalid"))
            path = f"/admin/observability/requests/{request}"
            owner = start(prefix, "control-fallback", "control")  # PG for new writes, ES for retained history.
            def frames(port):
                return call(port,"GET",path + "/inference",admin)["events"]
            rows = wait_for(lambda:frames(owner), lambda v:len(v)==18, "old pending frames restored with only the ES history URL",timeout=45)
            self.assertEqual([f"piece-{i}" for i in range(18)],[r["logText"] for r in rows])
            item, = manifest(owner,admin,request,1)
            self.assertEqual(archive, original(owner,admin,item))
            self.assertEqual(old, instant(item["timestamp"]))
            self.assertEqual(first_receipt, instant(item["archivedAt"]))
            self.assertEqual("0|0|0|0",count_raw())
            state = prefix + "-state"
            first = wait_for(lambda:positions(es,fixed,state), bool, "both physical primary checkpoints",timeout=30)
            # A second Control recovers subsequent writes; previously covered source operations stay behind the cursor.
            replica = start(prefix,"control-elk","elk","pull")
            time.sleep(2)
            self.assertEqual(first,positions(es,fixed,state))
            report(es,fixed,"second-delivery-of-piece",part(0))
            report(es,fixed,"second-delivery-of-frame",frame(0))
            report(es,fixed,"later-frame",frame(18))
            wait_for(lambda:frames(replica),lambda v:len(v)==19,"rolling handover")
            wait_for(lambda:positions(es,fixed,state),lambda p:bool(p) and p!=first,"new source operations confirmed")
            self.assertEqual(19, len(frames(owner)))
            self.assertEqual(archive,original(replica,admin,manifest(replica,admin,request,1)[0]))
            copies = call(es,"POST",f"/{fixed}-*,{prefix}-archive-*/_search",body={"size":64,"version":True,"query":{"match_all":{}}})["hits"]["hits"]
            frames_in_blocks = [h["_source"]["frameCount"] for h in copies if h["_source"].get("sseBlock")]
            self.assertEqual([19],frames_in_blocks)
            self.assertEqual(4,len(copies))  # One block, one immutable manifest and two archive pieces.
            self.assertTrue(all("collectorState" not in hit["_source"] for hit in copies))
            self.assertTrue(all(hit["_version"]==1 for hit in copies if not hit["_source"].get("sseBlock")))
            for entry in (hit["_source"] for hit in copies if hit["_source"]["event"] == "archive_piece"):
                digest = hashlib.sha256(base64.b64decode(entry["body"])).hexdigest()
                self.assertEqual(digest, entry["bodySha256"])
            source = call(es,"GET",f"/{fixed}/_doc/old-piece-0")
            self.assertEqual((1,"pending"),(source["_version"],source["_source"]["collectorState"]))

            # A fixed index can appear wholly old while an archival receipt is still outstanding.
            services.close()
            guarded = "guard-" + suffix
            original_index = prepare(es,guarded)
            a = header(str(uuid.uuid4()),str(uuid.uuid4()))
            a.update(timestamp=old.isoformat(),piece=0,complete=True,body=base64.b64encode(archive).decode())
            report(es,original_index,"pending-old-upload",a)
            day = guarded + "-archive-" + old.date().isoformat()
            # A late event keeps this old day live while this test holds the destination write block.
            report(es,day,"live-control",{"event":"upstream_request","timestamp":now.isoformat()})
            call(es,"PUT",f"/{day}/_settings",body={"index.blocks.write":True})
            expired = guarded + "-audit-" + (old-timedelta(days=1)).date().isoformat()
            report(es,expired,"expired",{"event":"old","timestamp":old.isoformat()})
            blocked = start(guarded,"guarded-control","control")
            wait_for(lambda:(work/"guarded-control"/"control.log").read_text(encoding="utf-8",errors="replace"),
                     lambda s:"legacy inference will retry" in s,"readable fixed index while copying fails",timeout=30)
            def gone(index):
                reply = call(es,"GET","/_resolve/index/"+guarded+"*")
                return index not in {i["name"] for i in reply["indices"]}
            wait_for(lambda:gone(expired),bool,"initial housekeeping attempted after failed copy")
            self.assertFalse(gone(original_index))
            call(es,"PUT",f"/{day}/_settings",body={"index.blocks.write":False})
            ready_at = datetime.now(timezone.utc) - timedelta(seconds=2)
            restored, = manifest(blocked,admin,a["requestId"],1)
            self.assertEqual(archive, original(blocked,admin,restored))
            self.assertGreaterEqual(instant(restored["archivedAt"]),ready_at)
            self.assertEqual(old,instant(restored["timestamp"]))
            services.close()
            another = start(guarded,"guarded-restart","elk","pull")
            wait_for(lambda:gone(original_index),bool,"retire fixed index only when every primary reaches its last operation",timeout=45)
            self.assertEqual(archive,original(another,admin,manifest(another,admin,a["requestId"],1)[0]))
            self.assertEqual("0|0|0|0",count_raw())


if __name__ == "__main__":
    unittest.main()
