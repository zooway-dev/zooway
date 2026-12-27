"""First admin on a fresh AccountsFixture database, then personal enrollment on both Gateways."""
import secrets
import unittest
from unittest.mock import patch

import accounts_smoke
from accounts_smoke import AccountsFixture, raw_call


ADMIN = "/admin/v1/api"
PORTAL_LOGIN = "/portal/v1/api/account/login"
SET_PASSWORD = ADMIN + "/me/portal-password"


class M1AdminSmoke(AccountsFixture):
    @classmethod
    def start_services(cls, resources):
        cls.operator_password = secrets.token_urlsafe(24)

        def initialize(host, port, bootstrap):
            # The normal fixture supplies both passwords before creating the test catalog.
            # Exercise the real single-password installer at that same point on an empty DB.
            form = {"login": "admin", "password": cls.operator_password}
            raw_call(port, "POST", ADMIN + "/auth/bootstrap", secrets.token_urlsafe(32), form, expect=401)
            result = raw_call(port, "POST", ADMIN + "/auth/bootstrap", bootstrap, form, expect=201)
            cls.operator_id = result["userId"]
            login = raw_call(port, "POST", ADMIN + "/auth/login", body=form)
            assert login["passwordChangeRequired"] is False
            assert "portalPasswordConfigured" not in login
            cls.operator_session = login["sessionToken"]
            return cls.operator_session

        with patch.object(accounts_smoke, "bootstrap_session", initialize):
            super().start_services(resources)

    def status(self, port, configured):
        info = raw_call(port, "GET", ADMIN + "/auth/session", self.operator_session)
        self.assertEqual(info["userId"], self.operator_id)
        self.assertIs(info["portalPasswordConfigured"], configured)
        self.assertIs(info["canSetPortalPassword"], not configured)

    def test_first_password_and_independent_portal_login(self):
        admin = self.operator_session
        password = secrets.token_urlsafe(24)
        setup = {"currentPassword": self.operator_password, "newPassword": password}
        raw_call(self.remote, "POST", ADMIN + "/auth/bootstrap", self.admin,
                 {"login": "other", "password": password}, expect=409)
        self.assertEqual(self.query_db("""SELECT count(*) FROM account_user u JOIN operator_system_state b
            ON b.user_id=u.id WHERE b.initialized AND NOT u.local_password_enabled AND u.password_hash=''
            AND EXISTS (SELECT FROM account_api_key k WHERE k.user_id=u.id AND k.diagnostic AND NOT k.deleted)"""), "1")
        for port, language in ((self.embedded, "zh-CN"), (self.remote, "en")):
            self.status(port, False)
            failures = [raw_call(port, "POST", PORTAL_LOGIN, body={"login": name, "password": self.operator_password},
                                 headers={"Accept-Language": language}, expect=401)
                        for name in ("admin", self.login_name, secrets.token_hex(12))]
            self.assertEqual(failures[0], failures[1])
            self.assertEqual(failures[0], failures[2])
            self.assertNotIn("portalPasswordConfigured", failures[0])
        raw_call(self.remote, "PUT", SET_PASSWORD, self.session, setup, expect=401)
        raw_call(self.remote, "PUT", SET_PASSWORD, admin, {**setup, "currentPassword": password}, expect=400)
        raw_call(self.embedded, "PUT", SET_PASSWORD, admin, {**setup, "newPassword": self.operator_password}, expect=400)
        self.status(self.remote, False)
        raw_call(self.embedded, "PUT", SET_PASSWORD, admin, setup, expect=204)
        raw_call(self.remote, "PUT", SET_PASSWORD, admin, {**setup, "newPassword": secrets.token_urlsafe(24)}, expect=409)
        raw_call(self.remote, "POST", ADMIN + "/auth/change-password", body={"login": "admin", **setup}, expect=400)
        for port in (self.embedded, self.remote):
            self.status(port, True)
            raw_call(port, "POST", PORTAL_LOGIN, body={"login": "admin", "password": self.operator_password}, expect=401)
            raw_call(port, "POST", ADMIN + "/auth/login", body={"login": "admin", "password": password}, expect=401)
            portal = raw_call(port, "POST", PORTAL_LOGIN, body={"login": "admin", "password": password})
            self.assertTrue(portal.get("sessionToken"))
            self.assertNotIn("portalPasswordConfigured", portal)
        operators = raw_call(self.remote, "GET", ADMIN + "/accounts/operators", admin)
        self.assertTrue(operators)
        self.assertTrue(all("portalPasswordConfigured" not in item for item in operators))
        self.assertEqual(self.query_db("""SELECT count(*) FROM operator_audit WHERE action='operator.portal_password_set'
            AND actor_type='operator' AND user_id::text=target_id AND summary='{}'::jsonb"""), "1")


if __name__ == "__main__":
    unittest.main()
