package org.zooway.control.registration

import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.recovery.AccountRecoveryQuery
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.billing.wallet.WalletRepo
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.referral.PersonalSignupManager
import org.zooway.control.referral.ReferralRepo
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus

internal class EmailRegistrationRetentionTest {
    private fun signup(pg: PostgresFixture, clock: (() -> Instant)? = null, deliver: (String) -> Unit): EmailRegistration {
        val settings = SignupMailSettings(host = "localhost", from = "signup@example.test")
        val relay = object : SignupMailClient(settings) {
            override fun send(to: String, token: String) = deliver(token)
        }
        val fixture = AccountFixture(pg.db, pg.tx)
        val repo = SignupRepo(pg.db)
        val accounts = fixture.accounts
        val manager = MailboxManager(repo, accounts, pg.tx, fixture.audit)
        val codes = MailboxCodesService(repo, fixture.passwords, relay, settings, manager, AccountRecoveryQuery(pg.db))
        return object : EmailRegistration(PersonalSignupManager(TeamRepo(pg.db),WalletRepo(pg.db),ReferralRepo(pg.db)),
            accounts, pg.tx, codes, repo) {
            override fun databaseNow() = clock?.invoke() ?: super.databaseNow()
        }
    }

    @Test fun `failed delivery invalidates only its digest and permits immediate resend`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val email = "resend@example.test"
            var failed = ""
            val sender = signup(pg) { failed = it; throw IOException("SMTP unavailable") }
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, assertThrows(ControlProblem::class.java) { sender.sendVerification(email) }.statusCode)
            assertEquals(true, pg.db.queryForObject("""SELECT deleted AND attempts_left=0 AND next_send_at<=now()
                FROM account_email_verification WHERE email=? AND token_digest=?""", Boolean::class.java, email, credentialDigest(failed)))
            assertThrows(ControlProblem::class.java) { sender.register(email, failed, "test-password-long") }
            var replacement = ""
            val retry = signup(pg) { replacement = it }
            retry.sendVerification(email)
            retry.register(email, replacement, "test-password-long")
        }
    }

    @Test fun `registration with matching mailbox names picks two root teams and grants each a manual owner`() {
        PostgresFixture.open().use { pg ->
            var token = ""
            val service = signup(pg) { token = it }
            val registrations = listOf("sam@first.test", "sam@second.test").map { email ->
                service.sendVerification(email)
                service.register(email, token, "test-password-long")
            }
            assertNotEquals(registrations.first().teamId, registrations.last().teamId)
            for (account in registrations) {
                assertEquals(true, pg.db.queryForObject("""SELECT m.team_admin AND m.portal_access AND NOT m.deleted
                    AND NOT s.deleted AND t.org_depth=0 FROM account_member m JOIN account_member_source s USING(user_id,team_id)
                    JOIN account_team t ON t.id=m.team_id WHERE m.user_id=? AND m.team_id=? AND s.source_id='manual'""",
                    Boolean::class.java, account.userId, account.teamId))
                assertEquals(true, pg.db.queryForObject("""SELECT v.snapshot->>'name'=t.name AND v.snapshot->>'billingMode'='PREPAID'
                    AND v.org_path='/' FROM account_team_version v JOIN account_team t ON t.id=v.team_id
                    WHERE v.team_id=?""", Boolean::class.java, account.teamId))
            }
        }
    }

    @Test fun `email invitation binds at registration and invalid code rolls back both account and verification consumption`() {
        PostgresFixture.open().use { pg ->
            var token = ""
            val sender = signup(pg) { token = it }
            val email = "owner@example.test"
            sender.sendVerification(email)
            val owner = sender.register(email,token,"test-password-long")
            val code = pg.db.queryForObject("SELECT code FROM referral_profile WHERE user_id=?",String::class.java,owner.userId)!!
            val invited = "invited@example.test"
            sender.sendVerification(invited)
            val versions = pg.db.queryForObject("SELECT count(*) FROM account_team_version", Int::class.java)!!
            assertThrows(org.springframework.web.server.ResponseStatusException::class.java) {
                sender.register(invited,token,"test-password-long","absent")
            }
            assertEquals(0,pg.db.queryForObject("SELECT count(*) FROM account_user WHERE email=?",Int::class.java,invited))
            assertEquals(versions, pg.db.queryForObject("SELECT count(*) FROM account_team_version", Int::class.java))
            val result = sender.register(invited,token,"test-password-long",code)
            assertEquals(versions + 1, pg.db.queryForObject("SELECT count(*) FROM account_team_version", Int::class.java))
            assertEquals(listOf(owner.userId,result.teamId),pg.db.queryForObject(
                "SELECT inviter_id,personal_team_id FROM referral_profile WHERE user_id=?",
                { r,_ -> listOf(r.getObject(1,UUID::class.java),r.getObject(2,UUID::class.java)) },result.userId))
        }
    }

    @Test fun `two Controls resend across midnight and a late SMTP failure leaves the new code usable`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val email = "overlap@example.test"
            val sent = CountDownLatch(1)
            val release = CountDownLatch(1)
            val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
            var at = midnight.minusSeconds(10)
            var first = ""
            val slow = signup(pg, { at }) {
                first = it
                sent.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                throw IOException("Late SMTP refusal")
            }
            var code = ""
            val fast = signup(pg, { at }) { code = it }
            Executors.newSingleThreadExecutor().use { other ->
                val pending = other.submit { assertThrows(ControlProblem::class.java) { slow.sendVerification(email) } }
                try {
                    check(sent.await(10, TimeUnit.SECONDS))
                    at = midnight.plusSeconds(10)
                    fast.sendVerification(email)
                    assertEquals("",code)
                    at = midnight.plusSeconds(51)
                    fast.sendVerification(email)
                } finally { release.countDown() }
                pending.get(10, TimeUnit.SECONDS)
            }
            assertEquals(5, pg.db.queryForObject("""SELECT attempts_left FROM account_email_verification
                WHERE email=? AND token_digest=? AND NOT deleted""", Int::class.java, email, credentialDigest(code)))
            assertEquals(2,pg.db.queryForObject("SELECT count(DISTINCT tableoid) FROM account_email_verification WHERE email=?",Int::class.java,email))
            assertThrows(ControlProblem::class.java) { fast.register(email,first,"test-password-long") }
            fast.register(email, code, "test-password-long")
        }
    }

    @Test fun `nightly cleanup drops an entire issuance day only after its last code has expired for 48 hours`() {
        PostgresFixture.open().retainingOnFailure { pg ->
            val midnight = LocalDate.now(DeploymentTime.zone).atStartOfDay(DeploymentTime.zone).toInstant()
            var at = midnight.minusSeconds(1)
            val codes = mutableListOf<String>()
            val service = signup(pg,{ at }) { codes.add(it) }
            service.sendVerification("old@example.test")
            service.sendVerification("renewed@example.test")
            val old = pg.db.queryForObject("SELECT tableoid::regclass::text FROM account_email_verification WHERE email='old@example.test'",String::class.java)!!
            at = midnight.plusSeconds(61)
            service.sendVerification("renewed@example.test")
            at = midnight.plusSeconds(48*3600+599)
            pg.partitions().accounts(at)
            assertEquals(true,pg.db.queryForObject("SELECT to_regclass(?) IS NOT NULL",Boolean::class.java,old))
            assertThrows(ControlProblem::class.java) { service.register("old@example.test",codes.first(),"test-password-long") }
            at = midnight.plusSeconds(48*3600+601)
            pg.partitions().accounts(at)
            assertEquals(true,pg.db.queryForObject("SELECT to_regclass(?) IS NULL",Boolean::class.java,old))
            assertEquals(listOf("renewed@example.test"),pg.db.queryForList("SELECT email FROM account_email_verification",String::class.java))
        }
    }
}
