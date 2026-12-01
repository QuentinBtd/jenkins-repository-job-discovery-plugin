package io.jenkins.plugins.rjd.util;

import java.util.regex.Pattern;

/** Validation of untrusted repository-relative paths and Jenkins item names. */
public final class Paths {
    public static final int MAX_PATH = 512;
    /** Technical item name: conservative subset of Jenkins-safe names. */
    private static final Pattern ITEM_SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");

    private Paths() {}

    /**
     * A Gerrit server URL without trailing slashes or {@code /a}. Here, not in the Gerrit adapter: the
     * configuration form uses it even when the optional Gerrit plugin is not installed.
     */
    public static String gerritBase(String url) {
        String b = url.trim().replaceAll("/+$", "");
        return b.endsWith("/a") ? b.substring(0, b.length() - 2) : b;
    }

    /** @return error message, or null if {@code path} is a safe, normalized, repository-relative path. */
    public static String checkRepoPath(String path) {
        if (path == null || path.isEmpty()) {
            return "must not be empty";
        }
        if (path.length() > MAX_PATH) {
            return "longer than " + MAX_PATH + " characters";
        }
        if (path.startsWith("/") || path.indexOf('\\') >= 0 || path.matches("^[A-Za-z]:.*")) {
            return "must be a relative path using '/' separators";
        }
        for (int i = 0; i < path.length(); i++) {
            if (Character.isISOControl(path.charAt(i))) {
                return "contains control characters";
            }
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return "must be normalized (no empty, '.' or '..' segments)";
            }
        }
        return null;
    }

    /** @return error message, or null if {@code name} is a valid technical item name segment. */
    public static String checkItemName(String name) {
        if (name == null || !ITEM_SEGMENT.matcher(name).matches()) {
            return "must match " + ITEM_SEGMENT.pattern();
        }
        if (name.endsWith(".")) {
            return "must not end with '.' (Jenkins refuses such item names)";
        }
        return null;
    }

    /** Whether the rule before trailing dots were refused accepted {@code name}: such a job may already exist. */
    public static boolean acceptedByOlderRule(String name) {
        return name != null && ITEM_SEGMENT.matcher(name).matches();
    }

    /** @return error message, or null if every segment of {@code path} is a valid item name. */
    public static String checkItemPath(String path) {
        if (path == null || path.isEmpty()) {
            return "must not be empty";
        }
        // bounds the parent folders derived from it, each kept as its own string
        if (path.length() > MAX_PATH) {
            return "longer than " + MAX_PATH + " characters";
        }
        for (String segment : path.split("/", -1)) {
            String err = checkItemName(segment);
            if (err != null) {
                return "segment '" + segment + "' " + err;
            }
        }
        return null;
    }

    public static String parent(String path) {
        int i = path.lastIndexOf('/');
        return i < 0 ? "" : path.substring(0, i);
    }

    public static String leaf(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    public static String join(String dir, String name) {
        return dir.isEmpty() ? name : dir + "/" + name;
    }
}
