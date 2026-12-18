package org.zooway.control.directory.store

import org.zooway.control.directory.DirectorySource
import java.sql.ResultSet
import org.springframework.jdbc.core.RowMapper
import tools.jackson.databind.json.JsonMapper

internal object DirectorySourceRow : RowMapper<DirectorySource> {
    private val json = JsonMapper.shared()

    override fun mapRow(rs: ResultSet, rowNum: Int) = DirectorySource(
        rs.getString("id"), rs.getString("kind"), rs.getString("identity_provider_id"),
        rs.getBoolean("authoritative_for_disable"), rs.getBoolean("enabled"), rs.getLong("config_version"),
        rs.getString("secret_env"), json.readTree(rs.getString("config")), rs.getBigDecimal("max_disable_ratio").stripTrailingZeros(),
        rs.getInt("max_disable_min_count"), rs.getTimestamp("provider_version").toInstant(), rs.getString("name"),
        rs.getInt("schedule_interval_minutes"), (rs.getArray("observed_grants").array as Array<*>).filterIsInstance<String>().toSet(),
    )
}
