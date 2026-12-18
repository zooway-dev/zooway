package org.zooway.common.billing

import org.zooway.common.catalog.InferenceApi

/** Both report routing and native settlement must agree about which observations belong to one item. */
data class NativeUsageItem(val endpoint: String, val kind: String, val item: String) {
    val taskId = if (item.startsWith("task:")) item.substringAfter(':').takeIf(String::isNotBlank) else null

    companion object {
        val events = setOf("media_upstream_result", "realtime_response_usage", "inference_upstream_result", "native_delivery")

        fun identify(kind: String?, endpoint: String?, attempt: String?, api: String?, response: String?, task: String?): NativeUsageItem? {
            if (kind !in events || endpoint.isNullOrBlank() || attempt.isNullOrBlank()) return null
            if (kind == "realtime_response_usage") return if (response.isNullOrBlank()) null
                else NativeUsageItem(endpoint, kind, "turn:${attempt.length}:$attempt:$response")
            if (InferenceApi.recognizes(api) && (kind == "inference_upstream_result" || kind == "native_delivery"))
                return NativeUsageItem(endpoint, "inference_upstream_result", "attempt:$attempt")
            if (kind == "inference_upstream_result") return null
            if (api == "openai-images" || api == "dashscope-image-sync" || api == "ark-images")
                return NativeUsageItem(endpoint, "media_upstream_result", "attempt:$attempt")
            if (kind == "native_delivery") return null
            return NativeUsageItem(endpoint, "media_upstream_result", if (task.isNullOrBlank()) "attempt:$attempt" else "task:$task")
        }
    }
}
