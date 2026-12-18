package org.zooway.control.maintenance.partition

import org.springframework.jdbc.core.JdbcTemplate

internal fun JdbcTemplate.attachedDay(parent: String, child: String) =
    queryForObject("""SELECT EXISTS(SELECT FROM pg_inherits
        WHERE inhparent=?::regclass AND inhrelid=to_regclass(?))""", Boolean::class.java, parent, child) == true

internal fun JdbcTemplate.hasDayTable(name: String) =
    queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean::class.java, name) == true

internal fun JdbcTemplate.attachedDays(parent: String) =
    queryForList("""SELECT child.relname FROM pg_inherits i JOIN pg_class child ON child.oid=i.inhrelid
        WHERE i.inhparent='$parent'::regclass AND child.relnamespace=current_schema()::regnamespace""",
        String::class.java).filterNotNull().toSet()

internal data class AttachedDay(val name: String, val start: Long, val end: Long)

internal fun JdbcTemplate.localDayBounds(parent: String, start: String, end: String): List<AttachedDay> =
    query("""SELECT name,$start,$end FROM
        (SELECT c.relname AS name,pg_get_expr(c.relpartbound,c.oid) AS bounds FROM pg_inherits i
         JOIN pg_class c ON c.oid=i.inhrelid WHERE i.inhparent='$parent'::regclass
         AND c.relnamespace=current_schema()::regnamespace AND c.relname<>'${parent}_open') children ORDER BY 2""") { r,_ ->
        AttachedDay(r.getString(1), r.getLong(2), r.getLong(3))
    }
