package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class RestClientTest {
    /** A redirect is returned as is: the credential header never follows it to another host. */
    @Test
    void redirectsAreNotFollowedAndStalledBodiesTimeOut(JenkinsRule j) throws Exception {
        List<String> elsewhere = new CopyOnWriteArrayList<>();
        HttpServer other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        other.createContext("/", ex -> {
            elsewhere.add(String.valueOf(ex.getRequestHeaders().getFirst("PRIVATE-TOKEN")));
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/moved", ex -> {
            ex.getResponseHeaders()
                    .add("Location", "http://127.0.0.1:" + other.getAddress().getPort() + "/login");
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        http.createContext("/stalled", ex -> {
            ex.sendResponseHeaders(200, 0); // headers now, then a body that never ends
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        http.createContext("/ok", ex -> {
            byte[] b = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        other.start();
        // the stalled handler must not hold the next request
        http.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        http.start();
        Duration saved = RestClient.deadline;
        String base = "http://127.0.0.1:" + http.getAddress().getPort();
        try {
            try (RestClient api = new RestClient(base, Map.of("PRIVATE-TOKEN", "secret"))) {
                assertEquals(302, api.get("/moved").status());
                assertTrue(elsewhere.isEmpty(), elsewhere.toString());
            }
            RestClient.deadline = Duration.ofSeconds(1);
            try (RestClient api = new RestClient(base, Map.of())) {
                long start = System.nanoTime();
                IOException e = assertThrows(IOException.class, () -> api.get("/stalled"));
                assertTrue(e.getMessage().startsWith("no complete answer within 1s"), e.getMessage());
                assertTrue(System.nanoTime() - start < 8_000_000_000L, "ended by the deadline, not by the server");
                // the next request of the same listing still works
                assertEquals(200, api.get("/ok").status());
            }
        } finally {
            RestClient.deadline = saved;
            http.stop(0);
            other.stop(0);
        }
    }

    /** Exactly {@link RestClient#MAX_BYTES} is read; one more byte fails instead of being truncated. */
    @Test
    void responsesAreCappedAtTheirSizeLimit(JenkinsRule j) throws Exception {
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/", ex -> {
            int size = RestClient.MAX_BYTES + (ex.getRequestURI().getPath().equals("/bigger") ? 1 : 0);
            ex.sendResponseHeaders(200, size);
            byte[] chunk = new byte[64 * 1024];
            java.util.Arrays.fill(chunk, (byte) ' ');
            for (int left = size; left > 0; left -= chunk.length) {
                ex.getResponseBody().write(chunk, 0, Math.min(left, chunk.length));
            }
            ex.close();
        });
        http.start();
        try (RestClient api =
                new RestClient("http://127.0.0.1:" + http.getAddress().getPort(), Map.of())) {
            assertEquals(RestClient.MAX_BYTES, api.get("/big").body().length());
            IOException e = assertThrows(IOException.class, () -> api.get("/bigger"));
            assertTrue(e.getMessage().contains("larger than " + RestClient.MAX_BYTES), e.getMessage());
        } finally {
            http.stop(0);
        }
    }

    /** Git honors proxies of its own: a password goes over anything but plain HTTP, loopback included. */
    @Test
    void gitPasswordsNeverGoOverPlainHttp() {
        assertTrue(!io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords("http://127.0.0.1:8080/r.git"));
        assertTrue(
                !io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords("HTTP://git.example.com/r.git"));
        assertTrue(
                io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords("https://git.example.com/r.git"));
        assertTrue(io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords("git@git.example.com:t/r.git"));
    }

    /** A token with a line break is refused without ever being quoted in the error. */
    @Test
    void invalidCredentialHeadersAreNotQuoted(JenkinsRule j) throws Exception {
        try (RestClient api = new RestClient("http://127.0.0.1:9", Map.of("PRIVATE-TOKEN", "sec\nret"))) {
            IOException e = assertThrows(IOException.class, () -> api.get("/x"));
            assertTrue(!e.getMessage().contains("sec") && e.getCause() == null, e.getMessage());
        }
    }

    @Test
    void nextPageRelationsAreRecognizedInBothForms() {
        for (String link :
                List.of("</r?page=2>; rel=\"next\"", "</r?page=2>; rel=next", "</r?page=2>; rel=\"last next\"")) {
            assertTrue(new RestClient.Response(200, "", headers(link)).nextLink(), link);
        }
        assertTrue(!new RestClient.Response(200, "", headers("</r?page=1>; rel=\"prev\"")).nextLink());
        // "rel=next" inside the target is not a relation
        assertTrue(!new RestClient.Response(200, "", headers("</repos?rel=next&page=1>; rel=\"prev\"")).nextLink());
        // nor inside another parameter's quoted value
        assertTrue(!new RestClient.Response(200, "", headers("</r?page=1>; rel=\"prev\"; title=\"see rel=next\""))
                .nextLink());
        assertTrue(
                !new RestClient.Response(200, "", headers("</r?page=1>; title=\"x; rel=next\"; rel=prev")).nextLink());
        // nor after a comma inside a quoted title
        assertTrue(!new RestClient.Response(200, "", headers("</r?page=1>; rel=prev; title=\"old, note; rel=next\""))
                .nextLink());
    }

    private static java.net.http.HttpHeaders headers(String link) {
        return java.net.http.HttpHeaders.of(Map.of("Link", List.of(link)), (a, b) -> true);
    }
}
