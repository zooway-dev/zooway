package org.zooway.control.accounts.keys

import org.zooway.common.i18n.uiText
import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.ModelKeyIdentity
import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.credentialDigest
import org.zooway.control.accounts.newSecret
import org.zooway.control.accounts.store.AccountRepo
import org.zooway.control.accounts.store.PortalKeyRepo
import org.zooway.control.accounts.store.TeamRepo
import org.zooway.control.audit.OperatorAuditRepo
import org.zooway.control.customerrate.checkStrictTpm
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import org.zooway.control.http.missing
import java.math.BigDecimal
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Component
internal class PortalKeyManager(
    private val keys: PortalKeyRepo,
    private val teams: TeamRepo,
    private val accounts: AccountRepo,
    private val audit: OperatorAuditRepo,
) {
    @Transactional
    fun issue(owner: UUID, input: KeyRequest, modelsGranted: (UUID, Set<String>) -> Boolean): IssuedKey {
        val policy = KeyRetryPolicy(input.retryEnabled == true, input.affinityEnabled == true)
        policy.validate()
        val id = UuidV7.create()
        val tag = input.keyTag
        if (tag != null && !ModelKeyFormat.validTag(tag))
            badInput(uiText("keys.tagFormat"))
        val secret = newSecret(ModelKeyFormat.PREFIX + (tag?.let { "$it-" } ?: ""))
        val conversion = input.allowProtocolConversion ?: true
        val inserted = keys.insert(
            id, credentialDigest(secret), label(input.name, 120), ModelKeyFormat.masked(secret), owner, input.teamId,
            retry = policy.retryEnabled, affinity = policy.affinityEnabled, conversion = conversion,
        )
        if (!inserted) throw ResponseStatusException(HttpStatus.FORBIDDEN)
        val limits = KeyGuardrails(
            expiresAt = input.expiresAt, allowedModels = input.allowedModels, allowedIps = input.allowedIps,
            rpmLimit = input.rpmLimit, tpmLimit = input.tpmLimit, budgetPeriod = input.budgetPeriod,
            budgetLimit = input.budgetLimit, budgetCurrency = input.budgetCurrency,
        )
        saveGuardrails(id, owner, input.teamId, limits, modelsGranted, creating = true)
        audit.auditChange("api_key.created", "api_key", id, input.teamId, owner,
            limits.auditSummary() + mapOf("retryEnabled" to policy.retryEnabled, "affinityEnabled" to policy.affinityEnabled,
                "allowProtocolConversion" to conversion))
        return IssuedKey(id, secret)
    }

    @Transactional
    fun playground(team: UUID, sessionUser: () -> UUID, current: (UUID, UUID) -> ModelKeyIdentity?): ModelKeyIdentity {
        // A cached Gateway session may already have been logged out. Recheck it and the live membership here.
        val user = sessionUser()
        current(user, team)?.let { return it }

        // Hold the same member, user and team rows as a wallet operation until commit. A concurrent
        // removal either prevents issuance or sees and revokes this key. No remote I/O under the lock.
        teams.memberEmail(user, team)
        val id = UuidV7.create()
        val digest = credentialDigest(newSecret(ModelKeyFormat.PREFIX))
        if (!keys.insertPlayground(id, digest, user, team)) {
            // Concurrent first calls from different Pods converge on the partial unique index.
            return current(user, team) ?: throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
        audit.auditChange("playground.created", "api_key", id, team, user)
        return ModelKeyIdentity(user, team, id, digest)
    }

    @Transactional
    fun conversion(user: UUID, key: UUID, allowProtocolConversion: Boolean?) {
        val enabled = allowProtocolConversion ?: badInput("Missing allowProtocolConversion")
        val team = keys.conversion(user, key, enabled) ?: missing()
        audit.auditChange("api_key.conversion_updated", "api_key", key, team, user, mapOf("allowProtocolConversion" to enabled))
    }

    @Transactional
    fun guardrails(owner: UUID, key: UUID, input: KeyGuardrails, ownerTeam: () -> UUID?,
                   modelsGranted: (UUID, Set<String>) -> Boolean) {
        val team = ownerTeam() ?: missing()
        saveGuardrails(key, owner, team, input, modelsGranted)
        audit.auditChange("api_key.guardrails_updated", "api_key", key, team, owner, input.auditSummary())
    }

    private fun saveGuardrails(key: UUID, owner: UUID, team: UUID, input: KeyGuardrails,
                               modelsGranted: (UUID, Set<String>) -> Boolean, creating: Boolean = false) {
        val models = input.allowedModels.orEmpty()
        if (models.size > 1024 || models.any { it.isBlank() || it.length>256 }) badInput("Invalid model whitelist")
        if (models.isNotEmpty() && !modelsGranted(team, models)) badInput("A key may only use models granted to its team")
        if (input.rpmLimit != null && input.rpmLimit < 1 && (creating || input.rpmLimit != -1)) badInput("Invalid RPM limit")
        if (input.tpmLimit != null && input.tpmLimit < 1 && (creating || input.tpmLimit != -1L)) badInput("Invalid TPM limit")
        checkStrictTpm(input.tpmLimit)
        if (input.allowedIps.orEmpty().size > 256) badInput("At most 256 IP networks per key")
        try { input.allowedIps?.forEach(org.zooway.common.access.IpNetwork::parse) }
        catch (_: IllegalArgumentException) { badInput("Invalid IP address or CIDR prefix") }
        if (input.neverExpires == true && input.expiresAt != null) badInput("Specify expiresAt or neverExpires")
        if (input.budgetPeriod != null && input.budgetPeriod !in setOf("daily", "monthly")) badInput("Expected daily or monthly budget")
        val limit = input.budgetLimit?.stripTrailingZeros()
        if (limit != null && limit.signum() > 0 && teams.internalUse(team)) badInput(uiText("team.internalBudget"))
        if (limit != null && (creating || limit != BigDecimal.ONE.negate()) && (limit.signum()<=0 || limit.scale()>18 || limit.precision().toLong()-limit.scale()>24))
            badInput("Expected a positive budget with at most 24 integer and 18 decimal digits")
        val currency = input.budgetCurrency
        if (currency != null && (currency.length != 3 || currency.any { it !in 'A'..'Z' })) badInput("Invalid budget currency")
        val changed = keys.updateGuardrails(
            key, owner, neverExpires = input.neverExpires == true, expiresAt = input.expiresAt,
            allowedModels = input.allowedModels, rpm = input.rpmLimit, tpm = input.tpmLimit, ips = input.allowedIps,
            period = input.budgetPeriod, limit = limit, currency = currency,
        )
        if (changed == 0) missing()
    }

    @Transactional
    fun policy(owner: UUID, key: UUID, policy: KeyRetryPolicy) {
        policy.validate()
        val team = keys.policy(owner, key, policy.retryEnabled, policy.affinityEnabled) ?: missing()
        audit.auditChange("api_key.policy_updated", "api_key", key, team, owner,
            mapOf("retryEnabled" to policy.retryEnabled, "affinityEnabled" to policy.affinityEnabled))
    }

    @Transactional
    fun revoke(owner: UUID, key: UUID) {
        val team = keys.revoke(owner, key) ?: missing()
        accounts.revokeKeyAffinity(key)
        audit.auditChange("api_key.revoked", "api_key", key, team, owner)
    }
}

private fun KeyGuardrails.auditSummary(): Map<String, Any?> = mapOf(
    "expiresAt" to expiresAt?.toString(), "neverExpires" to neverExpires, "allowedModelCount" to allowedModels?.size,
    "allowedIpCount" to allowedIps?.size, "rpmLimit" to rpmLimit, "tpmLimit" to tpmLimit, "budgetPeriod" to budgetPeriod,
    "budgetLimit" to budgetLimit?.toPlainString(), "budgetCurrency" to budgetCurrency,
).filterValues { it != null }
