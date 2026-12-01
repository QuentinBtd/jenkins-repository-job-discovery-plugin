package io.jenkins.plugins.rjd.util;

import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Literal, allowlisted {@code ${var}} substitution. No expression evaluation. */
public final class Template {
    public static final java.util.Set<String> VARIABLES =
            java.util.Set.of("name", "repository", "parentDirectory", "fileName", "branch");
    private static final Pattern VAR = Pattern.compile("\\$\\{([^}]*)}");

    private Template() {}

    /** What a folder's displayName can use: its last path segment and the repository. */
    public static final java.util.Set<String> FOLDER_VARIABLES = java.util.Set.of("name", "repository");

    /** @return error or null. */
    public static String check(String template) {
        return check(template, VARIABLES);
    }

    /** @return error or null. */
    public static String check(String template, java.util.Set<String> allowed) {
        Matcher m = VAR.matcher(template);
        while (m.find()) {
            if (!allowed.contains(m.group(1))) {
                return "unknown template variable ${" + m.group(1) + "}; allowed: " + new java.util.TreeSet<>(allowed);
            }
        }
        return null;
    }

    public static String render(String template, Map<String, String> values) {
        Matcher m = VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = values.get(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
