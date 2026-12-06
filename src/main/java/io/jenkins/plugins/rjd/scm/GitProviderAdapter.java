package io.jenkins.plugins.rjd.scm;

import hudson.Extension;
import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jenkins.plugins.git.GitSCMSource;
import jenkins.scm.api.SCMSource;

/**
 * Generic Git: Git has no universal listing protocol, so the administrator declares each repository and its
 * remote under {@code remotes}. The declared list is authoritative, so enumeration is always complete.
 */
@Extension
public class GitProviderAdapter extends ProviderAdapter {
    @Override
    public String type() {
        return "git";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of();
    }

    @Override
    public Enumeration enumerate(DiscoverySource s, RepositoryMatcher matcher, TaskListener listener) {
        Map<String, SCMSource> out = new TreeMap<>();
        List<String> errors = new ArrayList<>();
        for (Map.Entry<String, List<GitRemote>> e : byId(s, matcher).entrySet()) {
            String id = e.getKey();
            List<GitRemote> entries = e.getValue();
            if (entries.size() > 1) {
                // never pick one silently: the other entry's jobs would look removed
                errors.add("remotes: repository '" + id + "' is declared " + entries.size() + " times: "
                        + entries.stream()
                                .map(r -> r.getRepository() + " -> " + r.getRemote())
                                .toList());
                continue;
            }
            String remote = entries.get(0).getRemote();
            // listed even over plain http:// with credentials: its own reads are refused (ScanService), the other
            // repositories' removals still apply
            if (matcher.matches(id)) {
                out.put(id, gitSource(s, id, remote));
            }
        }
        return new Enumeration(out, errors.isEmpty(), errors);
    }

    /** Remotes are checked one by one (a plain-HTTP one fails its own reads only). */
    @Override
    public String refusesCredentials(String url) {
        return null;
    }

    /** Declared remotes grouped by normalized repository identifier. */
    private static Map<String, List<GitRemote>> byId(DiscoverySource s, RepositoryMatcher matcher) {
        Map<String, List<GitRemote>> m = new TreeMap<>();
        for (GitRemote r : s.getRemotes()) {
            if (r.getRepository() != null) {
                m.computeIfAbsent(matcher.normalize(r.getRepository()), k -> new ArrayList<>())
                        .add(r);
            }
        }
        return m;
    }

    @Override
    public String currentCheckoutRemote(DiscoverySource s, String repository) {
        // called under the queue lock: one lookup in an index built once per remote list
        GitRemote found =
                s.remotesById(caseSensitive()).get(RepositoryMatcher.normalizeId(repository, caseSensitive()));
        if (found == null) {
            return null; // removed (no longer declared) or now ambiguous
        }
        return s.getCheckoutUrlTemplate() != null ? expand(s.getCheckoutUrlTemplate(), repository) : found.getRemote();
    }

    @Override
    public String checkoutRemote(DiscoverySource s, String repository, SCMSource src) {
        return s.getCheckoutUrlTemplate() != null
                ? expand(s.getCheckoutUrlTemplate(), repository)
                : ((GitSCMSource) src).getRemote();
    }

    @Override
    public List<String> validate(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.validate(s));
        if (s.getRemotes().isEmpty()) {
            errors.add("type git requires at least one entry in remotes");
        }
        for (GitRemote r : s.getRemotes()) {
            if (r.getRepository() == null || hudson.Util.fixEmptyAndTrim(r.getRemote()) == null) {
                errors.add("remotes: repository and remote are required"
                        + (r.getRepository() == null ? "" : " (repository '" + r.getRepository() + "')"));
            } else if (RepositoryMatcher.normalizeId(r.getRepository(), true).isEmpty()) {
                // also for a source saved before this check: a scan of it never treats its jobs as orphans
                errors.add("remotes: repository '" + r.getRepository() + "' is empty once normalized");
            }
        }
        try {
            byId(s, RepositoryMatcher.of(s.getRepositories(), caseSensitive())).forEach((id, entries) -> {
                if (entries.size() > 1) {
                    errors.add("remotes: repository '" + id + "' is declared " + entries.size() + " times");
                }
            });
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
        }
        return errors;
    }
}
