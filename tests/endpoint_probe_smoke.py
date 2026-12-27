"""Operator previews and minimal probes through real embedded + remote Gateways, with local DashScope only."""
from datetime import datetime, timezone
from decimal import Decimal
from unittest.mock import patch
from urllib.parse import urlencode
import unittest
import uuid

from accounts_smoke import prepare_fixture_diagnostics, call, confirmed_probe
from bailian_media_smoke import DashScope, IMAGE_MODEL, VIDEO_MODEL, NATIVE_VIDEO, SIGNED
from local_mode_smoke import wait_for
import ops_finance_smoke
from media_prepaid_smoke import MediaPrepaidFixture


class EndpointProbeSmoke(MediaPrepaidFixture):
    # The first snapshot can precede Protocol validation. Let the ordinary Key become visible
    # inside the fixture's 32 s limit, then grant and probe immediately after a real 403.
    gateway_overrides = {"GATEWAY_ACCOUNTS_REFRESH_INTERVAL": "15s"}

    def configure_models(self):
        super().configure_models()
        # Configure the denial before either Gateway takes its first access snapshot.
        prepare_fixture_diagnostics(self.control, self.admin, denied=[IMAGE_MODEL])

    def sql(self, statement):
        return self.docker("exec", self.container, "psql", "-XqAt", "-v", "ON_ERROR_STOP=1",
                           "-U", "postgres", "-d", "llm_gateway", "-c", statement).strip()

    def page(self, path, method="GET", body=None, *, gateway=None, expect=200):
        return call(gateway or self.a, method, "/admin/v1/api" + path, self.admin, body, expect=expect)

    def preview(self, gateway, model, api):
        path = "/diagnostics/endpoints/bl-" + model
        data = self.page(path + "/estimate", "POST", {"protocol": api}, gateway=gateway)
        return data["estimate"]

    def receipt(self, model, report):
        query = {k: report[k] for k in ("requestId", "taskId") if report.get(k)}
        return self.page(f"/catalog/endpoints/bl-{model}/probe/receipt?" + urlencode(query), gateway=self.b).get("receipt")

    def test_operator_previews_single_image_video_and_no_background_resubmission(self):
        admin = self.page("/accounts/operators")
        team = next(row["diagnosticTeamId"] for row in admin if row["login"] == "fixture-operator")
        wallet = "/billing/wallets/" + team
        self.page(wallet, "PUT", {"billingMode": "PREPAID"}, expect=204)
        self.page(wallet + "/entries/" + str(uuid.uuid4()), "PUT",
                  {"currency": "CNY", "amount": "100", "reason": "isolated diagnostic test"}, expect=204)

        # Read-only calls must not create a task, reserve funds, publish a pool or call the supplier.
        dashboard = self.page("/dashboard/readiness")
        self.assertGreater(dashboard["published"], 0)
        personal = self.page("/pricing/preview?targetMode=new_personal_user")
        self.assertEqual(personal["targetMode"], "new_personal_user")
        trial = self.page("/pricing/preview?" + urlencode({"teamId": team, "publicModel": VIDEO_MODEL,
                          "api": "dashscope-video", "unit": "videoSecond", "quantity": "2",
                          "at": datetime.now(timezone.utc).isoformat()}))
        line = trial["models"][0]["apis"][0]["endpoints"][0]
        self.assertEqual(Decimal(str(line["purchaseAmount"])), Decimal("2"))
        cost = self.page("/analytics/cost?teamId=" + team)
        self.assertEqual(cost["byKey"], [])
        pool = str(uuid.uuid4())
        impact = self.page("/accounts/business-pools/" + pool + "/preview", "POST",
                           {"publicModel": VIDEO_MODEL, "api": "dashscope-video", "endpoints": ["bl-" + VIDEO_MODEL],
                            "businessId": "sample", "teamId": team})
        self.assertEqual(len(impact["samples"]), 3)
        self.assertEqual(impact["legacyCalls"], 0)
        self.assertNotIn(pool, str(self.page("/accounts/business-pools")))

        def video_limits(resolution):
            self.page("/pricing/prepaid-media/bl-" + VIDEO_MODEL + "/dashscope-video", "PUT",
                      {"maxVideoSeconds": 30, "allowVideoInput": True, "maxInputImages": 0,
                       "videoResolution": resolution}, expect=204)

        video_limits("720p")
        conflict = self.preview(self.b, VIDEO_MODEL, "dashscope-video")
        self.assertIn("预付", conflict["blocked"])
        image = self.preview(self.a, IMAGE_MODEL, "openai-images")
        self.assertEqual((image["calls"], Decimal(image["amount"])), (1, Decimal("2")))
        target = "/diagnostics/endpoints/bl-" + IMAGE_MODEL
        self.assertEqual(self.page(target + "/probe", "POST", {"protocol": "openai-images"})["estimate"], image)
        self.page(target + "/probe", "POST", {"protocol": "openai-images",
                  "confirmation": {**image, "amount": "0"}}, expect=409)
        self.assertEqual(self.sql("SELECT count(*) FROM async_task_resource"), "0")
        self.assertEqual(Decimal(self.page(wallet)["reserved"]), 0)
        self.assertEqual(self.vendor.calls, [])

        denied = confirmed_probe(self.a, self.admin, "bl-" + IMAGE_MODEL, "openai-images")
        self.assertEqual((denied["httpStatus"], denied["state"]), (403, "fail"), denied)
        self.assertEqual(self.vendor.calls, [])
        untouched = self.page(wallet)
        self.assertEqual((Decimal(untouched["balance"]), Decimal(untouched["reserved"])), (100, 0))

        # Leave the old, denied snapshot installed. The next probe must succeed without waiting or retrying.
        self.page(f"/accounts/teams/{team}/models", "PUT",
                  {"deniedModels": [], "expectedDeniedModels": [IMAGE_MODEL]}, expect=204)
        picture = confirmed_probe(self.a, self.admin, "bl-" + IMAGE_MODEL, "openai-images")
        self.assertEqual("pass", picture["state"], picture)
        self.assertNotIn(SIGNED, str(picture))
        self.assertEqual(len(self.vendor.calls), 1)
        self.assertEqual(self.vendor.calls[0][2]["n"], 1)
        billed = wait_for(lambda: self.receipt(IMAGE_MODEL, picture), lambda r: r and r.get("amount"),
                          "synchronous image purchase receipt", timeout=20, interval=.2)
        self.assertEqual(Decimal(billed["amount"]), 2)
        self.assertEqual(billed["usage"]["output_image_count"], 1)
        # Gateway delivery can follow the purchase receipt from Protocol.
        debit = f"""SELECT amount FROM billing_wallet_entry WHERE team_id='{uuid.UUID(team)}'
            AND kind='sale' AND request_id='{uuid.UUID(picture["requestId"])}'"""
        sales = wait_for(lambda: self.sql(debit), bool, "diagnostic image debit", timeout=20, interval=.2)
        self.assertEqual([Decimal(value) for value in sales.splitlines()], [Decimal("-2")])
        settled = self.page(wallet)
        self.assertEqual((Decimal(settled["balance"]), Decimal(settled["reserved"])), (98, 0))

        # The file route must keep the same scope and bypass the normal JSON success envelope.
        report = self.page("/analytics/cost?teamId=" + team)
        window = urlencode({"teamId": team, "currency": "CNY", "from": report["from"], "to": report["to"]})
        download = "/admin/v1/api/analytics/cost/keys/export?" + window
        csv_rows = ops_finance_smoke.OpsFinanceSmoke.download(self, download, self.admin)
        self.assertTrue(csv_rows)
        self.assertEqual({row["keyId"] for row in report["byKey"]}, {row["keyId"] for row in csv_rows})
        self.assertEqual({row["teamId"] for row in csv_rows}, {team})
        self.assertEqual(sum(Decimal(row["cost"]) for row in csv_rows), Decimal("2"))
        ops_finance_smoke.OpsFinanceSmoke.download(self, download, self.portal_session, 401)

        video_limits("480p")
        clip = confirmed_probe(self.b, self.admin, "bl-" + VIDEO_MODEL, "dashscope-video")
        self.assertEqual(clip["state"], "processing", clip)
        self.assertEqual(Decimal(clip["estimate"]["amount"]), 2)
        self.assertNotIn("vendor-", str(clip))
        posts = [r for r in self.vendor.calls if r[0] == "POST" and r[1] == NATIVE_VIDEO]
        self.assertEqual(len(posts), 1)
        self.assertEqual(posts[0][2]["parameters"], {"duration": 2, "resolution": "480P"})
        done = wait_for(lambda: self.receipt(VIDEO_MODEL, clip), lambda r: r and r.get("amount"),
                        "original asynchronous task and posted cost", timeout=24, interval=.25)
        self.assertEqual((done["taskId"], done["taskStatus"]), (clip["taskId"], "succeeded"))
        self.assertEqual(Decimal(done["amount"]), Decimal(str(done["usage"]["duration"])))
        recovered = self.receipt(VIDEO_MODEL, {"requestId": clip["requestId"]})
        self.assertEqual(recovered, done)
        saved = self.page("/catalog/endpoints/bl-" + VIDEO_MODEL + "/probe")
        self.assertEqual(saved["receipt"], done)
        self.assertIsNone(self.receipt(IMAGE_MODEL, clip))
        self.assertIsNone(self.receipt(VIDEO_MODEL, {**clip, "requestId": picture["requestId"]}))
        self.assertGreaterEqual(self.page("/dashboard/readiness")["verified"], 2)
        self.assertEqual(len([r for r in self.vendor.calls if r[0] == "POST"]), 2)
        self.assertNotIn("private-signature", str(self.page("/catalog/endpoints/bl-" + VIDEO_MODEL + "/probe")))

        def reject(handler):
            handler.server.calls.append((handler.command, handler.path, handler.body(), handler.headers))
            handler.send({"code": "Throttling"}, 429)

        with patch.object(DashScope, "do_POST", reject):
            rejected = confirmed_probe(self.a, self.admin, "bl-" + VIDEO_MODEL, "dashscope-video")
        self.assertEqual(rejected["httpStatus"], 429)
        self.assertEqual(rejected["state"], "fail")
        self.assertEqual(len([r for r in self.vendor.calls if r[0] == "POST"]), 3)
        request = str(uuid.UUID(rejected["requestId"]))
        self.assertEqual(self.sql("SELECT task_status,submission_retries,next_recovery_at=TIMESTAMPTZ 'epoch' "
                                  f"FROM async_task_resource WHERE submission_request_id='{request}'"), "rejected|0|t")
        self.assertEqual(self.sql("SELECT count(*) FROM async_task_resource b JOIN account_api_key k ON k.id=b.concurrency_key_id "
                                  "WHERE b.kind='media' AND k.diagnostic"), "2")


if __name__ == "__main__":
    unittest.main(verbosity=2)
