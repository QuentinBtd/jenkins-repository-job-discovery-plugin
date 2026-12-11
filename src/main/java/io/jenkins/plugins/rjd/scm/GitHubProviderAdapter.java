package io.jenkins.plugins.rjd.scm;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import hudson.Extension;
import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jenkins.scm.api.SCMSource;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.github_branch_source.Connector;
import org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials;
import org.jenkinsci.plugins.github_branch_source.app_credentials.AccessSpecifiedRepositories;

/**
 * GitHub (and GitHub Enterprise) through its REST API, with the GitHub Branch Source plugin's credentials. The
 * repositories of {@code organization} (an organization or a user) are listed; {@code EXPLICIT} looks up only the
 * named repositories. {@code url} is the API URL, empty for github.com (Enterprise:
 * {@code https://ghe.example.com/api/v3}). Repository identifiers are {@code organization/name}, case-insensitive;
 * manifests are read with the git plugin over the clone URL.
 */
@Extension(optional = true)
public class GitHubProviderAdapter extends ProviderAdapter {
    /** Links the plugin's classes now: without the plugin, this optional extension is skipped, not half-loaded. */
    public GitHubProviderAdapter() {
        Connector.class.getName();
    }

    private static final String GITHUB_API = "https://api.github.com";

    @Override
    public String type() {
        return "github";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.ARCHIVED_FILTER, Capability.FORK_FILTER);
    }

    @Override
    public boolean caseSensitive() {
        return false;
    }

    @Override
    public boolean listingIsAuthoritative() {
        return false; // GitHub lists the repositories the discovery account can see
    }

    @Override
    public Enumeration enumerate(DiscoverySource s, RepositoryMatcher matcher, TaskListener listener)
            throws InterruptedException {
        List<String> errors = validate(s);
        if (!errors.isEmpty()) {
            return new Enumeration(Map.of(), false, errors);
        }
        String api = s.getUrl() == null ? GITHUB_API : s.getUrl();
        String org = s.getOrganization();
        boolean archived = !Boolean.FALSE.equals(s.getRepositories().getIncludeArchived());
        boolean forks = !Boolean.FALSE.equals(s.getRepositories().getIncludeForks());
        Map<String, SCMSource> out = new TreeMap<>();
        Set<String> excluded = new java.util.TreeSet<>();
        List<String> unavailable = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        try {
            Map<String, String> auth = Map.of();
            StandardCredentials creds = null;
            if (s.getCredentialsId() != null) {
                requireSecure(api);
                // global context; also contextualizes GitHub App credentials for the organization
                creds = Connector.lookupScanCredentials(null, api, s.getCredentialsId(), org);
                if (!(creds instanceof StandardUsernamePasswordCredentials token)) {
                    throw new IllegalArgumentException("credentials '" + s.getCredentialsId()
                            + "' not found in the global store, not available for " + api
                            + " or not a \"Username with password\" (token) or GitHub App credential");
                }
                // checked on the credential that supplies the token: its copy for the organization keeps the App's
                // API URL and access strategy
                if (creds instanceof GitHubAppCredentials app) {
                    if (!api.trim().toLowerCase(java.util.Locale.ROOT).startsWith("https://")
                            && jenkins.model.Jenkins.get().getProxy() != null) {
                        // the App's token request goes through the GitHub plugin's own proxy selector, which does
                        // not spare loopback: refused before the token is requested
                        throw new IllegalArgumentException("GitHub App credentials '" + s.getCredentialsId()
                                + "' need an https:// API URL while Jenkins uses a proxy");
                    }
                    if (!sameApi(app.getApiUri(), api)) {
                        // its installation token is issued by, and only meant for, the App's own server
                        throw new IllegalArgumentException("GitHub App credentials '" + s.getCredentialsId()
                                + "' belong to " + apiOrDefault(app.getApiUri()) + ", not to " + api);
                    }
                    if (!(app.getRepositoryAccessStrategy() instanceof AccessSpecifiedRepositories spec
                            && org.equalsIgnoreCase(spec.getOwner()))) {
                        // git reads look the credential up again by ID, without the organization to infer it from
                        throw new IllegalArgumentException("GitHub App credentials '" + s.getCredentialsId()
                                + "' must specify their owner (" + org + ") in their repository access strategy");
                    }
                }
                // a personal access token, or the App installation token
                auth = Map.of("Authorization", "Bearer " + token.getPassword().getPlainText());
            }
            // not the GitHub client: it requests the absolute next-page URLs the server sends, with the token
            try (RestClient rest = new RestClient(api.replaceFirst("/+$", ""), auth)) {
                if (matcher.targets() != null) {
                    // one lookup per selected target, whatever the size of the organization
                    for (String target : matcher.targets()) {
                        if (!matcher.matches(target) || !inScope(s, target)) {
                            continue; // excluded
                        }
                        String name = target.substring(target.indexOf('/') + 1);
                        // each segment encoded: a malformed name is a 404, not a request that cannot be sent
                        RestClient.Response res;
                        try {
                            res = rest.get("/repos/" + RestClient.encode(org) + "/" + RestClient.encode(name));
                        } catch (RestClient.TooLarge | RestClient.Stalled e) {
                            // this repository's answer only: the others are still looked up (a connection failure
                            // is the host's, for every lookup: it ends them below)
                            unavailable.add(target + ": " + failure(e));
                            continue;
                        }
                        if (res.status() == 200) {
                            // one repository's bad answer (e.g. a truncated body, or a bad record) is reported for it:
                            // the others are still looked up
                            try {
                                JSONObject r = JSONObject.fromObject(res.body());
                                // another repository of this owner answering for this one would change that one's
                                // result (one transferred to another owner is left out by add(), as not part of the
                                // source); checked on the owner and name add() uses, and on full_name
                                JSONObject owner = r.optJSONObject("owner");
                                boolean ours = owner != null && org.equalsIgnoreCase(owner.optString("login"));
                                if (ours
                                        && (!matcher.normalize(org + "/" + r.optString("name"))
                                                        .equals(target)
                                                || !r.optString("full_name").equalsIgnoreCase(target))) {
                                    unavailable.add(target + ": GitHub answered the lookup with another repository");
                                    continue;
                                }
                                add(s, matcher, r, archived, forks, out, excluded);
                            } catch (IllegalArgumentException | net.sf.json.JSONException e) {
                                unavailable.add(target + ": " + failure(e));
                                continue;
                            }
                            if (!out.containsKey(target) && !excluded.contains(target)) {
                                notFound.add(target); // e.g. answered under another owner
                            }
                        } else if (res.status() == 404 || res.status() == 301) {
                            notFound.add(target); // missing or unreadable, or renamed or transferred
                        } else if (res.status() == 401
                                || res.status() == 429
                                || res.status() == 503
                                        && !res.header("Retry-After").isEmpty()
                                || res.status() == 403 && rateLimited(res)) {
                            // the one token refused, rate limited, or asked to wait: applies to every lookup, so stop
                            // here
                            throw new IOException("HTTP " + res.status() + " looking up " + target);
                        } else {
                            unavailable.add(target + ": " + lookupProblem("GitHub", res.status()));
                        }
                    }
                } else {
                    for (String path : listPaths(rest, creds, org)) {
                        boolean installation = path.startsWith("/installation/");
                        for (int page = 1; ; page++) {
                            if (page > RestClient.MAX_PAGES) {
                                throw new IOException("more than " + RestClient.MAX_PAGES + " pages of repositories");
                            }
                            RestClient.Response res =
                                    rest.get(path + (path.contains("?") ? "&" : "?") + "per_page=100&page=" + page);
                            if (res.status() != 200) {
                                throw new IOException("HTTP " + res.status() + " listing the repositories of " + org);
                            }
                            JSONArray repos = installation
                                    ? JSONObject.fromObject(res.body()).getJSONArray("repositories")
                                    : JSONArray.fromObject(res.body());
                            for (Object o : repos) {
                                // one bad record is reported for itself: the rest of the page, and the next pages,
                                // are still read
                                try {
                                    add(
                                            s,
                                            matcher,
                                            o instanceof JSONObject r ? r : new JSONObject(),
                                            archived,
                                            forks,
                                            out,
                                            excluded);
                                } catch (IllegalArgumentException | net.sf.json.JSONException e) {
                                    unavailable.add(failure(e));
                                }
                            }
                            // the next page is numbered here, never taken from the link; a full page without one (a
                            // proxy may drop the header) is followed by one more request, never taken for the last
                            // shortcut: exactly MAX_PAGES full pages without a link are reported as too many pages
                            if (!res.nextLink() && repos.size() < 100) {
                                break;
                            }
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // keep what was already diagnosed (e.g. a blocked repository) next to the failure that stopped it
            List<String> all = new ArrayList<>(unavailable);
            all.add(failure(e));
            // direct lookups: each exclusion is GitHub's answer for that repository alone
            return new Enumeration(out, false, withNotFound(all, notFound), excluded, matcher.targets() != null);
        }
        return new Enumeration(
                out,
                unavailable.isEmpty(),
                unavailable.isEmpty() ? unavailable : withNotFound(unavailable, notFound),
                excluded,
                matcher.targets() != null);
    }

    /**
     * The listing of {@code owner} the account can read in full. Owner listings only include another user's public
     * repositories, so an App lists its installation and a token user lists its own repositories; others are dropped
     * by {@link #add}.
     */
    private static List<String> listPaths(RestClient rest, StandardCredentials creds, String owner)
            throws IOException, InterruptedException {
        if (creds instanceof GitHubAppCredentials) {
            return List.of("/installation/repositories");
        }
        int org = rest.get("/orgs/" + RestClient.encode(owner)).status();
        if (org == 200) {
            return List.of("/orgs/" + RestClient.encode(owner) + "/repos");
        }
        if (org != 404) {
            throw new IOException("HTTP " + org + " looking up organization " + owner);
        }
        if (creds != null) {
            // which listing is complete depends on who the token is: never guessed
            RestClient.Response me = rest.get("/user");
            if (me.status() != 200) {
                throw new IOException("HTTP " + me.status() + " looking up the discovery account");
            }
            // a string, never a missing or coerced value: which listing is complete depends on it
            if (!(JSONObject.fromObject(me.body()).opt("login") instanceof String login) || login.isBlank()) {
                throw new IOException("GitHub did not name the discovery account");
            }
            if (owner.equalsIgnoreCase(login)) {
                return List.of("/user/repos?affiliation=owner");
            }
            // another user: their public repositories, and their private ones shared with the token's user
            return List.of("/users/" + RestClient.encode(owner) + "/repos", "/user/repos?affiliation=collaborator");
        }
        return List.of("/users/" + RestClient.encode(owner) + "/repos");
    }

    private static String apiOrDefault(String api) {
        return (api == null || api.isBlank() ? GITHUB_API : api).trim().replaceFirst("/+$", "");
    }

    /** The same API server, whatever the spelling (the empty URL is github.com's). */
    /** A token or password, which reads also send over HTTPS: only "Username with password" fits. */
    @Override
    public com.cloudbees.plugins.credentials.CredentialsMatcher discoveryCredentials() {
        return com.cloudbees.plugins.credentials.CredentialsMatchers.instanceOf(
                com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials.class);
    }

    /** GitHub's primary limit (no quota left), or a secondary one: told by Retry-After or by its message. */
    static boolean rateLimited(RestClient.Response res) {
        java.net.http.HttpHeaders h = res.headers();
        return h.firstValue("Retry-After").isPresent()
                || "0".equals(h.firstValue("X-RateLimit-Remaining").orElse(""))
                || res.body().toLowerCase(java.util.Locale.ROOT).contains("rate limit");
    }

    static boolean sameApi(String a, String b) {
        return sameServer(apiOrDefault(a), apiOrDefault(b));
    }

    private void add(
            DiscoverySource s,
            RepositoryMatcher matcher,
            JSONObject r,
            boolean archived,
            boolean forks,
            Map<String, SCMSource> out,
            Set<String> excluded) {
        // strings as sent, never coerced values (a number would read as a name); the record must agree with itself,
        // and name one repository as GitHub spells them: normalizing anything else (e.g. "tools/") could yield
        // another repository's identifier
        JSONObject ownerRecord = r.optJSONObject("owner");
        if (ownerRecord == null
                || !(ownerRecord.opt("login") instanceof String owner)
                || !(r.opt("name") instanceof String name)
                || !(r.opt("full_name") instanceof String fullName)
                || !name.matches("[A-Za-z0-9._-]+")
                || !fullName.equalsIgnoreCase(owner + "/" + name)) {
            throw new IllegalArgumentException("GitHub returned an inconsistent repository record; listing incomplete");
        }
        String path = s.getOrganization() + "/" + name;
        String id = matcher.normalize(path);
        // also drops a repository transferred elsewhere, and other owners' repositories of an installation
        if (!owner.equalsIgnoreCase(s.getOrganization()) || !matcher.matches(id)) {
            return;
        }
        // the latest answer wins: a repository in two listings (public and shared) may have changed between, and a
        // record refused below leaves no earlier result behind
        out.remove(id);
        excluded.remove(id);
        if ((archived || !flag(r, "archived")) && (forks || !flag(r, "fork"))) {
            // from the identifier, as the job's default checkout URL: a scan and a dry run see the same remote
            out.put(id, gitSource(s, id, httpsRemote(s, id)));
        } else {
            excluded.add(id);
        }
    }

    /** {@code organization/name}: a change of organization takes the previous one's repositories out of scope. */
    @Override
    public boolean inScope(DiscoverySource s, String repository) {
        return underOwner(s.getOrganization(), repository, false);
    }

    /** Refused (null) rather than thrown when a saved URL is malformed: called while a queued build is checked. */
    @Override
    public String currentCheckoutRemote(DiscoverySource s, String repository) {
        return s.getUrl() != null && !plainUrl(s.getUrl()) ? null : super.currentCheckoutRemote(s, repository);
    }

    /** Built from the identifier, not the listed source, so a scan and a later re-check always agree. */
    @Override
    public String checkoutRemote(DiscoverySource s, String repository, SCMSource src) {
        return s.getCheckoutUrlTemplate() != null
                ? expand(s.getCheckoutUrlTemplate(), repository)
                : httpsRemote(s, repository);
    }

    @Override
    public String apiUrl(String url) {
        return url == null ? GITHUB_API : url;
    }

    /** Checkouts go to the web host (github.com for api.github.com), not to the API URL. */
    @Override
    public String defaultCheckoutBase(String url) {
        return url == null || plainUrl(url) ? webBase(url) : url;
    }

    /** {@code https://<host>/<owner>/<name>.git}; the API URL of GitHub Enterprise ends in /api/v3. */
    static String httpsRemote(DiscoverySource s, String repository) {
        return webBase(s.getUrl()) + "/" + repository + ".git";
    }

    private static String webBase(String url) {
        java.net.URI api = java.net.URI.create((url == null ? GITHUB_API : url).replaceFirst("/+$", ""));
        String host = api.getHost();
        return "api.github.com".equalsIgnoreCase(host)
                ? "https://github.com"
                // GitHub Enterprise Cloud with data residency: api.<tenant>.ghe.com serves <tenant>.ghe.com
                : host != null && host.toLowerCase(java.util.Locale.ROOT).matches("api\\.[^.]+\\.ghe\\.com")
                        ? "https://" + host.substring(4)
                        : api.toString().replaceFirst("/api/v3$", "");
    }

    @Override
    public List<String> scopeErrors(DiscoverySource s) {
        // refused when saved too: every scan would refuse the source
        List<String> errors = new ArrayList<>(super.scopeErrors(s));
        if (s.getOrganization() == null) {
            errors.add("type github requires organization");
        }
        if (s.getUrl() != null && !plainUrl(s.getUrl())) {
            errors.add("url must be an http(s) API URL, e.g. https://ghe.example.com/api/v3");
        }
        return errors;
    }
}
