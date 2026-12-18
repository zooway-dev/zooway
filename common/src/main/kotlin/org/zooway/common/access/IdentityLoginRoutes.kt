package org.zooway.common.access

/** Versioned browser APIs. Provider identifiers and authorization codes travel in JSON. */
fun publicIdentityLogin(audience: WebAudience, method: String, path: String): Boolean {
    val base = if (audience == WebAudience.PORTAL) "/account/identity/" else "/auth/identity/"
    if (!path.startsWith(base)) return false
    return when (path.substring(base.length)) {
        "providers" -> method == "GET"
        "oidc/start", "oidc/callback", "oauth2/start", "oauth2/callback", "ldap/login" -> method == "POST"
        else -> false
    }
}
