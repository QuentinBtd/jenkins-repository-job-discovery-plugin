package io.jenkins.plugins.rjd.scm;

import com.cloudbees.jenkins.plugins.bitbucket.api.endpoint.BitbucketEndpoint;
import com.cloudbees.jenkins.plugins.bitbucket.endpoints.BitbucketEndpointConfiguration;
import com.cloudbees.jenkins.plugins.bitbucket.impl.endpoint.BitbucketCloudEndpoint;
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
import net.sf.json.JSONObject;

/**
 * Bitbucket Cloud and Data Center through the Bitbucket Branch Source plugin. Repositories of
 * {@code organization} (Cloud workspace, or Data Center project key) are listed through the Bitbucket REST API.
 * {@code url} selects an endpoint configured in that plugin (empty: Bitbucket Cloud). Repository identifiers are
 * {@code owner/slug}, case-insensitive; manifests are read with the git plugin over the clone URL.
 */
@Extension(optional = true)
public class BitbucketProviderAdapter extends ProviderAdapter {
    /** Up to this many Cloud targets are looked up one by one; more are asked for by slug in batches. */
    static final int CLOUD_DIRECT_LOOKUPS = 1;
    /** Slugs asked for in one filtered Cloud request (at most one repository each: one page of 100). */
    static final int CLOUD_SLUG_BATCH = 50;
    /** Only what is read: full records are about 40 times larger. */
    static final String CLOUD_FIELDS = "fields=next,values.slug,values.full_name";

    /** Links the plugin's classes now: without the plugin, this optional extension is skipped, not half-loaded. */
    public BitbucketProviderAdapter() {
        BitbucketEndpointConfiguration.class.getName();
    }

    @Override
    public String type() {
        return "bitbucket";
    }

    @Override
    public Set<Capability> capabilities() {
        return Set.of();
    }

    @Override
    public boolean caseSensitive() {
        return false;
    }

    @Override
    public boolean listingIsAuthoritative() {
        return false; // Bitbucket lists the repositories the discovery account can see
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
        List<String> denied = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        try {
            boolean cloud = cloud(s);
            String rest = cloud ? cloudApi : url + "/rest/api/1.0";
            // Jenkins' plain username/password only (see discoveryCredentials()), sent as Basic auth: each request with
            // the credentials resolved for its own path (a domain may exclude some, or hold another of the same ID),
            // never looked up at a path no request goes to
            boolean creds = s.getCredentialsId() != null;
            if (creds) {
                requireSecure(rest);
            }
            String owner = s.getOrganization();
            // not the plugin's client: its errors quote response headers (cookies), it goes through Jenkins' proxy
            // even for loopback, and it reads every page into memory before returning any
            String repos = cloud
                    ? "/repositories/" + RestClient.encode(owner)
                    : "/projects/" + RestClient.encode(owner) + "/repos";
            try (RestClient api = new RestClient(rest, Map.of())) {
                // anonymous Cloud allows 60 requests an hour: one target is looked up directly, more are asked for by
                // slug in batches, never by paging through the whole workspace
                List<String> wanted = new ArrayList<>();
                if (matcher.targets() != null) {
                    for (String t : matcher.targets()) {
                        if (!matcher.matches(t) || !inScope(s, t)) {
                            continue;
                        }
                        // a name that is no repository slug (at most 62 characters on Cloud) cannot exist: never
                        // asked for, by a direct lookup or in a batch
                        String n = t.substring(t.indexOf('/') + 1);
                        (n.matches("[A-Za-z0-9._-]+") && !n.matches("\\.+") && (!cloud || n.length() <= 62)
                                        ? wanted
                                        : notFound)
                                .add(t);
                    }
                }
                if (matcher.targets() != null && cloud && wanted.size() > CLOUD_DIRECT_LOOKUPS) {
                    // only slugs are in wanted: one overlong name never makes the whole request too long
                    List<String> asked = wanted;
                    for (int from = 0; from < asked.size(); from += CLOUD_SLUG_BATCH) {
                        List<String> batch = asked.subList(from, Math.min(from + CLOUD_SLUG_BATCH, asked.size()));
                        String q = batch.stream()
                                .map(t -> "\"" + t.substring(t.indexOf('/') + 1) + "\"")
                                .collect(java.util.stream.Collectors.joining(", ", "slug IN (", ")"));
                        RestClient.Response res =
                                api.get(repos + "?pagelen=100&" + CLOUD_FIELDS + "&q=" + RestClient.encode(q));
                        if (res.status() != 200) {
                            throw new IOException("HTTP " + res.status() + " looking up repositories of " + owner);
                        }
                        JSONObject body = JSONObject.fromObject(res.body());
                        // (Cloud has no discovery credentials: nothing is refused for its Git read)
                        boolean whole = addAll(s, matcher, body.getJSONArray("values"), out, cloud, denied);
                        if (body.has("next")) {
                            // at most one repository per slug: a page of 100 holds a batch
                            throw new IOException("the lookup of repositories of " + owner + " did not fit one page");
                        }
                        // this batch's answer is complete, every record read: its targets not returned are known now
                        if (whole) {
                            batch.stream().filter(t -> !out.containsKey(t)).forEach(notFound::add);
                        }
                    }
                } else if (matcher.targets() != null) {
                    // one lookup per selected repository, whatever the size of the workspace or project
                    for (String target : wanted) {
                        String slug = target.substring(target.indexOf('/') + 1);
                        String path = repos + "/" + RestClient.encode(slug);
                        Map<String, String> auth = !creds ? Map.of() : basic(s, rest + path);
                        if (auth == null) {
                            denied.add(target + ": the discovery credentials are not available for " + rest + path);
                            continue;
                        }
                        RestClient.Response res;
                        try {
                            res = api.get(path, auth);
                        } catch (IOException e) {
                            // this repository's answer only (e.g. oversized, or a body cut short); past the scan's
                            // deadline the client is shut down and every later lookup fails at once
                            denied.add(target + ": " + failure(e));
                            continue;
                        }
                        if (res.status() == 200) {
                            try {
                                // only for this target: an old name answering with another selected repository
                                // never decides that one's result (its own lookup may be refused)
                                add(s, matcher, JSONObject.fromObject(res.body()), out, cloud, target);
                            } catch (IllegalArgumentException | net.sf.json.JSONException e) {
                                // this repository only: the others are still looked up
                                denied.add(
                                        e instanceof IllegalArgumentException
                                                ? e.getMessage()
                                                : target + ": " + failure(e));
                                continue;
                            }
                            if (!out.containsKey(target)) {
                                notFound.add(target); // e.g. archived, or moved to another owner
                            }
                        } else if ((res.status() == 401 && !cloud) || res.status() == 403) {
                            // Data Center answers 401 for one repository the account may not read, a gateway may
                            // answer 403: reported for it, the listing incomplete, and the others still looked up
                            denied.add(target + ": not readable with the discovery credentials (HTTP " + res.status()
                                    + ")");
                        } else if (res.status() / 100 == 3) {
                            // e.g. a gateway's sign-in page: never followed, reported for this repository, the others
                            // still looked up
                            denied.add(target + ": Bitbucket redirected the lookup (HTTP " + res.status() + ")");
                        } else if (res.status() == 414) {
                            // e.g. an overlong name: this repository only
                            denied.add(target + ": the lookup URL is too long for the server (HTTP 414)");
                        } else if (res.status() == 404) {
                            notFound.add(target);
                        } else if (res.status() == 429) {
                            // rate limited: applies to every lookup, so stop here
                            throw new IOException("HTTP 429 looking up " + target);
                        } else {
                            // e.g. a 5xx for this repository: reported for it, the others still looked up
                            denied.add(target + ": Bitbucket answered the lookup with HTTP " + res.status());
                        }
                    }
                } else {
                    Map<String, String> listing = !creds ? Map.of() : basic(s, rest + repos);
                    if (listing == null) {
                        throw new IllegalArgumentException(
                                "the discovery credentials are not available for " + rest + repos);
                    }
                    // page by page: matches already seen are kept if a later page fails
                    String cursor = "0"; // Data Center: where the page starts
                    String query = "pagelen=100&" + CLOUD_FIELDS; // Cloud: then the query of the "next" link
                    Set<String> queried = new java.util.HashSet<>(Set.of(query));
                    for (int page = 1; ; page++) {
                        if (page > RestClient.MAX_PAGES) {
                            throw new IOException("more than " + RestClient.MAX_PAGES + " pages of repositories");
                        }
                        RestClient.Response res =
                                api.get(repos + "?" + (cloud ? query : "limit=100&start=" + cursor), listing);
                        if (res.status() != 200) {
                            throw new IOException("HTTP " + res.status() + " listing the repositories of " + owner);
                        }
                        JSONObject body = JSONObject.fromObject(res.body());
                        addAll(s, matcher, body.getJSONArray("values"), out, cloud, denied);
                        if (cloud) {
                            if (!body.has("next")) {
                                break;
                            }
                            // Cloud's continuation is opaque: take its query, but only for this listing on this API
                            String next = query;
                            try {
                                java.net.URI n = java.net.URI.create(body.getString("next"));
                                java.net.URI expected = java.net.URI.create(cloudApi + repos);
                                if (sameServer(
                                                n.getScheme() + "://" + n.getRawAuthority(),
                                                expected.getScheme() + "://" + expected.getRawAuthority())
                                        && expected.getRawPath().equals(n.getRawPath())
                                        && n.getRawQuery() != null) {
                                    next = n.getRawQuery();
                                }
                            } catch (IllegalArgumentException e) {
                                // reported below
                            }
                            if (!queried.add(next)) {
                                throw new IOException("the repository listing of " + owner
                                        + " continues elsewhere or does not advance");
                            }
                            query = next;
                        } else {
                            // both fields are required: a missing one would end a partial listing as if complete
                            if (!(body.opt("isLastPage") instanceof Boolean last)) {
                                throw new IOException("the repository listing of " + owner + " has no isLastPage");
                            }
                            if (last) {
                                break;
                            }
                            if (!(body.opt("nextPageStart") instanceof Number next)
                                    || next.longValue() <= Long.parseLong(cursor)) {
                                throw new IOException("the repository listing of " + owner + " does not advance");
                            }
                            cursor = String.valueOf(next.longValue());
                        }
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            List<String> all = new ArrayList<>(denied);
            all.add(failure(e));
            return new Enumeration(out, false, withNotFound(all, notFound));
        }
        // complete: the scan reports the targets not returned; incomplete, it reports nothing more, so here
        return new Enumeration(out, denied.isEmpty(), denied.isEmpty() ? denied : withNotFound(denied, notFound));
    }

    /** Bitbucket Cloud's API root; tests point it at a local server. */
    static String cloudApi = "https://api.bitbucket.org/2.0";

    /** Data Center leaves archived repositories out, in listings and lookups alike (never a confirmed exclusion). */
    /** A repository whose Git read the discovery credentials cannot do: reported for it, never a stop. */
    static final class NotReadable extends IllegalArgumentException {
        NotReadable(String message) {
            super(message);
        }
    }

    /**
     * Adds a page's repositories; a bad record is reported for itself, the others still read.
     *
     * @return whether every record was read
     */
    private boolean addAll(
            DiscoverySource s,
            RepositoryMatcher matcher,
            net.sf.json.JSONArray values,
            Map<String, SCMSource> out,
            boolean cloud,
            List<String> denied) {
        boolean whole = true;
        for (Object o : values) {
            try {
                if (!(o instanceof JSONObject r)) {
                    throw new IllegalArgumentException(
                            "Bitbucket returned a repository that is no object; listing" + " incomplete");
                }
                add(s, matcher, r, out, cloud, null);
            } catch (IllegalArgumentException e) {
                denied.add(e.getMessage());
                whole = false;
            }
        }
        return whole;
    }

    /**
     * @param cloud {@link #cloud}, decided once per scan
     * @param only the target a direct lookup asked for, whose answer adds nothing else; null for a listing
     */
    private void add(
            DiscoverySource s,
            RepositoryMatcher matcher,
            JSONObject r,
            Map<String, SCMSource> out,
            boolean cloud,
            String only) {
        String owner;
        if (cloud) {
            // a string as sent, never a coerced value (an object's text could hold a "/")
            String full = r.opt("full_name") instanceof String f ? f : "";
            int slash = full.indexOf('/');
            if (slash <= 0 || slash == full.length() - 1) {
                // never silently dropped from a listing that would then look complete; never quoted either
                throw new IllegalArgumentException(
                        "Bitbucket returned a repository without its workspace; listing incomplete");
            }
            owner = full.substring(0, slash);
        } else {
            JSONObject project = r.optJSONObject("project");
            if (project == null || !(project.opt("key") instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException(
                        "Bitbucket returned a repository without its project; listing" + " incomplete");
            }
            owner = key;
        }
        // the returned owner, not the requested one: a moved repository is no longer part of the source
        if (!owner.equalsIgnoreCase(s.getOrganization())) {
            return;
        }
        // a string as sent, never a coerced value (false would read "false")
        if (!(r.opt("slug") instanceof String slug)
                || !slug.matches("[A-Za-z0-9._-]+")
                || slug.matches("\\.+")
                // Cloud names the repository twice: both must agree, or which one was meant is unknown
                || (cloud && !r.optString("full_name").equalsIgnoreCase(owner + "/" + slug))) {
            // never part of a path: "../other/tools" would read another project's repository
            throw new IllegalArgumentException("Bitbucket returned an invalid repository slug; listing incomplete");
        }
        String id = matcher.normalize(s.getOrganization() + "/" + slug);
        if (only != null && !id.equals(only)) {
            return; // e.g. renamed: reported as not returned
        }
        // the archived flag only matters for selected repositories: an excluded one never fails the listing
        if (matcher.matches(id) && (cloud || !flag(r, "archived"))) {
            // from the identifier, as the job's default checkout URL: a scan and a dry run see the same remote
            String remote = serverUrl(s) + (cloud ? "/" : "/scm/") + id + ".git";
            // the Git read looks the ID up again at the clone URL: it must find the same kind there, never another
            // (e.g. another service's token) nor none (an anonymous read)
            if (s.getCredentialsId() != null
                    && !(gitCredentials(s, remote) instanceof StandardUsernamePasswordCredentials up
                            && discoveryCredentials().matches(up))) {
                throw new NotReadable(id + ": the discovery credentials are not available for its Git clone URL");
            }
            out.put(id, gitSource(s, id, remote));
        }
    }

    /** Jenkins' own "Username with password" only: what Bitbucket documents, and never another kind's token. */
    @Override
    public com.cloudbees.plugins.credentials.CredentialsMatcher discoveryCredentials() {
        return com.cloudbees.plugins.credentials.CredentialsMatchers.instanceOf(
                com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl.class);
    }

    /**
     * None: credentials are only looked up for the paths they are sent to (a domain may be limited to one project's
     * REST and Git paths); the form checks the Git host.
     */
    @Override
    public String apiUrl(String url) {
        return null;
    }

    /** Cloud discovery is anonymous: the form and the scan refuse credentials before looking them up. */
    @Override
    public String refusesCredentials(String url) {
        return sameServer(url == null ? BitbucketCloudEndpoint.SERVER_URL : url, BitbucketCloudEndpoint.SERVER_URL)
                ? "Bitbucket Cloud discovery lists public repositories only: leave the discovery credentials empty"
                        + " (private workspaces are not supported, see docs/providers.md)"
                : super.refusesCredentials(url);
    }

    /** A blank URL is Bitbucket Cloud: checkouts go to bitbucket.org. */
    @Override
    public String defaultCheckoutBase(String url) {
        return url == null ? BitbucketCloudEndpoint.SERVER_URL : url;
    }

    /**
     * The URL as entered, without trailing slashes: never the plugin's normalized form, which decodes the path (an
     * encoded "/" is another installation to a reverse proxy).
     */
    static String serverUrl(DiscoverySource s) {
        return (s.getUrl() == null
                        ? BitbucketCloudEndpoint.SERVER_URL
                        : s.getUrl().trim())
                .replaceFirst("/+$", "");
    }

    static boolean cloud(DiscoverySource s) {
        return sameServer(serverUrl(s), BitbucketCloudEndpoint.SERVER_URL);
    }

    /** {@code owner/slug}: a change of workspace or project takes the previous one's repositories out of scope. */
    @Override
    public boolean inScope(DiscoverySource s, String repository) {
        return underOwner(s.getOrganization(), repository, false);
    }

    /** Built from the identifier, not the listed source, so a scan and a later re-check always agree. */
    @Override
    public String checkoutRemote(DiscoverySource s, String repository, SCMSource src) {
        if (s.getCheckoutUrlTemplate() != null) {
            return expand(s.getCheckoutUrlTemplate(), repository);
        }
        return remote(s, repository);
    }

    private static String remote(DiscoverySource s, String repository) {
        return serverUrl(s) + (cloud(s) ? "/" : "/scm/") + repository + ".git";
    }

    /** Refused when saved too: every scan would refuse the source. */
    @Override
    public List<String> scopeErrors(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.scopeErrors(s));
        if (s.getUrl() != null && !plainUrl(s.getUrl())) {
            // the repository path is appended to it: a query or fragment would swallow it
            errors.add("url must be the Bitbucket server's URL, without query or fragment"
                    + " (e.g. https://bitbucket.example.com)");
        }
        if (s.getOrganization() == null) {
            errors.add("type bitbucket requires organization (Cloud workspace or Data Center project key)");
        } else if (s.getOrganization().startsWith("{") && cloud(s)) {
            // the API accepts it, but answers with slugs: every repository would look like another workspace's
            errors.add("organization must be the Cloud workspace's slug (as in bitbucket.org/<slug>), not its UUID");
        }
        return errors;
    }

    @Override
    public List<String> validate(DiscoverySource s) {
        List<String> errors = new ArrayList<>(super.validate(s));
        String url = serverUrl(s);
        boolean known = false;
        for (BitbucketEndpoint e : BitbucketEndpointConfiguration.get().getEndpoints()) {
            known |= sameServer(url, e.getServerURL());
        }
        if (!known) {
            // never quoting the URL: it may hold a pasted password
            errors.add("no Bitbucket endpoint with this URL is configured (Manage Jenkins > System > Bitbucket"
                    + " Endpoints)");
        }
        return errors;
    }
}
