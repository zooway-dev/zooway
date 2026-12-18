package org.zooway.control.config.site

import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.publication.OPEN_PUBLICATION_AUDIENCE
import org.zooway.control.config.CONFIGURED_PERSONAL_MODELS
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

// New personal teams have no contract tags or customer group. Never grant a static fallback name.
internal const val PERSONAL_MODEL_OPTIONS = """(
    SELECT p.public_model,p.active AS published,
        ($OPEN_PUBLICATION_AUDIENCE AND EXISTS (SELECT FROM $AVAILABLE_ENDPOINTS e WHERE e.public_model=p.public_model)) AS eligible,
        EXISTS (SELECT FROM pricing_policy_version v WHERE v.public_model=p.public_model
            AND v.effective_at<=statement_timestamp() AND NOT v.deleted) AS priced
    FROM catalog_publication p WHERE NOT p.deleted)"""

// Recheck at INSERT time. A withdrawn publication must not prevent signup or grant future access.
internal const val PERSONAL_SIGNUP_MODELS = """ARRAY(
    SELECT p.public_model FROM $CONFIGURED_PERSONAL_MODELS s
    JOIN $PERSONAL_MODEL_OPTIONS p ON p.public_model=ANY(s.default_personal_models)
    WHERE p.eligible ORDER BY p.public_model)"""

@Component
internal class PersonalModelsQuery(private val db: JdbcTemplate) {
    @Transactional(readOnly=true, isolation=Isolation.REPEATABLE_READ)
    fun personalModels(): Map<String,Any> {
        val selected = db.queryForList("SELECT unnest(default_personal_models) FROM $CONFIGURED_PERSONAL_MODELS s",
            String::class.java)
        val options = db.queryForList("""SELECT p.public_model AS "publicModel",p.published,p.eligible,p.priced
            FROM $PERSONAL_MODEL_OPTIONS p ORDER BY p.public_model""")
        return mapOf("defaultPersonalModels" to selected, "candidates" to options)
    }
}
