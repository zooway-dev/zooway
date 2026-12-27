package org.zooway.control.registration

import org.zooway.common.i18n.uiText
import org.zooway.common.i18n.UiLanguage
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.Contacts
import org.zooway.control.accounts.recovery.AccountRecoveryQuery
import org.zooway.control.accounts.newSecret
import org.zooway.control.accounts.credentialDigest
import jakarta.annotation.PreDestroy
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import org.zooway.control.http.badInput
import java.io.IOException
import java.time.Instant
import java.util.UUID
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class MailboxCodesService(private val repo: SignupRepo, private val passwords: PasswordHashClient,
                                  private val mail: SignupMailClient, private val settings: SignupMailSettings,
                                  private val manager: MailboxManager, private val accounts: AccountRecoveryQuery) {
    // Eligibility, quota and SMTP stay behind the same bounded asynchronous handoff for every address.
    private val resetMail = ThreadPoolExecutor(2, 2, 0L, TimeUnit.SECONDS, ArrayBlockingQueue(128),
        Thread.ofVirtual().name("portal-reset-mail-", 0).factory())
    private val log = LoggerFactory.getLogger(javaClass)

    class SignupProof(val code: MailCode, val hash: String)

    fun prepareSignup(email: String, token: String, password: String, now: Instant): SignupProof {
        val code = candidate(email, MailPurpose.SIGNUP, token, now = now)
        return SignupProof(code, passwords.hashPassword(password))
    }

    fun requestReset(input: String) {
        val email = signupMailbox(input)
        val language = UiLanguage.current()
        try {
            resetMail.execute {
                try {
                    val account = accounts.forRecovery(email) ?: return@execute
                    language.inContext { send(email, MailPurpose.RESET, MailSubject(account.id, account.epoch)) }
                } catch (failure: Exception) {
                    log.warn("password_reset_mail_unavailable reason={}", failure.javaClass.simpleName)
                }
            }
        } catch (_: RejectedExecutionException) {
            throw ControlProblem(HttpStatus.TOO_MANY_REQUESTS, "MAILBOX_BUSY", "email", uiText("page.429"))
        }
    }

    fun reset(input: String, token: String, password: String) {
        val code = candidate(signupMailbox(input), MailPurpose.RESET, token)
        val operatorHash = manager.operatorHash(code)
        if (passwords.matchesPassword(password, operatorHash)) badInput(uiText("auth.resetPasswordConflict"))
        manager.reset(code, passwords.hashPassword(password), operatorHash)
    }

    fun requestContact(user: UUID, input: String) =
        send(signupMailbox(input), MailPurpose.CONTACT, MailSubject(user, accounts.epoch(user)))

    fun contacts(user: UUID, body: Contacts) {
        val email = body.emailValue()
        val phone = body.phoneValue()
        val code = email?.takeIf(String::isNotEmpty)?.let { candidate(it, MailPurpose.CONTACT, body.code, user) }
        manager.contacts(user, email, phone, code)
    }

    @PreDestroy
    fun stop() {
        resetMail.shutdown()
        if (!resetMail.awaitTermination(5, TimeUnit.SECONDS)) resetMail.shutdownNow()
    }

    fun send(email: String, purpose: MailPurpose, subject: MailSubject, clock: () -> Instant = repo::now) {
        mail.requireConfigured()
        val token = newSecret("")
        val digest = credentialDigest(token)
        val day = manager.reserve(email, purpose, subject, digest, settings.hourlyLimit, clock) ?: return
        try {
            when (purpose) {
                MailPurpose.SIGNUP -> mail.send(email, token)
                MailPurpose.RESET -> mail.sendMessage(email, uiText("mail.reset.subject"), uiText("mail.reset.body", token))
                MailPurpose.CONTACT -> mail.sendMessage(email, uiText("mail.contact.subject"), uiText("mail.contact.body", token))
            }
        } catch (_: IOException) {
            repo.failedDelivery(email, purpose, day, digest)
            log.warn("verification_mail_failed purpose={}", purpose.key)
            throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "SIGNUP_MAIL_UNAVAILABLE", "email", uiText("mail.unavailable"))
        }
    }

    fun candidate(email: String, purpose: MailPurpose, token: String?, owner: UUID? = null, now: Instant = repo.now()): MailCode {
        val digest = token?.takeIf { it.length == 43 }?.let(::credentialDigest).orEmpty()
        val subject = repo.candidate(email, purpose, digest, owner, now) ?: invalidMailCode()
        return MailCode(email, purpose, digest, subject)
    }
}
