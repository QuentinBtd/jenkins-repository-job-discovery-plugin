package io.jenkins.plugins.rjd.manifest;

import io.jenkins.plugins.rjd.config.PostSyncEvent;
import io.jenkins.plugins.rjd.util.AntGlob;
import io.jenkins.plugins.rjd.util.Paths;
import io.jenkins.plugins.rjd.util.Template;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Runtime twin of {@code schemas/*.schema.json}: strict structural validation with path-specific errors.
 * {@code SchemaAlignmentTest} keeps the field sets of both in sync.
 */
public final class Schema {
    /** A field validator: returns the normalized value or records an error. */
    interface Field {
        Object check(Object value, String path, List<String> errors);
    }

    static final Map<String, Field> POST_SYNC = new LinkedHashMap<>();
    static final Map<String, Field> RETRY = new LinkedHashMap<>();
    /** Inheritable job properties (repository defaults, pipelines, rules, sidecar, overrides). */
    static final Map<String, Field> JOB_PROPS = new LinkedHashMap<>();

    static final Map<String, Field> DEFAULTS = new LinkedHashMap<>();
    static final Map<String, Field> PIPELINE = new LinkedHashMap<>();
    static final Map<String, Field> RULE = new LinkedHashMap<>();
    static final Map<String, Field> FOLDER = new LinkedHashMap<>();
    static final Map<String, Field> MANIFEST = new LinkedHashMap<>();
    static final Map<String, Field> LOCAL = new LinkedHashMap<>();

    private Schema() {}

    /** Validate an object against {@code spec}; unknown fields are errors; YAML null means "unset". */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> checkObject(
            Map<String, Field> spec, Object value, String path, List<String> errors) {
        if (!(value instanceof Map)) {
            errors.add(at(path) + "expected a mapping, got " + typeName(value));
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> e : ((Map<Object, Object>) value).entrySet()) {
            if (!(e.getKey() instanceof String key)) {
                errors.add(at(path) + "keys must be strings, got " + typeName(e.getKey()));
                continue;
            }
            String p = path.isEmpty() ? key : path + "." + key;
            Field f = spec.get(key);
            if (f == null) {
                errors.add(p + ": unknown field; allowed: " + spec.keySet());
                continue;
            }
            if (e.getValue() == null) {
                continue; // null = inherit
            }
            Object v = f.check(e.getValue(), p, errors);
            if (v != null) {
                out.put(key, v);
            }
        }
        for (String req : REQUIRED.getOrDefault(spec, List.of())) {
            // a present but invalid value already has its own error
            if (((Map<?, ?>) value).get(req) == null) {
                errors.add((path.isEmpty() ? req : path + "." + req) + ": required");
            }
        }
        return out;
    }

    /** The repository contract's postSync rules (types, retry and quiet-period bounds) for admin layers too. */
    public static void checkPostSync(Map<String, Object> layer, String path, List<String> errors) {
        checkObject(POST_SYNC, layer, path, errors);
    }

    static String at(String path) {
        return path.isEmpty() ? "(root): " : path + ": ";
    }

    /** A value as shown in an error: never a whole collection, never more than 100 characters of repository text. */
    static String shown(Object v) {
        if (v == null || v instanceof Map || v instanceof List) {
            return typeName(v);
        }
        String s = String.valueOf(v);
        return s.length() > 100 ? s.substring(0, 100) + "…" : s;
    }

    static String typeName(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Map) {
            return "mapping";
        }
        if (v instanceof List) {
            return "sequence";
        }
        if (v instanceof java.util.Date) {
            return "timestamp (quote the value)";
        }
        return v.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT);
    }

    static final Field BOOL = (v, p, e) -> {
        if (v instanceof Boolean) {
            return v;
        }
        e.add(p + ": expected boolean, got " + typeName(v));
        return null;
    };

    static Field integer(int min, int max) {
        return (v, p, e) -> {
            if (v instanceof Integer i && i >= min && i <= max) {
                return i;
            }
            e.add(p + ": expected integer between " + min + " and " + max + ", got " + shown(v));
            return null;
        };
    }

    static Field text(int max, boolean template) {
        return (v, p, e) -> {
            if (!(v instanceof String s)) {
                e.add(p + ": expected string, got " + typeName(v));
                return null;
            }
            if (s.length() > max) {
                e.add(p + ": longer than " + max + " characters");
                return null;
            }
            if (s.chars().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')) {
                e.add(p + ": contains control characters");
                return null;
            }
            String t = template ? Template.check(s) : null;
            if (t != null) {
                e.add(p + ": " + t);
                return null;
            }
            return s;
        };
    }

    static Field oneOf(String... values) {
        return (v, p, e) -> {
            if (v instanceof String s && List.of(values).contains(s)) {
                return s;
            }
            e.add(p + ": expected one of " + List.of(values) + ", got " + shown(v));
            return null;
        };
    }

    static Field list(Field item) {
        return (v, p, e) -> {
            if (!(v instanceof List<?> l)) {
                e.add(p + ": expected sequence, got " + typeName(v));
                return null;
            }
            if (l.size() > 500) {
                e.add(p + ": more than 500 entries");
                return null;
            }
            List<Object> out = new ArrayList<>();
            for (int i = 0; i < l.size(); i++) {
                Object x = l.get(i) == null ? null : item.check(l.get(i), p + "[" + i + "]", e);
                if (l.get(i) == null) {
                    e.add(p + "[" + i + "]: null entry");
                }
                if (x != null) {
                    out.add(x);
                }
            }
            return Collections.unmodifiableList(out);
        };
    }

    static Field object(Map<String, Field> spec) {
        return (v, p, e) -> checkObject(spec, v, p, e);
    }

    private static Field stringRule(Function<String, String> rule) {
        return (v, p, e) -> {
            if (!(v instanceof String s)) {
                e.add(p + ": expected string, got " + typeName(v));
                return null;
            }
            String err = rule.apply(s);
            if (err != null) {
                e.add(p + ": " + err);
                return null;
            }
            return s;
        };
    }

    static Object version(Object v, String p, List<String> e) {
        if (Integer.valueOf(1).equals(v)) {
            return v;
        }
        e.add(p + ": unsupported version " + shown(v) + "; this plugin supports version: 1");
        return null;
    }

    /** Stored in canonical spelling ({@code CREATED} becomes {@code created}): the planner compares exactly. */
    static Object event(Object v, String p, List<String> e) {
        Object s = stringRule(x -> {
                    try {
                        PostSyncEvent.fromId(x);
                        return null;
                    } catch (IllegalArgumentException ex) {
                        return ex.getMessage();
                    }
                })
                .check(v, p, e);
        return s == null ? null : PostSyncEvent.fromId((String) s).id();
    }

    static Object glob(Object v, String p, List<String> e) {
        return stringRule(s -> {
                    String err = Paths.checkRepoPath(
                            s.replace("**", "x").replace("*", "x").replace("?", "x"));
                    if (err != null) {
                        return err;
                    }
                    try {
                        AntGlob.compile(s, true);
                        return null;
                    } catch (IllegalArgumentException x) {
                        return x.getMessage();
                    }
                })
                .check(v, p, e);
    }

    static Object repoPath(Object v, String p, List<String> e) {
        return stringRule(Paths::checkRepoPath).check(v, p, e);
    }

    static Object itemName(Object v, String p, List<String> e) {
        return stringRule(Paths::checkItemName).check(v, p, e);
    }

    static Object itemPath(Object v, String p, List<String> e) {
        return stringRule(Paths::checkItemPath).check(v, p, e);
    }

    static Object stableId(Object v, String p, List<String> e) {
        return stringRule(s -> s.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}") ? null : "invalid stable id")
                .check(v, p, e);
    }

    /** Git ref name rules (subset of git-check-ref-format); slashes allowed, given without refs/heads/. */
    static Object branch(Object v, String p, List<String> e) {
        return stringRule(Schema::checkBranch).check(v, p, e);
    }

    public static String checkBranch(String s) {
        if (s.isEmpty()
                || s.length() > 255
                || s.startsWith("/")
                || s.endsWith("/")
                || s.endsWith(".")
                || s.equals("HEAD")
                // per path component, as git check-ref-format: none may start with '.' or end with '.lock'
                || java.util.Arrays.stream(s.split("/", -1)).anyMatch(c -> c.startsWith(".") || c.endsWith(".lock"))
                || s.startsWith("-")
                || s.contains("..")
                || s.contains("//")
                || s.contains("@{")
                || s.startsWith("refs/")
                || s.chars().anyMatch(c -> c <= 32 || c == 127 || "~^:?*[\\".indexOf(c) >= 0)) {
            return "invalid branch name '" + s + "' (give the short name, without refs/heads/)";
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    static Object parameters(Object v, String p, List<String> e) {
        if (!(v instanceof Map)) {
            e.add(p + ": expected mapping, got " + typeName(v));
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> x : ((Map<Object, Object>) v).entrySet()) {
            if (!(x.getKey() instanceof String k) || !k.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")) {
                e.add(p + ": invalid parameter name '" + x.getKey() + "'");
                continue;
            }
            Object val = x.getValue();
            if (val instanceof BigInteger
                    || !(val instanceof Boolean || val instanceof String || val instanceof Number)) {
                e.add(p + "." + k + ": expected boolean, string or number, got " + typeName(val));
                continue;
            }
            if (val instanceof Double dv && (dv.isNaN() || dv.isInfinite())) {
                e.add(p + "." + k + ": expected a finite number, got " + val); // .inf/.nan cannot be passed on
                continue;
            }
            out.put(k, val);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Object overrides(Object v, String p, List<String> e) {
        if (!(v instanceof Map)) {
            e.add(p + ": expected mapping, got " + typeName(v));
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<Object, Object> x : ((Map<Object, Object>) v).entrySet()) {
            // 123 and '123' are distinct YAML keys but one job: only strings, so they cannot both be accepted
            if (!(x.getKey() instanceof String k)) {
                e.add(p + ": override keys must be strings (quote them), got " + typeName(x.getKey()));
                continue;
            }
            String err = Paths.checkItemName(k);
            if (err != null) {
                e.add(p + "." + k + ": override key " + err);
                continue;
            }
            Map<String, Object> o =
                    x.getValue() == null ? Map.of() : checkObject(JOB_PROPS, x.getValue(), p + "." + k, e);
            if (o != null) {
                out.put(k, o);
            }
        }
        return out;
    }

    static {
        RETRY.put("maxAttempts", integer(1, 10));
        RETRY.put("delay", integer(0, 86400));

        POST_SYNC.put("enabled", BOOL);
        POST_SYNC.put("events", list(Schema::event));
        POST_SYNC.put("parameters", Schema::parameters);
        POST_SYNC.put("quietPeriod", integer(0, 86400));
        POST_SYNC.put("retry", object(RETRY));

        JOB_PROPS.put("displayName", text(256, true));
        JOB_PROPS.put("description", text(4096, false));
        JOB_PROPS.put("branch", Schema::branch);
        JOB_PROPS.put("lightweight", BOOL);
        JOB_PROPS.put("definition", oneOf("groovy", "yaml"));
        JOB_PROPS.put("disabled", BOOL);
        JOB_PROPS.put("watchPaths", list(Schema::glob));
        JOB_PROPS.put("postSync", object(POST_SYNC));

        DEFAULTS.putAll(JOB_PROPS);
        DEFAULTS.remove("displayName");
        DEFAULTS.remove("description");

        PIPELINE.put("name", Schema::itemName);
        PIPELINE.put("id", Schema::stableId);
        PIPELINE.put("scriptPath", Schema::repoPath);
        PIPELINE.putAll(JOB_PROPS);

        RULE.put("pattern", Schema::glob);
        RULE.put("discoveryBranch", Schema::branch);
        RULE.put("nameStrategy", oneOf("parentDirectory"));
        RULE.put("configFile", Schema::repoPath);
        RULE.put("overrides", Schema::overrides);
        RULE.putAll(JOB_PROPS);

        FOLDER.put("path", Schema::itemPath);
        FOLDER.put("displayName", (v, p, e) -> {
            Object o = text(256, true).check(v, p, e);
            String err = o instanceof String s ? Template.check(s, Template.FOLDER_VARIABLES) : null;
            if (err != null) {
                e.add(p + ": " + err); // job-only variables have no value for a folder
                return null;
            }
            return o;
        });
        FOLDER.put("description", text(4096, false));
        FOLDER.put("pipelines", list(object(PIPELINE)));
        FOLDER.put("discovery", list(object(RULE)));

        MANIFEST.put("version", Schema::version);
        MANIFEST.put("defaults", object(DEFAULTS));
        MANIFEST.put("folders", list(object(FOLDER)));

        LOCAL.putAll(JOB_PROPS);
    }

    static final Map<Map<String, Field>, List<String>> REQUIRED = new java.util.IdentityHashMap<>();

    static {
        REQUIRED.put(MANIFEST, List.of("version"));
        REQUIRED.put(PIPELINE, List.of("name", "scriptPath"));
        REQUIRED.put(RULE, List.of("pattern"));
        REQUIRED.put(FOLDER, List.of("path"));
    }
}
