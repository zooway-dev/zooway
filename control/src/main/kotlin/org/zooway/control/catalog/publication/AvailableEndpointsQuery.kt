package org.zooway.control.catalog.publication

internal const val OPEN_PUBLICATION_AUDIENCE = "(cardinality(p.group_ids)=0 AND cardinality(p.contract_tags)=0)"

/** Public routes expose only protocols already validated by Protocol and included by this publication. */
internal const val AVAILABLE_ENDPOINTS = """(
    SELECT p.public_model,e.id AS endpoint_id,approved.protocols,link.public_quote
    FROM catalog_publication p
    JOIN catalog_publication_endpoint link ON link.public_model=p.public_model AND NOT link.deleted
    JOIN catalog_endpoint e ON e.id=link.endpoint_id AND e.enabled AND NOT e.deleted
    JOIN catalog_provider supplier ON supplier.id=e.provider_id AND NOT supplier.deleted
    JOIN catalog_model m ON m.id=e.model_id AND NOT m.deleted
    JOIN catalog_vendor v ON v.id=m.vendor_id AND NOT v.deleted
    CROSS JOIN LATERAL (
        SELECT CASE WHEN p.api_endpoints::jsonb='{}'::jsonb THEN e.approved_protocols
            ELSE ARRAY(SELECT api FROM unnest(e.approved_protocols) allowed(api)
                       WHERE jsonb_exists(p.api_endpoints::jsonb -> api,e.id))
        END AS protocols
    ) approved
    WHERE p.active AND NOT p.deleted AND cardinality(approved.protocols)>0)"""
