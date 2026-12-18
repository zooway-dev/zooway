package org.zooway.control.maintenance

import com.zaxxer.hikari.HikariDataSource
import org.zooway.control.billing.wallet.WalletReserveGate
import javax.sql.DataSource
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource

/** Spring binds the outer transaction and every collaborating JdbcTemplate to this same data source. */
internal class ControlWriteDataSource(private val gate: WalletReserveGate, main: DataSource, private val wallet: HikariDataSource) :
    AbstractRoutingDataSource(), AutoCloseable {
    init {
        setDefaultTargetDataSource(main)
        setTargetDataSources(mapOf(true to wallet))
    }

    override fun determineCurrentLookupKey(): Any? = if (gate.onAdmissionThread) true else null
    override fun close() = wallet.close()
}
