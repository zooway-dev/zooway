package org.zooway.protocol.llm.conversion

import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

internal val nodes: JsonNodeFactory = JsonNodeFactory.instance
internal fun obj(): ObjectNode = nodes.objectNode()
internal fun arr(): ArrayNode = nodes.arrayNode()
internal fun reject(field: String): Nothing =
    throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Protocol conversion cannot represent $field. Use a native endpoint for this feature.")

internal fun JsonNode.fields(vararg allowed: String) {
    if (!isObject) reject("a non-object value")
    propertyNames().firstOrNull { it !in allowed }?.let(::reject)
}

internal fun JsonNode.string(field: String): String = get(field)?.takeIf { it.isString }?.stringValue() ?: reject(field)
internal fun JsonNode.array(field: String): JsonNode = get(field)?.takeIf { it.isArray } ?: reject(field)
internal fun JsonNode.optionalArray(field: String): Collection<JsonNode> {
    val value = get(field)?.takeUnless { it.isNull } ?: return emptyList()
    if (!value.isArray) reject(field)
    return value.values()
}
internal fun ObjectNode.copyPresent(name: String, value: JsonNode?) {
    if (value != null && !value.isNull) set(name, value)
}

internal sealed interface Part {
    data class Text(val text: String) : Part
    data class Call(val id: String, val name: String, val args: ObjectNode) : Part
    data class Result(val id: String, val name: String, val text: String) : Part
}
internal data class Turn(val role: String, val parts: List<Part>)
internal data class FunctionTool(val name: String, val description: JsonNode?, val schema: ObjectNode)
internal data class Conversation(
    val turns: MutableList<Turn> = mutableListOf(),
    val tools: MutableList<FunctionTool> = mutableListOf(),
    var choice: String? = null,
    var namedChoice: String? = null,
    var parallelCalls: Boolean? = null,
    var maxOutput: JsonNode? = null,
    var temperature: JsonNode? = null,
    var topP: JsonNode? = null,
)
