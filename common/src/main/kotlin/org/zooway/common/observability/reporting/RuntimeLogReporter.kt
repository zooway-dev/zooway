package org.zooway.common.observability.reporting

import ch.qos.logback.classic.AsyncAppender
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.core.rolling.RollingFileAppender
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy
import ch.qos.logback.core.util.FileSize
import org.zooway.common.config.LogReportingSettings
import org.zooway.common.config.NodeSettings
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ApplicationContext
import org.springframework.context.ApplicationListener
import org.springframework.context.SmartLifecycle
import org.springframework.context.event.ContextClosedEvent

/** Imported once by the host application. The embedded Protocol uses Gateway's physical log directory. */
@org.springframework.boot.autoconfigure.condition.ConditionalOnExpression("'\${zooway.storage-mode:local}' != 'mq'")
class RuntimeLogReporter(private val context: ApplicationContext, private val settings: LogReportingSettings, node: NodeSettings,
                         private val slots: SlotRuntime? = null) : SmartLifecycle, ApplicationListener<ContextClosedEvent> {
    private val log = LoggerFactory.getLogger(javaClass)
    private val diagnosticStreams = listOf("trace", "inference")
    private val directStreams = listOf("billing", "usage")
    private val streams = directStreams + if (settings.capture) diagnosticStreams else listOf("trace")
    @Volatile private var waitingForSlot = false
    @Volatile private var active: Run? = null
    @Volatile private var cleanup: ScheduledExecutorService? = null
    @Volatile private var recovery: ScheduledExecutorService? = null
    private val retention = settings.retention
    private val role = node.logService
    // Logback has already resolved HOSTNAME/COMPUTERNAME and PID when it opened the appenders.
    private val logging = LoggerFactory.getILoggerFactory() as? LoggerContext
    private val instance = logging?.getProperty("instance") ?: node.instanceId
    private val push = directory("directory-push", settings.directory)
    private val pull = directory("directory-pull", settings.directory.resolve("pull"))
    private val diagnosticDisk = DiagnosticLogRetention(settings, role, push, pull)

    private fun directory(property: String, root: Path): Path =
        (logging?.getProperty(property)?.let(Path::of) ?: root.resolve(role).resolve(instance)).toAbsolutePath().normalize()

    private class Run(val role: String, val transport: LogReportTransport, val timeout: Duration,
                      val billing: BillingFileAppender?, val async: Map<String, AsyncAppender?>, streamCount: Int) {
        val draining = CountDownLatch(1)
        val sealed = CountDownLatch(1 + async.size)
        val finished = CountDownLatch(streamCount)
        val workers = mutableListOf<Thread>()
    }

    override fun getPhase() = WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE - 2
    override fun isPauseable() = false
    override fun isRunning() = active != null || waitingForSlot

    override fun onApplicationEvent(event: ContextClosedEvent) {
        // Wake senders before Spring starts waiting for HTTP requests and detached supplier streams.
        if (event.applicationContext === context) {
            slots?.beginDrain()
            active?.draining?.countDown()
        }
    }

    override fun start() {
        if (isRunning) return
        require(role == "gateway" || role == "protocol") { "zooway.log-service must identify gateway or protocol" }
        require(validInstance(instance)) { "Invalid Logback instance directory name" }
        val reported = when (settings.mode) {
            "pull" -> directStreams
            "push" -> streams
            else -> throw IllegalArgumentException("ZOOWAY_LOG_REPORT_MODE must be push or pull")
        }
        if (slots != null) {
            waitingForSlot = true
            slots.start { grant ->
                val billing = billingFile()
                requireNotNull(billing).bindSlot(grant.directory(slots.root))
                activate(reported,grant)
            }
        } else activate(reported,null)
    }

    private fun activate(reported: List<String>, grant: org.zooway.common.slots.SlotGrant?) {
        installDiagnosticBudget()
        val run = startPush(reported,grant)
        active = run
        startCleanup()
        if (grant != null) return
        val orphans = LogReportRecovery(role, settings, run.transport)
        val stems = reported.associateWith { if (it == "billing") BillingShards.stemsFor(0, 1) else setOf(it) }
        recovery = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("log-recovery-$role").factory()).also {
            it.scheduleWithFixedDelay({
                try { orphans.scan(push, pull, stems) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                catch (error: Exception) { log.warn("log_orphan_scan_failed role={} error={}", role, error.javaClass.simpleName) }
            }, 0, 1, TimeUnit.MINUTES)
        }
    }

    private fun installDiagnosticBudget() {
        diagnosticDisk.appenders = diagnosticStreams.mapNotNull { asyncAppender(it) as? DiagnosticAsyncAppender }
        for (async in diagnosticDisk.appenders + listOfNotNull(asyncAppender("usage"))) {
            val file = async.getAppender(async.name + "_FILE") as? RollingFileAppender<*> ?: continue
            val trigger = file.triggeringPolicy as? SizeBasedTriggeringPolicy<*> ?: continue
            val segment = minOf(trigger.maxFileSize.size, settings.disk.diagnosticBytes / 8)
            trigger.maxFileSize = FileSize(segment)
            diagnosticDisk.segmentBytes = maxOf(diagnosticDisk.segmentBytes, segment)
            (file.rollingPolicy as? ReportFileRollingPolicy)?.onSeal = diagnosticDisk::capacity
        }
    }

    private fun startPush(reportedStreams: List<String>, grant: org.zooway.common.slots.SlotGrant?): Run {
        val interval = settings.interval.toMillis()
        val count = reportedStreams.size + if ("billing" in reportedStreams) settings.billingShards - 1 else 0
        // Keep these generations even if a concurrent LoggerContext.stop() detaches them.
        val timeoutMillis = settings.shutdownTimeout.toMillis()
        val billing = billingFile()?.also { it.shutdownTimeout = settings.shutdownTimeout }
        val async = streams.filter { it != "billing" }.associateWith(::asyncAppender)
        for (queue in async.values.filterNotNull()) queue.maxFlushTime = logbackTimeout(timeoutMillis)
        val run = Run(role, LogReportTransport(settings.endpoint, role, settings.token,grant), settings.shutdownTimeout,
            billing, async, count)
        for (stream in reportedStreams) {
            if (stream == "billing") {
                for (i in 0 until settings.billingShards) {
                    val directory = if (grant == null) push else grant.directory(requireNotNull(slots).root)
                    val lane = LogReportStream(role, stream, directory, run.transport, interval, retention,
                        BillingShards.stemsFor(i, settings.billingShards), grant?.instance() ?: instance) { path -> billing?.rollOwn(path) }
                    startLane(run, "$stream-$i", lane)
                }
            } else {
                val file = async[stream]?.getAppender(stream.uppercase() + "_FILE") as? RollingFileAppender<*>
                val ownPath = file?.file?.let { Path.of(it).toAbsolutePath().normalize() }
                startLane(run, stream, LogReportStream(role, stream, push, run.transport, interval, retention, instance = instance) { path ->
                    if (file?.isStarted == true && path.toAbsolutePath().normalize() == ownPath) file.rollover()
                })
            }
        }
        return run
    }

    private fun startLane(run: Run, name: String, lane: LogReportStream) {
        run.workers += Thread.ofVirtual().name("log-report-$role-$name").start {
            try { lane.run(run.draining, run.sealed) } finally { run.finished.countDown() }
        }
    }

    override fun stop() = stop(Runnable {})

    private fun startCleanup() {
        cleanup = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("log-retention-$role").factory()).also {
            it.scheduleWithFixedDelay(::checkDiagnosticCapacity, 0, 5, TimeUnit.SECONDS)
            it.scheduleWithFixedDelay(::expireLocalFiles, 0, 1, TimeUnit.MINUTES)
        }
    }

    private fun checkDiagnosticCapacity() {
        diagnosticDisk.capacity()
        (asyncAppender("usage") as? UsageAsyncAppender)?.lowDisk = diagnosticDisk.usageDiskLow
        if (!diagnosticDisk.needsOwnFilesSealed) return
        // A paused queue cannot trigger size-based rotation. Seal its active file on the maintenance thread.
        for (async in diagnosticDisk.appenders + listOfNotNull(asyncAppender("usage"))) {
            val file = async.getAppender(async.name + "_FILE") as? RollingFileAppender<*> ?: continue
            try {
                if (file.isStarted && Files.size(Path.of(file.file)) > 0) file.rollover()
            } catch (_: NoSuchFileException) {
                // The writer is already rotating this path.
            } catch (error: Exception) {
                log.warn("diagnostic_rollover_failed role={} stream={} error={}",role,async.name,error.javaClass.simpleName)
            }
        }
    }

    private fun expireLocalFiles() {
        if (hasPullRoleDirectory(pull.parent)) expireLocalFiles(pull, diagnosticStreams)
        if (settings.mode == "pull") expireLocalFiles(push, diagnosticStreams)
        else if (!settings.capture) expireLocalFiles(push, listOf("inference"))
    }

    private fun expireLocalFiles(directory: Path, expiredStreams: List<String>) {
        val cutoff = System.currentTimeMillis() - retention.toMillis()
        for (stream in expiredStreams) {
            val file = asyncAppender(stream)?.getAppender(stream.uppercase() + "_FILE") as? RollingFileAppender<*>
            val own = file?.file?.let { Path.of(it).toAbsolutePath().normalize() }
            try {
                for (entry in filesInDirectory(directory, instance, setOf(stream))) {
                    if (Thread.currentThread().isInterrupted) return
                    if (entry.stamp.modified.toMillis() > cutoff) continue
                    if (entry.sealed) DiagnosticEviction.remove(entry)
                    else if (entry.active && entry.stamp.size > 0 && entry.path == own && file.isStarted) file.rollover()
                }
            } catch (_: NoSuchFileException) {
                // This writer already rotated the path.
            } catch (e: Exception) {
                log.warn("log_retention_failed role={} stream={} error={}", role, stream, e.javaClass.simpleName)
            }
        }
    }

    override fun stop(callback: Runnable) {
        if (slots != null && waitingForSlot) slots.stopReporter { stopActive(callback) } else stopActive(callback)
    }

    private fun stopActive(callback: Runnable) {
        waitingForSlot = false
        cleanup?.shutdownNow()
        cleanup = null
        recovery?.shutdownNow()
        recovery = null
        val run = active
        if (run == null) {
            slots?.finish(false)
            callback.run()
            return
        }
        active = null
        run.draining.countDown()
        val deadline = System.nanoTime() + run.timeout.toNanos()
        // Independent writers can seal their files while billing waits for a stalled NFS write.
        for (stream in streams) {
            Thread.ofVirtual().name("log-report-seal-$stream").start { flushAppender(run, stream, deadline) }
        }
        Thread.ofVirtual().name("log-report-finalize").start {
            var acknowledged = false
            try {
                acknowledged = run.finished.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                if (!acknowledged) {
                    log.warn("log_report_stop_deadline role={} unfinishedStreams={} timeout={}", run.role, run.finished.count, run.timeout)
                }
            } finally {
                run.workers.forEach(Thread::interrupt)
                try {
                    run.transport.close()
                    slots?.finish(acknowledged && run.sealed.count == 0L)
                } finally { callback.run() }
            }
        }
    }

    private fun flushAppender(run: Run, stream: String, deadline: Long) {
        try {
            val remaining = TimeUnit.NANOSECONDS.toMillis((deadline - System.nanoTime()).coerceAtLeast(0))
            val flushed = if (stream == "billing") run.billing?.stop(Duration.ofMillis(remaining)) != false
                else flushAsync(run.async[stream], remaining, deadline)
            if (flushed) run.sealed.countDown()
            else log.warn("log_report_flush_incomplete role={} stream={}", role, stream)
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            log.warn("log_report_flush_failed role={} stream={} error={}", role, stream, e.javaClass.simpleName)
        }
    }

    private fun flushAsync(queue: AsyncAppender?, remainingMillis: Long, deadline: Long): Boolean {
        if (queue == null) return true
        queue.maxFlushTime = logbackTimeout(remainingMillis)
        queue.stop()
        // A concurrent Logback stop marks the queue stopped before its worker finishes. Logback detaches
        // the children only after their file close and rolling policy stop have both returned.
        while (queue.iteratorForAppenders().hasNext()) {
            val left = deadline - System.nanoTime()
            if (left <= 0) return false
            TimeUnit.NANOSECONDS.sleep(minOf(left, TimeUnit.MILLISECONDS.toNanos(10)))
        }
        return true
    }

    // AsyncAppender passes this directly to Thread.join(), where zero would wait forever.
    private fun logbackTimeout(millis: Long) = millis.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()

    private fun billingFile() = logging?.getLogger("org.zooway.events.billing")?.getAppender("BILLING_FILE") as? BillingFileAppender

    private fun asyncAppender(stream: String): AsyncAppender? {
        return logging?.getLogger("org.zooway.events.$stream")?.getAppender(stream.uppercase()) as? AsyncAppender
    }
}
