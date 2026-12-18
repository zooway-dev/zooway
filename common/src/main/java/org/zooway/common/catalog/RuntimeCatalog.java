package org.zooway.common.catalog;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.zooway.common.credentials.SealedCredential;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** One committed catalog revision shared by Gateway and Protocol. Endpoint lists preserve routing priority. */
public record RuntimeCatalog(long revision, List<Provider> providers, List<Endpoint> endpoints, List<Publication> publications,
                             List<TaskRetryRule> taskRetryRules, ChatFailover chatFailover, Outbound outbound,
                             List<SystemPromptPrefix> systemPromptPrefixes,
                             @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> credentialKeyChecks) {
    public RuntimeCatalog {
        systemPromptPrefixes = systemPromptPrefixes == null ? List.of() : List.copyOf(systemPromptPrefixes);
        credentialKeyChecks = credentialKeyChecks == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(credentialKeyChecks));
    }

    public RuntimeCatalog(long revision, List<Provider> providers, List<Endpoint> endpoints, List<Publication> publications,
                          List<TaskRetryRule> taskRetryRules, ChatFailover chatFailover, Outbound outbound,
                          List<SystemPromptPrefix> systemPromptPrefixes) {
        this(revision, providers, endpoints, publications, taskRetryRules, chatFailover, outbound, systemPromptPrefixes, Map.of());
    }
    public RuntimeCatalog(long revision, List<Provider> providers, List<Endpoint> endpoints, List<Publication> publications,
                          List<TaskRetryRule> taskRetryRules, ChatFailover chatFailover) {
        this(revision, providers, endpoints, publications, taskRetryRules, chatFailover, null, List.of());
    }

    public record SystemPromptPrefix(String scope, String target, String prefix, UUID version) {}

    public record Outbound(Map<String, Transport> providers, Map<String, Transport> endpoints,
                           Map<String, Compat> transforms, Isolation security) {}
    public record Transport(Map<String, String> upstreamHeaders, Map<String, String> upstreamHeaderGenerators,
                            Proxy proxy, String usageFormat, List<ForbiddenRule> forbiddenRules) {
        public static final Set<String> MANAGED_HEADERS = Set.of(
                "host", "content-length", "transfer-encoding", "connection", "keep-alive", "upgrade", "http2-settings",
                "te", "trailer", "expect", "proxy-connection", "proxy-authorization", "proxy-authenticate",
                "content-type", "content-encoding", "accept", "accept-encoding", "authorization", "x-api-key",
                "x-goog-api-key", "x-goog-user-project", "x-amz-security-token", "x-amz-date", "x-amz-content-sha256",
                "x-business-id", "cookie", "set-cookie", "x-request-id", "request-id",
                "x-attempt-id", "x-request-deadline-ms", "x-ds-trace-id", "x-gateway-attempt-result", "x-gateway-public-model",
                "x-gateway-channel-outcome", "x-gateway-probe-id", "x-gateway-system-prompt-versions",
                "x-gateway-endpoint-id", "x-gateway-failover", "x-gateway-request-profile", "x-gateway-task-error",
                "x-gateway-prepaid-max-output-tokens", "x-gateway-media-prepaid-limits", "x-gateway-gemini-action", "x-gateway-allow-protocol-conversion",
                "x-gateway-key-id", "x-gateway-team-id", "x-gateway-user-id", "x-gateway-task-admission-denied",
                "x-gateway-batch-filename", "x-gateway-batch-provider", "x-gateway-media-acceptance", "x-gateway-media-create-trace",
                "x-gateway-media-owner", "x-gateway-media-started-at", "x-gateway-media-submission", "x-gateway-media-terminal-status");
    }
    public record Proxy(String type, String host, Integer port, String usernameEnv, String passwordEnv) {}
    public record ForbiddenRule(org.zooway.common.routing.ChannelRouting.Cause cause, String code, String messagePrefix) {}
    public record Compat(List<String> stripFields, List<String> rewriteRules, Boolean hideUnrequestedUsageFrame) {}
    public record Isolation(String defaultUserAgent, Boolean passthroughAnthropicBeta, Boolean hideProviderInErrors,
                            List<String> extraBlockedUpstreamHeaders) {}
    public record Provider(String id, String baseUrl, String apiKeyEnv, SealedCredential managedCredential) {
        public Provider(String id, String baseUrl, String apiKeyEnv) { this(id, baseUrl, apiKeyEnv, null); }

        // The namespace selects the adapter. The full ID still owns the credentials, routing and task records.
        public static final String BAILIAN_BEIJING = "bailian-beijing";
        public static boolean isBailian(String id) {
            return BAILIAN_BEIJING.equals(id) || (id.startsWith("bailian.") && id.length() > "bailian.".length());
        }
    }

    /** Applies to a received provider error on async creation. Counts additional submissions after the first. */
    public record TaskRetryRule(String providerId, int status, String messageContains, int maxRetries) {}

    /** An endpoint's explicit set replaces the default, including when the set is empty. */
    public record ChatFailover(Set<Integer> defaultStatuses, Map<String, Set<Integer>> endpointStatuses) {}

    public record Endpoint(String id, String providerId, String modelId, String upstreamModel, String providerEndpointId,
                           Set<String> protocols, String profile, Map<String, String> requestProfiles,
                           Boolean requestStreamUsage, String apiKeyEnv, Boolean enabled, Set<String> taskProtocols,
                           Set<String> approvedProtocols, String validationStatus, String validationError,
                           Map<String, String> protocolConversions, Long maxOutputTokens, Map<String, Set<String>> unsupportedCapabilities,
                           SealedCredential managedCredential) {
        public Endpoint(String id, String providerId, String modelId, String upstreamModel, String providerEndpointId,
                        Set<String> protocols, String profile, Map<String, String> requestProfiles, Boolean requestStreamUsage,
                        String apiKeyEnv, Boolean enabled, Set<String> taskProtocols, Set<String> approvedProtocols,
                        String validationStatus, String validationError, Map<String, String> protocolConversions,
                        Long maxOutputTokens, Map<String, Set<String>> unsupportedCapabilities) {
            this(id, providerId, modelId, upstreamModel, providerEndpointId, protocols, profile, requestProfiles,
                    requestStreamUsage, apiKeyEnv, enabled, taskProtocols, approvedProtocols, validationStatus, validationError,
                    protocolConversions, maxOutputTokens, unsupportedCapabilities, null);
        }
        public Endpoint {
            protocolConversions = protocolConversions == null ? Map.of() : Map.copyOf(protocolConversions);
            unsupportedCapabilities = unsupportedCapabilities == null ? Map.of() : Map.copyOf(unsupportedCapabilities);
        }
    }

    /** Protocol checked this endpoint against the exact catalog revision in the request URL. */
    public record EndpointCheck(String endpointId, String error) {}

    public record Publication(String publicModel, String modelId, List<String> endpointIds, Map<String, String> requestProfiles,
                              Map<String, List<String>> apiEndpoints) {
        public Publication {
            if (apiEndpoints == null) apiEndpoints = Map.of();
        }

        public Publication(String publicModel, String modelId, List<String> endpointIds, Map<String, String> requestProfiles) {
            this(publicModel, modelId, endpointIds, requestProfiles, Map.of());
        }
    }
}
