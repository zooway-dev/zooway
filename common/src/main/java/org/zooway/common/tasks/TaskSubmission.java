package org.zooway.common.tasks;

import org.zooway.common.media.MediaPrepaidLimits;
import org.zooway.common.observability.AttemptRef;

import java.util.UUID;

/** Original owner, public contract and route of a recoverable Batch or Media create. */
public record TaskSubmission(String requestId, String attemptId, String owner, String api,
                             String endpointId, String publicModel, String inputFileId, long createdAt,
                             Long dispatchedAt, ProviderTaskTrace providerTrace, int retries, boolean retryPending,
                             Integer providerStatus, String providerMessage, UUID keyId, MediaPrepaidLimits mediaLimits) {
    /** Only Control may set this response header after rolling back an unadmitted submission. */
    public static final String ADMISSION_DENIED = "X-Gateway-Task-Admission-Denied";
    public enum Denial { CUSTOMER_REQUEST, CUSTOMER_ENDPOINT, PROVIDER }
    public String kind() { return api.equals("openai-batch") ? "batch" : "media"; }
    public AttemptRef attempt() { return new AttemptRef(requestId, attemptId); }

    public TaskSubmission dispatched(String nextAttempt, long time) {
        return new TaskSubmission(requestId, nextAttempt, owner, api, endpointId, publicModel, inputFileId,
                createdAt, time, null, retries + (retryPending ? 1 : 0), false, null, null, keyId, mediaLimits);
    }
}
