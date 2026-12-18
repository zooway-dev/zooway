package org.zooway.protocol.provider.ark

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

internal class ArkImageTest {
    private val mapper = JsonMapper.shared()
    private val model = "doubao-seedream-5-5-261028"
    private fun json(body: String) = mapper.readTree(body) as ObjectNode

    @Test fun `only layer decomposition accepts a missing or blank prompt and neither accepts nonstrings`() {
        fun rejected(request: ObjectNode) {
            val failure = assertThrows(ResponseStatusException::class.java) { ArkImage.validate(request, model) }
            assertEquals(HttpStatus.BAD_REQUEST, failure.statusCode)
            assertEquals("Expected an image prompt", failure.reason)
        }
        val layers = json("""{"layer_decomposition":true,"image":"https://media.example/source.png"}""")
        ArkImage.validate(layers, model)
        rejected(json("{}"))
        for (value in listOf("", "   ")) {
            ArkImage.validate(layers.deepCopy().put("prompt", value), model)
            rejected(mapper.createObjectNode().put("prompt", value))
        }
        for (value in listOf("null", "123", "false", "[]", "{}")) {
            val request = json("""{"prompt":$value}""")
            rejected(request)
            rejected(layers.deepCopy().set("prompt", request.get("prompt")))
        }
        ArkImage.validate(json("""{"prompt":"cat"}"""), model)
    }

    @Test fun `a valid URL takes precedence and every other image needs a base64 string`() {
        fun count(images: String) = ArkImage.resultCount(json("""{"data":[$images]}"""))
        val first = """{"url":"https://media.example/a.png","b64_json":false}"""
        assertEquals(1, count(first))
        assertEquals(2, count("""$first,{"url":"invalid","b64_json":"YQ=="}"""))
        assertNull(count("""$first,{}"""))
        for (value in listOf("null", "1234", "true", "[]", "{}", "\"\"", "\"not+base64!\"")) {
            assertNull(count("""$first,{"b64_json":$value}"""), value)
        }
    }
}
