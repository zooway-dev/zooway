package org.zooway.control.accounts

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.auth.SessionQuery
import org.zooway.control.accounts.recovery.AccountRecoveryQuery
import org.zooway.control.api.portal.account.AccountController
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.registration.MailboxCodesService
import org.zooway.control.registration.MailboxManager
import org.zooway.control.registration.SignupMailClient
import org.zooway.control.registration.SignupRepo

internal class PortalPreferencesTest {
    private fun secret() = UUID.randomUUID().toString()
    private fun AccountFixture.auth() = credentials(MockEnvironment()
        .withProperty("control.accounts.admin-token", secret())
        .withProperty("control.accounts.service-token", secret()))

    @Test fun `password change needs a current proof and revokes only the owner's portal sessions`() {
        PostgresFixture.dml().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val auth = fixture.auth()
            val admin = secret()
            val current = secret()
            val next = secret()
            val user = checkNotNull(fixture.operatorAccounts.initialize("alex", admin, current, null, "installation", mustChange = false))
            val operator = checkNotNull(auth.loginOperator("alex", admin))
            val token = auth.login("alex", current)
            val first = credentialDigest(token)
            val second = credentialDigest(auth.login("alex", current))
            val hash = checkNotNull(SessionQuery(pg.db).portalHash(user))
            assertEquals(true, fixture.profile.me(first)["canChangePassword"])
            val wrong = assertThrows(ControlProblem::class.java) { auth.changePortalPassword(first, secret(), next) }
            assertEquals(HttpStatus.BAD_REQUEST, wrong.statusCode)
            assertEquals("CURRENT_PASSWORD_INVALID", wrong.body.properties?.get("code"))
            for (candidate in listOf(current, admin, "short", "长".repeat(25))) {
                assertThrows(ResponseStatusException::class.java) { auth.changePortalPassword(first, current, candidate) }
            }
            // A concurrent change to the operator password invalidates the previously checked proof.
            assertThrows(ResponseStatusException::class.java) {
                fixture.sessionManager.changePortalPassword(user, first, hash, hash, null)
            }
            assertEquals(user, fixture.profile.me(second)["id"])
            val request = MockHttpServletRequest("PUT", "/account/me/password")
            request.addHeader("Authorization", "Bearer $token")
            val previous = RequestContextHolder.getRequestAttributes()
            val attributes = ServletRequestAttributes(request)
            RequestContextHolder.setRequestAttributes(attributes)
            try {
                pg.portalAccount(auth).password(request, AccountController.PasswordChange(current, next))
            } finally {
                attributes.requestCompleted()
                RequestContextHolder.setRequestAttributes(previous)
            }
            for (digest in listOf(first, second)) {
                assertThrows(ResponseStatusException::class.java) { fixture.profile.me(digest) }
            }
            assertThrows(ResponseStatusException::class.java) { auth.login("alex", current) }
            val fresh = credentialDigest(auth.login("alex", next))
            assertThrows(ResponseStatusException::class.java) {
                fixture.sessionManager.changePortalPassword(user, fresh, hash, hash, fixture.accounts.localOperatorHash(user))
            }
            assertEquals(user, fixture.profile.me(fresh)["id"])
            assertEquals(user, auth.operatorSession(operator).userId)
            assertEquals(1, pg.db.queryForObject("""SELECT count(*) FROM operator_audit
                WHERE action='user.password_changed' AND user_id=? AND target_id=?""", Int::class.java, user, user.toString()))
        }
    }

    @Test fun `SSO-only users cannot set a local password and unauthenticated failures stay identical`() {
        PostgresFixture.dml().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val auth = fixture.auth()
            val user = UUID.randomUUID()
            fixture.accounts.createImported(user, "sso", null, "", "", "")
            val digest = credentialDigest(fixture.sessionManager.issuePortal(user, "sso", null, provider = "directory"))
            assertEquals(false, fixture.profile.me(digest)["canChangePassword"])
            assertThrows(ControlProblem::class.java) { auth.changePortalPassword(digest, "", secret()) }
            assertNull(SessionQuery(pg.db).portalHash(user))
            val disabled = assertThrows(ResponseStatusException::class.java) { auth.login("sso", secret()) }
            val unknown = assertThrows(ResponseStatusException::class.java) { auth.login("unknown", secret()) }
            assertEquals(unknown.statusCode, disabled.statusCode)
            assertEquals(unknown.reason, disabled.reason)
        }
    }

    @Test fun `only empty strings clear contact fields and a replacement mailbox still requires verification`() {
        PostgresFixture.dml().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val codes = SignupRepo(pg.db)
            val mail = SignupMailSettings(host = "localhost", from = "verification@example.test")
            val manager = MailboxManager(codes, fixture.accounts, pg.tx, fixture.audit)
            val service = MailboxCodesService(codes, fixture.passwords, SignupMailClient(mail), mail, manager, AccountRecoveryQuery(pg.db))
            val user = UUID.randomUUID()
            fixture.accounts.createImported(user, "alex", null, "", "alex@example.test", "+12025550123")
            val digest = credentialDigest(fixture.sessionManager.issuePortal(user, "alex", null, provider = "directory"))
            fun update(json: String) = service.contacts(user, pg.mapper.readValue(json, Contacts::class.java))
            update("""{"email":null,"phone":""}""")
            assertEquals("alex@example.test", fixture.profile.me(digest)["email"])
            assertNull(fixture.profile.me(digest)["phone"])
            update("""{"phone":"+12025550124"}""")
            assertEquals("alex@example.test", fixture.profile.me(digest)["email"])
            update("""{"email":""}""")
            assertNull(fixture.profile.me(digest)["email"])
            assertEquals("+12025550124", fixture.profile.me(digest)["phone"])
            assertThrows(ControlProblem::class.java) { update("""{"email":"other@example.test"}""") }
        }
    }
}
