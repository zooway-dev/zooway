package org.zooway.common.billing;

import org.zooway.common.billing.measurement.InferenceMeasure;
import org.zooway.common.media.MediaPrepaidLimits;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Admission for one logical model request, including all of its permitted failover attempts. */
public final class WalletReservation {
    private WalletReservation() {}
    public static final String BUSY = "WALLET_ADMISSION_BUSY";

    public record Request(UUID teamId, String requestId, String publicModel, String api,
                          List<String> endpointIds, Instant acceptedAt, String gatewayInstance, UUID keyId,
                          Long requestedMaxOutputTokens, Long bodyBytes, InferenceMeasure inference, Long rateEstimate,
                          Boolean webSearch, Long catalogRevision) {
        public Request withOutputLimit(long output) {
            return new Request(teamId,requestId,publicModel,api,endpointIds,acceptedAt,gatewayInstance,keyId,output,bodyBytes,inference,rateEstimate,webSearch,catalogRevision);
        }
        public Request withRateEstimate(Long estimate) {
            return new Request(teamId,requestId,publicModel,api,endpointIds,acceptedAt,gatewayInstance,keyId,requestedMaxOutputTokens,bodyBytes,inference,estimate,webSearch,catalogRevision);
        }
        public Request(UUID teamId, String requestId, String publicModel, String api,List<String> endpointIds, Instant acceptedAt,
                       String gatewayInstance, UUID keyId,Long requestedMaxOutputTokens,Long bodyBytes,InferenceMeasure inference,Long rateEstimate,Boolean webSearch) {
            this(teamId,requestId,publicModel,api,endpointIds,acceptedAt,gatewayInstance,keyId,requestedMaxOutputTokens,bodyBytes,inference,rateEstimate,webSearch,null);
        }
        public Request(UUID teamId, String requestId, String publicModel, String api,List<String> endpointIds, Instant acceptedAt,
                       String gatewayInstance, UUID keyId,Long requestedMaxOutputTokens,Long bodyBytes,InferenceMeasure inference,Long rateEstimate) {
            this(teamId,requestId,publicModel,api,endpointIds,acceptedAt,gatewayInstance,keyId,requestedMaxOutputTokens,bodyBytes,inference,rateEstimate,null);
        }
        public Request(UUID teamId, String requestId, String publicModel, String api,List<String> endpointIds, Instant acceptedAt,
                       String gatewayInstance, UUID keyId,Long requestedMaxOutputTokens,Long bodyBytes,InferenceMeasure inference) {
            this(teamId,requestId,publicModel,api,endpointIds,acceptedAt,gatewayInstance,keyId,requestedMaxOutputTokens,bodyBytes,inference,null);
        }
        public Request(UUID teamId, String requestId, String publicModel, String api, List<String> endpointIds, Instant acceptedAt,
                       String gatewayInstance, UUID keyId, Long requestedMaxOutputTokens, Long bodyBytes) {
            this(teamId, requestId, publicModel, api, endpointIds, acceptedAt, gatewayInstance, keyId, requestedMaxOutputTokens, bodyBytes, null);
        }
        public Request(UUID teamId,String requestId,String publicModel,String api,List<String> endpointIds,Instant acceptedAt,String gatewayInstance,UUID keyId,Long requestedMaxOutputTokens) {
            this(teamId,requestId,publicModel,api,endpointIds,acceptedAt,gatewayInstance,keyId,requestedMaxOutputTokens,null);
        }
        public Request(UUID teamId, String requestId, String publicModel, String api, List<String> endpointIds, Instant acceptedAt, String gatewayInstance, UUID keyId) {
            this(teamId, requestId, publicModel, api, endpointIds, acceptedAt, gatewayInstance, keyId, null);
        }
        public Request(UUID teamId, String requestId, String publicModel, String api, List<String> endpointIds, Instant acceptedAt, String gatewayInstance) {
            this(teamId, requestId, publicModel, api, endpointIds, acceptedAt, gatewayInstance, null);
        }
    }
    public record Grant(Boolean prepaid, String currency, BigDecimal amount, Long maxOutputTokens, MediaPrepaidLimits mediaLimits, RealtimeFunding.Limits realtimeLimits) {
        public Grant(Boolean prepaid, String currency, BigDecimal amount, Long maxOutputTokens, MediaPrepaidLimits mediaLimits) {
            this(prepaid, currency, amount, maxOutputTokens, mediaLimits, null);
        }
        public Grant(Boolean prepaid, String currency, BigDecimal amount, Long maxOutputTokens) {
            this(prepaid, currency, amount, maxOutputTokens, null);
        }
        public Grant {
            Objects.requireNonNull(prepaid, "Missing wallet admission decision");
        }
    }
    public record Release(UUID teamId) {}
}
