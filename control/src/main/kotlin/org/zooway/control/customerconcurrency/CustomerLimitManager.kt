package org.zooway.control.customerconcurrency

import org.zooway.control.http.validationMessage
import org.zooway.control.customerconcurrency.store.CustomerLimitRepo
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.server.ResponseStatusException

@Service
internal class CustomerLimitManager(private val limits: CustomerLimitRepo) {
    @Transactional
    fun save(ruleId: UUID, config: CustomerConcurrencyLimitConfig) {
        if (config.limit < 0 || config.preallocatePercent !in 0..100 || config.batchSize < 1) badInput("Invalid concurrency limit")
        if (!limits.teamExists(config.teamId)) badInput("Unknown team")
        val target = target(config)
        val existing = limits.ruleId(config.teamId, config.scope, target)
        if (existing != null && existing != ruleId) throw ResponseStatusException(HttpStatus.CONFLICT, validationMessage("field.limitId", existing))
        val count = limits.save(ruleId, config.scope, config.teamId, target, config.limit, config.preallocatePercent, config.batchSize)
        if (count == 0) throw ResponseStatusException(HttpStatus.CONFLICT, "Rule ID already belongs to a different limit")
    }

    private fun target(config: CustomerConcurrencyLimitConfig): String {
        val target = config.target
        if (config.scope == "team") {
            if (target != null) badInput("A team limit has no target")
            return ""
        }
        if (target.isNullOrBlank() || target.length > 256 || target.any(Char::isISOControl)) badInput("Invalid limit target")
        when (config.scope) {
            "api_key" -> {
                val key = try { UUID.fromString(target) } catch (_: IllegalArgumentException) { badInput("Invalid API key ID") }
                if (!limits.keyExists(key, config.teamId)) badInput("Unknown API key for this team")
                return key.toString()
            }
            "public_model" -> if (!limits.modelExists(target, config.teamId)) badInput("Unknown public model")
            "endpoint" -> if (!limits.endpointExists(target)) badInput("Unknown endpoint")
            else -> badInput("Unknown concurrency scope")
        }
        return target
    }
}
