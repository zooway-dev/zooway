package org.zooway.control.catalog.policy

import org.zooway.common.catalog.RuntimeCatalog.ChatFailover
import org.zooway.common.catalog.RuntimeCatalog.TaskRetryRule
import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.runtime.RuntimeCatalogQuery
import org.zooway.control.http.badInput
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException

@Service
internal class CatalogRetryService(
    private val query: RuntimeCatalogQuery,
    private val revisions: CatalogRevisionManager,
    private val repo: ModelCatalogRepo,
) {
    fun rules() = query.consistent { revision() to taskRetryRules() }
    fun chat() = query.consistent { revision() to chatFailover() }

    private fun replace(matches: (Long) -> Boolean, update: () -> Unit) {
        revisions.change {
            if (!matches(query.revision())) throw ResponseStatusException(
                HttpStatus.PRECONDITION_FAILED, "Catalog changed while editing retry rules")
            update()
        }
    }

    fun replace(rules: List<TaskRetryRule>, matches: (Long) -> Boolean) =
        replace(matches) {
            val providers = repo.retryProviderIds()
            validate(rules, providers)
            repo.writeRetryRules(rules)
        }

    fun chat(policy: ChatFailover, matches: (Long) -> Boolean) = replace(matches) {
        val defaults = policy.defaultStatuses() ?: badInput("Missing defaultStatuses")
        val overrides = policy.endpointStatuses() ?: badInput("Missing endpointStatuses")
        val endpoints = repo.retryEndpointIds()
        if (!endpoints.containsAll(overrides.keys)) badInput("Unknown chat failover endpoint")
        for (statuses in listOf(defaults) + overrides.values) {
            if (statuses == null || statuses.any { it == null || it != 429 && it !in 500..599 })
                badInput("Chat failover accepts provider HTTP 429 and 500 through 599")
        }
        repo.writeChatFailover(policy)
        repo.audit("catalog.chat_failover_updated", "chat_failover", "global", mapOf(
            "defaultStatuses" to defaults.sorted(), "endpointOverrideCount" to overrides.size))
    }

    private fun validate(rules: List<TaskRetryRule>, providers: Set<String>) {
        val seen = mutableSetOf<Triple<String?, Int, String?>>()
        for (rule in rules) {
            if (rule.status() !in 400..599 || rule.maxRetries() < 0) badInput("Expected an HTTP error status and a nonnegative retry count")
            if (rule.providerId() != null && rule.providerId() !in providers) badInput("Unknown retry rule provider")
            val fragment = rule.messageContains()
            if (fragment != null && (fragment.isBlank() || fragment.length > 512 || '\u0000' in fragment))
                badInput("Use a nonblank message fragment of at most 512 characters, or null for all messages")
            if (!seen.add(Triple(rule.providerId(), rule.status(), fragment))) badInput("Duplicate task retry rule")
        }
    }
}
