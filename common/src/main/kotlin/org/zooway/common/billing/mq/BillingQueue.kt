package org.zooway.common.billing.mq

import org.zooway.common.billing.NativeUsageItem
import org.zooway.common.observability.AttemptRef
import java.security.MessageDigest
import java.util.HexFormat
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectWriter

/** A receipt carries the original JSON bytes. The transport never reserializes financial evidence. */
class BillingMqMessage private constructor(identity: Lazy<String>, val partitionKey: String, val requestId: String,
    val attemptId: String, val service: String, val eventType: String, bytes: Lazy<ByteArray>, val stream: String? = null) {
    val payload by bytes
    val eventId by identity
    val digest: String get() = sha256(payload)
    constructor(eventId: String, partitionKey: String, requestId: String, attemptId: String, service: String,
                eventType: String, payload: ByteArray) :
        this(lazyOf(eventId),partitionKey,requestId,attemptId,service,eventType,lazyOf(payload))

    companion object {
        const val KEY_HEADER = "X-Gateway-Billing-Key"
        const val ROUTING_FIELD = "billingPartitionKey"

        fun fromFields(raw: ByteArray, field: (String) -> String?) = financial(lazyOf(raw),field)

        fun queued(event: Map<String, Any?>, writer: ObjectWriter, stream: String? = null): BillingMqMessage {
            val fields = event.mapValues { freeze(it.value) }
            val bytes = lazy(LazyThreadSafetyMode.PUBLICATION) { writer.writeValueAsBytes(fields) }
            fun field(k: String) = fields[k]?.toString()
            if (stream == null) return financial(bytes, ::field)
            val request = field("requestId")
            val service = requireNotNull(field("service"))
            return BillingMqMessage(lazyOf(""),observationKey(stream, request, service),request.orEmpty(),
                field("attemptId").orEmpty(),service,requireNotNull(field("event")),bytes,stream)
        }

        // Unattributed traces have no request order to preserve. Keep the original body and group them by service.
        fun observationKey(stream: String, request: String?, service: String): String {
            if (request == null && stream == "trace") return service
            require(!request.isNullOrEmpty()) { "Missing observation request ID" }
            return request
        }

        // Producers may reuse a reconciliation tree or byte buffer after returning to the Netty pipeline.
        private fun freeze(value: Any?): Any? = when (value) {
            is JsonNode -> value.deepCopy()
            is ByteArray -> value.copyOf()
            is Map<*, *> -> value.mapValues { freeze(it.value) }
            is Collection<*> -> value.map(::freeze)
            is Array<*> -> value.map(::freeze)
            else -> value
        }

        private fun financial(bytes: Lazy<ByteArray>, field: (String) -> String?): BillingMqMessage {
            val request = requireNotNull(field("requestId"))
            val attempt = requireNotNull(field("attemptId"))
            val service = requireNotNull(field("service"))
            val kind = requireNotNull(field("event"))
            val native = NativeUsageItem.identify(kind, field("endpointId"), attempt, field("api"),
                field("upstreamResponseId"), field("nativeTaskId"))
            val delegated = field(ROUTING_FIELD)
            require(delegated == null || service == "protocol" && (kind == "attempt_started" || kind == "attempt_finished") && AttemptRef.validId(delegated))
            val partition = key(field("prepaidLeaseId"), native, delegated ?: request)
            val id = lazy(LazyThreadSafetyMode.PUBLICATION) { identify(request, attempt, service, kind, native) }
            return BillingMqMessage(id, partition, request, attempt, service, kind, bytes)
        }
        fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun framed(fields: List<String>) = fields.joinToString("") { "${it.length}:$it" }
        fun identify(request: String, attempt: String, service: String, kind: String, native: NativeUsageItem?): String =
            sha256(framed(listOf(request,attempt,service,kind,native?.item.orEmpty())).toByteArray())
        fun key(lease: String?, native: NativeUsageItem?, request: String): String = when {
            !lease.isNullOrEmpty() -> lease
            native != null -> framed(listOf(native.endpoint,native.kind,native.item))
            else -> request
        }
    }
}

data class BillingMqPosition(val topic: String, val partition: Int, val offset: Long)
data class BillingMqRecord(val position: BillingMqPosition, val eventId: String, val key: String, val value: ByteArray,
                           val requestId: String = "", val attemptId: String = "", val service: String = "", val eventType: String = "",
                           val stream: String? = null)

/** Return immediately. Complete the stage on durable broker acknowledgement and reuse the same identity when retrying. */
interface BillingMqProducer : AutoCloseable {
    fun publish(message: BillingMqMessage): java.util.concurrent.CompletionStage<BillingMqPosition>
}

/** Deliver in partition order. Only a successful return from persist permits broker acknowledgement. */
interface BillingMqConsumer : AutoCloseable {
    fun receive(persist: (List<BillingMqRecord>) -> Unit)
    fun drain(persist: (List<BillingMqRecord>) -> Unit)
}
