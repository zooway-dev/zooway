"""Exercise site settings, daily credits and legacy key dashboards through a packaged Gateway."""
import json
import secrets
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, closing
from datetime import date, timedelta
from decimal import Decimal
from http.server import ThreadingHTTPServer
from pathlib import Path

from accounts_smoke import call, postgres, provision_operator, raw_call
from chat_chain_smoke import HOST, service, service_directory
from email_registration_smoke import configure_tls
from ops_identity_smoke import Siteverify, start


PORTAL = "/portal/v1/api"
ADMIN = "/admin/v1/api"


class OpsWalletSmoke(unittest.TestCase):
    def test_site_checkin_and_key_dashboard(self):
        with ExitStack() as stack:
            root = Path(stack.enter_context(service_directory()))
            verifier = ThreadingHTTPServer((HOST, 0), Siteverify)
            tls = configure_tls(verifier, root)
            verifier.socket = verifier.context.wrap_socket(verifier.socket, server_side=True)
            verifier.secret = secrets.token_urlsafe(32)
            start(stack, verifier)
            env, container, docker = stack.enter_context(postgres())
            self.sql = lambda command: docker("exec", container, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                                              "-U", "postgres", "-d", "llm_gateway", "-c", command).strip()
            self.admin = secrets.token_urlsafe(32)
            settings = {**env, **tls, "CONTROL_ACCOUNTS_ADMIN_TOKEN": self.admin,
                        "CONTROL_TURNSTILE_SITEVERIFY_URL": f"https://{HOST}:{verifier.server_port}/turnstile/v0/siteverify",
                        "ZOOWAY_CREDENTIAL_KEY": secrets.token_hex(32), "CONTROL_BILLING_DASHBOARD_USD_RATES": "CNY=0.25",
                        "SPRING_APPLICATION_JSON": json.dumps({"gateway": {"accounts": {"refresh-interval": "200ms", "snapshot-ttl": "3s"}}})}
            self.port = stack.enter_context(service("gateway", settings, root, real_catalog=True))
            self.site()
            self.user, self.team, self.session = self.customer("ops-wallet")
            self.checkin(verifier.secret)
            self.dashboard()
            print("site audit, per-day single credit, budget and FX, per-key filtered spend and both dashboard aliases passed")

    def site(self):
        site = PORTAL + "/settings/site"
        manage = ADMIN + "/settings/site"
        self.assertEqual("Zooway", call(self.port, "GET", site)["siteName"])
        operator = provision_operator(self.port, self.admin, "site-editor", ["operations"])["sessionToken"]
        call(self.port, "PUT", manage, operator, {"siteName": "Gateway Demo", "logoUrl": "/assets/mark.svg"})
        call(self.port, "PUT", manage, operator, {"siteName": None, "footerText": "Footer"})
        for url in ("javascript:bad", "//foreign.example", "/%2foutside"):
            call(self.port, "PUT", manage, operator, {"logoUrl": url}, expect=400)
        self.assertEqual("/assets/mark.svg", call(self.port, "GET", site)["logoUrl"])
        self.assertEqual("", call(self.port, "PUT", manage, operator, {"logoUrl": ""})["logoUrl"])
        self.assertEqual("3", self.sql("SELECT count(*) FROM operator_audit WHERE action='site.settings_updated'"))
        call(self.port, "GET", ADMIN + "/billing/checkin/policy", operator, expect=403)

    def customer(self, login):
        password = secrets.token_urlsafe(24)
        person = call(self.port, "POST", ADMIN + "/accounts/users", self.admin, {"login": login, "password": password}, expect=201)["id"]
        team = call(self.port, "POST", ADMIN + "/accounts/teams", self.admin,
                    {"name": login, "billingMode": "PREPAID", "currency": "CNY"}, expect=201)["id"]
        call(self.port, "PUT", f"{ADMIN}/accounts/teams/{team}/members/{person}", self.admin, {"teamAdmin": True}, expect=204)
        session = call(self.port, "POST", PORTAL + "/account/login", body={"login": login, "password": password})["sessionToken"]
        return person, team, session

    def checkin(self, secret):
        claim = PORTAL + "/billing/checkin"
        policy = ADMIN + "/billing/checkin/policy"
        call(self.port, "PUT", policy, self.admin, {"enabled": True, "currency": "CNY", "minAmount": "1.21", "maxAmount": "1.21"})
        # An active corporate teamAdmin has no personal-wallet provenance.
        call(self.port, "POST", claim, self.session, expect=409)
        self.sql(f"INSERT INTO referral_profile(user_id,personal_team_id) VALUES ('{self.user}','{self.team}') "
                 "ON CONFLICT(user_id) DO UPDATE SET personal_team_id=excluded.personal_team_id")
        call(self.port, "PUT", policy, self.admin, {"currency": "USD"})
        call(self.port, "POST", claim, self.session, expect=409)
        call(self.port, "PUT", policy, self.admin, {"currency": "CNY"})
        call(self.port, "PUT", ADMIN + "/settings/turnstile", self.admin, {"enabled": True, "protectCheckin": True,
             "siteKey": "public-fixture", "secretKey": secret, "allowedHostnames": ["portal.example"]})
        call(self.port, "POST", claim, self.session, {"turnstileToken": "foreign-host"}, expect=400)
        self.assertEqual("0", self.sql("SELECT count(*) FROM checkin_record"))

        def redeem(_):
            # Inspect the business code because concurrent requests race for the same database key.
            import http.client
            with closing(http.client.HTTPConnection(HOST, self.port, timeout=15)) as conn:
                conn.request("POST", claim, json.dumps({"turnstileToken": "valid"}),
                             {"Authorization": "Bearer " + self.session, "Content-Type": "application/json"})
                return json.loads(conn.getresponse().read())["code"]
        with ThreadPoolExecutor(max_workers=8) as pool:
            codes = list(pool.map(redeem, range(8)))
        self.assertEqual([200] + [409] * 7, sorted(codes))
        status = call(self.port, "GET", claim + "/status", self.session)
        self.assertTrue(status["signedToday"] and status["currencyMatches"])
        self.assertEqual((1, "1.21"), (status["streak"], status["records"][0]["amount"]))
        self.assertEqual("1|1.21|SYSTEM", self.sql("SELECT count(*),sum(amount),min(operator_id) FROM billing_wallet_entry WHERE kind='checkin_bonus'"))
        self.assertEqual(Decimal("1.21"), Decimal(self.sql(f"SELECT balance FROM billing_wallet WHERE team_id='{self.team}'")))

    def dashboard(self):
        def issue(name, **limits):
            return call(self.port, "POST", PORTAL + "/account/keys", self.session, {"teamId": self.team, "name": name, **limits}, expect=201)
        a = issue("spending", budgetLimit="8.00", budgetPeriod="monthly")
        other = issue("other")
        self.sql(f"UPDATE billing_wallet SET balance=20.10,reserved=1.10 WHERE team_id='{self.team}'")
        for k, amount in ((a, "2.0001"), (other, "7.001")):
            self.sql("INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,key_id,sale_status,sale_currency,sale_amount) "
                     f"VALUES (gen_random_uuid()::text,now(),now(),'{self.team}','{k['id']}','priced','CNY',{amount})")
        usage = "/gateway/dashboard/billing/usage"
        sub = "/gateway/v1/dashboard/billing/subscription"
        for _ in range(40):
            try:
                snapshot = raw_call(self.port, "GET", sub, a["apiKey"])
                break
            except AssertionError:
                time.sleep(.15)
        else:
            self.fail("dashboard key never became available")
        self.assertEqual("billing_subscription", snapshot["object"])
        self.assertFalse(snapshot["unlimited"])
        self.assertEqual(Decimal("5.9999"), Decimal(snapshot["available_balance"]))
        used = raw_call(self.port, "GET", usage, a["apiKey"])
        self.assertEqual("2.0001", used["total_amount"])
        self.assertAlmostEqual(Decimal("1.499975"), Decimal(str(snapshot["hard_limit_usd"])) - Decimal(str(used["total_usage"])) / 100)
        today = date.fromisoformat(call(self.port, "GET", PORTAL + "/billing/checkin/status", self.session)["today"])
        ranged = f"?start_date={today}&end_date={today + timedelta(days=1)}"
        self.assertEqual(used, raw_call(self.port, "GET", usage.replace("/dashboard", "/v1/dashboard") + ranged, a["apiKey"]))
        raw_call(self.port, "GET", usage + "?start_date=2020-01-01&end_date=2024-01-01", a["apiKey"], expect=400)
        self.sql(f"UPDATE account_team SET billing_mode='POSTPAID',credit_currency='CNY',credit_limit=15 WHERE id='{self.team}'")
        post = raw_call(self.port, "GET", sub, other["apiKey"])
        self.assertEqual(Decimal("5.9989"), Decimal(post["available_balance"]))
        self.sql(f"UPDATE account_team SET credit_limit=-1 WHERE id='{self.team}'")
        self.assertEqual(100000000, raw_call(self.port, "GET", sub.replace("/v1/", "/"), other["apiKey"])["hard_limit_usd"])
        self.sql("INSERT INTO billing_request(request_id,first_seen_at,accepted_at,team_id,key_id,sale_status,sale_currency,sale_amount) "
                 f"VALUES(gen_random_uuid()::text,now(),now(),'{self.team}','{other['id']}','priced','USD',1.03)")
        mixed = raw_call(self.port, "GET", usage, other["apiKey"])
        self.assertEqual("USD", mixed["currency"])
        self.assertEqual(Decimal("2.78025"), Decimal(mixed["total_amount"]))
        self.assertEqual({"CNY": "7.001", "USD": "1.03"}, mixed["used_by_currency"])
        self.sql(f"UPDATE account_team SET credit_limit=100,credit_currency='EUR' WHERE id='{self.team}'")
        raw_call(self.port, "GET", sub, other["apiKey"], expect=409)
        raw_call(self.port, "GET", sub, expect=401)
        raw_call(self.port, "GET", sub, "sk-invalid", expect=401)
        self.sql(f"UPDATE account_api_key SET diagnostic=true WHERE id='{other['id']}'")
        # After a stale snapshot the primary denies a converted diagnostic key as well.
        from http.client import HTTPConnection
        with closing(HTTPConnection(HOST, self.port, timeout=10)) as conn:
            conn.request("GET", sub, headers={"Authorization": "Bearer " + other["apiKey"]})
            self.assertIn(conn.getresponse().status, (401, 403))
        self.sql(f"UPDATE account_api_key SET deleted=true WHERE id='{a['id']}'")
        raw_call(self.port, "GET", sub, a["apiKey"], expect=401)


if __name__ == "__main__":
    unittest.main()
