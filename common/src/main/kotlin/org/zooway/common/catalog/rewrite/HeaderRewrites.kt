package org.zooway.common.catalog.rewrite

import org.zooway.common.access.ModelKeyFormat
import org.zooway.common.access.ModelKeyHeaders
import org.zooway.common.catalog.RewriteRules
import org.zooway.common.catalog.RuntimeCatalog
import org.springframework.http.HttpHeaders
import tools.jackson.databind.node.JsonNodeFactory

private const val MAX_EXTRA_BYTES = 4096
private const val MAX_HEADERS = 32
private const val PRIVATE_PREFIX = "X-Gateway-Rewrite-"
private val providerIds = setOf("x-request-id", "request-id", "x-ds-trace-id")
private val reserved = RuntimeCatalog.Transport.MANAGED_HEADERS + ModelKeyHeaders.required + setOf(
    "origin", "referer", "forwarded", "via", "x-real-ip", "true-client-ip", "cf-connecting-ip", "user-agent",
    "traceparent", "tracestate", "baggage", "anthropic-version", "anthropic-beta", "ark-beta-systemone-api",
    "www-authenticate", "authentication-info", "x-api-token", "x-access-token", "x-csrf-token", "x-xsrf-token",
    "x-http-method", "x-http-method-override", "x-method-override", "x-original-url", "x-rewrite-url",
    "date", "server", "retry-after", "range", "accept-ranges", "max-forwards", "cookie2", "set-cookie2",
    "location", "refresh", "link", "alt-svc", "vary", "expires", "last-modified", "etag", "pragma", "cache-control",
    "strict-transport-security", "permissions-policy", "referrer-policy", "clear-site-data", "x-content-type-options",
    "x-xss-protection", "x-frame-options", "x-permitted-cross-domain-policies", "report-to", "reporting-endpoints", "nel",
)
private val reservedPrefixes = listOf(
    "x-gateway-", "x-internal-", "x-forwarded-", "proxy-", "sec-", "content-", "accept-", "if-", "access-control-",
    "cross-origin-", "x-accel-", "x-auth-", "cf-access-", "x-amz-", "x-ms-authorization", "x-goog-auth",
)

private fun headerName(name: String) = name.length in 1..128 && (name[0] in 'A'..'Z' || name[0] in 'a'..'z') &&
    name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' }

private fun restricted(key: String) = key in reserved || reservedPrefixes.any(key::startsWith)

private fun checkedHeader(name: String, denied: Set<String>, clientAgent: Boolean, providerIdSource: Boolean = false): String {
    require(headerName(name)) { "Invalid rewrite header name" }
    val key = name.lowercase()
    require(key !in denied && (clientAgent || providerIdSource && key in providerIds || !restricted(key) && !sensitiveName(key))) {
        "Reserved or conflicting rewrite header"
    }
    return key
}

// A family is not permission to relay a future credential. Match whole components so quota "-tokens" stays usable.
private val sensitive = setOf("auth", "authorization", "authz", "apikey", "key", "token", "secret", "credential",
    "credentials", "signature", "sig", "password", "session", "cookie", "bearer", "jwt", "csrf", "xsrf")

private fun sensitiveName(key: String) = key.splitToSequence('-').any { it in sensitive }

private fun checkedPrefix(name: String, denied: Set<String>): String {
    val fixed = name.dropLast(1)
    require(fixed.length in 3..127 && headerName(fixed) && fixed.endsWith('-')) { "Invalid rewrite header prefix" }
    val key = fixed.lowercase()
    require(!restricted(key) && !sensitiveName(key) && reservedPrefixes.none { it.startsWith(key) } &&
        reserved.none { it.startsWith(key) } && denied.none { it.startsWith(key) }) { "Reserved or conflicting rewrite header prefix" }
    return key
}

// Key aliases and route rules can refresh separately. Scan only selected values. A tag, if present,
// uses the same alphabet as the random suffix. Skip a whole candidate run before looking for another prefix.
private fun containsModelKey(value: String): Boolean {
    var offset = value.indexOf(ModelKeyFormat.PREFIX)
    while (offset >= 0) {
        var i = offset + ModelKeyFormat.PREFIX.length
        if (value.length - i < ModelKeyFormat.RANDOM_LENGTH) return false
        val end = i + ModelKeyFormat.RANDOM_LENGTH
        while (i < end) {
            val ch = value[i]
            if (ch !in 'A'..'Z' && ch !in 'a'..'z' && ch !in '0'..'9' && ch != '-' && ch != '_') break
            i++
        }
        if (i == end) return true
        offset = value.indexOf(ModelKeyFormat.PREFIX, i + 1)
    }
    return false
}

private fun printable(value: String) = value.length in 1..2048 && value.first() != ' ' && value.last() != ' ' &&
    value.all { it.code in 32..126 }

// Connection can nominate additional hop-by-hop fields on either original HTTP leg.
private fun HttpHeaders.hopOnly(name: String): Boolean = this[HttpHeaders.CONNECTION].orEmpty().any { line ->
    line.splitToSequence(',').any { it.trim(' ', '\t').equals(name, ignoreCase = true) }
}

/** Both hops use the same catalog revision. Untrusted field names never become delegation headers. */
class HeaderRewrites private constructor(private val request: Group, private val response: Group) {
    private class Field(val name: String, val slot: String, val from: String?, val value: RewriteValue?) {
        val overhead = maxOf(name.length, slot.length) + 4
    }

    /** Gateway has already removed all credential headers, including site-specific aliases. */
    fun delegateRequest(client: HttpHeaders, privateHop: HttpHeaders) = request.encode(client, privateHop, null)

    /** Protocol rechecks the private values and the final aggregate before signing or dispatch. */
    fun writeRequest(privateHop: HttpHeaders, outgoing: HttpHeaders, values: RewriteValues) =
        request.decode(privateHop, outgoing, values)

    fun writeResponse(upstream: HttpHeaders, privateHop: HttpHeaders, values: RewriteValues) =
        response.encode(upstream, privateHop, values)

    /** Called only after the retry decision. Neither errors nor rejected candidates may expose private slots. */
    fun deliverResponse(headers: HttpHeaders, successful: Boolean) {
        if (successful) response.decode(headers, headers, null)
        headers.headerNames().filter { it.startsWith(PRIVATE_PREFIX, true) }.forEach(headers::remove)
    }

    private class Group(
        val fields: List<Field>, val prefixes: List<String>, val denied: Set<String>, val reply: Boolean,
        val expansion: String, val fixedBytes: Int,
    ) {
        val generated = fields.count { it.value != null }

        private fun allowed(name: String): Boolean {
            if (!headerName(name)) return false
            val key = name.lowercase()
            return prefixes.any { key.length > it.length && key.startsWith(it) } &&
                key !in denied && !restricted(key) && !sensitiveName(key)
        }

        // Only Protocol has an attempt clock. It produces request fields after decode and response fields before encode.
        fun encode(source: HttpHeaders, peer: HttpHeaders, values: RewriteValues?) {
            var remaining = if (reply) MAX_EXTRA_BYTES else MAX_EXTRA_BYTES - fixedBytes
            var count = if (reply) 0 else generated
            for (field in fields) {
                val value = if (field.from != null) {
                    val entries = source[field.from] ?: continue
                    if (source.hopOnly(field.from) || entries.any(::containsModelKey)) continue
                    entries.singleOrNull()
                } else {
                    if (values == null) continue
                    try {
                        checkNotNull(field.value).text(values)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                }
                if (value == null || !printable(value) || field.overhead + value.length > remaining) {
                    require(reply) { "Invalid client rewrite header" }
                    continue
                }
                remaining -= field.overhead + value.length
                count++
                peer.set(field.slot, value)
            }
            if (prefixes.isEmpty()) return
            var index = 0
            for (name in source.headerNames()) {
                if (!allowed(name) || source.hopOnly(name)) continue
                val entries = source[name] ?: continue
                if (entries.any(::containsModelKey)) continue
                val value = entries.singleOrNull()
                val slot = expansion + index
                // The private value is "name:value". Include the separator, ": " and CRLF in the budget.
                val overhead = slot.length + name.length + 5
                if (count >= MAX_HEADERS || value == null || !printable(value) || overhead + value.length > remaining) {
                    require(reply) { "Invalid client rewrite header" }
                    continue
                }
                remaining -= overhead + value.length
                peer.set(slot, "$name:$value")
                count++
                index++
            }
        }

        // A malformed optional response field must never change usage, delivery or retry decisions.
        fun decode(peer: HttpHeaders, output: HttpHeaders, values: RewriteValues?) {
            var remaining = MAX_EXTRA_BYTES
            var count = 0
            for (field in fields) {
                val value = if (values != null && field.value != null) field.value.text(values) else {
                    val entries = peer[field.slot] ?: continue
                    if (peer.hopOnly(field.slot) || entries.any(::containsModelKey)) continue
                    entries.singleOrNull()
                }
                val fallbackAgent = !reply && field.from == "user-agent"
                if (value == null || !printable(value) || field.overhead + value.length > remaining ||
                    !fallbackAgent && output.containsHeader(field.name)) {
                    require(reply) { "Invalid delegated rewrite header" }
                    continue
                }
                remaining -= field.overhead + value.length
                count++
                output.set(field.name, value)
            }
            if (prefixes.isEmpty()) return
            for (index in 0 until MAX_HEADERS) {
                val slot = expansion + index
                val entries = peer[slot] ?: break
                val packed = entries.singleOrNull() ?: continue
                val separator = packed.indexOf(':')
                if (separator !in 1..128 || peer.hopOnly(slot)) continue
                val name = packed.substring(0, separator)
                if (!allowed(name) || peer.hopOnly(name)) continue
                val value = packed.substring(separator + 1)
                val bytes = slot.length + packed.length + 4
                if (containsModelKey(value)) continue
                if (count >= MAX_HEADERS || !printable(value) || bytes > remaining || output.containsHeader(name)) {
                    require(reply) { "Invalid delegated rewrite header" }
                    continue
                }
                remaining -= bytes
                count++
                output.set(name, value)
            }
        }
    }

    companion object {
        fun compile(request: List<RewriteRules.Header>, response: List<RewriteRules.Header>, blocked: Set<String>,
                    credential: String?, configured: Set<String>): HeaderRewrites? {
            if (request.isEmpty() && response.isEmpty()) return null
            val denied = (blocked + configured + listOfNotNull(credential)).mapTo(mutableSetOf()) { it.lowercase() }
            return HeaderRewrites(group(request, denied, false), group(response, denied, true))
        }

        private fun group(rules: List<RewriteRules.Header>, denied: Set<String>, reply: Boolean): Group {
            require(rules.size <= MAX_HEADERS) { "Too many header rewrites" }
            val names = mutableSetOf<String>()
            val prefixes = mutableListOf<String>()
            val fields = mutableListOf<Field>()
            val slot = PRIVATE_PREFIX + if (reply) "Out-" else "In-"
            var fixedBytes = 0
            for ((index, rule) in rules.withIndex()) {
                requireNotNull(rule) { "Empty header rewrite" }
                val target = requireNotNull(rule.name()) { "Missing rewrite header" }
                val pass = rule.value() == null && rule.template() == null && rule.generator() == null
                require(pass || rule.from() == null) { "Ambiguous header rewrite" }
                val from = if (pass) rule.from() ?: target else null
                if (target.endsWith('*')) {
                    require(target.equals(from, true)) { "A header prefix can only pass through unchanged" }
                    val prefix = checkedPrefix(target, denied)
                    require(prefixes.none { it.startsWith(prefix) || prefix.startsWith(it) }) { "Overlapping header prefixes" }
                    prefixes.add(prefix)
                    continue
                }
                val agent = !reply && target.equals("user-agent", true) && target.equals(from, true)
                val name = checkedHeader(target, denied, agent)
                require(names.add(name)) { "Duplicate rewrite header" }
                val source = from?.let { checkedHeader(it, denied, agent, reply) }
                val value = if (source == null) compileValue(rule, reply) else null
                val field = Field(target, slot + index, source, value)
                if (rule.value() != null) fixedBytes += field.overhead + rule.value().length
                require(fixedBytes <= MAX_EXTRA_BYTES) { "Fixed rewrite headers too large" }
                fields.add(field)
            }
            for (prefix in prefixes) {
                require(fields.none { it.name.startsWith(prefix, true) || it.from?.startsWith(prefix) == true }) {
                    "Overlapping exact and prefix header rewrites"
                }
            }
            return Group(fields, prefixes, denied, reply, slot + "P-", fixedBytes)
        }

        private fun compileValue(rule: RewriteRules.Header, reply: Boolean): RewriteValue {
            val literal = rule.value()
            require(literal == null || printable(literal) && !literal.contains("\${")) { "Invalid rewrite header value" }
            require(rule.template()?.let(::printable) != false) { "Invalid rewrite header template" }
            val value = RewriteValue.compile(literal?.let(JsonNodeFactory.instance::stringNode), rule.template(), rule.generator())
            require(!reply || !value.usesAttemptId) { "Private attempt identifier in response header" }
            return value
        }
    }
}
