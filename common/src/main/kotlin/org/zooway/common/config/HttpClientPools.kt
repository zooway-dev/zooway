package org.zooway.common.config

import jakarta.annotation.PreDestroy
import java.time.Duration
import org.springframework.boot.convert.DurationStyle
import org.springframework.core.env.Environment
import org.springframework.http.client.reactive.ReactorClientHttpConnector
import org.springframework.web.reactive.function.client.WebClient
import reactor.netty.http.client.HttpClient
import reactor.netty.resources.ConnectionProvider

/** Each reactive process shares its pools across adapters. Netty bounds connections and waiters per destination. */
class HttpClientPools(environment: Environment, admission: org.zooway.common.slots.SlotAdmission? = null) {
    private fun pool(environment: Environment, role: String, connections: Int, pending: Int, acquire: String): ConnectionProvider {
        fun value(name: String, default: String): String = environment.getProperty("zooway.http.$role.$name")
            ?: environment.getProperty("ZOOWAY_HTTP_${role.uppercase()}_${name.uppercase().replace('-', '_')}", default)
        fun positiveInt(name: String, default: Int) = value(name, default.toString()).toInt().also {
            require(it > 0) { "$role $name must be positive" }
        }
        fun duration(name: String, default: String) = DurationStyle.detectAndParse(value(name, default)).also {
            require(it.isPositive) { "$role $name must be positive" }
        }
        val idle = duration("max-idle", "60s")
        return ConnectionProvider.builder("llmgw-$role")
            .maxConnections(positiveInt("max-connections", connections))
            .pendingAcquireMaxCount(positiveInt("max-pending", pending))
            .pendingAcquireTimeout(duration("acquire-timeout", acquire))
            .maxIdleTime(idle).evictInBackground(minOf(idle, Duration.ofSeconds(30)))
            .disposeInactivePoolsInBackground(Duration.ofMinutes(1), idle.plusMinutes(1))
            .metrics(true).build()
    }

    private val providerPool = pool(environment, "provider", 6144, 2048, "3s")
    val internalPool = pool(environment, "internal", 6144, 2048, "3s")
    private val controlPool = pool(environment, "control", 128, 512, "500ms")
    private val walletPool = pool(environment, "wallet", 8, 32, "200ms")
    // Includes WebSockets and retries over pooled connections. Only an opted-in client installs the per-send check.
    val provider = client(providerPool).let { netty -> if (admission == null) netty else netty.doOnRequest { _,_ -> admission.requireReady() } }
    val internal = client(internalPool)
    private val control = client(controlPool)
    private val wallet = client(walletPool)

    private fun client(pool: ConnectionProvider) = HttpClient.create(pool).disableRetry(true).followRedirect(false)
    fun controlClient(): WebClient.Builder = WebClient.builder().clientConnector(ReactorClientHttpConnector(control))
    fun walletClient(): WebClient.Builder = WebClient.builder().clientConnector(ReactorClientHttpConnector(wallet))
    fun internalClient(): WebClient.Builder = WebClient.builder().clientConnector(ReactorClientHttpConnector(internal))

    @PreDestroy fun close() {
        providerPool.dispose()
        internalPool.dispose()
        controlPool.dispose()
        walletPool.dispose()
    }
}
