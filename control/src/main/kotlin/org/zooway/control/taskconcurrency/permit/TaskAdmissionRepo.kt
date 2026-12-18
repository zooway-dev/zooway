package org.zooway.control.taskconcurrency.permit

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.store.taskKeyBelongsToTeam
import org.zooway.control.customerconcurrency.store.issueTaskLeases
import org.zooway.control.customerconcurrency.store.lockTaskLimits
import org.zooway.control.customerconcurrency.store.taskLimitUsage
import org.zooway.control.http.missing
import org.zooway.control.providerconcurrency.lockTaskPool
import org.zooway.control.taskconcurrency.TaskConcurrencyDenied
import org.zooway.control.taskconcurrency.providerUnallocated
import org.zooway.control.tasks.store.bindTaskPermit
import org.zooway.control.tasks.store.lockTaskPermitOwner
import java.util.UUID
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.web.server.ResponseStatusException

/** Called in the READ COMMITTED transaction that prepares this job for submission to its provider. */
internal fun acquireTaskConcurrency(db: JdbcTemplate, requestId: UUID, teamId: UUID, keyId: UUID, publicModel: String, endpointId: String) {
    // A replay and a terminal observer on different Control replicas must agree on this particular job's ownership.
    val owner = db.lockTaskPermitOwner(requestId) ?: missing()
    if (owner.team != teamId || owner.model != publicModel || owner.endpoint != endpointId || owner.released || (owner.key != null && owner.key != keyId)) {
        throw ResponseStatusException(HttpStatus.CONFLICT, "Task already has a different or closed concurrency admission")
    }
    if (owner.key != null) return
    if (!db.taskKeyBelongsToTeam(keyId, teamId))
        throw ResponseStatusException(HttpStatus.FORBIDDEN, "Unknown model key for this team")

    val now = db.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())*1000)::bigint", Long::class.java)!!
    val customer = acquireCustomer(db, teamId, keyId, publicModel, endpointId, now)
    val provider = acquireProvider(db, endpointId, now)
    db.bindTaskPermit(requestId, keyId, customer, provider)
}

private fun acquireCustomer(db: JdbcTemplate, team: UUID, key: UUID, model: String, endpoint: String, now: Long): UUID? {
    val rules = db.lockTaskLimits(team, key, model, endpoint)
    if (rules.isEmpty()) return null
    val used = db.taskLimitUsage(rules, now)
    val full = rules.filter { (used[it.id] ?: 0L) >= it.limit }
    if (full.isNotEmpty()) throw TaskConcurrencyDenied(if (full.any { it.scope != "endpoint" }) "CUSTOMER_REQUEST" else "CUSTOMER_ENDPOINT")

    val operation = UuidV7.create()
    db.issueTaskLeases(operation, rules, now)
    return operation
}

private fun acquireProvider(db: JdbcTemplate, endpoint: String, now: Long): String? {
    val resource = db.lockTaskPool(endpoint, now) ?: return null
    if (db.providerUnallocated(resource.first, resource.second, now) < 1) throw TaskConcurrencyDenied("PROVIDER")
    return resource.first
}
