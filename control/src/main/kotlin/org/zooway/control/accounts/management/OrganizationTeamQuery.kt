package org.zooway.control.accounts.management

import org.zooway.common.id.UuidV7
import org.zooway.control.accounts.state.usesDiagnosticTeam
import org.zooway.control.accounts.store.DESCENDANT_RANGE
import org.zooway.control.accounts.store.TeamNode
import org.zooway.control.accounts.store.descendantBounds
import org.zooway.control.http.badInput
import org.zooway.control.http.conflict
import org.zooway.control.http.forbidden
import org.zooway.control.http.label
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Component

private val rootTeam = UUID(0, 0)
private const val protectedDiagnosticTeam = "系统诊断团队由平台维护，请选择其他团队或上级部门。"

internal data class TeamUpdate(val index: Int, val id: UUID, val old: TeamNode?, val next: TeamNode)

@Component
internal class OrganizationTeamQuery(private val db: JdbcTemplate) {
    private val sql = NamedParameterJdbcTemplate(db)
    data class Department(val source: String, val id: String)
    data class Change(val row: AccountImportRow, val id: UUID, val department: Department?, val parent: UUID?)

    fun importLogin(id: UUID): String? =
        db.queryForList("SELECT login FROM account_user WHERE id=?", String::class.java, id).singleOrNull()

    private fun department(row: AccountImportRow): Department? {
        val source = row.text("externalSourceId")
        val dept = row.text("externalDeptId")
        if (source == null && dept == null) return null
        if (source != null && isDirectorySourceKey(source)) badInput("Directory-managed source IDs are reserved")
        return Department(importIdentifier(source, 128, "externalSourceId"), importIdentifier(dept, 256, "externalDeptId"))
    }

    private fun mapped(key: Department): UUID? = db.queryForList("""SELECT id FROM account_team WHERE NOT deleted
        AND external_source_id=? AND external_dept_id=?""", UUID::class.java, key.source, key.id).singleOrNull()

    private fun teamId(row: AccountImportRow, key: Department?): UUID? {
        val id = row.uuid("teamId")
        if (id == rootTeam || id == null && key == null) badInput("Row ${row.index} requires a teamId or an external department")
        val bound = key?.let(::mapped)
        if (bound != null && id != null && bound != id) conflict("Row ${row.index} identifies different teams")
        return id ?: bound
    }

    fun memberTeam(row: AccountImportRow, diagnostic: UUID): UUID {
        val key = department(row)
        val id = teamId(row, key) ?: badInput("Row ${row.index} references an unknown department")
        if (id == diagnostic) forbidden(protectedDiagnosticTeam)
        if (key != null && mapped(key) != id) conflict("Row ${row.index} references an unbound department")
        return id
    }

    fun pending(rows: List<AccountImportRow>): MutableMap<UUID, Change> {
        val changes = rows.map { row ->
            row.only("type", "teamId", "externalSourceId", "externalDeptId", "name", "costCenter", "parentTeamId",
                "parentExternalDeptId", "billingMode")
            val key = department(row)
            Change(row, teamId(row, key) ?: UuidV7.create(), key, row.uuid("parentTeamId"))
        }
        val inBatch = changes.mapNotNull { change -> change.department?.let { it to change.id } }
        if (inBatch.toMap().size != inBatch.size) conflict("A department appears twice in this batch")
        val departments = inBatch.toMap()
        val pending = changes.map { change ->
            val parent = change.row.text("parentExternalDeptId") ?: return@map change
            if (change.parent != null || change.department == null) badInput("Use one parent reference and specify its source")
            val key = Department(change.department.source, importIdentifier(parent, 256, "parentExternalDeptId"))
            change.copy(parent = departments[key] ?: mapped(key) ?: badInput("Row ${change.row.index} references an unknown parent"))
        }.associateByTo(linkedMapOf()) { it.id }
        if (pending.size != rows.size) conflict("A team appears twice in this batch")
        return pending
    }

    private fun team(id: UUID) = db.query("""SELECT parent_team_id,org_path,org_depth,name,cost_center,external_source_id,
        external_dept_id,billing_mode FROM account_team WHERE id=? AND NOT deleted""", { r, _ ->
        TeamNode(r.getObject(1, UUID::class.java), r.getString(2), r.getInt(3), r.getString(4), r.getString(5),
            r.getString(6), r.getString(7), r.getString(8))
    }, id).singleOrNull()

    fun plan(change: Change, finance: Boolean, diagnostic: UUID): TeamUpdate {
        val (row, id, key, target) = change
        if (id == diagnostic || target == diagnostic) forbidden(protectedDiagnosticTeam)
        return planTeam(row.index, id, key, target, row.text("name"), row.text("costCenter"), row.text("billingMode"), finance)
    }

    fun directoryGroup(provider: String, department: String, name: String, parent: UUID,
                       previousName: String?, previousParent: String?, managesParent: Boolean): TeamUpdate {
        val key = Department(directorySourceKey(provider), department)
        val mappedId = mapped(key)
        if (mappedId != null && db.queryForObject("""SELECT EXISTS(SELECT FROM directory_sync_source s JOIN directory_sync_object o
            ON o.source_id=s.id WHERE s.identity_provider_id=? AND o.object_type='group' AND o.local_id=?)""",
                Boolean::class.java,provider,mappedId) != true)
            conflict("An existing manually imported department uses the directory source key")
        val id = mappedId ?: UuidV7.create()
        val current = mappedId?.let(::team)
        val acceptedName = if (current == null) name else mergeDepartmentField(previousName,current.name,name)
        val acceptedParent = when {
            current == null -> parent
            !managesParent -> current.parent
            current.parent == parent -> parent
            else -> {
                val previous = previousParent?.let {
                    if (it.isEmpty()) rootTeam else mapped(Department(key.source,it)) ?: conflict("The previous parent needs administrator review")
                }
                mergeDepartmentField(previous,current.parent,parent)
            }
        }
        if (db.usesDiagnosticTeam(id, acceptedParent)) forbidden(protectedDiagnosticTeam)
        val collision = db.queryForObject("""SELECT EXISTS(SELECT FROM account_team WHERE parent_team_id=? AND name=?
            AND id<>? AND NOT deleted)""", Boolean::class.java, acceptedParent, acceptedName, id)
        if (collision == true) conflict("Another team already uses this name under that parent")
        return planTeam(0, id, key, acceptedParent, acceptedName, null, null, false, current)
    }

    // An unchanged observation cannot undo another writer. A source may change a field from its
    // last observation or agree with the current team; a competing third value needs review.
    private fun <T : Any> mergeDepartmentField(previous: T?, current: T, reported: T): T = when {
        previous == reported -> current
        current == reported || previous == current -> reported
        else -> conflict("Directory sources disagree about the same department field")
    }

    private fun planTeam(index: Int, id: UUID, key: Department?, target: UUID?, nameInput: String?, costInput: String?,
                         billing: String?, finance: Boolean, old: TeamNode? = team(id)): TeamUpdate {
        if (billing != null && billing !in setOf("PREPAID", "POSTPAID")) badInput("Row $index has an invalid billingMode")
        if (billing == "POSTPAID" && !finance) forbidden()
        if (old != null && billing != null && old.billingMode != billing) conflict("Organization import cannot change existing billing terms")
        if (key != null && old != null && old.source.isNotEmpty() && (old.source != key.source || old.department != key.id))
            conflict("Row $index cannot replace an existing department binding")
        val parent = target ?: old?.parent ?: rootTeam
        val ancestor = if (parent == rootTeam) null else team(parent) ?: badInput("Row $index references an unknown parent")
        val path = if (ancestor == null) "/" else ancestor.path + parent + "/"
        val depth = (ancestor?.depth ?: -1) + 1
        val name = nameInput?.let { label(it, 120) } ?: old?.name ?: badInput("Row $index requires a team name")
        val cost = costInput?.let { if (it.isEmpty()) "" else label(it, 120) } ?: old?.cost.orEmpty()
        val next = TeamNode(parent, path, depth, name, cost, key?.source ?: old?.source.orEmpty(), key?.id ?: old?.department.orEmpty(),
            old?.billingMode ?: billing ?: "PREPAID")
        if (old != next) {
            if (depth > 16) conflict("Row $index exceeds maximum department depth 16")
            if (old != null) checkSubtree(id, old, next)
        }
        return TeamUpdate(index, id, old, next)
    }

    private fun checkSubtree(id: UUID, old: TeamNode, next: TeamNode) {
        if (next.path.startsWith(old.path + id + "/")) conflict("A department cannot move into its own subtree")
        val delta = next.depth - old.depth
        if (delta > 0 && sql.queryForObject("""SELECT EXISTS(SELECT FROM account_team WHERE NOT deleted
            AND $DESCENDANT_RANGE AND org_depth>:maxDepth)""", descendantBounds(old.path, id) + ("maxDepth" to 16 - delta), Boolean::class.java) == true)
            conflict("Moving this subtree would exceed maximum department depth 16")
    }
}
