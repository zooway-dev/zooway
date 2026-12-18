package org.zooway.control.directory

import org.zooway.control.accounts.idp.DirectoryResponseTooLarge
import org.zooway.control.directory.connector.CloudDirectoryConfig
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.server.ResponseStatusException

internal class CloudDirectoryNetworkTest {
    @Test fun `directory payloads allow exactly two MiB and login keeps its existing 256 KiB budget`(@TempDir dir: Path) {
        var size = 0
        var chunked = false
        val calls = AtomicInteger()
        VendorHttpsFixture(dir,"wecom",CloudDirectoryConfig("corp","1",agentId="1001")) { exchange ->
            calls.incrementAndGet()
            val payload = """{"value":"""" + "x".repeat(size - 12) + """"}"""
            val bytes = payload.toByteArray()
            check(bytes.size == size)
            exchange.sendResponseHeaders(200,if (chunked) 0L else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }.use { fixture ->
            val target = "https://qyapi.weixin.qq.com/cgi-bin/user/list"
            size = 256 * 1024
            assertTrue(fixture.network.getJson(fixture.origin.resolve("/login")).isObject)
            size++
            assertThrows(ResponseStatusException::class.java) { fixture.network.getJson(fixture.origin.resolve("/login")) }
            for (streamed in listOf(false,true)) {
                chunked = streamed
                size = 2 * 1024 * 1024
                assertTrue(fixture.call().get(target).isObject)
                size++
                val e = assertThrows(DirectoryResponseTooLarge::class.java) {
                    fixture.call().get(target,mapOf("access_token" to fixture.secret))
                }
                assertEquals(503,e.statusCode.value())
                assertTrue("subdepartments" in e.reason.orEmpty())
                assertFalse(fixture.secret in e.toString())
            }
            val original = calls.get()
            assertThrows(ResponseStatusException::class.java) { fixture.call().get("https://open.feishu.cn/anything") }
            assertEquals(original,calls.get())
        }
    }
}
