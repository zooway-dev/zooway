package org.zooway.control.accounts

import java.util.UUID
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.mock.env.MockEnvironment
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.auth.SessionQuery
import org.zooway.control.accounts.operator.OperatorAccountService
import org.zooway.control.accounts.recovery.AccountRecoveryQuery
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.config.bootstrap.ControlBootstrapConfiguration
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.registration.MailPurpose
import org.zooway.control.registration.MailSubject
import org.zooway.control.registration.MailboxCodesService
import org.zooway.control.registration.MailboxManager
import org.zooway.control.registration.SignupMailClient
import org.zooway.control.registration.SignupRepo

internal class M1AdminTest {
    private fun password() = UUID.randomUUID().toString()
    private fun AccountFixture.auth() = credentials(MockEnvironment()
        .withProperty("control.accounts.admin-token", password())
        .withProperty("control.accounts.service-token", password()))

    @Test fun `single environment password stays temporary and cannot sign in to the portal`() {
        PostgresFixture.dml().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val auth = fixture.auth()
            val temporary = password()
            val settings = ControlDatabaseSettings("", "", "", initialAdminPassword = temporary)
            ControlBootstrapConfiguration().initializeOperator(settings, fixture.operatorAccounts).afterSingletonsInstantiated()
            assertNull(auth.loginOperator("admin", temporary))
            val missing = assertThrows(ResponseStatusException::class.java) { auth.login("unknown", temporary) }
            val disabled = assertThrows(ResponseStatusException::class.java) { auth.login("admin", temporary) }
            assertEquals(missing.statusCode, disabled.statusCode)
            assertEquals(missing.reason, disabled.reason)
            val current = password()
            auth.changeOperatorPassword("admin", temporary, current, null, "/admin/auth/change-password")
            val token = checkNotNull(auth.loginOperator("admin", current))
            val owner = auth.operatorSession(token)
            val status = auth.portalPasswordStatus(owner.userId, credentialDigest(token))
            assertEquals(mapOf("portalPasswordConfigured" to false, "canSetPortalPassword" to true), status)
        }
    }

    @Test fun `an SSO portal owner cannot enroll even when linked to a local operator`() {
        PostgresFixture.dml().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val auth = fixture.auth()
            fixture.operatorAccounts.initialize("admin", password(), null, null, "installation")
            val id = UUID.randomUUID()
            fixture.accounts.createImported(id, "employee", null, "", "", "")
            val initial = password()
            val current = password()
            fixture.operatorAccounts.create(OperatorAccountService.Create("it", initial, setOf("accounts"), userId = id))
            auth.changeOperatorPassword("it", initial, current, null, "/admin/auth/change-password")
            val token = checkNotNull(auth.loginOperator("it", current))
            val digest = credentialDigest(token)
            assertEquals(mapOf("portalPasswordConfigured" to false, "canSetPortalPassword" to false), auth.portalPasswordStatus(id, digest))
            val denied = assertThrows(ResponseStatusException::class.java) {
                auth.setPortalPassword(auth.operatorSession(token), digest, current, password())
            }
            assertEquals(HttpStatus.CONFLICT, denied.statusCode)
            assertNull(SessionQuery(pg.db).portalHash(id))
        }
    }

    @Test fun `stale operator proof and mailbox recovery cannot merge the two passwords`() {
        PostgresFixture.dml().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val auth = fixture.auth()
            val current = password()
            val portal = password()
            val id = checkNotNull(fixture.operatorAccounts.initialize("owner", current, null, null, "bootstrap", mustChange = false))
            val token = checkNotNull(auth.loginOperator("owner", current))
            val proof = checkNotNull(SessionQuery(pg.db).operatorPassword("owner"))
            auth.setPortalPassword(auth.operatorSession(token), credentialDigest(token), current, portal)
            // An operator change started before enrollment cannot commit a password matching the new portal password.
            assertThrows(ResponseStatusException::class.java) {
                fixture.sessionManager.changeOperatorPassword(proof, fixture.passwords.hashPassword(portal), null, null, "/admin/auth/change-password")
            }
            val email = "owner@example.test"
            fixture.accounts.contacts(id, email, null, null)
            val codes = SignupRepo(pg.db)
            val manager = MailboxManager(codes, fixture.accounts, pg.tx, fixture.audit)
            val recovery = AccountRecoveryQuery(pg.db)
            val settings = SignupMailSettings(host = "localhost", from = "verification@example.test")
            val service = MailboxCodesService(codes, fixture.passwords, SignupMailClient(settings), settings, manager, recovery)
            try {
                val code = newSecret("")
                val subject = MailSubject(id, recovery.epoch(id))
                manager.reserve(email, MailPurpose.RESET, subject, credentialDigest(code), 10, codes::now)
                val rejected = assertThrows(ResponseStatusException::class.java) { service.reset(email, code, current) }
                assertEquals(HttpStatus.BAD_REQUEST, rejected.statusCode)
                assertNotNull(auth.login("owner", portal))
                val replacement = password()
                service.reset(email, code, replacement)
                assertNotNull(auth.login("owner", replacement))
                assertNotNull(auth.loginOperator("owner", current))
            } finally {
                service.stop()
            }
        }
    }
}
