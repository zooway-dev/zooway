package org.zooway.control.maintenance.partition

import org.springframework.jdbc.core.JdbcTemplate
import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.Instant
import org.zooway.control.config.DeploymentTime
import java.time.format.DateTimeFormatter

internal enum class DailyPartitions(val parent: String, private val prefix: String) {
    TRACES("report_trace_event", "report_trace_d_"),
    NODES("runtime_node_sample", "runtime_node_d_"),
    MQ_OUTBOX("billing_mq_outbox", "billing_mq_outbox_d_"),
    EVIDENCE("billing_evidence", "billing_evidence_d_"),
    REQUESTS("report_model_request", "report_request_d_"),
    CUSTOMER_RATES("customer_rate_epoch", "customer_rate_d_"),
    RATE_DIRTY("customer_rate_dirty_bucket", "customer_rate_dirty_d_"),
    EMAIL_VERIFICATIONS("account_email_verification", "account_email_verification_d_"),
    EXTERNAL_AUTH_STATES("external_auth_state", "external_auth_state_d_"),
    CUSTOMER_NODES("customer_rate_node", "customer_node_d_"),
    PROVIDER_NODES("provider_concurrency_pod", "provider_node_d_"),
    KEY_TOKENS("customer_rate_token_window", "customer_rate_token_window_d_"),
    CUSTOMER_LEASES("customer_concurrency_lease", "customer_lease_d_"),
    PROVIDER_GRANTS("provider_concurrency_grant", "provider_grant_d_"),
    INFERENCE("report_inference_piece", "report_inference_d_"),
    ARCHIVES("report_archive", "report_archive_d_"),
    ARCHIVE_PIECES("report_archive_piece", "report_archive_piece_d_");

    fun maintain(db: JdbcTemplate, tx: TransactionTemplate, oldest: LocalDate, today: LocalDate, togetherWith: DailyPartitions? = null,
                 dropExpired: Boolean = true, prepareThrough: LocalDate = today.plusDays(2), beforeDrop: ((String) -> Unit)? = null) {
        val parents = listOfNotNull(this, togetherWith)
        try {
            val expired = parents.flatMap { it.prepare(db, tx, oldest, prepareThrough) }
            if (!dropExpired || expired.isEmpty()) return
            if (beforeDrop != null) {
                for (name in expired) retireWithSnapshot(db, tx, name, beforeDrop)
                return
            }
            // Prepare future days first. Remove archive manifests and bytes in one commit, even if a reader holds either day.
            tx.executeWithoutResult {
                parents.forEach { it.lockParentMaintenance(db) }
                for (name in expired) db.dropExpiredDay(name)
            }
        } catch (failure: DataAccessException) {
            if ((failure.mostSpecificCause as? SQLException)?.sqlState != "55P03") throw failure
            for (member in parents) {
                val current = member.prefix + today.format(DateTimeFormatter.BASIC_ISO_DATE)
                if (!db.attachedDay(member.parent, current)) throw failure
            }
            LoggerFactory.getLogger(DailyPartitions::class.java).warn("partition_maintenance_deferred parent={} day={}", parent, today)
        }
    }

    private fun retireWithSnapshot(db: JdbcTemplate, tx: TransactionTemplate, name: String, beforeDrop: (String) -> Unit) {
        // Preparing the next partition's Key history after this DROP would hold the parent's
        // ACCESS EXCLUSIVE lock through that next scan. Commit each independent day immediately.
        tx.executeWithoutResult {
            lockParentMaintenance(db)
            if (!db.hasDayTable(name)) return@executeWithoutResult
            beforeDrop(name)
            db.dropSnapshotDay(name)
        }
    }

    private fun prepare(db: JdbcTemplate, tx: TransactionTemplate, oldest: LocalDate, newest: LocalDate): List<String> =
        tx.execute {
            lockParentMaintenance(db)
            if (this !in setOf(REQUESTS, MQ_OUTBOX, EVIDENCE, TRACES, EMAIL_VERIFICATIONS, EXTERNAL_AUTH_STATES, CUSTOMER_NODES, PROVIDER_NODES, KEY_TOKENS))
                return@execute prepareLocalDays(db, oldest, newest)
            val attached = db.attachedDays(parent)
            var day = oldest
            while (day <= newest) {
                val name = prefix + day.format(DateTimeFormatter.BASIC_ISO_DATE)
                if (name !in attached) db.createDayTable(name, parent, bound(day), bound(day.plusDays(1)))
                day = day.plusDays(1)
            }
            attached.filter { isExpired(it, oldest) }
        }.orEmpty()

    // Existing UTC partitions, or a deployment changing zone, can straddle local midnight.
    // Keep their contents in place. Fill only gaps and expire a child by its actual upper bound.
    private fun prepareLocalDays(db: JdbcTemplate, oldest: LocalDate, newest: LocalDate): List<String> {
        fun seconds(part: Int): String {
            val field = "split_part(bounds, chr(39), $part)"
            return when (this) {
                CUSTOMER_RATES, RATE_DIRTY -> "$field::bigint*10"
                PROVIDER_GRANTS -> "$field::bigint*60"
                CUSTOMER_LEASES -> "$field::bigint/1000"
                else -> "extract(epoch FROM $field::timestamptz)::bigint"
            }
        }
        val attached = db.localDayBounds(parent, seconds(2), seconds(4))
        val names = attached.mapTo(mutableSetOf()) { it.name }
        val zone = DeploymentTime.zone
        var day = oldest
        while (day <= newest) {
            var cursor = day.atStartOfDay(zone).toEpochSecond()
            val end = day.plusDays(1).atStartOfDay(zone).toEpochSecond()
            for (part in attached) {
                if (part.end <= cursor) continue
                if (part.start >= end) break
                if (part.start > cursor) createSegment(db, day, cursor, part.start, names)
                cursor = maxOf(cursor, part.end)
            }
            if (cursor < end) createSegment(db, day, cursor, end, names)
            day = day.plusDays(1)
        }
        val cutoff = oldest.atStartOfDay(zone).toEpochSecond()
        return attached.filter { it.end <= cutoff && managedName(it.name) }.map { it.name }
    }

    private fun createSegment(db: JdbcTemplate, day: LocalDate, start: Long, end: Long, names: MutableSet<String>) {
        val base = prefix + day.format(DateTimeFormatter.BASIC_ISO_DATE)
        val name = if (names.add(base)) base else "${base}_s$start"
        fun key(seconds: Long) = when (this) {
            CUSTOMER_RATES, RATE_DIRTY -> (seconds / 10).toString()
            PROVIDER_GRANTS -> (seconds / 60).toString()
            CUSTOMER_LEASES -> (seconds * 1000).toString()
            else -> Instant.ofEpochSecond(seconds).toString()
        }
        db.createDayTable(name, parent, key(start), key(end))
    }

    fun managedName(name: String): Boolean {
        val date = name.removePrefix(prefix).substringBefore("_s")
        return name.startsWith(prefix) && date.length == 8 && date.all { it in '0'..'9' } &&
            (name == prefix + date || name.startsWith(prefix + date + "_s") &&
                name.substringAfter("_s").toLongOrNull()?.toString() == name.substringAfter("_s"))
    }

    fun lockParentMaintenance(db: JdbcTemplate) = db.lockDayParent(parent)

    private fun isExpired(name: String, oldest: LocalDate): Boolean {
        if (!name.startsWith(prefix)) return false
        val day = runCatching { LocalDate.parse(name.removePrefix(prefix), DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() ?: return false
        return day < oldest && name == prefix + day.format(DateTimeFormatter.BASIC_ISO_DATE)
    }

    private fun bound(day: LocalDate): String = when (this) {
        REQUESTS -> (day.atStartOfDay(ZoneOffset.UTC).toEpochSecond() / 10).toString()
        MQ_OUTBOX, EVIDENCE, TRACES, EMAIL_VERIFICATIONS, EXTERNAL_AUTH_STATES, CUSTOMER_NODES, PROVIDER_NODES, KEY_TOKENS -> day.toString()
        else -> error("Local days use instant boundaries")
    }
}
