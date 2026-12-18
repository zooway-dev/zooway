package org.zooway.control.publishing

import org.zooway.common.id.UuidV7
import org.zooway.control.catalog.catalogJson
import org.zooway.control.http.badInput
import org.zooway.control.http.missing
import java.time.LocalDate
import java.util.UUID
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository

@Repository
internal class PortalNoticeRepo(private val db: JdbcTemplate) {
    private val announcementFields = """id,payload->>'title' AS title,payload->>'content' AS content,
        payload->>'level' AS level,payload->>'scope' AS scope,published AS active,last_update_time AS "updatedAt" """
    private val releaseFields = """id,release_date AS date,payload->>'version' AS version,payload->>'category' AS category,
        payload->>'title' AS title,payload->>'summary' AS summary,
        ARRAY(SELECT jsonb_array_elements_text(payload->'models')) AS models,
        ARRAY(SELECT jsonb_array_elements_text(payload->'highlights')) AS highlights,published,last_update_time AS "updatedAt" """

    fun announcements(page: Int, size: Int, signedIn: Boolean? = null): PublishingPage {
        val from = "FROM portal_notice WHERE kind='announcement' AND NOT deleted"
        val order = "last_update_time DESC,id"
        if (signedIn == null) return db.publishingPage(page, size, announcementFields, from, order)
        return db.publishingPage(page, size, announcementFields,
            "$from AND published AND (payload->>'scope'='all' OR ?)", order, signedIn)
    }

    fun releases(category: String?, page: Int, size: Int, publishedOnly: Boolean): PublishingPage {
        val from = "FROM portal_notice WHERE kind='release' AND NOT deleted" + if (publishedOnly) " AND published" else ""
        val order = "release_date DESC,create_time DESC,id"
        if (category == null) return db.publishingPage(page, size, releaseFields, from, order)
        if (category !in releaseCategories) badInput("Unknown release category")
        return db.publishingPage(page, size, releaseFields, "$from AND payload->>'category'=?", order, category)
    }

    fun save(input: Announcement) = save(input.id, "announcement", input.active, LocalDate.EPOCH, mapOf(
        "title" to input.title, "content" to input.content, "level" to input.level, "scope" to input.scope))

    fun save(input: Release) = save(input.id, "release", input.published, input.date, mapOf(
        "version" to input.version, "category" to input.category, "title" to input.title, "summary" to input.summary,
        "models" to input.models, "highlights" to input.highlights))

    private fun save(id: UUID?, kind: String, published: Boolean, date: LocalDate, fields: Map<String, Any>): UUID {
        val payload = catalogJson.writeValueAsString(fields)
        if (id == null) {
            val created = UuidV7.create()
            db.update("INSERT INTO portal_notice(id,kind,published,release_date,payload) VALUES (?,?,?,?,?::jsonb)",
                created, kind, published, date, payload)
            return created
        }
        if (db.update("""UPDATE portal_notice SET last_update_time=clock_timestamp(),published=?,release_date=?,payload=?::jsonb
            WHERE id=? AND kind=? AND NOT deleted""", published, date, payload, id, kind) == 0) missing()
        return id
    }

    fun delete(id: UUID, kind: String) {
        if (db.update("""UPDATE portal_notice SET last_update_time=clock_timestamp(),deleted=true
            WHERE id=? AND kind=? AND NOT deleted""", id, kind) == 0) missing()
    }
}
