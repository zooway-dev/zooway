package org.zooway.common.delegation

import org.zooway.common.billing.BillingMode
import org.zooway.common.routing.ChannelRouting
import tools.jackson.databind.node.ObjectNode

const val DIAGNOSTIC_AUTHORIZATION_PATH = "/internal/diagnostic-authorizations/{operation}"
const val DIAGNOSTIC_OPERATOR_HEADER = "X-Gateway-Operator-Authorization"
const val DIAGNOSTIC_PROMPT_LIMIT = 32_768
const val DIAGNOSTIC_REPORT_PATH = "/internal/catalog/probes"

/** The revision authorized by Control pins the supplier address and credential for this discovery. */
data class ProviderDiscoveryTarget(val providerId: String, val catalogRevision: Long)

const val TRIAL_OUTPUT_TOKENS = 128

/** Control chooses the native API and alias. An unpublished route is scoped to one loopback ticket. */
data class TrialTarget(val endpointId: String, val providerId: String, val publicModel: String, val protocol: String,
                       val catalogRevision: Long, val published: Boolean, val purchaseConfigured: Boolean,
                       val channel: ChannelRouting.Target, val outputCap: Long = TRIAL_OUTPUT_TOKENS.toLong())

/** Private execution parameters pinned by Gateway before the single provider POST. */
data class TrialExecution(val revision: Long, val providerId: String, val mode: BillingMode, val partitionKey: String? = null)

data class DiagnosticCall(val endpointId: String, val protocol: String, val publicModel: String, val stream: Boolean,
                          val applyCompatTransform: Boolean, val body: ObjectNode? = null,
                          val prompt: String = "ping", val features: Set<String> = emptySet(),
                          val maxOutputTokens: Long? = null, val probeField: String? = null,
                          val systemPromptVersions: String? = null, val trial: TrialExecution? = null)
