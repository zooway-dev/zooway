package org.zooway.common.tasks;

/** Result of one async task creation or a read-only check for its receipt. */
public record SubmissionResult(String attemptId, String disposition, Integer providerStatus, String providerMessage) {}
