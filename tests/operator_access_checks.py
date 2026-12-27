"""Two Gateways share operator sessions, one test wallet and one distinct diagnostic Key per operator."""
import json
import secrets
import uuid

from accounts_smoke import WalletRecord, fixture_session, raw_call, wait_for_wallet_records
from local_mode_smoke import wait_for
from model_api_address_checks import model_api_address_checks


ADMIN = "/admin/v1/api"
PORTAL = "/portal/v1/api/account"
MODEL = "fixture/route-fast"


def operator_access_checks(c, db):
    root = fixture_session(c.admin)
    operators = ADMIN + "/accounts/operators"
    seeded, = raw_call(c.a, "GET", operators, root)
    team = seeded["diagnosticTeamId"]
    # The unfunded, release and debit checks below exercise a prepaid payer.
    c.put("billing/wallets/" + team, {"billingMode": "PREPAID"})
    c.put("accounts/teams/" + team + "/models", {"deniedModels": [MODEL], "expectedDeniedModels": []})
    c.publish(MODEL, ["fast"])
    assert seeded["diagnosticKeyId"] and not seeded["passwordChangeRequired"]
    keys = {seeded["diagnosticKeyId"]}
    actors = []
    for login, link in [("operator-one", False), ("operator-two", True)]:
        portal_pwd, temporary, permanent = [secrets.token_urlsafe(24) for _ in range(3)]
        signup = {"login": login, "password": temporary, "permissions": ["catalog"]}
        if link:
            signup["userId"] = raw_call(c.a, "POST", ADMIN + "/accounts/users", root,
                {"login": login, "password": portal_pwd}, expect=201)["id"]
        else:
            signup["portalPassword"] = portal_pwd
        info = raw_call(c.b, "POST", operators, root, signup, expect=201)
        uid, kid = info["userId"], info["diagnosticKeyId"]
        assert info == {"userId": uid, "diagnosticKeyId": kid, "diagnosticTeamId": team} and kid not in keys
        keys.add(kid)
        rejected = raw_call(c.a, "POST", operators, root, signup, expect=409)
        assert rejected["message"] == ("运营账号已存在。（login）" if link else "门户登录名已存在，请通过 userId 关联已有账号。")
        duplicate = raw_call(c.a, "POST", operators, root, signup, headers={"Accept-Language": "en"}, expect=409)
        assert ("Operator already exists" if link else "userId") in duplicate["message"]
        first = raw_call(c.a, "POST", ADMIN + "/auth/login", body={"login": login, "password": temporary})
        assert first == {"passwordChangeRequired": True}
        change = {"login": login, "currentPassword": temporary, "newPassword": portal_pwd}
        invalid = raw_call(c.a, "POST", ADMIN + "/auth/change-password", body=change, expect=400)
        assert "newPassword" in invalid["message"]
        change["newPassword"] = permanent
        raw_call(c.b, "POST", ADMIN + "/auth/change-password", body=change, expect=204)
        raw_call(c.a, "POST", ADMIN + "/auth/change-password", body=change, expect=401)
        raw_call(c.a, "POST", ADMIN + "/auth/login", body={"login": login, "password": portal_pwd}, expect=401)
        raw_call(c.b, "POST", PORTAL + "/login", body={"login": login, "password": permanent}, expect=401)
        operator = raw_call(c.a, "POST", ADMIN + "/auth/login", body={"login": login, "password": permanent})["sessionToken"]
        portal = raw_call(c.b, "POST", PORTAL + "/login", body={"login": login, "password": portal_pwd})["sessionToken"]
        owner_path = ADMIN + f"/accounts/keys/{kid}/owner"
        owner = raw_call(c.b, "GET", owner_path, root)
        assert owner["diagnostic"] and not owner["revoked"] and owner["userId"] == uid and owner["teamId"] == team
        assert set(owner) == {"keyId", "userId", "login", "teamId", "teamName", "diagnostic", "revoked"}
        raw_call(c.b, "GET", owner_path, operator, expect=403)
        raw_call(c.b, "POST", PORTAL + "/keys", portal, {"name": "test", "teamId": team}, expect=403)
        assert not raw_call(c.a, "GET", PORTAL + "/keys", portal)
        actors.append((uid, kid, operator, portal, login, permanent))
    assert c.query("SELECT count(*) FROM account_api_key WHERE diagnostic AND NOT deleted") == "3"

    uid, _, operator, portal, _, _ = actors[0]
    personal_team = raw_call(c.a, "POST", ADMIN + "/accounts/teams", root, {"name": "separate-personal-team"}, expect=201)["id"]
    raw_call(c.a, "PUT", ADMIN + f"/accounts/teams/{personal_team}/members/{uid}", root, expect=204)
    personal = raw_call(c.b, "POST", PORTAL + "/keys", portal, {"name": "personal", "teamId": personal_team}, expect=201)
    owner_path = ADMIN + f"/accounts/keys/{personal['id']}/owner"
    owner = raw_call(c.a, "GET", owner_path, root)
    assert not owner["diagnostic"] and owner["userId"] == uid and owner["teamId"] == personal_team
    payload = {"model": MODEL, "max_tokens": 4, "messages": [{"role": "user", "content": "operator-test"}]}
    model_api_address_checks(c, db, root, operator, portal)
    for gateway in (c.a, c.b):
        assert raw_call(gateway, "GET", ADMIN + "/auth/session", operator)["userId"] == uid
        me = raw_call(gateway, "GET", PORTAL + "/me", portal)
        assert me["id"] == uid and [item["id"] for item in me["teams"]] == [personal_team]
        assert raw_call(gateway, "GET", "/gateway/v1/models", c.key)["data"]
        for method, path in (
            ("POST", "/v1/chat/completions"), ("POST", "/v1/responses"), ("POST", "/v1/messages"),
            ("POST", "/v1beta/models/test:generateContent"), ("POST", "/api/v1/systemone"),
            ("GET", "/v1/models"), ("GET", "/v1/files"), ("GET", "/v1/batches"),
            ("GET", "/v1/media/batches"), ("GET", "/v1/realtime"), ("POST", "/v1/embeddings"),
            ("POST", "/api/v3/images/generations"), ("GET", "/api/v1/tasks"),
        ):
            raw_call(gateway, method, path, c.key, expect=404)
            raw_call(gateway, method, "/gateway" + path, expect=401)
        for path in ("/account/me", "/catalog/models", "/announcements/active"):
            raw_call(gateway, "GET", path, portal, expect=404)
        raw_call(gateway, "POST", "/diagnostics/playground/invoke", operator, payload, expect=404)
        raw_call(gateway, "GET", "/portal/v1/api/announcements/active?size=1")
        for token in (portal, personal["apiKey"], c.admin):
            raw_call(gateway, "GET", ADMIN + "/auth/session", token, expect=401)
            raw_call(gateway, "POST", ADMIN + "/diagnostics", token, payload, expect=401)
        for token in (operator, personal["apiKey"]):
            raw_call(gateway, "GET", PORTAL + "/me", token, expect=401)
        for token in (operator, portal):
            raw_call(gateway, "POST", "/gateway/v1/chat/completions", token, payload, expect=401)
        raw_call(gateway, "POST", ADMIN + "/diagnostics", operator, payload, expect=403)
    assert not c.mock.calls
    raw_call(c.a, "DELETE", PORTAL + "/keys/" + personal["id"], portal, expect=204)
    assert raw_call(c.b, "GET", owner_path, root)["revoked"]

    c.put("catalog/models/native", {"vendorId": "test", "displayName": "Fixture", "category": "chat",
                                   "contextWindow": 1024, "maxOutputTokens": 128})
    rates = {"currency": "CNY", "rates": {"cacheHit": "0", "cacheMiss": "0", "output": "1000000"}}
    raw_call(c.a, "POST", ADMIN + "/pricing/cards?id=diagnostics", root, rates, expect=201)
    raw_call(c.a, "POST", ADMIN + "/pricing/endpoints?id=fast&purpose=PURCHASE", root,
             {"mode": "CARD", "cardId": "diagnostics"}, expect=201)
    raw_call(c.b, "POST", ADMIN + "/pricing/models?id=" + MODEL, root,
             {"rules": [{"id": "test", "mode": "FIXED_LIST", "cardId": "diagnostics"}]}, expect=201)
    c.put("accounts/teams/" + team + "/models", {"deniedModels": [], "expectedDeniedModels": [MODEL]})
    def unfunded():
        try:
            raw_call(c.b, "POST", ADMIN + "/diagnostics", operator, payload, expect=402)
            return True
        except AssertionError as error:
            if "got 403" in str(error):
                return False
            raise
    wait_for(unfunded, bool, "test team model grant visible in Gateway B")
    assert not c.mock.calls
    c.put(f"billing/wallets/{team}/entries/{uuid.uuid4()}", {"currency": "CNY", "amount": "150", "reason": "test balance"})
    for gateway, actor in zip((c.a, c.b), actors):
        raw_call(gateway, "POST", ADMIN + "/diagnostics", actor[2], {**payload, "n": 2}, expect=400)
        statement = f"SELECT hold_state FROM billing_request WHERE hold_team_id='{team}' AND hold_key_id='{actor[1]}' AND NOT hold_deleted AND NOT deleted"
        wait_for(lambda: c.query(statement), lambda state: state == "released", "Protocol rejection releases the unused hold")
    assert not c.mock.calls
    expected = {}
    for gateway, actor in zip((c.a, c.b), actors):
        user, key, token, _, login, _ = actor
        payload["messages"][0]["content"] = login
        if gateway == c.a:
            result = raw_call(gateway, "POST", ADMIN + "/diagnostics", token, payload)
        else:
            result = raw_call(gateway, "POST", ADMIN + "/diagnostics/playground/invoke", token,
                {"endpointId": "fast", "publicModel": MODEL, "body": payload})
        assert result["httpStatus"] == 200 and result["endpointId"] == "fast" and result["usage"]["completionTokens"] == 1
        rid, parent = str(uuid.UUID(result["requestId"])), str(uuid.UUID(result["parentRequestId"]))
        assert rid != parent and c.seen(login) == ["fast"]
        expected[rid] = WalletRecord(4, 4, "settled", "priced", 1, 1, -1)
        row = c.query(f"SELECT count(*) FROM operator_audit WHERE user_id='{user}' AND request_id='{parent}' AND target LIKE '%keyId={key}%' AND http_status=200")
        assert row == "1", (parent, row)
        sql = f"SELECT payload->>'diagnosticRequestId' FROM billing_evidence WHERE request_id='{rid}' AND event='request_outcome' AND payload->>'keyId'='{key}' AND payload->>'teamId'='{team}'"
        wait_for(lambda: c.query(sql), lambda value: value == parent, "child billing evidence links the actual operator and key")
    wait_for_wallet_records(c.query, team, expected)
    for rid in expected:
        assert c.query(f"SELECT count(*) FROM billing_attempt WHERE request_id='{rid}' AND endpoint_id='fast' AND purchase_status='priced' AND purchase_amount=1 AND NOT deleted") == "1"
    assert c.query(f"SELECT balance=148 AND reserved=0 FROM billing_wallet WHERE team_id='{team}'") == "t"

    user, key, token, portal, login, password = actors[1]
    for scope, enabled in [("catalog", False), ("catalog", True)]:
        raw_call(c.a, "PUT", f"{operators}/{user}/{scope}", root, {"enabled": enabled}, expect=204)
        raw_call(c.b, "POST", "/admin/v1/api/diagnostics/playground/invoke", token, {"publicModel": MODEL}, expect=401)
    token = raw_call(c.b, "POST", ADMIN + "/auth/login", body={"login": login, "password": password})["sessionToken"]
    for enabled in (False, True):
        raw_call(c.b, "PUT", f"{operators}/{user}/status", root, {"enabled": enabled}, expect=204)
        raw_call(c.a, "GET", ADMIN + "/auth/session", token, expect=401)
        assert raw_call(c.a, "GET", PORTAL + "/me", portal)["id"] == user
    assert raw_call(c.a,"GET",ADMIN + f"/accounts/keys/{key}/owner",root)["keyId"] == key
    raw_call(c.a, "PUT", f"{operators}/{seeded['userId']}/status", root, {"enabled": False}, expect=409)
    c.stats["operatorAccess"] = {"operators": 3, "testTeams": 1, "distinctKeys": len(keys), "gateways": 2,
        "settledRequests": list(expected), "walletDebits": 2, "pricedPurchases": 2, "endingBalance": 148, "crossUseRejected": True,
        "revocationAcrossPods": True, "preDispatchReleases": 2}
