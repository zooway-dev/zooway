package org.zooway.common.billing.mq.kafka

import org.zooway.common.billing.mq.*
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Properties
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.apache.kafka.clients.consumer.CloseOptions
import org.apache.kafka.clients.consumer.Consumer
import org.apache.kafka.clients.consumer.ConsumerConfig
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.KafkaConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.apache.kafka.clients.producer.KafkaProducer
import org.apache.kafka.clients.producer.ProducerConfig
import org.apache.kafka.clients.producer.ProducerRecord
import org.apache.kafka.common.serialization.ByteArrayDeserializer
import org.apache.kafka.common.serialization.ByteArraySerializer
import org.apache.kafka.common.serialization.StringDeserializer
import org.apache.kafka.common.serialization.StringSerializer

internal fun BillingMqOptions.properties() = Properties().apply {
    clientProperties?.let { path -> Files.newInputStream(Path.of(path)).use(::load) }
    put("bootstrap.servers", brokers)
}

internal fun BillingMqOptions.producerProperties() = properties().apply {
    val lingerKey = ProducerConfig.LINGER_MS_CONFIG
    putIfAbsent(lingerKey, if (observation) "50" else "20")
    putIfAbsent(ProducerConfig.BATCH_SIZE_CONFIG, if (observation) "131072" else "65536")
    putIfAbsent(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4")
    val linger = getProperty(lingerKey).toLong()
    require(linger in 0 until timeout.toLong()) { "Kafka linger.ms must be shorter than ZOOWAY_MQ_TIMEOUT_MS" }
    if (observation) {
        putIfAbsent("acks", "1")
        putIfAbsent("enable.idempotence", "false")
    } else {
        put("acks", "all")
        put("enable.idempotence", "true")
    }
    put("max.in.flight.requests.per.connection", "5")
    put("max.block.ms", timeout.toString())
    put("delivery.timeout.ms", timeout.toString())
    // Kafka requires delivery.timeout.ms >= request.timeout.ms + effective linger.ms.
    put("request.timeout.ms", (timeout - linger).toString())
}

internal class KafkaBillingProducer(private val cfg: BillingMqOptions) : BillingMqProducer {
    private val inflight = java.util.concurrent.atomic.AtomicInteger()
    private val senderName = if (cfg.observation) "observation-kafka-send" else "billing-kafka-send"
    private val sender = java.util.concurrent.Executors.newSingleThreadExecutor(Thread.ofVirtual().name(senderName).factory())
    private val producer = KafkaProducer(cfg.producerProperties(), StringSerializer(), ByteArraySerializer())

    override fun publish(message: BillingMqMessage): CompletableFuture<BillingMqPosition> {
        if (inflight.incrementAndGet() > cfg.limit) {
            inflight.decrementAndGet()
            return CompletableFuture.failedFuture(IllegalStateException("Kafka admission limit reached"))
        }
        val result = CompletableFuture<BillingMqPosition>()
        result.whenComplete { _, _ -> inflight.decrementAndGet() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(cfg.timeout.toLong())
        try {
            sender.execute {
                if (System.nanoTime() >= deadline) result.completeExceptionally(java.util.concurrent.TimeoutException("Kafka submission expired"))
                else try { send(message, result) } catch (e: Exception) { result.completeExceptionally(e) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            result.completeExceptionally(e)
        }
        return result
    }

    private fun send(message: BillingMqMessage, result: CompletableFuture<BillingMqPosition>) {
        val record = ProducerRecord(cfg.topic, message.partitionKey, message.payload)
        message.stream?.let { record.headers().add("llmgw-stream", it.toByteArray()) }
        // This thread can wait for metadata/buffer space. The sender callback only hands off the receipt.
        producer.send(record) { ack, error ->
            if (error != null) result.completeExceptionally(error)
            else result.complete(BillingMqPosition(ack.topic(), ack.partition(), ack.offset()))
        }
    }

    override fun close() {
        sender.shutdown()
        sender.awaitTermination(cfg.timeout.toLong(), TimeUnit.MILLISECONDS)
        producer.close(Duration.ofMillis(cfg.timeout.toLong()))
    }
}

internal fun BillingMqOptions.consumerProperties() = properties().apply {
    put(ConsumerConfig.GROUP_ID_CONFIG, group)
    put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false")
    put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
    put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, pollRecords.toString())
    put(ConsumerConfig.ALLOW_AUTO_CREATE_TOPICS_CONFIG, "false")
    putIfAbsent(ConsumerConfig.FETCH_MIN_BYTES_CONFIG, fetchMinBytes.toString())
    putIfAbsent(ConsumerConfig.FETCH_MAX_WAIT_MS_CONFIG, fetchMaxWaitMs.toString())
}

/** All buffer, assignment and commit operations run on the consumer's owning worker. */
internal class KafkaBillingConsumer(
    private val client: Consumer<String, ByteArray>, topic: String, observation: Boolean = false,
    private val nanoTime: () -> Long = System::nanoTime,
) : BillingMqConsumer, ConsumerRebalanceListener {
    constructor(cfg: BillingMqOptions) : this(KafkaConsumer(cfg.consumerProperties(), StringDeserializer(), ByteArrayDeserializer()), cfg.topic, cfg.observation)

    private val maxRows = if (observation) 2_000 else 1_500
    private val maxBytes = if (observation) 2 * 1024 * 1024 else 1024 * 1024
    private val waitNanos = if (observation) 500_000_000L else 200_000_000L

    private var rows = ArrayList<BillingMqRecord>()
    private val last = mutableMapOf<TopicPartition, ConsumerRecord<String, ByteArray>>()
    private var bytes = 0
    private var firstDelivery = 0L

    init { client.subscribe(listOf(topic), this) }

    override fun receive(persist: (List<BillingMqRecord>) -> Unit) {
        val wait = if (rows.isEmpty()) IDLE_POLL else Duration.ofNanos((waitNanos - (nanoTime() - firstDelivery)).coerceAtLeast(0))
        if (wait.isZero) {
            flush(persist)
            return
        }
        val fetched = client.poll(wait)
        val delivered = nanoTime()
        for (partition in fetched.partitions()) {
            for (raw in fetched.records(partition)) append(partition, raw, delivered, persist)
        }
        if (rows.isNotEmpty() && nanoTime() - firstDelivery >= waitNanos) flush(persist)
    }

    private fun append(partition: TopicPartition, raw: ConsumerRecord<String, ByteArray>, delivered: Long,
                       persist: (List<BillingMqRecord>) -> Unit) {
        val size = raw.value()?.size ?: 0
        if (rows.isNotEmpty() && size > maxBytes - bytes) flush(persist)
        if (rows.isEmpty()) firstDelivery = delivered
        rows.add(record(raw))
        bytes += size
        last[partition] = raw
        if (rows.size == maxRows || bytes >= maxBytes) flush(persist)
    }

    override fun drain(persist: (List<BillingMqRecord>) -> Unit) {
        if (rows.isNotEmpty()) flush(persist)
    }

    private fun flush(persist: (List<BillingMqRecord>) -> Unit) {
        persist(rows)
        // A single fetch can contain a suffix that has not reached PG yet.
        val offsets = last.mapValues { (_, r) -> OffsetAndMetadata(r.offset() + 1, r.leaderEpoch(), "") }
        client.commitSync(offsets, COMMIT_TIMEOUT)
        clearBatch()
    }

    override fun onPartitionsRevoked(partitions: Collection<TopicPartition>) {
        // Cooperative rebalances can leave a partition on this consumer with its fetch position already advanced.
        for (partition in last.keys - partitions.toSet()) {
            if (partition !in client.assignment()) continue
            val first = rows.first { it.position.partition == partition.partition() && it.position.topic == partition.topic() }
            client.seek(partition, first.position.offset)
        }
        clearBatch()
    }

    override fun onPartitionsAssigned(partitions: Collection<TopicPartition>) {}
    override fun onPartitionsLost(partitions: Collection<TopicPartition>) = onPartitionsRevoked(partitions)

    private fun clearBatch() {
        rows = ArrayList()
        last.clear()
        bytes = 0
    }

    private companion object {
        val IDLE_POLL: Duration = Duration.ofMillis(350)
        val COMMIT_TIMEOUT: Duration = Duration.ofSeconds(3)
    }

    private fun record(raw: ConsumerRecord<String, ByteArray>): BillingMqRecord {
        val pos = BillingMqPosition(raw.topic(), raw.partition(), raw.offset())
        if (!raw.headers().iterator().hasNext()) return BillingMqRecord(pos, "", raw.key().orEmpty(), raw.value() ?: byteArrayOf())
        val id = raw.headers().lastHeader("event-id")?.value()?.decodeToString().orEmpty()
        val stream = raw.headers().lastHeader("llmgw-stream")?.value()?.decodeToString()
        val key = raw.key().orEmpty().takeIf { it.length <= 1024 && it.none(Char::isISOControl) }.orEmpty()
        fun field(name: String) = raw.headers().lastHeader(name)?.value()?.decodeToString()
            ?.takeIf(org.zooway.common.observability.AttemptRef::validId).orEmpty()
        return BillingMqRecord(pos, id, key, raw.value() ?: byteArrayOf(), field("request-id"), field("attempt-id"),
            field("service"), field("event-type"), stream)
    }

    override fun close() {
        // Kafka checks the interrupt flag even while leaving the group. Let the poll owner close gracefully.
        val interrupted = Thread.interrupted()
        try {
            client.close(CloseOptions.timeout(Duration.ofSeconds(3)))
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
