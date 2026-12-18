package org.zooway.common.concurrency;

import java.util.List;
import java.util.Map;

/** A Gateway Pod's share of its providers' concurrency limits, including live grants from earlier UTC minutes. */
public final class ProviderConcurrency {
    private ProviderConcurrency() {}

    public record Refresh(String podId, List<Return> returns, Map<String, Integer> inFlight) {
        public Refresh(String podId, List<Return> returns) { this(podId, returns, null); }
    }
    public record Return(String providerConcurrencyKey, String requestId, int remaining) {}
    public record Lease(String requestId, int remaining, long grantedAtMs, long expiresAtMs) {}
    public record Share(int base, int target, List<Lease> leases, long baseValidUntilMs, long revision) {}
    /** Associates each endpoint with a providerConcurrencyKey, and each key with this Pod's share. */
    public record Snapshot(long round, long version, long validUntilMs, Map<String, String> endpoints, Map<String, Share> resources) {}
    /** HTTP retries replay the entire original grant request, including its allocation round. */
    public record Grant(String podId, String providerConcurrencyKey, long round, String requestId) {}
    public record Reply(String status, long round, long version, Share share) {}
}
