package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.sun.net.httpserver.HttpServer;
import hudson.model.TaskListener;
import io.jenkins.plugins.gitlabserverconfig.credentials.PersonalAccessTokenImpl;
import io.jenkins.plugins.gitlabserverconfig.servers.GitLabServer;
import io.jenkins.plugins.gitlabserverconfig.servers.GitLabServers;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import io.jenkins.plugins.rjd.config.RepositorySelection;
import io.jenkins.plugins.rjd.config.SelectionMode;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import jenkins.plugins.git.GitSCMSource;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GitLabProviderAdapterTest {
    /** Raw request path -> JSON body; anything else is a 404. */
    private static final Map<String, String> ROUTES = new java.util.HashMap<>(Map.of(
            "/api/v4/groups/acme/projects",
            "[" + project(2, "acme/sub/tools", false) + "," + project(3, "acme/old", true) + "]",
            "/api/v4/projects/acme%2Fsub%2Ftools",
            project(2, "acme/sub/tools", false),
            // a second page, announced only by a Link header, and a third announced only by X-Next-Page
            "/api/v4/groups/acme/projects#2",
            "[" + project(4, "acme/next", false) + "]",
            "/api/v4/groups/acme/projects#3",
            "[" + project(5, "acme/third", false) + "]",
            // a sign-in gateway in front of the API
            "/api/v4/projects/acme%2Flogin",
            "302",
            "/api/v4/projects/acme%2Fmoved",
            "301",
            // a user named like the group: not one of its projects
            "/api/v4/projects/acme%2Fodd",
            project(10, "acme/odd", false).replace(",\"namespace\":{\"kind\":\"group\"}", ""),
            "/api/v4/projects/acme%2Fmine",
            project(9, "acme/mine", false).replace("\"group\"", "\"user\"")));

    static {
        // a custom HTTP clone root on the same server (@URL@: the test server), and a clone URL on another host
        ROUTES.put(
                "/api/v4/projects/acme%2Fcustom",
                project(11, "acme/custom", false)
                        .replace("}}", "},\"http_url_to_repo\":\"@URL@/git/acme/custom.git\"}"));
        ROUTES.put(
                "/api/v4/projects/acme%2Faway",
                project(12, "acme/away", false)
                        .replace("}}", "},\"http_url_to_repo\":\"https://elsewhere.invalid/acme/away.git\"}"));
        // an access gateway's rule for one project
        ROUTES.put("/api/v4/projects/acme%2Fdenied", "403");
        ROUTES.put("/api/v4/projects/acme%2Fblocked", "451");
        // a listing that shifted between pages: the same project twice, archived in between
        ROUTES.put("/api/v4/groups/shift/projects", "[" + project(40, "shift/x", false) + "]");
        ROUTES.put("/api/v4/groups/shift/projects#2", "[" + project(40, "shift/x", true) + "]");
        // archived on the first page, then active with a clone URL that is refused
        ROUTES.put("/api/v4/groups/flip/projects", "[" + project(41, "flip/x", true) + "]");
        // archived on the first page, then without its namespace
        ROUTES.put("/api/v4/groups/nons/projects", "[" + project(42, "nons/x", true) + "]");
        ROUTES.put(
                "/api/v4/groups/nons/projects#2",
                "[" + project(42, "nons/x", false).replace(",\"namespace\":{\"kind\":\"group\"}", "") + "]");
        // a second page that fails
        ROUTES.put("/api/v4/groups/half/projects", "[" + project(43, "half/a", false) + "]");
        ROUTES.put("/api/v4/groups/half/projects#2", "503");
        // active, archived, then active again on the last page
        ROUTES.put("/api/v4/groups/again/projects", "[" + project(44, "again/a", false) + "]");
        ROUTES.put(
                "/api/v4/groups/again/projects#2",
                "[" + project(44, "again/a", true) + "," + project(45, "again/b", false) + "]");
        ROUTES.put("/api/v4/groups/again/projects#3", "[" + project(44, "again/a", false) + "]");
        // archived, then the listing fails
        ROUTES.put("/api/v4/groups/lost/projects", "[" + project(46, "lost/a", true) + "]");
        ROUTES.put("/api/v4/groups/lost/projects#2", "503");
        ROUTES.put("/api/v4/projects/acme%2Flong", "414");
        ROUTES.put("/api/v4/projects/acme%2Fgone410", "410");
        ROUTES.put("/api/v4/projects/acme%2Fa-bad", "400");
        ROUTES.put("/api/v4/projects/acme%2Fa-broken", "500");
        ROUTES.put("/api/v4/projects/acme%2Fa-expired", "401");
        ROUTES.put("/api/v4/projects/acme%2Fa-timeout", "408");
        ROUTES.put("/api/v4/projects/acme%2Fa-cut", "TRUNCATED");
        StringBuilder full = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            full.append(i == 0 ? "" : ",").append(project(100 + i, "bare/p" + i, false));
        }
        ROUTES.put("/api/v4/groups/bare/projects", "[" + full + "]");
        ROUTES.put("/api/v4/groups/bare/projects#2", "[" + project(300, "bare/last", false) + "]");
        ROUTES.put("/api/v4/projects/acme%2Fa-stale", project(50, "acme/b-gone", true));
        ROUTES.put(
                "/api/v4/groups/flip/projects#2",
                "["
                        + project(41, "flip/x", false)
                                .replace("}}", "},\"http_url_to_repo\":\"https://elsewhere.invalid/flip/x.git\"}")
                        + "]");
        // a gateway's page instead of the project, and a group page with a malformed entry
        ROUTES.put("/api/v4/projects/acme%2Fhtml", "<html>maintenance</html>");
        ROUTES.put("/api/v4/groups/mixed/projects", "[42," + project(30, "mixed/ok", false) + "]");
        // a clone URL under the custom root, but for another project
        ROUTES.put(
                "/api/v4/projects/acme%2Fswapped",
                project(51, "acme/swapped", false)
                        .replace("}}", "},\"http_url_to_repo\":\"@URL@/git/acme/other.git\"}"));
        // a malformed record: reported for itself
        ROUTES.put("/api/v4/projects/acme%2Fnopath", "{\"id\":20,\"namespace\":{\"kind\":\"group\"}}");
        // clone URLs carrying a token: never used, never quoted
        ROUTES.put(
                "/api/v4/projects/acme%2Fquery",
                project(13, "acme/query", false)
                        .replace("}}", "},\"http_url_to_repo\":\"@URL@/acme/query.git?private_token=s3cr3t\"}"));
        ROUTES.put(
                "/api/v4/projects/acme%2Fuser",
                project(14, "acme/user", false)
                        .replace("}}", "},\"http_url_to_repo\":\"http://oauth2:s3cr3t@x/acme/user.git\"}"));
    }

    private static String project(int id, String path, boolean archived) {
        return "{\"id\":%d,\"path_with_namespace\":\"%s\",\"archived\":%s,\"namespace\":{\"kind\":\"group\"}}"
                .formatted(id, path, archived);
    }

    private static PersonalAccessTokenImpl token(String id, String secret) {
        PersonalAccessTokenImpl t = new PersonalAccessTokenImpl(CredentialsScope.GLOBAL, id, null);
        t.setToken(secret);
        return t;
    }

    static DiscoverySource source(String url) {
        DiscoverySource s = new DiscoverySource("gl", "gitlab");
        s.setUrl(url);
        s.setGroup("acme");
        return s;
    }

    /** An explicit default port on one side only is the same place: no checkout template needed. */
    @Test
    void cloneUrlWithTheDefaultPortSpelledOut(JenkinsRule j) {
        DiscoverySource s = source("https://gitlab.example:443");
        assertEquals(
                "https://gitlab.example/acme/tools.git",
                GitLabProviderAdapter.cloneUrl(
                        s,
                        "acme/tools",
                        net.sf.json.JSONObject.fromObject(
                                "{\"http_url_to_repo\":\"https://gitlab.example/acme/tools.git\"}")));
    }

    /** A token limited to the server's path but not to its REST root is never sent there. */
    @Test
    void credentialsAreCheckedForTheRestRoot(JenkinsRule j) throws Exception {
        var web = new com.cloudbees.plugins.credentials.domains.Domain(
                "web",
                null,
                List.of(
                        new com.cloudbees.plugins.credentials.domains.HostnameSpecification("gitlab.example.com", null),
                        new com.cloudbees.plugins.credentials.domains.PathSpecification("/gitlab", null, false)));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(web, new java.util.ArrayList<>(List.of(token("web-only", "secret"))));
        String problem = io.jenkins.plugins.rjd.config.DiscoverySource.checkDiscoveryCredentials(
                "gitlab", "web-only", "https://gitlab.example.com/gitlab");
        assertTrue(
                problem != null && problem.contains("not available for https://gitlab.example.com/gitlab/api/v4"),
                problem);
    }

    /** "acme/" and "acme" are the same group; "42/" is still an ID. */
    @Test
    void groupIsNormalized(JenkinsRule j) {
        DiscoverySource s = source(null);
        s.setGroup("42/");
        assertTrue(new GitLabProviderAdapter().validate(s).stream().anyMatch(e -> e.contains("not its ID 42")));
        // refused when saved, the current sources kept
        var config = io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get();
        List<DiscoverySource> before = config.getSources();
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> config.setSources(List.of(s)));
        assertTrue(e.getMessage().contains("not its ID 42"), e.getMessage());
        assertEquals(before, config.getSources());
        // a URL without its scheme: a field error, never an exception
        DiscoverySource relative = source("//gitlab.example.com");
        e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> config.setSources(List.of(relative)));
        assertTrue(e.getMessage().contains("without query or fragment"), e.getMessage());
        // a URL copied with its fragment: refused when saved too
        DiscoverySource fragment = source("https://gitlab.example/#overview");
        e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class, () -> config.setSources(List.of(fragment)));
        assertTrue(e.getMessage().contains("without query or fragment"), e.getMessage());
        assertEquals(before, config.getSources());
        s.setGroup("acme/");
        assertTrue(new GitLabProviderAdapter().inScope(s, "acme/tools"));
    }

    @Test
    void equivalentServerUrlsMatch(JenkinsRule j) {
        assertTrue(ProviderAdapter.sameServer("https://gitlab.example.com", "HTTPS://GitLab.example.com:443/"));
        assertFalse(ProviderAdapter.sameServer("https://gitlab.example.com/gl", "https://gitlab.example.com/GL"));
        assertFalse(ProviderAdapter.sameServer("https://gitlab.example.com", "http://gitlab.example.com"));
    }

    /** Only GitLab's own token credentials are offered and accepted, never a plain username/password. */
    @Test
    void onlyGitLabTokensAreDiscoveryCredentials(JenkinsRule j) throws Exception {
        var matcher = new GitLabProviderAdapter().discoveryCredentials();
        assertTrue(matcher.matches(token("t", "secret")));
        assertFalse(matcher.matches(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                CredentialsScope.GLOBAL, "up", null, "u", "glpat-x")));
        // a URL copied with a fragment would hide every API path appended to it
        DiscoverySource s = source("https://gitlab.com/#overview");
        assertTrue(new GitLabProviderAdapter()
                .validate(s)
                .contains("url must be the GitLab server's URL, without query or fragment (e.g."
                        + " https://gitlab.example.com)"));
    }

    @Test
    void checkoutRemoteAndValidation(JenkinsRule j) {
        GitLabProviderAdapter a = new GitLabProviderAdapter();
        assertEquals("https://gitlab.com/acme/sub/tools.git", a.currentCheckoutRemote(source(null), "acme/sub/tools"));
        // a blank URL is GitLab.com: credential pickers filter by that host
        assertEquals("https://gitlab.com/api/v4", a.apiUrl(null));
        assertEquals("https://gitlab.com", a.defaultCheckoutBase(null));
        DiscoverySource ssh = source("https://gitlab.example.com/");
        ssh.setCheckoutUrlTemplate("git@gitlab.example.com:${repository}.git");
        assertEquals("git@gitlab.example.com:acme/tools.git", a.currentCheckoutRemote(ssh, "acme/tools"));
        // after a group change, projects of the previous group are no longer declared
        assertNull(a.currentCheckoutRemote(source(null), "acme-old/tools"));
        DiscoverySource other = source(null);
        other.setGroup("other");
        assertNull(a.currentCheckoutRemote(other, "acme/tools"));
        DiscoverySource bare = new DiscoverySource("gl", "gitlab");
        bare.setUrl("https://gitlab.example.com");
        assertEquals(
                List.of(
                        "type gitlab requires group",
                        "no GitLab server with URL https://gitlab.example.com is configured"
                                + " (Manage Jenkins > System > GitLab)"),
                a.validate(bare));
    }

    /** Only the source's own token is used, for the listing and for the reads; never the server's. */
    @Test
    void listsGroupProjectsWithTheSourceToken(JenkinsRule j) throws Exception {
        List<String> tokens = new CopyOnWriteArrayList<>();
        List<String> queries = new CopyOnWriteArrayList<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", ex -> {
            tokens.add(String.valueOf(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN")));
            queries.add(String.valueOf(ex.getRequestURI().getRawQuery()));
            String path = ex.getRequestURI().getRawPath();
            String query = String.valueOf(ex.getRequestURI().getRawQuery());
            String page = query.replaceFirst(".*[?&]?page=(\\d+).*", "$1");
            String body = query.contains("page=") && !"1".equals(page)
                    ? ROUTES.getOrDefault(path + "#" + page, "[]")
                    : ROUTES.get(path);
            // a proxy dropping both pagination headers for the "bare" group
            if (query.contains("page=")
                    && !path.contains("/groups/bare/")
                    && ROUTES.containsKey(path + "#" + (Integer.parseInt(page) + 1))) {
                if ("1".equals(page)) {
                    ex.getResponseHeaders().add("Link", "<https://elsewhere.invalid/x?page=9>; rel=\"next\"");
                } else {
                    ex.getResponseHeaders().add("X-Next-Page", String.valueOf(Integer.parseInt(page) + 1));
                }
            }
            if ("TRUNCATED".equals(body)) {
                // a body shorter than announced: the client's read fails
                ex.sendResponseHeaders(200, 1000);
                ex.getResponseBody().write('{');
                ex.close();
                return;
            }
            int status = body == null ? 404 : body.matches("[1-5]\\d\\d") ? Integer.parseInt(body) : 200;
            if (status / 100 == 3) {
                ex.getResponseHeaders().add("Location", "https://sso.invalid/login");
            }
            byte[] bytes = (status != 200 ? "{\"message\":\"no\"}" : body)
                    .replace("@URL@", "http://127.0.0.1:" + http.getAddress().getPort())
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        http.start();
        try {
            String url = "http://127.0.0.1:" + http.getAddress().getPort();
            SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .addAll(List.of(token("server", "server-token"), token("source", "source-token")));
            GitLabServers.get().setServers(List.of(new GitLabServer(url, "local", "server")));
            DiscoverySource s = source(url + "/");
            s.setCredentialsId("source");
            RepositorySelection sel = new RepositorySelection(SelectionMode.ALL, List.of(), List.of());
            sel.setIncludeArchived(false);
            s.setRepositories(sel);
            Enumeration en = new GitLabProviderAdapter()
                    .enumerate(s, RepositoryMatcher.of(s.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools", "acme/next", "acme/third"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(en.complete(), en.errors().toString());
            assertEquals(Set.of("acme/old"), en.excluded(), "archived: seen, then filtered out");
            assertTrue(
                    queries.stream()
                            .allMatch(q -> q.contains("with_shared=false") && q.contains("include_subgroups=true")),
                    queries.toString());
            assertFalse(tokens.isEmpty());
            assertTrue(tokens.stream().allMatch("source-token"::equals), tokens.toString());
            GitSCMSource src = (GitSCMSource) en.repositories().get("acme/sub/tools");
            assertEquals(url + "/acme/sub/tools.git", src.getRemote());
            assertEquals("source", src.getCredentialsId());

            // a domain allowing the REST root but not project lookups: the token is never sent to those
            var rootOnly = new com.cloudbees.plugins.credentials.domains.Domain(
                    "root-only",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/api/v4,/api/v4/groups/**", "/api/v4/projects/**", false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(rootOnly, new java.util.ArrayList<>(List.of(token("root-only", "root-secret"))));
            DiscoverySource scoped = source(url);
            scoped.setCredentialsId("root-only");
            scoped.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/sub/tools"), List.of()));
            tokens.clear();
            en = new GitLabProviderAdapter()
                    .enumerate(scoped, RepositoryMatcher.of(scoped.getRepositories(), true), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("not available for"),
                    en.errors().toString());
            assertTrue(tokens.stream().noneMatch("root-secret"::equals), tokens.toString());
            // the same ID in another domain, for project paths: the token resolved for the request's path is sent
            var projects = new com.cloudbees.plugins.credentials.domains.Domain(
                    "projects",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/api/v4/projects/**", null, false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(projects, new java.util.ArrayList<>(List.of(token("root-only", "project-secret"))));
            tokens.clear();
            en = new GitLabProviderAdapter()
                    .enumerate(scoped, RepositoryMatcher.of(scoped.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(tokens.contains("project-secret"), tokens.toString());
            assertTrue(tokens.stream().noneMatch("root-secret"::equals), tokens.toString());
            // a rate limit on one path's token: later lookups with that token are skipped, another token's still run
            ROUTES.put("/api/v4/projects/acme%2Fa-limited", "429");
            var limited = new com.cloudbees.plugins.credentials.domains.Domain(
                    "limited",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/api/v4/projects/acme%2Fa-limited*,/api/v4/projects/acme/a-limited*", null, false)));
            java.util.Map<
                            com.cloudbees.plugins.credentials.domains.Domain,
                            List<com.cloudbees.plugins.credentials.Credentials>>
                    domains = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                            .getDomainCredentialsMap();
            domains.remove(projects);
            domains.put(limited, new java.util.ArrayList<>(List.of(token("root-only", "limited-secret"))));
            domains.put(projects, new java.util.ArrayList<>(List.of(token("root-only", "project-secret"))));
            scoped.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/a-limited", "acme/a-limited2", "acme/sub/tools"), List.of()));
            tokens.clear();
            en = new GitLabProviderAdapter()
                    .enumerate(scoped, RepositoryMatcher.of(scoped.getRepositories(), true), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(
                    en.errors().get(0).startsWith("acme/a-limited: "),
                    en.errors().toString());
            assertTrue(
                    en.errors().get(1).startsWith("acme/a-limited2: not looked up"),
                    en.errors().toString());
            assertEquals(1, tokens.stream().filter("limited-secret"::equals).count(), tokens.toString());
            domains.remove(limited);
            ROUTES.remove("/api/v4/projects/acme%2Fa-limited");
            scoped.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/sub/tools"), List.of()));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .remove(projects);
            // without its own token the source lists anonymously, even though the server has one
            tokens.clear();
            s.setCredentialsId(null);
            en = new GitLabProviderAdapter()
                    .enumerate(s, RepositoryMatcher.of(s.getRepositories(), true), TaskListener.NULL);
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(tokens.stream().noneMatch("server-token"::equals), tokens.toString());
            assertNull(((GitSCMSource) en.repositories().get("acme/sub/tools")).getCredentialsId());
            // a sign-in redirect is no answer: the listing fails instead of reporting the project as missing
            DiscoverySource gated = source(url);
            gated.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/login"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(en.errors().get(0).contains("HTTP 302"), en.errors().toString());
            // a 301 too, and the next projects are still looked up
            gated.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/moved", "acme/sub/tools"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertTrue(en.errors().get(0).contains("HTTP 301"), en.errors().toString());
            assertFalse(en.complete());
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            // a personal project whose path looks like the group's is not returned
            gated.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/mine"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertTrue(en.complete() && en.repositories().isEmpty(), en.repositories() + " " + en.errors());
            // a custom clone root: read from it, and jobs need a matching checkout template; the other projects
            // are still listed, the listing incomplete
            gated.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/custom", "acme/sub/tools"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("set checkoutUrlTemplate"),
                    en.errors().toString());
            assertFalse(en.complete());
            assertEquals(Set.of("acme/sub/tools"), en.repositories().keySet());
            // a clone URL holding a token is refused without being quoted, with or without a template
            gated.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/query", "acme/user"), List.of()));
            for (String template : java.util.Arrays.asList(null, "git@gitlab.example.com:${repository}.git")) {
                gated.setCheckoutUrlTemplate(template);
                en = new GitLabProviderAdapter()
                        .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
                assertEquals(2, en.errors().size(), en.errors().toString());
                assertTrue(
                        en.errors().get(0).contains("unusable clone URL for acme/query"),
                        en.errors().toString());
                assertFalse(
                        en.errors().toString().contains("s3cr3t"), en.errors().toString());
                assertTrue(en.repositories().isEmpty());
            }
            gated.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/custom"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    url + "/git/acme/custom.git",
                    ((GitSCMSource) en.repositories().get("acme/custom")).getRemote(),
                    en.errors().toString());
            // with a template too, a clone URL naming another project is refused
            gated.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/swapped"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertTrue(en.repositories().isEmpty(), en.repositories().toString());
            assertTrue(
                    en.errors().get(0).contains("names another project"),
                    en.errors().toString());
            gated.setCheckoutUrlTemplate(null);
            // a clone URL on another host never receives the token
            gated.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/away"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("from another host"),
                    en.errors().toString());
            // a project whose namespace kind is unknown fails the listing instead of vanishing from it
            gated.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/odd"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(gated, RepositoryMatcher.of(gated.getRepositories(), true), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("belongs to a group"),
                    en.errors().toString());
            // exact targets are looked up one by one, without listing the group
            queries.clear();
            DiscoverySource exact = source(url);
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/sub/tools", "acme/gone"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(queries.stream().noneMatch(q -> q.contains("include_subgroups")), queries.toString());
            // a project without its path is reported, the next one still looked up
            exact.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/nopath", "acme/sub/tools"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("without its path"), en.errors().toString());
            // an unreadable answer for one project: reported, the next one still looked up
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/html", "acme/sub/tools"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertFalse(en.complete());
            assertEquals(List.of("acme/html: GitLab did not answer with a project"), en.errors());
            // one forbidden project: reported, the next ones still looked up, and the missing one named
            exact.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT,
                    List.of(
                            "acme/a-bad",
                            "acme/a-broken",
                            "acme/a-expired",
                            "acme/a-timeout",
                            "acme/blocked",
                            "acme/denied",
                            "acme/gone",
                            "acme/gone410",
                            "acme/long",
                            "acme/mine",
                            "acme/sub/tools"),
                    List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertFalse(en.complete());
            assertEquals(
                    List.of(
                            "acme/a-bad: GitLab answered the lookup with HTTP 400",
                            "acme/a-broken: GitLab answered the lookup with HTTP 500",
                            "acme/a-expired: not readable with the discovery credentials (HTTP 401)",
                            "acme/a-timeout: GitLab answered the lookup with HTTP 408",
                            "acme/blocked: unavailable for legal reasons (HTTP 451)",
                            "acme/denied: not readable with the discovery credentials (HTTP 403)",
                            "acme/gone410: GitLab answered the lookup with HTTP 410",
                            "acme/long: the lookup URL is too long for the server (HTTP 414)",
                            "acme/gone: selected but not found in the source, or not readable with its discovery"
                                    + " credentials",
                            "acme/mine: selected but not found in the source, or not readable with its discovery"
                                    + " credentials"),
                    en.errors());
            // the latest answer wins: archived on the second page, never both listed and excluded
            DiscoverySource shift = source(url);
            shift.setGroup("shift");
            shift.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(shift, RepositoryMatcher.of(shift.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of("shift/x"), en.excluded());
            // the group in another spelling than its full path ("Bare"): its projects are out of scope, so the
            // listing fails, never complete and empty (which would make every job of the group an orphan)
            DiscoverySource spelled = source(url);
            spelled.setGroup("Bare");
            ROUTES.put("/api/v4/groups/Bare/projects", "[" + project(301, "bare/p", false) + "]");
            en = new GitLabProviderAdapter()
                    .enumerate(spelled, RepositoryMatcher.of(spelled.getRepositories(), true), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().toString().contains("group must be the group's full path"),
                    en.errors().toString());
            // a full first page without pagination headers: the next page is still read
            DiscoverySource bare = source(url);
            bare.setGroup("bare");
            queries.clear();
            en = new GitLabProviderAdapter()
                    .enumerate(bare, RepositoryMatcher.of(bare.getRepositories(), true), TaskListener.NULL);
            assertEquals(101, en.repositories().size(), en.errors().toString());
            assertTrue(en.repositories().containsKey("bare/last"));
            // archived projects included: the compact records are enough
            assertTrue(queries.stream().anyMatch(q -> q.contains("simple=true")), queries.toString());
            // a targeted scan decides the same: active on page one, archived on page two
            shift.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("shift/x"), List.of()));
            shift.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(shift, RepositoryMatcher.of(shift.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of("shift/x"), en.excluded());
            // a lookup answered with another selected project: never changes that one's result
            DiscoverySource pair = source(url);
            pair.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/a-stale", "acme/b-gone"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(pair, RepositoryMatcher.of(pair.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.excluded());
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(
                    List.of(
                            "acme/a-stale: GitLab answered the lookup with another project",
                            "acme/b-gone: selected but not found in the source, or not readable with its discovery"
                                    + " credentials"),
                    en.errors());
            // refused on the second page: neither listed nor excluded (an exclusion would act on its jobs)
            DiscoverySource flip = source(url);
            flip.setGroup("flip");
            flip.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(flip, RepositoryMatcher.of(flip.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            assertTrue(
                    en.errors().get(0).contains("from another host"),
                    en.errors().toString());
            // the same as an exact target: the archived answer of page one is not the last word
            flip.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("flip/x"), List.of()));
            flip.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(flip, RepositoryMatcher.of(flip.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.excluded(), en.errors().toString());
            assertTrue(
                    en.errors().get(0).contains("from another host"),
                    en.errors().toString());
            flip.setRepositories(new RepositorySelection());
            flip.getRepositories().setIncludeArchived(false);
            flip.setGroup("nons");
            en = new GitLabProviderAdapter()
                    .enumerate(flip, RepositoryMatcher.of(flip.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.repositories().keySet(), en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            // an exact target archived on a later page is read to the last page: active again there
            DiscoverySource again = source(url);
            again.setGroup("again");
            again.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("again/a", "again/b"), List.of()));
            again.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(again, RepositoryMatcher.of(again.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("again/a", "again/b"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertEquals(Set.of(), en.excluded());
            // archived, then the listing fails: not a confirmed exclusion
            again.setGroup("lost");
            again.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("lost/a"), List.of()));
            again.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(again, RepositoryMatcher.of(again.getRepositories(), true), TaskListener.NULL);
            assertEquals(Set.of(), en.excluded(), en.errors().toString());
            assertEquals(
                    1,
                    en.errors().stream().filter(e -> e.startsWith("lost/a:")).count(),
                    en.errors().toString());
            assertTrue(
                    en.errors().contains("lost/a: archived state not confirmed, the group listing failed"),
                    en.errors().toString());
            // a failed page: the targets not yet seen are named next to the failure
            DiscoverySource half = source(url);
            half.setGroup("half");
            half.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("half/a", "half/b"), List.of()));
            half.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(half, RepositoryMatcher.of(half.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("half/a"), en.repositories().keySet(), en.errors().toString());
            assertTrue(en.errors().toString().contains("HTTP 503"), en.errors().toString());
            assertTrue(
                    en.errors().contains("half/b: not seen in the group listing, which had errors"),
                    en.errors().toString());
            // a body cut short for one project: reported for it, the next one still looked up
            exact.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/a-cut", "acme/sub/tools"), List.of()));
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(
                    en.errors().get(0).startsWith("acme/a-cut: "), en.errors().toString());
            DiscoverySource mixed = source(url);
            mixed.setGroup("mixed");
            en = new GitLabProviderAdapter()
                    .enumerate(mixed, RepositoryMatcher.of(mixed.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("mixed/ok"), en.repositories().keySet(), en.errors().toString());
            assertFalse(en.complete());
            // targets searched in that listing: the one never seen is named
            mixed.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("mixed/ok", "mixed/gone"), List.of()));
            mixed.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(mixed, RepositoryMatcher.of(mixed.getRepositories(), true), TaskListener.NULL);
            assertTrue(
                    en.errors().contains("mixed/gone: not seen in the group listing, which had errors"),
                    en.errors().toString());
            // anonymous project details have no "archived": without archived projects, the group is listed
            queries.clear();
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/sub/tools", "acme/old"), List.of()));
            exact.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertEquals(Set.of("acme/old"), en.excluded());
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(queries.stream().anyMatch(q -> q.contains("include_subgroups")), queries.toString());
            // once a listing is needed, it is read to the last page: a targeted scan decides as a full one would
            assertTrue(queries.stream().anyMatch(q -> q.contains("page=2")), queries.toString());
            queries.clear();
            exact.setRepositories(
                    new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/sub/tools"), List.of()));
            exact.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertEquals(
                    Set.of("acme/sub/tools"),
                    en.repositories().keySet(),
                    en.errors().toString());
            assertTrue(queries.stream().anyMatch(q -> q.contains("page=2")), queries.toString());
            // nothing left to look for (excluded): no request at all, and a complete, empty result
            queries.clear();
            exact.setRepositories(new RepositorySelection(
                    SelectionMode.EXPLICIT, List.of("acme/sub/tools"), List.of("acme/sub/tools")));
            exact.getRepositories().setIncludeArchived(false);
            en = new GitLabProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), true), TaskListener.NULL);
            assertTrue(en.complete() && en.repositories().isEmpty(), en.repositories() + " " + en.errors());
            assertTrue(queries.isEmpty(), queries.toString());
            // a group ID lists, but builds would later be refused as outside the group: refused up front
            DiscoverySource byId = source(url);
            byId.setGroup("42");
            en = new GitLabProviderAdapter().enumerate(byId, RepositoryMatcher.of(sel, true), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("full path (e.g. acme/platform), not its ID 42"),
                    en.errors().toString());
            // never over plain HTTP
            GitLabServers.get().setServers(List.of(new GitLabServer("http://gitlab.internal", "remote", "server")));
            DiscoverySource plain = source("http://gitlab.internal");
            plain.setCredentialsId("source");
            en = new GitLabProviderAdapter().enumerate(plain, RepositoryMatcher.of(sel, true), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("need an https:// server URL"),
                    en.errors().toString());
        } finally {
            http.stop(0);
        }
    }
}
