package io.jenkins.plugins.rjd.scm;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;

/** Known provider types, their optional plugins and support status in this release. */
public final class ProviderRegistry {
    /** type -> plugin short name, in alphabetical order of display name. */
    private static final Map<String, String> PLUGINS = new LinkedHashMap<>();
    /** type -> display name. */
    private static final Map<String, String> NAMES = new LinkedHashMap<>();

    static {
        add("bitbucket", "Bitbucket", "cloudbees-bitbucket-branch-source");
        add("gerrit", "Gerrit", "gerrit-code-review");
        add("git", "Git", "git");
        add("gitea", "Gitea", "gitea");
        add("github", "GitHub", "github-branch-source");
        add("gitlab", "GitLab", "gitlab-branch-source");
    }

    private static void add(String type, String name, String plugin) {
        PLUGINS.put(type, plugin);
        NAMES.put(type, name);
    }

    private ProviderRegistry() {}

    /** Configuration values (JCasC {@code type}), in alphabetical order of display name. */
    public static List<String> knownTypes() {
        return List.copyOf(PLUGINS.keySet());
    }

    /** Human name for the UI, e.g. "GitHub"; unknown types are shown as configured. */
    public static String displayName(String type) {
        return type == null ? "" : NAMES.getOrDefault(type, type);
    }

    /** @return null if usable, otherwise an actionable explanation. */
    public static String availability(String type) {
        if (type == null) {
            return "type is required";
        }
        if (ProviderAdapter.forType(type) != null) {
            return null;
        }
        String plugin = PLUGINS.get(type);
        if (plugin == null) {
            return "unknown provider type '" + type + "'; known: " + PLUGINS.keySet();
        }
        Jenkins j = Jenkins.getInstanceOrNull();
        if (j != null && j.getPlugin(plugin) == null) {
            return displayName(type) + " requires the '" + plugin + "' plugin, which is not installed";
        }
        return displayName(type) + " adapter did not load although the '" + plugin
                + "' plugin is installed: check that plugin's version and the Jenkins log";
    }

    /** Stable case semantics of repository identifiers per provider. */
    public static boolean caseSensitive(String type) {
        ProviderAdapter a = type == null ? null : ProviderAdapter.forType(type);
        if (a != null) {
            return a.caseSensitive();
        }
        return type == null || !List.of("github", "gitea", "bitbucket").contains(type);
    }
}
