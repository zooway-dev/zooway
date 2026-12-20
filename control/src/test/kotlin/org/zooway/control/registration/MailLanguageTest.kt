package org.zooway.control.registration

import org.zooway.common.i18n.UiLanguage
import org.zooway.control.PostgresFixture
import org.zooway.control.accounts.AccountFixture
import org.zooway.control.accounts.recovery.AccountRecoveryQuery
import org.zooway.control.api.admin.settings.TestMailController
import org.zooway.control.asTestOperator
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.pageApi
import org.zooway.control.pageResult
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders.ACCEPT_LANGUAGE
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.setup.MockMvcBuilders

internal class MailLanguageTest {
    private val settings = SignupMailSettings(host = "localhost", from = "sender@example.test")
    private val letters = LinkedBlockingQueue<Pair<String, String>>()
    private val relay = object : SignupMailClient(settings) {
        override fun sendMessage(to: String, subject: String, text: String) {
            letters.add(subject to text)
        }
    }

    @Test
    fun `administrator test mail uses the request language for the message and the result`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val route = "/admin/settings/test-email"
            val audit = pg.db.queryForObject("""INSERT INTO operator_audit(user_id,actor_type,method,route)
                VALUES (?,'operator','POST',?) RETURNING id,create_time""",
                { rs, _ -> AuditAttempt(rs.getLong(1), rs.getTimestamp(2)) },
                UUID.fromString("00000000-0000-0000-0000-000000000001"), route)
            val service = TestMailService(settings, relay, TestMailQuery(pg.db))
            val mvc = MockMvcBuilders.standaloneSetup(TestMailController(service))
                .pageApi(pg.mapper).build()
            val result = mvc.perform(post(route).with { it.asTestOperator() }.header(ACCEPT_LANGUAGE, "en")
                .requestAttr(AuditAttempt::class.java.name, audit).contentType(MediaType.APPLICATION_JSON)
                .content("""{"email":"admin@example.test"}""")).andReturn().response.pageResult(pg.mapper)
            assertTrue(result.at("/data/sent").asBoolean())
            assertTrue(result.at("/data/message").asString().startsWith("The SMTP server accepted"))
            val (title, body) = letters.remove()
            assertEquals("Gateway email delivery test", title)
            assertTrue(body.startsWith("An administrator sent this test email."))
            assertTrue(letters.isEmpty())
        }
    }

    @Test
    fun `reset worker captures the request language and leaves the next caller independent`() {
        PostgresFixture.dml().retainingOnFailure { pg ->
            val f = AccountFixture(pg.db, pg.tx)
            val repo = SignupRepo(pg.db)
            val codes = MailboxCodesService(repo, f.passwords, relay, settings,
                MailboxManager(repo, f.accounts, pg.tx, f.audit), AccountRecoveryQuery(pg.db))
            try {
                val user = UUID.randomUUID()
                assertTrue(f.accounts.create(user, "first@example.test", "fixture"))
                assertTrue(f.accounts.create(UUID.randomUUID(), "second@example.test", "fixture"))
                UiLanguage.from("en").inContext { codes.requestReset("first@example.test") }
                val (subject, body) = requireNotNull(letters.poll(5, TimeUnit.SECONDS))
                assertEquals("Portal password reset code", subject)
                assertEquals("Your password reset code (valid for 10 minutes):", body.lines().first())
                assertEquals(43, body.lines()[1].length)
                codes.requestReset("second@example.test")
                assertEquals("门户密码重置验证码", requireNotNull(letters.poll(5, TimeUnit.SECONDS)).first)
                UiLanguage.EN.inContext { codes.requestContact(user, "other@example.test") }
                assertEquals("Verify your portal contact email", letters.remove().first)
            } finally {
                codes.stop()
            }
        }
    }
}
