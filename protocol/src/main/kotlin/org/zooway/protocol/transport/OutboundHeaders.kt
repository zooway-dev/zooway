package org.zooway.protocol.transport

import org.zooway.common.catalog.RuntimeCatalog
import io.netty.handler.codec.http.HttpHeaderValidationUtil
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.springframework.http.HttpHeaders

internal const val STANDARD_MESSAGES_VERSION = "2023-06-01"

/** Names and generators are checked at startup. Only the clock is read when sending a POST. */
class OutboundHeaders private constructor(private val fixed: HttpHeaders, private val clocks: Map<String, HeaderClock>,
                                           private val blocked: Set<String> = emptySet(),
                                           private val defaultAgent: Boolean = false) {
    internal fun blocking(names: Set<String>) = OutboundHeaders(fixed, clocks, names, defaultAgent)
    internal fun availableForCredential(name: String) = absentOrFixed(name) && blocked.none { it.equals(name, ignoreCase = true) }
    internal fun configuredNames(): Set<String> =
        fixed.headerNames().filterNot { defaultAgent && it.equals(HttpHeaders.USER_AGENT, true) }.toSet() + clocks.keys
    private enum class HeaderClock(val config: String) { HTTP_DATE("http-date"), SECONDS("unix-seconds"), MILLIS("unix-millis") }

    internal fun absentOrFixed(name: String, allowed: String? = null): Boolean {
        if (name.lowercase() in clocks) return false
        val value = fixed.getFirst(name) ?: return true
        return value == allowed
    }

    internal fun overlay(other: OutboundHeaders): OutboundHeaders {
        val merged = HttpHeaders.copyOf(fixed)
        other.clocks.keys.forEach(merged::remove)
        merged.putAll(other.fixed)
        val generators = clocks.filterKeys { !other.fixed.containsHeader(it) } + other.clocks
        val keepDefault = defaultAgent && !other.fixed.containsHeader(HttpHeaders.USER_AGENT) && "user-agent" !in other.clocks
        return OutboundHeaders(merged, generators, defaultAgent = keepDefault)
    }

    internal fun writeTo(headers: HttpHeaders, sampledAt: Instant? = null) {
        headers.putAll(fixed)
        val now = if (clocks.isEmpty()) Instant.EPOCH else sampledAt ?: Instant.now()
        for ((name, clock) in clocks) {
            val value = when (clock) {
                HeaderClock.HTTP_DATE -> httpDate.format(now)
                HeaderClock.SECONDS -> now.epochSecond.toString()
                HeaderClock.MILLIS -> now.toEpochMilli().toString()
            }
            headers.set(name, value)
        }
        blocked.forEach(headers::remove)
    }

    companion object {
        private val httpDate = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC)

        // The site User-Agent is a fallback. Any provider/endpoint override, even the same text, is explicit.
        internal fun defaults(id: String, values: Map<String, String>): OutboundHeaders {
            val checked = compile(id, values, emptyMap())
            return OutboundHeaders(checked.fixed, checked.clocks, defaultAgent = checked.fixed.containsHeader(HttpHeaders.USER_AGENT))
        }

        internal fun compile(id: String, values: Map<String, String>, generators: Map<String, String>): OutboundHeaders {
            val fixed = HttpHeaders()
            for ((name, value) in values) {
                checkName(id, name)
                require(!fixed.containsHeader(name)) { "Duplicate upstream header '$name' on '$id'" }
                val valid = !value.contains("\${") && value.all { it.code <= 255 } &&
                    HttpHeaderValidationUtil.validateValidHeaderValue(value) < 0
                require(valid) { "Invalid or unresolved upstream header '$name' on '$id'" }
                fixed.set(name, value)
            }
            val clocks = mutableMapOf<String, HeaderClock>()
            for ((name, generator) in generators) {
                checkName(id, name)
                val clock = HeaderClock.entries.firstOrNull { it.config == generator }
                    ?: error("Unknown header generator for '$name' on '$id'")
                require(!fixed.containsHeader(name) && clocks.put(name.lowercase(), clock) == null) {
                    "Duplicate upstream header '$name' on '$id'"
                }
            }
            return OutboundHeaders(fixed, clocks)
        }

        private fun checkName(id: String, name: String) {
            require(name.isNotEmpty() && HttpHeaderValidationUtil.validateToken(name) < 0) { "Invalid upstream header name on '$id'" }
            val key = name.lowercase()
            require(key !in RuntimeCatalog.Transport.MANAGED_HEADERS && !key.startsWith("x-gateway-rewrite-")) {
                "Reserved upstream header '$name' on '$id'"
            }
        }
    }
}
