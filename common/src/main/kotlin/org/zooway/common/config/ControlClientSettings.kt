package org.zooway.common.config

import java.net.URI
import java.time.Duration
import org.springframework.beans.factory.annotation.Value

class ControlClientSettings(
    @param:Value("\${control.base-url:\${CONTROL_BASE_URL:http://127.0.0.1:8081}}") val baseUrl: URI,
    @param:Value("\${control.catalog.service-token:\${CONTROL_CATALOG_SERVICE_TOKEN:\${CONTROL_ACCOUNTS_SERVICE_TOKEN:}}}") val catalogToken: String,
    @param:Value("\${control.catalog.timeout:5s}") val catalogTimeout: Duration,
    @param:Value("\${control.realtime.funding-timeout:\${CONTROL_REALTIME_FUNDING_TIMEOUT:5s}}") val realtimeFundingTimeout: Duration,
) {
    init {
        require(baseUrl.scheme in setOf("http", "https") && baseUrl.host != null && baseUrl.rawUserInfo == null &&
            baseUrl.rawQuery == null && baseUrl.rawFragment == null && catalogTimeout.isPositive) { "Invalid Control catalog connection settings" }
        require(realtimeFundingTimeout.isPositive) { "control.realtime.funding-timeout must be positive" }
    }
}
