package org.zooway.common.catalog.rewrite

import org.zooway.common.catalog.ChatApi
import org.zooway.common.catalog.RewriteRules
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

private const val MAX_WRITES = 16 * 1024

// A transport may accept either snake_case or camelCase. Treat aliases and the same names
// inside vendor option envelopes as protected too. Only the literal path is ever written.
private fun key(name: String) = name.lowercase().filterNot { it == '_' || it == '-' }

private val reserved = setOf(
    "model", "modelid", "provider", "providerid", "deployment", "endpoint", "endpointid", "routing", "route",
    "stream", "streamoptions", "includeusage", "usage", "messages", "input", "contents", "prompt", "system",
    "systemprompt", "instructions", "systeminstruction", "tools", "toolchoice", "toolconfig", "functions", "functioncall",
    "functiondeclarations", "functioncallingconfig", "tooldefinitions", "inputschema",
    "responseformat", "outputformat", "responseschema", "responsejsonschema", "jsonschema", "structuredoutputs",
    "structuredoutput", "text", "outputconfig",
    "n", "bestof", "candidatecount", "numreturnsequences", "numbeams", "servicetier",
    "maxtokens", "maxcompletiontokens", "maxoutputtokens", "maxnewtokens", "maxtokenstosample", "maxlength",
    "reasoning", "reasoningeffort", "thinking", "thinkingconfig", "thinkingbudget", "budgettokens", "reasoningbudget",
    "thinkingbudgettokens", "reasoningbudgettokens", "reasoningtokens", "thinkingtokens", "tokenbudget",
    "thinkingtokenbudget", "reasoningtokenbudget", "reasoningmaxtokens", "thinkingmaxtokens", "thinkinglevel",
    "maxreasoningtokens", "maxthinkingtokens", "modalities", "responsemodalities", "audio", "imageconfig", "speechconfig",
    "previousresponseid", "conversation", "background", "container", "session", "sessionid", "generatecontentrequest",
    "websearchoptions", "fileids", "attachments", "retrieval", "cachedcontent", "filedata", "grounding", "storereferences",
    "filesearch", "datasources", "enablesearch", "websearch", "mcpservers", "authorization", "apikey", "accesskey",
    "headers", "extraheaders", "baseurl",
)
private val dangerousKeys = setOf("prototype", "constructor", "proto")

private val reservedByApi = mapOf(
    ChatApi.CHAT_COMPLETIONS to setOf("prediction", "websearchpreview"),
    ChatApi.RESPONSES to setOf("maxtoolcalls", "truncation", "include", "contextmanagement"),
    ChatApi.MESSAGES to setOf("anthropicversion", "anthropicbeta", "contextmanagement", "cachecontrol"),
    ChatApi.GEMINI to setOf("responsemimetype", "mediaresolution", "safetysettings"),
)

private fun checkedPath(api: ChatApi, rule: RewriteRules.Body, path: String): List<String> {
    require(path.length in 1..128) { "Invalid rewrite path length" }
    val parts = path.split('.')
    require(parts.size <= 4) { "Rewrite path too deep" }
    for ((index, part) in parts.withIndex()) {
        require(part.isNotEmpty() && part.first() !in '0'..'9' && part.first() != '-' &&
            part.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }) { "Invalid rewrite field" }
        val name = key(part)
        require(name.isNotEmpty() && name !in dangerousKeys) { "Invalid rewrite key" }
        // A direct metadata label is opaque text or a scalar, never a vendor option envelope.
        if (index == 1 && parts.size == 2 && (parts[0] == "metadata" || parts[0] == "client_metadata")) continue
        require(name !in reserved && name !in reservedByApi.getValue(api)) { "Reserved rewrite field" }
        if (name == "generationconfig") {
            require(api == ChatApi.GEMINI && part == "generationConfig" && index == 0 && parts.size > 1) {
                "Use a field within Gemini generationConfig"
            }
        }
        if (name == "store" || name == "enablethinking") {
            require(path == (if (name == "store") "store" else "enable_thinking") &&
                (rule.op() == "delete" || rule.value()?.isBoolean == true)) { "Expected a boolean switch" }
            // Responses always operate statelessly, even when an upstream defaults to storage.
            if (api == ChatApi.RESPONSES && name == "store") {
                require(rule.op() != "delete" && !rule.value().booleanValue()) { "Responses requires store=false" }
            }
        }
    }
    return parts
}

private fun List<String>.parentIn(body: ObjectNode, create: Boolean): ObjectNode? {
    var parent = body
    for (index in 0 until lastIndex) {
        val name = this[index]
        val current = parent.get(name)
        if (current == null || current.isNull) {
            if (!create) return null
            parent = parent.putObject(name)
        } else {
            require(current is ObjectNode) { "Rewrite path crosses a non-object field" }
            parent = current
        }
    }
    return parent
}

private class FieldEdit(val path: List<String>, val op: String, val value: RewriteValue, val fixedBytes: Int?) {
    // Include the key, punctuation and any new enclosing objects even if they already exist.
    val keyBytes = path.sumOf { it.length + 6 }

    fun apply(body: ObjectNode, values: RewriteValues): Int {
        val parent = checkNotNull(path.parentIn(body, create = true))
        val field = path.last()
        if (op == "default" && parent.hasNonNull(field)) return 0
        val rendered = value.json(values)
        parent.set(field, rendered)
        return keyBytes + (fixedBytes ?: rendered.wireBytes())
    }
}

private fun JsonNode.wireBytes() = toString().toByteArray(Charsets.UTF_8).size

// Administration may extend the upstream dialect, not change the types of known protocol fields.
private fun RewriteValue.checkFieldType(path: List<String>, rule: RewriteRules.Body) {
    val integer = numeric && (rule.value() == null || rule.value().isIntegralNumber)
    val string = rule.value()?.isString == true || rule.value() == null && !numeric
    val valid = when (path.first()) {
        "temperature", "top_p", "frequency_penalty", "presence_penalty" -> path.size == 1 && numeric
        "top_k", "seed" -> path.size == 1 && integer
        "parallel_tool_calls" -> path.size == 1 && rule.value()?.isBoolean == true
        "user", "stop", "prompt_cache_key" -> path.size == 1 && string
        "stop_sequences" -> false // Array-valued parameters may be removed but not rebuilt from scalars.
        "metadata" -> path.size > 1 && (path[1] != "user_id" || path.size == 2 && string)
        "client_metadata" -> path.size == 2 && string
        "generationConfig" -> when (path[1]) {
            "temperature", "topP", "frequencyPenalty", "presencePenalty" -> path.size == 2 && numeric
            "topK", "seed" -> path.size == 2 && integer
            "stopSequences" -> false
            else -> true
        }
        else -> true
    }
    require(valid) { "Incorrect rewrite field type" }
}

private fun RewriteRules.Body.compileValue(path: List<String>): RewriteValue? = when (op()) {
    "set", "default" -> RewriteValue.compile(value(), template(), generator()).also {
        it.checkFieldType(path, this)
    }
    "delete" -> {
        require((value() == null || value().isNull) && template() == null && generator() == null) {
            "Delete does not accept a value"
        }
        null
    }
    else -> throw IllegalArgumentException("Unknown body rewrite operation")
}

/** One immutable program per actual upstream protocol. Only the attempt's own JSON tree is mutable. */
class BodyRewrites private constructor(
    private val removals: List<List<String>>,
    private val edits: List<FieldEdit>,
    private val limit: BodyLimit?,
) {
    /** An explicit deletion may remove a caller extension. Never let set/default hide it before admission. */
    fun strip(request: ObjectNode) {
        for (path in removals) path.parentIn(request, create = false)?.remove(path.last())
    }

    fun inject(request: ObjectNode, values: RewriteValues, maxOutputTokens: Long?) {
        var bytes = if (limit == null) 0 else BodyLimit.MAX_BYTES
        for (edit in edits) {
            bytes += edit.apply(request, values)
            require(bytes <= MAX_WRITES) { "Rendered body rewrites exceed 16 KiB" }
        }
        limit?.apply(request, maxOutputTokens)
    }

    companion object {
        fun compile(api: ChatApi, rules: List<RewriteRules.Body>): BodyRewrites? {
            if (rules.isEmpty()) return null
            require(api in reservedByApi && rules.size <= 32) { "Invalid body rewrite group" }
            val removals = mutableListOf<List<String>>()
            val edits = mutableListOf<FieldEdit>()
            var limit: BodyLimit? = null
            val fields = mutableSetOf<String>()
            val parents = mutableSetOf<String>()
            for (rule in rules) {
                requireNotNull(rule) { "Missing body rewrite" }
                val path = requireNotNull(rule.path()) { "Missing rewrite field" }
                if (rule.op() == "capOutput") {
                    require(limit == null) { "Conflicting output limits" }
                    limit = BodyLimit(api, path, rule)
                    continue
                }
                val parts = checkedPath(api, rule, path)
                require(fields.add(path) && path !in parents) { "Conflicting rewrite fields" }
                for (i in path.indices) if (path[i] == '.') {
                    val parent = path.substring(0, i)
                    require(parent !in fields) { "Conflicting rewrite fields" }
                    parents.add(parent)
                }
                val value = rule.compileValue(parts)
                if (value == null) removals.add(parts)
                else edits += FieldEdit(parts, rule.op(), value, rule.value()?.wireBytes())
            }
            val fixedBytes = edits.sumOf { it.keyBytes + (it.fixedBytes ?: 0) } + if (limit == null) 0 else BodyLimit.MAX_BYTES
            require(fixedBytes <= MAX_WRITES) { "Body rewrites exceed 16 KiB" }
            return BodyRewrites(removals, edits, limit)
        }
    }
}
