package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.jenkins.plugins.bitbucket.endpoints.BitbucketEndpointConfiguration;
import com.cloudbees.jenkins.plugins.bitbucket.impl.endpoint.BitbucketServerEndpoint;
import com.sun.net.httpserver.HttpServer;
import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class BitbucketProviderAdapterTest {
    static DiscoverySource source(String url) {
        DiscoverySource s = new DiscoverySource("bb", "bitbucket");
        s.setUrl(url);
        s.setOrganization("ACME");
        return s;
    }

    @Test
    void cloudWorkspaceUuidIsRefused(JenkinsRule j) {
        DiscoverySource s = source(null);
        s.setOrganization("{7f2c0d8e-0000-0000-0000-000000000000}");
        assertTrue(new BitbucketProviderAdapter()
                .validate(s)
                .contains(
                        "organization must be the Cloud workspace's slug (as in bitbucket.org/<slug>), not its UUID"));
    }

    @Test
    void checkoutRemoteAndValidation(JenkinsRule j) throws Exception {
        BitbucketProviderAdapter a = new BitbucketProviderAdapter();
        assertEquals("https://bitbucket.org/ACME/tools.git", a.currentCheckoutRemote(source(null), "ACME/tools"));
        assertEquals(
                "https://bitbucket.example.com/scm/ACME/tools.git",
                a.currentCheckoutRemote(source("https://bitbucket.example.com/"), "ACME/tools"));
        assertEquals(List.of(), a.validate(source(null)), "Bitbucket Cloud is configured by default");
        // the same ID as an SSH key for other paths of the host, listed first: the username/password is still found
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        new com.cloudbees.plugins.credentials.domains.Domain(
                                "other-paths",
                                null,
                                List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                        "/other/**", null, false))),
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "dup",
                                        "git",
                                        new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey
                                                .DirectEntryPrivateKeySource("key"),
                                        null,
                                        null))));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        new com.cloudbees.plugins.credentials.domains.Domain(
                                "project-paths",
                                null,
                                List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                        "/rest/api/1.0/projects/ACME/**,/scm/acme/**", null, false))),
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "dup",
                                        null,
                                        "jenkins",
                                        "pw"))));
        org.junit.jupiter.api.Assertions.assertNull(
                io.jenkins.plugins.rjd.config.DiscoverySource.checkDiscoveryCredentials(
                        "bitbucket", "dup", "https://bitbucket.example.com"));
        // Data Center: only credentials available on the selected server's host are offered
        var other = new com.cloudbees.plugins.credentials.domains.Domain(
                "other",
                null,
                List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification("bb-b.example", null)));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        other,
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "bb-b-only",
                                        null,
                                        "u",
                                        "p"))));
        DiscoverySource.DescriptorImpl picker = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        try (var ignored = hudson.security.ACL.as2(hudson.security.ACL.SYSTEM2)) {
            assertTrue(picker.doFillCredentialsIdItems("bitbucket", "https://bb-a.example", null).stream()
                    .noneMatch(o -> o.value.equals("bb-b-only")));
            assertTrue(picker.doFillCredentialsIdItems("bitbucket", "https://bb-b.example", null).stream()
                    .anyMatch(o -> o.value.equals("bb-b-only")));
        }
        // Cloud: no credential is offered, and one set anyway is refused when saved
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        assertEquals(
                List.of(""),
                d.doFillCredentialsIdItems("bitbucket", "", null).stream()
                        .map(o -> o.value)
                        .toList());
        DiscoverySource withCreds = source(null);
        withCreds.setCredentialsId("anything");
        IllegalArgumentException refused = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get()
                        .setSources(List.of(withCreds)));
        assertTrue(refused.getMessage().contains("public repositories only"), refused.getMessage());
        // a plain-HTTP URL holding a password, with credentials: refused, the password never quoted
        DiscoverySource pasted = source("http://jenkins:s3cr3t@bitbucket.example.com");
        pasted.setCredentialsId("anything");
        IllegalArgumentException leak = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get()
                        .setSources(List.of(pasted)));
        assertFalse(leak.getMessage().contains("s3cr3t"), leak.getMessage());
        assertFalse(
                a.validate(pasted).toString().contains("s3cr3t"),
                a.validate(pasted).toString());
        // a URL without its scheme: a field error, never an exception
        assertTrue(a.validate(source("//bitbucket.example.com")).stream()
                .anyMatch(e -> e.contains("without query or fragment")));
        // the repository path is appended to the URL: a fragment would swallow it
        assertTrue(a.validate(source("https://bitbucket.org#overview")).stream()
                .anyMatch(e -> e.contains("without query or fragment")));
        // a blank URL checks out from bitbucket.org: credential pickers filter by that host
        assertEquals("https://bitbucket.org", a.defaultCheckoutBase(null));
        assertEquals(
                List.of("no Bitbucket endpoint with this URL is configured"
                        + " (Manage Jenkins > System > Bitbucket Endpoints)"),
                a.validate(source("https://bitbucket.example.com")));
    }

    @Test
    void listsProjectRepositories(JenkinsRule j) throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        Map<String, String> routes = new java.util.concurrent.ConcurrentHashMap<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", ex -> {
            String path = ex.getRequestURI().getRawPath();
            requests.add(path + "?" + ex.getRequestURI().getRawQuery());
            String query = ex.getRequestURI().getRawQuery();
            // one exact request (path and query) per response: a wrong page size or cursor finds nothing
            String body = routes.get(path + (query == null ? "" : "?" + query));
            String expected = "Basic "
                    + java.util.Base64.getEncoder().encodeToString("jenkins:dc-token".getBytes(StandardCharsets.UTF_8));
            if (path.contains("/PRIVATE/")
                    && !expected.equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                body = "401";
            }
            int status = body == null ? 404 : body.matches("\\d{3}") ? Integer.parseInt(body) : 200;
            byte[] bytes =
                    (status != 200 ? "{\"errors\":[{\"message\":\"no\"}]}" : body).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.getResponseHeaders().add("Set-Cookie", "BITBUCKETSESSIONID=cookie-secret");
            ex.sendResponseHeaders(status, bytes.length);
            ex.getResponseBody().write(bytes);
            ex.close();
        });
        http.start();
        try {
            String url = "http://127.0.0.1:" + http.getAddress().getPort();
            routes.put("/rest/api/1.0/projects/ACME/repos?limit=100&start=0", page(repo("tools")));
            routes.put("/rest/api/1.0/projects/ACME/repos/tools", repo("tools"));
            // Data Center's answer for one repository the account may not read
            routes.put("/rest/api/1.0/projects/ACME/repos/a401", "401");
            routes.put("/rest/api/1.0/projects/ACME/repos/a403", "403");
            routes.put("/rest/api/1.0/projects/ACME/repos/long", "414");
            routes.put("/rest/api/1.0/projects/ACME/repos/a302", "302");
            // an old name answering with the current repository, which is also selected
            routes.put("/rest/api/1.0/projects/ACME/repos/renamed", repo("tools"));
            // an old name answering with a selected repository whose own lookup is refused
            routes.put("/rest/api/1.0/projects/ACME/repos/renamed2", repo("a403"));
            routes.put("/rest/api/1.0/projects/ACME/repos/a500", "500");
            // a slug that is not a string, after a valid repository
            routes.put(
                    "/rest/api/1.0/projects/BOOL/repos?limit=100&start=0",
                    page(
                            repo("ok").replace("\"key\":\"ACME\"", "\"key\":\"BOOL\""),
                            repo("x")
                                    .replace("\"key\":\"ACME\"", "\"key\":\"BOOL\"")
                                    .replace("\"slug\":\"x\"", "\"slug\":false")));
            // a slug that is no single path segment
            routes.put(
                    "/rest/api/1.0/projects/SLUG/repos?limit=100&start=0",
                    page(
                            repo("ok").replace("\"key\":\"ACME\"", "\"key\":\"SLUG\""),
                            repo("../other/tools").replace("\"key\":\"ACME\"", "\"key\":\"SLUG\"")));
            routes.put(
                    "/rest/api/1.0/projects/ACME/repos/old",
                    repo("old").replace("\"archived\":false", "\"archived\":true"));
            routes.put("/rest/api/1.0/projects/EMPTY/repos?limit=100&start=0", page());
            // two pages: the second starts where the first said, not at a computed page number
            routes.put(
                    "/rest/api/1.0/projects/PAGED/repos?limit=100&start=0",
                    page(repo("first").replace("\"key\":\"ACME\"", "\"key\":\"PAGED\""))
                            .replace("\"isLastPage\":true", "\"isLastPage\":false,\"nextPageStart\":37"));
            routes.put(
                    "/rest/api/1.0/projects/PAGED/repos?limit=100&start=37",
                    page(repo("second").replace("\"key\":\"ACME\"", "\"key\":\"PAGED\"")));
            // a private project: only listed with the expected credentials
            routes.put(
                    "/rest/api/1.0/projects/PRIVATE/repos?limit=100&start=0",
                    page(repo("secret").replace("\"key\":\"ACME\"", "\"key\":\"PRIVATE\"")));
            routes.put(
                    "/rest/api/1.0/projects/CUT/repos?limit=100&start=0",
                    page(repo("a")).replace("\"isLastPage\":true", "\"isLastPage\":false"));
            routes.put(
                    "/rest/api/1.0/projects/NOLAST/repos?limit=100&start=0",
                    page(repo("a")).replace("\"isLastPage\":true,", ""));
            routes.put("/rest/api/1.0/projects/DENIED/repos?limit=100&start=0", "403");
            // an older server without the archived flag: the filter cannot be applied
            routes.put(
                    "/rest/api/1.0/projects/NOFLAG/repos?limit=100&start=0",
                    page(
                            repo("skipme")
                                    .replace("\"key\":\"ACME\"", "\"key\":\"NOFLAG\"")
                                    .replace(",\"archived\":false", ""),
                            repo("b").replace("\"key\":\"ACME\"", "\"key\":\"NOFLAG\"")));
            routes.put(
                    "/rest/api/1.0/projects/LOOP/repos?limit=100&start=0",
                    page(repo("a")).replace("\"isLastPage\":true", "\"isLastPage\":false,\"nextPageStart\":0"));
            // moved to another project: the old name answers with the new owner
            routes.put(
                    "/rest/api/1.0/projects/ACME/repos/moved",
                    repo("moved").replace("\"key\":\"ACME\"", "\"key\":\"OTHER\""));
            // one call: adding endpoints one by one needs a newer commons-lang3 than this test classpath has
            BitbucketEndpointConfiguration.get()
                    .setEndpoints(List.of(
                            new com.cloudbees.jenkins.plugins.bitbucket.impl.endpoint.BitbucketCloudEndpoint(),
                            new BitbucketServerEndpoint("local", url),
                            new BitbucketServerEndpoint("plain", "http://bitbucket.internal"),
                            new BitbucketServerEndpoint("team", "https://bitbucket.example.com/team/ci")));
            // an encoded "/" is another path to a reverse proxy: never the configured endpoint
            assertTrue(new BitbucketProviderAdapter()
                    .validate(source("https://bitbucket.example.com/team%2Fci")).stream()
                            .anyMatch(e -> e.startsWith("no Bitbucket endpoint")));
            assertTrue(new BitbucketProviderAdapter()
                    .validate(source("https://bitbucket.example.com/team/ci/")).stream()
                            .noneMatch(e -> e.startsWith("no Bitbucket endpoint")));
            DiscoverySource s = source(url);
            Enumeration en = new BitbucketProviderAdapter()
                    .enumerate(s, RepositoryMatcher.of(s.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.complete(), en.errors().toString());
            jenkins.plugins.git.GitSCMSource src =
                    (jenkins.plugins.git.GitSCMSource) en.repositories().get("acme/tools");
            // read from the same remote as the job's default checkout
            assertEquals(url + "/scm/acme/tools.git", src.getRemote());
            assertEquals(new BitbucketProviderAdapter().currentCheckoutRemote(s, "acme/tools"), src.getRemote());

            // exact targets are looked up one by one, without listing the project
            requests.clear();
            DiscoverySource exact = source(url);
            exact.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                    io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT,
                    List.of(
                            "ACME/a401",
                            "ACME/a302",
                            "ACME/a403",
                            "ACME/tools",
                            "ACME/.",
                            "ACME/gone",
                            "ACME/long",
                            "ACME/old",
                            "ACME/moved",
                            "ACME/a500",
                            "ACME/renamed",
                            "ACME/renamed2"),
                    List.of()));
            en = new BitbucketProviderAdapter()
                    .enumerate(exact, RepositoryMatcher.of(exact.getRepositories(), false), TaskListener.NULL);
            assertEquals(Set.of("acme/tools"), en.repositories().keySet(), en.errors() + " " + requests);
            // one unreadable repository (401) is reported and the next ones are still looked up
            assertFalse(en.complete());
            // the others not returned are named here: an incomplete listing gets no later check
            String notReturned =
                    ": selected but not found in the source, or not readable with its discovery credentials";
            assertEquals(
                    List.of(
                            "acme/a302: Bitbucket redirected the lookup (HTTP 302)",
                            "acme/a401: not readable with the discovery credentials (HTTP 401)",
                            "acme/a403: not readable with the discovery credentials (HTTP 403)",
                            "acme/a500: Bitbucket answered the lookup with HTTP 500",
                            "acme/long: the lookup URL is too long for the server (HTTP 414)",
                            "acme/." + notReturned,
                            "acme/gone" + notReturned,
                            "acme/moved" + notReturned,
                            "acme/old" + notReturned,
                            "acme/renamed" + notReturned,
                            "acme/renamed2" + notReturned),
                    en.errors());
            assertTrue(requests.stream().noneMatch(r -> r.contains("/repos?")), requests.toString());
            // Data Center lists without archived repositories: a direct lookup leaves them out too
            assertTrue(requests.stream().anyMatch(r -> r.contains("/repos/old")), requests.toString());
            // as in the full listing, which never shows it: never a confirmed exclusion (no orphan deletion)
            assertEquals(Set.of(), en.excluded());
            // a name under another owner is a configuration error, never looked up
            exact.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                    io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT, List.of("OTHER/tools"), List.of()));
            assertEquals(
                    List.of("repositories.includes: 'other/tools' is not under the source's owner or group"),
                    new BitbucketProviderAdapter().validate(exact));

            // an unknown Data Center project lists as empty: reported, not a green scan
            DiscoverySource nope = source(url);
            nope.setOrganization("NOPE");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(en.errors().get(0).contains("HTTP 404"), en.errors().toString());
            // the next page from where the server said it starts
            nope.setOrganization("PAGED");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertEquals(
                    Set.of("paged/first", "paged/second"), en.repositories().keySet(), en.errors() + " " + requests);
            assertTrue(en.complete(), en.errors().toString());
            // the stored credentials authenticate the listing
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getCredentials()
                    .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                            "dc",
                            null,
                            "jenkins",
                            "dc-token"));
            nope.setOrganization("PRIVATE");
            nope.setCredentialsId("dc");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            nope.setCredentialsId(null);
            // listed with them (reads are checked later, at scan time)
            assertTrue(
                    en.errors().isEmpty() && en.repositories().containsKey("private/secret"),
                    en.repositories() + " " + en.errors());
            // a domain allowing the REST root but not this project's listing: the password is never sent there
            var root = new com.cloudbees.plugins.credentials.domains.Domain(
                    "root",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/rest/api/1.0", null, false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            root,
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "root-only",
                                            null,
                                            "jenkins",
                                            "dc-token"))));
            nope.setCredentialsId("root-only");
            requests.clear();
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            nope.setCredentialsId(null);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("not available for"),
                    en.errors().toString());
            assertTrue(requests.isEmpty(), requests.toString());
            // a credential limited to one project's REST and Git paths: that project is listed with it, another
            // never receives it
            var acme = new com.cloudbees.plugins.credentials.domains.Domain(
                    "acme",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/rest/api/1.0/projects/ACME/**,/scm/acme/**", null, false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            acme,
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "acme-only",
                                            null,
                                            "jenkins",
                                            "dc-token"))));
            nope.setCredentialsId("acme-only");
            nope.setOrganization("ACME");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertTrue(en.complete(), en.errors().toString());
            assertTrue(
                    en.repositories().containsKey("acme/tools"),
                    en.repositories().toString());
            nope.setOrganization("PRIVATE");
            requests.clear();
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(requests.isEmpty(), requests.toString());
            nope.setCredentialsId(null);
            // a credential for the project's REST paths and one repository's Git path: that one is listed, the
            // others refused, and the listing goes on
            var oneRepo = new com.cloudbees.plugins.credentials.domains.Domain(
                    "one-repo",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/rest/api/1.0/projects/PAGED/**,/scm/paged/second.git", null, false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            oneRepo,
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "one-repo",
                                            null,
                                            "jenkins",
                                            "dc-token"))));
            nope.setCredentialsId("one-repo");
            nope.setOrganization("PAGED");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            nope.setCredentialsId(null);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("paged/second"),
                    en.repositories().keySet(),
                    en.errors().toString());
            // a credential for the project's REST paths only: the Git read would look it up in vain (an anonymous
            // read), so the repository is refused
            var restOnly = new com.cloudbees.plugins.credentials.domains.Domain(
                    "rest-only",
                    null,
                    List.of(new com.cloudbees.plugins.credentials.domains.PathSpecification(
                            "/rest/api/1.0/projects/ACME/**", null, false)));
            com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            restOnly,
                            new java.util.ArrayList<>(
                                    List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                            com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                            "rest-only",
                                            null,
                                            "jenkins",
                                            "dc-token"))));
            nope.setCredentialsId("rest-only");
            nope.setOrganization("ACME");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            nope.setCredentialsId(null);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().toString().contains("not available for its Git clone URL"),
                    en.errors().toString());
            // a readable empty project is a complete, empty listing
            nope.setOrganization("EMPTY");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertTrue(en.complete() && en.repositories().isEmpty(), en.errors().toString());
            // a refused listing reports its status, never the response's headers
            nope.setOrganization("DENIED");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertTrue(en.errors().get(0).contains("HTTP 403"), en.errors().toString());
            assertFalse(
                    en.errors().toString().contains("cookie-secret"),
                    en.errors().toString());
            // a listing that does not advance is bounded
            nope.setOrganization("LOOP");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("does not advance"), en.errors().toString());
            // "not the last page" without where the next one starts is no complete listing either
            nope.setOrganization("CUT");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("does not advance"), en.errors().toString());
            // without "isLastPage" at all: a truncated answer is never taken for the last page
            nope.setOrganization("NOLAST");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).contains("has no isLastPage"),
                    en.errors().toString());
            nope.setOrganization("SLUG");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("slug/ok"), en.repositories().keySet(), en.errors().toString());
            assertTrue(
                    en.errors().get(0).contains("invalid repository slug"),
                    en.errors().toString());
            nope.setOrganization("BOOL");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertEquals(
                    Set.of("bool/ok"), en.repositories().keySet(), en.errors().toString());
            nope.setOrganization("NOFLAG");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertFalse(en.complete());
            assertTrue(en.errors().get(0).contains("is archived"), en.errors().toString());
            // the bad record is reported for itself: the next one is still read
            assertEquals(
                    Set.of("noflag/b"), en.repositories().keySet(), en.errors().toString());
            // excluded by the selection: its missing flag does not matter, the next repository is listed
            nope.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                    io.jenkins.plugins.rjd.config.SelectionMode.ANT, List.of("**"), List.of("NOFLAG/skipme")));
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            assertTrue(en.complete(), en.errors().toString());
            assertEquals(1, en.repositories().size(), en.repositories().toString());
            nope.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection());

            // Bitbucket Cloud: the second page from the opaque "next" query; another workspace's repository left out
            String saved = BitbucketProviderAdapter.cloudApi;
            BitbucketProviderAdapter.cloudApi = url + "/2.0";
            try {
                routes.put(
                        "/2.0/repositories/ACME?pagelen=100&fields=next,values.slug,values.full_name",
                        "{\"values\":[{\"slug\":\"a\",\"full_name\":\"acme/a\"},"
                                + "{\"slug\":\"x\",\"full_name\":\"other/x\"}],"
                                + "\"next\":\"" + url + "/2.0/repositories/ACME?pagelen=100&after=c2\"}");
                routes.put(
                        "/2.0/repositories/ACME?pagelen=100&after=c2",
                        "{\"values\":[{\"slug\":\"b\",\"full_name\":\"acme/b\"}]}");
                DiscoverySource cloud = source(null);
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertEquals(Set.of("acme/a", "acme/b"), en.repositories().keySet(), en.errors() + " " + requests);
                assertTrue(en.complete(), en.errors().toString());
                assertEquals(
                        "https://bitbucket.org/acme/a.git",
                        ((jenkins.plugins.git.GitSCMSource) en.repositories().get("acme/a")).getRemote());
                // one Cloud target: looked up directly
                routes.put("/2.0/repositories/ACME/a", "{\"slug\":\"a\",\"full_name\":\"acme/a\"}");
                requests.clear();
                cloud.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                        io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT, List.of("ACME/a"), List.of()));
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertEquals(Set.of("acme/a"), en.repositories().keySet(), en.errors() + " " + requests);
                assertEquals(List.of("/2.0/repositories/ACME/a?null"), requests);
                // more targets: asked for by slug in one request, never by paging through the workspace
                routes.put(
                        "/2.0/repositories/FIRST?pagelen=100&fields=next,values.slug,values.full_name&q="
                                + RestClient.encode(
                                        "slug IN (\"a\", \"b\", \"c\", \"d\", \"e\", \"f\", \"g\", \"h\", \"i\", \"j\", \"k\")"),
                        "{\"values\":[{\"slug\":\"a\",\"full_name\":\"first/a\"},{\"slug\":\"b\",\"full_name\":\"first/b\"},{\"slug\":\"c\",\"full_name\":\"first/c\"},{\"slug\":\"d\",\"full_name\":\"first/d\"},{\"slug\":\"e\",\"full_name\":\"first/e\"},{\"slug\":\"f\",\"full_name\":\"first/f\"},{\"slug\":\"g\",\"full_name\":\"first/g\"},{\"slug\":\"h\",\"full_name\":\"first/h\"},{\"slug\":\"i\",\"full_name\":\"first/i\"},{\"slug\":\"j\",\"full_name\":\"first/j\"}]}");
                cloud.setOrganization("FIRST");
                cloud.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                        io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT,
                        List.of(
                                "FIRST/a", "FIRST/b", "FIRST/c", "FIRST/d", "FIRST/e", "FIRST/f", "FIRST/g", "FIRST/h",
                                "FIRST/i", "FIRST/j", "FIRST/k"),
                        List.of()));
                requests.clear();
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                // first/k is missing: a complete answer, which the scan reports as not returned
                assertEquals(
                        Set.of(
                                "first/a", "first/b", "first/c", "first/d", "first/e", "first/f", "first/g", "first/h",
                                "first/i", "first/j"),
                        en.repositories().keySet(),
                        en.errors() + " " + requests);
                assertTrue(en.complete(), en.errors().toString());
                assertEquals(1, requests.size(), requests.toString());
                // a single overlong name is never asked for either: no request at all
                cloud.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                        io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT,
                        List.of("FIRST/" + "y".repeat(63)),
                        List.of()));
                requests.clear();
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertTrue(requests.isEmpty(), requests.toString());
                assertTrue(en.repositories().isEmpty());
                // an overlong name (Cloud slugs have at most 62 characters) is never asked for: the others are
                String overlong = "x".repeat(63);
                routes.put(
                        "/2.0/repositories/FIRST?pagelen=100&fields=next,values.slug,values.full_name&q="
                                + RestClient.encode("slug IN (\"a\", \"b\")"),
                        "{\"values\":[{\"slug\":\"a\",\"full_name\":\"first/a\"},"
                                + "{\"slug\":\"b\",\"full_name\":\"first/b\"}]}");
                cloud.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                        io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT,
                        List.of("FIRST/a", "FIRST/b", "FIRST/" + overlong),
                        List.of()));
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertEquals(Set.of("first/a", "first/b"), en.repositories().keySet(), en.errors() + " " + requests);
                assertTrue(en.complete(), en.errors().toString());
                // a batch answered, the next one failing: only the first batch's missing name is known missing
                List<String> many = new java.util.ArrayList<>();
                StringBuilder values = new StringBuilder();
                StringBuilder slugs = new StringBuilder();
                for (int i = 0; i <= BitbucketProviderAdapter.CLOUD_SLUG_BATCH; i++) {
                    String n = "t%02d".formatted(i);
                    many.add("FIRST/" + n);
                    if (i < BitbucketProviderAdapter.CLOUD_SLUG_BATCH) {
                        slugs.append(slugs.length() == 0 ? "" : ", ")
                                .append('"')
                                .append(n)
                                .append('"');
                    }
                    if (i < BitbucketProviderAdapter.CLOUD_SLUG_BATCH - 1) {
                        values.append(values.length() == 0 ? "" : ",")
                                .append("{\"slug\":\"%s\",\"full_name\":\"first/%s\"}".formatted(n, n));
                    }
                }
                routes.put(
                        "/2.0/repositories/FIRST?pagelen=100&fields=next,values.slug,values.full_name&q="
                                + RestClient.encode("slug IN (" + slugs + ")"),
                        "{\"values\":[" + values + "]}");
                cloud.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                        io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT, many, List.of()));
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertFalse(en.complete());
                String missing = "first/t%02d: selected but not found in the source, or not readable with its"
                        .formatted(BitbucketProviderAdapter.CLOUD_SLUG_BATCH - 1);
                assertTrue(
                        en.errors().stream().anyMatch(e -> e.startsWith(missing)),
                        en.errors().toString());
                assertTrue(
                        en.errors().stream().noneMatch(e -> e.startsWith("first/t50:")),
                        en.errors().toString());
                cloud.setOrganization("ACME");
                cloud.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection());
                // a continuation on another host is never followed: the listing is incomplete
                // (another server: it must receive nothing)
                java.util.concurrent.atomic.AtomicInteger foreign = new java.util.concurrent.atomic.AtomicInteger();
                HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                other.createContext("/", ex -> {
                    foreign.incrementAndGet();
                    ex.sendResponseHeaders(404, -1);
                    ex.close();
                });
                other.start();
                try {
                    routes.put(
                            "/2.0/repositories/FOREIGN?pagelen=100&fields=next,values.slug,values.full_name",
                            "{\"values\":[{\"slug\":\"a\",\"full_name\":\"foreign/a\"}],\"next\":\"http://127.0.0.1:"
                                    + other.getAddress().getPort() + "/2.0/repositories/FOREIGN?after=x\"}");
                    cloud.setOrganization("FOREIGN");
                    en = new BitbucketProviderAdapter()
                            .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                    assertFalse(en.complete());
                    assertTrue(
                            en.errors().get(0).contains("continues elsewhere"),
                            en.errors().toString());
                    assertEquals(0, foreign.get());
                } finally {
                    other.stop(0);
                }
                // a continuation that comes back to an earlier page is no complete listing either
                routes.put(
                        "/2.0/repositories/CYCLE?pagelen=100&fields=next,values.slug,values.full_name",
                        "{\"values\":[],\"next\":\"" + url + "/2.0/repositories/CYCLE?after=b\"}");
                routes.put(
                        "/2.0/repositories/CYCLE?after=b",
                        "{\"values\":[],\"next\":\"" + url
                                + "/2.0/repositories/CYCLE?pagelen=100&fields=next,values.slug,values.full_name\"}");
                cloud.setOrganization("CYCLE");
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertFalse(en.complete());
                assertTrue(
                        en.errors().get(0).contains("does not advance"),
                        en.errors().toString());
                // a repository without its workspace fails the listing; the earlier ones are kept
                routes.put(
                        "/2.0/repositories/BAD?pagelen=100&fields=next,values.slug,values.full_name",
                        "{\"values\":[{\"slug\":\"a\",\"full_name\":\"bad/a\"},"
                                + "{\"slug\":\"t\",\"full_name\":\"t\"}]}");
                // a name that is not a string (its text would hold a "/"): never taken for another workspace's
                routes.put(
                        "/2.0/repositories/OBJ?pagelen=100&fields=next,values.slug,values.full_name",
                        "{\"values\":[{\"slug\":\"a\",\"full_name\":\"obj/a\"},"
                                + "{\"slug\":\"tools\",\"full_name\":{\"path\":\"x/tools\"}}]}");
                cloud.setOrganization("BAD");
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertFalse(en.complete());
                assertEquals(
                        Set.of("bad/a"), en.repositories().keySet(), en.errors().toString());
                cloud.setOrganization("OBJ");
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertFalse(en.complete());
                assertEquals(
                        Set.of("obj/a"), en.repositories().keySet(), en.errors().toString());
                // a row naming one repository in full_name and another in slug
                routes.put(
                        "/2.0/repositories/TWO?pagelen=100&fields=next,values.slug,values.full_name",
                        "{\"values\":[{\"slug\":\"a\",\"full_name\":\"two/a\"},"
                                + "{\"slug\":\"release\",\"full_name\":\"two/tools\"}]}");
                cloud.setOrganization("TWO");
                en = new BitbucketProviderAdapter()
                        .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
                assertFalse(en.complete());
                assertEquals(
                        Set.of("two/a"), en.repositories().keySet(), en.errors().toString());
            } finally {
                BitbucketProviderAdapter.cloudApi = saved;
            }

            // a GitHub App selected by mistake is refused without ever being asked for a token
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
            nope.setOrganization("ACME");
            nope.setCredentialsId("gh-app");
            en = new BitbucketProviderAdapter()
                    .enumerate(nope, RepositoryMatcher.of(nope.getRepositories(), false), TaskListener.NULL);
            nope.setCredentialsId(null);
            assertTrue(
                    en.errors().get(0).contains("credentials 'gh-app' are a GitHub App, which Bitbucket"),
                    en.errors().toString());

            // the selected credentials are required, and never sent in clear
            s.setCredentialsId("missing");
            en = new BitbucketProviderAdapter()
                    .enumerate(s, RepositoryMatcher.of(s.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("credentials 'missing' not found"),
                    en.errors().toString());
            DiscoverySource plain = source("http://bitbucket.internal");
            plain.setCredentialsId("dc");
            en = new BitbucketProviderAdapter()
                    .enumerate(plain, RepositoryMatcher.of(plain.getRepositories(), false), TaskListener.NULL);
            assertTrue(
                    en.errors().get(0).contains("need an https:// server URL"),
                    en.errors().toString());

            // Cloud discovery never takes credentials: refused before any lookup (this ID does not even exist)
            DiscoverySource cloud = source(null);
            cloud.setCredentialsId("no-such-credential");
            en = new BitbucketProviderAdapter()
                    .enumerate(cloud, RepositoryMatcher.of(cloud.getRepositories(), false), TaskListener.NULL);
            // the same refusal on the form field and in the scan, never a "not found" first
            String refused = io.jenkins.plugins.rjd.config.DiscoverySource.checkDiscoveryCredentials(
                    "bitbucket", "no-such-credential", null);
            assertTrue(refused.contains("public repositories only"), refused);
            assertEquals(List.of(refused), en.errors());
        } finally {
            http.stop(0);
        }
    }

    private static String page(String... values) {
        return "{\"size\":" + values.length + ",\"limit\":25,\"isLastPage\":true,\"start\":0,\"values\":["
                + String.join(",", values) + "]}";
    }

    /** Only what discovery reads: the clone URL is built from the configured endpoint, never taken from here. */
    private static String repo(String slug) {
        return "{\"slug\":\"%s\",\"name\":\"%s\",\"archived\":false,\"project\":{\"key\":\"ACME\"}}"
                .formatted(slug, slug);
    }
}
