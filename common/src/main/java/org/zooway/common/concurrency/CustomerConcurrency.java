package org.zooway.common.concurrency;

import java.util.List;
import java.util.UUID;

/** Tenant admission between Gateway and Control. All times are absolute Unix milliseconds. */
public final class CustomerConcurrency {
    private CustomerConcurrency() {}

    public record Need(UUID ruleId, long revision) {}
    public record Acquire(String podId, UUID operationId, long deadlineMs, List<Need> rules) {}

    /** A reusable slot may start work only before availableUntilMs, with a deadline no later than expiresAtMs. */
    public record Lease(UUID ruleId, long revision, UUID leaseId, int slots, boolean reusable,
                        long availableUntilMs, long expiresAtMs) {}
    public record Reply(String status, UUID blockedRuleId, List<Lease> leases) {}

    /** Absolute number of slots still retained by this Pod. Replayed returns can only reduce it. */
    public record Return(UUID leaseId, int remaining) {}
    public record Release(String podId, List<Return> leases) {}

    /** A sample of actual use inside a reusable grant. Issued capacity can remain idle on this Pod. */
    public record LeaseUse(UUID leaseId, int inFlight) {}
    public record UsageSample(String podId, long sampledAtMs, List<LeaseUse> leases) {}
}
