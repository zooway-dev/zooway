package org.zooway.common.access;

import org.zooway.common.concurrency.CustomerConcurrencyLimit;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Gateway's read-only projection. Keyed by the SHA-256 digest of a random model API key. */
public record AccessSnapshot(Map<String, Client> keys, Map<UUID, Set<String>> teamModels,
                             Map<String, Map<String, Set<String>>> publicationEndpoints,
                             List<CustomerConcurrencyLimit> customerConcurrencyLimits, List<BusinessPool> businessPools,
                             List<BusinessPoolGrants.Preference> poolPreferences, UUID modelApiProbeKey,
                             List<String> additionalKeyHeaders) {
    public AccessSnapshot {
        Objects.requireNonNull(keys, "keys");
        Objects.requireNonNull(teamModels, "teamModels");
        if (publicationEndpoints == null) publicationEndpoints = Map.of();
        if (customerConcurrencyLimits == null) customerConcurrencyLimits = List.of();
        if (businessPools == null) businessPools = List.of();
        if (poolPreferences == null) poolPreferences = List.of();
        if (additionalKeyHeaders == null) additionalKeyHeaders = List.of();
    }

    public AccessSnapshot(Map<String, Client> keys, Map<UUID, Set<String>> teamModels) {
        this(keys, teamModels, Map.of(), List.of(), List.of());
    }
    public AccessSnapshot(Map<String, Client> keys, Map<UUID, Set<String>> teamModels,
                          Map<String, Map<String, Set<String>>> publicationEndpoints,
                          List<CustomerConcurrencyLimit> limits, List<BusinessPool> pools) {
        this(keys, teamModels, publicationEndpoints, limits, pools, List.of(), null, List.of());
    }

    /** Customer rate masks use bit 1 for the Key, 2 for its member, and 4 for its team. */
    public record Client(UUID keyId, UUID userId, UUID teamId, boolean retryEnabled, boolean affinityEnabled, long revision,
                         String groupId, Instant expiresAt, Set<String> allowedModels, Integer rpmLimit,
                         Boolean allowProtocolConversion, Set<String> allowedIps, int customerRpmScopes, int customerTpmScopes,
                         Boolean unlimitedPostpaidChat, Boolean prepaidLeaseChat) {
        public Client {
            if (allowedModels == null) allowedModels = Set.of();
            if (allowedIps == null) allowedIps = Set.of();
            allowProtocolConversion = Boolean.TRUE.equals(allowProtocolConversion);
            unlimitedPostpaidChat = Boolean.TRUE.equals(unlimitedPostpaidChat);
            prepaidLeaseChat = Boolean.TRUE.equals(prepaidLeaseChat);
        }
        public Client(UUID keyId, UUID userId, UUID teamId, boolean retryEnabled, boolean affinityEnabled, long revision,
                      String groupId, Instant expiresAt, Set<String> allowedModels, Integer rpmLimit,
                      Boolean allowProtocolConversion, Set<String> allowedIps, int customerRpmScopes, int customerTpmScopes,
                      Boolean unlimitedPostpaidChat) {
            this(keyId,userId,teamId,retryEnabled,affinityEnabled,revision,groupId,expiresAt,allowedModels,rpmLimit,
                allowProtocolConversion,allowedIps,customerRpmScopes,customerTpmScopes,unlimitedPostpaidChat,false);
        }
        public Client(UUID keyId, UUID userId, UUID teamId, boolean retryEnabled, boolean affinityEnabled, long revision, String groupId) {
            this(keyId, userId, teamId, retryEnabled, affinityEnabled, revision, groupId, null, Set.of(), null, false, Set.of(), 0, 0);
        }
        public Client(UUID keyId, UUID userId, UUID teamId, boolean retryEnabled, boolean affinityEnabled, long revision,
                      String groupId, Instant expiresAt, Set<String> allowedModels, Integer rpmLimit, Boolean allowProtocolConversion,
                      Set<String> allowedIps, int customerRpmScopes, int customerTpmScopes) {
            this(keyId,userId,teamId,retryEnabled,affinityEnabled,revision,groupId,expiresAt,allowedModels,rpmLimit,
                allowProtocolConversion,allowedIps,customerRpmScopes,customerTpmScopes,false);
        }
        public Client(UUID keyId, UUID userId, UUID teamId, boolean retryEnabled, boolean affinityEnabled, long revision,
                      String groupId, Instant expiresAt, Set<String> allowedModels, Integer rpmLimit, Boolean allowProtocolConversion) {
            this(keyId,userId,teamId,retryEnabled,affinityEnabled,revision,groupId,expiresAt,allowedModels,rpmLimit,allowProtocolConversion,Set.of(),0,0);
        }
        public boolean permits(String model) { return allowedModels.isEmpty() || allowedModels.contains(model); }
    }
    public record Preference(String endpointId, Instant deliveredAt) {
        public Preference(String endpointId) { this(endpointId, null); }
    }
}
