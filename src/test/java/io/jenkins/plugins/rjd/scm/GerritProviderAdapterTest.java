package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.config.DiscoverySource;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GerritProviderAdapterTest {
    static DiscoverySource source(String url, String credentialsId) {
        DiscoverySource s = new DiscoverySource("g", "gerrit");
        s.setUrl(url);
        s.setCredentialsId(credentialsId);
        return s;
    }

    @Test
    void checkoutTemplateAcceptsTheJcascEscape() {
        assertEquals(
                "ssh://jenkins@gerrit.example.com:29418/run-tools",
                ProviderAdapter.expand("ssh://jenkins@gerrit.example.com:29418/^${repository}", "run-tools"));
        assertEquals(
                "ssh://jenkins@gerrit.example.com:29418/group/p",
                ProviderAdapter.expand("ssh://jenkins@gerrit.example.com:29418/${repository}", "group/p"));
    }

    /** Manifests are read with Git at the server URL: with credentials, never over plain HTTP (loopback too). */
    @Test
    void credentialsNeedHttps(JenkinsRule j) {
        assertTrue(new GerritProviderAdapter()
                .validate(source("http://127.0.0.1:8080", "http")).stream()
                        .anyMatch(e -> e.contains("url must be https://")));
        // refused when saved too, the current sources kept
        var config = io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get();
        java.util.List<DiscoverySource> before = config.getSources();
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> config.setSources(java.util.List.of(source("http://127.0.0.1:8080", "http"))));
        assertTrue(e.getMessage().contains("url must be https://"), e.getMessage());
        org.junit.jupiter.api.Assertions.assertEquals(before, config.getSources());
    }

    @Test
    void authenticatedRemoteUsesTheAPrefix(JenkinsRule j) {
        for (String url : new String[] {
            "https://gerrit.example.com", "https://gerrit.example.com/", "https://gerrit.example.com/a/"
        }) {
            assertEquals(
                    "https://gerrit.example.com/a/run-tools",
                    GerritProviderAdapter.source(source(url, "http"), "run-tools")
                            .getRemote(),
                    url);
        }
        assertEquals(
                "https://example.com/gerrit/a/group/project",
                GerritProviderAdapter.source(source("https://example.com/gerrit", "http"), "group/project")
                        .getRemote());
        assertEquals(
                "https://gerrit.example.com/run-tools",
                GerritProviderAdapter.source(source("https://gerrit.example.com", null), "run-tools")
                        .getRemote(),
                "anonymous without credentials");
    }

    /** Projects are listed from the server's own path, not from the host's root. */
    @Test
    void listingKeepsTheServerPathPrefix(JenkinsRule j) throws Exception {
        com.sun.net.httpserver.HttpServer http =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.List<String> wrong = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.List<String> listed = new java.util.concurrent.CopyOnWriteArrayList<>();
        http.createContext("/", ex -> {
            wrong.add(ex.getRequestURI().toString());
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        http.createContext("/gerrit/", ex -> {
            String path = ex.getRequestURI().getPath();
            byte[] body = (path.contains("/projects")
                            ? ")]}'\n{\"run-tools\":{\"id\":\"run-tools\",\"state\":\"ACTIVE\"}}"
                            : ")]}'\n\"3.9.1\"")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (path.contains("/projects")) {
                listed.add(path);
            }
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        http.start();
        try {
            DiscoverySource s = source("http://127.0.0.1:" + http.getAddress().getPort() + "/gerrit", null);
            Enumeration en = new GerritProviderAdapter()
                    .enumerate(
                            s,
                            io.jenkins.plugins.rjd.config.RepositoryMatcher.of(s.getRepositories(), true),
                            hudson.model.TaskListener.NULL);
            assertEquals(java.util.Set.of("run-tools"), en.repositories().keySet(), en.errors() + " " + wrong);
            org.junit.jupiter.api.Assertions.assertFalse(listed.isEmpty());
            org.junit.jupiter.api.Assertions.assertTrue(wrong.isEmpty(), wrong.toString());
        } finally {
            http.stop(0);
        }
    }

    /** A listing Gerrit fails to answer is incomplete, never complete and empty: no job is taken for an orphan. */
    @Test
    void failedListingIsIncomplete(JenkinsRule j) throws Exception {
        com.sun.net.httpserver.HttpServer http =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        http.start();
        try {
            DiscoverySource s = source("http://127.0.0.1:" + http.getAddress().getPort(), null);
            Enumeration en = new GerritProviderAdapter()
                    .enumerate(
                            s,
                            io.jenkins.plugins.rjd.config.RepositoryMatcher.of(s.getRepositories(), true),
                            hudson.model.TaskListener.NULL);
            org.junit.jupiter.api.Assertions.assertFalse(en.complete());
            assertTrue(
                    en.errors().get(0).startsWith("enumeration incomplete"),
                    en.errors().toString());
        } finally {
            http.stop(0);
        }
    }
}
