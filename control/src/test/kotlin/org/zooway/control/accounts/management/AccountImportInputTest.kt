package org.zooway.control.accounts.management

import org.zooway.common.access.operatorAllows
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.server.ResponseStatusException
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

internal class AccountImportInputTest {
    private val input = AccountImportInput(JsonMapper.shared())

    private fun read(type: String, bytes: ByteArray) = input.read(MockHttpServletRequest().apply {
        contentType = type
        setContent(bytes)
    })

    private fun read(type: String, body: String) = read(type, body.toByteArray())

    @Test fun jsonAndCsvReachTheSameTypedFieldsWithoutNormalizingCredentials() {
        val id = UUID.randomUUID()
        val json = """{"items":[{"userId":"$id","login":"Li","password":" space,\"λ\"\n ","enabled":false,"permissions":["accounts","audit"]}]}"""
        val csv = "\uFEFFuserId,login,password,enabled,permissions\r\n$id,Li,\" space,\"\"λ\"\"\n \",false,accounts|audit\r\n"
        for (row in listOf(read("application/json", json).single(), read("text/csv; charset=utf-8", csv).single())) {
            row.only("userId","login","password","enabled","permissions")
            assertEquals(0, row.index)
            assertEquals(id, row.uuid("userId"))
            assertEquals("Li", row.required("login"))
            assertEquals(" space,\"λ\"\n ", row.required("password"))
            assertEquals(false, row.flag("enabled"))
            assertEquals(setOf("accounts","audit"), row.names("permissions"))
        }
    }

    @Test fun boundedAndUnambiguousDocumentsAreRequiredBeforeAnyImport() {
        fun invalid(type: String, body: String) {
            assertEquals(400, assertThrows(ResponseStatusException::class.java) { read(type, body) }.statusCode.value())
        }
        invalid("text/csv", "name,name\nx,y")
        invalid("text/csv", "name,code\n\"open")
        invalid("text/csv", "name\n\"quoted\"trailing")
        invalid("text/csv", "name,code\none")
        invalid("text/csv", "name\n" + "row\n".repeat(201))
        invalid("application/json", "[{\"a\":1,\"a\":2}]")
        invalid("application/json", "[{}] true")
        invalid("application/json", """{"items":[{}],"unexpected":true}""")
        invalid("application/json", "[]")
        invalid("text/csv", "a".repeat(1_048_577))
        assertThrows(ResponseStatusException::class.java) { read("text/csv", byteArrayOf(0xc0.toByte(), 0x80.toByte())) }
        assertEquals(200, read("text/csv","name\n" + "row\n".repeat(200)).size)
    }

    @Test fun importRoutesUseIndependentPermissionsAtBothServiceBoundaries() {
        assertTrue(operatorAllows(setOf("accounts"), "/admin/accounts/org/import", "POST"))
        assertFalse(operatorAllows(setOf("security"), "/admin/accounts/org/import", "POST"))
        assertFalse(operatorAllows(setOf("accounts"), "/admin/accounts/org/import", "GET"))
        for (route in listOf("/admin/accounts/operators/import", "/admin/accounts/identity-providers")) {
            assertTrue(operatorAllows(setOf("security"), route, "POST"))
            assertFalse(operatorAllows(setOf("accounts"), route, "POST"))
        }
    }
}
