package org.zooway.common.metrics;

import java.util.LinkedHashMap;
import java.util.Map;

final class MetricFields {
    private MetricFields() {}

    static Map<String, Object> fields(Object... pairs) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put((String) pairs[i], pairs[i + 1]);
        }
        return result;
    }
}
