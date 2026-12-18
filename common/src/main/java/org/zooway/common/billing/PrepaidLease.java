package org.zooway.common.billing;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Control prices one request shape; a Gateway may spend the returned amount only for that shape. */
public final class PrepaidLease {
    private PrepaidLease() {}
    public static final String RECALL_PENDING = "WALLET_LEASE_RECALL_PENDING";

    public static boolean enabled() {
        String mode = System.getProperty("control.prepaid.reserve.mode",
                System.getenv().getOrDefault("CONTROL_PREPAID_RESERVE_MODE", "strict"));
        return switch (mode) {
            case "strict" -> false;
            case "leased" -> true;
            default -> throw new IllegalArgumentException("CONTROL_PREPAID_RESERVE_MODE must be strict or leased");
        };
    }

    public record Acquire(UUID leaseId, WalletReservation.Request request,
                          @JsonInclude(JsonInclude.Include.NON_NULL) Long holderEpoch,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String slotFence) {
        public Acquire(UUID leaseId, WalletReservation.Request request) { this(leaseId, request, null, null); }
    }
    public record Grant(String decision, UUID leaseId, String currency, BigDecimal amount,
                        BigDecimal perRequest, long maxOutputTokens, Instant validUntil, Instant serverTime, String strictReason) {
        public Grant(String decision, UUID leaseId, String currency, BigDecimal amount,
                     BigDecimal perRequest, long maxOutputTokens, Instant validUntil, Instant serverTime) {
            this(decision, leaseId, currency, amount, perRequest, maxOutputTokens, validUntil, serverTime, null);
        }
        public Grant(String decision, UUID leaseId, String currency, BigDecimal amount,
                     BigDecimal perRequest, long maxOutputTokens, Instant validUntil) {
            this(decision, leaseId, currency, amount, perRequest, maxOutputTokens, validUntil, Instant.now());
        }
        public static Grant strict() {
            return strict(null);
        }
        public static Grant strict(String reason) {
            return new Grant("strict", null, "", BigDecimal.ZERO, BigDecimal.ZERO, 0L, Instant.EPOCH, Instant.now(), reason);
        }
    }
    /** A sealed lease has exactly one final unused amount. Repeating the same return is safe. */
    public record Returned(UUID leaseId, BigDecimal unused) {}
    public record Heartbeat(String gatewayInstance, List<Returned> returns,
                            @JsonInclude(JsonInclude.Include.NON_NULL) Long holderEpoch,
                            @JsonInclude(JsonInclude.Include.NON_NULL) String slotFence) {
        public Heartbeat(String gatewayInstance, List<Returned> returns) { this(gatewayInstance, returns, null, null); }
    }
    public record HeartbeatReply(List<UUID> recall) {}
}
