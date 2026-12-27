"""Verify zero inference capture at both producers, Control and the real Filebeat/Logstash ingestion path."""
import hashlib
import json
import os
import secrets
import unittest
import uuid
from contextlib import ExitStack
from datetime import datetime, timedelta, timezone
from decimal import Decimal
from pathlib import Path

from accounts_smoke import call, postgres, wait_for_model_key
from billing_latency_smoke import MODEL, chat, configure
from chat_chain_smoke import HOST, ROOT, fake_deepseek, service
from collector_pull_smoke import member, start_collectors, write_segment
from control_modes_smoke import unused_port
from http_report_smoke import transfer
from inference_transition_smoke import elasticsearch
from local_mode_smoke import wait_for
from postgres_bench_storage import native_database
from trace_transition_smoke import send, traced


class CaptureOff(unittest.TestCase):
    def test_embedded_postgres_and_separate_elk_push_and_pull(self):
        work = Path(os.getenv("CAPTURE_RESULTS_DIR",ROOT/"logs/inference-capture")) / uuid.uuid4().hex[:12]
        work.mkdir(parents=True)
        print("Capture-off evidence:", work, flush=True)
        results = {}
        with ExitStack() as stack:
            # A local PG 15 install lets CI use a real native volume and psql directly. The Docker default
            # remains convenient on desktops without the PG client installed.
            if pg_bin := os.getenv("CAPTURE_TEST_PG_BIN"):
                db, sql, _ = stack.enter_context(native_database(work,Path(pg_bin)))
            else:
                db, pg, docker = stack.enter_context(postgres(retain_on_failure=work))
                def sql(query):
                    return docker("exec",pg,"psql","-XAt","-v","ON_ERROR_STOP=1","-U","postgres","-d","llm_gateway","-c",query)
            es = stack.enter_context(elasticsearch(work))
            upstream = stack.enter_context(fake_deepseek())
            upstream.stream.allow_usage.set()
            admin, token = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
            cfg = dict(db, CONTROL_ACCOUNTS_ADMIN_TOKEN=admin, CONTROL_ACCOUNTS_SERVICE_TOKEN=token,
                       CONTROL_CATALOG_SERVICE_TOKEN=token, CONTROL_INFERENCE_CAPTURE="none",
                       CONTROL_INFERENCE_RETENTION="1d", CONTROL_REQUEST_HISTORY_RETENTION="1d",
                       CONTROL_ALERTS_INTERVAL="PT1S", CONTROL_ALERTS_DELIVERY_INTERVAL="PT1H",
                       CONTROL_CATALOG_REFRESH_INTERVAL="1s", GATEWAY_ACCOUNTS_REFRESH_INTERVAL="1s",
                       JAVA_TOOL_OPTIONS="-Xms64m -Xmx384m -XX:MaxDirectMemorySize=128m",
                       DEEPSEEK_BASE_URL=f"http://{HOST}:{upstream.server_port}", DEEPSEEK_API_KEY="mock-only")
            team = None
            modes = ("embedded-control","remote-elk-push","remote-elk-pull")
            selected = os.getenv("CAPTURE_TEST_MODES",",".join(modes)).split(",")
            self.assertTrue(selected and set(selected)<=set(modes), selected)
            for mode in selected:
                with ExitStack() as services:
                    folder = work / mode
                    folder.mkdir()
                    volume = folder / "jsonl"
                    prefix = "capture-" + uuid.uuid4().hex[:10]
                    env = dict(cfg, ZOOWAY_LOG_DIR=str(volume), ZOOWAY_INSTANCE_ID=mode,
                               CONTROL_ELASTICSEARCH_INDEX_PREFIX=prefix, CONTROL_ELASTICSEARCH_COLLECTOR_POLL_INTERVAL="1s")
                    def launch(module, controlled=False, **options):
                        # A listening Gateway can serve /models before application readiness
                        # and its account/provider snapshots. Never retry the paid chat itself.
                        return services.enter_context(service(module, dict(env, **options), folder, real_catalog=True,
                                                              controlled_shutdown=controlled, wait_ready=True))
                    if mode == "embedded-control":
                        control = unused_port()
                        gateway, gp = launch("gateway", True, GATEWAY_CONTROL_EMBEDDED_PORT=str(control))
                    else:
                        env.update(CONTROL_OBSERVABILITY_MODE="elk", CONTROL_ELASTICSEARCH_URL=f"http://{HOST}:{es}",
                                   ZOOWAY_LOG_REPORT_MODE="pull" if mode.endswith("pull") else "push")
                        if mode.endswith("push"):
                            old = dict(timestamp=(datetime.now(timezone.utc)-timedelta(days=8)).isoformat(),
                                       collectorState="pending",event="sse_chunk",body="b2xk")
                            call(es,"PUT",f"/{prefix}-inference/_doc/old?refresh=true",body=old,expect=201)
                        control = launch("control")
                        origin = f"http://{HOST}:{control}"
                        protocol, pp = launch("protocol", True, CONTROL_BASE_URL=origin)
                        gateway, gp = launch("gateway", True, GATEWAY_CONTROL_MODE="remote", GATEWAY_CONTROL_BASE_URL=origin,
                                             CONTROL_BASE_URL=origin, GATEWAY_PROTOCOL_MODE="remote",
                                             GATEWAY_PROTOCOL_BASE_URL=f"http://{HOST}:{protocol}")
                    if team is None:
                        team, _ = configure(control, upstream, admin)
                        user, session = member(control, admin, team)
                        key = call(control, "POST", "/portal/v1/api/account/keys", session, {"teamId":team, "name":"capture"}, expect=201)
                        _, other = member(control, admin, team)
                    wait_for_model_key(gateway,key["apiKey"],[MODEL])
                    own = dict(teamId=team,userId=user,keyId=key["id"])
                    if mode.endswith("pull"):
                        spool = volume / "pull"
                        old = dict(timestamp=datetime.now(timezone.utc).isoformat(),service="protocol", event="sse_chunk",
                                   schemaVersion=2,requestId="old-file",attemptId="old",eventIndex=0,piece=0,complete=True,body="b2xk")
                        write_segment(spool/"protocol/previous"/"inference.jsonl",[old])
                        start_collectors(services,spool,es,"",capture="none",prefix=prefix)
                    ids = [chat(gateway,key["apiKey"],stream)[0] for stream in (False,True)]
                    self.assertEqual(2,len(set(ids)))
                    for rid in ids:
                        wait_for(lambda: sql(f"""SELECT b.hold_state,b.sale_status,b.sale_amount,
                                (SELECT count(*) FROM billing_wallet_entry e WHERE e.request_id=b.request_id AND kind='sale'),
                                EXISTS(SELECT FROM report_model_request r WHERE r.request_id=b.request_id AND r.finished)
                                FROM billing_request b WHERE b.request_id='{rid}'""").split("|"),
                                 lambda row: len(row)==5 and row[:2]==["settled","priced"] and Decimal(row[2])==Decimal("0.000168")
                                 and row[3:]==["1","t"], "one freeze, one debit and one summary", timeout=120)
                    info = call(control,"GET","/portal/v1/api/account/keys",session)
                    self.assertGreaterEqual(next(k for k in info if k["id"]==key["id"])["requests24h"],2)
                    rid = ids[-1]
                    mine = f"/portal/v1/api/account/teams/{team}/inference-logs/{rid}"
                    owner_page = call(control,"GET",mine,session)
                    self.assertEqual("INFERENCE_CAPTURE_DISABLED", owner_page["code"])
                    call(control,"GET",mine,other,expect=404)
                    for suffix,field in (("/inference","events"),("/archives","items")):
                        page = call(control,"GET",f"/admin/observability/requests/{rid}"+suffix,admin)
                        self.assertEqual(("INFERENCE_CAPTURE_DISABLED",[]),(page["code"],page[field]))
                    # A producer left on the old setting can send an archive or body directly, even split across acknowledgements.
                    content = (json.dumps(dict(event="archive_piece",body="b2xk"))+"\n").encode()
                    url = "/internal/observability/logs/gateway/stale-"+mode+"/inference/" + hashlib.sha256(content).hexdigest()
                    for offset,payload in ((0,content[:11]),(11,content[11:]),(11,content[11:])):
                        self.assertEqual((204,offset+len(payload)),transfer(control,"PUT",url,token,offset,payload))
                    if mode == "remote-elk-push":
                        self.check_alert(control,token,sql,own)
                        wait_for(lambda:call(es,"GET",f"/{prefix}-inference*/_settings?ignore_unavailable=true&allow_no_indices=true"),
                                 lambda indices:not indices, "expired legacy inference index removed while capture is disabled")
                    if mode != "embedded-control":
                        count = call(es,"POST",f"/{prefix}-inference-*/_count?ignore_unavailable=true&allow_no_indices=true",body={})
                        self.assertEqual(0,count["count"])
                    self.assertEqual("0|0|0",sql("""SELECT (SELECT count(*) FROM report_inference_piece),
                        (SELECT count(*) FROM report_archive),(SELECT count(*) FROM report_archive_piece)"""))
                    gp.stdin.close()
                    self.assertEqual(0,gp.wait(timeout=35))
                    if mode != "embedded-control":
                        pp.stdin.close()
                        self.assertEqual(0,pp.wait(timeout=35))
                    self.assertEqual([], [f for f in volume.rglob("inference*.jsonl") if f.parent.name != "previous"])
                    self.assertTrue(list(volume.rglob("billing*.jsonl")))
                    self.assertTrue(list(volume.rglob("trace*.jsonl")))
                    results[mode] = ids
        (work/"result.json").write_text(json.dumps(results,indent=2),encoding="utf-8")

    def check_alert(self, control, token, sql, owner):
        endpoint = "capture-off-5xx"
        route,finish,attempt = traced(str(uuid.uuid4()),owner,datetime.now(timezone.utc),selected=endpoint,status=503,ttft=12)
        send(control,token,"gateway",route+[finish],"alert-gw")
        send(control,token,"protocol",[attempt],"alert-pro")
        sql("""INSERT INTO alert_channel(id,name,kind,encrypted_target,display_target,enabled)
            VALUES ('capture','capture','webhook',decode('','hex'),'fixture',true);
            UPDATE alert_rule SET enabled=true,last_scan_minute=-1,threshold=10,channel_ids=ARRAY['capture'] WHERE id='rule-5xx'""")
        wait_for(lambda:sql(f"SELECT count(*) FROM alert_delivery WHERE event_key LIKE 'rule-5xx/{endpoint}/%'"),
                 lambda n:n=="1","per-endpoint 5xx alert when inference capture is off",timeout=30)


if __name__ == "__main__":
    unittest.main()
