package io.jenkins.plugins.rjd.scm;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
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
import java.util.TreeSet;
import java.util.function.Consumer;
import jenkins.scm.api.SCMSource;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugin.gitea.servers.GiteaServers;

/**
 * Gitea (and Forgejo) through the Gitea plugin. Repositories of {@code organization} (an organization or a user)
 * are listed through the Gitea REST API (the plugin's navigator needs an owner item, its client follows next-page
 * links to any host). {@code url} must be a server configured in that plugin
 * (Manage Jenkins → System → Gitea Servers). Repository identifiers are {@code organization/name}; manifests are read
 * with the git plugin.
 */
@Extension(optional = true)
public class GiteaProviderAdapter extends ProviderAdapter {
    /**
     * Whether {@code res} is Gitea's own JSON refusal for a token without {@code scope} (e.g. "...required
     * scope(s): [read:user]" or ", required=[read:user], ..."), not any page mentioning a scope.
     */
    static boolean missingScope(RestClient.Response res, String scope) {
        if (res.status() != 403) {
            return false;
        }
        try {
            String message = JSONObject.fromObject(res.body()).optString("message");
            return java.util.regex.Pattern.compile("^token does not have at least one of required scope\\(s\\)[:,]"
                            + " (required=)?\\[[^\\]]*\\b" + java.util.regex.Pattern.quote(scope) + "\\b")
                    .matcher(message)
                    .find();
        } catch (net.sf.json.JSONException e) {
            return false; // not Gitea's JSON (e.g. a gateway's HTML page)
        }
    }

    /** Links the plugin's classes now: without the plugin, this optional extension is skipped, not half-loaded. */
    public GiteaProviderAdapter() {
        GiteaServers.class.getName();
    }

    @Override
    public String type() {
        return "gitea";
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
        return false; // Gitea lists the repositories the discovery account can see
    }

    @Override
    public Enumeration enumerate(DiscoverySource s, RepositoryMatcher matcher, TaskListener listener)
            throws InterruptedException {
        List<String> errors = validate(s);
        if (!errors.isEmpty()) {
            return new Enumeration(Map.of(), false, errors);
        }
        String url = serverUrl(s);
        Map<String, SCMSource> out = new TreeMap<>();
        Set<String> excluded = new TreeSet<>();
        List<String> problems = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        try {
            String rest = url + "/api/v1";
            // sent as Basic auth: each request with the credentials resolved for its own path (a domain may exclude
            // some, or hold another of the same ID), never looked up at a path no request goes to
            boolean creds = s.getCredentialsId() != null;
            if (creds) {
                requireSecure(rest);
            }
            // the login is confirmed at /user: every other request must carry those very credentials (the same ID
            // may resolve to another password on another path, unverified)
            Map<String, String> verified = creds ? basic(s, rest + "/user") : Map.of();
            if (verified == null) {
                throw new IllegalArgumentException("the discovery credentials are not available for " + rest + "/user");
            }
            java.util.function.Function<String, Map<String, String>> auth = path -> {
                if (!creds) {
                    return Map.of();
                }
                Map<String, String> h = basic(s, rest + path);
                if (h == null) {
                    throw new Unavailable("the discovery credentials are not available for " + rest + path);
                }
                if (!h.equals(verified)) {
                    throw new IllegalArgumentException(
                            "the discovery credentials for " + rest + path + " are not the ones verified at /user");
                }
                return h;
            };
            boolean archived = !Boolean.FALSE.equals(s.getRepositories().getIncludeArchived());
            boolean forks = !Boolean.FALSE.equals(s.getRepositories().getIncludeForks());
            Consumer<JSONObject> add = r -> {
                // the owner Gitea answers with, not the requested one: another owner's repository is never
                // added, nor marked as excluded for this owner's jobs
                // Gitea's own name rules: normalizing a malformed name (e.g. a trailing space) must never yield another
                // repository's identifier
                if (!(r.opt("full_name") instanceof String full) || !full.matches("[A-Za-z0-9._-]+/[A-Za-z0-9._-]+")) {
                    // never silently dropped from a listing that would then look complete
                    throw new IllegalArgumentException(
                            "Gitea returned a repository without its owner/name; listing incomplete");
                }
                String id = matcher.normalize(full);
                if (!inScope(s, id)) {
                    return; // another owner's repository
                }
                if (!matcher.matches(id)) {
                    return;
                }
                // the latest answer wins: a repository seen on two pages (the listing shifted) may have changed since,
                // and a record refused below leaves no earlier result behind
                out.remove(id);
                excluded.remove(id);
                if ((archived || !flag(r, "archived")) && (forks || !flag(r, "fork"))) {
                    // from the identifier, as the job's default checkout URL: a scan and a dry run see the same remote
                    String remote = cloneUrl(url, id);
                    // the Git read looks the ID up again at the clone URL: it must find the credentials verified at
                    // /user there, never others (e.g. another service's token) nor none (an anonymous read)
                    // (its kind checked first: another kind's password, e.g. a GitHub App's token, is never asked for)
                    com.cloudbees.plugins.credentials.common.StandardUsernameCredentials git =
                            creds ? gitCredentials(s, remote) : null;
                    if (creds && !(git != null && discoveryCredentials().matches(git) && verified.equals(basic(git)))) {
                        throw new IllegalArgumentException("the discovery credentials for the Git clone URL of " + id
                                + " are not the ones verified at /user");
                    }
                    out.put(id, gitSource(s, id, remote));
                } else {
                    excluded.add(id);
                }
            };
            // not the plugin's client: it follows the server's next-page links, with the credentials, to any host
            try (RestClient api = new RestClient(rest, Map.of())) {
                if (creds) {
                    // a rejected login can fall back to anonymous browsing, whose listing would look complete: the
                    // login must be confirmed, by Gitea itself (a user with a login, or its "missing scope" refusal
                    // for a valid token without read:user), never by a proxy's generic answer
                    RestClient.Response me = api.get("/user", verified);
                    // a string, never a coerced value (optString turns false into "false")
                    boolean user = me.status() == 200
                            && JSONObject.fromObject(me.body()).opt("login") instanceof String login
                            && !login.isBlank();
                    boolean scopeless = missingScope(me, "read:user");
                    if (me.status() == 401) {
                        throw new IllegalArgumentException(
                                "credentials '" + s.getCredentialsId() + "' were rejected by " + url);
                    }
                    if (!user && !scopeless) {
                        throw new IOException("HTTP " + me.status() + " checking the discovery credentials: Gitea"
                                + " did not confirm the login");
                    }
                }
                if (matcher.targets() != null) {
                    // one lookup per selected repository, whatever the size of the organization
                    for (String target : matcher.targets()) {
                        if (!matcher.matches(target) || !inScope(s, target)) {
                            continue; // excluded or outside the owner: reported as not returned
                        }
                        String name = target.substring(target.indexOf('/') + 1);
                        String path =
                                "/repos/" + RestClient.encode(s.getOrganization()) + "/" + RestClient.encode(name);
                        RestClient.Response res;
                        try {
                            res = api.get(path, auth.apply(path));
                        } catch (IOException | IllegalArgumentException e) {
                            // this repository only: no credentials for its path, or e.g. a truncated body or a
                            // stalled answer (the client is replaced for the next lookups)
                            problems.add(target + ": " + failure(e));
                            continue;
                        }
                        if (res.status() == 200) {
                            // one repository's bad answer is reported for it: the others are still looked up
                            try {
                                JSONObject r = JSONObject.fromObject(res.body());
                                // the answer must be about this repository: never about another selected one
                                if (!(r.opt("full_name") instanceof String full) || !full.equalsIgnoreCase(target)) {
                                    problems.add(target + ": Gitea answered the lookup with another repository");
                                    continue;
                                }
                                add.accept(r);
                            } catch (net.sf.json.JSONException e) {
                                problems.add(target + ": Gitea answered the lookup with invalid JSON");
                            } catch (IllegalArgumentException e) {
                                problems.add(target + ": " + e.getMessage());
                            }
                        } else if (missingScope(res, "read:repository")) {
                            // the same answer for every repository: reported once
                            throw new IOException("the discovery token lacks Gitea's read:repository scope");
                        } else if (res.status() == 403) {
                            // e.g. a token limited to public repositories: the others are still looked up
                            problems.add(target + ": not readable with the discovery credentials (HTTP 403)");
                        } else if (res.status() == 404) {
                            notFound.add(target); // missing or unreadable
                        } else if (res.status() / 100 == 3) {
                            // renamed, or a gateway (e.g. to https:// or a sign-in page): never followed, reported
                            // for this repository, and the others still looked up
                            problems.add(target + ": Gitea redirected the lookup (HTTP " + res.status() + ")");
                        } else if (res.status() == 414) {
                            // e.g. an overlong name: this repository only
                            problems.add(target + ": the lookup URL is too long for the server (HTTP 414)");
                        } else if (res.status() == 451) {
                            problems.add(target + ": unavailable for legal reasons (HTTP 451)");
                        } else if (res.status() / 100 == 5) {
                            // e.g. one broken repository: reported for it, the others still looked up
                            problems.add(target + ": Gitea failed to answer the lookup (HTTP " + res.status() + ")");
                        } else if (res.status() == 429) {
                            // rate limited: applies to every lookup, so stop here
                            throw new IOException("HTTP 429 looking up " + target);
                        } else {
                            // e.g. a gateway's answer for this repository: reported for it, the others still looked up
                            problems.add(target + ": Gitea answered the lookup with HTTP " + res.status());
                        }
                    }
                } else {
                    // page by page: matches already seen are kept if a later page fails
                    // one repository's bad record is reported for it: the rest of the page, and later records of
                    // it, are still read
                    repositories(api, auth, s.getOrganization(), r -> {
                        try {
                            add.accept(r);
                        } catch (IllegalArgumentException e) {
                            problems.add(e.getMessage());
                        }
                    });
                }
            }
        } catch (IOException | RuntimeException e) {
            problems.add(failure(e));
        }
        // direct lookups: each exclusion is Gitea's answer for that repository alone, final (a listing's is not)
        return new Enumeration(
                out,
                problems.isEmpty(),
                problems.isEmpty() ? problems : withNotFound(problems, notFound),
                excluded,
                matcher.targets() != null);
    }

    /**
     * Each repository of an organization, else of a user. Pages are numbered here: the server's next-page link only
     * says whether there is one (a page can be empty when its repositories are hidden from the account, with more
     * after it).
     */
    static void repositories(
            RestClient api,
            java.util.function.Function<String, Map<String, String>> auth,
            String owner,
            Consumer<JSONObject> each)
            throws IOException, InterruptedException {
        for (String kind : List.of("orgs", "users")) {
            for (int page = 1; ; page++) {
                if (page > RestClient.MAX_PAGES) {
                    throw new IOException("more than " + RestClient.MAX_PAGES + " pages of repositories for " + owner);
                }
                String path = "/" + kind + "/" + RestClient.encode(owner) + "/repos";
                Map<String, String> headers;
                try {
                    headers = auth.apply(path);
                } catch (Unavailable e) {
                    if (kind.equals("orgs") && page == 1) {
                        // credentials limited to a user's paths: the organization probe is skipped, never refused
                        break;
                    }
                    throw e;
                }
                RestClient.Response res = api.get(path + "?limit=50&page=" + page, headers);
                if ((res.status() == 404 || missingScope(res, "read:organization"))
                        && page == 1
                        && kind.equals("orgs")) {
                    // not an organization, or a token without read:organization (checked before existence); any
                    // other refusal (e.g. a gateway's) is reported as it is
                    break; // try a user
                }
                if (res.status() == 401 && kind.equals("users")) {
                    // Gitea 1.24 requires sign-in for its user routes, public repositories included
                    throw new IOException("HTTP 401 listing the repositories of user " + owner + ": this Gitea"
                            + " requires sign-in for /users/" + owner + "/repos; set discovery credentials, or select"
                            + " the public repositories with EXPLICIT");
                }
                if (res.status() != 200) {
                    throw new IOException("HTTP " + res.status() + " listing the repositories of " + owner);
                }
                for (Object o : JSONArray.fromObject(res.body())) {
                    // an entry that is no object is a record without its name: reported as such, never a stop
                    each.accept(o instanceof JSONObject r ? r : new JSONObject());
                }
                if (!res.nextLink()) {
                    return;
                }
            }
        }
        throw new IllegalStateException("unreachable: the user listing returns or throws");
    }

    /**
     * The URL as entered, without trailing slashes: never the plugin's normalized form, which decodes the path (an
     * encoded "/" is another installation to a reverse proxy).
     */
    static String serverUrl(DiscoverySource s) {
        return s.getUrl() == null ? null : s.getUrl().trim().replaceFirst("/+$", "");
    }

    /**
     * The one path every authenticated scan uses (the login check): the form filters and checks credentials there;
     * the other requests are checked on their own paths.
     */
    @Override
    public String apiUrl(String url) {
        return url == null ? null : url.trim().replaceFirst("/+$", "") + "/api/v1/user";
    }

    @Override
    public String defaultCheckoutBase(String url) {
        return url;
    }

    /** No credentials for a request's path (as opposed to other ones than those verified at /user). */
    static final class Unavailable extends IllegalArgumentException {
        Unavailable(String message) {
            super(message);
        }
    }

    /** @param server {@link #serverUrl}, computed once per scan */
    private static String cloneUrl(String server, String repository) {
        return server + "/" + repository + ".git";
    }

    @Override
    public String currentCheckoutRemote(DiscoverySource s, String repository) {
        return s.getUrl() != null && inScope(s, repository) ? checkoutRemote(s, repository, null) : null;
    }

    /** {@code organization/name}: a change of organization takes the previous one's repositories out of scope. */
    @Override
    public boolean inScope(DiscoverySource s, String repository) {
        return underOwner(s.getOrganization(), repository, false);
    }

    /** Built from the identifier, not the listed source, so a scan and a later re-check always agree. */
    @Override
    public String checkoutRemote(DiscoverySource s, String repository, SCMSource src) {
        return s.getCheckoutUrlTemplate() != null
                ? expand(s.getCheckoutUrlTemplate(), repository)
                : cloneUrl(serverUrl(s), repository);
    }

    /** Jenkins' own "Username with password" only: never another kind whose password is a token (a GitHub App). */
    @Override
    public com.cloudbees.plugins.credentials.CredentialsMatcher discoveryCredentials() {
        return CredentialsMatchers.instanceOf(
                com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl.class);
    }

    /** Refused when saved too: every scan would refuse the source. */
    @Override
    public List<String> scopeErrors(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.scopeErrors(s));
        if (s.getOrganization() == null) {
            errors.add("type gitea requires organization");
        } else if (s.getOrganization().contains("/")) {
            // a user or organization name is one path segment: "acme/" would look every repository up in vain
            errors.add("organization must be a Gitea user or organization name, without \"/\"");
        }
        if (s.getUrl() == null) {
            errors.add("type gitea requires url");
        } else if (!plainUrl(s.getUrl())) {
            errors.add(
                    "url must be the Gitea server's URL, without query or fragment (e.g. https://gitea.example.com)");
        }
        return errors;
    }

    @Override
    public List<String> validate(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.validate(s));
        // the same server however spelled, its path compared as written; never quoting the URL (it may hold a
        // pasted password)
        if (s.getUrl() != null
                && plainUrl(s.getUrl())
                && GiteaServers.get().getServers().stream()
                        .noneMatch(server -> sameServer(server.getServerUrl(), serverUrl(s)))) {
            errors.add("no Gitea server with this URL is configured (Manage Jenkins > System > Gitea Servers)");
        }
        return errors;
    }
}
