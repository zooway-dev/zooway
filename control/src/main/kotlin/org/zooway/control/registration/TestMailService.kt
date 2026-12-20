package org.zooway.control.registration

import org.zooway.common.i18n.uiText
import org.zooway.common.i18n.UiLanguage
import org.zooway.control.audit.AuditAttempt
import org.zooway.control.config.SignupMailSettings
import org.zooway.control.http.ControlProblem
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import javax.net.ssl.SSLException
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class TestMailService(settings: SignupMailSettings, private val mail: SignupMailClient, private val quota: TestMailQuery) {
    private val missing = buildList {
        if (settings.host.isBlank()) add("CONTROL_SIGNUP_SMTP_HOST")
        if (settings.from.isBlank()) add("CONTROL_SIGNUP_SMTP_FROM")
    }
    private val limit = minOf(10, settings.hourlyLimit)

    fun status(): Map<String, Any> = mapOf("configured" to missing.isEmpty(), "missing" to missing, "hourlyLimit" to limit)

    fun send(actor: UUID, attempt: AuditAttempt, email: String): Map<String, Any> {
        if (missing.isNotEmpty()) throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "TEST_MAIL_UNCONFIGURED",
            "email", uiText("mail.missing", missing.joinToString(UiLanguage.current().listSeparator)))
        val address = try {
            signupMailbox(email)
        } catch (_: ControlProblem) {
            throw ControlProblem(HttpStatus.BAD_REQUEST, "TEST_MAIL_ADDRESS", "email", uiText("mail.address"))
        }
        if (!quota.allowed(actor, attempt, limit)) throw ControlProblem(HttpStatus.TOO_MANY_REQUESTS,
            "TEST_MAIL_LIMIT", "email", uiText("mail.limit", limit))
        try {
            mail.sendMessage(address, uiText("mail.test.subject"), uiText("mail.test.body"))
        } catch (failure: Exception) {
            // Never return or log the SMTP reply, transport exception, address or authentication data.
            val reason = when (failure) {
                is UnknownHostException -> uiText("mail.dns")
                is ConnectException -> uiText("mail.connect")
                is SSLException -> uiText("mail.tls")
                is SocketTimeoutException -> uiText("mail.timeout")
                else -> uiText("mail.failed")
            }
            throw ControlProblem(HttpStatus.BAD_GATEWAY, "TEST_MAIL_FAILED", "email", reason)
        }
        return mapOf("sent" to true, "message" to uiText("mail.sent"))
    }
}
