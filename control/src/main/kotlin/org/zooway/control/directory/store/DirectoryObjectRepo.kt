package org.zooway.control.directory.store

import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper

@Repository
internal class DirectoryObjectRepo(private val db: JdbcTemplate, private val json: ObjectMapper) {
    fun clearRetiredScopes(source: String, scopes: List<String>) {
        if (scopes.isEmpty()) return
        // Present workers already have their new scope. A retained pending worker has no new attested scope.
        db.update("""UPDATE directory_sync_object SET scope_id='default',payload=jsonb_set(payload,'{scope}','"default"'),
            last_update_time=clock_timestamp() WHERE source_id=? AND object_type='user' AND NOT deleted
            AND scope_id=ANY(?::text[])""",source,scopes.toTypedArray())
    }

    fun save(source: String, type: String, external: String, scope: String, id: UUID, payload: Any): Boolean =
        db.update("""INSERT INTO directory_sync_object(source_id,object_type,external_id,scope_id,local_id,payload)
            VALUES(?,?,?,?,?,?::jsonb) ON CONFLICT(source_id,object_type,external_id) DO UPDATE SET
            scope_id=excluded.scope_id,payload=excluded.payload,deleted=false,last_update_time=clock_timestamp()
            WHERE directory_sync_object.local_id=excluded.local_id AND (directory_sync_object.deleted OR
            (directory_sync_object.scope_id,directory_sync_object.payload) IS DISTINCT FROM (excluded.scope_id,excluded.payload))""",
            source, type, external, scope, id, json.writeValueAsString(payload)) != 0

    fun retire(source: String, type: String, external: String) {
        db.update("""UPDATE directory_sync_object SET deleted=true,last_update_time=clock_timestamp()
            WHERE source_id=? AND object_type=? AND external_id=? AND NOT deleted""", source, type, external)
    }
}
