package org.zooway.common.access;

import org.zooway.common.routing.ChannelRouting;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** The team settings API and each Gateway resolve exactly the same ordered, intersected grant. */
public final class BusinessPoolGrants {
    public record Preference(UUID teamId, UUID poolId, Map<String,ChannelRouting.Member> members) {}
    public record Selection(BusinessPool source, List<String> endpoints) {}
    private record Api(String model, String protocol) {}
    private record Selector(UUID team, String group, String business) {}
    private record Pool(BusinessPool row, Set<String> members) {}
    private record Owner(UUID team, UUID pool) {}
    private static final Selection DENIED = new Selection(null, List.of());
    private final Map<Api,Map<Selector,Pool>> pools = new HashMap<>();
    private final Map<Owner,Map<String,ChannelRouting.Member>> overrides = new HashMap<>();

    public BusinessPoolGrants(List<BusinessPool> rows, List<Preference> preferences) {
        for (BusinessPool row : rows) {
            var selectors = pools.computeIfAbsent(new Api(row.publicModel(), row.api()), unused -> new HashMap<>());
            selectors.put(new Selector(row.teamId(), row.groupId(), row.businessId()), new Pool(row, Set.copyOf(row.endpoints())));
        }
        for (Preference pref : preferences) overrides.put(new Owner(pref.teamId(), pref.poolId()), pref.members());
    }

    public Selection select(String model, String api, UUID team, String group, String business) {
        var rules = pools.get(new Api(model, api));
        if (rules == null) return business == null ? null : DENIED;
        var teamPool = rules.get(new Selector(team, null, business));
        var groupPool = group == null ? null : rules.get(new Selector(null, group, business));
        var platform = rules.get(new Selector(null, null, business));
        Pool selected = teamPool != null ? teamPool : groupPool != null ? groupPool : platform;
        if (selected == null) return DENIED;
        var teamLimit = rules.get(new Selector(team, null, null));
        var groupLimit = group == null ? null : rules.get(new Selector(null, group, null));
        var platformLimit = teamPool == null && groupPool == null ? rules.get(new Selector(null, null, null)) : null;
        var allowed = selected.row.endpoints().stream().filter(id -> permits(teamLimit, id) && permits(groupLimit, id)
            && permits(platformLimit, id) && permits(groupPool, id)).toList();
        var row = selected.row;
        var preference = overrides.get(new Owner(team, row.id()));
        if (preference == null || preference.isEmpty()) return new Selection(row, allowed);
        var base = row.routing();
        var members = new HashMap<String,ChannelRouting.Member>();
        if (base != null) members.putAll(base.members());
        for (String id : allowed) {
            if (preference.containsKey(id)) members.put(id, preference.get(id));
        }
        var policy = base == null ? new ChannelRouting.Policy(members, 0, 0, 0)
            : new ChannelRouting.Policy(members, base.ttft(), base.price(), base.busy(), base.priceBasis());
        return new Selection(new BusinessPool(row.id(), row.teamId(), row.groupId(), model, api, business, allowed, policy), allowed);
    }

    private static boolean permits(Pool limit, String id) { return limit == null || limit.members.contains(id); }
}
