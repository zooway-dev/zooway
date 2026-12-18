package org.zooway.control.batch

import org.zooway.control.http.conflict
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class BatchFileRepo(private val db: JdbcTemplate) {
    /** The header and all pages commit together. Replaying identical bytes needs no second row import. */
    fun register(endpoint: String, file: String, provider: String, model: String, digest: String, count: Long): Boolean {
        val added = db.update("""INSERT INTO batch_file(endpoint_id,file_id,sha256,provider_id,outbound_model,row_count)
            VALUES (?,?,?,?,?,?) ON CONFLICT DO NOTHING""", endpoint, file, digest, provider, model, count.toInt())
        if (added != 0) return true
        val same = db.queryForObject("""SELECT EXISTS(SELECT FROM batch_file WHERE endpoint_id=? AND file_id=?
            AND sha256=? AND provider_id=? AND outbound_model=? AND row_count=? AND NOT deleted)""",
            Boolean::class.java, endpoint, file, digest, provider, model, count)
        if (same != true) conflict("Supplier file ID already has different immutable bytes")
        return false
    }

    fun insertRows(page: List<Array<Any>>) {
        db.batchUpdate("INSERT INTO batch_file_row(endpoint_id,file_id,custom_hash,input_bound,output_bound) VALUES (?,?,?,?,?)", page)
    }
}
