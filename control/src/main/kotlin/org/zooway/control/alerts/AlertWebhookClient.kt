package org.zooway.control.alerts

import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.springframework.core.env.Environment
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.ObjectMapper

@Component
internal class AlertWebhookClient(private val mapper: ObjectMapper, env: Environment) {
    private val random = SecureRandom()
    private val secret = env.getProperty("control.alerts.encryption-key")?.takeIf(String::isNotBlank)
        ?: env.getProperty("control.accounts.admin-token")?.takeIf(String::isNotBlank)

    fun encrypt(id: String, uri: URI): ByteArray {
        val nonce = ByteArray(12).also(random::nextBytes)
        return nonce + cipher(Cipher.ENCRYPT_MODE, nonce, id).doFinal(uri.toASCIIString().toByteArray(Charsets.UTF_8))
    }

    private fun cipher(mode: Int, nonce: ByteArray, id: String): Cipher {
        val key = secret?.takeIf { it.length >= 32 } ?: throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Missing alert encryption key")
        val derived = MessageDigest.getInstance("SHA-256").digest(("llmgateway/alerts/v1:" + key).toByteArray(Charsets.UTF_8))
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(derived,"AES"), GCMParameterSpec(128,nonce))
            updateAAD(id.toByteArray(Charsets.UTF_8))
        }
    }

    fun send(row: AlertDelivery, config: AlertTarget): Boolean {
        val bytes = config.encrypted
        val target = cipher(Cipher.DECRYPT_MODE,bytes.copyOfRange(0,12),row.channel).doFinal(bytes,12,bytes.size-12).toString(Charsets.UTF_8)
        val message = "[${row.severity}] ${row.summary}"
        val payload = when (config.kind) {
            "feishu" -> mapOf("msg_type" to "text","content" to mapOf("text" to message))
            "wecom","dingtalk" -> mapOf("msgtype" to "text","text" to mapOf("content" to message))
            else -> mapOf("eventId" to row.id,"severity" to row.severity,"summary" to row.summary)
        }
        val http = URI.create(target).toURL().openConnection() as HttpURLConnection
        try {
            http.connectTimeout = 2000
            http.readTimeout = 3000
            http.instanceFollowRedirects = false
            http.requestMethod = "POST"
            http.doOutput = true
            http.setRequestProperty("Content-Type","application/json")
            http.setRequestProperty("X-Gateway-Alert-Id",row.id.toString())
            http.outputStream.use { it.write(mapper.writeValueAsBytes(payload)) }
            if (http.responseCode !in 200..299) return false
            if (config.kind == "webhook") return true
            val reply = http.inputStream.use { it.readNBytes(8193) }
            if (reply.size > 8192) return false
            val body = try { mapper.readTree(reply) } catch (_: tools.jackson.core.JacksonException) { return false }
            val status = body.get(if (config.kind == "feishu") "code" else "errcode") ?: return false
            return status.isIntegralNumber && status.longValue() == 0L
        } finally { http.disconnect() }
    }
}
