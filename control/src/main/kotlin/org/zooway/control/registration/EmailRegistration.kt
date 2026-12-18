package org.zooway.control.registration

import org.zooway.common.id.UuidV7
import org.zooway.control.http.ControlProblem
import org.zooway.control.referral.PersonalSignupManager
import java.util.UUID
import org.springframework.http.HttpStatus
import org.zooway.control.accounts.store.AccountRepo
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate

internal data class RegisteredAccount(val userId: UUID, val teamId: UUID)

@Service
internal class EmailRegistration(
    private val personal: PersonalSignupManager,
    private val accounts: AccountRepo,
    private val tx: TransactionTemplate,
    private val codes: MailboxCodesService,
    private val repo: SignupRepo,
) {
    fun sendVerification(address: String) = codes.send(signupMailbox(address), MailPurpose.SIGNUP, signupSubject, ::databaseNow)

    fun register(address: String, token: String, password: String, inviteCode: String? = null): RegisteredAccount {
        val email = signupMailbox(address)
        val proof = codes.prepareSignup(email, token, password, databaseNow())
        val result = tx.execute {
            if (!repo.consume(email, MailPurpose.SIGNUP, proof.code.digest, proof.code.subject, databaseNow())) invalidMailCode()
            val user = UuidV7.create()
            if (!accounts.create(user, email, proof.hash)) return@execute Result.failure<RegisteredAccount>(
                ControlProblem(HttpStatus.CONFLICT, "SIGNUP_ACCOUNT_EXISTS", "email",
                    "An account already uses this verified email or login."))
            Result.success(RegisteredAccount(user, personal.create(user, email, inviteCode)))
        }
        return checkNotNull(result).getOrThrow()
    }

    internal fun databaseNow() = repo.now()
}
