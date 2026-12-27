package org.zooway.common.access

import org.zooway.common.delegation.DIAGNOSTIC_AUTHORIZATION_PATH
import org.zooway.common.delegation.DIAGNOSTIC_REPORT_PATH

val operatorPermissions = setOf("security","accounts","catalog","pricing","finance","audit","operations")

/** Public paths are normalized to /admin/... by Gateway; Control uses the matched MVC template. */
fun operatorAllows(scopes: Set<String>, route: String, method: String): Boolean {
    if (route == "/admin/auth/session") return true
    if (route == "/admin/me/portal-password") return scopes.isNotEmpty() && method == "PUT"
    if (route == "/admin/me/navigation-preferences") return scopes.isNotEmpty() && (method == "GET" || method == "PUT")
    if (route == "/admin/settings/site/navigation") return "operations" in scopes && (method == "GET" || method == "PUT")
    if (route == "/admin/accounts/choices/teams") return method == "GET" && scopes.any { it in teamChoiceScopes }
    if (route == "/admin/accounts/choices/users") return method == "GET" && "audit" in scopes
    if (route == DIAGNOSTIC_AUTHORIZATION_PATH) return method == "POST" && "catalog" in scopes
    if (route == DIAGNOSTIC_REPORT_PATH) return method == "PUT" && "catalog" in scopes
    val read = method == "GET" || method == "HEAD"
    if (route == "/admin/settings/test-email") return (read || method == "POST") && ("security" in scopes || "accounts" in scopes)
    val parts = route.removePrefix("/admin/").split('/')
    val domain = parts.first()
    val action = parts.getOrNull(1)
    if (domain == "billing" && action == "tasks") {
        val resource = parts.size == 4 && parts[2].isNotEmpty()
        if (!read) return method == "POST" && resource && parts[3] == "release-concurrency" && "operations" in scopes
        if (method == "GET" && "operations" in scopes && (parts.size == 2 || resource && parts[3] == "attempts")) return true
    }
    if (domain == "billing" && (action in setOf("recharge","referrals","checkin") || route == "/admin/billing/requests/export")) return "finance" in scopes
    if (domain == "pricing" && action == "sync") return "pricing" in scopes
    val required = when (domain) {
        "operations" -> {
            if (action != "storage" || "operations" !in scopes) return false
            return when (parts.getOrNull(2)) {
                null -> read
                "cleanup" -> method == "POST"
                "weeks", "repack" -> "finance" in scopes
                else -> false
            }
        }
        "accounts" -> when (action) {
            "operators","identity-providers","directory-sources" -> "security"
            "org" -> if (parts.size == 3 && parts[2] == "import" && method == "POST") "accounts" else return false
            "operator-audit" -> "audit"
            "business-pools","customer-concurrency-limits" -> "catalog"
            "users","teams","keys" -> "accounts"
            else -> return false
        }
        "catalog","provider-concurrency","outbound" -> "catalog"
        "diagnostics" -> "catalog"
        "pricing" -> "pricing"
        "billing" -> "finance"
        "redemptions" -> "finance"
        "observability","cluster","analytics","dashboard" -> if (read) "audit" else "operations"
        "alerts","inbox","announcements","changelog" -> "operations"
        "settings" -> when (action) {
            "model-api-base","site" -> "operations"
            "model-key-headers","turnstile" -> "security"
            else -> return false
        }
        else -> return false
    }
    return required in scopes || read && "audit" in scopes && domain in setOf("billing","catalog","pricing","alerts","provider-concurrency")
}

private val teamChoiceScopes = setOf("pricing", "catalog", "finance", "audit")
