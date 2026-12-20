package org.zooway.control.walletalerts

import org.zooway.common.i18n.uiText
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.credentials.StoredCredential
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

// This is the authenticated data of existing webhook ciphertext, independent of the table name.
internal const val LOW_BALANCE_CREDENTIAL = "wallet_low_balance_alert"

@Component
internal class LowBalanceManager(private val teams: TeamRepo, private val repo: LowBalanceRepo, private val keys: ManagedCredentials) {
    fun authorize(user: UUID, team: UUID) = teams.requirePrepaidAdmin(user, team)

    @Transactional(readOnly=true)
    fun view(user: UUID, team: UUID): Map<String,Any?> {
        teams.requirePrepaidAdmin(user, team)
        return repo.read(team).view()
    }

    @Transactional
    fun save(user: UUID, team: UUID, input: LowBalanceInput): Map<String,Any?> {
        teams.requirePrepaidAdmin(user, team, locking=true)
        val old = repo.lock(team)
        val hook = when {
            input.clearWebhook && input.webhookUrl != null -> badInput(uiText("balance.conflict"))
            input.clearWebhook -> null
            input.webhookUrl != null -> {
                val sealed = keys.seal(LOW_BALANCE_CREDENTIAL, team.toString(), input.webhookUrl)
                StoredCredential(sealed.version,sealed.ciphertext,"****",sealed.keyCheck)
            }
            else -> old.hook
        }
        val rule = old.copy(enabled=input.enabled ?: old.enabled,threshold=input.checkedThreshold() ?: old.threshold,
            cooldown=input.cooldownMinutes ?: old.cooldown,notifyEmail=input.notifyEmail ?: old.notifyEmail,
            recipients=input.recipients() ?: old.recipients,hook=hook)
        if (rule.cooldown !in 60..43200) badInput(uiText("balance.cooldown"))
        if (rule.enabled && !rule.notifyEmail && hook == null) badInput(uiText("balance.delivery"))
        repo.save(user, rule)
        return rule.view()
    }

    @Transactional
    fun claimTest(user: UUID, team: UUID): LowBalanceDelivery {
        teams.requirePrepaidAdmin(user, team, locking=true)
        val rule = repo.read(team)
        if (!rule.notifyEmail && rule.hook == null) badInput(uiText("balance.configure"))
        if (!repo.hasWalletRule(team)) badInput(uiText("balance.wallet"))
        return repo.claim(team) ?: throw ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,uiText("balance.limit"))
    }
}
