package org.zooway.common.delegation

const val ENDPOINT_ID_HEADER = "X-Gateway-Endpoint-Id"
const val ALLOW_CONVERSION_HEADER = "X-Gateway-Allow-Protocol-Conversion"
const val SYSTEM_PROMPT_VERSIONS_HEADER = "X-Gateway-System-Prompt-Versions"
const val INFERENCE_INPUT_ATTEMPT_HEADER = "X-Gateway-Inference-Input-Attempt"
// Private hop. A successful provider header closes the window for retaining the prompt on failure.
const val PROVIDER_ACCEPTED_HEADER = "X-Gateway-Provider-Accepted"
const val PREPAID_MAX_OUTPUT_HEADER = "X-Gateway-Prepaid-Max-Output-Tokens"
const val MIXED_CATALOG_REVISION_HEADER = "X-Gateway-Mixed-Catalog-Revision"
const val NOT_DISPATCHED = "not_dispatched"

const val ATTEMPT_RESULT_HEADER = "X-Gateway-Attempt-Result"
// Private streaming completion trailer (or a Reactor Context callback in embedded mode).
const val STREAM_RESULT_HEADER = "X-Gateway-Stream-Result"
// Gateway lists the mismatch and provider statuses it accepts. Only Protocol may label the response.
const val FAILOVER_HEADER = "X-Gateway-Failover"
const val UNEXPECTED_EVENT_STREAM = "unexpected_event_stream"
const val PROVIDER_HTTP_ERROR = "provider_http_error"
const val MEDIA_GATEWAY_START = "X-Gateway-Media-Started-At"
const val MEDIA_BATCH_RECEIPT = "X-Gateway-Media-Batch-Receipt"
const val MEDIA_PREPAID_LIMITS = "X-Gateway-Media-Prepaid-Limits"
const val MEDIA_ASYNC_OPTION = "X-Gateway-Media-Async-Option"
const val INFERENCE_PATH = "/internal/inference"
