package org.zooway.common.metrics

import org.zooway.common.config.HttpClientPools
import org.zooway.common.config.ControlClientSettings
import org.zooway.common.config.NodeSettings
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.Meter
import io.micrometer.core.instrument.Metrics
import io.micrometer.core.instrument.config.MeterFilter
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.annotation.PreDestroy
import java.lang.management.ManagementFactory
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.springframework.boot.reactor.netty.NettyReactiveWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.stereotype.Component
import org.springframework.context.ApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.context.event.ContextClosedEvent
import org.springframework.context.event.EventListener

/** Reactor registers actual allocators, event loops and per-destination pools when their channels start. */
private object NettyReadings {
    private const val allocator = "reactor.netty.bytebuf.allocator."
    private const val loops = "reactor.netty.eventloop."
    private const val pool = "reactor.netty.connection.provider."
    private const val acquireTime = pool + "pending.connections.time"
    private const val server = "reactor.netty.http.server."
    private val registry = SimpleMeterRegistry().apply {
        config().meterFilter(MeterFilter.deny { id ->
            id.name == acquireTime && id.getTag("status") != "SUCCESS" ||
                !id.name.startsWith(allocator) && !id.name.startsWith(loops) && !id.name.startsWith(pool) &&
                id.name != server + "connections.total" && id.name != server + "connections.active"
        })
        config().meterFilter(object : MeterFilter {
            // Merge the underlying success timers by pool before recording; percentiles of separate sockets cannot be added.
            override fun map(id: Meter.Id): Meter.Id = if (id.name == acquireTime) {
                id.replaceTags(id.tags.filter { it.key == "name" || it.key == "status" })
            } else id
            override fun configure(id: Meter.Id, config: DistributionStatisticConfig): DistributionStatisticConfig =
                if (id.name == acquireTime) DistributionStatisticConfig.builder().percentiles(.99).build().merge(config) else config
        })
        Metrics.addRegistry(this)
    }

    private fun gauges(name: String): Collection<Gauge> = registry.find(name).gauges()
    private fun sum(meters: Collection<Gauge>) = meters.map { it.value() }.filter(Double::isFinite).takeIf { it.isNotEmpty() }?.sum()
    private fun number(name: String) = sum(gauges(name))
    private fun mb(name: String) = number(allocator + name)?.div(1024.0 * 1024.0)
    private fun chunkSizeMb() = gauges(allocator + "chunk.size").map { it.value() }.filter(Double::isFinite)
        .distinct().singleOrNull()?.div(1024.0 * 1024.0)
    private fun pendingAcquireP99(name: String): Double? {
        val timer = registry.find(acquireTime).tag("name",name).timer() ?: return null
        if (timer.max(TimeUnit.NANOSECONDS) <= 0) return null
        return timer.takeSnapshot().percentileValues().firstOrNull()?.value(TimeUnit.MILLISECONDS)
    }
    private var lastCpu = emptyMap<Long,Long>()
    private var lastCpuAt = 0L

    private fun cpu(meters: Collection<Gauge>): Double? {
        val bean = ManagementFactory.getThreadMXBean()
        if (!bean.isThreadCpuTimeSupported || !bean.isThreadCpuTimeEnabled || meters.isEmpty()) return null
        val names = meters.mapNotNull { it.id.getTag("name") }.toSet()
        val times = bean.getThreadInfo(bean.allThreadIds,0).filterNotNull().filter { it.threadName in names }
            .associate { it.threadId to bean.getThreadCpuTime(it.threadId) }.filterValues { it >= 0 }
        val now = System.nanoTime()
        val deltas = times.mapNotNull { (id, nanos) -> lastCpu[id]?.let { (nanos-it).coerceAtLeast(0) } }
        val pct = if (deltas.isEmpty() || now <= lastCpuAt) null else deltas.average() * 100 / (now-lastCpuAt)
        lastCpu = times
        lastCpuAt = now
        return pct
    }

    fun snapshot(): Map<String,Any?> {
        val pending = gauges(loops + "pending.tasks")
        val alloc = mapOf("usedDirectMb" to mb("used.direct.memory"), "pinnedDirectMb" to mb("active.direct.memory"),
            "usedHeapMb" to mb("used.heap.memory"),"directArenas" to number(allocator+"direct.arenas"),
            "heapArenas" to number(allocator+"heap.arenas"),"chunkSizeMb" to chunkSizeMb())
        val byPool = listOf("active","idle","pending","max").associateWith { field ->
            gauges(pool + field + ".connections").groupBy { it.id.getTag("name") ?: "default" }
        }
        val pools = byPool.values.flatMap { it.keys }.toSortedSet().map { name ->
            byPool.mapValues { (_, values) -> sum(values[name].orEmpty()) } +
                mapOf("name" to name,"acquireTiming" to "pending","acquireP99Ms" to pendingAcquireP99(name))
        }
        return mapOf("routingTtft" to LiveRoutingSamples.drain(), "allocator" to alloc,"eventLoop" to mapOf("threads" to pending.size.takeIf { it > 0 },
            "pendingTasks" to sum(pending),"cpuPct" to cpu(pending)),"clientPools" to pools,
            "httpServer" to mapOf("activeConnections" to number(server + "connections.active"),"openConnections" to number(server + "connections.total"),
                "sseStreams" to NodeMetrics.sseStreams(),"wsConnections" to NodeMetrics.webSockets()))
    }
}

@Component
class RuntimeNodeReporter(private val control: ControlClientSettings, private val node: NodeSettings,
                          private val pools: HttpClientPools, private val context: ApplicationContext,
                          private val slots: org.zooway.common.slots.SlotAdmission? = null) :
    WebServerFactoryCustomizer<NettyReactiveWebServerFactory>, SmartLifecycle {
    private val role = node.logService
    private val modules = buildList {
        add(role)
        if (role == "gateway" && node.protocolMode == "embedded") add("protocol")
        if (role == "gateway" && node.controlEmbedded) add("control")
    }
    private val protocolBusiness = if ("protocol" in modules) org.zooway.common.metrics.BusinessMetrics.register(
        org.zooway.common.metrics.BusinessMetrics.Module.PROTOCOL, NodeMetrics::protocolBusiness) else null
    @Volatile private var loop: NodeSampling? = null

    override fun customize(factory: NettyReactiveWebServerFactory) {
        // Constant URI tags keep paths, model IDs and API credentials out of metrics.
        factory.addServerCustomizers({ server -> server.metrics(true) { _: String -> "/http" } })
    }

    // Keep sampling through request and log drain, then flush before ReactorResourceFactory (phase 0).
    override fun getPhase() = WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE - 3
    override fun isPauseable() = false
    override fun isRunning() = loop != null
    override fun start() { if (slots == null && !isRunning) sample(node.instanceId,0) }

    @EventListener fun slotBound(event: org.zooway.common.slots.SlotBound) = sample(event.grant.holder(),event.grant.epoch)

    private fun sample(instance: String, epoch: Long) {
        val sampling = if (epoch == 0L) NodeSampling(instance,modules)
            else NodeSampling(instance,modules,java.util.UUID.nameUUIDFromBytes(instance.toByteArray(Charsets.UTF_8)))
        loop = sampling
        val url = control.baseUrl.toString()
        val token = control.catalogToken
        val http = pools.controlClient().baseUrl(url).defaultHeaders { it.setBearerAuth(token) }.build()
        val interval = node.sampleInterval
        NettyReadings.snapshot()
        val readings = if (epoch == 0L) NettyReadings::snapshot else { { NettyReadings.snapshot() + ("writerEpoch" to epoch) } }
        sampling.start(interval, node.reportBatchSize, readings, { NodeMetrics.inFlight(role) }, node.metricsToken.isNotEmpty()) { samples ->
            http.put().uri("/internal/observability/nodes").bodyValue(samples).retrieve().toBodilessEntity().block(Duration.ofSeconds(2))
        }
    }

    @EventListener fun draining(event: ContextClosedEvent) {
        if (event.applicationContext === context) loop?.beginDrain()
    }

    override fun stop() {
        loop?.close()
        loop = null
    }

    @PreDestroy fun destroy() {
        // A failed context refresh can skip lifecycle stop. Never submit HTTP after resource shutdown.
        loop?.abort()
        protocolBusiness?.close()
    }
}
