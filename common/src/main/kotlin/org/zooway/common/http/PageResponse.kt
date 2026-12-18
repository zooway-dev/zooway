package org.zooway.common.http

import com.fasterxml.jackson.annotation.JsonInclude

/** HTTP contract shared by the Control page API and the Gateway's operator diagnostics. */
@JsonInclude(JsonInclude.Include.ALWAYS)
data class PageResponse(val code: Int, val data: Any?, val message: String) {
    companion object {
        fun success(data: Any?) = PageResponse(200, data, "")

        fun failure(code: Int, detail: String?, requestId: String): PageResponse {
            val message = when {
                code == 500 -> "服务器内部故障，请稍后重试（请求id：${requestId}）。"
                !detail.isNullOrBlank() -> detail
                else -> when (code) {
                    400 -> "请求参数无效。"
                    401 -> "请登录后重试。"
                    403 -> "当前账号没有执行此操作的权限。"
                    404 -> "请求的资源不存在。"
                    405 -> "此接口不支持当前请求方法。"
                    409 -> "当前资源状态冲突，请刷新后重试。"
                    412 -> "数据版本已变更，请重新加载后重试。"
                    413 -> "请求体过大。"
                    415 -> "此接口不支持当前请求的内容类型。"
                    422 -> "请求内容未通过校验。"
                    429 -> "请求过于频繁，请稍后重试。"
                    502 -> "下游服务未成功响应。"
                    503 -> "服务暂时不可用，请稍后重试。"
                    504 -> "等待下游服务响应超时。"
                    else -> "请求未能完成（${code}）。"
                }
            }
            return PageResponse(code, null, message)
        }
    }
}
