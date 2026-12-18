package org.zooway.control.catalog.runtime

import org.zooway.control.catalog.BEDROCK_CONVERSE
import org.zooway.control.catalog.publication.AVAILABLE_ENDPOINTS
import org.zooway.control.catalog.publication.ConversionSupport
import org.zooway.control.catalog.publication.ProtocolSupport
import org.springframework.jdbc.core.JdbcTemplate

/** Describe only routes the current publication can actually select. Endpoint and provider identities stay private. */
internal fun JdbcTemplate.protocolSupport(publicModels: Array<String>): Map<String, List<ProtocolSupport>> {
    val routes = query("""SELECT DISTINCT a.public_model, s.api, e.protocol_conversions::jsonb ->> s.api AS target
        FROM $AVAILABLE_ENDPOINTS a JOIN catalog_endpoint e ON e.id=a.endpoint_id
        CROSS JOIN LATERAL unnest(a.protocols) s(api)
        WHERE a.public_model=ANY(?::text[]) ORDER BY a.public_model,s.api,target""", { row, _ ->
        Triple(row.getString(1), row.getString(2), row.getString(3))
    }, publicModels)
    return routes.groupBy { it.first }.mapValues { (_, model) ->
        model.groupBy { it.second }.map { (api, entries) ->
            val converted = entries.mapNotNull { it.third }.map { target -> ConversionSupport(target, limitations(api, target)) }
            val mode = when {
                converted.isEmpty() -> "native"
                entries.any { it.third == null } -> "mixed"
                else -> "converted"
            }
            ProtocolSupport(api, mode, converted)
        }
    }
}

private fun limitations(source: String, target: String): List<String> = buildList {
    add("可转换完整文本历史、一个候选、客户端函数及结果。媒体、托管工具、strict 函数约束和未支持的请求字段在外发前返回 4xx。")
    add("文本增量逐次返回。函数参数收齐后交付，SSE 事件、分片边界和调用标识按入站协议重建。")
    if (source == "openai-chat" || source == "openai-responses")
        add("开头的 developer 与 system 指令会合并。历史中途插入系统指令无法转换。")
    when (source) {
        "anthropic-messages" -> add("转换会丢失 cache_control 缓存断点。带签名的思考块、标记为错误的工具结果、非标准版本及 beta 请求需走原生渠道。上游迟报用量时，起始事件先显示零，末次事件再给出已知累计值。")
        "openai-chat" -> add("多个 choices、logprobs 和供应商专用思考字段需走原生渠道。")
        "openai-responses" -> add("已有 response 或 conversation 引用、托管工具状态和不可重放的输出项无法迁移。")
        "google-gemini" -> add("结构化函数结果会转换为文本。带 thoughtSignature 或自定义安全配置的请求需走原生渠道。使用 cachedContent 的客户端需改传完整上下文。countTokens 需原生 Gemini。")
    }
    if (target == "anthropic-messages") add("上游必须收到 max_tokens。请求省略时使用已授权的上限或型号的最大输出配置。")
    if (target == "google-gemini") add("输入按 Gemini 的 systemInstruction 与 user/model 角色重组。禁用并行工具调用的请求无法转换，原生安全评级在其他协议中没有对应字段。")
    if (target == BEDROCK_CONVERSE) add("上游通过 Bedrock Converse 接收消息和工具。停止原因按客户端协议映射，流式事件会重组。可用工具还取决于该型号。")
}
