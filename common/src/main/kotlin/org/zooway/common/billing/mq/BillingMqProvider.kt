package org.zooway.common.billing.mq

import java.time.Duration
import java.util.ServiceLoader
import org.springframework.core.env.Environment

interface BillingMqProvider : AutoCloseable {
    val name: String
    fun verifyClasspath()
    /** Called by the topic worker. Validate, and only create a missing topic when explicitly configured. */
    fun initialize(options: BillingMqOptions)
    /** Refresh broker metadata on the worker. The request path only reads its published result. */
    fun probe(options: BillingMqOptions)
    fun producer(options: BillingMqOptions): BillingMqProducer
    fun consumer(options: BillingMqOptions): BillingMqConsumer
    override fun close() {}

    companion object {
        fun load(name: String): BillingMqProvider {
            val provider = ServiceLoader.load(BillingMqProvider::class.java).singleOrNull { it.name == name }
                ?: error("Missing billing MQ provider '$name' on the runtime classpath")
            provider.verifyClasspath()
            return provider
        }
    }
}

data class BillingMqOptions(
    val brokers: String, val topic: String, val group: String, val timeout: Int, val limit: Int, val clientProperties: String?,
    val healthInterval: Duration = Duration.ofSeconds(3), val initTopic: Boolean = false, val partitions: Int = 12,
    val replicationFactor: Short = 1, val retentionMs: Long = 604800000L,
    val pollRecords: Int = DEFAULT_POLL_RECORDS, val consumers: Int = standaloneConsumers(),
    val fetchMinBytes: Int = DEFAULT_FETCH_BYTES, val fetchMaxWaitMs: Int = DEFAULT_FETCH_WAIT_MS,
    val observation: Boolean = false,
) {
    init {
        require(brokers.isNotBlank() && topic.isNotBlank() && group.isNotBlank())
        require(timeout in 500..30000 && limit in 1..16384 && pollRecords in 1..4096 && consumers in 1..16)
        require(fetchMinBytes >= 0 && fetchMaxWaitMs >= 0) { "MQ fetch size and wait must be nonnegative" }
        require(healthInterval.toMillis() > 0 && partitions >= 1 && replicationFactor >= 1 && retentionMs > 0) {
            "MQ health interval, partitions, replication factor and retention must be positive"
        }
    }

    fun observations(env: Environment): BillingMqOptions {
        val observationTopic = env.getProperty("ZOOWAY_MQ_OBSERVABILITY_TOPIC", "$topic.observability")
        val observationGroup = env.getProperty("ZOOWAY_MQ_OBSERVABILITY_GROUP", "$group.observability")
        require(observationTopic != topic && observationGroup != group) { "Use separate observation and billing topics and consumer groups" }
        return copy(topic = observationTopic, group = observationGroup, observation = true,
            consumers = env.getProperty("ZOOWAY_MQ_OBSERVABILITY_CONSUMERS", Int::class.java, 1),
            limit = env.getProperty("ZOOWAY_MQ_OBSERVABILITY_QUEUE_SIZE", Int::class.java, 4096),
            clientProperties = env.getProperty("ZOOWAY_MQ_OBSERVABILITY_CLIENT_PROPERTIES") ?: clientProperties)
    }

    companion object {
        private const val DEFAULT_POLL_RECORDS = 2048
        private const val DEFAULT_FETCH_BYTES = 512 * 1024
        private const val DEFAULT_FETCH_WAIT_MS = 200
        private fun standaloneConsumers() = minOf(2, Runtime.getRuntime().availableProcessors())
        private fun defaultConsumers(env: Environment) =
            if (env.getProperty("control.embedded-in-gateway", Boolean::class.java, false)) 1 else standaloneConsumers()

        fun from(env: Environment) = BillingMqOptions(
            env.getRequiredProperty("ZOOWAY_MQ_BROKERS"), env.getRequiredProperty("ZOOWAY_MQ_TOPIC"),
            env.getProperty("ZOOWAY_MQ_GROUP", "llmgw-billing"), env.getProperty("ZOOWAY_MQ_TIMEOUT_MS", Int::class.java, 3000),
            env.getProperty("ZOOWAY_MQ_INFLIGHT", Int::class.java, 8192), env.getProperty("ZOOWAY_MQ_CLIENT_PROPERTIES"),
            env.getProperty("ZOOWAY_MQ_HEALTH_INTERVAL", Duration::class.java, Duration.ofSeconds(3)),
            env.getProperty("ZOOWAY_MQ_INIT_TOPIC", Boolean::class.java, false),
            env.getProperty("ZOOWAY_MQ_TOPIC_PARTITIONS", Int::class.java, 12),
            env.getProperty("ZOOWAY_MQ_TOPIC_REPLICATION_FACTOR", Short::class.java, 1.toShort()),
            env.getProperty("ZOOWAY_MQ_TOPIC_RETENTION_MS", Long::class.java, 604800000L),
            env.getProperty("ZOOWAY_MQ_POLL_RECORDS", Int::class.java, DEFAULT_POLL_RECORDS),
            env.getProperty("ZOOWAY_MQ_CONSUMERS", Int::class.java, defaultConsumers(env)),
            env.getProperty("ZOOWAY_MQ_FETCH_MIN_BYTES", Int::class.java, DEFAULT_FETCH_BYTES),
            env.getProperty("ZOOWAY_MQ_FETCH_MAX_WAIT_MS", Int::class.java, DEFAULT_FETCH_WAIT_MS),
        )
    }
}
