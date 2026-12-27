package org.zooway.control.catalog.publication

internal const val OPEN_PUBLICATION_AUDIENCE = "(cardinality(p.group_ids)=0 AND cardinality(p.contract_tags)=0)"

/** Public routes expose only protocols already validated by Protocol and included by this publication. */
internal const val AVAILABLE_ENDPOINTS = """(
    SELECT p.public_model,e.id AS endpoint_id,approved.protocols,link.public_quote
    FROM catalog_publication p
    JOIN catalog_model anchor ON anchor.id=p.model_id AND NOT anchor.deleted
    JOIN catalog_vendor owner ON owner.id=anchor.vendor_id AND NOT owner.deleted
    JOIN catalog_publication_endpoint link ON link.public_model=p.public_model AND NOT link.deleted
    JOIN catalog_endpoint e ON e.id=link.endpoint_id AND e.enabled AND NOT e.deleted
    JOIN catalog_provider supplier ON supplier.id=e.provider_id AND NOT supplier.deleted
    JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
    JOIN catalog_vendor v ON v.id=m.vendor_id AND NOT v.deleted
    CROSS JOIN LATERAL (
        SELECT CASE WHEN p.api_endpoints::jsonb='{}'::jsonb THEN e.approved_protocols
            ELSE ARRAY(SELECT api FROM unnest(e.approved_protocols) allowed(api)
                       WHERE jsonb_exists(p.api_endpoints::jsonb -> api,e.id)
                         AND (api=ANY(e.protocols) OR NOT p.allow_mixed_models OR NOT EXISTS (
                             SELECT FROM catalog_publication_endpoint x WHERE x.public_model=p.public_model
                               AND x.model_id<>p.model_id AND NOT x.deleted AND jsonb_exists(p.api_endpoints::jsonb -> api,x.endpoint_id))))
        END AS protocols
    ) approved
    WHERE p.active AND NOT p.deleted AND cardinality(approved.protocols)>0
        AND (e.model_id=p.model_id OR p.allow_mixed_models AND p.api_endpoints::jsonb<>'{}'::jsonb))"""
