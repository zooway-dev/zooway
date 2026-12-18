package org.zooway.common.access

/** Only financial CSV downloads use native HTTP errors at the public page boundary. */
fun financialDownloadPath(method: String, path: String): Boolean {
    if (method != "GET" && method != "HEAD") return false
    if (path == "/admin/v1/api/analytics/cost/keys/export") return true
    if (path == "/admin/v1/api/billing/requests/export" || path == "/admin/v1/api/billing/recharge/orders/export") return true
    val prefix = "/portal/v1/api/account/teams/"
    if (!path.startsWith(prefix)) return false
    val resource = path.substring(prefix.length)
    val team = resource.substringBefore('/')
    return team.isNotEmpty() && resource.substringAfter('/', "") in setOf("billing/requests/export", "wallet/entries/export")
}
