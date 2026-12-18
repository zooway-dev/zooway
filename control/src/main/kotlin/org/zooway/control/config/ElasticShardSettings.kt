package org.zooway.control.config

import org.springframework.core.env.Environment

internal class ElasticShardSettings(env: Environment? = null) {
    val families = listOf("inference", "archive", "audit", "requests", "customer-rates")
    private fun count(name: String, raw: String, range: IntRange): Int =
        raw.toIntOrNull()?.takeIf { value -> raw == value.toString() && value in range }
            ?: throw IllegalArgumentException("control.elasticsearch.$name must be in $range")
    private val primaries = families.associateWith { family ->
        val name = "$family-shards"
        count(name, env?.getProperty("control.elasticsearch.$name") ?: "1", 1..64)
    }
    private val replicas = env?.getProperty("control.elasticsearch.replicas")?.takeIf(String::isNotEmpty)
        ?.let { count("replicas", it, 0..8) }

    fun forIndex(family: String): Map<String,Int> = buildMap {
        put("index.number_of_shards", if (family == "state") 1 else primaries.getValue(family))
        replicas?.let { put("index.number_of_replicas", it) }
    }
}
