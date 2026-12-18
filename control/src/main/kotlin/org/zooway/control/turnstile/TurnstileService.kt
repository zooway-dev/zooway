package org.zooway.control.turnstile

import org.zooway.control.credentials.ManagedCredentials
import org.zooway.control.http.badInput
import org.springframework.stereotype.Service

@Service
internal class TurnstileService(private val manager: TurnstileManager,
                               private val keys: ManagedCredentials, private val client: TurnstileClient) {
    fun publicSettings() = manager.read().publicView()
    fun settings() = manager.read().adminView()
    fun save(input: TurnstileInput) = manager.save(input).adminView()

    fun verify(scene: String, token: String?) {
        val settings = manager.read()
        if (!settings.protects(scene)) return
        if (token.isNullOrBlank() || token.length > 2048 || token.any { it.code !in 33..126 })
            badInput("请先完成人机验证再试。")
        val secret = keys.open(TURNSTILE_CREDENTIAL_SCOPE, "1", checkNotNull(settings.secret))
        if (!client.verify(secret, token, settings.hostnames)) badInput("人机验证无效，请刷新后重试。")
    }
}
