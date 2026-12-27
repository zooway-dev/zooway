package org.zooway.control.registration

import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.audit.OperatorAuditRepo
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate

@Component
internal class MailboxManager(private val codes: SignupRepo, private val accounts: AccountRepo, private val tx: TransactionTemplate,
                              private val audit: OperatorAuditRepo) {
    // The cooldown lookup after the mailbox advisory lock must see an issuer that just committed on another replica.
    private val issuance = TransactionTemplate(tx.transactionManager!!).apply {
        isolationLevel = TransactionDefinition.ISOLATION_READ_COMMITTED
    }

    fun reserve(email: String, purpose: MailPurpose, subject: MailSubject, digest: String,
                limit: Int, clock: () -> Instant): LocalDate? = issuance.execute {
        codes.reserve(email, purpose, subject, digest, limit, clock)
    }

    fun operatorHash(code: MailCode) = accounts.localOperatorHash(code.subject.id)

    fun reset(code: MailCode, passwordHash: String, operatorHash: String? = null) = tx.executeWithoutResult {
        consume(code)
        if (!accounts.reset(code.subject.id, code.email, code.subject.epoch, passwordHash)) invalidMailCode()
        // The UPDATE now owns the user row, also used by operator changes. Reject a stale BCrypt check.
        if (accounts.localOperatorHash(code.subject.id) != operatorHash) invalidMailCode()
        audit.auditChange("user.password_reset", "user", code.subject.id, actor = code.subject.id)
    }

    fun contacts(user: UUID, email: String?, phone: String?, code: MailCode?) = tx.executeWithoutResult {
        if (!email.isNullOrEmpty()) consume(code ?: invalidMailCode())
        accounts.contacts(user, email, phone, code?.subject?.epoch)
        audit.auditChange("user.contacts_updated", "user", user, actor=user,
            summary = mapOf("emailProvided" to (email != null), "phoneProvided" to (phone != null)))
    }

    private fun consume(code: MailCode) {
        if (!codes.consume(code.email, code.purpose, code.digest, code.subject, codes.now())) invalidMailCode()
    }
}
