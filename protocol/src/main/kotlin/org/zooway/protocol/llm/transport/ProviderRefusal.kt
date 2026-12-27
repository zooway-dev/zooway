package org.zooway.protocol.llm.transport

import org.zooway.common.billing.ChatRejection
import org.zooway.common.catalog.RuntimeCatalog.ForbiddenRule
import org.zooway.common.routing.ChannelRouting.Cause
import tools.jackson.databind.node.ObjectNode

/** Only inspect structured provider error fields. A caller can quote arbitrary words in a prompt or a tool argument. */
internal fun classifyProviderRefusal(status: Int, body: ObjectNode?, forbiddenRules: List<ForbiddenRule> = emptyList()): Cause {
    val error = body?.path("error")
    val identifiers = errorCodes(body)
    // A structured policy rejection is terminal even behind an otherwise retryable relay status.
    if (identifiers.any { it in contentCodes }) return Cause.CONTENT
    val message = (error?.text("message") ?: body?.text("message")).orEmpty().take(512).lowercase()
    if (status == 403) {
        val match = forbiddenRules.firstOrNull { rule ->
            (rule.code() == null || rule.code() in identifiers) && (rule.messagePrefix() == null || message.startsWith(rule.messagePrefix()))
        }
        if (match != null) return match.cause()
    }
    if (status in listOf(400, 403, 422) && contentMessages.any(message::startsWith)) return Cause.CONTENT
    return when (status) {
        401 -> Cause.CREDENTIAL
        402 -> Cause.BILLING
        403 -> if (identifiers.any { it in permissionCodes } || permissionMessages.any(message::startsWith)) Cause.PERMISSION else Cause.UNKNOWN_FORBIDDEN
        429 -> Cause.RATE_LIMIT
        in 500..599 -> Cause.SERVER
        400, 422 -> Cause.CLIENT
        else -> Cause.OTHER
    }
}

private fun errorCodes(body: ObjectNode?): List<String> {
    val error = body?.path("error")
    return listOfNotNull(error?.text("code"), error?.text("type"), error?.text("status"),
        error?.path("innererror")?.text("code"), error?.path("innerError")?.text("code"),
        body?.text("code"), body?.text("__type"))
        .map { it.take(160).substringAfterLast('#').lowercase() }
}

/** An annotation alone is not an interruption. Chat may still deliver its usage in the next frame. */
internal fun filteredOutput(body: ObjectNode): Boolean {
    val result = body.get("response") as? ObjectNode ?: body
    if (result.path("choices").any { it.text("finish_reason") == "content_filter" }) return true
    if (result.text("status") == "incomplete" && result.path("incomplete_details").text("reason") == "content_filter") return true
    return (result.hasNonNull("error") || body.text("type") == "error") && errorCodes(result).any { it in contentCodes }
}

// A routing CLIENT/UNKNOWN_FORBIDDEN decision alone does not establish that inference never started.
// Only the complete, unmasked upstream error is eligible. Do not interpret prompt text or a 2xx stream error.
internal fun chatRejection(status: Int, body: ObjectNode?, cause: Cause): ChatRejection? {
    val rejection = ChatRejection.entries.firstOrNull { it.httpStatus == status } ?: return null
    if (body == null || executionFields.any(body::hasNonNull) || body.path("error").hasNonNull("usage")) return null
    val confirmed = when (rejection) {
        ChatRejection.INVALID_PARAMETER, ChatRejection.VALIDATION ->
            cause == Cause.CLIENT && errorCodes(body).any { it in parameterCodes }
        ChatRejection.AUTHENTICATION -> cause == Cause.CREDENTIAL
        ChatRejection.PERMISSION -> cause == Cause.PERMISSION
        ChatRejection.RATE_LIMIT -> cause == Cause.RATE_LIMIT
    }
    return rejection.takeIf { confirmed }
}

private val executionFields = listOf("usage", "usageMetadata", "choices", "candidates", "content", "output")
private val parameterCodes = setOf("invalid_parameter_error", "invalid_parameter", "invalidparameter", "invalid_argument",
    "validation_error", "validationexception", "missing_required_parameter", "unsupported_parameter")

private val contentCodes = setOf("content_filter", "content_policy_violation", "content_filtered", "contentfilter",
    "data_inspection_failed", "datainspectionfailed", "inputtextcontentrisk", "responsibleaipolicyviolation", "moderation_blocked", "safety")
private val contentMessages = listOf("content policy", "content filter", "content blocked", "request blocked by safety", "input data may contain inappropriate content")
private val permissionCodes = setOf("permission_denied", "permission_error", "accessdeniedexception", "insufficient_scope",
    "model_access_denied", "model_not_allowed", "authorizationerror")
private val permissionMessages = listOf("you do not have access to this model", "access to this model is denied", "not authorized to invoke", "insufficient permissions")
