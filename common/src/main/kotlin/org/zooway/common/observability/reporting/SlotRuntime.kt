package org.zooway.common.observability.reporting

import org.zooway.common.config.LogReportingSettings
import org.zooway.common.config.NodeSettings
import org.zooway.common.id.UuidV7
import org.zooway.common.slots.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.core.env.Environment
import tools.jackson.databind.ObjectMapper

@ConditionalOnProperty(name=["zooway.storage-mode"],havingValue="nfs-slot")
class SlotRuntime(private val settings: LogReportingSettings, node: NodeSettings, env: Environment,
                  private val gate: SlotAdmission, private val context: ConfigurableApplicationContext,
                  private val mapper: ObjectMapper, private val probe: PodTerminationProbe? = null) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val boot = SlotBoot(SlotPool(env.getRequiredProperty("ZOOWAY_SLOT_SCOPE"),node.logService),
        UuidV7.create(),env.getRequiredProperty("POD_UID"))
    val root: Path = Path.of(env.getRequiredProperty("ZOOWAY_NFS_BILLING_DIR")).toAbsolutePath().normalize()
    private val interval = env.getProperty("ZOOWAY_SLOT_RENEW_INTERVAL",Duration::class.java,Duration.ofSeconds(5)).toMillis().also { require(it > 0) }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    private val leases = worker("slot-writer")
    private val recoveries = worker("slot-recovery")
    private val watchdog = worker("slot-deadline")
    private val closing = AtomicBoolean()
    @Volatile private var drain = false
    @Volatile private var recovering: SlotGrant? = null
    private fun worker(name: String) = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name(name).factory())

    private fun post(op: String, body: Any): SlotGrant? {
        val uri = URI.create(settings.endpoint.toString().trimEnd('/')+"/internal/observability/slots/"+op)
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(4))
            .header("Authorization","Bearer "+settings.token).header("Content-Type","application/json")
            .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(body))).build()
        val res = http.send(request,HttpResponse.BodyHandlers.ofByteArray())
        check(res.statusCode() in 200..299) { "Control slot $op returned ${res.statusCode()}" }
        return if (res.body().isEmpty() || op == "prepare" || op == "finish" || op == "bound") null else mapper.readValue(res.body(),SlotGrant::class.java)
    }

    fun start(bind: (SlotGrant) -> Unit) {
        // This mount must be supplied by the deployment. A missing mount must never become a local fallback directory.
        check(Files.isDirectory(root) && Files.isWritable(root)) { "Missing writable billing mount" }
        verifyMount()
        leases.scheduleWithFixedDelay({ attempt("writer") { tickWriter(bind) } },0,interval,TimeUnit.MILLISECONDS)
        watchdog.scheduleWithFixedDelay({ if (gate.writer != null && !gate.valid()) lose() },100,100,TimeUnit.MILLISECONDS)
        // Even a boot waiting for a clean slot participates. Recovery never blocks the writer heartbeat.
        recoveries.scheduleWithFixedDelay({ attempt("recover") { recoverOne() } },0,interval,TimeUnit.MILLISECONDS)
    }

    private fun tickWriter(bind: (SlotGrant) -> Unit) {
        val current = gate.writer
        if (current == null && drain) return
        val sent = System.nanoTime()
        if (current != null && !gate.valid(sent)) return lose()
        val grant = if (current == null) post("acquire",boot) else post("renew",current)
        if (grant == null || !gate.renewed(grant,sent)) return lose()
        if (current != null) return
        try {
            check(interval < grant.ttlMs - minOf(1000L,grant.ttlMs/5)) { "Renew interval exceeds safe lease time" }
            Files.createDirectories(grant.directory(root))
            bind(grant)
            post("bound",grant)
            context.publishEvent(SlotBound(grant))
            if (!gate.valid()) return lose()
            gate.bound()
        } catch (error: Exception) {
            lose()
            throw error
        }
    }

    private fun verifyMount() {
        val marker = root.resolve(".llmgateway-scope")
        if (!Files.exists(marker)) {
            // Publish a fully written scope marker without overwriting a concurrent first boot's scope.
            val temp = Files.createTempFile(root,".scope-",null)
            try {
                Files.writeString(temp,boot.pool.scope)
                try { Files.createLink(marker,temp) } catch (_: java.nio.file.FileAlreadyExistsException) { }
            } finally { Files.deleteIfExists(temp) }
        }
        check(Files.readString(marker) == boot.pool.scope) { "Billing mount belongs to a different slot scope" }
    }

    private fun recoverOne() {
        if (drain) return
        val g = recovering ?: post("claim",boot) ?: return
        recovering = g
        try {
            val current = requireNotNull(post("renew",g))
            // A positive UID confirmation also releases an archived tail still open during its original grace window.
            val terminated = terminated(current.podUid)
            // Large archives can take longer than a lease. Keep renewing independently during file I/O.
            val renewer = worker("slot-recovery-renew")
            try {
                val period = minOf(interval,maxOf(1L,current.ttlMs/3))
                renewer.scheduleWithFixedDelay({ attempt("recovery-renew") { post("renew",current) } },period,period,TimeUnit.MILLISECONDS)
                val complete = current.tailReady || terminated
                snapshot(current,complete,if (terminated) current.podUid else "")
                recovering = current.takeUnless { complete }
            } finally { renewer.shutdownNow() }
        } catch (error: Exception) {
            recovering = null
            throw error
        }
    }

    private fun terminated(uid: String): Boolean {
        val source = probe ?: return false
        return try { source.terminated(uid) }
        catch (e: InterruptedException) { throw e }
        catch (e: Exception) {
            log.warn("slot_termination_probe_unavailable role={} cause={}",boot.pool.role,e.javaClass.simpleName)
            false
        }
    }

    private fun snapshot(g: SlotGrant, complete: Boolean, terminatedUid: String = "") {
        check(Files.readString(root.resolve(".llmgateway-scope")) == boot.pool.scope) { "Billing mount unavailable" }
        LogReportTransport(settings.endpoint,g.pool.role,settings.token,g).use { transport ->
            val recovery = LogReportRecovery(g.pool.role,settings,transport)
            val snap = recovery.slotSnapshot(g.directory(root),g,root,complete)
            if (!complete) return
            val manifest = SlotManifest(g,snap.files,terminatedUid)
            if (g.kind != "audit" || snap.files != g.manifest) post("prepare",manifest)
            if (g.kind == "writer") context.publishEvent(SlotDrained(g))
            val clean = snap.clean(g.kind != "writer" && terminatedUid.isEmpty() && !g.purge,g.purge)
            post("finish",manifest.copy(directoryClean=clean))
        }
    }

    private fun lose() {
        gate.drain()
        if (closing.compareAndSet(false,true)) {
            log.warn("slot_lease_lost role={} slot={} epoch={}",boot.pool.role,gate.writer?.slot,gate.writer?.epoch)
            Thread.ofVirtual().name("slot-graceful-shutdown").start { context.close() }
        }
    }

    private inline fun attempt(op: String, work: () -> Unit) {
        try { work() }
        catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        catch (error: Exception) { log.warn("slot_operation_deferred role={} operation={} reason={}",boot.pool.role,op,error.message) }
    }

    fun beginDrain() { drain = true; gate.drain() }

    /** Serialize a pending bind with the start of the reporter's asynchronous final drain. Keep renewing meanwhile. */
    fun stopReporter(stop: () -> Unit) { beginDrain(); leases.execute(stop) }

    fun finish(flushed: Boolean) {
        beginDrain()
        recoveries.shutdownNow()
        try {
            val g = gate.writer
            if (g != null && gate.valid()) attempt("release") {
                if (flushed) snapshot(g,true) else context.publishEvent(SlotDrained(g))
            }
        } finally {
            watchdog.shutdownNow()
            leases.shutdownNow()
            http.shutdownNow()
        }
    }
}
