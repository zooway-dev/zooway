package org.zooway.control.walletalerts

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.teams.TeamEligibilityQuery
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.outbound.PublicHttpsClient
import org.zooway.control.registration.SignupMailClient
import org.zooway.control.registration.signupMailbox
import jakarta.annotation.PreDestroy
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.springframework.core.env.Environment
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper

@Service
internal class LowBalanceService(private val manager: LowBalanceManager, private val repo: LowBalanceRepo,
                                private val teams: TeamEligibilityQuery, private val mailer: SignupMailClient, private val keys: ManagedCredentials,
                                private val mapper: ObjectMapper, env: Environment) {
    private val testOrigins = env.getProperty("CONTROL_WALLET_ALERT_TEST_ORIGINS", "").split(',').map(String::trim)
        .filter(String::isNotEmpty).toSet().ifEmpty { null }
    private val https = PublicHttpsClient(testOrigins, 3, testLoopback=testOrigins != null)

    fun view(user: UUID, team: UUID) = manager.view(user, team)

    fun save(user: UUID, team: UUID, input: LowBalanceInput): Map<String,Any?> {
        manager.authorize(user, team)
        input.webhookUrl?.let(https::validate)
        return manager.save(user, team, input)
    }

    fun test(user: UUID, team: UUID): Map<String,String> = deliver(manager.claimTest(user, team), test=true)

    fun poll() {
        repeat(32) {
            val delivery = repo.claim() ?: return
            deliver(delivery, test=false)
        }
    }

    private fun deliver(delivery: LowBalanceDelivery, test: Boolean): Map<String,String> {
        val rule = delivery.rule
        val event = mapOf("type" to if (test) "wallet.low_balance.test" else "wallet.low_balance",
            "eventId" to delivery.id.toString(),"teamId" to rule.team.toString(),"currency" to delivery.currency,
            "available" to delivery.available.toPlainString(),"threshold" to rule.threshold.toPlainString())
        val failures = mutableListOf<String>()
        var successes = 0
        rule.hook?.let {
            try {
                https.fetch(keys.open(LOW_BALANCE_CREDENTIAL,rule.team.toString(),it),8192,postJson=mapper.writeValueAsBytes(event))
                successes++
            } catch (_: Exception) {
                failures += "webhook_failed"
            }
        }
        if (rule.notifyEmail) {
            val sent = sendEmail(rule, event)
            successes += sent.first
            if (!sent.second) failures += "email_failed"
        }
        val status = when { failures.isEmpty() -> "delivered"; successes > 0 -> "partial"; else -> "failed" }
        val error = failures.joinToString(",")
        repo.finish(delivery,status,error)
        return mapOf("eventId" to delivery.id.toString(),"status" to status,"error" to error)
    }

    private fun sendEmail(rule: LowBalanceRule, event: Map<String,String>): Pair<Int,Boolean> {
        val timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        val subject = if (event["type"] == "wallet.low_balance.test") uiText("balance.test") else uiText("balance.reminder")
        val message = uiText("balance.message", rule.team, event["available"], event["currency"], event["threshold"])
        var sent = 0
        var after = ""
        do {
            val addresses = if (rule.recipients.isEmpty()) teams.nextAdminEmails(rule.team, after) else rule.recipients
            for (address in addresses) {
                if (System.nanoTime() >= timeout) return sent to false
                // Legacy directory attributes can be empty or malformed. Only real mailboxes are notification recipients.
                val to = try { signupMailbox(address) } catch (_: org.springframework.web.server.ResponseStatusException) { continue }
                try { mailer.sendMessage(to, subject, message); sent++ } catch (_: Exception) { return sent to false }
            }
            if (rule.recipients.isNotEmpty() || addresses.size < 32) break
            after = addresses.last()
        } while (true)
        return sent to (sent > 0)
    }

    @PreDestroy fun close() = https.close()
}
