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
        FORK_FILTER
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
    public String currentCheckoutRemote(DiscoverySource source, String repository) {
        return inScope(source, repository) ? checkoutRemote(source, repository, null) : null;
    }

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
        List<String> errors = configErrors(s);
        // as the form checks it (kind, hosts), for sources configured as code too
        String creds = DiscoverySource.checkDiscoveryCredentials(type(), s.getCredentialsId(), s.getUrl());
        if (creds != null && !errors.contains(creds)) {
            errors.add(creds);
        }
        return errors;
    }

    /** What a save refuses as a scan would: unsupported filters, and names outside the source's scope. */
    public final List<String> configErrors(DiscoverySource s) {
        List<String> errors = new ArrayList<>();
        Set<Capability> caps = capabilities();
        if (s.getRepositories().getIncludeArchived() != null && !caps.contains(Capability.ARCHIVED_FILTER)) {
            errors.add("repositories.includeArchived is not supported by provider " + type());
        }
        if (s.getRepositories().getIncludeForks() != null && !caps.contains(Capability.FORK_FILTER)) {
            errors.add("repositories.includeForks is not supported by provider " + type());
        }
        errors.addAll(scopeErrors(s));
        // e.g. credentials for Bitbucket Cloud or a plain-HTTP API: every scan would refuse them
        String refused = s.getCredentialsId() == null ? null : refusesCredentials(s.getUrl());
        if (refused != null) {
            errors.add(refused);
        }
        return errors;
    }

    /**
     * What the status of a direct lookup says about that one repository, when it is neither found (200), missing
     * (404) nor a rate limit: reported for it, the listing incomplete, and the others still looked up. One wording
     * and one rule for every provider.
     */
    static String lookupProblem(String provider, int status) {
        if (status / 100 == 3) {
            // renamed, or a gateway (e.g. a sign-in page): never followed
            return provider + " redirected the lookup (HTTP " + status + ")";
        }
        if (status == 401 || status == 403) {
            return "not readable with the discovery credentials (HTTP " + status + ")";
        }
        if (status == 414) {
            return "the lookup URL is too long for the server (HTTP 414)"; // e.g. an overlong name
        }
        if (status == 451) {
            return "unavailable for legal reasons (HTTP 451)";
        }
        return provider + " answered the lookup with HTTP " + status; // e.g. a 5xx for this repository
    }

    public static ProviderAdapter forType(String type) {
        for (ProviderAdapter a : ExtensionList.lookup(ProviderAdapter.class)) {
            if (a.type().equals(type)) {
                return a;
            }
        }
        return null;
    }

    /**
     * Source for reading manifests: the git plugin over the clone URL. Provider file systems are not used, since
     * they can confuse a failed request or a symbolic link with a missing or regular file, or read the branch
     * instead of the resolved commit.
     */
    protected static jenkins.plugins.git.GitSCMSource gitSource(DiscoverySource s, String id, String remote) {
        jenkins.plugins.git.GitSCMSource src = new jenkins.plugins.git.GitSCMSource(remote);
        src.setCredentialsId(s.getCredentialsId());
        src.setId("rjd::" + s.getName() + "::" + id);
        return src;
    }

    /**
     * The source's credentials as Jenkins resolves them for {@code url}, path included (a domain may exclude some
     * paths, or hold another credential of the same ID), or null: the one lookup every request's credentials go
     * through.
     */
    protected com.cloudbees.plugins.credentials.common.StandardCredentials credentialsFor(
            DiscoverySource s, String url) {
        // usernames with password in the lookup itself: a lookup keeps one credential per ID, so another kind of the
        // same ID listed first (e.g. a secret text) must not hide the one every provider sends
        return com.cloudbees.plugins.credentials.CredentialsMatchers.firstOrNull(
                com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                        com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials.class,
                        jenkins.model.Jenkins.get(),
                        hudson.security.ACL.SYSTEM2,
                        com.cloudbees.plugins.credentials.domains.URIRequirementBuilder.fromUri(url)
                                .build()),
                com.cloudbees.plugins.credentials.CredentialsMatchers.allOf(
                        // the ID first: no other credential is ever asked anything (e.g. an App for a token)
                        com.cloudbees.plugins.credentials.CredentialsMatchers.withId(s.getCredentialsId()),
                        discoveryCredentials()));
    }

    /** The Basic header of the source's credentials as resolved for {@code url}, path included, or null. */
    protected java.util.Map<String, String> basic(DiscoverySource s, String url) {
        return basic(credentialsFor(s, url));
    }

    /** The Basic header of {@code c} when it is a username with password, else null. */
    protected static java.util.Map<String, String> basic(Object c) {
        if (!(c instanceof com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials up)) {
            return null;
        }
        String pair = up.getUsername() + ":" + up.getPassword().getPlainText();
        return java.util.Map.of(
                "Authorization",
                "Basic "
                        + java.util.Base64.getEncoder()
                                .encodeToString(pair.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    /**
     * The source's credentials as the git plugin resolves them for a Git read of {@code url}: the first username
     * credential of that ID there, whatever its kind (another kind than discovery accepts is a refusal), or null.
     */
    protected com.cloudbees.plugins.credentials.common.StandardUsernameCredentials gitCredentials(
            DiscoverySource s, String url) {
        // the git plugin's own resolution: each provider may answer for the ID directly
        return com.cloudbees.plugins.credentials.CredentialsProvider.findCredentialByIdInItem(
                s.getCredentialsId(),
                com.cloudbees.plugins.credentials.common.StandardUsernameCredentials.class,
                null,
                hudson.security.ACL.SYSTEM2,
                com.cloudbees.plugins.credentials.domains.URIRequirementBuilder.fromUri(url)
                        .build());
    }

    /** The API URL the source's {@code url} stands for, a blank one included (e.g. a public service's), or null. */
    public String apiUrl(String url) {
        return url;
    }

    /** The URL checkouts go to by default (the API URL is not always the Git host), to filter credentials. */
    public String defaultCheckoutBase(String url) {
        return apiUrl(url);
    }

    /** An absolute http(s) URL with a host and neither query nor fragment (a path is appended to it). */
    protected static boolean plainUrl(String url) {
        try {
            java.net.URI u = java.net.URI.create(url.trim());
            return u.getHost() != null
                    && ("https".equalsIgnoreCase(u.getScheme()) || "http".equalsIgnoreCase(u.getScheme()))
                    && u.getRawQuery() == null
                    && u.getRawFragment() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Why this provider never takes discovery credentials for {@code url}, or null; checked before any lookup, on the
     * form as at scan time. By default: an API reached over plain http:// (a literal loopback address excepted); any
     * other scheme (e.g. ssh://) is the provider's own.
     */
    public String refusesCredentials(String url) {
        String api = apiUrl(url) == null ? url : apiUrl(url);
        // never quoting the URL: it may hold a pasted token
        return api == null || !api.trim().matches("(?i)http://.*") || DiscoverySource.secureForPasswords(api)
                ? null
                : "discovery credentials need an https:// server URL: they would be sent in clear";
    }

    /**
     * {@code errors} and the looked-up targets not found: an incomplete listing gets no later check of its targets
     * (the scan only reports unreturned names of a complete one), so they are named here.
     */
    protected static List<String> withNotFound(List<String> errors, List<String> notFound) {
        List<String> all = new ArrayList<>(errors);
        notFound.forEach(t ->
                all.add(t + ": selected but not found in the source, or not readable with its discovery credentials"));
        return all;
    }

    /**
     * The credentials this provider can list and read with; the form offers and accepts only these. By default any,
     * an SSH key included: providers that send a password override it.
     */
    public com.cloudbees.plugins.credentials.CredentialsMatcher discoveryCredentials() {
        return com.cloudbees.plugins.credentials.CredentialsMatchers.always();
    }

    /**
     * The same server, whatever the spelling: case of scheme and host, trailing slashes, an explicit default port.
     * The path (an installation prefix) stays case-sensitive.
     */
    protected static boolean sameServer(String a, String b) {
        try {
            java.net.URI x = java.net.URI.create(a.trim().replaceFirst("/+$", ""));
            java.net.URI y = java.net.URI.create(b.trim().replaceFirst("/+$", ""));
            return x.getScheme().equalsIgnoreCase(y.getScheme())
                    && x.getHost().equalsIgnoreCase(y.getHost())
                    && port(x) == port(y)
                    // raw: an encoded "/" is another path to a reverse proxy
                    && x.getRawPath().equals(y.getRawPath());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int port(java.net.URI u) {
        return u.getPort() != -1 ? u.getPort() : "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    /** Credentials are never sent in clear: https, or a literal loopback address (local tests). */
    protected static void requireSecure(String url) {
        if (!DiscoverySource.secureForPasswords(url)) {
            throw new IllegalArgumentException(
                    "discovery credentials need an https:// server URL: they would be sent in clear");
        }
    }

    /**
     * A flag a filter decides on ({@code archived}, {@code fork}). A missing or unreadable one fails the listing:
     * read as false, it would let an excluded repository through.
     */
    protected static boolean flag(net.sf.json.JSONObject repository, String name) {
        Object v = repository.opt(name);
        if (!(v instanceof Boolean b)) {
            // the full path where the provider gives one (GitLab: path_with_namespace)
            String which = repository.optString(
                    "full_name", repository.optString("path_with_namespace", repository.optString("name")));
            throw new IllegalArgumentException("the provider did not say whether " + which + " is " + name
                    + "; filter not applied, listing incomplete");
        }
        return b;
    }

    /** What a listing failure tells the operator: never the provider's own data (scan history keeps it). */
    protected static String failure(Exception e) {
        if (e instanceof net.sf.json.JSONException) {
            // its message quotes the input
            return "enumeration incomplete: the provider answered with invalid JSON";
        }
        return e instanceof IllegalArgumentException
                ? e.getMessage()
                : "enumeration incomplete: " + e.getClass().getSimpleName() + ": "
                        + io.jenkins.plugins.rjd.scan.ScanService.redact(String.valueOf(e.getMessage()));
    }

    /** Exact names outside the source's owner or group: refused when saved, since a scan would reject the source. */
    public List<String> scopeErrors(DiscoverySource s) {
        List<String> errors = new ArrayList<>();
        try {
            Set<String> targets =
                    RepositoryMatcher.of(s.getRepositories(), caseSensitive()).targets();
            if (targets != null) {
                // a name under another owner would never be looked up, and its jobs would look out of scope (in order:
                // the targets are a sorted set)
                targets.stream()
                        .filter(t -> !inScope(s, t))
                        .forEach(t -> errors.add(
                                "repositories.includes: '" + t + "' is not under the source's owner or group"));
            }
        } catch (IllegalArgumentException e) {
            // invalid selection: reported on its own where the configuration is applied
        }
        return errors;
    }

    /**
     * Whether the identifier still belongs to the source's current scope (owner, group). False once that scope
     * changed: its jobs then follow the orphan policy and approved builds are refused.
     */
    public boolean inScope(DiscoverySource s, String repository) {
        return true;
    }

    /** {@code owner/name}, or with {@code nested} {@code owner/any/depth/name}, under the source's owner. */
    protected boolean underOwner(String owner, String repository, boolean nested) {
        if (owner == null || repository == null) {
            return false;
        }
        String o = RepositoryMatcher.normalizeId(owner, caseSensitive()) + "/";
        String r = RepositoryMatcher.normalizeId(repository, caseSensitive());
        return r.length() > o.length() && r.startsWith(o) && (nested || r.indexOf('/', o.length()) < 0);
    }

    /** {@code ^${repository}} (the JCasC escape, often pasted into the form) means the same as {@code ${repository}}. */
    public static String expand(String template, String repository) {
        return template.replace("^${repository}", "${repository}").replace("${repository}", repository);
    }
}
