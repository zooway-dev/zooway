package org.zooway.control.maintenance

import org.zooway.control.config.BillingBufferSettings
import org.zooway.control.config.DeploymentTime
import org.zooway.control.config.BillingEvidenceRetention
import org.zooway.control.config.InferenceRetention
import org.zooway.control.customerrate.retainKeyActivity
import org.zooway.control.maintenance.partition.DailyPartitions
import org.zooway.control.observability.nodes.NODE_SAMPLE_RETENTION
import org.zooway.control.providerconcurrency.PROVIDER_GRANT_TTL_MS
import org.zooway.control.slots.markSlotArchivesForPurge
import jakarta.annotation.PostConstruct
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset.UTC
import java.time.format.DateTimeFormatter

@Component
internal class PartitionMaintenance(private val db: JdbcTemplate, private val tx: TransactionTemplate,
                                    private val history: InferenceRetention,
                                    private val evidenceRetention: BillingEvidenceRetention = BillingEvidenceRetention(Duration.ofDays(3)),
                                    private val buffers: BillingBufferSettings = BillingBufferSettings(org.springframework.core.env.StandardEnvironment())) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val monthTx = TransactionTemplate(requireNotNull(tx.transactionManager), tx).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val monthSuffix = DateTimeFormatter.ofPattern("uuuuMM")

    @PostConstruct fun prepare() = runAt(db.databaseNow(), startup = true)

    @Scheduled(cron = "0 17 * * * *")
    fun scheduled() = runAt(db.databaseNow(), startup = false)

    internal fun runAt(now: Instant, startup: Boolean) {
        val local = now.atZone(DeploymentTime.zone)
        val today = local.toLocalDate()
        fun run(family: String, work: () -> Unit) {
            if (startup) return work()
            try {
                work()
            } catch (failure: Exception) {
                log.error("partition_maintenance_failed family={} date={}", family, today, failure)
            }
        }
        run("ledger weeks") { prepareLedgerPartitions(db, tx, now.atZone(UTC).toLocalDate()) }
        run("monthly history") { auditMonths(now.atZone(UTC).toLocalDate()) }
        run("billing outbox") { outbox(now.atZone(UTC).toLocalDate()) }
        run("slot archives") { expireSlotArchives(now) }
        run("provider grants") { providerGrants(now) }
        run("traces") { traces(today) }
        run("inference") { inference(now) }
        run("archives") { archives(now) }
        run("billing evidence") { evidence(now.atZone(UTC).toLocalDate()) }
        if (startup || local.hour in 0..1) {
            run("customer rates") { customerRates(today) }
            run("request history") { requests(now.atZone(UTC).toLocalDate(), now) }
        }
        if (startup || local.hour in 2..3) {
            run("node samples") { nodes(today) }
            run("account partitions") { accounts(now, dropExpired = !startup) }
        }
    }

    internal fun auditMonths(today: LocalDate) {
        val first = today.withDayOfMonth(1)
        fun prepare(parent: String) = monthDdl(parent, first, "prepare") {
            db.prepareHistoryMonths(parent, first)
        }
        prepare("operator_audit")
        val parent = "directory_sync_run"
        if (!prepare(parent)) return
        // Only detailed runs expire. Keep the current UTC month and its eleven predecessors.
        val prefix = "${parent}_m_"
        val oldest = first.minusMonths(11).format(monthSuffix)
        val children = db.historyMonths(parent)
        for (child in children) {
            val month = child.removePrefix(prefix)
            if (!child.startsWith(prefix) || month.length != 6 || month.any { it !in '0'..'9' } || month >= oldest) continue
            monthDdl(parent, first, child) {
                // Match prepare_history_month's parent OID. A second Control may already have retired this child.
                db.lockHistoryParent(parent)
                if (db.attachedMonth(parent, child)) db.dropHistoryMonth(child)
            }
        }
    }

    private fun monthDdl(parent: String, first: LocalDate, target: String, work: () -> Unit): Boolean {
        try {
            // CREATE and DROP both need the parent DDL lock. Commit each phase before waiting on the next child.
            monthTx.executeWithoutResult {
                db.limitPartitionLockWait()
                work()
            }
            return true
        } catch (failure: DataAccessException) {
            if ((failure.mostSpecificCause as? SQLException)?.sqlState != "55P03") throw failure
            if (!db.attachedMonth(parent, "${parent}_m_${first.format(monthSuffix)}")) throw failure
            log.warn("partition_maintenance_deferred parent={} target={} sqlState=55P03", parent, target)
            return false
        }
    }

    internal fun outbox(today: LocalDate) {
        DailyPartitions.MQ_OUTBOX.maintain(db, tx, today.minusDays(buffers.outboxDays - 1L), today, prepareThrough = today.plusDays(3)) { child ->
            // Serialize the final count with concurrent acknowledgements and late fallback inserts into this day.
            db.lockOutboxDay(child)
            val pending = db.unsentOutboxRows(child)
            log.warn("billing_mq_partition_expired partition={} unsent={}", child, pending)
        }
    }

    internal fun expireSlotArchives(now: Instant) {
        // The role worker holding the mount removes the files before it acknowledges deletion in PostgreSQL.
        db.markSlotArchivesForPurge(Timestamp.from(now.minus(Duration.ofDays(buffers.slotDays.toLong()))))
    }

    internal fun providerGrants(now: Instant) {
        val zone = DeploymentTime.zone
        val oldest = now.minus(Duration.ofDays(1)).minusMillis(PROVIDER_GRANT_TTL_MS).atZone(zone).toLocalDate()
        DailyPartitions.PROVIDER_GRANTS.maintain(db, tx, oldest, now.atZone(zone).toLocalDate())
    }

    internal fun traces(today: LocalDate) {
        val zone = DeploymentTime.zone
        val oldest = today.minusDays(29).atStartOfDay(zone).withZoneSameInstant(UTC).toLocalDate()
        fun lastUtcDay(day: LocalDate) = day.plusDays(1).atStartOfDay(zone).minusNanos(1).withZoneSameInstant(UTC).toLocalDate()
        DailyPartitions.TRACES.maintain(db, tx, oldest, lastUtcDay(today), prepareThrough = lastUtcDay(today.plusDays(3)))
    }

    internal fun requests(utcToday: LocalDate, now: Instant = utcToday.atStartOfDay(UTC).toInstant()) {
        val oldest = utcToday.atStartOfDay(UTC).minus(history.requestHistoryRetention).toLocalDate()
        val preserve: ((String) -> Unit)? = if (history.requestHistoryRetention >= Duration.ofDays(30)) null else { child ->
            retainKeyActivity(db, child, DeploymentTime.startOfDay(now, 2).epochSecond / 10)
        }
        DailyPartitions.REQUESTS.maintain(db, tx, oldest, utcToday, prepareThrough = utcToday.plusDays(3), beforeDrop = preserve)
    }

    internal fun evidence(utcToday: LocalDate) = DailyPartitions.EVIDENCE.maintain(db, tx,
        evidenceRetention.oldestDay(utcToday), utcToday, prepareThrough = utcToday.plusDays(3))

    internal fun inference(now: Instant) {
        val zone = DeploymentTime.zone
        val today = now.atZone(zone).toLocalDate()
        DailyPartitions.INFERENCE.maintain(db, tx, now.minus(history.retention).atZone(zone).toLocalDate(), today,
            prepareThrough = today.plusDays(3))
    }

    internal fun archives(now: Instant) {
        val zone = DeploymentTime.zone
        DailyPartitions.ARCHIVES.maintain(db, tx, now.minus(history.retention).atZone(zone).toLocalDate(),
            now.atZone(zone).toLocalDate(), togetherWith = DailyPartitions.ARCHIVE_PIECES)
    }

    internal fun nodes(today: LocalDate) = DailyPartitions.NODES.maintain(db, tx,
        today.atStartOfDay(DeploymentTime.zone).minus(NODE_SAMPLE_RETENTION).toLocalDate(), today)

    internal fun customerRates(today: LocalDate) = DailyPartitions.CUSTOMER_RATES.maintain(db, tx, today.minusDays(2), today, togetherWith = DailyPartitions.RATE_DIRTY)

    internal fun accounts(now: Instant, dropExpired: Boolean = true) {
        val zone = DeploymentTime.zone
        val today = now.atZone(zone).toLocalDate()
        // A code issued just before midnight may expire ten minutes into the next day.
        val oldestCode = now.minus(Duration.ofHours(48)).minusSeconds(600).atZone(zone).toLocalDate()
        DailyPartitions.EMAIL_VERIFICATIONS.maintain(db, tx, oldestCode, today, dropExpired = dropExpired)
        val utcDay = now.atZone(UTC).toLocalDate()
        // State expires in five minutes. Also retire old days on startup after an extended outage.
        DailyPartitions.EXTERNAL_AUTH_STATES.maintain(db, tx, utcDay.minusDays(1), utcDay)
        DailyPartitions.CUSTOMER_LEASES.maintain(db, tx, today.minusDays(1), today, dropExpired = dropExpired)
        val oldestHeartbeat = now.minus(Duration.ofHours(24)).atZone(zone).toLocalDate()
        DailyPartitions.CUSTOMER_NODES.maintain(db, tx, oldestHeartbeat, today, dropExpired = dropExpired)
        DailyPartitions.PROVIDER_NODES.maintain(db, tx, oldestHeartbeat, today, dropExpired = dropExpired)
        DailyPartitions.KEY_TOKENS.maintain(db, tx, today.minusDays(1), today, dropExpired = dropExpired)
    }
}
