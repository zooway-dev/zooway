package org.zooway.protocol.llm.validation

import com.networknt.schema.ExecutionContext
import com.networknt.schema.MessageSourceError
import com.networknt.schema.SchemaContext
import com.networknt.schema.format.Format
import com.networknt.schema.keyword.FormatValidator
import com.networknt.schema.path.NodePath
import java.net.URI
import java.net.URISyntaxException
import java.util.function.Supplier
import tools.jackson.databind.JsonNode

private val imageDataPrefixes = listOf("jpeg", "png", "gif", "webp").map { "data:image/$it;base64," }

internal interface RequestFormatProvider {
    val formats: List<RequestFormat>
}

internal fun requestFormats(providers: List<RequestFormatProvider>): List<Format> {
    val formats = standardFormats + providers.flatMap { it.formats }
    val names = HashSet<String>()
    for (format in formats) require(names.add(format.name)) { "Duplicate request format '${format.name}'" }
    return formats
}

// JSON Schema maxLength counts code points. Some wire contracts limit the encoded bytes.
private fun fitsUtf8(node: JsonNode, limit: Int): Boolean =
    !node.isString || node.stringValue().let { it.length <= limit && it.toByteArray(Charsets.UTF_8).size <= limit }

private val standardFormats: List<Format> = listOf(
    RequestFormat("utf8-32-bytes") { fitsUtf8(it, 32) },
    RequestFormat("utf8-512-bytes") { fitsUtf8(it, 512) },
    RequestFormat("ascii-tool-name") { node ->
        !node.isString || node.stringValue().all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' }
    },
    RequestFormat("image-source") { node ->
        !node.isString || validImageSource(node.stringValue())
    },
    RequestFormat("image-data-url") { node ->
        !node.isString || hasImageData(node.stringValue())
    },
    RequestFormat("unique-tool-names") { node ->
        val names = HashSet<String>()
        !node.isArray || node.all { tool ->
            val type = tool.path("type")
            val name = if (type.asString("") == "function") tool.path("function").path("name") else type
            !name.isString || names.add(name.stringValue())
        }
    },
    RequestFormat("reminder-before-user") { node ->
        !node.isArray || (0 until node.size()).all { index ->
            node.path(index).path("role").asString("") != "latest_reminder" ||
                node.path(index + 1).path("role").asString("") == "user"
        }
    },
)

private fun hasImageData(value: String) = imageDataPrefixes.any { value.startsWith(it, ignoreCase = true) && value.length > it.length }

private fun validImageSource(value: String): Boolean {
    if (hasImageData(value)) return true
    if (!value.startsWith("https://", ignoreCase = true) && !value.startsWith("http://", ignoreCase = true)) return false
    if (value.codePointCount(0, value.length) > 8192) return false
    return try {
        !URI(value).rawAuthority.isNullOrBlank()
    } catch (_: URISyntaxException) {
        false
    }
}

internal class RequestFormat(private val id: String, private val accepts: (JsonNode) -> Boolean) : Format {
    override fun getName() = id

    // The default format error reads the instance as a string. A tool or message list is an array.
    override fun validate(
        context: ExecutionContext, schema: SchemaContext, node: JsonNode, root: JsonNode, path: NodePath,
        assertionsEnabled: Boolean, error: Supplier<MessageSourceError.Builder>, validator: FormatValidator,
    ) {
        if (assertionsEnabled && !accepts(node)) context.addError(error.get().arguments(id, node.nodeType.name).build())
    }
}
