package org.zooway.common.tasks;

import org.zooway.common.observability.AttemptRef;

import java.time.Instant;

/** The provider's ID for the original create request, observed before a task ID was available. */
public record ProviderTaskTrace(String providerId, String outboundModel, String providerRequestId, Instant startedAt) {
    public boolean usable() {
        return startedAt != null && providerId != null && !providerId.isBlank()
            && outboundModel != null && !outboundModel.isBlank() && AttemptRef.validId(providerRequestId);
    }
}
