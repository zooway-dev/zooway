package org.zooway.common.delegation

import tools.jackson.databind.node.ObjectNode

const val DIAGNOSTIC_AUTHORIZATION_PATH = "/internal/diagnostic-authorizations/{operation}"
const val DIAGNOSTIC_OPERATOR_HEADER = "X-Gateway-Operator-Authorization"
const val DIAGNOSTIC_PROMPT_LIMIT = 32_768
const val DIAGNOSTIC_REPORT_PATH = "/internal/catalog/probes"

/** The revision authorized by Control pins the supplier address and credential for this discovery. */
data class ProviderDiscoveryTarget(val providerId: String, val catalogRevision: Long)

data class DiagnosticCall(val endpointId: String, val protocol: String, val publicModel: String, val stream: Boolean,
                          val applyCompatTransform: Boolean, val body: ObjectNode? = null,
                          val prompt: String = "ping", val features: Set<String> = emptySet(),
                          val maxOutputTokens: Long? = null, val probeField: String? = null,
                          val systemPromptVersions: String? = null)
