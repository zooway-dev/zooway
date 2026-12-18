package org.zooway.gateway.api.paths

import org.zooway.common.config.ADMIN_API_PREFIX
import org.springframework.web.util.pattern.PathPatternParser

internal object DiagnosticEndpoints {
    const val BASE = "$ADMIN_API_PREFIX/diagnostics"
    const val INVOKE = "$BASE/playground/invoke"
    const val DISCOVER_MODELS = "$BASE/providers/{providerId}/discover-models"
    const val ESTIMATE = "$BASE/endpoints/{id}/estimate"
    const val PROBE = "$BASE/endpoints/{id}/probe"

    val probePath = PathPatternParser.defaultInstance.parse(PROBE)
}
