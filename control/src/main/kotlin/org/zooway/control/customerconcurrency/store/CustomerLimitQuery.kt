package org.zooway.control.customerconcurrency.store

import org.zooway.common.concurrency.CustomerConcurrencyLimit
import java.sql.ResultSet
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate

internal const val RULE_FIELDS = "rule_id,revision,scope,team_id,target,max_concurrent,preallocate_percent,batch_size"

internal fun readCustomerRule(row: ResultSet) = CustomerConcurrencyLimit(
    row.getObject("rule_id", UUID::class.java), row.getLong("revision"), row.getString("scope"),
    row.getObject("team_id", UUID::class.java), row.getString("target").ifEmpty { null },
    row.getInt("max_concurrent"), row.getInt("preallocate_percent"), row.getInt("batch_size"),
)

internal fun JdbcTemplate.customerConcurrencyLimits(): List<CustomerConcurrencyLimit> =
    query("SELECT $RULE_FIELDS FROM customer_concurrency_limit WHERE NOT deleted ORDER BY rule_id") { row, _ -> readCustomerRule(row) }

internal fun JdbcTemplate.limitTeamExists(team: UUID) =
    queryForObject("SELECT EXISTS(SELECT 1 FROM account_team WHERE id=? AND NOT deleted)", Boolean::class.java, team) == true

internal fun JdbcTemplate.limitKeyExists(key: UUID, team: UUID) =
    queryForObject("SELECT EXISTS(SELECT 1 FROM account_api_key WHERE id=? AND team_id=? AND NOT playground AND NOT deleted)",
        Boolean::class.java, key, team) == true

internal fun JdbcTemplate.limitModelExists(model: String, team: UUID) =
    queryForObject("""SELECT EXISTS(SELECT 1 FROM catalog_publication WHERE public_model=? AND NOT deleted
        UNION ALL SELECT 1 FROM account_team WHERE id=? AND ?=ANY(granted_models) AND NOT deleted)""",
        Boolean::class.java, model, team, model) == true

internal fun JdbcTemplate.limitEndpointExists(endpoint: String) =
    queryForObject("SELECT EXISTS(SELECT 1 FROM catalog_endpoint WHERE id=? AND NOT deleted)", Boolean::class.java, endpoint) == true
