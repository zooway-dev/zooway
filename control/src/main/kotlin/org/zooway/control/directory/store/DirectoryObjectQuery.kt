package org.zooway.control.directory.store

import org.zooway.control.accounts.management.directorySourceKey
import org.zooway.control.directory.DirectoryGrantState
import org.zooway.control.directory.DirectoryObject
import org.zooway.control.directory.DirectoryOwnerState
import org.zooway.control.directory.DirectorySource
import org.zooway.control.directory.DirectoryTeamState
import org.zooway.control.directory.directoryFailure
import org.zooway.control.http.badInput
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.ObjectMapper

@Service
internal class DirectoryObjectQuery(private val db: JdbcTemplate, private val json: ObjectMapper) {
    private val columns = "object_type,external_id,local_id,payload,scope_id"
    private val row = RowMapper { r, _ -> DirectoryObject(r.getString(1), r.getString(2), r.getObject(3, UUID::class.java),
        json.readTree(r.getString(4)), r.getString(5)) }

    // Keep the count, selected rows and membership expansion in the same read-only SCIM transaction.
    @Transactional(readOnly = true)
    fun <T> scimView(render: () -> T): T = render()

    fun get(sourceId: String, type: String, id: UUID): DirectoryObject? =
        db.query("SELECT $columns FROM directory_sync_object WHERE source_id=? AND object_type=? AND local_id=? AND NOT deleted",
            row, sourceId, type, id).singleOrNull()

    fun byExternal(sourceId: String, type: String, externalId: String): DirectoryObject? =
        db.query("SELECT $columns FROM directory_sync_object WHERE source_id=? AND object_type=? AND external_id=? AND NOT deleted",
            row, sourceId, type, externalId).singleOrNull()

    fun page(sourceId: String, type: String, start: Int, count: Int, field: String? = null, value: String? = null): Pair<Long,List<DirectoryObject>> {
        if (start < 0 || count < 0) badInput("Invalid directory page range")
        val objectType = when (type) { "user" -> "'user'"; "group" -> "'group'"; else -> badInput("Invalid directory object type") }
        val column = when (field?.lowercase()) {
            null -> null
            "id" -> "local_id"
            "externalid" -> "external_id"
            "username" -> if (type == "user") "lower(payload->>'username')" else badInput("A group has no userName")
            "displayname" -> if (type == "group") "lower(payload->>'name')" else "lower(payload->>'displayName')"
            else -> badInput("Unsupported directory filter")
        }
        val caseInsensitive = field.equals("userName", true) || field.equals("displayName", true)
        val args = mutableListOf<Any>(sourceId)
        val filter = if (column == null) "" else {
            val text = value ?: badInput("Missing directory filter value")
            if (column == "local_id") {
                val uuid = runCatching { UUID.fromString(text) }.getOrNull()
                if (uuid == null || !uuid.toString().equals(text,true)) return 0L to emptyList()
                args += uuid
            } else args += text
            " AND $column=" + if (caseInsensitive) "lower(?)" else "?"
        }
        val from = "FROM directory_sync_object WHERE source_id=? AND object_type=$objectType AND NOT deleted$filter"
        val total = requireNotNull(db.queryForObject("SELECT count(*) $from", Long::class.java, *args.toTypedArray()))
        if (count == 0 || start >= total) return total to emptyList()
        return total to db.query("SELECT $columns $from ORDER BY external_id LIMIT ? OFFSET ?", row, *(args + listOf(count,start)).toTypedArray())
    }

    fun members(sourceId: String, groupExternalId: String): List<DirectoryObject> =
        membersFor(sourceId,setOf(groupExternalId))

    fun membersFor(source: String, groupIds: Set<String>): List<DirectoryObject> =
        if (groupIds.isEmpty()) emptyList() else db.query("""SELECT $columns FROM directory_sync_object WHERE source_id=?
            AND object_type='user' AND NOT deleted AND (payload->'groups') ??| ?::text[] ORDER BY external_id""",
            row,source,groupIds.toTypedArray())

    fun byIds(source: String, type: String, ids: Set<UUID>): List<DirectoryObject> =
        if (ids.isEmpty()) emptyList() else db.query("""SELECT $columns FROM directory_sync_object WHERE source_id=?
            AND object_type=? AND local_id=ANY(?::uuid[]) AND NOT deleted ORDER BY external_id""",row,source,type,ids.toTypedArray())

    fun byExternals(source: String, type: String, ids: Set<String>): List<DirectoryObject> =
        if (ids.isEmpty()) emptyList() else db.query("""SELECT $columns FROM directory_sync_object WHERE source_id=?
            AND object_type=? AND external_id=ANY(?::text[]) AND NOT deleted ORDER BY external_id""",row,source,type,ids.toTypedArray())

    fun all(sourceId: String, type: String): List<DirectoryObject> =
        db.query("SELECT $columns FROM directory_sync_object WHERE source_id=? AND object_type=? AND NOT deleted ORDER BY external_id",
            row, sourceId, type)

    fun previousOwner(source: String, type: String, external: String): UUID? =
        db.queryForList("SELECT local_id FROM directory_sync_object WHERE source_id=? AND object_type=? AND external_id=?",
            UUID::class.java, source, type, external).singleOrNull()

    // A confirmed removal keeps its ownership row so an unchanged mapping can be used again.
    fun checkMappedDepartments(source: String, unread: Set<String>) {
        if (unread.isEmpty()) return
        val known = db.queryForObject("""SELECT count(*) FROM directory_sync_object WHERE source_id=?
            AND object_type='group' AND external_id=ANY(?::text[])""",Long::class.java,source,unread.toTypedArray())
        if (known != unread.size.toLong()) directoryFailure("A configured department has never been readable by this directory source.")
    }

    fun ownerStates(source: DirectorySource): Map<String,DirectoryOwnerState> =
        db.query("""SELECT m.external_id,u.status='active' AND NOT u.deleted,
            jsonb_build_array(u.status,u.deleted,u.local_password_enabled,o.enabled,o.local_password_enabled,
                o.must_change_password,o.permissions,b.user_id,b.admin_login_approved)::text,u.id,o.enabled
            FROM directory_sync_object m JOIN account_user u ON u.id=m.local_id
            LEFT JOIN operator_account o ON o.user_id=u.id AND NOT o.deleted
            LEFT JOIN external_identity b ON b.provider_id=? AND b.external_subject=m.external_id AND NOT b.deleted
            WHERE m.source_id=? AND m.object_type='user' AND NOT m.deleted""",
            ownerRow,source.providerId,source.id).toMap()

    private val ownerRow = RowMapper { r, _ -> r.getString(1) to DirectoryOwnerState(
        r.getObject(4,UUID::class.java),r.getBoolean(2),r.getBoolean(5),r.getString(3)) }

    fun existingOwners(provider: String, subjects: Set<String>): Map<String,DirectoryOwnerState> {
        if (subjects.isEmpty()) return emptyMap()
        return db.query("""SELECT b.external_subject,u.status='active' AND NOT u.deleted,
            jsonb_build_array(u.id,u.status,u.deleted,b.admin_login_approved,
            o.enabled,o.local_password_enabled,o.must_change_password,o.permissions)::text,u.id,o.enabled FROM external_identity b
            JOIN account_user u ON u.id=b.user_id LEFT JOIN operator_account o ON o.user_id=u.id AND NOT o.deleted
            WHERE b.provider_id=? AND b.external_subject=ANY(?::text[]) AND NOT b.deleted""",
            ownerRow,provider,subjects.toTypedArray()).toMap()
    }

    // Team identity follows the login provider, whereas each directory has its own membership grant.
    fun linkedDepartments(provider: String, departments: Set<String>): Map<String,DirectoryTeamState> {
        if (departments.isEmpty()) return emptyMap()
        return db.query("""SELECT external_dept_id,id,name,parent_team_id FROM account_team WHERE external_source_id=?
            AND external_dept_id=ANY(?::text[]) AND NOT deleted ORDER BY external_dept_id""",
            { r, _ -> r.getString(1) to DirectoryTeamState(r.getObject(2,UUID::class.java),r.getString(3),r.getObject(4,UUID::class.java)) },
            directorySourceKey(provider),departments.toTypedArray()).toMap()
    }

    // As in TeamRepo.adoptLegacy, an active legacy member is manual only when no source row ever existed.
    fun grantStates(provider: String, users: Set<UUID>): List<DirectoryGrantState> {
        if (users.isEmpty()) return emptyList()
        val key = directorySourceKey(provider)
        return db.query("""SELECT m.user_id,m.team_id,
            CASE WHEN t.external_source_id=? THEN t.external_dept_id ELSE '' END,m.team_admin,
            CASE WHEN count(s.source_id)=0 THEN ARRAY['manual']::varchar[]
                ELSE array_agg(s.source_id ORDER BY s.source_id) FILTER (WHERE NOT s.deleted) END
            FROM account_member m JOIN account_team t ON t.id=m.team_id AND NOT t.deleted
            LEFT JOIN account_member_source s ON s.user_id=m.user_id AND s.team_id=m.team_id
            WHERE m.user_id=ANY(?::uuid[]) AND m.portal_access AND NOT m.deleted
                AND (t.external_source_id=? OR m.team_admin)
            GROUP BY m.user_id,m.team_id,t.id,m.team_admin ORDER BY m.user_id,m.team_id""", { r, _ ->
            val raw = r.getArray(5)
            val grants = try { (raw?.array as? Array<*>)?.filterIsInstance<String>().orEmpty() } finally { raw?.free() }
            DirectoryGrantState(r.getObject(1,UUID::class.java),r.getObject(2,UUID::class.java),r.getString(3),r.getBoolean(4),grants)
        },key,users.toTypedArray(),key)
    }

    fun groupId(source: String, external: String): UUID? =
        db.queryForList("""SELECT local_id FROM directory_sync_object m WHERE source_id=? AND object_type='group'
            AND external_id=? AND NOT deleted AND NOT EXISTS(SELECT FROM operator_system_state b
            WHERE b.singleton AND b.diagnostic_team_id=m.local_id)""", UUID::class.java, source, external).singleOrNull()

    fun hasChildren(source: String, external: String): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM directory_sync_object WHERE source_id=?
            AND object_type='group' AND NOT deleted AND payload->>'parentId'=?)""",Boolean::class.java,source,external) == true

    fun hasObjects(source: String): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM directory_sync_object WHERE source_id=?)",Boolean::class.java,source) == true

    fun revoked(provider: String, subject: String): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM external_identity WHERE provider_id=?
            AND external_subject=? AND deleted)""", Boolean::class.java,provider,subject) == true

    fun operator(user: UUID): Boolean =
        db.queryForObject("SELECT EXISTS(SELECT FROM operator_account WHERE user_id=? AND NOT deleted)",
            Boolean::class.java,user) == true

    fun emailTaken(user: UUID, email: String): Boolean =
        db.queryForObject("""SELECT EXISTS(SELECT FROM account_user WHERE login=? AND id<>?)
            OR EXISTS(SELECT FROM account_user WHERE email<>'' AND email=? AND id<>?)
            OR EXISTS(SELECT FROM operator_account WHERE login=?)""", Boolean::class.java,email,user,email,user,email) == true
}
