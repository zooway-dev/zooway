package org.zooway.protocol.catalog

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("protocol")
class ProviderProperties(
    val providers: List<ProviderSettings> = emptyList(),
    val validationProfiles: Map<String, String> = emptyMap(),
    val allowedHeaderEnv: Set<String> = emptySet(),
)
