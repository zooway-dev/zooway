package org.zooway.protocol.batch

import org.zooway.common.catalog.ChatApi
import org.zooway.protocol.lifecycle.TaskCreationWindow
import reactor.core.publisher.Mono
import tools.jackson.databind.node.ObjectNode

/** The registry binds an adapter when preparing a Batch route. Ordinary OpenAI jobs pass through unchanged. */
internal interface BatchProviderAdapter {
    val usageFormat: String
    fun forProvider(providerId: String): BatchProviderAdapter = this
    val supportsCreateRecovery: Boolean get() = false

    fun rowError(request: ObjectNode): String? = null
    /** Only the copy used to determine the prepaid bound may be adjusted here. */
    fun prepareOutputCheck(checked: ObjectNode) {}

    fun mark(request: ObjectNode, attemptId: String) {}
    fun publicMetadata(reply: ObjectNode) {}
    fun find(file: String, attempt: String, window: TaskCreationWindow, fetch: (String?) -> Mono<ObjectNode>): Mono<String> =
        Mono.empty()
}

// This fallback is not registered as a Spring component: only installed formats can expose Batch.
internal object StandardBatchAdapter : BatchProviderAdapter {
    override val usageFormat = ChatApi.CHAT_COMPLETIONS.profile
}
