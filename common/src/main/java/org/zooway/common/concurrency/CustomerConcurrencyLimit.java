package org.zooway.common.concurrency;

import java.util.UUID;

/** Customer limit for a signing team, one of its API keys, a public model or an endpoint. */
public record CustomerConcurrencyLimit(UUID ruleId, long revision, String scope, UUID teamId, String target,
                                       int limit, int preallocatePercent, int batchSize) {}
