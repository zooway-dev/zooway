package org.zooway.protocol.media

import org.zooway.common.media.MediaPrepaidLimits
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal fun invalidPrepaidMedia(reason: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, reason)

internal fun JsonNode.allowMediaFields(vararg names: String) {
    if (!isObject || propertyNames().any { it !in names }) invalidPrepaidMedia("Unsupported prepaid media field")
}

internal fun ObjectNode.setMediaInt(name: String, default: Int, minimum: Int, maximum: Int) {
    val value = get(name)
    if (default !in minimum..maximum) invalidPrepaidMedia("The reserved limit is too low for $name")
    if (value == null) put(name, default)
    else if (!value.isIntegralNumber || !value.canConvertToInt() || value.intValue() !in minimum..maximum)
        invalidPrepaidMedia("$name must be between $minimum and $maximum")
}

internal fun ObjectNode.fixedMediaValue(name: String, expected: String?) {
    if (expected == null) return
    val value = get(name)
    if (value != null && (!value.isString || !value.stringValue().equals(expected, ignoreCase = true)))
        invalidPrepaidMedia("Prepaid $name is $expected")
    put(name, expected)
}

internal fun ObjectNode.mediaObject(name: String): ObjectNode {
    val value = get(name) ?: return putObject(name)
    return value as? ObjectNode ?: invalidPrepaidMedia("Expected an object for $name")
}

internal fun mediaImageReferences(images: JsonNode?): Int = when {
    images == null -> 0
    images.isString -> 1
    images.isArray && images.all { it.isString } -> images.size()
    else -> invalidPrepaidMedia("Expected image references")
}

internal fun MediaPrepaidLimits.checkImageInputs(count: Int) {
    if (count > (maxInputImages() ?: 0)) invalidPrepaidMedia("Too many prepaid reference images")
}
