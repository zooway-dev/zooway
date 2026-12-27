package org.zooway.control.maintenance

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import com.zaxxer.hikari.metrics.IMetricsTracker
import com.zaxxer.hikari.metrics.MetricsTrackerFactory
import org.zooway.common.metrics.ControlPoolMetrics
import org.zooway.control.billing.wallet.WalletReserveGate
import org.zooway.control.config.bootstrap.ControlDatabaseSettings
import org.zooway.control.config.bootstrap.ReadReplicaSettings
import javax.sql.DataSource
import org.flywaydb.core.Flyway
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate

internal fun migrateControlDatabase(source: DataSource) {
    // Hold the PostgreSQL advisory lock on the same session that adds the history table's audit fields.
    // Keep V1, the current schema and factory rows atomic. A failed new install must not
    // look like an existing v0.0.2 database on the next start.
    Flyway.configure().dataSource(source).group(true)
        .configuration(mapOf("flyway.postgresql.transactional.lock" to "false"))
        .locations("classpath:db/postgresql").callbacks(FactoryCatalogManager()).load().migrate()
}

@Configuration(proxyBeanMethods = false)
internal class ControlDatabaseConfiguration {
    @Bean(destroyMethod = "close")
    fun controlDataSource(settings: ControlDatabaseSettings): HikariDataSource {
        val config = HikariConfig().apply {
            jdbcUrl = settings.jdbcUrl
            username = settings.dbUser
            password = settings.dbPassword
            poolName = "control-accounts"
            addDataSourceProperty("reWriteBatchedInserts", "true")
            isRegisterMbeans = true
            metricsTrackerFactory = MetricsTrackerFactory { _, _ ->
                object : IMetricsTracker {
                    override fun recordConnectionAcquiredNanos(elapsedAcquiredNanos: Long) =
                        ControlPoolMetrics.mainConnectionAcquired(elapsedAcquiredNanos)
                }
            }
            maximumPoolSize = settings.maxPoolSize
        }
        val source = HikariDataSource(config)
        try {
            migrateControlDatabase(source)
            return source
        } catch (error: Exception) {
            source.close()
            throw error
        }
    }

    @Bean(destroyMethod = "close") @Primary
    fun controlWriteDataSource(main: HikariDataSource, settings: ControlDatabaseSettings, gate: WalletReserveGate): ControlWriteDataSource {
        val lockMs = settings.walletReserveLockTimeout.toMillis()
        require(lockMs in 1..Int.MAX_VALUE.toLong()) { "Invalid wallet reserve lock timeout" }
        val wallet = HikariDataSource(HikariConfig().apply {
            jdbcUrl = main.jdbcUrl
            username = main.username
            password = main.password
            dataSourceProperties = main.dataSourceProperties
            poolName = "control-wallet-reserve"
            isRegisterMbeans = true
            maximumPoolSize = settings.walletReserveMaxConcurrent
            minimumIdle = 1
            connectionTimeout = 1000
            connectionInitSql = "SET lock_timeout = $lockMs"
            addDataSourceProperty("ApplicationName", poolName)
        })
        return ControlWriteDataSource(gate, main, wallet)
    }

    @Bean fun controlJdbc(source: ControlWriteDataSource) = JdbcTemplate(source)
    @Bean fun controlNamedJdbc(controlJdbc: JdbcTemplate) = NamedParameterJdbcTemplate(controlJdbc)
    @Bean fun controlTransactionManager(source: ControlWriteDataSource) = JdbcTransactionManager(source)
    @Bean fun controlTransactions(manager: JdbcTransactionManager) = TransactionTemplate(manager)

    @Bean(destroyMethod = "close")
    fun reportingDatabase(main: JdbcTemplate, manager: JdbcTransactionManager,
                          primary: ControlDatabaseSettings, replica: ReadReplicaSettings): ReportingDatabase {
        if (replica.jdbcUrl.isBlank()) return ReportingDatabase(main, manager, replica.statementTimeout)
        val timeoutMs = replica.statementTimeout.toMillis()
        require(timeoutMs in 1..Int.MAX_VALUE.toLong()) { "Invalid reporting statement timeout" }
        val pool = HikariDataSource(HikariConfig().apply {
            jdbcUrl = replica.jdbcUrl
            username = replica.dbUser ?: primary.dbUser
            password = replica.dbPassword ?: primary.dbPassword
            poolName = "control-reporting"
            addDataSourceProperty("reWriteBatchedInserts", "true")
            isRegisterMbeans = true
            isReadOnly = true
            maximumPoolSize = replica.maxPoolSize
            minimumIdle = 0
            require(replica.connectionTimeout.toMillis() >= 250) { "Reporting connection timeout must be at least 250 ms" }
            connectionTimeout = replica.connectionTimeout.toMillis()
            initializationFailTimeout = -1
            connectionInitSql = "SET statement_timeout = $timeoutMs"
        })
        return ReportingDatabase(JdbcTemplate(pool), JdbcTransactionManager(pool), replica.statementTimeout, pool)
    }
}
