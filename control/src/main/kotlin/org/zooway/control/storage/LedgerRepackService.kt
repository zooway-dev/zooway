package org.zooway.control.storage

import org.zooway.common.i18n.uiText
import org.zooway.common.id.UuidV7
import org.zooway.control.http.ControlProblem
import org.zooway.control.billing.ledger.ledgerLeafNames
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Service
internal class LedgerRepackService(
    private val jobs: RepackRepo,
    private val query: RepackQuery,
    private val manager: RepackManager,
    private val ledger: LedgerStorageManager,
    private val weeks: LedgerStorageQuery,
    private val client: RepackClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val worker = Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("ledger-repack").factory())
    // A submit and the scheduled restart recovery may wake this same JVM at the same time.
    // The flag only coalesces local wakeups. PG serializes the actual external commands across replicas.
    private val awake = AtomicBoolean()
    private val stopping = AtomicBoolean()

    fun preflight() = probe() + mapOf("activeJobId" to query.activeJobId())
    fun job(id: UUID) = jobs.job(id)
    fun acknowledgeStopped(id: UUID, confirmed: Boolean) = manager.acknowledgeStopped(id, confirmed)

    internal fun probe(): Map<String, Any> {
        val extension = query.extension()
        val cli = client.cliVersion()
        val reason = when {
            extension.isEmpty() -> uiText("repack.extension")
            cli.isEmpty() -> uiText("repack.executable")
            extension != cli -> uiText("repack.version")
            !client.supportedConnection() -> uiText("repack.manual")
            else -> ""
        }
        val disk = availableDisk()
        return mapOf("repackSupported" to reason.isEmpty(),"reason" to reason,"extensionVersion" to extension,
            "cliVersion" to cli,"availableDiskBytes" to disk,"diskProbeStatus" to if (disk<0) "unavailable" else "available",
            "manualCommand" to "pg_repack --table='<schema>.<weekly_leaf>' --no-order --no-kill-backend --wait-timeout=5 --no-superuser-check --no-password")
    }

    private fun availableDisk(): Long = runCatching {
        val directory = client.localDirectory(query.postmasterPid()) ?: return -1L
        client.availableDisk(directory, query.tablespaces())
    }.getOrDefault(-1L)

    fun submit(week: LocalDate, acknowledgeExtraDisk: Boolean, operatorId: UUID): Map<String,Any> {
        ledgerLeafNames(week)
        // During a leaf swap, even sizing that relation can wait behind an exclusive lock.
        // The unique index below still arbitrates simultaneous submits to an empty slot.
        if (query.busy())
            storageConflict("REPACK_BUSY",uiText("repack.busy"))
        val capabilities = probe()
        val id = UuidV7.create()
        val result = ledger.onCompletedOnlineWeek(week) {
            checkPrerequisites(week,capabilities,acknowledgeExtraDisk)
            val inserted = jobs.enqueue(id, week, operatorId, acknowledgeExtraDisk)
            if (inserted!=1) storageConflict("REPACK_BUSY",uiText("repack.busy"))
            job(id)
        }
        wake()
        return result
    }

    private fun checkPrerequisites(week: LocalDate, capabilities: Map<String,Any>, acknowledge: Boolean) {
        val inventory = weeks.inventory(week).single()
        val leaves = inventory.getValue("leaves") as List<*>
        if (leaves.any { (it as Map<*,*>)["attached"] != true })
            storageConflict("LEDGER_REPACK_WEEK_INELIGIBLE",uiText("repack.online"))
        val required = inventory.getValue("requiredExtraBytes") as Long
        if (capabilities["repackSupported"]!=true) {
            val error = ControlProblem(HttpStatus.CONFLICT,"REPACK_UNSUPPORTED","repackSupported",capabilities.getValue("reason").toString())
            error.body.setProperty("manualCommands", leaves.map { (it as Map<*,*>)["manualCommand"] })
            error.body.setProperty("requiredExtraBytes", required)
            throw error
        }
        requireRepackSpace(capabilities.getValue("availableDiskBytes") as Long,required,acknowledge)
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    fun wake() {
        if (stopping.get() || !awake.compareAndSet(false,true)) return
        try {
            worker.execute {
                try { dispatch() }
                catch (e: Exception) { if (!stopping.get()) log.warn("Ledger repack worker will check the durable job again ({})", e.javaClass.simpleName) }
                finally { awake.set(false) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) { awake.set(false) }
    }

    @PreDestroy fun stop() {
        stopping.set(true)
        worker.shutdownNow()
        worker.awaitTermination(8,TimeUnit.SECONDS)
    }

    private fun dispatch() {
        if (query.candidate() == null) return
        jobs.withCoordinator { connected ->
            if (stopping.get()) return@withCoordinator
            val work = query.candidate() ?: return@withCoordinator
            if (work.status == "running") {
                // The old DB session ended, but its OS child might still be alive. Never restart that command.
                jobs.interrupt(work.id)
                return@withCoordinator
            }
            execute(work, connected)
        }
    }

    private fun execute(work: RepackWork, connected: () -> Boolean) {
        val tables = ledgerLeafNames(work.week).map { mutableMapOf<String,Any>("table" to it,"status" to "queued",
            "beforeBytes" to -1L, "afterBytes" to -1L) }
        jobs.start(work.id, tables)
        try {
            val capabilities = probe()
            ledger.onCompletedOnlineWeek(work.week) { checkPrerequisites(work.week, capabilities,work.acknowledge); emptyMap() }
        } catch (e: ControlProblem) {
            for (table in tables) table.putAll(mapOf("status" to "failed","detail" to e.reason.orEmpty()))
            jobs.save(work.id,tables,"failed")
            return
        }
        for (table in tables) {
            if (stopping.get() || !connected()) return
            table["startedAt"]=Instant.now().toString()
            table["status"]="running"
            jobs.save(work.id,tables,"running")
            repackLeaf(work.id,table,connected)
            table["finishedAt"]=Instant.now().toString()
            jobs.save(work.id,tables,"running")
        }
        val statuses = tables.map { it["status"] }
        val status = if ("failed" in statuses) "failed" else if ("skipped_lock_timeout" in statuses) "skipped_lock_timeout" else "completed"
        jobs.save(work.id,tables,status)
    }

    private fun repackLeaf(id: UUID, result: MutableMap<String,Any>, connected: () -> Boolean) {
        val name = result.getValue("table").toString()
        val before = query.leaf(name)
        result["beforeBytes"] = before.bytes
        val exit = client.repack(before.qualified, id, connected)
        if (exit == null) {
            result["status"] = "failed"
            result["detail"] = uiText("repack.start")
            result["afterBytes"] = before.bytes
            return
        }
        val after = query.leaf(name)
        result["afterBytes"] = after.bytes
        val (status, detail) = when {
            exit.lockTimeout -> "skipped_lock_timeout" to uiText("repack.lock")
            exit.code != 0 -> "failed" to uiText("repack.exit", exit.code)
            before.node == after.node -> "failed" to uiText("repack.switch")
            else -> "completed" to ""
        }
        result["status"] = status
        result["detail"] = detail
        result["exitCode"] = exit.code
    }
}

internal fun requireRepackSpace(available: Long, required: Long, acknowledge: Boolean) {
    if (available >= required || available < 0 && acknowledge) return
    val unknown = available < 0
    val failure = ControlProblem(HttpStatus.CONFLICT, if (unknown) "REPACK_DISK_ACK_REQUIRED" else "REPACK_INSUFFICIENT_DISK",
        if (unknown) "acknowledgeExtraDisk" else "availableDiskBytes",
        if (unknown) uiText("repack.spaceUnknown") else uiText("repack.space"))
    failure.body.setProperty("requiredExtraBytes",required)
    failure.body.setProperty("availableDiskBytes",available)
    failure.body.setProperty("shortfallBytes",if (unknown) -1L else required-available)
    throw failure
}
