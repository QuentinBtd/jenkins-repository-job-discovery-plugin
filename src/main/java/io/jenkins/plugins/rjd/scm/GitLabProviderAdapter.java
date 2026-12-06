package io.jenkins.plugins.rjd.scm;

import com.cloudbees.plugins.credentials.common.StandardCredentials;
import hudson.Extension;
import hudson.model.TaskListener;
import io.jenkins.plugins.gitlabbranchsource.helpers.GitLabHelper;
import io.jenkins.plugins.gitlabserverconfig.servers.GitLabServer;
import io.jenkins.plugins.gitlabserverconfig.servers.GitLabServers;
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

/**
 * GitLab through its REST API, with the GitLab Branch Source plugin's server configuration and tokens. Projects of
 * {@code group} and its subgroups are listed on the server configured in that plugin (Manage Jenkins → System → GitLab) whose URL is {@code url}
 * (empty: gitlab.com). Repository identifiers are full project paths ({@code group/subgroup/project}); manifests
 * are read with the git plugin over the clone URL.
 */
@Extension(optional = true)
public class GitLabProviderAdapter extends ProviderAdapter {
    /** Links the plugin's classes now: without the plugin, this optional extension is skipped, not half-loaded. */
    public GitLabProviderAdapter() {
        GitLabServers.class.getName();
    }

    @Override
    public String type() {
        return "gitlab";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of(Capability.ARCHIVED_FILTER);
    }

    @Override
    public boolean listingIsAuthoritative() {
        return false; // GitLab lists the projects the discovery account can see
    }

    @Override
    public Enumeration enumerate(DiscoverySource s, RepositoryMatcher matcher, TaskListener listener)
            throws InterruptedException {
        List<String> errors = validate(s);
        if (!errors.isEmpty()) {
            return new Enumeration(Map.of(), false, errors);
        }
        boolean archived = !Boolean.FALSE.equals(s.getRepositories().getIncludeArchived());
        // one lookup per project: each exclusion is GitLab's answer for that project alone, final (a listing's is not)
        boolean direct = matcher.targets() != null && (s.getCredentialsId() != null || archived);
        Map<String, SCMSource> out = new TreeMap<>();
        Set<String> excluded = new java.util.TreeSet<>();
        List<String> problems = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        // exact targets searched in the group listing (anonymous, archived filter): those not yet accounted for
        Set<String> pending = null;
        try {
            // only the source's own token: the server's credentials (hook management) are never used, so listing,
            // reads and generated jobs all depend on what this source declares
            // validate() checked the credentials' kind at the API root; each request uses those resolved for its path
            boolean creds = s.getCredentialsId() != null;
            if (creds) {
                requireSecure(apiUrl(s.getUrl()));
            }
            // not GitLab4J: it follows redirects, and its token header would follow them to another host. Each request
            // carries the token of the credentials resolved for its own path (a domain may exclude some paths, or
            // hold another credential of the same ID)
            try (RestClient api = new RestClient(apiUrl(s.getUrl()), Map.of())) {
                // anonymous project details omit "archived" (the group listing has it): list when it is needed
                if (matcher.targets() != null && (creds || archived)) {
                    // one lookup per selected project, whatever the size of the group
                    // tokens GitLab rate-limited in this scan: a domain may give other paths another user's token
                    Set<Map<String, String>> limited = new java.util.HashSet<>();
                    for (String target : matcher.targets()) {
                        if (!matcher.matches(target) || !inScope(s, target)) {
                            continue; // excluded or outside the group: reported as not returned
                        }
                        String path = "/projects/" + RestClient.encode(target);
                        Map<String, String> auth = !creds ? Map.of() : token(s, apiUrl(s.getUrl()) + path);
                        if (auth == null) {
                            problems.add(target + ": the discovery credentials are not available for "
                                    + apiUrl(s.getUrl()) + path);
                            continue;
                        }
                        if (limited.contains(auth)) {
                            problems.add(target + ": not looked up, GitLab rate-limited its credentials (HTTP 429)");
                            continue;
                        }
                        RestClient.Response res;
                        try {
                            res = api.get(path, auth);
                        } catch (IOException e) {
                            // this project's answer only (e.g. oversized, or a body cut short); past the scan's
                            // deadline the client is shut down and every later lookup fails at once
                            problems.add(target + ": " + failure(e));
                            continue;
                        }
                        if (res.status() == 200) {
                            Object project;
                            try {
                                project = net.sf.json.JSONSerializer.toJSON(res.body());
                            } catch (net.sf.json.JSONException e) {
                                project = null; // e.g. a gateway's HTML page
                            }
                            if (project instanceof JSONObject p
                                    && !p.optString("path_with_namespace").isEmpty()
                                    && !matcher.normalize(p.optString("path_with_namespace"))
                                            .equals(target)) {
                                // the answer must be about this project: never about another selected one
                                problems.add(target + ": GitLab answered the lookup with another project");
                            } else if (project instanceof JSONObject p) {
                                int known = problems.size();
                                addOrReport(s, matcher, p, archived, out, excluded, problems);
                                if (problems.size() == known
                                        && !out.containsKey(target)
                                        && !excluded.contains(target)) {
                                    notFound.add(target); // e.g. a personal project of that path
                                }
                            } else {
                                // never quoted: the body is not GitLab's
                                problems.add(target + ": GitLab did not answer with a project");
                            }
                        } else if (res.status() / 100 == 3) {
                            // moved, or a gateway (e.g. a sign-in page): never followed; reported for this project,
                            // the listing incomplete, and the others still looked up
                            problems.add(target + ": GitLab redirected the lookup (HTTP " + res.status() + ")");
                        } else if (res.status() == 401 || res.status() == 403) {
                            // e.g. an access gateway's rule for this project: the others are still looked up
                            // (401: e.g. the token resolved for this project's path expired)
                            problems.add(target + ": not readable with the discovery credentials (HTTP " + res.status()
                                    + ")");
                        } else if (res.status() == 404) {
                            notFound.add(target);
                        } else if (res.status() == 429) {
                            // rate limited: for every lookup with these credentials, not with another user's
                            limited.add(auth);
                            problems.add(target + ": GitLab rate-limited the lookup (HTTP 429)");
                        } else {
                            // this project's answer (e.g. 400, 410, 414 or 451 from a gateway, or a 5xx): reported for
                            // it, the others still looked up
                            problems.add(target + ": GitLab answered the lookup with HTTP " + res.status());
                        }
                    }
                } else {
                    // exact targets listed (anonymous, archived filter): done once each is accounted for
                    if (matcher.targets() != null) {
                        pending = new java.util.HashSet<>(matcher.targets().stream()
                                .filter(t -> matcher.matches(t) && inScope(s, t))
                                .toList());
                    }
                    String groupPath = "/groups/" + RestClient.encode(group(s)) + "/projects";
                    Map<String, String> auth = !creds ? Map.of() : token(s, apiUrl(s.getUrl()) + groupPath);
                    if (auth == null) {
                        throw new IllegalArgumentException(
                                "the discovery credentials are not available for " + apiUrl(s.getUrl()) + groupPath);
                    }
                    // page by page: matches already seen are kept if a later page fails
                    // read to the last page once a listing is needed: a later record may replace an earlier answer,
                    // and a targeted scan must decide as a full one would; nothing to look for, no request
                    boolean needed = pending == null || !pending.isEmpty();
                    for (int page = 1; needed; page++) {
                        if (page > RestClient.MAX_PAGES) {
                            throw new IOException("more than " + RestClient.MAX_PAGES + " pages of projects");
                        }
                        // own and subgroup projects only: projects merely shared with the group are someone else's
                        RestClient.Response res = api.get(
                                groupPath
                                        + "?include_subgroups=true&with_shared=false&per_page=100"
                                        // the compact records hold all that is read, except the archived flag
                                        + (archived ? "&simple=true" : "")
                                        + "&page=" + page,
                                auth);
                        if (res.status() != 200) {
                            throw new IOException(
                                    "HTTP " + res.status() + " listing the projects of group " + s.getGroup());
                        }
                        JSONArray projects = JSONArray.fromObject(res.body());
                        for (Object o : projects) {
                            if (!(o instanceof JSONObject)) {
                                problems.add("GitLab listed a malformed project on page " + page + " of group "
                                        + s.getGroup());
                                continue;
                            }
                            String path = ((JSONObject) o).optString("path_with_namespace");
                            if (!path.isEmpty() && !inScope(s, path)) {
                                // e.g. a group's name: builds would later be refused as outside the group
                                throw new IllegalArgumentException("group must be the group's full path (e.g. "
                                        + path.substring(0, Math.max(0, path.lastIndexOf('/'))) + "), not \""
                                        + s.getGroup() + "\"");
                            }
                            int known = problems.size();
                            addOrReport(s, matcher, (JSONObject) o, archived, out, excluded, problems);
                            String id = path.isEmpty() ? null : matcher.normalize(path);
                            // only selected names reach out or excluded: an unrequested one changes nothing here
                            if (pending != null && id != null) {
                                // accounted for once listed or refused; an archived one (even if listed on an
                                // earlier page) is read to the last page, since a later record would replace it
                                if (excluded.contains(id)) {
                                    pending.add(id);
                                } else if (out.containsKey(id) || problems.size() > known) {
                                    pending.remove(id);
                                }
                            }
                        }
                        // either signal of a next page counts (a proxy may drop the custom header); a full page without
                        // either (a proxy may drop both) is followed by one more request, never taken for the last
                        if (res.header("X-Next-Page").isEmpty() && !res.nextLink() && projects.size() < 100) {
                            break;
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            List<String> all = new ArrayList<>(problems);
            all.add(failure(e));
            notSeen(pending, excluded, all);
            if (pending != null) {
                // archived on a page read, but later pages were not: never a confirmed exclusion
                for (String t : pending.stream().sorted().toList()) {
                    if (excluded.remove(t)) {
                        all.add(t + ": archived state not confirmed, the group listing failed");
                    }
                }
            }
            return new Enumeration(out, false, withNotFound(all, notFound), excluded, direct);
        }
        notSeen(pending, excluded, problems);
        return new Enumeration(
                out,
                problems.isEmpty(),
                problems.isEmpty() ? problems : withNotFound(problems, notFound),
                excluded,
                direct);
    }

    /** One project's own problem (e.g. its clone URL) is reported for it: the others are still listed. */
    private void addOrReport(
            DiscoverySource s,
            RepositoryMatcher matcher,
            JSONObject project,
            boolean archived,
            Map<String, SCMSource> out,
            Set<String> excluded,
            List<String> problems) {
        try {
            String path = project.optString("path_with_namespace");
            if (path.isEmpty()) {
                throw new IllegalArgumentException("GitLab returned a project without its path; listing incomplete");
            }
            String id = matcher.normalize(path);
            if (!inScope(s, id) || !matcher.matches(id)) {
                return;
            }
            // the latest answer wins: a project seen on two pages (the listing shifted) may have changed since, and
            // a record refused below leaves no earlier result behind
            out.remove(id);
            excluded.remove(id);
            net.sf.json.JSONObject namespace = project.optJSONObject("namespace");
            String kind = namespace == null ? "" : namespace.optString("kind");
            if (kind.equals("user")) {
                return; // a group's projects only: a user named like the group ("alex/tools") is not part of the source
            }
            if (!kind.equals("group")) {
                // unknown: never silently dropped from a listing that would then look complete
                throw new IllegalArgumentException(
                        "GitLab did not say whether " + path + " belongs to a group; listing incomplete");
            }
            if (archived || !flag(project, "archived")) {
                out.put(id, gitSource(s, id, cloneUrl(s, id, project)));
            } else {
                excluded.add(id);
            }
        } catch (IllegalArgumentException e) {
            problems.add(e.getMessage());
        }
    }

    /**
     * An incomplete listing gets no later check of its targets: those searched in the group listing (only then is
     * {@code pending} filled), never listed nor refused, and not archived either, are named.
     */
    private static void notSeen(Set<String> pending, Set<String> excluded, List<String> problems) {
        if (pending == null || problems.isEmpty()) {
            return;
        }
        pending.stream()
                .filter(t -> !excluded.contains(t))
                .sorted()
                .forEach(t -> problems.add(t + ": not seen in the group listing, which had errors"));
    }

    /** Refused when saved too: every scan would refuse the source. */
    @Override
    public List<String> scopeErrors(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.scopeErrors(s));
        if (s.getUrl() != null && !plainUrl(s.getUrl())) {
            errors.add(
                    "url must be the GitLab server's URL, without query or fragment (e.g. https://gitlab.example.com)");
        }
        if (group(s) == null || group(s).isEmpty()) {
            errors.add("type gitlab requires group");
        } else if (group(s).matches("\\d+")) {
            // identifiers start with the path: with an ID, every project would look outside the group
            errors.add("group must be the group's full path (e.g. acme/platform), not its ID " + s.getGroup());
        }
        return errors;
    }

    /** The REST root: credentials are looked up, offered and sent for the path they are used on. */
    @Override
    public String apiUrl(String url) {
        return trim(url == null ? GitLabServer.GITLAB_SERVER_URL : url) + "/api/v4";
    }

    /** Clones are under the server's own URL, not its REST root. */
    @Override
    public String defaultCheckoutBase(String url) {
        return url == null ? GitLabServer.GITLAB_SERVER_URL : url;
    }

    private static String url(DiscoverySource s) {
        return trim(s.getUrl() == null ? GitLabServer.GITLAB_SERVER_URL : s.getUrl());
    }

    /** The GitLab plugin server whose URL is the source's {@code url}, or null. */
    static GitLabServer server(DiscoverySource s) {
        for (GitLabServer server : GitLabServers.get().getServers()) {
            // the same server however spelled (e.g. with :443), as the GitLab plugin would reach it
            if (sameServer(server.getServerUrl(), url(s))) {
                return server;
            }
        }
        return null;
    }

    /** The group's path as identifiers spell it ("acme/" is "acme"): one form for lookups, listings and scope. */
    private static String group(DiscoverySource s) {
        return s.getGroup() == null ? null : RepositoryMatcher.normalizeId(s.getGroup(), true);
    }

    /**
     * The token header of the source's credentials as resolved for {@code url}, path included, or null when none is
     * available there.
     */
    private Map<String, String> token(DiscoverySource s, String url) {
        StandardCredentials c = credentialsFor(s, url);
        return c == null ? null : Map.of("PRIVATE-TOKEN", GitLabHelper.getPrivateTokenAsPlainText(c));
    }

    /** GitLab's own token credentials (personal or group access token), which Git can also use. */
    @Override
    public com.cloudbees.plugins.credentials.CredentialsMatcher discoveryCredentials() {
        return com.cloudbees.plugins.credentials.CredentialsMatchers.allOf(
                com.cloudbees.plugins.credentials.CredentialsMatchers.instanceOf(
                        com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials.class),
                GitLabServer.CREDENTIALS_MATCHER);
    }

    private static String trim(String url) {
        return url.replaceFirst("/+$", "");
    }

    private static String remote(DiscoverySource s, String path) {
        return url(s) + "/" + path + ".git";
    }

    /**
     * Where manifests are read: GitLab's own HTTP clone URL, which a custom clone root (e.g. {@code /git/}) changes,
     * when it is on the configured server; never another host, which would receive the token.
     */
    static String cloneUrl(DiscoverySource s, String id, JSONObject project) {
        String clone = project.optString("http_url_to_repo", "");
        if (clone.isEmpty()) {
            return remote(s, id);
        }
        java.net.URI u;
        try {
            u = java.net.URI.create(clone);
        } catch (IllegalArgumentException e) {
            u = null;
        }
        if (u == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) {
            // never quoted: a query or user part may hold a token
            throw new IllegalArgumentException("GitLab returned an unusable clone URL for " + id);
        }
        java.net.URI server = java.net.URI.create(url(s));
        if (!sameServer(
                u.getScheme() + "://" + u.getRawAuthority(), server.getScheme() + "://" + server.getRawAuthority())) {
            throw new IllegalArgumentException("GitLab serves " + id + " from another host (" + u.getHost()
                    + "): the discovery token is only sent to " + url(s));
        }
        // the same server is already checked: compare the rest (":443" or not, the same repository)
        java.net.URI byDefault = java.net.URI.create(remote(s, id));
        boolean samePlace = java.util.Objects.equals(u.getRawPath(), byDefault.getRawPath());
        if (!samePlace && !u.getRawPath().endsWith("/" + id + ".git")) {
            // a custom root (e.g. /git/) only prefixes the project's own path: another path is another project
            throw new IllegalArgumentException("GitLab's clone URL for " + id + " names another project");
        }
        if (s.getCheckoutUrlTemplate() == null && !samePlace) {
            // the default job checkout URL (no network when it is checked) would not reach this clone root
            throw new IllegalArgumentException("GitLab serves " + id + " at " + clone + ": set checkoutUrlTemplate"
                    + " to match (e.g. " + clone.replace(id, "${repository}") + ")");
        }
        return clone;
    }

    /** Null once the project is outside the current group, so approvals given for another group are refused. */
    /** {@code group/.../project}: a change of group takes the previous one's projects out of scope. */
    @Override
    public boolean inScope(DiscoverySource s, String repository) {
        return underOwner(group(s), repository, true);
    }

    /** Built from the identifier, not the listed source, so a scan and a later re-check always agree. */
    @Override
    public String checkoutRemote(DiscoverySource s, String repository, SCMSource src) {
        return s.getCheckoutUrlTemplate() != null
                ? expand(s.getCheckoutUrlTemplate(), repository)
                : remote(s, repository);
    }

    @Override
    public List<String> validate(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.validate(s));
        if ((s.getUrl() == null || plainUrl(s.getUrl())) && server(s) == null) {
            errors.add("no GitLab server with URL " + url(s) + " is configured (Manage Jenkins > System > GitLab)");
        }
        return errors;
    }
}
