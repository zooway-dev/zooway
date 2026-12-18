package org.zooway.control.observability.dashboard

import org.zooway.control.config.SystemConfigRepo
import org.zooway.control.http.badInput
import org.zooway.control.http.label
import java.net.URI
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode

internal data class ExternalDashboard(val id: String, val name: String, val kind: String, val url: String, val embed: Boolean = false)

@Service
internal class ExternalDashboardSettingsService(private val config: SystemConfigRepo) {
    fun list(): JsonNode = config.dashboards()

    fun replace(items: List<ExternalDashboard>) {
        if (items.size > 64 || items.distinctBy { it.id }.size != items.size) badInput("Expected up to 64 distinct dashboards")
        for (item in items) {
            label(item.id, 128)
            label(item.name, 256)
            val uri = runCatching { URI(label(item.url, 2048)) }.getOrNull()
            if (item.kind !in setOf("grafana", "kibana", "other") || uri?.scheme !in setOf("http","https") ||
                uri?.host == null || uri.rawUserInfo != null) badInput("Expected a dashboard type and an HTTP(S) URL")
        }
        config.patchSite(mapOf("externalDashboards" to items))
    }
}
