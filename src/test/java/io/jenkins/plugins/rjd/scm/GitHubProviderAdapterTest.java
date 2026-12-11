package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import io.jenkins.plugins.rjd.config.RepositorySelection;
import io.jenkins.plugins.rjd.config.SelectionMode;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import jenkins.plugins.git.GitSCMSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GitHubProviderAdapterTest {
    private final List<String> requests = new CopyOnWriteArrayList<>();
    /** With their query, e.g. which affiliation /user/repos was asked for. */
    private final List<String> queries = new CopyOnWriteArrayList<>();

    private final Map<String, String> routes = new HashMap<>();
    private final List<String> tokens = new CopyOnWriteArrayList<>();
    private HttpServer http;
    private String api;
    /** A proxy that strips the Link header. */
    private volatile boolean dropLinks;

    @BeforeEach
    void fakeGitHub() throws Exception {
        http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            requests.add(path);
            queries.add(path + "?" + ex.getRequestURI().getQuery());
            tokens.add(String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            String query = String.valueOf(ex.getRequestURI().getQuery());
            // pages after the first are keyed "path#n"; a next page is announced with a link to another host,
            // which must never be followed: the client numbers its pages on the configured server
            String page = query.replaceFirst(".*[?&]?page=(\\d+).*", "$1");
            String body = query.contains("page=") && !"1".equals(page)
                    ? routes.getOrDefault(path + "#" + page, "[]")
                    : routes.get(path);
            if (!dropLinks
                    && query.contains("page=")
                    && routes.containsKey(path + "#" + (Integer.parseInt(page) + 1))) {
                ex.getResponseHeaders().add("Link", "<https://elsewhere.invalid" + path + "?page=9>; rel=\"next\"");
            }
            if ("STALL".equals(body)) {
                // headers, then a body that never completes
                ex.sendResponseHeaders(200, 100);
                ex.getResponseBody().write('{');
                ex.getResponseBody().flush();
                try {
                    Thread.sleep(5_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ex.close();
                return;
            }
            // "NNN" or "NNN:body" answers with that status
            int status =
                    body == null ? 404 : body.matches("\\d{3}(:.*)?") ? Integer.parseInt(body.substring(0, 3)) : 200;
            String text = status == 200
                    ? body
                    : body != null && body.length() > 4 ? body.substring(4) : "{\"message\":\"failed\"}";
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            if (status == 503) {
                ex.getResponseHeaders().add("Retry-After", "60"); // an outage asking clients to wait
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        // a stalled answer must not hold the next requests
        http.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        http.start();
        api = "http://127.0.0.1:" + http.getAddress().getPort();
        String limit = "{\"limit\":5000,\"remaining\":5000,\"reset\":9999999999}";
        routes.put("/", "{\"rate_limit_url\":\"" + api + "/rate_limit\"}");
        routes.put(
                "/rate_limit",
                "{\"resources\":{\"core\":" + limit + ",\"search\":" + limit + ",\"graphql\":" + limit
                        + ",\"integration_manifest\":" + limit + "},\"rate\":" + limit + "}");
        routes.put("/orgs/acme", "{\"login\":\"acme\",\"id\":1}");
        routes.put(
                "/orgs/acme/repos",
                "[" + repo("Tools", false, false) + "," + repo("old", true, false) + "," + repo("copy", false, true)
                        + "]");
        routes.put("/orgs/acme/repos#2", "[" + repo("second", false, false) + "]");
        routes.put("/repos/acme/tools", repo("Tools", false, false));
        routes.put("/repos/acme/aaa", repo("aaa", false, false));
        // transferred to another owner: GitHub redirects the old name
        routes.put("/repos/acme/moved", repo("moved", false, false).replace("acme", "other"));
        routes.put("/repos/acme/zzz", "500");
    }

    @AfterEach
    void stop() {
        http.stop(0);
    }

    private DiscoverySource source(SelectionMode mode, List<String> includes) {
        return source(mode, includes, List.of());
    }

    private DiscoverySource source(SelectionMode mode, List<String> includes, List<String> excludes) {
        DiscoverySource s = new DiscoverySource("gh", "github");
        s.setUrl(api);
        s.setOrganization("acme");
        RepositorySelection sel = new RepositorySelection(mode, includes, excludes);
        sel.setIncludeArchived(false);
        sel.setIncludeForks(false);
        s.setRepositories(sel);
        return s;
    }

    private static Enumeration enumerate(DiscoverySource s) throws InterruptedException {
        return new GitHubProviderAdapter()
                .enumerate(s, RepositoryMatcher.of(s.getRepositories(), false), TaskListener.NULL);
    }

    @Test
    void checkoutRemoteDefaultsToHttps(JenkinsRule j) {
        GitHubProviderAdapter a = new GitHubProviderAdapter();
        DiscoverySource s = new DiscoverySource("gh", "github");
        s.setOrganization("acme");
        assertEquals("https://github.com/acme/tools.git", a.currentCheckoutRemote(s, "acme/tools"));
        s.setUrl("https://ghe.example.com/api/v3/");
        assertEquals("https://ghe.example.com/acme/tools.git", a.currentCheckoutRemote(s, "acme/tools"));
        s.setUrl("https://API.github.com:443");
        assertEquals("https://github.com/acme/tools.git", a.currentCheckoutRemote(s, "acme/tools"));
        s.setUrl("https://api.octocorp.ghe.com");
        assertEquals("https://octocorp.ghe.com/acme/tools.git", a.currentCheckoutRemote(s, "acme/tools"));
        s.setCheckoutUrlTemplate("git@github.com:${repository}.git");
        assertEquals("git@github.com:acme/tools.git", a.currentCheckoutRemote(s, "acme/tools"));
        // after a change of organization, the previous one's repositories are out of scope
        assertNull(a.currentCheckoutRemote(s, "old-org/tools"));
        assertFalse(a.inScope(s, "acme/nested/tools"));
        assertEquals(List.of("type github requires organization"), a.validate(new DiscoverySource("gh", "github")));
    }

    @Test
    void listsOrganizationWithFiltersAndReadsWithGit(JenkinsRule j) throws Exception {
        Enumeration en = enumerate(source(SelectionMode.ALL, List.of()));
        assertEquals(Set.of("acme/tools", "acme/second"), en.repositories().keySet(), en.errors() + " " + requests);
        assertTrue(en.complete(), en.errors().toString());
        // read from the same remote as the job's default checkout
        assertEquals(api + "/acme/tools.git", ((GitSCMSource) en.repositories().get("acme/tools")).getRemote());
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        assertEquals(
                new GitHubProviderAdapter().currentCheckoutRemote(s, "acme/tools"),
                ((GitSCMSource) en.repositories().get("acme/tools")).getRemote());
        // seen but filtered out: their jobs follow the orphan policy
        assertEquals(Set.of("acme/old", "acme/copy"), en.excluded());
    }

    /** A full page without a next-page link (a proxy dropped it) is not taken for the last one. */
    @Test
    void fullPageWithoutLinkIsFollowedByTheNext(JenkinsRule j) throws Exception {
        dropLinks = true;
        routes.put(
                "/orgs/acme/repos",
                java.util.stream.IntStream.range(0, 100)
                        .mapToObj(i -> repo("r" + i, false, false))
                        .collect(java.util.stream.Collectors.joining(",", "[", "]")));
        Enumeration en = enumerate(source(SelectionMode.ALL, List.of()));
        assertTrue(en.complete(), en.errors().toString());
        assertEquals(101, en.repositories().size(), "page 2 was read: " + queries);
        assertTrue(en.repositories().containsKey("acme/second"));
    }

    /** Exact targets are looked up one by one, case-insensitively, without listing the organization. */
    @Test
    void explicitTargetsAreLookedUpDirectly(JenkinsRule j) throws Exception {
        Enumeration en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/tools", "acme/missing", "acme/moved")));
        assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
        // a name under another owner is a configuration error, never looked up
        assertEquals(
                List.of("repositories.includes: 'other/tools' is not under the source's owner or group"),
                new GitHubProviderAdapter().validate(source(SelectionMode.EXPLICIT, List.of("other/tools"))));
        // missing or transferred targets are simply not returned: the scan reports them
        assertTrue(en.complete(), en.errors().toString());
        assertFalse(requests.contains("/orgs/acme/repos"), requests.toString());
    }

    /** Excluded targets are never requested; a failed lookup keeps the earlier ones. */
    @Test
    void explicitLookupsKeepPartialResults(JenkinsRule j) throws Exception {
        Enumeration en = enumerate(
                source(SelectionMode.EXPLICIT, List.of("acme/aaa", "acme/skip", "acme/zzz"), List.of("acme/skip")));
        assertEquals(Set.of("acme/aaa"), en.repositories().keySet(), en.errors() + " " + requests);
        assertFalse(en.complete());
        assertFalse(requests.contains("/repos/acme/skip"), requests.toString());
    }

    /** A failed probe is no answer: never a fallback to a listing that may be partial. */
    @Test
    void failedProbesFailTheListing(JenkinsRule j) throws Exception {
        routes.put("/orgs/flaky", "500");
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        s.setOrganization("flaky");
        Enumeration en = enumerate(s);
        assertFalse(en.complete());
        assertTrue(
                en.errors().get(0).contains("HTTP 500 looking up organization flaky"),
                en.errors().toString());
        assertFalse(requests.contains("/users/flaky/repos"), requests.toString());
    }

    /** A record that does not say whether it is a fork is not let through a fork filter. */
    @Test
    void missingFilterFlagsFailTheListing(JenkinsRule j) throws Exception {
        // a bad record, then a valid one on the same page: reported, and the valid one still listed
        routes.put(
                "/orgs/acme/repos",
                "[" + repo("Tools", false, false).replace(",\"fork\":false", "") + "," + repo("next", false, false)
                        + "]");
        routes.remove("/orgs/acme/repos#2");
        Enumeration en = enumerate(source(SelectionMode.ALL, List.of()));
        assertFalse(en.complete());
        assertEquals(
                Set.of("acme/next"), en.repositories().keySet(), en.errors().toString());
        assertTrue(
                en.errors().get(0).contains("whether acme/Tools is fork"),
                en.errors().toString());
    }

    /** A malformed name is just not found: the next targets are still looked up. */
    @Test
    void malformedTargetsDoNotStopTheLookups(JenkinsRule j) throws Exception {
        Enumeration en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/bad name", "acme/tools")));
        assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
        assertTrue(en.complete(), en.errors().toString());
    }

    /** A malformed page fails the listing without its content reaching the scan history. */
    @Test
    void invalidJsonIsNotQuoted(JenkinsRule j) throws Exception {
        routes.put("/orgs/acme/repos", "[{\"name\":\"x\",\"description\":\"SECRET-DESCRIPTION\"");
        Enumeration en = enumerate(source(SelectionMode.ALL, List.of()));
        assertFalse(en.complete());
        assertEquals(List.of("enumeration incomplete: the provider answered with invalid JSON"), en.errors());
    }

    /** Checkout credentials are filtered by the Git host, not by the API host. */
    @Test
    void checkoutGoesToTheWebHost(JenkinsRule j) {
        GitHubProviderAdapter a = new GitHubProviderAdapter();
        assertEquals("https://github.com", a.defaultCheckoutBase(null));
        assertEquals("https://github.com", a.defaultCheckoutBase("https://api.github.com"));
        assertEquals("https://ghe.example.com", a.defaultCheckoutBase("https://ghe.example.com/api/v3"));
        // an App's API compared as written: an encoded "/" is another path to a reverse proxy
        assertTrue(GitHubProviderAdapter.sameApi(null, "https://api.github.com/"));
        assertFalse(GitHubProviderAdapter.sameApi(
                "https://ghe.example.com/a%2Fb/api/v3", "https://ghe.example.com/a/b/api/v3"));
    }

    /** Another user's private repositories shared with the token's user are listed too. */
    @Test
    void sharedPrivateRepositoriesOfAnotherUserAreListed(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "bot", null, "bot", "secret"));
        routes.put("/user", "{\"login\":\"bot\",\"id\":8,\"type\":\"User\"}");
        routes.put(
                "/users/alice/repos", "[" + repo("public-tools", false, false).replace("acme", "alice") + "]");
        routes.put(
                "/user/repos",
                "[" + repo("private-tools", false, false).replace("acme", "alice") + ","
                        + repo("other", false, false).replace("acme", "carol") + "]");
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        s.setOrganization("alice");
        s.setCredentialsId("bot");
        Enumeration en = enumerate(s);
        assertEquals(
                Set.of("alice/public-tools", "alice/private-tools"),
                en.repositories().keySet(),
                en.errors().toString());
        assertTrue(en.complete(), en.errors().toString());
        assertTrue(
                queries.stream().anyMatch(q -> q.startsWith("/user/repos?affiliation=collaborator&")),
                queries.toString());
        // in both listings, archived in between: the latest answer wins, in either order
        s.getRepositories().setIncludeArchived(false);
        for (boolean archivedFirst : new boolean[] {false, true}) {
            routes.put(
                    "/users/alice/repos",
                    "[" + repo("both", archivedFirst, false).replace("acme", "alice") + "]");
            routes.put("/user/repos", "[" + repo("both", !archivedFirst, false).replace("acme", "alice") + "]");
            en = enumerate(s);
            assertEquals(
                    archivedFirst ? Set.of("alice/both") : Set.of(),
                    en.repositories().keySet());
            assertEquals(archivedFirst ? Set.of() : Set.of("alice/both"), en.excluded());
        }
        // active, then a second answer without its archived flag: neither selected nor excluded
        routes.put("/users/alice/repos", "[" + repo("both", false, false).replace("acme", "alice") + "]");
        routes.put(
                "/user/repos",
                "[" + repo("both", false, false).replace("acme", "alice").replace("\"archived\":false,", "") + "]");
        en = enumerate(s);
        assertFalse(en.complete());
        assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
        assertEquals(Set.of(), en.excluded());
    }

    @Test
    void malformedApiUrlIsRefused(JenkinsRule j) {
        DiscoverySource s = new DiscoverySource("gh", "github");
        s.setOrganization("acme");
        s.setUrl("https://ghe example.com/api/v3");
        GitHubProviderAdapter a = new GitHubProviderAdapter();
        assertTrue(a.validate(s).contains("url must be an http(s) API URL, e.g. https://ghe.example.com/api/v3"));
        assertNull(a.currentCheckoutRemote(s, "acme/tools"), "a queued build is refused, not failed");
        // a fragment would swallow every request path appended to the URL
        s.setUrl("https://ghe.example.com/api/v3#docs");
        assertTrue(a.validate(s).contains("url must be an http(s) API URL, e.g. https://ghe.example.com/api/v3"));
    }

    /** A direct lookup's exclusion is final: it stands even when another lookup failed. */
    @Test
    void directLookupExclusionsAreConfirmed(JenkinsRule j) throws Exception {
        routes.put("/repos/acme/old", repo("old", true, false));
        routes.put("/repos/acme/private", "403");
        DiscoverySource s = source(SelectionMode.EXPLICIT, List.of("acme/old", "acme/private"));
        s.getRepositories().setIncludeArchived(false);
        Enumeration en = enumerate(s);
        assertFalse(en.complete());
        assertEquals(Set.of("acme/old"), en.confirmedExclusions());
    }

    /** A lookup answered with another selected repository never changes that one's result. */
    @Test
    void lookupAnsweredWithAnotherRepository(JenkinsRule j) throws Exception {
        routes.put("/repos/acme/a-active", repo("a-active", false, false));
        routes.put("/repos/acme/b-stale", repo("a-active", true, false));
        // inconsistent: full_name says b-other, name says a-active
        routes.put(
                "/repos/acme/b-other",
                repo("a-active", true, false)
                        .replace("\"full_name\":\"acme/a-active\"", "\"full_name\":\"acme/b-other\""));
        DiscoverySource s = source(SelectionMode.EXPLICIT, List.of("acme/a-active", "acme/b-other", "acme/b-stale"));
        s.getRepositories().setIncludeArchived(false);
        Enumeration en = enumerate(s);
        assertEquals(
                Set.of("acme/a-active"), en.repositories().keySet(), en.errors().toString());
        assertEquals(Set.of(), en.excluded());
        assertTrue(
                en.errors().contains("acme/b-stale: GitHub answered the lookup with another repository"),
                en.errors().toString());
        assertTrue(
                en.errors().contains("acme/b-other: GitHub answered the lookup with another repository"),
                en.errors().toString());
        // a source without its organization is refused when saved, the current sources kept
        var config = io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get();
        List<DiscoverySource> before = config.getSources();
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> config.setSources(List.of(new DiscoverySource("gh", "github"))));
        assertTrue(e.getMessage().contains("requires organization"), e.getMessage());
        assertEquals(before, config.getSources());
        // a plain-HTTP URL holding a pasted token, with credentials selected: refused, the token never quoted
        DiscoverySource pasted = source(SelectionMode.ALL, List.of());
        pasted.setUrl("http://x:s3cr3t@ghe.example.com/api/v3");
        pasted.setCredentialsId("token");
        e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> config.setSources(List.of(pasted)));
        assertFalse(e.getMessage().contains("s3cr3t"), e.getMessage());
    }

    /** A listing entry whose full name disagrees with its owner and name: never applied to another repository. */
    @Test
    void inconsistentListingEntryIsRefused(JenkinsRule j) throws Exception {
        routes.put(
                "/orgs/odd/repos",
                "[" + repo("tools", false, false).replace("acme", "odd") + ","
                        + repo("tools", true, false)
                                .replace("acme", "odd")
                                .replace("\"full_name\":\"odd/tools\"", "\"full_name\":\"odd/old\"")
                        + ","
                        // a name that is a number, not a string
                        + repo("123", true, false).replace("acme", "odd").replace("\"name\":\"123\"", "\"name\":123")
                        + ","
                        // a name that is no single repository name ("tools/" normalizes to tools)
                        + repo("tools/", true, false).replace("acme", "odd")
                        + "]");
        routes.put("/orgs/odd", "{\"login\":\"odd\"}");
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        s.setOrganization("odd");
        s.getRepositories().setIncludeArchived(false);
        Enumeration en = enumerate(s);
        assertFalse(en.complete());
        assertEquals(Set.of(), en.excluded(), en.errors().toString());
    }

    /** One repository's bad record is reported for it; the lookups after it still run. */
    @Test
    void badRecordDoesNotStopTheLookups(JenkinsRule j) throws Exception {
        routes.put("/repos/acme/a-noflag", repo("a-noflag", false, false).replace(",\"fork\":false", ""));
        // a truncated body
        routes.put("/repos/acme/a-cut", "{\"id\":1,\"name\":");
        // a body over the client's size limit
        routes.put("/repos/acme/a-huge", "{\"pad\":\"" + "x".repeat(RestClient.MAX_BYTES) + "\"}");
        DiscoverySource s =
                source(SelectionMode.EXPLICIT, List.of("acme/a-cut", "acme/a-huge", "acme/a-noflag", "acme/tools"));
        s.getRepositories().setIncludeForks(false);
        Enumeration en = enumerate(s);
        assertFalse(en.complete());
        assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
        assertTrue(en.errors().get(0).startsWith("acme/a-cut: "), en.errors().toString());
        assertTrue(en.errors().get(1).startsWith("acme/a-huge: "), en.errors().toString());
        assertTrue(en.errors().get(2).startsWith("acme/a-noflag: "), en.errors().toString());
    }

    /** One stalled answer is reported for its repository; the lookups after it still run. */
    @Test
    void stalledLookupDoesNotStopTheLookups(JenkinsRule j) throws Exception {
        routes.put("/repos/acme/a-stalled", "STALL");
        java.time.Duration saved = RestClient.deadline;
        try {
            RestClient.deadline = java.time.Duration.ofSeconds(1);
            Enumeration en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-stalled", "acme/tools")));
            assertFalse(en.complete());
            assertEquals(
                    Set.of("acme/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(
                    en.errors().get(0).startsWith("acme/a-stalled: "),
                    en.errors().toString());
        } finally {
            RestClient.deadline = saved;
        }
    }

    /** One blocked repository is reported; the lookups after it still run. */
    @Test
    void blockedRepositoryDoesNotStopTheLookups(JenkinsRule j) throws Exception {
        routes.put("/repos/acme/a-blocked", "451");
        Enumeration en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-blocked", "acme/tools")));
        assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
        assertFalse(en.complete());
        assertEquals(List.of("acme/a-blocked: unavailable for legal reasons (HTTP 451)"), en.errors());
        // a secondary rate limit (403 without Retry-After): no further request
        routes.put("/repos/acme/a-limited", "403:{\"message\":\"You have exceeded a secondary rate limit.\"}");
        requests.clear();
        en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-limited", "acme/tools")));
        assertFalse(en.complete());
        assertFalse(requests.contains("/repos/acme/tools"), requests.toString());
        // an outage asking to wait (503 with Retry-After): no further request either
        routes.put("/repos/acme/a-down", "503");
        requests.clear();
        en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-down", "acme/tools")));
        assertFalse(en.complete());
        assertFalse(requests.contains("/repos/acme/tools"), requests.toString());
        // a refused token (401) is refused for every lookup: no further request either
        routes.put("/repos/acme/a-expired", "401");
        requests.clear();
        en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-expired", "acme/tools")));
        assertFalse(en.complete());
        assertFalse(requests.contains("/repos/acme/tools"), requests.toString());
        // a repository the token may not read (403), and a missing one: both named, the next still looked up
        routes.put("/repos/acme/b-denied", "403");
        en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-gone", "acme/b-denied", "acme/tools")));
        assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
        assertEquals(
                List.of(
                        "acme/b-denied: not readable with the discovery credentials (HTTP 403)",
                        "acme/a-gone: selected but not found in the source, or not readable with its discovery"
                                + " credentials"),
                en.errors());
        // one repository's server error is its own too, as for the other providers: the next is still looked up
        routes.put("/repos/acme/m-broken", "500");
        en = enumerate(source(SelectionMode.EXPLICIT, List.of("acme/a-blocked", "acme/m-broken", "acme/tools")));
        assertEquals(
                Set.of("acme/tools"), en.repositories().keySet(), en.errors().toString());
        assertEquals(
                List.of(
                        "acme/a-blocked: unavailable for legal reasons (HTTP 451)",
                        "acme/m-broken: GitHub answered the lookup with HTTP 500"),
                en.errors());
    }

    /** A user's own private repositories are only listed through the authenticated user. */
    @Test
    void userScansListTheTokenOwnersRepositories(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "token", null, "alice", "secret"));
        routes.put("/user", "{\"login\":\"alice\",\"id\":7,\"type\":\"User\"}");
        routes.put(
                "/user/repos",
                "[" + repo("private-tools", false, false).replace("acme", "alice") + ","
                        + repo("other", false, false).replace("acme", "bob") + "]");
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        s.setOrganization("alice");
        s.setCredentialsId("token");
        Enumeration en = enumerate(s);
        assertEquals(Set.of("alice/private-tools"), en.repositories().keySet(), en.errors() + " " + requests);
        assertTrue(tokens.contains("Bearer secret"), tokens.toString());
        assertTrue(en.complete(), en.errors().toString());
        assertTrue(queries.stream().anyMatch(q -> q.startsWith("/user/repos?affiliation=owner&")), queries.toString());
        // an account without its login: which listing is complete is unknown, never guessed
        routes.put("/user", "{}");
        en = enumerate(s);
        assertFalse(en.complete());
        assertTrue(
                en.errors().get(0).contains("did not name the discovery account"),
                en.errors().toString());
    }

    @Test
    void credentialsAreNeverSentInClear(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "token", null, "u", "p"));
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        s.setCredentialsId("token");
        s.setUrl("http://github.internal/api/v3");
        Enumeration en = enumerate(s);
        assertFalse(en.complete());
        assertTrue(
                en.errors().get(0).contains("need an https:// server URL"),
                en.errors().toString());
        // the form field says so too
        String problem = DiscoverySource.checkDiscoveryCredentials("github", "token", "http://github.internal/api/v3");
        assertTrue(problem != null && problem.contains("need an https:// server URL"), problem);
        s.setUrl(api);
        s.setCredentialsId("missing");
        en = enumerate(s);
        assertTrue(
                en.errors().get(0).contains("credentials 'missing' not found"),
                en.errors().toString());
        assertTrue(requests.isEmpty(), requests.toString());
    }

    /** An App credential is only accepted when it names the organization: git reads look it up again by ID. */
    @Test
    void appCredentialsMustNameTheirOwner(JenkinsRule j) throws Exception {
        // each case its own credential, configured before any lookup (the plugin caches its copies)
        app("github-com-app", null, "acme");
        app("no-owner", api + "/", null);
        app("acme-app", api + "/", "acme");
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        // an App of github.com: its token is never sent to another server
        s.setCredentialsId("github-com-app");
        Enumeration en = enumerate(s);
        assertTrue(
                en.errors().get(0).contains("belong to https://api.github.com"),
                en.errors().toString());
        assertTrue(requests.isEmpty(), requests.toString());
        s.setCredentialsId("no-owner");
        en = enumerate(s);
        assertTrue(
                en.errors().get(0).contains("must specify their owner (acme)"),
                en.errors().toString());
        s.setCredentialsId("acme-app");
        en = enumerate(s);
        assertFalse(en.complete());
        // accepted: what fails now is the fake key
        assertFalse(
                en.errors().get(0).contains("must specify their owner"),
                en.errors().toString());
        assertFalse(en.errors().get(0).contains("belong to"), en.errors().toString());
    }

    /** An App lists its installation's repositories (wrapped in "repositories"), with its installation token. */
    @Test
    void appListsItsInstallation(JenkinsRule j) throws Exception {
        java.security.KeyPairGenerator gen = java.security.KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + java.util.Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                        .encodeToString(gen.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials app =
                new org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                        "real-app",
                        null,
                        "1",
                        hudson.util.Secret.fromString(pem));
        app.setApiUri(api);
        app.setRepositoryAccessStrategy(
                new org.jenkinsci.plugins.github_branch_source.app_credentials.AccessSpecifiedRepositories(
                        "acme", List.of()));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(app);
        routes.put("/app", "{\"id\":1,\"slug\":\"rjd\",\"name\":\"rjd\"}");
        routes.put(
                "/app/installations",
                "[{\"id\":42,\"account\":{\"login\":\"acme\"},\"permissions\":{\"contents\":\"read\",\"metadata\":\"read\"},\"repository_selection\":\"all\"}]");
        routes.put(
                "/orgs/acme/installation",
                "{\"id\":42,\"account\":{\"login\":\"acme\"},\"permissions\":{\"contents\":\"read\",\"metadata\":\"read\"},\"repository_selection\":\"all\"}");
        routes.put(
                "/app/installations/42",
                "{\"id\":42,\"account\":{\"login\":\"acme\"},\"permissions\":{\"contents\":\"read\",\"metadata\":\"read\"},\"repository_selection\":\"all\"}");
        routes.put(
                "/app/installations/42/access_tokens",
                "{\"token\":\"ghs_installation\",\"expires_at\":\"2099-01-01T00:00:00Z\"}");
        routes.put(
                "/installation/repositories",
                "{\"total_count\":2,\"repositories\":[" + repo("Tools", false, false) + ","
                        + repo("elsewhere", false, false).replace("acme", "other") + "]}");
        DiscoverySource s = source(SelectionMode.ALL, List.of());
        s.setCredentialsId("real-app");
        Enumeration en = enumerate(s);
        assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
        assertTrue(en.complete(), en.errors().toString());
        assertTrue(tokens.contains("Bearer ghs_installation"), tokens + " " + requests);
        // over plain http:// with a Jenkins proxy, the App's own token request would go through it: refused first
        j.jenkins.setProxy(new hudson.ProxyConfiguration("proxy.invalid", 3128));
        try {
            en = enumerate(s);
            assertTrue(
                    en.errors().get(0).contains("need an https:// API URL"),
                    en.errors().toString());
        } finally {
            j.jenkins.setProxy(null);
        }
    }

    private static void app(String id, String apiUri, String owner) {
        org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials app =
                new org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                        id,
                        null,
                        "1",
                        hudson.util.Secret.fromString("not-a-key"));
        app.setApiUri(apiUri);
        if (owner != null) {
            app.setRepositoryAccessStrategy(
                    new org.jenkinsci.plugins.github_branch_source.app_credentials.AccessSpecifiedRepositories(
                            owner, List.of()));
        }
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(app);
    }

    private static String repo(String name, boolean archived, boolean fork) {
        return ("{\"id\":%d,\"name\":\"%s\",\"full_name\":\"acme/%s\",\"owner\":{\"login\":\"acme\",\"id\":1},"
                        + "\"private\":false,\"archived\":%s,\"fork\":%s,\"default_branch\":\"main\"}")
                .formatted(name.hashCode() & 0xffff, name, name, archived, fork);
    }
}
