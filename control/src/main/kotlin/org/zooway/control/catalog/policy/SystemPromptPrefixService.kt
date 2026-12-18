package org.zooway.control.catalog.policy

import org.zooway.control.catalog.CatalogRevisionManager
import org.zooway.control.catalog.ModelCatalogRepo
import org.zooway.control.catalog.runtime.RuntimeCatalogQuery
import org.zooway.control.http.ControlProblem
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

@Service
internal class SystemPromptPrefixService(
    private val query: RuntimeCatalogQuery,
    private val revisions: CatalogRevisionManager,
    private val repo: ModelCatalogRepo,
) {
    fun list() = query.systemPromptPrefixes()

    fun write(scope: String, target: String, prefix: String?, remove: Boolean) {
        if (scope !in setOf("global", "team", "user", "public_model", "endpoint"))
            invalidPrefix("scope", "Use global, team, user, public_model or endpoint")
        if (scope == "global" && target.isNotEmpty() || scope != "global" && (target.isBlank() || target.length > 256 || target.any(Char::isISOControl)))
            invalidPrefix("target", "Supply the target ID only for a scoped prefix")
        val id: Any = if (scope == "team" || scope == "user") {
            val uuid = try { UUID.fromString(target) } catch (_: IllegalArgumentException) { null }
            uuid?.takeIf { it.toString().equals(target, ignoreCase = true) } ?: invalidPrefix("target", "Expected a UUID")
        } else target
        if (prefix != null && (prefix.isBlank() || prefix.length > 8192 || prefix.toByteArray(Charsets.UTF_8).size > 8192 || '\u0000' in prefix))
            invalidPrefix("prefix", "Use 1 to 8192 UTF-8 bytes of nonblank text")

        revisions.tryChange {
            if (!remove && scope != "global" && !query.prefixTargetExists(scope, id))
                invalidPrefix("target", "The target does not exist")
            val changed = when {
                remove -> repo.removePromptPrefix(scope, id.toString())
                prefix == null -> {
                    if (!repo.hasPromptPrefix(scope, id.toString())) invalidPrefix("prefix", "Supply the prefix when creating the rule")
                    false
                }
                else -> repo.writePromptPrefix(scope, id.toString(), prefix)
            }
            val action = if (remove) "catalog.system_prompt_prefix_removed" else "catalog.system_prompt_prefix_updated"
            repo.audit(action, "system_prompt_prefix", if (scope == "global") scope else "$scope:$id",
                mapOf("scope" to scope, "changed" to changed))
            changed
        }
    }
}

private fun invalidPrefix(field: String, detail: String): Nothing =
    throw ControlProblem(HttpStatus.BAD_REQUEST, "SYSTEM_PROMPT_PREFIX_INVALID", field, detail)
