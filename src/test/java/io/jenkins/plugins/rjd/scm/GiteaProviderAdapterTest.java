package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.jenkinsci.plugin.gitea.servers.GiteaServer;
import org.jenkinsci.plugin.gitea.servers.GiteaServers;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GiteaProviderAdapterTest {
    /** Only what discovery reads: the clone URL is built from the configured server, never taken from here. */
    private static String repo(String name, boolean archived) {
        return "{\"full_name\":\"acme/%s\",\"archived\":%s,\"fork\":false}".formatted(name, archived);
    }

    static DiscoverySource source(String url) {
        DiscoverySource s = new DiscoverySource("gt", "gitea");
        s.setUrl(url);
        s.setOrganization("acme");
        s.setCredentialsId("gitea");
        return s;
    }

    @Test
    void checkoutRemoteAndValidation(JenkinsRule j) {
        GiteaProviderAdapter a = new GiteaProviderAdapter();
        assertEquals(
                "https://gitea.example.com/acme/tools.git",
                a.currentCheckoutRemote(source("https://gitea.example.com/"), "acme/tools"));
        assertTrue(a.validate(source("https://gitea.example.com"))
                .contains("no Gitea server with this URL is configured (Manage Jenkins > System > Gitea Servers)"));
        DiscoverySource bare = new DiscoverySource("gt", "gitea");
        assertEquals(List.of("type gitea requires organization", "type gitea requires url"), a.validate(bare));
        // refused when saved too, the current sources kept
        var config = io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get();
        List<DiscoverySource> before = config.getSources();
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> config.setSources(List.of(bare)));
        assertTrue(e.getMessage().contains("requires organization"), e.getMessage());
        assertEquals(before, config.getSources());
        // an owner is one path segment
        DiscoverySource slash = source("https://gitea.example.com");
        slash.setOrganization("acme/");
        assertTrue(a.validate(slash).stream().anyMatch(m -> m.contains("without \"/\"")));
        // an encoded "/" is another path to a reverse proxy: never the registered server
        org.jenkinsci.plugin.gitea.servers.GiteaServers.get()
                .addServer(new org.jenkinsci.plugin.gitea.servers.GiteaServer(
                        "team", "https://gitea.example.com/team/blue", false, null));
        assertTrue(a.validate(source("https://gitea.example.com/team%2Fblue")).stream()
                .anyMatch(m -> m.startsWith("no Gitea server")));
        assertTrue(a.validate(source("https://gitea.example.com/team/blue/")).stream()
                .noneMatch(m -> m.startsWith("no Gitea server")));
    }

    @Test
    void listsOrganizationRepositories(JenkinsRule j) throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        Map<String, String> routes = new HashMap<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", ex -> {
            String path = ex.getRequestURI().getRawPath();
            requests.add(path + "?" + ex.getRequestURI().getRawQuery());
            // a private organization: every page needs the test credentials
            String expected = "Basic "
                    + java.util.Base64.getEncoder()
                            .encodeToString("jenkins:token-for-tests".getBytes(StandardCharsets.UTF_8));
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            // a public organization: served only to anonymous requests
            if (path.startsWith("/api/v1/orgs/public/") ? auth != null : !expected.equals(auth)) {
                ex.sendResponseHeaders(401, -1);
                ex.close();
                return;
            }
            String query = String.valueOf(ex.getRequestURI().getRawQuery());
            String page = query.replaceFirst(".*page=(\\d+).*", "$1");
            // pages are keyed "path#n" (page 1: "path"); a next link while a later page exists
            String body = query.contains("page=") && !"1".equals(page)
                    ? routes.getOrDefault(path + "#" + page, "[]")
                    : routes.get(path);
            // (a proxy drops the header for the "bare" organization)
            if (query.contains("page=")
                    && !path.contains("/orgs/bare/")
                    && routes.containsKey(path + "#" + (Integer.parseInt(page) + 1))) {
                // a proxied server may advertise another address: it must never be followed
                ex.getResponseHeaders().add("Link", "<http://gitea.invalid" + path + "?page=9>; rel=\"next\"");
            }
            if ("TRUNCATED".equals(body)) {
                // a body shorter than announced: the client's read fails
                ex.sendResponseHeaders(200, 1000);
                ex.getResponseBody().write('{');
                ex.close();
                return;
            }
            // "403" or "403:<body>": an error status, with Gitea's own message when given
            int status =
                    body == null ? 404 : body.matches("\\d{3}(:.*)?") ? Integer.parseInt(body.substring(0, 3)) : 200;
            String text = status == 200
                    ? body
                    : body != null && body.length() > 4 ? body.substring(4) : "{\"message\":\"no\"}";
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        http.start();
        try {
            String url = "http://127.0.0.1:" + http.getAddress().getPort();
            routes.put("/api/v1/orgs/acme/repos", "[" + repo("Tools", false) + "," + repo("old", true) + "]");
            // page 2 only holds repositories hidden from this account: empty, yet more follow
            routes.put("/api/v1/user", "{\"login\":\"jenkins\"}");
            routes.put("/api/v1/orgs/acme/repos#2", "[]");
            routes.put(
                    "/api/v1/orgs/acme/repos#3",
                    "[" + repo("second", false) + "," + repo("copy", false).replace("\"fork\":false", "\"fork\":true")
                            + "]");
            routes.put("/api/v1/repos/acme/tools", repo("Tools", false));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                            "gitea",
                            null,
                            "jenkins",
                            "token-for-tests"));
            GiteaServers.get().addServer(new GiteaServer("local", url, false, null));
            DiscoverySource s = source(url);
            RepositorySelection sel = new RepositorySelection(SelectionMode.ALL, List.of(), List.of());
            sel.setIncludeArchived(false);
            sel.setIncludeForks(false);
            s.setRepositories(sel);
            // the registered adapter, as scans look it up: lost access never means deleted
            ProviderAdapter registered = ProviderAdapter.forType("gitea");
            assertTrue(registered instanceof GiteaProviderAdapter);
            assertFalse(registered.listingIsAuthoritative());
            Enumeration en =
                    registered.enumerate(s, RepositoryMatcher.of(s.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools", "acme/second"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.complete(), en.errors().toString());
            assertEquals(Set.of("acme/old", "acme/copy"), en.excluded(), "archived or fork: seen, then filtered out");
            // no next-page link (dropped on the way) and pages shorter than asked for: the next is still read
            routes.put("/api/v1/orgs/bare/repos", "[" + repo("one", false).replace("acme", "bare") + "]");
            routes.put("/api/v1/orgs/bare/repos#2", "[" + repo("two", false).replace("acme", "bare") + "]");
            DiscoverySource bare = source(url);
            bare.setOrganization("bare");
            Enumeration unlinked =
                    registered.enumerate(bare, RepositoryMatcher.of(bare.getRepositories(), false), TaskListener.NULL);
            assertEquals(
                    Set.of("bare/one", "bare/two"),
                    unlinked.repositories().keySet(),
                    unlinked.errors() + " " + requests);
            assertTrue(unlinked.complete(), unlinked.errors().toString());
            // read with the git plugin over the clone URL, with the discovery credentials
            jenkins.plugins.git.GitSCMSource src =
                    (jenkins.plugins.git.GitSCMSource) en.repositories().get("acme/tools");
            assertEquals(url + "/acme/tools.git", src.getRemote());
            assertEquals(new GiteaProviderAdapter().currentCheckoutRemote(s, "acme/tools"), src.getRemote());
            assertEquals("gitea", src.getCredentialsId());

            // exact targets are looked up one by one, without listing the organization; a token without the
            // user scope (403 on /user) still works
            routes.put(
                    "/api/v1/user",
                    "403:{\"message\":\"token does not have at least one of required scope(s): [read:user]\"}");
            requests.clear();
            DiscoverySource exact = source(url);
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/tools", "acme/gone"), List.of()));
            en = new GiteaProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(requests.stream().noneMatch(r -> r.contains("/orgs/")), requests.toString());
            // Gitea 1.24's wording of the same refusal
            routes.put(
                    "/api/v1/user",
                    "403:{\"message\":\"token does not have at least one of required scope(s), required=[read:user],"
                            + " token scope=read:repository\"}");
            en = new GiteaProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.complete(), en.errors().toString());
            // a missing, then a forbidden repository: both named, the next one still looked up
            routes.put("/api/v1/repos/acme/b-private", "403");
            exact.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/a-gone", "acme/b-private", "acme/tools"), List.of()));
            en = new GiteaProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertFalse(en.complete());
            assertEquals(
                    List.of(
                            "acme/b-private: not readable with the discovery credentials (HTTP 403)",
                            "acme/a-gone: selected but not found in the source, or not readable with its discovery"
                                    + " credentials"),
                    en.errors());
            // a credential whose domain excludes one repository's API path: never sent there, the others still read
            var scoped = new com.cloudbees.plugins.credentials.domains.Domain(
                    "scoped",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/api/v1/**,/acme/**", "/api/v1/repos/acme/a-private", false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            scoped,
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "scoped",
                                            null,
                                            "jenkins",
                                            "token-for-tests"))));
            DiscoverySource limited = source(url);
            limited.setCredentialsId("scoped");
            limited.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/a-private", "acme/tools"), List.of()));
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(limited, RepositoryMatcher.of(limited.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.errors().get(0).startsWith("acme/a-private: the discovery credentials are not available"));
            assertTrue(
                    requests.stream().noneMatch(r -> r.startsWith("/api/v1/repos/acme/a-private")),
                    requests.toString());
            // credentials for the API only: the Git read would find none (an anonymous read), so nothing is listed
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            new com.cloudbees.plugins.credentials.domains.Domain(
                                    "api-only",
                                    null,
                                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                            "/api/v1/**", null, false))),
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "api-only",
                                            null,
                                            "jenkins",
                                            "token-for-tests"))));
            DiscoverySource apiOnly = source(url);
            apiOnly.setCredentialsId("api-only");
            en = new GiteaProviderAdapter()
                    .enumerate(apiOnly, RepositoryMatcher.of(apiOnly.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(en.repositories().isEmpty(), en.repositories().toString());
            assertTrue(
                    en.errors().toString().contains("for the Git clone URL of"),
                    en.errors().toString());
            // the same ID resolving to another password on the listing path: never sent unverified
            for (String[] d :
                    new String[][] {{"login", "/api/v1/user", "token-for-tests"}, {"list", "/api/v1/orgs/**", "other"}
                    }) {
                com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                        .getDomainCredentialsMap()
                        .put(
                                new com.cloudbees.plugins.credentials.domains.Domain(
                                        d[0],
                                        null,
                                        List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                                d[1], null, false))),
                                new java.util.ArrayList<>(List.of(
                                        new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                                "split",
                                                null,
                                                "jenkins",
                                                d[2]))));
            }
            DiscoverySource split = source(url);
            split.setCredentialsId("split");
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(split, RepositoryMatcher.of(split.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().toString().contains("not the ones verified at /user"),
                    en.errors().toString());
            assertTrue(requests.stream().noneMatch(r -> r.startsWith("/api/v1/orgs/")), requests.toString());
            // credentials limited to the login and a user's paths: the organization probe is skipped, the user listed
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            new com.cloudbees.plugins.credentials.domains.Domain(
                                    "user-paths",
                                    null,
                                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                            "/api/v1/user,/api/v1/users/**,/alice/**", null, false))),
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "user-paths",
                                            null,
                                            "jenkins",
                                            "token-for-tests"))));
            routes.put("/api/v1/user", "{\"login\":\"jenkins\"}");
            routes.put(
                    "/api/v1/users/alice/repos",
                    "[" + repo("private-tools", false).replace("acme", "alice") + "]");
            DiscoverySource personal = source(url);
            personal.setOrganization("alice");
            personal.setCredentialsId("user-paths");
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(personal, RepositoryMatcher.of(personal.getRepositories(), false), TaskListener.NULL);
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(en.repositories().containsKey("alice/private-tools"), en.repositories() + " " + en.errors());
            assertTrue(requests.stream().noneMatch(r -> r.startsWith("/api/v1/orgs/")), requests.toString());
            // one repository the server fails to answer, one whose URL is too long: reported, the next one still
            // looked up
            routes.put("/api/v1/repos/acme/a-broken", "500");
            routes.put("/api/v1/repos/acme/a-long", "414");
            routes.put("/api/v1/repos/acme/a-cut", "TRUNCATED");
            routes.put("/api/v1/repos/acme/a-legal", "451");
            exact.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT,
                    List.of("acme/a-broken", "acme/a-cut", "acme/a-legal", "acme/a-long", "acme/tools"),
                    List.of()));
            en = new GiteaProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.errors().contains("acme/a-long: the lookup URL is too long for the server (HTTP 414)"));
            // a renamed repository (or a gateway's redirect) is reported, the next one still looked up
            routes.put("/api/v1/repos/acme/a-moved", "301");
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/a-moved", "acme/tools"), List.of()));
            en = new GiteaProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertEquals(List.of("acme/a-moved: Gitea redirected the lookup (HTTP 301)"), en.errors());
            // any other refusal of the organization route is reported, never taken for "not an organization"
            routes.put("/api/v1/orgs/deny/repos", "403");
            routes.put("/api/v1/users/deny/repos", "[]");
            DiscoverySource deny = source(url);
            deny.setOrganization("deny");
            en = new GiteaProviderAdapter()
                    .enumerate(deny, RepositoryMatcher.of(deny.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(en.errors().get(0).contains("HTTP 403"), en.errors().toString());
            // a listing that shifted: the same repository on two pages, archived in between
            routes.put("/api/v1/orgs/shift/repos", "[" + repo("x", false).replace("acme", "shift") + "]");
            routes.put("/api/v1/orgs/shift/repos#2", "[" + repo("x", true).replace("acme", "shift") + "]");
            DiscoverySource shift = source(url);
            shift.setOrganization("shift");
            shift.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(shift, RepositoryMatcher.of(shift.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of("shift/x"), en.excluded());
            // a malformed name on a later page ("tools " would normalize to tools): never taken for the real one
            routes.put("/api/v1/orgs/space/repos", "[" + repo("tools", false).replace("acme", "space") + "]");
            routes.put("/api/v1/orgs/space/repos#2", "[" + repo("tools ", true).replace("acme", "space") + "]");
            DiscoverySource space = source(url);
            space.setOrganization("space");
            space.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(space, RepositoryMatcher.of(space.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("space/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            // archived on page one, then without a usable flag: the stale exclusion is dropped, never acted on
            routes.put("/api/v1/orgs/stale/repos", "[" + repo("x", true).replace("acme", "stale") + "]");
            routes.put("/api/v1/orgs/stale/repos#2", "[{\"full_name\":\"stale/x\",\"fork\":false}]");
            DiscoverySource stale = source(url);
            stale.setOrganization("stale");
            stale.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(stale, RepositoryMatcher.of(stale.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            // a record without its archived flag: reported for it, the next repository still looked up
            routes.put("/api/v1/repos/acme/a-noflag", "{\"full_name\":\"acme/a-noflag\",\"fork\":false}");
            DiscoverySource noflag = source(url);
            noflag.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/a-noflag", "acme/tools"), List.of()));
            noflag.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(noflag, RepositoryMatcher.of(noflag.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("acme/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(
                    en.errors().get(0).startsWith("acme/a-noflag: "),
                    en.errors().toString());
            // archived, then a bad record and the same repository active again on the next page: the bad record is
            // reported for itself, the correction is still read
            routes.put("/api/v1/orgs/fix/repos", "[" + repo("tools", true).replace("acme", "fix") + "]");
            routes.put(
                    "/api/v1/orgs/fix/repos#2",
                    "[{\"full_name\":\"fix/odd\",\"fork\":false},"
                            + repo("tools", false).replace("acme", "fix") + "]");
            DiscoverySource fix = source(url);
            fix.setOrganization("fix");
            fix.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(fix, RepositoryMatcher.of(fix.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("fix/tools"), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            // the error names the repository to repair
            assertTrue(en.errors().toString().contains("fix/odd"), en.errors().toString());
            // an entry that is no object, then a valid repository: reported, and the repository still listed
            routes.put(
                    "/api/v1/orgs/str/repos",
                    "[\"oops\"," + repo("tools", false).replace("acme", "str") + "]");
            DiscoverySource str = source(url);
            str.setOrganization("str");
            en = new GiteaProviderAdapter()
                    .enumerate(str, RepositoryMatcher.of(str.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("str/tools"), en.repositories().keySet(), en.errors().toString());
            // a lookup answered with another selected repository: never changes that one's result
            routes.put("/api/v1/repos/acme/a-stale", repo("b-gone", true));
            DiscoverySource pair = source(url);
            pair.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/a-stale", "acme/b-gone"), List.of()));
            pair.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(pair, RepositoryMatcher.of(pair.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of(), en.excluded());
            assertEquals(
                    List.of(
                            "acme/a-stale: Gitea answered the lookup with another repository",
                            "acme/b-gone: selected but not found in the source, or not readable with its discovery"
                                    + " credentials"),
                    en.errors());
            // a public organization, without credentials: no login check, no credentials sent
            routes.put("/api/v1/orgs/public/repos", "[" + repo("tools", false).replace("acme", "public") + "]");
            DiscoverySource anonymous = source(url);
            anonymous.setOrganization("public");
            anonymous.setCredentialsId(null);
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(anonymous, RepositoryMatcher.of(anonymous.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("public/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(requests.stream().noneMatch(r -> r.startsWith("/api/v1/user?")), requests.toString());
            // a token without read:repository: the same refusal for every repository, reported once
            routes.put(
                    "/api/v1/repos/acme/a-scope",
                    "403:{\"message\":\"token does not have at least one of required scope(s): [read:repository]\"}");
            requests.clear();
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/a-scope", "acme/tools"), List.of()));
            en = new GiteaProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("read:repository"), en.errors().toString());
            assertTrue(requests.stream().noneMatch(r -> r.startsWith("/api/v1/repos/acme/tools")), requests.toString());
            // "owner/" is malformed, not another owner's: the listing is incomplete; bob's repository is ignored
            routes.put("/api/v1/orgs/odd/repos", "[{\"full_name\":\"odd/\",\"archived\":false,\"fork\":false}]");
            routes.put("/api/v1/orgs/fine/repos", "[" + repo("tools", false).replace("acme", "bob") + "]");
            DiscoverySource odd = source(url);
            odd.setOrganization("odd");
            en = new GiteaProviderAdapter()
                    .enumerate(odd, RepositoryMatcher.of(odd.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("without its owner/name"),
                    en.errors().toString());
            odd.setOrganization("fine");
            en = new GiteaProviderAdapter()
                    .enumerate(odd, RepositoryMatcher.of(odd.getRepositories(), false), TaskListener.NULL);
            assertTrue(en.complete() && en.repositories().isEmpty(), en.repositories() + " " + en.errors());

            // listing a user needs read:user too: a token without read:organization gets 403 on the organization
            // route, and the user's repositories are still listed
            routes.put("/api/v1/user", "{\"login\":\"jenkins\"}");
            routes.put(
                    "/api/v1/orgs/alice/repos",
                    "403:{\"message\":\"token does not have at least one of required scope(s): [read:organization]\"}");
            routes.put(
                    "/api/v1/users/alice/repos",
                    "[" + repo("private-tools", false).replace("acme", "alice") + ","
                            // another owner's archived repository: never marks this owner's job as excluded
                            + repo("private-tools", true).replace("acme", "bob") + "]");
            DiscoverySource alice = source(url);
            alice.setOrganization("alice");
            // archived repositories left out: bob's archived one must still not count as an exclusion
            alice.getRepositories().setIncludeArchived(false);
            en = new GiteaProviderAdapter()
                    .enumerate(alice, RepositoryMatcher.of(alice.getRepositories(), false), TaskListener.NULL);
            assertEquals(
                    Set.of("alice/private-tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            assertTrue(en.complete(), en.errors().toString());

            // a later page refused: incomplete, the first page kept, and never taken for "not an organization"
            routes.put(
                    "/api/v1/orgs/half/repos",
                    "[" + repo("first", false).replace("acme", "half") + ","
                            + repo("gone", true).replace("acme", "half") + "]");
            routes.put("/api/v1/orgs/half/repos#2", "403");
            routes.put("/api/v1/users/half/repos", "[]");
            DiscoverySource half = source(url);
            half.setOrganization("half");
            half.getRepositories().setIncludeArchived(false);
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(half, RepositoryMatcher.of(half.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("half/first"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(requests.stream().noneMatch(r -> r.startsWith("/api/v1/users/")), requests.toString());
            // seen archived before the failure: still a confirmed exclusion
            assertEquals(Set.of("half/gone"), en.excluded());
            // a GitHub App's password is a token for GitHub: never offered to Gitea, refused before any request
            org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials app =
                    new org.jenkinsci.plugins.github_branch_source.GitHubAppCredentials(
                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                            "gh-app",
                            null,
                            "1",
                            hudson.util.Secret.fromString("not-a-key"));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .add(app);
            DiscoverySource withApp = source(url);
            withApp.setCredentialsId("gh-app");
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(withApp, RepositoryMatcher.of(withApp.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("Gitea discovery cannot use"),
                    en.errors().toString());
            assertTrue(requests.isEmpty(), requests.toString());

            // a gateway's HTML page mentioning a scope does not confirm the login either
            routes.put("/api/v1/user", "403:<html>missing required scope read:user</html>");
            en = new GiteaProviderAdapter()
                    .enumerate(alice, RepositoryMatcher.of(alice.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("did not confirm the login"),
                    en.errors().toString());
            // nor a login that is not a name
            routes.put("/api/v1/user", "{\"login\":false}");
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(alice, RepositoryMatcher.of(alice.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("did not confirm the login"),
                    en.errors().toString());
            assertTrue(requests.stream().allMatch(r -> r.startsWith("/api/v1/user?")), requests.toString());
            // nor a gateway's JSON in other words
            routes.put("/api/v1/user", "403:{\"message\":\"Missing required scope: read:user\"}");
            requests.clear();
            en = new GiteaProviderAdapter()
                    .enumerate(alice, RepositoryMatcher.of(alice.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("did not confirm the login"),
                    en.errors().toString());
            assertTrue(requests.stream().allMatch(r -> r.startsWith("/api/v1/user?")), requests.toString());
            // a generic 403 (e.g. from a proxy) does not confirm the login
            routes.put("/api/v1/user", "403:{\"message\":\"Forbidden\"}");
            en = new GiteaProviderAdapter()
                    .enumerate(alice, RepositoryMatcher.of(alice.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("did not confirm the login"),
                    en.errors().toString());
            routes.put("/api/v1/user", "{\"login\":\"jenkins\"}");
            // a rejected login fails the listing instead of falling back to an anonymous one
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                            "revoked",
                            null,
                            "jenkins",
                            "revoked-token"));
            DiscoverySource revoked = source(url);
            revoked.setCredentialsId("revoked");
            en = new GiteaProviderAdapter()
                    .enumerate(revoked, RepositoryMatcher.of(revoked.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(en.errors().get(0).contains("were rejected"), en.errors().toString());

            // never sent in clear
            GiteaServers.get().addServer(new GiteaServer("plain", "http://gitea.internal", false, null));
            DiscoverySource plain = source("http://gitea.internal");
            en = new GiteaProviderAdapter()
                    .enumerate(plain, RepositoryMatcher.of(plain.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("need an https:// server URL"),
                    en.errors().toString());
        } finally {
            http.stop(0);
        }
    }
}
