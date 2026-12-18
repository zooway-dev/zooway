package org.zooway.common.access;

import org.zooway.common.routing.ChannelRouting;
import java.util.List;
import java.util.UUID;

/** Ordered endpoint grant for a public model, API and optional business identifier. */
public record BusinessPool(UUID id, UUID teamId, String groupId, String publicModel, String api,
                           String businessId, List<String> endpoints, ChannelRouting.Policy routing, boolean cacheAffinityRisk) {
    public BusinessPool {
        cacheAffinityRisk = endpoints != null && endpoints.size() > 1;
    }
    public BusinessPool(UUID id, UUID teamId, String groupId, String publicModel, String api, String businessId,
                        List<String> endpoints, ChannelRouting.Policy routing) {
        this(id, teamId, groupId, publicModel, api, businessId, endpoints, routing, false);
    }
    public BusinessPool(UUID id, UUID teamId, String groupId, String publicModel, String api, String businessId, List<String> endpoints) {
        this(id, teamId, groupId, publicModel, api, businessId, endpoints, null);
    }
    public static final String HEADER = "X-Business-Id";


    /** The HTTP field carries one case-sensitive ASCII identifier. */
    public static boolean validBusinessId(String id) {
        if (id == null || id.isEmpty() || id.length() > 128) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                    || c == '-' || c == '_' || c == '.')) return false;
        }
        return true;
    }
}
