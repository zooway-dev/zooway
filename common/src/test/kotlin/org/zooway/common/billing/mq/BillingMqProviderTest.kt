package org.zooway.common.billing.mq

import org.zooway.common.billing.NativeUsageItem
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.LocalDiskSettings
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.metrics.NodeMetrics
import org.zooway.common.billing.mq.kafka.KafkaBillingConsumer
import org.zooway.common.billing.mq.kafka.consumerProperties
import org.zooway.common.billing.mq.kafka.producerProperties
import io.netty.channel.MultiThreadIoEventLoopGroup
import io.netty.channel.nio.NioIoHandler
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.consumer.MockConsumer
import org.apache.kafka.clients.consumer.OffsetAndMetadata
import org.apache.kafka.common.TopicPartition
import org.junit.jupiter.api.io.TempDir
import java.net.ServerSocket
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

class BillingMqProviderTest {
    private class Batches : AutoCloseable {
        val a = TopicPartition("billing", 0)
        val b = TopicPartition("billing", 1)
        val client = MockConsumer<String, ByteArray>("earliest")
        var now = 0L
        val consumer = KafkaBillingConsumer(client, "billing") { now }
        val starts = mapOf(a to 7L, b to 11L)
        init {
            client.updateBeginningOffsets(starts)
            client.rebalance(starts.keys)
            client.commitSync(starts.mapValues { OffsetAndMetadata(it.value) })
        }
        fun add(tp: TopicPartition, offset: Long, size: Int = 1) {
            val raw = ConsumerRecord(tp.topic(), tp.partition(), offset, "key", ByteArray(size))
            raw.headers().add("event-id", "a".repeat(64).toByteArray())
            client.addRecord(raw)
        }
        fun committed() = client.committed(starts.keys).mapValues { it.value.offset() }
        fun buffer() = consumer.receive { error("premature PG transaction") }
        override fun close() = consumer.close()
    }

    @Test fun combinesPollsAndCommitsOnlyPersistedOffsetsAfterOldestWait() = Batches().use { f ->
        f.add(f.a, 7)
        f.buffer()
        f.now = 199_000_000L
        f.add(f.b, 11)
        f.add(f.a, 8)
        f.buffer()
        f.now = 200_000_000L
        var writes = 0
        f.consumer.receive { rows ->
            writes++
            assertEquals(mapOf(0 to listOf(7L, 8L), 1 to listOf(11L)),
                rows.groupBy({ it.position.partition }, { it.position.offset }))
            assertEquals(f.starts, f.committed())
        }
        assertEquals(1, writes)
        val after = mapOf(f.a to 9L, f.b to 12L)
        assertEquals(after, f.committed())
        f.buffer()
        f.add(f.a, 9)
        f.add(f.b, 12)
        f.buffer()
        f.now += 200_000_000L
        assertThrows(IllegalStateException::class.java) { f.consumer.receive { error("PG unavailable") } }
        assertEquals(after, f.committed())
    }

    @Test fun splitsOversizedPollAndSingleLargeRecordWithoutCommittingItsSuffix() = Batches().use { f ->
        repeat(1501) { f.add(f.a, 7L + it) }
        val sizes = mutableListOf<Int>()
        f.consumer.receive { sizes += it.size }
        assertEquals(listOf(1500), sizes)
        assertEquals(1507L, f.committed()[f.a])
        f.add(f.a, 1508, 700_000)
        f.add(f.a, 1509, 700_000)
        f.add(f.a, 1510, 1_048_577)
        f.add(f.a, 1511)
        val remaining = mutableListOf<List<Long>>()
        f.consumer.receive { batch -> remaining += batch.map { it.position.offset } }
        assertEquals(listOf(listOf(1507L, 1508L), listOf(1509L), listOf(1510L)), remaining)
        assertEquals(1511L, f.committed()[f.a])
    }

    @Test fun cooperativeRevokeDiscardsBufferedRowsAndRewindsTheRetainedPartition() = Batches().use { f ->
        f.add(f.a, 7)
        f.add(f.b, 11)
        f.buffer()
        assertEquals(8L, f.client.position(f.a))
        f.client.rebalance(listOf(f.a))
        assertEquals(7L, f.client.position(f.a))
        assertEquals(7L, f.committed()[f.a])
        f.add(f.a, 7)
        f.buffer()
        f.now += 200_000_000L
        f.consumer.receive { assertEquals(listOf(0 to 7L), it.map { r -> r.position.partition to r.position.offset }) }
        f.client.rebalance(f.starts.keys)
        assertEquals(mapOf(f.a to 8L, f.b to 11L), f.committed())
    }

    @Test fun queuedEventOwnsMutableFieldsAndKeepsTheExistingFallbackIdentity() {
        val mapper = tools.jackson.databind.json.JsonMapper.shared()
        val nested = mapper.createObjectNode().put("totalTokens", 12)
        val data = byteArrayOf(1, 2, 3)
        val fields = mutableMapOf<String, Any?>("requestId" to "request", "attemptId" to "attempt",
            "service" to "protocol", "event" to "attempt_finished", "detail" to nested, "bytes" to data)
        val message = BillingMqMessage.queued(fields, mapper.writer())
        fields["attemptId"] = "other"
        nested.put("totalTokens", 45)
        data.fill(0)
        val body = mapper.readTree(message.payload)
        assertEquals("attempt", body.path("attemptId").asString())
        assertEquals(12, body.path("detail").path("totalTokens").asInt())
        assertEquals("AQID", body.path("bytes").asString())
        val fallback = BillingMqMessage.fromFields(message.payload) { body.get(it)?.asString() }
        assertEquals(fallback.eventId, message.eventId)
        assertEquals("request", message.partitionKey)
        assertSame(message.payload, message.payload)
    }

    @Test fun observationProducerUsesItsOwnSettingsAndFlushesBufferedRowsOnDrain() {
        val config = BillingMqOptions("localhost:9092", "billing", "group", 1000, 2, null)
        val obs = config.observations(StandardEnvironment())
        val props = obs.producerProperties()
        assertEquals(listOf("1", "false", "lz4", "50", "131072"),
            listOf("acks", "enable.idempotence", "compression.type", "linger.ms", "batch.size").map(props::getProperty))
        assertEquals("all", config.producerProperties().getProperty("acks"))
        assertEquals("billing.observability", obs.topic)
        assertEquals(1, obs.consumers)
        Batches().use { f ->
            f.add(f.a, 7)
            f.buffer()
            f.consumer.drain { assertEquals(listOf(7L), it.map { record -> record.position.offset }) }
            assertEquals(8L, f.committed()[f.a])
        }
    }

    @Test fun onlyUnattributedTracesUseTheServiceAsTheirPartitionKey() {
        val mapper = tools.jackson.databind.json.JsonMapper.shared()
        val event = mapOf("service" to "protocol", "event" to "protocol_request_finished", "requestId" to null)
        val message = BillingMqMessage.queued(event, mapper.writer(), "trace")
        assertEquals("protocol", message.partitionKey)
        assertTrue(mapper.readTree(message.payload).path("requestId").isNull)
        assertThrows(IllegalArgumentException::class.java) { BillingMqMessage.queued(event, mapper.writer(), "usage") }
        assertThrows(IllegalArgumentException::class.java) { BillingMqMessage.queued(event, mapper.writer(), "inference") }
    }

    @Test fun anOutstandingFallbackRejectsBusinessOnceAndReadinessNeverCounts() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val http = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/internal/billing/mq/status") { exchange ->
            val bytes = """{"acceptingOutbox":true}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.createContext("/internal/billing/mq/event") { exchange ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        http.start()
        try {
            ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { silent ->
                val env = StandardEnvironment()
                env.propertySources.addFirst(MapPropertySource("limits", mapOf("ZOOWAY_MQ_BROKERS" to "127.0.0.1:${silent.localPort}",
                    "ZOOWAY_MQ_TOPIC" to "billing", "ZOOWAY_MQ_INFLIGHT" to 1, "ZOOWAY_LOG_REPORT_TOKEN" to "x".repeat(32))))
                val url = java.net.URI.create("http://127.0.0.1:${http.address.port}")
                val control = ControlClientSettings(url, "", Duration.ofSeconds(2), Duration.ofSeconds(2))
                val node = BillingMqNode(LogReportingSettings(env, control, LocalDiskSettings(env)), env, tools.jackson.databind.json.JsonMapper.shared())
                try {
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!node.ready() && System.nanoTime() < deadline) Thread.sleep(10)
                    assertTrue(node.admit())
                    val counter = NodeMetrics.billingMqRejections("inflight_limit")
                    val before = counter.count()
                    node.write(BillingMqMessage("id", "r", "r", "a", "protocol", "receipt", byteArrayOf()))
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    assertFalse(node.ready())
                    assertEquals(before, counter.count())
                    assertThrows(BillingMqUnavailable::class.java, node::requireReady)
                    assertEquals(before + 1, counter.count())
                } finally {
                    release.countDown()
                    node.close()
                }
            }
        } finally { http.stop(0) }
    }

    @Test fun consumerFetchUsesBoundedDefaultsAndPreservesNativeOverrides(@TempDir dir: Path) {
        val cfg = BillingMqOptions("localhost:9092", "billing", "group", 1000, 2, null)
        val defaults = cfg.consumerProperties()
        assertEquals("524288", defaults.getProperty("fetch.min.bytes"))
        assertEquals("200", defaults.getProperty("fetch.max.wait.ms"))
        assertEquals("2048", defaults.getProperty("max.poll.records"))
        val env = StandardEnvironment()
        env.propertySources.addFirst(MapPropertySource("test", mapOf(
            "ZOOWAY_MQ_BROKERS" to cfg.brokers, "ZOOWAY_MQ_TOPIC" to cfg.topic,
            "ZOOWAY_MQ_FETCH_MIN_BYTES" to "8192", "ZOOWAY_MQ_FETCH_MAX_WAIT_MS" to "20"
        )))
        val custom = BillingMqOptions.from(env)
        assertEquals(8192, custom.limit)
        assertEquals(4096, custom.observations(env).limit)
        assertEquals(minOf(2, Runtime.getRuntime().availableProcessors()), custom.consumers)
        env.propertySources.addFirst(MapPropertySource("embedded", mapOf("control.embedded-in-gateway" to true)))
        assertEquals(1, BillingMqOptions.from(env).consumers)
        env.propertySources.addFirst(MapPropertySource("explicit", mapOf("ZOOWAY_MQ_CONSUMERS" to 4, "ZOOWAY_MQ_INFLIGHT" to 1024)))
        assertEquals(4, BillingMqOptions.from(env).consumers)
        assertEquals(1024, BillingMqOptions.from(env).limit)
        assertEquals("8192", custom.consumerProperties().getProperty("fetch.min.bytes"))
        assertEquals("20", custom.consumerProperties().getProperty("fetch.max.wait.ms"))
        val path = Files.writeString(dir.resolve("consumer.properties"), "fetch.min.bytes=1\nenable.auto.commit=true")
        val native = custom.copy(clientProperties = path.toString()).consumerProperties()
        assertEquals("1", native.getProperty("fetch.min.bytes"))
        assertEquals("20", native.getProperty("fetch.max.wait.ms"))
        assertEquals("false", native.getProperty("enable.auto.commit"))
        assertThrows(IllegalArgumentException::class.java) { cfg.copy(fetchMinBytes = -1) }
        assertThrows(IllegalArgumentException::class.java) { cfg.copy(fetchMaxWaitMs = -1) }
    }

    @Test fun leaseNativeAndRequestKeysAndStableIdentity() {
        val native = NativeUsageItem("channel","media_upstream_result","task:upstream")
        val key = BillingMqMessage.key(null,native,"a")
        assertEquals("lease",BillingMqMessage.key("lease",native,"a"))
        assertEquals(key,BillingMqMessage.key(null,native,"b"))
        assertEquals("a",BillingMqMessage.key(null,null,"a"))
        val original = BillingMqMessage.identify("r","a","protocol","realtime_response_usage",native)
        assertEquals(original,BillingMqMessage.identify("r","a","protocol","realtime_response_usage",native.copy()))
        assertNotEquals(original,BillingMqMessage.identify("r","a","protocol","realtime_response_usage",native.copy(item="turn:2")))
    }

    @Test fun kafkaDefaultBatchingAndAnExplicitOverrideFitTheDeliveryDeadline(@TempDir dir: Path) {
        val cfg = BillingMqOptions("localhost:9092", "b", "g", 1000, 2, null)
        val defaults = cfg.producerProperties()
        assertEquals("20", defaults.getProperty("linger.ms"))
        assertEquals("65536", defaults.getProperty("batch.size"))
        assertEquals("lz4", defaults.getProperty("compression.type"))
        assertEquals("980", defaults.getProperty("request.timeout.ms"))
        val path = Files.writeString(dir.resolve("producer.properties"),
            "linger.ms=17\nbatch.size=32000\ncompression.type=none\nacks=0\nenable.idempotence=false")
        val custom = cfg.copy(clientProperties = path.toString()).producerProperties()
        assertEquals("17", custom.getProperty("linger.ms"))
        assertEquals("32000", custom.getProperty("batch.size"))
        assertEquals("none", custom.getProperty("compression.type"))
        assertEquals("983", custom.getProperty("request.timeout.ms"))
        assertEquals("1000", custom.getProperty("delivery.timeout.ms"))
        assertEquals("all", custom.getProperty("acks"))
        assertEquals("true", custom.getProperty("enable.idempotence"))
        Files.writeString(path, "linger.ms=1000")
        assertThrows(IllegalArgumentException::class.java) { cfg.copy(clientProperties = path.toString()).producerProperties() }
    }

    @Test fun aFailedSendClosesAdmissionEvenWhenAnOlderProbeReturnsSuccess() {
        val probeEntered = CountDownLatch(1)
        val releaseProbe = CountDownLatch(1)
        val nextProbe = CountDownLatch(1)
        val provider = object : BillingMqProvider {
            override val name = "test"
            override fun verifyClasspath() {}
            override fun initialize(options: BillingMqOptions) {}
            override fun probe(options: BillingMqOptions) {
                if (probeEntered.count == 0L) nextProbe.countDown()
                probeEntered.countDown()
                if (nextProbe.count == 0L) Thread.sleep(10000) else releaseProbe.await()
            }
            override fun producer(options: BillingMqOptions): BillingMqProducer = error("unexpected producer")
            override fun consumer(options: BillingMqOptions): BillingMqConsumer = error("unexpected consumer")
        }
        val cfg = BillingMqOptions("localhost:9092", "b", "g", 1000, 2, null, Duration.ofMillis(20))
        BillingMqHealth(provider, cfg).use { health ->
            assertTrue(probeEntered.await(2, TimeUnit.SECONDS))
            assertTrue(health.ready())
            health.sendFailed()
            assertFalse(health.ready())
            releaseProbe.countDown()
            assertTrue(nextProbe.await(2, TimeUnit.SECONDS))
            assertFalse(health.ready())
            health.acknowledged()
            assertTrue(health.ready())
        }
    }

    @Test fun closingTheProducerCompletesQueuedReceiptsEvenWhenMetadataNeverArrives() {
        ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { silent ->
            val cfg = BillingMqOptions("127.0.0.1:${silent.localPort}", "billing", "group", 500, 3, null)
            val producer = BillingMqProvider.load("kafka").producer(cfg)
            val message = BillingMqMessage("id", "r", "r", "a", "gateway", "receipt", byteArrayOf())
            val pending = List(3) { producer.publish(message).toCompletableFuture() }
            producer.close()
            pending.forEach { assertThrows(ExecutionException::class.java) { it.get(2, TimeUnit.SECONDS) } }
        }
    }

    @Test fun unavailableMetadataDoesNotBlockTheEventLoopAndSaturatedSendFailsImmediately() {
        // A listening socket never answers the Kafka metadata request; the first admitted send stays in flight.
        ServerSocket(0,1,java.net.InetAddress.getLoopbackAddress()).use { silent ->
            val cfg = BillingMqOptions("127.0.0.1:${silent.localPort}","billing","group",1000,1,null)
            val producer = BillingMqProvider.load("kafka").producer(cfg)
            val loop = MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory())
            try {
                val message = BillingMqMessage("id","r","r","a","protocol","receipt",byteArrayOf())
                val sent = loop.next().submit(java.util.concurrent.Callable {
                    val first = producer.publish(message).toCompletableFuture()
                    val excess = producer.publish(message).toCompletableFuture()
                    assertTrue(excess.isCompletedExceptionally)
                    first
                }).get(500,TimeUnit.MILLISECONDS)
                assertFalse(sent.isDone)
                assertThrows(ExecutionException::class.java) { sent.get(4,TimeUnit.SECONDS) }
            } finally {
                producer.close()
                loop.shutdownGracefully(0,1,TimeUnit.SECONDS).sync()
            }
        }
    }
}
