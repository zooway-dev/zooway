package org.zooway.common.metrics;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/** Each running module publishes fixed, code-defined fields, with pod identity supplied by the scrape target. */
public final class BusinessMetrics {
    public enum Module { GATEWAY, PROTOCOL, CONTROL }
    private static final Map<Module,Supplier<Map<String,Long>>> sources = new ConcurrentHashMap<>();

    private BusinessMetrics() {}

    public static AutoCloseable register(Module module, Supplier<Map<String,Long>> snapshot) {
        sources.put(module, snapshot);
        return () -> sources.remove(module, snapshot);
    }

    public static Map<String,Map<String,Long>> snapshot() {
        var result = new LinkedHashMap<String,Map<String,Long>>();
        for (Module module : Module.values()) {
            var source = sources.get(module);
            if (source != null) result.put(module.name().toLowerCase(Locale.ROOT), source.get());
        }
        return result;
    }

    public static String prometheus() {
        var text = new StringBuilder();
        snapshot().forEach((module, fields) -> fields.forEach((field, value) -> {
            String name = "zooway_" + module + "_" + field;
            text.append("# TYPE ").append(name).append(field.endsWith("_total") ? " counter\n" : " gauge\n");
            text.append(name).append(' ').append(value).append('\n');
        }));
        return text.toString();
    }
}
