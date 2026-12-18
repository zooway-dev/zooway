package org.zooway.control.slots

import org.zooway.common.slots.SlotBoot
import org.zooway.common.slots.SlotFile
import org.zooway.common.slots.SlotGrant
import java.sql.ResultSet
import java.sql.Timestamp
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import tools.jackson.databind.ObjectMapper

private const val SLOT_EPOCH = "scope=? AND role=? AND slot_id=? AND writer_epoch=? AND NOT deleted"

/** All mutations run inside the caller's durable, fenced slot transaction. */
@Repository
internal class SlotRepo(private val db: JdbcTemplate, private val mapper: ObjectMapper) {
    private val currentSlot = "scope=? AND role=? AND slot_id=? AND NOT deleted"
    private val ms = "interval '1 millisecond'"
    private fun slotArgs(g: SlotGrant) = arrayOf<Any>(g.pool.scope, g.pool.role, g.slot)
    private fun epochArgs(g: SlotGrant) = arrayOf<Any>(g.pool.scope, g.pool.role, g.slot, g.epoch)
    private fun manifest(row: ResultSet) = mapper.readValue(row.getString("manifest"), Array<SlotFile>::class.java).toList()

    fun checkWriter(grant: SlotGrant) = db.checkSlot(grant)
    fun lock(grant: SlotGrant) = db.checkSlot(grant, exclusive = true)

    fun lockPool(b: SlotBoot, count: Int): Pair<Int, Int> {
        val (scope,role) = b.pool
        if (db.update("""INSERT INTO runtime_node_slot_pool(scope,role,slot_count) VALUES (?,?,?)
            ON CONFLICT DO NOTHING""",scope,role,count) == 1) {
            db.update("INSERT INTO runtime_node_slot(scope,role,slot_id) SELECT ?,?,generate_series(0,?-1)",scope,role,count)
        }
        // Only concurrent boots serialize here. Renewals never lock the allocation pointer.
        return db.query("SELECT next_slot,slot_count FROM runtime_node_slot_pool WHERE scope=? AND role=? AND NOT deleted FOR UPDATE",
            { r,_ -> r.getInt(1) to r.getInt(2) },scope,role).single()
    }

    fun lockWriter(b: SlotBoot, ttl: Long): SlotGrant? {
        val (scope,role) = b.pool
        return db.query("""SELECT slot_id,writer_epoch,holder_pod_uid FROM runtime_node_slot WHERE scope=? AND role=?
            AND state='active' AND holder_boot_id=? AND NOT deleted FOR UPDATE""",
            { r,_ -> SlotGrant(b.pool,r.getInt(1),r.getLong(2),b.boot,"writer",0,r.getString(3),ttl) },scope,role,b.boot.toString()).singleOrNull()
    }

    fun assignWriter(b: SlotBoot, start: Int, count: Int, ttl: Long, archiveMs: Long): SlotGrant? {
        val (scope,role) = b.pool
        val id = db.queryForList("""SELECT slot_id FROM runtime_node_slot WHERE scope=? AND role=? AND state='clean' AND NOT deleted
            ORDER BY (slot_id<?),slot_id LIMIT 1 FOR UPDATE""",Int::class.java,scope,role,start).singleOrNull() ?: return null
        val epoch = db.queryForObject("""UPDATE runtime_node_slot SET state='active',writer_epoch=writer_epoch+1,holder_boot_id=?,holder_pod_uid=?,
            expired_at='epoch',lease_until=clock_timestamp()+?*$ms,manifest='[]',manifest_ready=false,writer_bound=false,last_update_time=clock_timestamp()
            WHERE $currentSlot RETURNING writer_epoch""",Long::class.java,b.boot.toString(),b.podUid,ttl,scope,role,id)!!
        db.update("UPDATE runtime_node_slot_pool SET next_slot=?,last_update_time=clock_timestamp() WHERE scope=? AND role=? AND NOT deleted",
            (id+1)%count,scope,role)
        return SlotGrant(b.pool,id,epoch,b.boot,"writer",0,b.podUid,ttl,archiveRetentionMs=archiveMs)
    }

    fun bind(g: SlotGrant) =
        db.update("UPDATE runtime_node_slot SET writer_bound=true,last_update_time=clock_timestamp() WHERE $currentSlot",*slotArgs(g))

    fun renew(g: SlotGrant, ttl: Long) {
        val sql = when (g.kind) {
            "writer" -> "UPDATE runtime_node_slot SET lease_until=clock_timestamp()+?*$ms,last_update_time=clock_timestamp() WHERE $currentSlot AND writer_epoch=?"
            "recovery" -> "UPDATE runtime_node_slot SET recovery_until=clock_timestamp()+?*$ms,last_update_time=clock_timestamp() WHERE $currentSlot AND writer_epoch=?"
            else -> "UPDATE runtime_node_slot_archive SET audit_after=clock_timestamp()+?*$ms,last_update_time=clock_timestamp() WHERE $currentSlot AND writer_epoch=?"
        }
        db.update(sql,ttl,*epochArgs(g))
    }

    fun tailReady(g: SlotGrant, grace: Long): Boolean = g.kind == "audit" || db.queryForObject(
        "SELECT expired_at+?*$ms<=clock_timestamp() FROM runtime_node_slot WHERE $currentSlot",Boolean::class.java,grace,*slotArgs(g)) == true

    fun claimRecovery(b: SlotBoot, ttl: Long, grace: Long, archiveMs: Long): SlotGrant? {
        val (scope,role) = b.pool
        // The lock is held only while transferring authority. No file or network I/O under this lock.
        // A failed worker can own both a writer and an unfinished recovery. Allow its last recovery
        // heartbeat to expire before assigning a survivor the new writer's entire tail grace period.
        val id = db.queryForList("""SELECT s.slot_id FROM runtime_node_slot s WHERE s.scope=? AND s.role=? AND NOT s.deleted AND (
            (s.state IN ('recovering','cleanup_pending') AND s.recovery_until<=statement_timestamp()) OR
            (s.state='active' AND s.lease_until<=statement_timestamp() AND (s.lease_until+?*$ms<=statement_timestamp() OR NOT EXISTS (
                SELECT FROM runtime_node_slot r WHERE r.scope=s.scope AND r.role=s.role AND NOT r.deleted
                AND r.state IN ('recovering','cleanup_pending') AND r.recovery_boot_id=s.holder_boot_id
                AND r.recovery_until>statement_timestamp()))))
            ORDER BY (s.state='active'),s.lease_until,s.slot_id LIMIT 1 FOR UPDATE OF s SKIP LOCKED""",
            Int::class.java,scope,role,ttl).singleOrNull() ?: return null
        return db.query("""UPDATE runtime_node_slot SET state='recovering',recovery_epoch=recovery_epoch+1,recovery_boot_id=?,
            recovery_until=clock_timestamp()+?*$ms,expired_at=CASE WHEN state='active' THEN lease_until ELSE expired_at END,
            last_update_time=clock_timestamp() WHERE $currentSlot RETURNING writer_epoch,recovery_epoch,holder_pod_uid,manifest,
            expired_at+?*$ms<=clock_timestamp() AS ready,(writer_bound AND NOT manifest_ready) AS directory_required""",{ r,_ ->
                SlotGrant(b.pool,id,r.getLong(1),b.boot,"recovery",r.getLong(2),r.getString(3),ttl,r.getBoolean("ready"),manifest(r),r.getBoolean("directory_required"),archiveRetentionMs=archiveMs)
            },b.boot.toString(),ttl,scope,role,id,grace).single()
    }

    fun currentPod(g: SlotGrant): String? =
        db.queryForObject("SELECT holder_pod_uid FROM runtime_node_slot WHERE $currentSlot",String::class.java,*slotArgs(g))

    fun holder(g: SlotGrant): String? {
        val sql = if (g.kind == "audit") "SELECT holder_pod_uid FROM runtime_node_slot_archive WHERE $currentSlot AND writer_epoch=?"
                  else "SELECT holder_pod_uid FROM runtime_node_slot WHERE $currentSlot AND writer_epoch=?"
        return db.queryForObject(sql,String::class.java,*epochArgs(g))
    }

    fun priorManifest(g: SlotGrant): List<SlotFile> {
        val sql = if (g.kind == "audit") "SELECT manifest FROM runtime_node_slot_archive WHERE $currentSlot AND writer_epoch=?"
                  else "SELECT manifest FROM runtime_node_slot WHERE $currentSlot AND writer_epoch=?"
        return db.query(sql,{ r,_ -> manifest(r) },*epochArgs(g)).single()
    }

    fun prepareWriter(g: SlotGrant, json: String) {
        db.update("""UPDATE runtime_node_slot SET manifest=?::jsonb,manifest_ready=true,last_update_time=clock_timestamp(),
            state=CASE WHEN state='recovering' THEN 'cleanup_pending' ELSE state END WHERE $currentSlot""",json,*slotArgs(g))
    }

    fun clearWriter(g: SlotGrant) {
        db.update("""UPDATE runtime_node_slot SET state='clean',holder_boot_id='',recovery_boot_id='',lease_until='epoch',
            recovery_until='epoch',last_update_time=clock_timestamp() WHERE $currentSlot""",*slotArgs(g))
    }

    fun claimAudit(b: SlotBoot, ttl: Long, archiveMs: Long): SlotGrant? = db.query("""WITH due AS
        (SELECT slot_id,writer_epoch FROM runtime_node_slot_archive WHERE scope=? AND role=? AND audit_after<=clock_timestamp()
         AND (NOT retired OR purge_due) AND NOT deleted ORDER BY purge_due DESC,audit_after LIMIT 1 FOR UPDATE SKIP LOCKED)
        UPDATE runtime_node_slot_archive a SET audit_epoch=audit_epoch+1,audit_boot_id=?,audit_after=clock_timestamp()+?*$ms,
        last_update_time=clock_timestamp() FROM due WHERE a.scope=? AND a.role=? AND a.slot_id=due.slot_id AND a.writer_epoch=due.writer_epoch
        RETURNING a.slot_id,a.writer_epoch,a.audit_epoch,a.holder_pod_uid,a.manifest,a.purge_due""",
        { r,_ -> SlotGrant(b.pool,r.getInt(1),r.getLong(2),b.boot,"audit",r.getLong(3),r.getString(4),ttl,true,
            mapper.readValue(r.getString(5), Array<SlotFile>::class.java).toList(),purge=r.getBoolean(6),archiveRetentionMs=archiveMs) },
        b.pool.scope,b.pool.role,b.boot.toString(),ttl,b.pool.scope,b.pool.role).singleOrNull()

    fun observe(g: SlotGrant, files: List<SlotFile>) {
        val incomplete = files.filter { it.complete < it.length }.distinctBy { it.name to it.sha256 }
        if (incomplete.isEmpty()) return
        // prepare can commit before a writer dies. Start an epoch only for actual fragments.
        // Infinity keeps the incomplete archive out of both audit and purge until finish publishes it.
        if (g.kind != "audit") {
            db.update("""INSERT INTO runtime_node_slot_archive
                (scope,role,slot_id,writer_epoch,holder_boot_id,holder_pod_uid,manifest,expired_at,audit_after)
                SELECT scope,role,slot_id,writer_epoch,holder_boot_id,holder_pod_uid,manifest,'infinity','infinity'
                FROM runtime_node_slot WHERE $SLOT_EPOCH ON CONFLICT DO NOTHING""", *epochArgs(g))
        }
        // checkSlot already serializes preparation of this epoch. Append all new observations in one row rewrite.
        db.update("""WITH fresh AS (
            SELECT jsonb_agg(jsonb_build_object('fileName',f->>'name','segment',f->>'segment',
                'completeOffset',f->'complete','visibleLength',f->'length','sha256',f->>'sha256',
                'createTime',statement_timestamp(),'lastUpdateTime',statement_timestamp(),'deleted',false)
                ORDER BY pos) AS items
            FROM runtime_node_slot_archive a CROSS JOIN jsonb_array_elements(?::jsonb) WITH ORDINALITY AS x(f,pos)
            WHERE $SLOT_EPOCH AND NOT EXISTS (SELECT FROM jsonb_array_elements(a.fragments) prior
                WHERE prior->>'fileName'=f->>'name' AND prior->>'sha256'=f->>'sha256'))
            UPDATE runtime_node_slot_archive SET fragments=fragments||fresh.items,last_update_time=clock_timestamp()
            FROM fresh WHERE $SLOT_EPOCH AND fresh.items IS NOT NULL""", mapper.writeValueAsString(incomplete), *epochArgs(g), *epochArgs(g))
    }

    fun updateManifest(g: SlotGrant, json: String) {
        if (db.update("""UPDATE runtime_node_slot_archive SET manifest=?::jsonb,last_update_time=clock_timestamp()
            WHERE $SLOT_EPOCH""", json, *epochArgs(g)) != 1) slotRejected()
    }

    fun finishAudit(g: SlotGrant, json: String, purge: Boolean, terminal: Boolean, delay: Long) {
        val changed = if (purge) {
            db.update("DELETE FROM runtime_node_slot_archive WHERE $SLOT_EPOCH AND purge_due AND manifest=?::jsonb", *epochArgs(g), json)
        } else {
            db.update("""UPDATE runtime_node_slot_archive SET audit_boot_id='',retired=retired OR ?,audit_after=clock_timestamp()+?*$ms,
                last_update_time=clock_timestamp() WHERE $SLOT_EPOCH AND manifest=?::jsonb""", terminal, delay, *epochArgs(g), json)
        }
        if (changed != 1) slotRejected()
    }

    fun finishWriter(g: SlotGrant, json: String, terminal: Boolean, delay: Long) {
        // Only the provisional row for this writer may be finalized. Never replace a previously archived epoch.
        val changed = db.update("""INSERT INTO runtime_node_slot_archive AS a
            (scope,role,slot_id,writer_epoch,holder_boot_id,holder_pod_uid,manifest,expired_at,audit_after,retired)
            SELECT scope,role,slot_id,writer_epoch,holder_boot_id,holder_pod_uid,manifest,
                CASE WHEN state='active' THEN clock_timestamp() ELSE expired_at END,clock_timestamp()+?*$ms,?
            FROM runtime_node_slot WHERE $SLOT_EPOCH AND manifest=?::jsonb AND manifest_ready AND state IN ('active','cleanup_pending')
            ON CONFLICT (scope,role,slot_id,writer_epoch) DO UPDATE SET manifest=excluded.manifest,expired_at=excluded.expired_at,
                audit_after=excluded.audit_after,retired=excluded.retired,last_update_time=clock_timestamp()
            WHERE a.expired_at='infinity' AND a.audit_after='infinity' AND NOT a.deleted""", delay, terminal, *epochArgs(g), json)
        if (changed != 1) slotRejected()
    }
}

internal fun JdbcTemplate.markSlotArchivesForPurge(cutoff: Timestamp) {
    update("""UPDATE runtime_node_slot_archive SET purge_due=true,
        audit_after=CASE WHEN audit_boot_id='' THEN clock_timestamp() ELSE audit_after END,
        last_update_time=clock_timestamp() WHERE NOT deleted AND NOT purge_due AND expired_at<=?""", cutoff)
}

/** Caller owns a PG transaction. The shared lock fences takeover through the finance/cursor commit. */
internal fun JdbcTemplate.checkSlot(grant: SlotGrant, exclusive: Boolean = false) {
    val lock = if (exclusive) "UPDATE" else "SHARE"
    val sql = when (grant.kind) {
        "writer" -> """SELECT 1 FROM runtime_node_slot WHERE $SLOT_EPOCH
            AND state='active' AND holder_boot_id=? AND lease_until>clock_timestamp() FOR $lock"""
        "recovery" -> """SELECT 1 FROM runtime_node_slot WHERE $SLOT_EPOCH
            AND state IN ('recovering','cleanup_pending') AND recovery_boot_id=? AND recovery_until>clock_timestamp()
            AND recovery_epoch=? FOR $lock"""
        else -> """SELECT 1 FROM runtime_node_slot_archive WHERE $SLOT_EPOCH
            AND audit_boot_id=? AND audit_after>clock_timestamp() AND audit_epoch=? FOR $lock"""
    }
    val args = mutableListOf<Any>(grant.pool.scope,grant.pool.role,grant.slot,grant.epoch,grant.boot.toString())
    if (grant.kind != "writer") args.add(grant.generation)
    if (queryForList(sql,Int::class.java,*args.toTypedArray()).isEmpty()) slotRejected()
}

internal fun JdbcTemplate.checkPrepaidSlot(holder: String, epoch: Long, fence: String?) {
    if (!slotHolder(holder)) {
        if (epoch != 0L || !fence.isNullOrEmpty()) slotRejected()
        return
    }
    val grant = SlotGrant.parse("$holder.$epoch",fence) ?: slotRejected()
    if (grant.kind != "writer" || grant.pool.role != "gateway") slotRejected()
    checkSlot(grant)
}
