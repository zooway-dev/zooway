package org.zooway.control.batch.manifest

import java.math.BigDecimal
import org.springframework.jdbc.core.JdbcTemplate

// Keep the task (b), its input file (f) and its immutable manifest (k) in one statement.
// Reconciliation after a file is retired must still match the original row count and custom IDs.
internal const val BATCH_HISTORY_JOIN = "JOIN batch_file k ON k.endpoint_id=b.endpoint_id AND k.file_id=f.upstream_id"
internal const val BATCH_HISTORY_LINE = """SELECT FROM batch_file_row r
    WHERE r.endpoint_id=? AND r.file_id=? AND r.custom_hash=i.custom_hash"""

// New jobs use live files only. Quote, week registration and individual holds select identical rows.
internal const val BATCH_INPUT_JOIN = "JOIN batch_file k ON k.endpoint_id=f.endpoint_id AND k.file_id=f.upstream_id AND NOT k.deleted"
internal const val BATCH_HOLD_ROWS = "FROM batch_file_row WHERE endpoint_id=? AND file_id=? AND NOT deleted"

internal fun JdbcTemplate.batchFileTotals(endpoint: String, file: String, limit: Long, window: Long,
                                          inputPrice: BigDecimal, outputPrice: BigDecimal) =
    queryForMap("""SELECT min(custom_hash) FILTER(WHERE output_bound=0 OR output_bound>? OR input_bound>?) AS unsafe,
        sum(least(input_bound,?)*? + output_bound*?) AS total $BATCH_HOLD_ROWS""",
        limit, window, window, inputPrice, outputPrice, endpoint, file)

internal fun JdbcTemplate.batchFileTokenBound(endpoint: String, file: String): Long? =
    queryForList("""SELECT sum(r.input_bound::numeric+r.output_bound) FROM batch_file f
        JOIN batch_file_row r ON r.endpoint_id=f.endpoint_id AND r.file_id=f.file_id AND NOT r.deleted
        WHERE f.endpoint_id=? AND f.file_id=? AND NOT f.deleted GROUP BY f.row_count
        HAVING count(*)=f.row_count AND min(r.output_bound)>0 AND min(r.input_bound)>=0""",
        BigDecimal::class.java, endpoint, file).singleOrNull()?.longValueExact()
