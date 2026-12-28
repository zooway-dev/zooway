package org.zooway.control.catalog.policy

import org.zooway.common.catalog.RewriteRules
import org.zooway.common.catalog.RuntimeCatalog
import org.zooway.common.catalog.rewrite.BodyRewrites
import org.zooway.common.catalog.rewrite.RewritePlan
import org.zooway.common.credentials.CredentialKeyring
import org.zooway.control.http.badInput
import org.zooway.control.http.validationMessage
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal val rewrites = setOf("max_completion_tokens -> max_tokens", "role: developer -> system", "response_format")

internal val strippable = setOf("stream_options", "tools", "tool_choice", "response_format", "reasoning_effort", "prompt_cache_key")

private val formats = setOf("openai", "anthropic", "gemini", "deepseek", "openai-chat", "openai-responses",
    "anthropic-messages", "google-gemini", "kimi-chat", "kimi-responses", "kimi-messages", "bailian-chat", "bailian-responses", "bailian-messages")

internal val reserved = RuntimeCatalog.Transport.MANAGED_HEADERS

internal fun headerName(name: String): Boolean = name.length in 1..128 && name.all {
    it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "!#$%&'*+-.^`_|~"
}

internal fun safeValue(value: String) = value.length <= 2048 && value.all { it.code in 32..126 }

private fun envName(name: String) = !CredentialKeyring.isReservedReference(name) && name.length in 1..128 && name.first() !in '0'..'9' &&
    name.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' }

// An unknown group must never deserialize as an empty (reset-to-inherit) rewrite.
private val transportJson = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()

private fun verifyRewrite(rules: RewriteRules) {
    for ((name, fields) in rules.body().orEmpty()) {
        val api = RewritePlan.protocols.firstOrNull { it.profile == name }
            ?: badInput(validationMessage("400.catalog.rewriteProtocol"))
        try {
            BodyRewrites.compile(api, requireNotNull(fields))
        } catch (_: IllegalArgumentException) {
            badInput(validationMessage("400.catalog.rewriteBody", name))
        }
    }
}

internal fun verifyTransport(input: ObjectNode): RuntimeCatalog.Transport {
    val rewrite = input.get("rewrite")
    if (rewrite != null && !rewrite.isNull && (!rewrite.isObject || rewrite.toString().toByteArray().size > 65536))
        badInput(validationMessage("400.catalog.rewriteFormat"))
    val body = try {
        transportJson.treeToValue(input, RuntimeCatalog.Transport::class.java)
    } catch (_: JacksonException) {
        badInput(validationMessage("400.catalog.rewriteFormat"))
    }
    body.rewrite()?.let(::verifyRewrite)
    if (body.providerAuth() != null) badInput(validationMessage("400.catalog.providerAuth"))
    val fixed = body.upstreamHeaders().orEmpty()
    val clocks = body.upstreamHeaderGenerators().orEmpty()
    val names = fixed.keys.toList() + clocks.keys
    if (names.size > 64 || names.map(String::lowercase).distinct().size != names.size) badInput("Duplicate or too many headers")
    for (name in names) {
        if (!headerName(name) || name.lowercase() in reserved || name.startsWith("x-gateway-rewrite-", true))
            badInput("Invalid or reserved outbound header")
    }
    for (value in fixed.values) {
        if (value == null || !safeValue(value)) badInput("Invalid header value")
        if (value.contains("\${") && !(value.startsWith("\${") && value.endsWith('}') && envName(value.drop(2).dropLast(1))))
            badInput("Expected a single environment variable reference")
    }
    if (clocks.values.any { it !in setOf("http-date", "unix-seconds", "unix-millis") }) badInput("Unknown header generator")
    val format = body.usageFormat()?.trim()
    if (!format.isNullOrEmpty() && format !in formats) badInput("Unknown usage format")
    val proxy = body.proxy()?.let { p ->
        val kind = p.type()?.lowercase()
        val host = p.host()?.takeIf(String::isNotBlank)
        val user = p.usernameEnv()?.takeIf(String::isNotBlank)
        val pass = p.passwordEnv()?.takeIf(String::isNotBlank)
        if (kind !in setOf("direct", "inherit", "http", "socks5")) badInput("Unknown proxy type")
        val noHost = kind == "direct" || kind == "inherit"
        if (noHost && listOf(host, p.port(), user, pass).any { it != null }) badInput("Direct proxy takes no address or credentials")
        if (!noHost && (host == null || host.length > 253 || host.any { it.isWhitespace() || it in "/@?#\\" } ||
                p.port() !in 1..65535)) badInput("Invalid proxy address")
        if ((user == null) != (pass == null) || listOfNotNull(user, pass).any { !envName(it) }) badInput("Invalid proxy credential names")
        RuntimeCatalog.Proxy(kind, host, p.port(), user, pass)
    }
    return RuntimeCatalog.Transport(body.upstreamHeaders(), body.upstreamHeaderGenerators(), proxy, format,
        body.forbiddenRules()?.let(::verifyForbiddenRules), null, body.rewrite())
}

private val forbiddenCauses = setOf("CREDENTIAL", "BILLING", "PERMISSION", "CONTENT", "UNKNOWN_FORBIDDEN")

private fun verifyForbiddenRules(rules: List<RuntimeCatalog.ForbiddenRule?>): List<RuntimeCatalog.ForbiddenRule> {
    if (rules.size > 64) badInput("At most 64 provider 403 rules are supported")
    return rules.map { rule ->
        if (rule == null) badInput("Expected a provider 403 rule")
        val code = rule.code()?.trim()?.lowercase()
        val prefix = rule.messagePrefix()?.trim()?.lowercase()
        if (rule.cause()?.name !in forbiddenCauses ||
            code == null && prefix == null || code != null && code.length !in 1..160 ||
            prefix != null && prefix.length !in 1..512 || listOfNotNull(code, prefix).any { s -> s.any(Char::isISOControl) })
            badInput("Invalid 403 rule: specify a cause and an exact code or message prefix")
        RuntimeCatalog.ForbiddenRule(rule.cause(), code, prefix)
    }
}

internal data class IsolationInput(val defaultUserAgent: String = "", val rebuildCleanHeaders: Boolean = true,
    val stripInternalBusinessHeaders: Boolean = true, val passthroughAnthropicBeta: Boolean = true,
    val rewriteResponseModelToPublic: Boolean = true, val hideProviderInErrors: Boolean = false,
    val extraBlockedUpstreamHeaders: List<String> = emptyList())
