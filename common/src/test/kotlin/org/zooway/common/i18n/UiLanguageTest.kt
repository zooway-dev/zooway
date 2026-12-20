package org.zooway.common.i18n

import org.zooway.common.http.PageResponse
import java.util.PropertyResourceBundle
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.context.i18n.LocaleContextHolder

internal class UiLanguageTest {
    private fun bundle(name: String, locale: String): PropertyResourceBundle {
        val path = "/org/zooway/common/i18n/${name}_$locale.properties"
        return requireNotNull(javaClass.getResourceAsStream(path)) { path }.bufferedReader(Charsets.UTF_8)
            .use { PropertyResourceBundle(it) }
    }

    private fun placeholders(value: String): List<Int> {
        val result = mutableListOf<Int>()
        var start = -1
        for ((index, char) in value.withIndex()) {
            when (char) {
                '{' -> {
                    require(start == -1) { value }
                    start = index + 1
                }
                '}' -> {
                    require(start >= 0) { value }
                    result.add(value.substring(start, index).toInt())
                    start = -1
                }
            }
        }
        require(start == -1) { value }
        return result.sorted()
    }

    @Test fun `raw language bundles have the same keys nonempty values and numbered placeholders`() {
        for (name in listOf("messages", "validation")) {
            val zh = bundle(name, "zh_CN")
            val en = bundle(name, "en")
            assertTrue(zh.keySet().isNotEmpty())
            assertEquals(zh.keySet(), en.keySet())
            for (key in zh.keySet()) {
                val original = zh.getString(key)
                val translation = en.getString(key)
                assertTrue(original.isNotBlank() && translation.isNotBlank(), key)
                assertFalse(translation.any { it in '\u4e00'..'\u9fff' }, key)
                assertEquals(placeholders(original), placeholders(translation), key)
            }
        }
    }

    @Test fun `the most preferred supported language is selected without a host-dependent fallback`() {
        for (header in listOf(null, "", "de, *", "zh-HK", "en;q=0", "en;q=3", "en;q=1.001", "en;q=xyz",
            "en;q=0.10,zh-CN;q=0.11", "zh,en", "enable")) {
            assertEquals(UiLanguage.ZH_CN, UiLanguage.from(header), header)
        }
        for (header in listOf("en", "EN-gb", "fr, en-US", "en;q=0.5, zh;q=0.500", "zh;q=0, EN;q=1.0")) {
            assertEquals(UiLanguage.EN, UiLanguage.from(header), header)
        }
    }

    @Test fun `page language changes only the message and does not reveal server errors`() {
        val english = UiLanguage.from("en")
        val id = "request-42"
        assertEquals(PageResponse(401, null, "Sign in and try again."), PageResponse.failure(401, null, id, english))
        val error = PageResponse.failure(500, "internal-only", id, english)
        assertEquals(500, error.code)
        assertNull(error.data)
        assertEquals("Internal server error. Try again later (request ID request-42).", error.message)
        assertEquals("请登录后重试。", PageResponse.failure(401, null, id, UiLanguage.from(null)).message)
        assertEquals("upstream {0}", PageResponse.failure(422, "upstream {0}", id, english).message)
        assertEquals("Cost exceeds receivables by 0.00006350 CNY",
            english.text("cost.over", "0.00006350", "CNY"))
    }

    @Test fun `executor work restores its caller locale even after failure`() {
        val previous = LocaleContextHolder.getLocaleContext()
        UiLanguage.EN.inContext {
            assertEquals(UiLanguage.EN, UiLanguage.current())
            assertThrows(IllegalStateException::class.java) {
                UiLanguage.ZH_CN.inContext {
                    assertEquals("请登录后重试。", uiText("page.401"))
                    error("expected")
                }
            }
            assertEquals("Sign in and try again.", uiText("page.401"))
        }
        assertSame(previous, LocaleContextHolder.getLocaleContext())
    }
}
