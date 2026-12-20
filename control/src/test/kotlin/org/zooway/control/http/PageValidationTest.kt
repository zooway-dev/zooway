package org.zooway.control.http

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.zooway.common.i18n.UiLanguage
import org.springframework.web.server.ResponseStatusException
import org.zooway.control.accounts.auth.PasswordHashClient
import org.zooway.control.accounts.idp.DirectoryResponseTooLarge
import org.zooway.control.accounts.keys.KeyGuardrails
import org.zooway.control.accounts.management.AccountImportRow
import org.zooway.control.directory.connector.cloudDirectoryConfig
import tools.jackson.databind.json.JsonMapper

internal class PageValidationTest {
    private fun failure(error: ResponseStatusException, language: String?) =
        pageFailure(MockHttpServletRequest().apply {
            if (language != null) addHeader(HttpHeaders.ACCEPT_LANGUAGE, language)
        }, error, 500)

    @Test
    fun validationDefaultsToChineseAndUsesEnglishWhenSelected() {
        val error = assertThrows(ResponseStatusException::class.java) {
            PasswordHashClient().hashPassword("short")
        }
        val source = "Password must be at least 12 characters and at most 72 UTF-8 bytes"
        for (header in listOf("en", "zh;q=0.1,en"))
            assertEquals(source, failure(error, header).message)
        for (header in listOf(null, "", "fr", "zh;q=0", "zh-CN", "en;q=0.4, zh")) {
            val page = failure(error, header)
            assertEquals(400, page.code)
            assertEquals("密码至少 12 个字符，按 UTF-8 编码最多 72 字节。", page.message)
        }
        assertEquals(source, error.reason)
    }

    @Test
    fun structuredValidationPreservesCodeFieldAndOriginalReason() {
        val error = operatorPasswordConflict("portalPassword")
        val source = "Choose different operator and portal passwords."
        val page = failure(error, "zh-CN")
        assertEquals(400, page.code)
        assertEquals("运营账号与门户账号须使用不同密码。（portalPassword）", page.message)
        assertEquals(page.message, failure(error, null).message)
        assertEquals("$source (portalPassword)", failure(error, "en").message)
        assertEquals("OPERATOR_PASSWORD_CONFLICT", error.body.properties?.get("code"))
        assertEquals("portalPassword", error.body.properties?.get("field"))
        assertEquals(source, error.reason)
    }

    @Test
    fun serviceFailuresAndRecordedSummariesUseOnlyKnownCategories() {
        val original = "Alert channel did not confirm delivery"
        val local = ResponseStatusException(HttpStatus.BAD_GATEWAY, original)
        assertEquals("告警渠道未确认送达。", failure(local, null).message)
        assertEquals(original, failure(local, "en").message)
        assertEquals(original, failure(ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, original), null).message)
        val summary = "Directory operation was not authorized."
        val oversized = DirectoryResponseTooLarge()
        val raw = requireNotNull(oversized.reason)
        val tooLarge = "目录响应超过 2 MiB，请缩小同步范围或将部门拆分为更小的子部门。"
        assertEquals(tooLarge, failure(oversized, null).message)
        for (header in listOf(null, "en", "zh-CN")) {
            UiLanguage.from(header).inContext {
                assertEquals(if (header == "en") summary else "此目录操作未经授权。", directorySummary(summary))
                assertEquals(if (header == "en") raw else tooLarge, directorySummary(raw))
                assertEquals("$summary (external)", directorySummary("$summary (external)"))
                assertEquals("", directorySummary(""))
            }
        }
        assertEquals(raw, oversized.reason)
    }

    @Test
    fun unknownMessagesAndUpstreamDetailsRemainVerbatim() {
        val invalid = assertThrows(ResponseStatusException::class.java) { label("", 64) }
        assertEquals("名称无效。", failure(invalid, "zh-CN").message)
        val others = listOf(
            ResponseStatusException(HttpStatus.BAD_GATEWAY, "Invalid name"),
            ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid name (upstream)"),
            ControlProblem(HttpStatus.BAD_REQUEST, "OTHER", "", "Invalid name"),
            ControlProblem(HttpStatus.BAD_REQUEST, "OPERATOR_PASSWORD_CONFLICT", "", "Different policy")
        )
        for (error in others) assertEquals(error.reason, failure(error, "zh-CN").message)
    }

    @Test
    fun validationArgumentsAndBatchKeysAreNeverTranslatedAsContent() {
        for (header in listOf("zh-CN", "en", null)) {
            UiLanguage.from(header).inContext {
                val invalid = assertThrows(ResponseStatusException::class.java) {
                    KeyGuardrails().unsupported("custom/{0}.参数", null)
                }
                val expected = if (header != "en") "不支持的 API Key 选项：custom/{0}.参数。"
                    else "Unsupported API key option: custom/{0}.参数"
                assertEquals(expected, failure(invalid, header).message)
                val config = JsonMapper().createObjectNode().put("corpId", "invalid value")
                val identifier = assertThrows(ResponseStatusException::class.java) { cloudDirectoryConfig("wecom", config) }
                val explanation = if (header == "en") "Invalid cloud directory identifier: corpId" else "云目录标识无效：corpId。"
                assertEquals(explanation, failure(identifier, header).message)
                val reasons = mapOf("model.contextWindow" to "Set the model context window",
                    "model.maxOutputTokens" to "payload from provider", "extension" to "Set the model context window")
                val localized = batchExplanations(reasons)
                assertEquals(reasons.keys, localized.keys)
                assertEquals(if (header != "en") "请设置模型上下文窗口。" else reasons["model.contextWindow"],
                    localized["model.contextWindow"])
                assertEquals(reasons["model.maxOutputTokens"], localized["model.maxOutputTokens"])
                assertEquals(reasons["extension"], localized["extension"])
            }
        }
    }

    @Test
    fun importsPreserveRowNumbersFieldNamesAndProtocolsBeforeBuildingItemReports() {
        for (header in listOf("zh-CN", "en", null)) {
            UiLanguage.from(header).inContext {
                val row = AccountImportRow(37, emptyMap())
                val missing = assertThrows(ResponseStatusException::class.java) { row.required("externalUsername") }
                val invalid = assertThrows(ResponseStatusException::class.java) { label("", 64) }
                val detail = invalid.importReason(row.index)
                val channel = importMessage("rate", "saleCardId", "openai-batch")
                if (header != "en") {
                    assertEquals("第 37 行：缺少 externalUsername。", missing.reason)
                    assertEquals(missing.reason, missing.importReason(row.index))
                    assertEquals("第 37 行：名称无效。", detail)
                    assertEquals("saleCardId 中没有适用于 openai-batch 的费率。", channel)
                } else {
                    assertEquals("Row 37 requires externalUsername", missing.reason)
                    assertEquals("Row 37 requires externalUsername", missing.importReason(row.index))
                    assertEquals("Row 37: Invalid name", detail)
                    assertEquals("saleCardId has no applicable rate for openai-batch", channel)
                }
            }
        }
    }
}
