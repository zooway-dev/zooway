package org.zooway.control.routing.scope

/** The two fingerprints bind persisted health and outstanding probes to the same endpoint and credential until rotation. */
internal const val CHANNEL_TARGETS = """(
    SELECT e.id,
        'endpoint:' || md5(json_build_array(e.id,e.provider_id,e.model_id,nullif(e.upstream_model,''),
            nullif(e.provider_endpoint_id,''),keys.endpoint_key,keys.provider_key,nullif(p.base_url,''),
            e.outbound,p.outbound)::text) AS endpoint_scope,
        'credential:' || md5(json_build_array(p.id,nullif(p.base_url,''),
            coalesce(keys.endpoint_key,keys.provider_key,e.id))::text) AS credential_scope
    FROM catalog_endpoint e JOIN catalog_provider p ON p.id=e.provider_id
    CROSS JOIN LATERAL (SELECT
        coalesce('managed:' || nullif(e.credential_fingerprint,''),nullif(e.api_key_env,'')) AS endpoint_key,
        coalesce('managed:' || nullif(p.credential_fingerprint,''),nullif(p.api_key_env,'')) AS provider_key) keys
    WHERE e.enabled AND NOT e.deleted AND NOT p.deleted)"""
