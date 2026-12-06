package io.jenkins.plugins.rjd.scm;

import hudson.Extension;
import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jenkins.plugins.gerrit.GerritSCMNavigator;
import jenkins.plugins.gerrit.GerritSCMSource;
import jenkins.scm.api.SCMSource;

/**
 * Gerrit through the Gerrit Code Review plugin. {@code ALL}/{@code ANT}/{@code REGEX} use the paginated
 * {@link GerritSCMNavigator} (it does not honour observer includes); {@code EXPLICIT} builds sources for the
 * named projects directly, so no instance-wide listing is needed. Discovery uses HTTP credentials
 * ({@code credentialsId}); jobs check out via {@code checkoutUrlTemplate}/{@code checkoutCredentialsId}
 * (typically SSH). Only branch heads are ever read: unmerged patch sets are never discovered or executed.
 */
@Extension(optional = true)
public class GerritProviderAdapter extends ProviderAdapter {
    @Override
    public String type() {
        return "gerrit";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of();
    }

    @Override
    public Enumeration enumerate(DiscoverySource s, RepositoryMatcher matcher, TaskListener listener)
            throws InterruptedException {
        // enforced here, at the one place every caller (scan, preview) goes through before any network access
        String credentials = s.getUrl() == null
                ? "type gerrit requires url"
                : DiscoverySource.checkDiscoveryCredentials(type(), s.getCredentialsId(), s.getUrl());
        if (credentials != null) {
            return new Enumeration(Map.of(), false, List.of(credentials));
        }
        if (matcher.targets() != null) {
            Map<String, SCMSource> out = new TreeMap<>();
            List<String> errors = new ArrayList<>();
            for (String project : matcher.targets()) {
                if (!matcher.matches(project)) {
                    continue; // excluded
                }
                try {
                    out.put(project, source(s, project));
                } catch (Exception e) {
                    errors.add(project + ": " + e.getMessage());
                }
            }
            // Existence of targeted projects is confirmed when their config branch is read.
            return new Enumeration(out, errors.isEmpty(), errors);
        }
        // the Gerrit plugin reads a path prefix (e.g. /gerrit) only in the /a/ form; otherwise it takes the prefix
        // for a project name and lists projects from the host's root
        GerritSCMNavigator nav =
                new GerritSCMNavigator(base(s.getUrl()) + "/a/", false, s.getCredentialsId(), List.of());
        Enumeration listed = NavigatorEnumerator.enumerate(nav, matcher, listener);
        // the navigator's sources use anonymous Git URLs; rebuild them with the authenticated form
        Map<String, SCMSource> out = new TreeMap<>();
        for (String project : listed.repositories().keySet()) {
            out.put(project, source(s, project));
        }
        return new Enumeration(out, listed.complete(), listed.errors());
    }

    /** Server URL without trailing slashes or a trailing {@code /a} (both forms are accepted). */
    public static String base(String url) {
        return io.jenkins.plugins.rjd.util.Paths.gerritBase(url);
    }

    /**
     * Gerrit only authenticates Git over HTTP under the {@code /a/} prefix; elsewhere requests are anonymous and
     * credentials are ignored ("Unauthorized"). So with credentials the discovery remote is
     * {@code <server>/a/<project>}.
     */
    static GerritSCMSource source(DiscoverySource s, String project) {
        String remote = base(s.getUrl()) + (s.getCredentialsId() == null ? "/" : "/a/") + project;
        GerritSCMSource src = new GerritSCMSource(remote);
        src.setId("rjd::" + s.getName() + "::" + project);
        src.setCredentialsId(s.getCredentialsId());
        return src;
    }

    @Override
    public boolean listingIsAuthoritative() {
        return false; // Gerrit lists the projects the discovery account can see
    }

    @Override
    public String currentCheckoutRemote(DiscoverySource s, String repository) {
        return s.getUrl() == null ? null : checkoutRemote(s, repository, source(s, repository));
    }

    @Override
    public String checkoutRemote(DiscoverySource s, String repository, SCMSource src) {
        return s.getCheckoutUrlTemplate() != null
                ? expand(s.getCheckoutUrlTemplate(), repository)
                : ((GerritSCMSource) src).getRemote();
    }

    /** A token or password, which reads also send over HTTPS: only "Username with password" fits. */
    @Override
    public com.cloudbees.plugins.credentials.CredentialsMatcher discoveryCredentials() {
        return com.cloudbees.plugins.credentials.CredentialsMatchers.instanceOf(
                com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials.class);
    }

    /** Checked by {@link #validate} and the form's own Gerrit rule (Git reads never send a password over http://). */
    @Override
    public String refusesCredentials(String url) {
        return null;
    }

    /** Refused when saved too: every scan would refuse the source. */
    @Override
    public List<String> scopeErrors(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.scopeErrors(s));
        if (s.getUrl() == null) {
            errors.add("type gerrit requires url");
        }
        if (s.getUrl() != null && s.getCredentialsId() != null && !DiscoverySource.secureForGitPasswords(s.getUrl())) {
            // manifests are read with Git at this URL, and Git never gets a password over plain HTTP
            errors.add("with discovery credentials, url must be https:// (Git reads never send them over plain"
                    + " http://; the loopback exception only covers Test connection)");
        }
        return errors;
    }
}
