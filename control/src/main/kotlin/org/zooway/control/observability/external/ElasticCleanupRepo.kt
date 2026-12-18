package org.zooway.control.observability.external

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class ElasticCleanupRepo(private val db: JdbcTemplate) {
    fun tryLock(): Boolean =
        db.queryForObject("SELECT pg_try_advisory_xact_lock(1919247457, 1702063209)", Boolean::class.java) == true
}
