package org.zooway.control.maintenance

import org.zooway.control.http.ControlProblem
import java.sql.SQLException
import java.time.Duration
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.QueryTimeoutException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.CannotCreateTransactionException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionTimedOutException
import org.springframework.transaction.support.TransactionTemplate

/** Report statements and their read-only snapshot use the same configured data source. */
internal class ReportingDatabase(
    val jdbc: JdbcTemplate,
    manager: PlatformTransactionManager,
    statementTimeout: Duration = Duration.ofSeconds(5),
    private val ownedPool: AutoCloseable? = null,
) : AutoCloseable {
    val named = NamedParameterJdbcTemplate(jdbc)
    private val read = TransactionTemplate(manager).apply {
        isReadOnly = true
        isolationLevel = TransactionDefinition.ISOLATION_REPEATABLE_READ
        require(statementTimeout.toMillis() in 1..Int.MAX_VALUE.toLong()) { "Invalid reporting statement timeout" }
        timeout = statementTimeout.toSeconds().toInt() + if (statementTimeout.nano == 0) 0 else 1
    }

    fun <T : Any> snapshot(query: () -> T): T = try {
        requireNotNull(read.execute { query() })
    } catch (failure: RuntimeException) {
        val sqlState = generateSequence<Throwable>(failure) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        if (failure !is CannotCreateTransactionException && failure !is DataAccessResourceFailureException &&
            failure !is QueryTimeoutException && failure !is TransactionTimedOutException &&
            sqlState !in setOf("40001", "57014", "57P01", "57P02", "57P03") && sqlState?.startsWith("08") != true) throw failure
        throw ControlProblem(HttpStatus.SERVICE_UNAVAILABLE, "REPORTING_DATABASE_UNAVAILABLE", "reporting",
            "The report could not be read in time. Retry shortly.", failure)
    }

    override fun close() { ownedPool?.close() }
}
