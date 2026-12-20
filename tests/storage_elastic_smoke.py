"""Operator cleanup with real PG, Elasticsearch, producer push and a Filebeat/Logstash backlog."""
import base64
import hashlib
import json
import os
import secrets
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone

from accounts_smoke import call, postgres
from archive_checks import manifest, original
from chat_chain_smoke import ROOT, service
from collector_pull_smoke import start_collectors, write_segment
from http_report_smoke import transfer
from inference_transition_smoke import elasticsearch
from local_mode_smoke import wait_for


OPS = "/admin/v1/api/operations/storage"


def v7(at):
    stamp = f"{int(at.timestamp() * 1000):012x}"
    return f"{stamp[:8]}-{stamp[8:]}-7a01-8000-{uuid.uuid4().hex[:12]}"


def report(port, token, rows, source, stream="inference"):
    raw = b"".join(json.dumps(row).encode() + b"\n" for row in rows)
    path = f"/internal/observability/logs/gateway/{source}/{stream}/" + hashlib.sha256(raw).hexdigest()
    status, end = transfer(port, "PUT", path, token, 0, raw, timeout=30)
    if (status, end) != (204, len(raw)):
        raise AssertionError(f"Unexpected report acknowledgement {status}, {end}")


def stats(es, prefix, term, field="event"):
    try:
        return call(es,"POST",f"/{prefix}-*/_count?allow_no_indices=true&ignore_unavailable=true",
                    body={"query":{"term":{field:term}}})["count"]
    except AssertionError as error:
        # A newly created daily index may be visible while its primaries are still starting.
        if "got 503" not in str(error):
            raise
        return -1


def checkpoints(es, family, index):
    metadata = call(es,"GET",f"/{index}/_stats/docs?level=shards")["indices"][index]
    last = {number: next(shard["seq_no"]["max_seq_no"] for shard in copies if shard["routing"]["primary"])
            for number,copies in metadata["shards"].items()}
    ids = [f"pull-{metadata['uuid']}-{number}" for number in last]
    rows = call(es,"POST",f"/{family}-state/_mget",body={"ids":ids})["docs"]
    return {number:(row.get("_source",{}).get("through",-1),end) for (number,end),row in zip(last.items(),rows,strict=True)}


def lagging(group):
    return sum(confirmed < last for confirmed,last in group.values())


def is_writable(es, index):
    row = call(es,"GET",f"/{index}/_settings/index.blocks.write?flat_settings=true")[index]
    return row["settings"].get("index.blocks.write", "false") == "false"


class StorageManagement(unittest.TestCase):
    def test_independent_archives_late_recreation_and_audit_handoff(self):
        work = ROOT / "logs/storage-elastic" / uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Storage operations artifacts:",work,flush=True)
        with ExitStack() as resources:
            db, pg_name, pg = resources.enter_context(postgres(retain_on_failure=work))
            es = resources.enter_context(elasticsearch(work))
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            prefix = "storage-" + work.name
            base = dict(db, CONTROL_OBSERVABILITY_MODE="elk",CONTROL_ACCOUNTS_ADMIN_TOKEN=admin,
                        CONTROL_ACCOUNTS_SERVICE_TOKEN=secrets.token_urlsafe(32),ZOOWAY_LOG_REPORT_TOKEN=token,
                        CONTROL_ELASTICSEARCH_URL=f"http://127.0.0.1:{es}",CONTROL_ELASTICSEARCH_INFERENCE_SHARDS="3",
                        CONTROL_ELASTICSEARCH_AUDIT_SHARDS="2",JAVA_TOOL_OPTIONS="-Xms64m -Xmx320m -Duser.timezone=UTC")
            def start(label, family, mode, rate, **settings):
                directory = work / label
                directory.mkdir()
                cfg = dict(base,CONTROL_ELASTICSEARCH_INDEX_PREFIX=family,ZOOWAY_LOG_REPORT_MODE=mode,
                           CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL=rate,**settings)
                return service("control",cfg,directory)

            day = (datetime.now(timezone.utc)-timedelta(days=2)).replace(hour=12,minute=0,second=0,microsecond=0)
            def clean(port, family, expected=200, language=None):
                return call(port,"POST",OPS + "/cleanup",admin,
                            {"backend":"es","family":family,"day":str(day.date()),"confirm":True},expect=expected,
                            headers={"Accept-Language":language} if language else None)

            def assert_blocked(port, family, chinese, english):
                self.assertIn(chinese, clean(port, family, 409)["message"])
                self.assertIn(english, clean(port, family, 409, "en")["message"])

            identity = dict(schemaVersion=2,service="gateway",requestId=v7(day),attemptId="original",
                            timestamp=day.isoformat(),userId=str(uuid.uuid4()),teamId=str(uuid.uuid4()),keyId=str(uuid.uuid4()))
            rid = identity["requestId"]
            inbound = dict(identity,event="chat_requesting",eventIndex=0,piece=0,complete=True,body="e30=")
            raw = b"immutable archived recording"
            upload = dict(identity,event="archive_piece",archiveId=str(uuid.uuid4()),api="files",kind="batch_upload",
                          piece=0,complete=True,body=base64.b64encode(raw).decode())
            with start("push",prefix,"push","1h") as control:
                report(control,token,[inbound,upload],"original-upload")
                inventory = call(control,"GET",OPS,admin)["elasticsearch"]
                self.assertGreater(inventory["disk"]["availableDiskBytes"],0)
                self.assertTrue(inventory["disk"]["highWatermark"])
                rows = {r["family"]: r for r in inventory["indices"]}
                self.assertEqual(3,rows["inference"]["primaryShards"])
                self.assertEqual(1,rows["archive"]["primaryShards"])
                archive_index = rows["archive"]["name"]
                original_id, = manifest(control,admin,rid,1)
                self.assertEqual(raw,original(control,admin,original_id))
                released = clean(control,"inference")
                self.assertGreater(released["releasedBytes"],0)
                print("Confirmed inference cleanup:", released, flush=True)
                self.assertEqual([rows["inference"]["name"]],[item["name"] for item in released["objects"]])
                self.assertEqual(0,stats(es,prefix+"-inference","chat_requesting"))
                self.assertEqual(raw,original(control,admin,original_id))
                report(control,token,[dict(inbound,eventIndex=1)],"late-report")
                self.assertEqual(1,stats(es,prefix+"-inference","chat_requesting"))
                # A legacy mixed day or fixed index may hold copies of the same original after an upgrade.
                docs = call(es,"POST","/"+archive_index+"/_search",body={"size":4})["hits"]["hits"]
                fixed = prefix+"-inference"
                mappings = call(es,"GET","/"+archive_index+"/_mapping")[archive_index]["mappings"]
                call(es,"PUT","/"+fixed,body={"mappings":mappings})
                for index in (fixed,rows["inference"]["name"]):
                    for hit in docs:
                        call(es,"PUT",f"/{index}/_create/{hit['_id']}?refresh=true",body=hit["_source"],expect=201)
                item, = manifest(control,admin,rid,1)
                self.assertEqual(1,item["pieces"])
                self.assertEqual(raw,original(control,admin,item))
                fixed_info = next(row for row in call(control,"GET",OPS,admin)["elasticsearch"]["indices"] if row["name"] == fixed)
                self.assertEqual("STORAGE_FIXED_INDEX", fixed_info["blockedBy"])
                assert_blocked(control, "inference", "媒体或文件原件", "originals")
                self.assertEqual(raw,original(control,admin,item))
                finished = dict(identity,event="gateway_request_finished",api="chat/completions",httpStatus=200)
                report(control,token,[finished],"push-trace","trace")
                removed = clean(control,"audit")
                self.assertEqual(1,len(removed["objects"]))

            # Allow a retry if the state index is just allocating its first primary. After the observed
            # checkpoint the next 60 seconds are available to exercise pending cleanup deterministically.
            family = prefix + "-pull"
            spool = work / "volume/pull"
            spool.mkdir(parents=True)
            start_collectors(resources,spool,es,"",prefix=family,
                             es_container=os.environ.get("COLLECTOR_TEST_ES_CONTAINER") or "llmgw-bodies-"+work.name)
            producer = spool/"gateway"/"node"
            marker = dict(identity,requestId=v7(day),event="gateway_route_selected",endpointId="ready",api="chat/completions")
            write_segment(producer/("trace."+str(uuid.uuid4())+".jsonl"),[marker])
            wait_for(lambda:stats(es,family+"-audit","gateway_route_selected"),lambda n:n==1,"Filebeat startup marker",timeout=100)
            with start("paused-projection",family,"pull","60s") as paused:
                def first_projection():
                    return stats(es,family+"-requests",marker["requestId"],"requestId")
                wait_for(first_projection,lambda n:n==1,"first collector projection",timeout=145)
                index = f"{family}-audit-{day.date()}"
                positions = lambda: checkpoints(es,family,index)
                wait_for(positions,lambda group:len(group)==2 and lagging(group)==0,"initial checkpoints on both primaries",timeout=45)
                single = dict(identity,requestId=v7(day),event="gateway_request_finished",api="chat/completions",httpStatus=200)
                write_segment(producer/("trace."+str(uuid.uuid4())+".jsonl"),[single])
                one = wait_for(positions,lambda group:len(group)==2 and lagging(group)==1,"exactly one lagging primary",timeout=40)
                assert_blocked(paused, "audit", "全部主分片", "primary shards")
                self.assertTrue(is_writable(es,index))
                print("One unconfirmed primary blocked deletion and the index accepted writes again:",one,flush=True)
                traces = [dict(identity,requestId=v7(day),event="gateway_request_finished",api="chat/completions",httpStatus=200)
                          for _ in range(24)]
                write_segment(producer/"trace.jsonl", traces)
                wait_for(lambda:stats(es,family+"-audit","gateway_request_finished"),lambda n:n==25,"records in both ES primary shards",timeout=40)
                self.assertEqual(2,lagging(positions()))
                pending = next(row for row in call(paused,"GET",OPS,admin)["elasticsearch"]["indices"] if row["family"] == "audit")
                self.assertEqual("STORAGE_AUDIT_PENDING",pending["blockedBy"])
                assert_blocked(paused, "audit", "全部主分片", "primary shards")
                topology = call(es,"GET",f"/{index}/_stats/docs?level=shards")["indices"][index]["shards"]
                self.assertEqual(2,len(topology))
                self.assertTrue(all(any(s["routing"]["primary"] and s["docs"]["count"]>0 for s in copies)
                                    for copies in topology.values()))
                self.assertTrue(is_writable(es,index))
                late = dict(traces[0],requestId=v7(day))
                write_segment(producer/("trace."+str(uuid.uuid4())+".jsonl"),[late])
                wait_for(lambda:stats(es,family+"-audit","gateway_request_finished"),lambda n:n==26,"delayed event after rejected cleanup",timeout=40)
            with start("switched-push",family,"push","2s") as switched:
                check = next(row for row in call(switched,"GET",OPS,admin)["elasticsearch"]["indices"] if row["name"] == index)
                self.assertEqual("STORAGE_AUDIT_PENDING",check["blockedBy"])
                assert_blocked(switched, "audit", "全部主分片", "primary shards")
                self.assertTrue(is_writable(es,index))
                wait_for(positions,lambda group:len(group)==2 and lagging(group)==0,
                         "the push Control recovers the historical collector backlog",timeout=45)
                with start("caught-up",family,"pull","250ms") as second:
                    def projected():
                        rows = call(second,"GET",OPS,admin)["elasticsearch"]["indices"]
                        return any(row["name"]==index and row["canClean"] for row in rows)
                    wait_for(projected,bool,"all per-shard checkpoints including late event",timeout=45)
                    removed = clean(second,"audit")
                    self.assertEqual([index],[row["name"] for row in removed["objects"]])
                    self.assertGreater(removed["releasedBytes"],0)
                    print("Confirmed audit cleanup:", removed, flush=True)
                    linked = ",".join("'" + r["requestId"] + "'" for r in traces+[single,late])
                    n = pg("exec",pg_name,"psql","-U","postgres","-d","llm_gateway","-Atc",
                           f"SELECT count(*) FROM report_model_request WHERE request_id IN ({linked}) AND finished")
                    self.assertEqual("26",n.strip())
            with start("offline",prefix,"push","1h", CONTROL_ELASTICSEARCH_URL="http://127.0.0.1:1") as offline:
                snapshot = call(offline,"GET",OPS,admin)
                self.assertTrue(snapshot["postgres"])
                remote = snapshot["elasticsearch"]
                self.assertTrue(remote["enabled"])
                self.assertEqual(("unavailable","STORAGE_ES_UNAVAILABLE",-1),
                                 (remote["inventoryStatus"],remote["code"],remote["disk"]["availableDiskBytes"]))
                clean(offline,"audit",503)


if __name__ == "__main__":
    unittest.main()
