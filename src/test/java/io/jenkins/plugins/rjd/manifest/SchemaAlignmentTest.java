package io.jenkins.plugins.rjd.manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeSet;
import net.sf.json.JSONObject;
import org.junit.jupiter.api.Test;

/** Keeps the published JSON Schemas and the runtime validator in sync (field sets per object). */
class SchemaAlignmentTest {
    static JSONObject load(String f) throws Exception {
        return JSONObject.fromObject(Files.readString(Path.of("schemas", f)));
    }

    static void same(Map<String, ?> runtime, JSONObject schemaObject, String what) {
        assertEquals(
                new TreeSet<>(runtime.keySet()),
                new TreeSet<>(schemaObject.getJSONObject("properties").keySet()),
                what);
    }

    @Test
    void mainSchema() throws Exception {
        JSONObject s = load("repository-config-v1.schema.json");
        JSONObject defs = s.getJSONObject("$defs");
        same(Schema.MANIFEST, s, "manifest");
        same(Schema.DEFAULTS, defs.getJSONObject("defaults"), "defaults");
        same(Schema.FOLDER, defs.getJSONObject("folder"), "folder");
        same(Schema.PIPELINE, defs.getJSONObject("pipeline"), "pipeline");
        same(Schema.RULE, defs.getJSONObject("rule"), "rule");
        same(Schema.JOB_PROPS, defs.getJSONObject("override"), "override");
        same(Schema.POST_SYNC, defs.getJSONObject("postSync"), "postSync");
        same(Schema.RETRY, defs.getJSONObject("retry"), "retry");
    }

    /** Both schemas list exactly the event spellings the runtime accepts. */
    @Test
    void eventSpellingsMatchTheRuntime() throws Exception {
        TreeSet<String> runtime = new TreeSet<>();
        for (io.jenkins.plugins.rjd.config.PostSyncEvent e : io.jenkins.plugins.rjd.config.PostSyncEvent.values()) {
            runtime.add(e.id());
            runtime.add(e.name());
        }
        for (String f : new String[] {"repository-config-v1.schema.json", "local-config-v1.schema.json"}) {
            JSONObject events = load(f).getJSONObject("$defs")
                    .getJSONObject("postSync")
                    .getJSONObject("properties")
                    .getJSONObject("events");
            assertEquals(runtime, new TreeSet<>(events.getJSONObject("items").getJSONArray("enum")), f);
        }
        for (String spelling : runtime) {
            io.jenkins.plugins.rjd.config.PostSyncEvent.fromId(spelling);
        }
    }

    /** Null means "inherit"; a "not" on a nullable field would reject it (it ignores the type). */
    @Test
    void nullableFieldsAcceptNull() throws Exception {
        for (String f : new String[] {"repository-config-v1.schema.json", "local-config-v1.schema.json"}) {
            java.util.List<String> bad = new java.util.ArrayList<>();
            nullableWithNot(load(f), f, bad);
            assertEquals(java.util.List.of(), bad);
        }
        // Every optional property accepts null, as the runtime does
        for (String f : new String[] {"repository-config-v1.schema.json", "local-config-v1.schema.json"}) {
            java.util.List<String> strict = new java.util.ArrayList<>();
            optionalRejectsNull(load(f), f, strict);
            assertEquals(java.util.List.of(), strict);
        }
        java.util.List<String> nulls = new java.util.ArrayList<>();
        Map<String, Object> retry = new java.util.HashMap<>();
        retry.put("maxAttempts", null);
        Map<String, Object> postSync = new java.util.HashMap<>();
        postSync.put("retry", retry);
        Schema.checkObject(Schema.POST_SYNC, postSync, "postSync", nulls);
        assertEquals(java.util.List.of(), nulls);
        // the runtime validator agrees: an explicit null inherits
        java.util.List<String> errors = new java.util.ArrayList<>();
        Schema.checkObject(Schema.LOCAL, java.util.Collections.singletonMap("branch", null), "", errors);
        assertEquals(java.util.List.of(), errors);
    }

    static void optionalRejectsNull(Object node, String at, java.util.List<String> bad) {
        if (node instanceof JSONObject o) {
            JSONObject props = o.optJSONObject("properties");
            if (props != null && !props.isNullObject()) {
                net.sf.json.JSONArray required = o.optJSONArray("required");
                for (Object k : props.keySet()) {
                    JSONObject p = props.getJSONObject((String) k);
                    if ((required == null || !required.contains(k)) && !acceptsNull(p)) {
                        bad.add(at + "/" + k);
                    }
                }
            }
            for (Object k : o.keySet()) {
                optionalRejectsNull(o.get(k), at + "/" + k, bad);
            }
        } else if (node instanceof net.sf.json.JSONArray a) {
            for (Object v : a) {
                optionalRejectsNull(v, at, bad);
            }
        }
    }

    static boolean acceptsNull(JSONObject p) {
        if (p.optJSONArray("type") != null && p.getJSONArray("type").contains("null")) {
            return true;
        }
        if (p.optJSONArray("enum") != null && p.getJSONArray("enum").contains(net.sf.json.JSONNull.getInstance())) {
            return true;
        }
        net.sf.json.JSONArray any = p.optJSONArray("anyOf");
        return any != null && any.stream().anyMatch(x -> "null".equals(((JSONObject) x).optString("type")));
    }

    static void nullableWithNot(Object node, String at, java.util.List<String> bad) {
        if (node instanceof JSONObject o) {
            if (o.optJSONArray("type") != null && o.getJSONArray("type").contains("null") && o.has("not")) {
                bad.add(at);
            }
            for (Object k : o.keySet()) {
                nullableWithNot(o.get(k), at + "/" + k, bad);
            }
        } else if (node instanceof net.sf.json.JSONArray a) {
            for (Object v : a) {
                nullableWithNot(v, at, bad);
            }
        }
    }

    @Test
    void localSchema() throws Exception {
        same(Schema.LOCAL, load("local-config-v1.schema.json"), "local");
    }

    /** Every list is bounded like the runtime's (500 entries), so pre-commit agrees. */
    @Test
    void listsAreBoundedLikeTheRuntime() throws Exception {
        for (String f : new String[] {"repository-config-v1.schema.json", "local-config-v1.schema.json"}) {
            java.util.List<String> unbounded = new java.util.ArrayList<>();
            arrays(load(f), f, unbounded);
            assertEquals(java.util.List.of(), unbounded);
        }
        java.util.List<String> errors = new java.util.ArrayList<>();
        Schema.list(Schema::glob).check(java.util.Collections.nCopies(501, "a/**"), "watchPaths", errors);
        assertEquals(java.util.List.of("watchPaths: more than 500 entries"), errors);
    }

    static void arrays(Object node, String at, java.util.List<String> bad) {
        if (node instanceof JSONObject o) {
            Object t = o.opt("type");
            boolean array = "array".equals(t) || t instanceof net.sf.json.JSONArray a && a.contains("array");
            if (array && o.optInt("maxItems", -1) != 500) {
                bad.add(at);
            }
            for (Object k : o.keySet()) {
                arrays(o.get(k), at + "/" + k, bad);
            }
        } else if (node instanceof net.sf.json.JSONArray a) {
            for (Object v : a) {
                arrays(v, at, bad);
            }
        }
    }

    /** Branch names Git itself would refuse. */
    @Test
    void branchNamesFollowGitRules() throws Exception {
        String[] bad = {
            "release.",
            "team/.private",
            "team.lock/release",
            ".hidden",
            "HEAD",
            "refs/heads/x",
            "-x",
            "a//b",
            "a..b",
            "a@{b",
            "a b",
            "a~b",
            "/a",
            "a/"
        };
        String[] ok = {"master", "release/1.2", "feature/a.b", "feature/HEAD"};
        for (String b : bad) {
            org.junit.jupiter.api.Assertions.assertNotNull(Schema.checkBranch(b), b);
        }
        for (String o : ok) {
            org.junit.jupiter.api.Assertions.assertNull(Schema.checkBranch(o), o);
        }
        // the published schemas (editors, pre-commit) accept and refuse exactly the same names
        for (String f : new String[] {"repository-config-v1.schema.json", "local-config-v1.schema.json"}) {
            java.util.List<String> patterns = new java.util.ArrayList<>();
            branchPatterns(load(f), patterns);
            org.junit.jupiter.api.Assertions.assertFalse(patterns.isEmpty(), f);
            for (String pattern : patterns) {
                java.util.regex.Pattern schema = java.util.regex.Pattern.compile(pattern);
                for (String b : bad) {
                    org.junit.jupiter.api.Assertions.assertFalse(
                            schema.matcher(b).find(), f + ": " + b);
                }
                for (String o : ok) {
                    org.junit.jupiter.api.Assertions.assertTrue(
                            schema.matcher(o).find(), f + ": " + o);
                }
            }
        }
    }

    /** Repository paths and globs the runtime refuses are refused by the schemas too (pre-commit, editors). */
    @Test
    void repositoryPathsFollowTheRuntime() throws Exception {
        String[] bad = {"../shared/Jenkinsfile", "C:/ci/Jenkinsfile", "/abs", "a//b", "a/", "a/./b", "a\\b"};
        String[] ok = {"Jenkinsfile", "ci/deploy.Jenkinsfile", "**/Jenkinsfile", "src/*.java"};
        for (String b : bad) {
            org.junit.jupiter.api.Assertions.assertNotNull(
                    io.jenkins.plugins.rjd.util.Paths.checkRepoPath(b.replace("*", "x")), b);
        }
        for (String f : new String[] {"repository-config-v1.schema.json", "local-config-v1.schema.json"}) {
            java.util.List<String> patterns = new java.util.ArrayList<>();
            pathPatterns(load(f), null, patterns);
            org.junit.jupiter.api.Assertions.assertFalse(patterns.isEmpty(), f);
            for (String pattern : patterns) {
                java.util.regex.Pattern schema = java.util.regex.Pattern.compile(pattern);
                for (String b : bad) {
                    org.junit.jupiter.api.Assertions.assertFalse(
                            schema.matcher(b).find(), f + ": " + b);
                }
                for (String o : ok) {
                    org.junit.jupiter.api.Assertions.assertTrue(
                            schema.matcher(o).find(), f + ": " + o);
                }
            }
            // globs (a rule's pattern, watchPaths) also follow AntGlob's '**' rules
            java.util.List<String> globs = new java.util.ArrayList<>();
            globPatterns(load(f), null, globs);
            org.junit.jupiter.api.Assertions.assertFalse(globs.isEmpty(), f);
            String tooMany = "**/".repeat(9) + "Jenkinsfile";
            for (String pattern : globs) {
                java.util.regex.Pattern schema = java.util.regex.Pattern.compile(pattern);
                for (String b : new String[] {"build**/Jenkinsfile", "a/**b", tooMany}) {
                    org.junit.jupiter.api.Assertions.assertThrows(
                            IllegalArgumentException.class, () -> io.jenkins.plugins.rjd.util.AntGlob.compile(b, true));
                    org.junit.jupiter.api.Assertions.assertFalse(
                            schema.matcher(b).find(), f + ": " + b);
                }
                for (String o : new String[] {"build*/Jenkinsfile", "**/Jenkinsfile", "**/".repeat(8) + "x"}) {
                    org.junit.jupiter.api.Assertions.assertTrue(
                            schema.matcher(o).find(), f + ": " + o);
                }
            }
        }
    }

    /** Patterns of glob fields: a rule's pattern and watchPaths items. */
    static void globPatterns(Object node, String key, java.util.List<String> out) {
        if (node instanceof JSONObject o) {
            if ("pattern".equals(key) || "watchPaths".equals(key)) {
                out.add(("watchPaths".equals(key) ? o.getJSONObject("items") : o).getString("pattern"));
                return;
            }
            for (Object k : o.keySet()) {
                globPatterns(o.get(k), (String) k, out);
            }
        } else if (node instanceof net.sf.json.JSONArray a) {
            a.forEach(x -> globPatterns(x, null, out));
        }
    }

    /** Patterns of path fields: scriptPath, configFile, a rule's pattern and watchPaths items (all present). */
    static void pathPatterns(Object node, String key, java.util.List<String> out) {
        if (node instanceof JSONObject o) {
            if (key != null
                    && java.util.Set.of("scriptPath", "configFile", "pattern", "watchPaths")
                            .contains(key)) {
                JSONObject field = "watchPaths".equals(key) ? o.getJSONObject("items") : o;
                org.junit.jupiter.api.Assertions.assertTrue(field.has("pattern"), key + " has no pattern");
                out.add(field.getString("pattern"));
                return;
            }
            for (Object k : o.keySet()) {
                pathPatterns(o.get(k), (String) k, out);
            }
        } else if (node instanceof net.sf.json.JSONArray a) {
            a.forEach(x -> pathPatterns(x, null, out));
        }
    }

    /** The patterns of every branch field ("branch", "discoveryBranch") in a schema. */
    static void branchPatterns(Object node, java.util.List<String> out) {
        if (node instanceof JSONObject o) {
            for (Object k : o.keySet()) {
                Object v = o.get(k);
                if (("branch".equals(k) || "discoveryBranch".equals(k))
                        && v instanceof JSONObject field
                        && field.has("pattern")) {
                    out.add(field.getString("pattern"));
                }
                branchPatterns(v, out);
            }
        } else if (node instanceof net.sf.json.JSONArray a) {
            a.forEach(x -> branchPatterns(x, out));
        }
    }
}
