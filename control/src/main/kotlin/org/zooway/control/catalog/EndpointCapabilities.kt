package org.zooway.control.catalog

internal val chatCapabilities = setOf("tools", "vision", "structuredOutput", "thinking", "systemInstruction")

internal fun capabilitySupport(encoded: String): Map<String, Map<String, Boolean>> =
    catalogJson.readTree(encoded).properties().associate { (api, flags) ->
        api to flags.properties().associate { (name, value) -> name to value.booleanValue() }
    }

internal fun unsupportedCapabilities(manual: String, probes: String): Map<String, Set<String>> {
    val declared = capabilitySupport(manual)
    val observed = catalogJson.readTree(probes)
    return (declared.keys + observed.propertyNames()).associateWith { api ->
        val facts = observed.path(api).path("values")
        chatCapabilities.filterTo(mutableSetOf()) { key -> (declared[api]?.get(key) ?: facts.get(key)?.booleanValue()) == false }
    }.filterValues { it.isNotEmpty() }
}
