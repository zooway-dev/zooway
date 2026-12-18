package org.zooway.control.registration

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.newSecret
import org.zooway.control.accounts.recovery.AccountRecoveryQuery
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal class PortalMailboxTest {
    private fun resetOnce(manager: MailboxManager, code: MailCode) =
        runCatching { manager.reset(code, "opaque-new-hash") }.isSuccess

    @Test fun `recovery uses the current active local mailbox and claims its epoch once across concurrent resets`() {
        PostgresFixture.open().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val account = fixture.accounts
            val recovery = AccountRecoveryQuery(pg.db)
            val codes = SignupRepo(pg.db)
            val mail = SignupMailSettings(host="localhost", from="verification@example.test")
            val delivered = ConcurrentHashMap<String, String>()
            val relay = object : SignupMailClient(mail) {
                override fun sendMessage(to: String, subject: String, text: String) { delivered[to] = text.lines()[1] }
            }
            val manager = MailboxManager(codes, account, pg.tx, fixture.audit)
            val service = MailboxCodesService(codes, fixture.passwords, relay, mail, manager, recovery)
            val user = UUID.randomUUID()
            val second = UUID.randomUUID()
            val email = "recover@example.test"
            val next = "changed@example.test"
            assertTrue(account.create(user, email, "fixture"))
            assertTrue(account.create(second, "other@example.test", "fixture"))
            service.requestContact(user, next)
            val contact = delivered.getValue(next)
            assertThrows(ControlProblem::class.java) { service.contacts(second, Contacts(next, code=contact)) }
            assertThrows(ControlProblem::class.java) { service.reset(next, contact, "password-for-test") }
            service.contacts(user, Contacts(next, code=contact))
            assertThrows(ControlProblem::class.java) { service.contacts(user, Contacts(next, code=contact)) }
            assertNull(recovery.forRecovery(email))
            assertEquals(user, recovery.forRecovery(next)?.id)
            val code = newSecret("")
            manager.reserve(next, MailPurpose.RESET, MailSubject(user, 1), credentialDigest(code), 10, codes::now).also { assertNull(it) }
            pg.db.update("UPDATE account_email_verification SET next_send_at='epoch' WHERE email=?", next)
            manager.reserve(next, MailPurpose.RESET, MailSubject(user, 1), credentialDigest(code), 10, codes::now)
            val proof = service.candidate(next, MailPurpose.RESET, code)
            Executors.newFixedThreadPool(2).use { pool ->
                val attempts = (1..2).map { pool.submit<Boolean> { resetOnce(manager, proof) } }
                assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
            }
            assertEquals(2L, recovery.epoch(user))
            service.stop()
        }
    }

    @Test fun `changed contact or SSO conversion after issuance cannot complete an old recovery`() {
        PostgresFixture.open().use { pg ->
            val fixture = AccountFixture(pg.db, pg.tx)
            val account = fixture.accounts
            val recovery = AccountRecoveryQuery(pg.db)
            val codes = SignupRepo(pg.db)
            val manager = MailboxManager(codes, account, pg.tx, fixture.audit)
            val owner = UUID.randomUUID()
            val email = "stale@example.test"
            assertTrue(account.create(owner, email, "before"))
            val digest = credentialDigest("a".repeat(43))
            val subject = MailSubject(owner, 1)
            manager.reserve(email, MailPurpose.RESET, subject, digest, 10, codes::now)
            val code = MailCode(email, MailPurpose.RESET, digest, subject)
            pg.db.update("UPDATE account_user SET local_password_enabled=false WHERE id=?", owner)
            assertThrows(ControlProblem::class.java) { manager.reset(code, "unexpected") }
            assertNull(recovery.forRecovery(email))
            pg.db.update("UPDATE account_user SET local_password_enabled=true,email='other@example.test' WHERE id=?", owner)
            assertThrows(ControlProblem::class.java) { manager.reset(code, "unexpected") }
            assertEquals("before", pg.db.queryForObject("SELECT password_hash FROM account_user WHERE id=?", String::class.java, owner))
            assertEquals(1L, recovery.epoch(owner))
        }
    }
}
