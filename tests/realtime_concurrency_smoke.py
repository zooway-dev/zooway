"""Two Gateway instances share real Control limits while a loopback WebSocket supplier keeps sessions open."""
import base64
import json
import secrets
from decimal import Decimal
from threading import Barrier
from concurrent.futures import ThreadPoolExecutor
import time
import unittest
import uuid
from contextlib import ExitStack, contextmanager
from pathlib import Path

from accounts_smoke import call, postgres, wait_for_catalog_revision, wait_for_model_key
from bailian_realtime_smoke import PLUS, handshake, path, read_frame, server
from chat_chain_smoke import HOST, parallel_gateways, start_node
from local_mode_smoke import wait_for
from runtime_catalog_fixture import control_connection


API = "dashscope-realtime"
FIRST, SECOND = "realtime-a", "realtime-b"
TWO, ONLY_A = "studio-realtime", "studio-realtime-a"
METERED = "studio-realtime-metered"
METERED_A, METERED_B = "limited-realtime-a", "limited-realtime-b"


class RealtimeConcurrency(unittest.TestCase):
    def test_archive_public_audio_frames_once_in_each_mode(self):
        from archive_checks import manifest, original
        from bailian_realtime_smoke import send_frame
        audio = base64.b64encode(bytes(range(256)) * 800).decode()
        raw = ('  ' + json.dumps({"type": "input_audio_buffer.append", "audio": audio})).encode()
        for port in (self.embedded, self.remote):
            with handshake(port, path(TWO), {"Authorization": "Bearer " + self.keys[0]["apiKey"]}) as (status, headers, wire):
                self.assertEqual(101, status)
                request = headers["X-Request-Id"]
                first = read_frame(wire.stream)[1]
                send_frame(wire.sock, 1, raw[:32], masked=True, final=False)
                send_frame(wire.sock, 0, raw[32:], masked=True)
                opcode, echoed = read_frame(wire.stream)
                self.assertEqual((1, audio), (opcode, json.loads(echoed)["delta"]))
                wire.close()
                self.assertEqual(8, read_frame(wire.stream)[0])
            rows = sorted(manifest(self.remote, self.admin, request, 3), key=lambda item: item["frame"])
            self.assertEqual([0, 1, 2], [item["frame"] for item in rows])
            self.assertEqual(["realtime_output", "realtime_input", "realtime_output"], [row["kind"] for row in rows])
            self.assertEqual([first, raw, echoed], [original(self.remote, self.admin, row) for row in rows])
            # The provider's protocol rejects binary input. Its bytes still reached the public socket.
            binary = bytes(range(256))
            with handshake(port, path(TWO), {"Authorization": "Bearer " + self.keys[0]["apiKey"]}) as (status, headers, wire):
                self.assertEqual(101, status)
                request = headers["X-Request-Id"]
                self.assertEqual(1, read_frame(wire.stream)[0])
                send_frame(wire.sock, 2, binary, masked=True)
                self.assertEqual(8, read_frame(wire.stream)[0])
            binary_item, = (item for item in manifest(self.remote, self.admin, request, 2) if item["kind"] == "realtime_input")
            self.assertEqual("application/octet-stream", binary_item["contentType"])
            self.assertEqual(binary, original(self.remote, self.admin, binary_item))

    @classmethod
    def setUpClass(cls):
        stack = ExitStack()
        cls.retain = True
        cls.root = root = Path(__file__).resolve().parents[1] / "logs" / "realtime-wallet" / uuid.uuid4().hex[:12]
        root.mkdir(parents=True)
        def finish():
            if cls.retain:
                error = AssertionError("Realtime regression failed")
                stack.__exit__(type(error),error,None)
            else:
                stack.close()
        cls.addClassCleanup(finish)
        cls.peer = stack.enter_context(server())
        db, cls.pg_container, docker = stack.enter_context(postgres(retain_on_failure=root))
        cls.docker = staticmethod(docker)
        cls.admin, internal = (secrets.token_urlsafe(32) for _ in range(2))
        cls.control = start_node(stack, root, "control", "control", {
            **db, "CONTROL_ACCOUNTS_ENABLED": "true", "CONTROL_ACCOUNTS_ADMIN_TOKEN": cls.admin,
            "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal,"CONTROL_REALTIME_PENDING_AUDIO_SECONDS":"10",
            "CONTROL_REALTIME_SESSION_AUDIO_SECONDS":"90","CONTROL_REALTIME_MAX_ROUNDS":"12"})
        vendor_url = f"http://{HOST}:{cls.peer.server_port}"
        cls.put("/admin/catalog/providers/bailian-beijing", {"name": "Local Realtime fixture", "baseUrl": vendor_url,
                                                           "apiKeyEnv": "DASHSCOPE_API_KEY"})
        for endpoint in (FIRST, SECOND, METERED_A, METERED_B):
            cls.put("/admin/catalog/endpoints/" + endpoint, {"providerId": "bailian-beijing", "modelId": PLUS,
                    "providerEndpointId": endpoint, "protocols": [API]})
        for name, endpoints in ((TWO, [FIRST, SECOND]), (ONLY_A, [FIRST]), (METERED, [METERED_A, METERED_B])):
            cls.put("/admin/catalog/publications/" + name, {"modelId": PLUS, "endpoints": [{"endpointId": ep} for ep in endpoints],
                                                            "apiEndpoints": {API: endpoints}})
        for endpoint in (METERED_A, METERED_B):
            cls.put("/admin/provider-concurrency/" + endpoint, {"total": 1, "basePercent": 0, "endpoints": [endpoint]})
        password = secrets.token_urlsafe(24)
        user = call(cls.control, "POST", "/admin/accounts/users", cls.admin, {"login": "listener", "password": password}, expect=201)["id"]
        session = call(cls.control, "POST", "/portal/v1/api/account/login", body={"login": "listener", "password": password})["sessionToken"]
        cls.account_session = session
        cls.team, cls.keys = cls.team_keys("studio", user, session, 2)
        _, foreign_keys = cls.team_keys("separate-team", user, session, 1)
        cls.other = foreign_keys[0]["apiKey"]
        cls.prepaid_team, prepaid_keys = cls.team_keys("prepaid-team", user, session, 1, billing_mode="PREPAID")
        cls.prepaid = prepaid_keys[0]["apiKey"]
        cls.report_token=internal
        catalog = {**control_connection(cls.control, internal), "ZOOWAY_LOG_REPORT_INTERVAL":"100ms",
                   "CONTROL_REALTIME_FUNDING_TIMEOUT": "2s"}
        vendor = {"BAILIAN_BASE_URL": vendor_url, "DASHSCOPE_API_KEY": secrets.token_urlsafe(30)}
        gateway = {**catalog, "GATEWAY_ACCOUNTS_ENABLED": "true", "GATEWAY_ACCOUNTS_CONTROL_URL": f"http://{HOST}:{cls.control}",
                   "CONTROL_ACCOUNTS_SERVICE_TOKEN": internal, "GATEWAY_PROVIDER_CONCURRENCY_REFRESH_INTERVAL": "1s",
                   "GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "100ms", "GATEWAY_ACCOUNTS_SNAPSHOT_TTL": "10s",
                   "GATEWAY_REQUEST_TIMEOUT": "7s"}
        from http_report_smoke import report_proxy
        cls.report_proxy=stack.enter_context(report_proxy(cls.control))
        cls.report_proxy.online.set()
        embedded_env={**gateway, **vendor, "ZOOWAY_INSTANCE_ID": "embedded",
            "ZOOWAY_LOG_DIR":str(root/"embedded-volume"),"ZOOWAY_LOG_REPORT_URL":f"http://{HOST}:{cls.report_proxy.server_port}",
            "GATEWAY_PROVIDER_CONCURRENCY_POD_NAME": "embedded", "GATEWAY_CUSTOMER_CONCURRENCY_POD_NAME": "embedded"}

        def embedded(resources, label="embedded"):
            return start_node(resources, root, "gateway", label, embedded_env, controlled_shutdown=True)

        def remote(resources, protocol):
            return start_node(resources, root, "gateway", "remote", {
                **gateway, "ZOOWAY_INSTANCE_ID": "remote", "GATEWAY_PROVIDER_CONCURRENCY_POD_NAME": "remote",
                "GATEWAY_CUSTOMER_CONCURRENCY_POD_NAME": "remote", "GATEWAY_PROTOCOL_MODE": "remote",
                "GATEWAY_PROTOCOL_BASE_URL": f"http://{HOST}:{protocol}"})

        def boot(label):
            cls.embedded, cls.process = embedded(stack, label)
        cls.restart = staticmethod(boot)
        (cls.embedded, cls.process), cls.remote, _ = stack.enter_context(parallel_gateways(
            embedded, lambda resources: start_node(resources, root, "protocol", "protocol", {**catalog, **vendor}), remote))
        for port in (cls.embedded, cls.remote):
            wait_for(lambda: call(port, "GET", "/gateway/v1/models", cls.keys[0]["apiKey"]),
                     lambda row: TWO in [model["id"] for model in row["data"]], "Realtime publication")

        cls.retain = False

    def run(self,result=None):
        result=result or self.defaultTestResult()
        before=len(result.failures)+len(result.errors)
        super().run(result)
        if len(result.failures)+len(result.errors)>before:
            type(self).retain=True
            (self.root/"failure.txt").write_text((result.errors+result.failures)[-1][1],encoding="utf-8")
            (self.root/"supplier.json").write_text(json.dumps({
                "connections":[model for model,_ in self.peer.calls], "messages":list(self.peer.messages)
            },ensure_ascii=False),encoding="utf-8")
            result.stop()
        return result

    @classmethod
    def put(cls, route, body=None):
        call(cls.control, "PUT", route, cls.admin, body, expect=204)

    @classmethod
    def team_keys(cls, name, user, session, count, billing_mode="POSTPAID"):
        team = call(cls.control, "POST", "/admin/accounts/teams", cls.admin, {"name": name, "billingMode": billing_mode}, expect=201)["id"]
        cls.put(f"/admin/accounts/teams/{team}/members/{user}")
        cls.put(f"/admin/accounts/teams/{team}/models", {"models": [TWO, ONLY_A, METERED]})
        keys = [call(cls.control, "POST", "/portal/v1/api/account/keys", session, {"teamId": team, "name": str(i), "retryEnabled": False},
                     expect=201) for i in range(count)]
        return team, keys

    def publish_tpm_key(self, model, endpoint, tpm):
        self.put("/admin/catalog/endpoints/"+endpoint,{"providerId":"bailian-beijing","modelId":PLUS,"protocols":[API]})
        self.put("/admin/catalog/publications/"+model,{"modelId":PLUS,"endpoints":[{"endpointId":endpoint}]})
        self.put(f"/admin/accounts/teams/{self.team}/models",{"models":[TWO,ONLY_A,METERED,model]})
        key=call(self.control,"POST","/portal/v1/api/account/keys",self.account_session,
                 {"teamId":self.team,"name":model,"tpmLimit":tpm},expect=201)
        for port in (self.embedded,self.remote):
            wait_for_model_key(port,key["apiKey"])
            wait_for(lambda: call(port,"GET","/gateway/v1/models",key["apiKey"]),
                     lambda catalog: model in [entry["id"] for entry in catalog["data"]],"TPM voice publication")
        self.peer.funded_model=PLUS
        return key

    def test_token_limit_applies_to_each_postpaid_turn_without_price(self):
        model,endpoint="voice-tpm","bailian-tpm"
        key = self.publish_tpm_key(model, endpoint, (2*262144-1)*6)
        headers={"Authorization":"Bearer "+key["apiKey"]}
        def query(statement):
            return self.docker("exec",self.pg_container,"psql","-U","postgres","-d","llm_gateway","-Atc",statement)
        ready=f"""SELECT quotas->'grants'->'key/{key['id']}'->>'tpm' FROM customer_rate_epoch
            WHERE bucket=floor(extract(epoch FROM clock_timestamp())/10)::bigint AND cardinality(owners)=2"""
        wait_for(lambda:query(ready),lambda n:n==str(2*262144-1),"two Gateway rate shares",timeout=30)
        origins = set(query("SELECT callback_url FROM customer_rate_node WHERE NOT deleted AND last_update_time>now()-interval '25 seconds'").splitlines())
        self.assertEqual({f"http://{HOST}:{port}" for port in (self.embedded, self.remote)}, origins)
        # A session can span midnight while both daily heartbeat rows are still visible.
        query("""INSERT INTO customer_rate_node(boot_id,heartbeat_day,callback_url,last_update_time)
            SELECT boot_id,heartbeat_day-1,callback_url,last_update_time FROM customer_rate_node
            WHERE heartbeat_day=(SELECT max(heartbeat_day) FROM customer_rate_node)
            ON CONFLICT(boot_id,heartbeat_day) DO NOTHING""")
        elapsed=float(query("SELECT mod(extract(epoch FROM clock_timestamp()),10)"))
        if elapsed>1:
            time.sleep(10.1-elapsed)
        with ExitStack() as sockets:
            upgrades=[sockets.enter_context(handshake(port,path(model),headers)) for port in (self.embedded,self.remote)]
            self.assertEqual([101,429],sorted(item[0] for item in upgrades))
            index = next(i for i, item in enumerate(upgrades) if item[0] == 101)
            session = uuid.UUID(upgrades[index][1]["X-Request-Id"])
            owner = query(f"""SELECT DISTINCT n.callback_url FROM billing_request h JOIN customer_rate_node n
                ON n.boot_id::text=h.hold_gateway_instance WHERE h.hold_realtime_session='{session}'""")
            self.assertEqual(f"http://{HOST}:{(self.embedded, self.remote)[index]}", owner)
            wire=next(item[2] for item in upgrades if item[0]==101)
            wire.event("session.created")
            wire.send("session.update",session={"turn_detection":None})
            wire.event("session.updated")
            wire.send("response.create")
            wire.event("response.created")
            wire.event("response.done")
            wire.event("response.done")
            sql=f"""SELECT w.actual FROM customer_rate_token_window w JOIN billing_request h USING(request_id)
                    WHERE w.key_id='{key['id']}' AND h.hold_tokens_only AND h.hold_amount=0"""
            wait_for(lambda:self.docker("exec",self.pg_container,"psql","-U","postgres","-d","llm_gateway","-Atc",sql),
                     lambda actual:actual=="38","38 measured tokens without a monetary hold")
            wire.send("response.create",event_id="denied-tpm-turn")
            opcode,payload=read_frame(wire.stream)
            self.assertEqual((8,1008),(opcode,int.from_bytes(payload[:2],"big")))
            self.assertFalse(any(m.get("event_id")=="denied-tpm-turn" for m in self.peer.messages))

        from operations_checks import check_invoice
        audio = {"audioInputTokens":20,"cachedAudioInputTokens":0,"audioOutputTokens":5}
        check_invoice(self.embedded,self.remote,self.admin,endpoint,audio,audio)

    def test_stalled_control_never_forwards_the_unconfirmed_turn(self):
        model = "voice-stalled-funding"
        tpm = 262144 * 48
        key = self.publish_tpm_key(model, "bailian-stalled-funding", tpm)
        def sql(statement, name="query"):
            return self.docker("exec", "-e", "PGAPPNAME="+name, self.pg_container, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc", statement)
        window = f"""SELECT quotas->'grants'->'key/{key['id']}'->>'tpm' FROM customer_rate_epoch
            WHERE bucket=floor(extract(epoch FROM clock_timestamp())/10)::bigint AND cardinality(owners)=2"""
        wait_for(lambda: sql(window), lambda value: value == str(tpm//6), "funding test window", timeout=30)
        with handshake(self.remote, path(model), {"Authorization": "Bearer "+key["apiKey"]}) as (status, headers, wire):
            self.assertEqual(101, status)
            session = uuid.UUID(headers["X-Request-Id"])
            wire.event("session.created")
            wire.send("session.update", session={"turn_detection": None})
            wire.event("session.updated")
            marker = str(uuid.uuid4())
            with ThreadPoolExecutor(1) as workers:
                lock = workers.submit(sql, f"""BEGIN; SELECT request_id FROM billing_request
                    WHERE hold_realtime_session='{session}' FOR UPDATE; SELECT pg_sleep(8); COMMIT""", "funding-lock")
                wait_for(lambda: sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='funding-lock' AND wait_event='PgSleep'"),
                         lambda count: count=="1", "wallet row is locked")
                wire.send("response.create", event_id=marker)
                opcode, payload = read_frame(wire.stream)
                self.assertEqual((8, 1011, b"Realtime funding timed out"), (opcode, int.from_bytes(payload[:2], "big"), payload[2:]))
                self.assertFalse(lock.done(), "Socket should close while Control is still waiting")
                lock.result(timeout=12)
            self.assertFalse(any(item.get("event_id")==marker for item in self.peer.messages))

    def test_prepaid_two_sockets_rounds_vad_and_terminal_replay(self):
        import hashlib
        from http_report_smoke import transfer
        from chat_chain_smoke import jsonl_rows

        model="prepaid-voice"
        ep="prepaid-bailian"
        self.put("/admin/catalog/endpoints/"+ep,{"providerId":"bailian-beijing","modelId":PLUS,"protocols":[API]})
        self.put("/admin/catalog/publications/"+model,{"modelId":PLUS,"endpoints":[{"endpointId":ep}]})
        self.put(f"/admin/accounts/teams/{self.prepaid_team}/models",{"models":[TWO,ONLY_A,METERED,model]})
        def post(path,body):
            return call(self.control,"POST","/admin/pricing/"+path,self.admin,body,expect=201)
        rates={k:1 for k in ("textInput","audioInput","cachedTextInput","cachedAudioInput","textOutput","audioOutput")}
        post("cards?id=voice-card",{"currency":"CNY","rates":{"native":{k: str(v) for k, v in rates.items()}}})
        for purpose in ("PURCHASE","SALE"):
            post(f"endpoints?id={ep}&purpose={purpose}",{"cardId":"voice-card"})
        post("models?id="+model,{"rules":[{"id":"voice","mode":"ENDPOINT_LIST"}]})
        wallet=f"/admin/billing/wallets/{self.prepaid_team}"
        def fund(amount):
            self.put(wallet+"/entries/"+str(uuid.uuid4()),{"currency":"CNY","amount":str(amount),"reason":"fixture"})
        def sql(query):
            return self.docker("exec",self.pg_container,"psql","-U","postgres","-d","llm_gateway","-Atc",query)
        def balance():
            return {k:Decimal(str(v)) for k,v in call(self.control,"GET",wallet,self.admin).items() if k in ("reserved","balance","available")}
        def reserve():
            return balance()["reserved"]
        def open_socket(port):
            return handshake(port,path(model),{"Authorization":"Bearer "+self.prepaid})
        def config(wire,vad):
            turn={"type":"server_vad","silence_duration_ms":800} if vad else None
            wire.send("session.update",session={"turn_detection":turn})
            confirmed = wire.event("session.updated")["session"]
            if vad:
                self.assertEqual(turn, confirmed["turn_detection"])
            else:
                self.assertNotIn("turn_detection", confirmed)
        def done(wire):
            wire.event("response.created")
            first=wire.event("response.done")
            self.assertEqual(first,wire.event("response.done"))
        self.peer.funded_model=PLUS
        wait_for_catalog_revision(self.control, self.report_token, self.root / "embedded" / "gateway.log",
                                  self.root / "remote" / "gateway.log", self.root / "protocol" / "protocol.log")
        for port in (self.embedded, self.remote):
            wait_for_model_key(port, self.prepaid, [model])
        unit=Decimal(".262144")
        fund(unit)
        gate=Barrier(2)
        def contest(port):
            gate.wait(6)
            with open_socket(port) as (status,_,wire):
                gate.wait(6)  # Keep the successful socket's first reservation until both upgrades have returned.
                if status==101:
                    wire.event("session.created")
                    assert sql("SELECT hold_realtime_limits FROM billing_request WHERE hold_realtime_session<>'' ORDER BY hold_created_at DESC LIMIT 1") == "{10,90,12}"
                    wire.close()
                    read_frame(wire.stream)
                return status
        with ThreadPoolExecutor(2) as pool:
            self.assertEqual([101,402],sorted(pool.map(contest,(self.embedded,self.remote))))
        wait_for(reserve,lambda n:n==0,"unused upgrade hold release")
        fund(unit)
        replay_sessions = set()
        with ExitStack() as sockets:
            wires=[]
            for port in (self.embedded,self.remote):
                status,headers,wire=sockets.enter_context(open_socket(port))
                self.assertEqual(101,status)
                replay_sessions.add(headers["X-Request-Id"])
                wire.event("session.created")
                config(wire,False)
                wire.send("response.create")
                done(wire)
                wires.append(wire)
            wait_for(reserve,lambda n:n==0,"both first-turn receipts")
            fund(unit-balance()["available"])
            control=Barrier(2)
            def second(wire):
                control.wait(4)
                wire.send("response.create")
                opcode,frame=read_frame(wire.stream)
                if opcode==8:
                    self.assertEqual(1008,int.from_bytes(frame[:2],"big"))
                    return "declined"
                self.assertEqual("response.created",json.loads(frame)["type"])
                wire.event("response.done")
                wire.event("response.done")
                return "funded"
            with ThreadPoolExecutor(2) as pool:
                self.assertEqual(["declined","funded"],sorted(pool.map(second,wires)))
        wait_for(reserve,lambda n:n==0,"winner settled")
        # The turn uses 38 tokens. Its two transcript tokens are included in the audio output price.
        self.assertEqual(unit-Decimal(".000036"),balance()["balance"])
        count="SELECT count(*) FROM billing_wallet_entry WHERE kind='sale' AND team_id='"+self.prepaid_team+"'"
        self.assertEqual("3",sql(count))
        records=[e for e in jsonl_rows(self.root,"billing") if e.get("requestId") in replay_sessions and e.get("fundedRound") and e.get("usageFinal")]
        self.assertEqual(3,len(records))
        self.assertEqual([1, 1, 2], sorted(e["fundedRound"] for e in records))
        self.assertEqual(replay_sessions, {e["requestId"] for e in records})
        data=b"".join((json.dumps(e)+"\n").encode() for e in records)
        url="/internal/observability/logs/protocol/restarted-voice/billing/"+hashlib.sha256(data.splitlines(keepends=True)[0]).hexdigest()
        self.assertEqual((204,len(data)),transfer(self.control,"PUT",url,self.report_token,0,data))
        self.assertEqual("3",sql(count))
        fund(unit*3)
        with open_socket(self.remote) as (status,_,wire):
            self.assertEqual(101,status)
            wire.event("session.created")
            config(wire,True)
            for _ in range(2):
                wire.send("input_audio_buffer.append",audio=base64.b64encode(bytes([1])*25600).decode())
                wire.event("response.audio.delta")
                wire.event("input_audio_buffer.speech_stopped")
                done(wire)
            wire.close()
            read_frame(wire.stream)
        wait_for(reserve,lambda n:n==0,"automatic turns settled")
        self.assertEqual("5",sql(count))
        with open_socket(self.embedded) as (status,_,wire):
            self.assertEqual(101,status)
            wire.event("session.created")
            config(wire,False)
            silence=base64.b64encode(bytes(6*32000)).decode()
            wire.send("input_audio_buffer.append",audio=silence)
            wire.event("response.audio.delta")
            wire.send("input_audio_buffer.clear")
            wire.send("input_audio_buffer.append",audio=silence)
            opcode,payload=read_frame(wire.stream)
            self.assertEqual((8,1008),(opcode,int.from_bytes(payload[:2],"big")))
            self.assertEqual(1,sum(m.get("audio")==silence for m in self.peer.messages))
        with open_socket(self.remote) as (status,_,wire):
            self.assertEqual(101,status)
            wire.send("session.update",session={"turn_detection":None})
            wire.event("session.created")
            wire.event("session.updated")
            for marker in ("history-first","history-overflow"):
                wire.send("conversation.item.create",event_id=marker,item={"type":"message","role":"user","content":[{"type":"input_text","text":"汉"*22000}]})
            opcode,payload=read_frame(wire.stream)
            self.assertEqual((8,1008),(opcode,int.from_bytes(payload[:2],"big")))
        wait_for(reserve,lambda n:n==0,"unused holds after limit violations")

        # The caller can receive the policy close before the supplier has consumed the preceding large frame.
        wait_for(lambda: "history-first" in self.peer.closed_event_ids, bool, "supplier finished reading this history connection")
        self.assertEqual(1,sum(m.get("event_id")=="history-first" for m in self.peer.messages))
        self.assertFalse(any(m.get("event_id")=="history-overflow" for m in self.peer.messages))
        fund(unit-balance()["available"])
        with open_socket(self.remote) as (status,_,wire):
            self.assertEqual(101,status)
            wire.event("session.created")
            config(wire,True)
            # This single audio frame could trigger two automatic turns. Only the first can be funded.
            wire.send("input_audio_buffer.append",event_id="unfunded-vad",audio=base64.b64encode(bytes(32000)).decode())
            opcode,payload=read_frame(wire.stream)
            self.assertEqual((8,1008),(opcode,int.from_bytes(payload[:2],"big")))
        self.assertFalse(any(m.get("event_id")=="unfunded-vad" for m in self.peer.messages))
        wait_for(reserve,lambda n:n==0,"atomic VAD preflight rolls back both arms")

        # Crash after the real provider receipt is on disk and before Control can accept billing.
        self.report_proxy.pause_billing.set()
        with open_socket(self.embedded) as (status,headers,wire):
            self.assertEqual(101,status)
            wire.event("session.created")
            config(wire,False)
            wire.send("response.create",event_id="late-usage-without-start")
            self.assertEqual({"output_tokens"},set(wire.event("response.done")["response"]["usage"]))
            complete = wire.event("response.done")
            self.assertEqual(complete,wire.event("response.done"))
            wire.close()
            read_frame(wire.stream)
        request_id=headers["X-Request-Id"]
        wait_for(lambda:jsonl_rows(self.root/"embedded-volume","billing"),
                 lambda rows:any(r.get("requestId")==request_id and "input_tokens" in (r.get("usage") or {}) for r in rows),
                 "complete unacknowledged receipt after the first partial usage")
        self.assertEqual(unit,reserve())
        self.process.kill()
        self.process.wait(timeout=10)
        self.restart("embedded-restarted")
        self.assertEqual(unit,reserve())
        self.report_proxy.pause_billing.clear()
        wait_for(reserve,lambda n:n==0,"restarted Gateway resumes the original billing volume")
        self.assertEqual("6",sql(count))
        self.assertEqual("1",sql(f"SELECT count(*) FROM billing_request WHERE hold_realtime_session='{uuid.UUID(request_id)}' AND hold_state='settled'"))

    @contextmanager
    def customer_limit(self, scope, target=None):
        rule = uuid.uuid5(uuid.UUID(self.team), scope + "/" + (target or ""))
        route = "/admin/accounts/customer-concurrency-limits/" + str(rule)
        self.put(route, {"teamId": self.team, "scope": scope, "target": target, "limit": 1})
        try:
            time.sleep(.25)
            yield
        finally:
            call(self.control, "DELETE", route, self.admin, expect=204)
            time.sleep(.25)

    @contextmanager
    def connected(self, port, model, key, endpoint):
        with handshake(port, path(model), {"Authorization": "Bearer " + key}) as (status, _, wire):
            self.assertEqual(101, status, model)
            self.assertEqual(model, wire.event("session.created")["session"]["model"])
            self.assertEqual(endpoint, self.peer.calls[-1][0])
            try:
                yield wire
            finally:
                wire.close()
                self.assertEqual(8, read_frame(wire.stream)[0])

    def denied(self, port, model, key, expected):
        before = len(self.peer.calls)
        with handshake(port, path(model), {"Authorization": "Bearer " + key}) as (status, _, _):
            self.assertEqual(expected, status, model)
        self.assertEqual(before, len(self.peer.calls), "Rejected handshakes must not reach the supplier")

    def wait_for_admission(self, port, key):
        def reopen():
            with handshake(port, path(TWO), {"Authorization": "Bearer " + key}) as (status, _, wire):
                if status == 101:
                    wire.event("session.created")
                    wire.close()
                    read_frame(wire.stream)
                else:
                    self.assertEqual(429, status)
                return status
        wait_for(reopen, lambda status: status == 101, "Released Realtime team permit", timeout=4)

    def test_customer_dimensions_apply_to_one_session_across_both_gateways(self):
        key, sibling = (k["apiKey"] for k in self.keys)
        for scope, target, unblocked_key, unblocked_model in (
                ("team", None, self.other, TWO), ("api_key", self.keys[0]["id"], sibling, TWO),
                ("public_model", TWO, key, ONLY_A)):
            with self.subTest(scope=scope), self.customer_limit(scope, target):
                with self.connected(self.embedded, TWO, key, FIRST) as wire:
                    wire.send("response.create")
                    wire.event("response.created")
                    wire.event("response.done")
                    wire.event("response.done")
                    wire.send("response.create")
                    wire.event("response.created")
                    self.denied(self.remote, TWO, sibling if scope == "team" else key, 429)
                    with self.connected(self.remote, unblocked_model, unblocked_key, FIRST):
                        pass
        with self.customer_limit("endpoint", FIRST), self.connected(self.remote, ONLY_A, key, FIRST):
            self.denied(self.embedded, ONLY_A, sibling, 429)
            with self.connected(self.embedded, TWO, sibling, SECOND):
                pass

    def test_provider_capacity_skips_a_and_refuses_before_upgrade_when_b_is_also_full(self):
        key = self.keys[0]["apiKey"]
        def outstanding_provider_loans():
            sql = "SELECT coalesce(sum(remaining),0) FROM provider_concurrency_grant WHERE NOT deleted"
            return int(self.docker("exec", self.pg_container, "psql", "-U", "postgres", "-d", "llm_gateway", "-Atc", sql))
        self.denied(self.embedded, METERED, self.prepaid, 403)
        # The rejected wallet check already borrowed A. Its heartbeat may still be returning that loan.
        wait_for(outstanding_provider_loans, lambda total: total == 0, "Return the rejected handshake's loan before testing A then B")
        with self.connected(self.embedded, METERED, key, METERED_A):
            with self.connected(self.remote, METERED, self.other, METERED_B):
                self.denied(self.remote, METERED, self.other, 503)
                self.denied(self.embedded, METERED, key, 503)
                self.assertEqual(2, outstanding_provider_loans())
        wait_for(outstanding_provider_loans, lambda total: total == 0, "Return both idle supplier loans to Control")

    def test_original_session_deadline_frees_the_cold_team_slot_on_another_gateway(self):
        key = self.keys[0]["apiKey"]
        with self.customer_limit("team"):
            with handshake(self.remote, path(TWO), {"Authorization": "Bearer " + key}) as (status, _, wire):
                self.assertEqual(101, status)
                wire.event("session.created")
                self.denied(self.embedded, TWO, key, 429)
                self.assertEqual(8, read_frame(wire.stream)[0], "Session exceeded its original seven-second deadline")
            self.wait_for_admission(self.embedded, key)

    def test_provider_refusal_and_client_tcp_close_release_the_original_permits(self):
        key = self.keys[0]["apiKey"]
        with self.customer_limit("team"):
            self.peer.reject = True
            try:
                before = len(self.peer.calls)
                with handshake(self.remote, path(TWO), {"Authorization": "Bearer " + key}) as (status, _, _):
                    self.assertEqual(429, status)
                self.assertEqual(before + 1, len(self.peer.calls))
            finally:
                self.peer.reject = False
            self.wait_for_admission(self.embedded, key)
            # The probe also took the only slot. Its WebSocket close can arrive before Control commits release.
            leases = ("SELECT coalesce(sum(l.remaining),0) FROM customer_concurrency_lease l JOIN "
                      "customer_concurrency_limit r USING(rule_id) WHERE NOT l.deleted AND NOT r.deleted "
                      "AND l.expires_at_ms>extract(epoch FROM clock_timestamp())*1000 AND r.scope='team' AND r.team_id='" + self.team + "'")
            wait_for(lambda: self.docker("exec",self.pg_container,"psql","-At","-U","postgres","-d","llm_gateway","-c",leases),
                     lambda remaining:remaining=="0","probe's persisted release before the next independent handshake",timeout=4)
            self.peer.closed.clear()
            with handshake(self.remote, path(TWO), {"Authorization": "Bearer " + key}) as (status, _, wire):
                self.assertEqual(101, status)
                wire.event("session.created")
                self.denied(self.embedded, TWO, key, 429)
            self.assertTrue(self.peer.closed.wait(4), "Remote Protocol kept its supplier connection after client TCP close")
            self.wait_for_admission(self.embedded, key)


if __name__ == "__main__":
    unittest.main(verbosity=2)
