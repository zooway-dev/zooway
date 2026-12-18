package org.zooway.gateway.tasks

import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.CatalogConsumer
import org.springframework.stereotype.Component

@Component
internal class TaskRetryPolicies : CatalogConsumer {
    private data class Snapshot(val providers: Map<String, String>, val rules: Map<Int, List<RuntimeCatalog.TaskRetryRule>>)
    @Volatile private var snapshot = Snapshot(emptyMap(), emptyMap())

    override fun prepare(catalog: RuntimeCatalog): () -> Unit {
        // Kotlin's stable sort preserves the operator's order among equally specific rules.
        val priority = compareByDescending<RuntimeCatalog.TaskRetryRule> { it.providerId() != null }
            .thenByDescending { it.messageContains() != null }
        val rules = catalog.taskRetryRules().sortedWith(priority).groupBy { it.status() }
        val next = Snapshot(catalog.endpoints().associate { it.id() to it.providerId() }, rules)
        return { snapshot = next }
    }

    fun maxRetries(endpoint: String, status: Int, message: String?): Int {
        val current = snapshot
        val provider = current.providers[endpoint] ?: return 0
        for (rule in current.rules[status].orEmpty()) {
            if (rule.providerId() != null && rule.providerId() != provider) continue
            val fragment = rule.messageContains()
            if (fragment == null || message?.contains(fragment) == true) return rule.maxRetries()
        }
        return 0
    }
}
