package org.zooway.common.media;

import org.zooway.common.observability.AttemptRef;

import java.time.Instant;

/** Protocol's receipt for binding a newly accepted provider task to its caller. */
public record AcceptedMediaTask(String nativeId, Instant startedAt, Boolean hasInputVideo, Boolean webSearchRequested) {
    public MediaSubmission submission(String api, AttemptRef attempt, Instant gatewayStartedAt) {
        return new MediaSubmission(api, attempt.requestId(), attempt.attemptId(), gatewayStartedAt, startedAt,
                hasInputVideo, webSearchRequested);
    }
}
