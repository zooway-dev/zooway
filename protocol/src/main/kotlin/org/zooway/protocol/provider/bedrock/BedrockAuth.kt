package org.zooway.protocol.provider.bedrock

import org.zooway.protocol.catalog.ChatAuthorization
import org.zooway.protocol.catalog.UpstreamAuth
import org.zooway.protocol.catalog.UpstreamAuthProvider
import org.zooway.protocol.catalog.UpstreamEndpoint
import org.zooway.protocol.transport.UpstreamProxy
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import reactor.core.publisher.Mono

@Component
internal class BedrockAuth : UpstreamAuthProvider {
    override val methods = setOf(UpstreamAuth.AWS_SIGV4)
    override val defaultReference = "AWS"

    override fun authorize(endpoint: UpstreamEndpoint): Mono<ChatAuthorization> =
        Mono.just(ChatAuthorization { headers, uri, body -> sign(endpoint.apiKeyEnv, uri, headers, body) })

    private val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
    private val hex = HexFormat.of()

    override fun validate(reference: String, url: URI, trustedBase: URI, proxy: UpstreamProxy) {
        val official = officialRegion(url) != null
        val trusted = url.scheme == trustedBase.scheme && url.rawAuthority == trustedBase.rawAuthority
        require(official || trusted) { "Bedrock signing host is not configured on this Protocol" }
        require(url.scheme == "https" || url.scheme == "http" && url.host in setOf("localhost", "127.0.0.1", "[::1]")) {
            "Bedrock credentials require HTTPS or a loopback test upstream"
        }
        require(url.rawQuery == null && url.rawFragment == null && url.rawUserInfo == null) { "Invalid Bedrock base URL" }
        val prefix = prefix(reference)
        credential(prefix, "ACCESS_KEY_ID")
        credential(prefix, "SECRET_ACCESS_KEY")
        region(prefix, url)
    }

    private fun sign(reference: String, uri: URI, headers: HttpHeaders, body: ByteArray) {
        val prefix = prefix(reference)
        sign(uri, headers, body, credential(prefix, "ACCESS_KEY_ID"), credential(prefix, "SECRET_ACCESS_KEY"),
            System.getenv("${prefix}_SESSION_TOKEN")?.takeUnless(String::isBlank), region(prefix, uri), "bedrock", Instant.now())
    }

    internal fun sign(uri: URI, headers: HttpHeaders, body: ByteArray, keyId: String, secret: String, session: String?,
                      region: String, service: String, at: Instant) {
        // The two Bedrock operations use a path and no query parameters. A query needs its own canonical sort.
        require(uri.rawQuery == null)
        val host = uri.host.lowercase()
        val port = uri.port
        val authority = if (port < 0 || port == 443 && uri.scheme == "https" || port == 80 && uri.scheme == "http") host else "$host:$port"
        val time = timestamp.format(at)
        val day = time.substring(0, 8)
        headers.set("host", authority)
        headers.set("x-amz-date", time)
        headers.remove("x-amz-security-token")
        if (session != null) headers.set("x-amz-security-token", session)
        val payloadHash = sha256(body)
        if (headers.containsHeader("x-amz-content-sha256")) headers.set("x-amz-content-sha256", payloadHash)
        val fields = headers.headerSet().map { it.key.lowercase() to it.value }
            .filter { (name, _) -> name == "host" || name == "content-type" || name.startsWith("x-amz-") }.toMap().toSortedMap()
        val signed = fields.keys.joinToString(";")
        val canonicalHeaders = fields.entries.joinToString("") { (name, values) -> "$name:${values.joinToString(",") { spaces(it) }}\n" }
        // Bedrock uses SigV4's normal double-encoding. An escaped slash inside a model ARN stays inside one path segment.
        val path = uri.normalize().rawPath.ifEmpty { "/" }.split('/').joinToString("/", transform = ::encodeBedrockSegment)
        val canonical = "POST\n$path\n\n$canonicalHeaders\n$signed\n$payloadHash"
        val scope = "$day/$region/$service/aws4_request"
        val signingKey = listOf(day, region, service, "aws4_request").fold(("AWS4" + secret).toByteArray(), ::hmac)
        val signature = hex.formatHex(hmac(signingKey, "AWS4-HMAC-SHA256\n$time\n$scope\n${sha256(canonical.toByteArray())}"))
        headers.set(HttpHeaders.AUTHORIZATION, "AWS4-HMAC-SHA256 Credential=$keyId/$scope, SignedHeaders=$signed, Signature=$signature")
    }

    private fun prefix(name: String): String = (if (name == "AWS_BEARER_TOKEN_BEDROCK") "AWS" else name).also {
        require(it.isNotEmpty() && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' }) {
            "Invalid Bedrock credential environment prefix"
        }
    }

    private fun credential(prefix: String, suffix: String): String =
        requireNotNull(System.getenv("${prefix}_$suffix")?.takeIf { it.isNotEmpty() && it.all { c -> c.code in 33..126 } }) {
            "Bedrock credentials unavailable on this Protocol"
        }

    private fun officialRegion(uri: URI): String? {
        val labels = uri.host?.lowercase()?.split('.') ?: return null
        if (labels.firstOrNull() !in setOf("bedrock-runtime", "bedrock-runtime-fips")) return null
        if (labels.drop(2).joinToString(".") !in setOf("amazonaws.com", "amazonaws.com.cn", "api.aws")) return null
        return labels.getOrNull(1)
    }

    private fun region(prefix: String, uri: URI): String =
        requireNotNull((officialRegion(uri) ?: System.getenv("${prefix}_REGION") ?: System.getenv("AWS_REGION"))
            ?.takeIf { it.isNotBlank() && it.all { c -> c in 'a'..'z' || c in '0'..'9' || c == '-' } }) {
            "Set the Bedrock signing region for this custom host"
        }

    private fun spaces(value: String) = buildString {
        var gap = false
        for (c in value) {
            if (c == ' ' || c == '\t') gap = true else {
                if (gap && isNotEmpty()) append(' ')
                append(c)
                gap = false
            }
        }
    }

    private fun sha256(value: ByteArray) = hex.formatHex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun hmac(key: ByteArray, text: String) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(text.toByteArray())
    }
}

internal fun encodeBedrockSegment(value: String) = buildString {
    val digits = "0123456789ABCDEF"
    for (byte in value.toByteArray()) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '-' || c == '_' || c == '.' || c == '~') append(c)
        else append('%').append(digits[n ushr 4]).append(digits[n and 15])
    }
}
