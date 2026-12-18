package org.zooway.common.media;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Gateway-authorized media jobs and their durable results, scoped to one signing team. */
public final class MediaBatch {
    private MediaBatch() {}

    public record Submission<T>(String idempotencyKey, String fingerprint, UUID keyId, List<Item<T>> items) {}
    public record Item<T>(String customId, String api, String model, String endpoint, String taskPath,
                          T body, Integer rejectedStatus, String error) {}
    public record Work<T>(UUID requestId, UUID attemptId, UUID teamId, UUID keyId, Instant startedAt,
                          String api, String model, String endpoint, T body) {}
    public record Completion<T>(UUID attemptId, int status, boolean dispatched, boolean outcomeUnknown, T result, String error) {}
}
