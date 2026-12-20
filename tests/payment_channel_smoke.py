"""Exercise native payment callbacks through the packaged Gateway, PostgreSQL 15 and loopback HTTPS processors."""
import hashlib
import hmac
import http.client
import json
import secrets
import socketserver
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from queue import Queue
from urllib.parse import parse_qs, urlencode, urlsplit

from accounts_smoke import call, postgres, provision_operator
from chat_chain_smoke import HOST, service, service_directory
from email_registration_smoke import MailHandler, configure_tls


ADMIN = "/admin/v1/api/billing/recharge/"
PORTAL = "/portal/v1/api/billing/recharge/"
EPAY = "/portal/v1/api/payments/epay/notify"
STRIPE = "/portal/v1/api/payments/stripe/webhook"
CREEM = "/portal/v1/api/payments/creem/webhook"


def esign(fields, secret):
    canonical = "&".join(f"{key}={value}" for key, value in sorted(fields.items()) if value and key not in ("sign", "sign_type"))
    return hashlib.md5((canonical + secret).encode()).hexdigest()


class Checkout(BaseHTTPRequestHandler):
    def do_POST(self):
        form = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
        order = form["metadata[order_id]"][0]
        valid = (self.path == "/v1/checkout/sessions" and self.headers["Authorization"] == "Bearer " + self.server.credential
                 and self.headers["Idempotency-Key"] == order and form["client_reference_id"] == [order]
                 and form["mode"] == ["payment"] and form["line_items[0][price_data][currency]"] == ["cny"]
                 and form["line_items[0][price_data][unit_amount]"] == ["1010"])
        if not valid:
            self.send_error(400)
            return
        session = "cs_" + order
        reply = json.dumps({"id": session, "url": "https://checkout.stripe.com/c/pay/" + session}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(reply)))
        self.end_headers()
        self.wfile.write(reply)

    def log_message(self, *args):
        pass


class CreemCheckout(BaseHTTPRequestHandler):
    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        request_id = data.get("request_id")
        product = data.get("product_id")
        self.server.requests.append(request_id)
        if (self.path != "/v1/checkouts" or self.headers.get_content_type() != "application/json"
                or self.headers.get("x-api-key") != self.server.api_key or not request_id
                or product != "prod_credit_pack" or data.get("units", 1) != 1
                or data.get("metadata", {}).get("order_id") != request_id
                or data.get("customer", {}).get("email") != "creem-buyer@example.test"
                or data.get("success_url") != "https://checkout.example/return"):
            self.send_error(400)
            return
        checkout = "ch_" + request_id
        raw = json.dumps({"id": checkout, "object": "checkout", "mode": self.server.mode,
                          "status": "pending", "request_id": request_id, "product": product,
                          "checkout_url": "https://checkout.creem.io/" + checkout}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def log_message(self, *args):
        pass


class PaymentChannelSmoke(unittest.TestCase):
    def test_processor_callbacks_and_wallet_settlement(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            env, container, docker = stack.enter_context(postgres())
            self.sql = lambda sql: docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U", "postgres",
                                         "-d", "llm_gateway", "-c", sql).strip()
            peer = stack.enter_context(ThreadingHTTPServer((HOST, 0), Checkout))
            tls = configure_tls(peer, root)
            peer.socket = peer.context.wrap_socket(peer.socket, server_side=True)
            threading.Thread(target=peer.serve_forever, daemon=True).start()
            stack.callback(peer.shutdown)
            self.admin, self.merchant, self.webhook, peer.credential = (secrets.token_urlsafe(32) for _ in range(4))
            kek = secrets.token_hex(32)
            self.sensitive = [self.merchant, self.webhook, peer.credential, kek]
            settings = {**env, "JAVA_TOOL_OPTIONS": tls["JAVA_TOOL_OPTIONS"], "ZOOWAY_CREDENTIAL_KEY": kek,
                        "SPRING_APPLICATION_JSON": json.dumps({"control":{"payments":{"stripe-api-origin":f"https://{HOST}:{peer.server_port}"}}}),
                        "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin, "ZOOWAY_LOG_DIR": str(root/"jsonl")}
            self.port = stack.enter_context(service("gateway", settings, root, real_catalog=True))
            self.configure(peer.credential)
            self.customer()
            self.epay_scenarios()
            self.stripe_scenarios()
            self.denied_routes()
            snapshots = self.sql("SELECT coalesce(string_agg(config::text,''),'') FROM payment_channel")
            audit = self.sql("SELECT coalesce(string_agg(row_to_json(a)::text,''),'') FROM operator_audit a "
                             "WHERE action LIKE 'payment_channel.%' OR route LIKE '%recharge%'")
            self.assertIn("payment_channel.configured", audit)
            for value in self.sensitive:
                self.assertNotIn(value, snapshots + audit, "Credential persisted in cleartext")
            for path in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                data = path.read_bytes()
                self.assertFalse(any(value.encode() in data for value in self.sensitive), path.name)

    def configure(self, stripe_secret):
        self.common = {"enabled": True, "publicBaseUrl": "https://portal.example", "allowedRedirectOrigins": ["https://site.example"],
                       "currencies": ["CNY"]}
        for channel, extra in (("epay", {"merchantKey": self.merchant, "pid": "123", "gatewayUrl": "https://merchant.example/",
                                         "payTypes": ["alipay"]}),
                               ("stripe", {"secretKey": stripe_secret, "webhookSecret": self.webhook})):
            saved = call(self.port, "PUT", ADMIN + "channels/" + channel, self.admin, {**self.common, **extra})
            self.assertTrue(saved["enabled"])
            self.assertTrue(saved["credentials"])
            self.assertFalse(any(s in json.dumps(saved) for s in self.sensitive))
        only_audit = provision_operator(self.port, self.admin, "audit-reader", ["audit"])["sessionToken"]
        call(self.port, "GET", ADMIN + "channels", only_audit, expect=403)
        self.offer = call(self.port, "POST", ADMIN + "offers", self.admin,
                          {"name":"Fixed CNY","currency":"CNY","amount":"10.10","bonusAmount":"0.91","enabled":True})["id"]

    def customer(self):
        password = secrets.token_urlsafe(24)
        person = call(self.port, "POST", "/admin/accounts/users", self.admin, {"login":"checkout-customer","password":password}, expect=201)["id"]
        self.team = call(self.port, "POST", "/admin/accounts/teams", self.admin, {"name":"Checkout team","billingMode":"PREPAID"},expect=201)["id"]
        call(self.port,"PUT",f"/admin/accounts/teams/{self.team}/members/{person}",self.admin,expect=204)
        self.session = call(self.port,"POST","/portal/v1/api/account/login",body={"login":"checkout-customer","password":password})["sessionToken"]
        options = call(self.port,"GET",PORTAL+"options",self.session)
        self.assertEqual({"epay","stripe"},{channel["channel"] for channel in options["channels"]})
        self.order("stripe",successUrl="https://outside.example/return", expect=400)

    def order(self, channel, expect=200, **extra):
        return call(self.port, "POST", PORTAL+"orders", self.session, {"teamId":self.team,"offerId":self.offer,
                    "channel":channel,**extra},expect=expect)

    def raw(self,method,path,body=None,headers=None):
        with closing(http.client.HTTPConnection(HOST,self.port,timeout=20)) as conn:
            conn.request(method,path,body,headers or {})
            with conn.getresponse() as response:
                return response.status, response.getheader("Content-Type","").split(";")[0], response.read()

    def notify_epay(self, method, fields, patch=None):
        signed = {**fields,"sign_type":"MD5","sign":esign(fields,self.merchant),**(patch or {})}
        encoded = urlencode(signed)
        return self.raw(method,EPAY+"?"+encoded) if method=="GET" else self.raw("POST",EPAY,encoded,
                                                                               {"Content-Type":"application/x-www-form-urlencoded"})

    def assert_credit(self, order):
        rows = self.sql(f"SELECT kind,amount,operator_id FROM billing_wallet_entry WHERE reference='{order}' AND NOT deleted ORDER BY kind")
        amounts = [(kind,Decimal(amount),actor) for kind,amount,actor in [line.split("|") for line in rows.splitlines()]]
        self.assertEqual([("bonus",Decimal("0.91"),"SYSTEM"),("recharge",Decimal("10.10"),"SYSTEM")],amounts)

    def epay_scenarios(self):
        placed = self.order("epay",payType="alipay",successUrl="https://site.example/done")
        order = placed["orderId"]
        query = {k:v[0] for k,v in parse_qs(urlsplit(placed["checkoutUrl"]).query).items()}
        self.assertEqual("/submit.php",urlsplit(placed["checkoutUrl"]).path)
        self.assertEqual(query["sign"],esign(query,self.merchant))
        self.assertEqual((order,"https://portal.example"+EPAY,"10.10"),(query["out_trade_no"],query["notify_url"],query["money"]))
        fields = {"pid":"123","trade_no":"trade-"+order,"out_trade_no":order,"money":"10.10","trade_status":"TRADE_SUCCESS"}
        for invalid in ({"sign":"0"*32},{"money":"100.10"}):
            self.assertEqual((400,"text/plain",b"fail"),self.notify_epay("GET",fields,invalid))
        self.assertEqual((400,"text/plain",b"fail"),self.notify_epay("POST",{**fields,"money":"100.10"}))
        self.assertEqual("pending",self.state(order))
        self.sql(f"UPDATE recharge_order SET status='expired',last_update_time=now() WHERE id='{order}'")
        actions = [lambda method=m: self.notify_epay(method,fields) for m in ("GET","POST","GET","POST")]
        def manually():
            return call(self.port,"POST",ADMIN+"orders/"+order+"/complete",self.admin,
                        {"providerTradeNo":fields["trade_no"],"note":"Verified against the processor statement"})
        with ThreadPoolExecutor(max_workers=5) as pool:
            futures = [pool.submit(f) for f in [*actions,manually]]
            for f in futures[:4]:
                self.assertEqual((200,"text/plain",b"success"),f.result())
            self.assertEqual("paid",futures[-1].result()["status"])
        self.assert_credit(order)
        self.assertEqual("paid",self.state(order))

    def state(self, order):
        return call(self.port,"GET",PORTAL+"orders/"+order,self.session)["status"]

    def notify_stripe(self, event, *, skew=0, bad_key=False, signing_secret=None):
        raw = json.dumps(event,ensure_ascii=False).encode()
        timestamp = str(int(time.time())+skew)
        key = b"incorrect" if bad_key else (signing_secret or self.webhook).encode()
        digest = hmac.new(key,timestamp.encode()+b"."+raw,hashlib.sha256).hexdigest()
        return self.raw("POST",STRIPE,raw,{"Content-Type":"application/json","Stripe-Signature":f"t={timestamp},v1={'0'*64},v1={digest}"})

    def stripe_scenarios(self):
        placed = self.order("stripe")
        order = placed["orderId"]
        self.assertEqual("https://checkout.stripe.com/c/pay/cs_"+order,placed["checkoutUrl"])
        session = {"id":"cs_"+order,"metadata":{"order_id":order},"client_reference_id":order,"mode":"payment",
                   "currency":"cny","amount_total":1010,"status":"complete","payment_status":"paid"}
        def event(kind="completed", **changes):
            return {"type":"checkout.session."+kind,"data":{"object":{**session,**changes}}}
        ok = (200,"text/plain",b"success")
        fail = (400,"text/plain",b"fail")
        self.assertEqual(fail,self.notify_stripe(event(),bad_key=True))
        self.assertEqual(fail,self.notify_stripe(event(),skew=-310))
        self.assertEqual(fail,self.notify_stripe(event(amount_total=1011)))
        self.assertEqual(fail,self.notify_stripe(event(currency="usd")))
        self.assertEqual(fail,self.notify_stripe(event(status="open")))
        self.assertEqual(ok,self.notify_stripe({"type":"customer.created","data":{"object":{}}}))
        self.assertEqual(ok,self.notify_stripe(event(payment_status="unpaid")))
        original_secret, self.webhook = self.webhook, secrets.token_urlsafe(32)
        self.sensitive.append(self.webhook)
        call(self.port,"PUT",ADMIN+"channels/stripe",self.admin,{"webhookSecret":self.webhook})
        self.assertEqual(fail,self.notify_stripe(event(id="cs_another_merchant_session")))
        self.assertEqual(ok,self.notify_stripe(event(payment_status="unpaid"),signing_secret=original_secret))
        self.assertEqual("pending",self.state(order))
        self.assertEqual(ok,self.notify_stripe(event("expired",status="expired",payment_status="unpaid")))
        self.assertEqual("expired",self.state(order))
        self.assertEqual(ok,self.notify_stripe(event("async_payment_succeeded")))
        self.assertEqual(ok,self.notify_stripe(event()))
        self.assertEqual(ok,self.notify_stripe(event("async_payment_failed",payment_status="unpaid")))
        self.assert_credit(order)
        self.assertEqual("paid",self.state(order))
        other = self.order("stripe")["orderId"]
        session.update(id="cs_"+other,metadata={"order_id":other},client_reference_id=other)
        self.assertEqual(ok,self.notify_stripe(event("async_payment_failed",payment_status="unpaid")))
        self.assertEqual("failed",self.state(other))
        self.assertEqual(ok,self.notify_stripe(event("expired",status="expired",payment_status="unpaid")))
        self.assertEqual("failed",self.state(other))
        direct = self.order("stripe")["orderId"]
        session.update(id="cs_"+direct,metadata={"order_id":direct},client_reference_id=direct)
        self.assertEqual(ok,self.notify_stripe(event()))
        self.assert_credit(direct)

    def test_creem_one_time_product_and_referral(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            env, container, docker = stack.enter_context(postgres())
            self.sql = lambda sql: docker("exec", container, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", "-U",
                                          "postgres", "-d", "llm_gateway", "-c", sql).strip()
            peer = stack.enter_context(ThreadingHTTPServer((HOST, 0), CreemCheckout))
            tls = configure_tls(peer, root)
            peer.socket = peer.context.wrap_socket(peer.socket, server_side=True)
            peer.mode, peer.api_key, peer.requests = "prod", secrets.token_urlsafe(32), []
            self.relay = stack.enter_context(socketserver.ThreadingTCPServer((HOST, 0), MailHandler))
            self.relay.context, self.relay.auth = peer.context, peer.auth
            self.relay.mailbox, self.relay.unavailable, self.relay.bad_greeting = Queue(), False, False
            for server in (peer, self.relay):
                threading.Thread(target=server.serve_forever, daemon=True).start()
                stack.callback(server.shutdown)
            self.admin, self.creem_secret, kek = (secrets.token_urlsafe(32), secrets.token_urlsafe(32), secrets.token_hex(32))
            self.sensitive = [peer.api_key, self.creem_secret, kek]
            origin = f"https://{HOST}:{peer.server_port}"
            env.update(tls, CONTROL_ACCOUNTS_ADMIN_TOKEN=self.admin, ZOOWAY_CREDENTIAL_KEY=kek,
                       CONTROL_ACCOUNTS_PERSONAL_WALLET_CURRENCY="USD",
                       CONTROL_SIGNUP_SMTP_HOST=HOST, CONTROL_SIGNUP_SMTP_PORT=str(self.relay.server_address[1]),
                       CONTROL_SIGNUP_SMTP_FROM="portal@example.test",
                       SPRING_APPLICATION_JSON=json.dumps({"control":{"payments":{
                           "creem-api-origin":origin, "creem-test-api-origin":origin}}}))
            for mode in ("prod", "test", "guard"):
                directory = root / mode
                directory.mkdir()
                settings = {**env, "ZOOWAY_LOG_DIR":str(directory/"jsonl")}
                if mode == "test":
                    settings["CONTROL_PAYMENTS_CREEM_ALLOW_TEST_SETTLEMENT"] = "true"
                with service("gateway", settings, directory, real_catalog=True) as self.port:
                    peer.mode = mode
                    if mode == "prod":
                        self.creem_setup(peer)
                        self.creem_live_payments(peer)
                    elif mode == "test":
                        placed = self.creem_order()
                        self.creem_notify(self.creem_event(placed, mode="test"), 200)
                        self.creem_credits(placed)
                        guarded = self.creem_order()
                    else:
                        self.creem_notify(self.creem_event(guarded, mode="test"), 400)
                        call(self.port, "POST", ADMIN+"orders/"+guarded+"/complete", self.admin,
                             {"providerTradeNo":"ord_"+guarded,"note":"test bank statement"}, expect=409)
                        self.assertEqual("pending", self.state(guarded))
                        self.assertEqual("0", self.sql(f"SELECT count(*) FROM billing_wallet_entry WHERE reference='{guarded}'"))
            for path in [*root.rglob("*.log"), *root.rglob("*.jsonl")]:
                self.assertFalse(any(secret.encode() in path.read_bytes() for secret in self.sensitive), path.name)

    def creem_signup(self, address, invitation=None):
        base = "/portal/v1/api/account/"
        password = secrets.token_urlsafe(24)
        call(self.port, "POST", base+"registration/email", body={"email":address}, expect=202)
        recipient, subject, lines = self.relay.mailbox.get(timeout=5)
        self.assertEqual("<" + address + ">", recipient)
        self.assertEqual("门户注册验证码", subject)
        code = lines[1]
        self.assertEqual(43, len(code))
        account = call(self.port, "POST", base+"registration/confirm",
                       body={"email":address, "code":code, "password":password, "inviteCode":invitation}, expect=201)
        session = call(self.port, "POST", base+"login", body={"login":address, "password":password})["sessionToken"]
        self.sensitive.extend((password, code, session))
        return account, session

    def creem_setup(self, peer):
        self.inviter, inviter_session = self.creem_signup("creem-inviter@example.test")
        code = call(self.port, "GET", "/portal/v1/api/billing/referrals", inviter_session)["inviteCode"]
        self.buyer, self.session = self.creem_signup("creem-buyer@example.test", code)
        self.team = self.buyer["teamId"]
        inviter_team = self.inviter["teamId"]
        self.assertEqual(self.inviter["userId"], self.sql(f"SELECT inviter_id FROM referral_profile WHERE personal_team_id='{self.team}'"))
        self.assertEqual("2", self.sql(f"SELECT count(*) FROM billing_wallet WHERE team_id IN ('{self.team}','{inviter_team}') "
                                       "AND currency='USD' AND balance=0 AND reserved=0 AND NOT deleted"))
        call(self.port, "PUT", "/admin/v1/api/billing/referrals/policy", self.admin,
             {"enabled":True,"mode":"every_recharge","rate":"0.10"})
        channel = call(self.port, "PUT", ADMIN+"channels/creem", self.admin,
                       {"enabled":True,"currencies":["USD"],"publicBaseUrl":"https://portal.example","testMode":False,
                        "allowedRedirectOrigins":["https://checkout.example"],"apiKey":peer.api_key,"webhookSecret":self.creem_secret})
        for secret in [peer.api_key, self.creem_secret]:
            self.assertNotIn(secret, json.dumps(channel))
        fixed = {"name":"Creem credits","currency":"USD","amount":"10.10","bonusAmount":"0.91","enabled":True}
        self.offer = call(self.port, "POST", ADMIN+"offers", self.admin, fixed)["id"]
        self.creem_order(expect=400)
        custom = call(self.port, "POST", ADMIN+"offers", self.admin,
                      {**fixed,"name":"Choose an amount","mode":"custom","maxAmount":"20.00"})
        self.order("creem", offerId=custom["id"], amount="12.00", expect=400)
        call(self.port, "PUT", ADMIN+"offers/"+custom["id"], self.admin, {"creemProductId":"prod_fixed_only"}, expect=400)
        self.assertEqual([], peer.requests)
        self.creem_offer("prod_credit_pack")

    def creem_offer(self, product, bonus="0.91"):
        call(self.port, "PUT", ADMIN+"offers/"+self.offer, self.admin,
             {"creemProductId":product,"bonusAmount":bonus})

    def creem_order(self, expect=200):
        reply = self.order("creem", successUrl="https://checkout.example/return", expect=expect)
        if expect == 200:
            order = reply["orderId"]
            self.assertEqual("https://checkout.creem.io/ch_"+order, reply["checkoutUrl"])
            return order

    @staticmethod
    def creem_event(order, tax=0, mode="prod"):
        product = "prod_credit_pack"
        return {"id":"evt_"+order, "eventType":"checkout.completed",
                "object":{"id":"ch_"+order, "object":"checkout", "mode":mode, "status":"completed",
                          "request_id":order, "metadata":{"order_id":order}, "units":1,
                          "product":{"id":product, "billing_type":"onetime","currency":"USD","price":1010},
                          "order":{"id":"ord_"+order,"object":"order","mode":mode,"status":"paid","type":"onetime",
                                   "product":product,"currency":"USD","amount":1010,"sub_total":1010,
                                   "tax_amount":tax,"discount_amount":0,"amount_due":1010+tax,"amount_paid":1010+tax}}}

    def creem_notify(self, event, expected, signature="correct"):
        # Whitespace and the final newline are signed along with the JSON; reserializing the body changes the HMAC.
        raw = (json.dumps(event, indent=2)+"\n").encode()
        headers = {"Content-Type":"application/json"}
        if signature != "missing":
            signed = raw if signature == "correct" else raw.rstrip()
            headers["creem-signature"] = hmac.new(self.creem_secret.encode(), signed, hashlib.sha256).hexdigest()
        status, media, body = self.raw("POST", CREEM, raw, headers)
        self.assertEqual((expected,"text/plain",b"success" if expected == 200 else b"fail"), (status,media,body))

    def creem_live_payments(self, peer):
        plain = self.creem_order()
        taxed = self.creem_order()
        manual = self.creem_order()
        self.assertEqual([plain,taxed,manual], peer.requests)
        self.creem_offer("prod_edited_after_checkout", "5")
        original = self.creem_event(plain)
        for signature in ("missing", "altered"):
            self.creem_notify(original, 400, signature)
        self.creem_notify({"eventType":"subscription.active","object":{}}, 200)
        bad_fields = [
            ("product", {"id":"prod_edited_after_checkout"}), ("product", {"billing_type":"recurring"}),
            ("checkout", {"id":"ch_other"}), ("checkout", {"status":"pending"}), ("checkout", {"mode":"test"}),
            ("order", {"type":"recurring"}), ("order", {"status":"pending"}), ("order", {"currency":"EUR"}),
            ("order", {"product":"prod_other"}), ("order", {"amount_paid":1009}),
            ("order", {"amount_paid":1011,"amount_due":1011}), ("order", {"sub_total":1009,"tax_amount":202,"amount_paid":1211}),
            ("order", {"sub_total":1010,"tax_amount":202,"amount_paid":1213,"amount_due":1213})]
        for field, change in bad_fields:
            with self.subTest(invalid=(field, change)):
                event = self.creem_event(plain)
                target = event["object"] if field == "checkout" else event["object"][field]
                target.update(change)
                self.creem_notify(event, 400)
        self.assertEqual("pending", self.state(plain))
        self.assertEqual("0", self.sql(f"SELECT count(*) FROM billing_wallet_entry WHERE reference='{plain}'"))
        with ThreadPoolExecutor(max_workers=4) as pool:
            list(pool.map(lambda _:self.creem_notify(original, 200), range(4)))
        self.creem_notify(self.creem_event(taxed,tax=202), 200)
        self.creem_notify(self.creem_event(taxed,tax=202), 200)
        self.creem_notify(self.creem_event(taxed,tax=0), 400)
        filled = call(self.port, "POST", ADMIN+"orders/"+manual+"/complete", self.admin,
                      {"providerTradeNo":"ord_"+manual,"note":"Loopback processor statement checked"})
        self.assertEqual((None,None),(filled["providerPaidMinor"],filled["providerTaxMinor"]))
        self.creem_notify(self.creem_event(manual,tax=202), 200)
        for order, paid, vat in ((plain, "1010", "0"), (taxed, "1212", "202"), (manual, "1212", "202")):
            self.creem_credits(order)
            detail = call(self.port, "GET", PORTAL+"orders/"+order, self.session)
            self.assertEqual((paid, vat, "prod_credit_pack", False),
                             (detail["providerPaidMinor"], detail["providerTaxMinor"], detail["creemProductId"], detail["creemTestMode"]))
        self.assertEqual(Decimal("33.03"), Decimal(self.sql(f"SELECT balance FROM billing_wallet WHERE team_id='{self.team}'")))
        self.assertEqual(Decimal("3.03"), Decimal(self.sql(f"SELECT balance FROM billing_wallet WHERE team_id='{self.inviter['teamId']}'")))
        self.creem_offer("prod_credit_pack")
        call(self.port, "PUT", ADMIN+"channels/creem", self.admin, {"testMode":True})
        self.creem_order(expect=400)
        self.assertEqual([plain,taxed,manual], peer.requests)

    def creem_credits(self, order):
        self.assertEqual("paid", self.state(order))
        self.assertEqual("ord_"+order, self.sql(f"SELECT provider_trade_no FROM recharge_order WHERE id='{order}'"))
        rows = self.sql(f"SELECT team_id,kind,amount FROM billing_wallet_entry WHERE reference='{order}' AND operator_id='SYSTEM' ORDER BY kind")
        actual = [(team,kind,Decimal(amount)) for team,kind,amount in [line.split("|") for line in rows.splitlines()]]
        self.assertEqual([(self.team,"bonus",Decimal("0.91")),(self.team,"recharge",Decimal("10.10")),
                          (self.inviter["teamId"],"referral_bonus",Decimal("1.01"))], actual)
        reward = self.sql(f"SELECT count(*) FROM referral_reward WHERE order_id='{order}' AND status='credited' AND amount=1.01")
        self.assertEqual("1", reward)

    def denied_routes(self):
        for method,path in (("GET",STRIPE),("GET",CREEM),("POST",CREEM+"/"),("PUT",EPAY),("GET",EPAY+"/"),("GET",EPAY.replace("notify","%6eotify")),
                            ("GET",EPAY+"/../notify")):
            status,media,data = self.raw(method,path)
            if status==200 and media=="application/json":
                status=json.loads(data)["code"]
            self.assertIn(status,(401,404,405),(method,path,status))
        call(self.port,"GET",PORTAL+"options",expect=401)


if __name__ == "__main__":
    unittest.main()
