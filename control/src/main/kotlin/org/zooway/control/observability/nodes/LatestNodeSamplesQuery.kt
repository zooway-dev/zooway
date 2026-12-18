package org.zooway.control.observability.nodes

// The live node view and Netty alerts both read the latest sample per JVM in the requested interval.
internal const val LATEST_NODE_SAMPLES = """WITH RECURSIVE bounds(lo,hi) AS (VALUES (?::timestamptz,?::timestamptz)), boots AS (
    (SELECT boot_id,module FROM runtime_node_sample,bounds WHERE sampled_at BETWEEN lo AND hi ORDER BY boot_id,module LIMIT 1)
    UNION ALL SELECT n.* FROM boots b,bounds CROSS JOIN LATERAL (
        SELECT boot_id,module FROM runtime_node_sample WHERE (boot_id,module)>(b.boot_id,b.module)
        AND sampled_at BETWEEN lo AND hi ORDER BY boot_id,module LIMIT 1) n)
    SELECT b.boot_id,b.module,s.sampled_at,s.data FROM boots b,bounds CROSS JOIN LATERAL (
        SELECT sampled_at,data FROM runtime_node_sample WHERE boot_id=b.boot_id AND module=b.module AND NOT deleted
        AND sampled_at BETWEEN lo AND hi ORDER BY sampled_at DESC LIMIT 1) s"""
