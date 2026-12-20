package org.zooway.control.registration

import org.zooway.common.i18n.uiText
import org.zooway.control.http.ControlProblem
import java.util.UUID
import org.springframework.http.HttpStatus

internal enum class MailPurpose(val key: String) {
    SIGNUP("signup"), RESET("password_reset"), CONTACT("contact_email")
}

internal data class MailSubject(val id: UUID, val epoch: Long)
internal val signupSubject = MailSubject(UUID(0, 0), 0)

internal class MailCode(val email: String, val purpose: MailPurpose, val digest: String, val subject: MailSubject)

internal fun invalidMailCode(): Nothing = throw ControlProblem(HttpStatus.BAD_REQUEST, "SIGNUP_VERIFICATION_INVALID", "code",
    uiText("mail.expired"))
