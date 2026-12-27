package org.zooway.gateway.api.paths

import org.zooway.common.config.ADMIN_API_PREFIX
import org.springframework.web.util.pattern.PathPatternParser

internal object DiagnosticEndpoints {
    const val BASE = "$ADMIN_API_PREFIX/diagnostics"
    const val INVOKE = "$BASE/playground/invoke"
    const val DISCOVER_MODELS = "$BASE/providers/{providerId}/discover-models"
    const val PRESET_CREDENTIALS = "$BASE/providers/preset-credentials"
    const val AZURE_IDENTITIES = "$BASE/providers/azure-identities"
    const val ESTIMATE = "$BASE/endpoints/{id}/estimate"
    const val PROBE = "$BASE/endpoints/{id}/probe"
    const val TRIAL_SYNC = "$BASE/endpoints/{id}/trial-sync"
    const val TRIAL = "$BASE/endpoints/{id}/trial"

    val probePath = PathPatternParser.defaultInstance.parse(PROBE)
    val trialPath = PathPatternParser.defaultInstance.parse(TRIAL)
}
