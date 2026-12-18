package org.zooway.common.media;

import java.time.Instant;

/** The original public request and supplier attempt that created an asynchronous media task. */
public record MediaSubmission(String api, String requestId, String attemptId, Instant gatewayStartedAt,
                             Instant attemptStartedAt, Boolean hasInputVideo, Boolean webSearchRequested) {}
