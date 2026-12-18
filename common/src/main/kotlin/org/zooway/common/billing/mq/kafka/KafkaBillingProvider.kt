package org.zooway.common.billing.mq.kafka

import org.zooway.common.billing.mq.*
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.apache.kafka.clients.admin.Admin
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.common.errors.TopicExistsException
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException

class KafkaBillingProvider : BillingMqProvider {
    override val name = "kafka"
    // Only the health worker creates, uses and closes this Admin client.
    private var metadata: Admin? = null

    override fun verifyClasspath() {
        try { Class.forName("org.apache.kafka.clients.producer.KafkaProducer", false, javaClass.classLoader) }
        catch (e: ClassNotFoundException) { throw IllegalStateException("Kafka billing requires -Pmq-kafka or kafka-clients and its runtime dependencies on the launcher classpath", e) }
    }

    private fun admin(options: BillingMqOptions): Admin = metadata ?: Admin.create(options.properties().apply {
        put("request.timeout.ms", options.timeout.toString())
        put("default.api.timeout.ms", options.timeout.toString())
    }).also { metadata = it }

    override fun initialize(options: BillingMqOptions) {
        try {
            describe(options)
            return
        } catch (e: ExecutionException) {
            if (e.cause !is UnknownTopicOrPartitionException) throw e
            check(options.initTopic) { "Billing topic '${options.topic}' is missing (ZOOWAY_MQ_INIT_TOPIC=false)" }
        }
        val topic = NewTopic(options.topic, options.partitions, options.replicationFactor)
            .configs(mapOf("cleanup.policy" to "delete", "retention.ms" to options.retentionMs.toString()))
        try {
            admin(options).createTopics(listOf(topic)).all().get(options.timeout.toLong(), TimeUnit.MILLISECONDS)
        } catch (e: ExecutionException) {
            if (e.cause !is TopicExistsException) throw e
        }
        describe(options)
    }

    override fun probe(options: BillingMqOptions) = describe(options)

    private fun describe(options: BillingMqOptions) {
        val description = admin(options).describeTopics(listOf(options.topic)).allTopicNames()
            .get(options.timeout.toLong(), TimeUnit.MILLISECONDS).getValue(options.topic)
        check(description.partitions().isNotEmpty() && description.partitions().all { (it.leader()?.id() ?: -1) >= 0 }) {
            "Billing topic '${options.topic}' has a partition without a leader"
        }
    }

    override fun producer(options: BillingMqOptions): BillingMqProducer = KafkaBillingProducer(options)
    override fun consumer(options: BillingMqOptions): BillingMqConsumer = KafkaBillingConsumer(options)
    override fun close() { metadata?.close(Duration.ZERO) }
}
