package io.jenkins.plugins.rjd.scm;

import hudson.ExtensionList;
import hudson.ExtensionPoint;
import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jenkins.plugins.git.GitBranchSCMHead;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMSource;

/**
 * Provider integration behind which capability checks live. Implementations depending on optional plugins are
 * registered with {@code @Extension(optional = true)}, so an absent plugin simply means an absent adapter.
 */
public abstract class ProviderAdapter implements ExtensionPoint {
    /** Optional repository filters; a source using one its provider lacks is refused by {@link #validate}. */
    public enum Capability {
        ARCHIVED_FILTER,
        FORK_FILTER,
        HIDDEN_FILTER
    }

    public abstract String type();

    public abstract Set<Capability> capabilities();

    public boolean caseSensitive() {
        return true;
    }

    /**
     * Whether a repository missing from a complete listing is authoritatively gone. False for providers whose
     * listing only shows what the discovery account can read (an access change looks like a deletion).
     */
    public boolean listingIsAuthoritative() {
        return true;
    }

    /**
     * The checkout remote generated jobs of {@code repository} would get now, or null when the source no longer
     * declares that repository. Used to re-check an approval when its build is dispatched; no network access.
     */
    public abstract String currentCheckoutRemote(DiscoverySource source, String repository);

    /** Enumerate the selected repositories. Must not throw for provider failures: report them as incomplete. */
    public abstract Enumeration enumerate(DiscoverySource source, RepositoryMatcher matcher, TaskListener listener)
            throws InterruptedException;

    /** The SCM head used to resolve a branch. Explicit {@code refs/heads/} semantics, slashes allowed. */
    public SCMHead head(String branch) {
        return new GitBranchSCMHead(branch);
    }

    /** Administrator-bound remote that generated jobs check out from. */
    public abstract String checkoutRemote(DiscoverySource source, String repository, SCMSource scmSource);

    /** Configuration-time problems: missing fields or unsupported filters. */
    public List<String> validate(DiscoverySource s) {
        List<String> errors = new ArrayList<>();
        Set<Capability> caps = capabilities();
        if (s.getRepositories().getIncludeArchived() != null && !caps.contains(Capability.ARCHIVED_FILTER)) {
            errors.add("repositories.includeArchived is not supported by provider " + type());
        }
        if (s.getRepositories().getIncludeForks() != null && !caps.contains(Capability.FORK_FILTER)) {
            errors.add("repositories.includeForks is not supported by provider " + type());
        }
        if (s.getRepositories().getIncludeHidden() != null && !caps.contains(Capability.HIDDEN_FILTER)) {
            errors.add("repositories.includeHidden is not supported by provider " + type());
        }
        return errors;
    }

    public static ProviderAdapter forType(String type) {
        for (ProviderAdapter a : ExtensionList.lookup(ProviderAdapter.class)) {
            if (a.type().equals(type)) {
                return a;
            }
        }
        return null;
    }

    /** {@code ^${repository}} (the JCasC escape, often pasted into the form) means the same as {@code ${repository}}. */
    public static String expand(String template, String repository) {
        return template.replace("^${repository}", "${repository}").replace("${repository}", repository);
    }
}
