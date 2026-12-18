package org.zooway.common.routing;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Private Control / Gateway contract. Epoch and probe token fence late observations. */
public final class ChannelRouting {
    private ChannelRouting() {}
    public static final String OUTCOME = "X-Gateway-Channel-Outcome";
    public static final String PROBE = "X-Gateway-Probe-Id";


    public record Member(int priority, double weight) {}
    public enum PriceBasis { SALE, PURCHASE }
    public record Policy(Map<String, Member> members, double ttft, double price, double busy, PriceBasis priceBasis) {
        public Policy { if (priceBasis == null) priceBasis = PriceBasis.SALE; }
        public Policy(Map<String, Member> members, double ttft, double price, double busy) {
            this(members, ttft, price, busy, PriceBasis.SALE);
        }
    }
    public enum Cause { CREDENTIAL, BILLING, PERMISSION, CONTENT, UNKNOWN_FORBIDDEN, CLIENT, OTHER, RATE_LIMIT, SERVER }
    public record Target(String endpointScope, String credentialScope) {
        public String scope(Cause cause) {
            return cause == Cause.CREDENTIAL || cause == Cause.BILLING ? credentialScope : endpointScope;
        }
        public List<String> scopes() { return List.of(endpointScope, credentialScope); }
    }
    public record State(long epoch, long untilMs, long leaseUntilMs, String reason) {}
    public record View(Map<String, Target> targets, Map<String, State> states, int serverThreshold, long serverWindowMs, long graceMs) {}
    public record Fault(String scope, long epoch, Cause cause, UUID sample, long atMs, long retryAtMs, UUID probe) {}
    public record Claim(String endpoint, UUID token, long remainingMs) {}
    public record Lease(boolean granted, long untilMs) {}
    public record QuoteRequest(UUID teamId, String model, String api, List<String> endpoints, boolean price, boolean ttft, boolean busy, PriceBasis priceBasis) {
        public QuoteRequest { if (priceBasis == null) priceBasis = PriceBasis.SALE; }
    }
    public record Metric(String currency, Double price, Double ttft, Double busy) {}
    public record Metrics(Map<String, Metric> endpoints) {}
}
