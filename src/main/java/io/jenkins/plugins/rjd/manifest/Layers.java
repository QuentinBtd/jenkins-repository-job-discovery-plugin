package io.jenkins.plugins.rjd.manifest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Property layering. Fields apply individually; explicit {@code false} is kept; nested maps
 * ({@code postSync}, {@code postSync.parameters}, {@code postSync.retry}) merge by key; lists replace.
 * Null never reaches here (YAML null is dropped during validation, meaning "inherit").
 */
public final class Layers {
    private Layers() {}

    @SuppressWarnings("unchecked")
    public static Map<String, Object> merge(Map<String, Object> base, Map<String, Object> overlay) {
        Map<String, Object> out = new LinkedHashMap<>(base);
        if (overlay == null) {
            return out;
        }
        overlay.forEach((k, v) -> {
            Object prev = out.get(k);
            if (v instanceof Map && prev instanceof Map) {
                out.put(k, merge((Map<String, Object>) prev, (Map<String, Object>) v));
            } else {
                out.put(k, v);
            }
        });
        return out;
    }
}
