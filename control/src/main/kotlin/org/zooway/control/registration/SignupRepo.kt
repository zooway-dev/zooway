package org.zooway.control.registration

import org.zooway.control.config.DeploymentTime
import org.zooway.control.http.ControlProblem
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class SignupRepo(private val db: JdbcTemplate) {
    fun now(): Instant = db.queryForObject("SELECT clock_timestamp()", Timestamp::class.java)!!.toInstant()

    fun reserve(email: String, purpose: MailPurpose, subject: MailSubject, digest: String,
                hourlyLimit: Int, clock: () -> Instant): LocalDate? {
        // Concurrent replicas can pick different days before either row exists. Serialize only issuance to
        // this mailbox across purposes until commit. The global quota is claimed last, SMTP runs after commit.
        db.query("SELECT pg_advisory_xact_lock(71001,hashtext(?))", { _, _ -> Unit }, email)
        val now = clock()
        val at = Timestamp.from(now)
        val day = now.atZone(DeploymentTime.zone).toLocalDate()
        val cooling = db.queryForObject("""SELECT EXISTS(SELECT FROM account_email_verification
            WHERE email=? AND next_send_at>? AND NOT deleted)""", Boolean::class.java, email, at)
        if (cooling == true) return null
        db.update("""UPDATE account_email_verification SET deleted=true,attempts_left=0,last_update_time=clock_timestamp()
            WHERE email=? AND purpose=? AND issued_day<>? AND NOT deleted""", email, purpose.key, day)
        db.update("""INSERT INTO account_email_verification(email,purpose,subject_id,subject_epoch,issued_day,token_digest,expires_at,next_send_at)
            VALUES (?,?,?,?,?,?,?,?) ON CONFLICT(email,purpose,issued_day) DO UPDATE SET last_update_time=clock_timestamp(),
            subject_id=excluded.subject_id,subject_epoch=excluded.subject_epoch,token_digest=excluded.token_digest,
            expires_at=excluded.expires_at,next_send_at=excluded.next_send_at,attempts_left=5,deleted=false""",
            email, purpose.key, subject.id, subject.epoch, day, digest, Timestamp.from(now.plusSeconds(600)), Timestamp.from(now.plusSeconds(60)))
        val reserved = db.update("""INSERT INTO account_email_quota(id,window_start,sent)
            VALUES (1,date_trunc('hour',?::timestamptz,?),1) ON CONFLICT(id) DO UPDATE SET last_update_time=clock_timestamp(),
                window_start=excluded.window_start,deleted=false,sent=CASE WHEN account_email_quota.window_start=excluded.window_start
                THEN account_email_quota.sent+1 ELSE 1 END
            WHERE account_email_quota.window_start<>excluded.window_start OR account_email_quota.sent<?""",
            at, DeploymentTime.postgresZone, hourlyLimit)
        if (reserved == 0) throw ControlProblem(HttpStatus.TOO_MANY_REQUESTS, "SIGNUP_MAIL_LIMIT", "email",
            "本小时验证码邮件已达上限，请稍后重试。运营人员可检查 control.signup.smtp.hourly-limit。")
        return day
    }

    fun failedDelivery(email: String, purpose: MailPurpose, day: LocalDate, digest: String) {
        db.update("""UPDATE account_email_verification SET deleted=true,attempts_left=0,next_send_at=statement_timestamp(),
            last_update_time=clock_timestamp() WHERE email=? AND purpose=? AND issued_day=? AND token_digest=? AND NOT deleted""",
            email, purpose.key, day, digest)
    }

    fun candidate(email: String, purpose: MailPurpose, digest: String, owner: UUID?, now: Instant): MailSubject? {
        val at = Timestamp.from(now)
        val subject = db.query("""SELECT subject_id,subject_epoch FROM account_email_verification
            WHERE email=? AND purpose=? AND (?::uuid IS NULL OR subject_id=?) AND token_digest=?
            AND attempts_left>0 AND expires_at>? AND NOT deleted""", { r, _ -> MailSubject(r.getObject(1, UUID::class.java), r.getLong(2)) },
            email, purpose.key, owner, owner, digest, at).singleOrNull()
        if (subject != null) return subject
        db.update("""UPDATE account_email_verification SET attempts_left=attempts_left-1,last_update_time=clock_timestamp()
            WHERE email=? AND purpose=? AND (?::uuid IS NULL OR subject_id=?) AND token_digest<>?
            AND attempts_left>0 AND expires_at>? AND NOT deleted""", email, purpose.key, owner, owner, digest, at)
        return null
    }

    fun consume(email: String, purpose: MailPurpose, digest: String, subject: MailSubject, now: Instant): Boolean =
        db.update("""UPDATE account_email_verification SET attempts_left=0,last_update_time=clock_timestamp()
            WHERE email=? AND purpose=? AND token_digest=? AND subject_id=? AND subject_epoch=? AND attempts_left>0
            AND expires_at>? AND NOT deleted""", email, purpose.key, digest, subject.id, subject.epoch, Timestamp.from(now)) == 1
}
