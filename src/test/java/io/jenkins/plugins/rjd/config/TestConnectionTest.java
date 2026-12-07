package io.jenkins.plugins.rjd.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.sun.net.httpserver.HttpServer;
import hudson.util.FormValidation;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** "Test connection" against a fake Gerrit that only accepts jenkins:good on /a/accounts/self. */
@WithJenkins
class TestConnectionTest {
    @Test
    void reportsGerritAuthentication(JenkinsRule j) throws Exception {
        HttpServer gerrit = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String good = "Basic " + Base64.getEncoder().encodeToString("jenkins:good".getBytes(StandardCharsets.UTF_8));
        java.util.concurrent.atomic.AtomicInteger requests = new java.util.concurrent.atomic.AtomicInteger();
        gerrit.createContext("/a/accounts/self", ex -> {
            requests.incrementAndGet();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            boolean ok = good.equals(auth);
            // a proxy in front of Gerrit answering 200 with its sign-in page for this user
            boolean proxy = auth != null
                    && auth.equals("Basic "
                            + Base64.getEncoder().encodeToString("proxied:pw".getBytes(StandardCharsets.UTF_8)));
            byte[] body = (ok
                            ? ")]}'\n{\"_account_id\":1000001,\"username\":\"jenkins\"}"
                            : proxy ? "<html><body>Sign in</body></html>" : "Unauthorized")
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(ok || proxy ? 200 : 401, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        gerrit.createContext("/config/server/version", ex -> {
            ex.sendResponseHeaders(401, -1); // private server: anonymous access denied
            ex.close();
        });
        gerrit.start();
        try {
            var store = SystemCredentialsProvider.getInstance().getCredentials();
            store.add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "good", null, "jenkins", "good"));
            store.add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "stale", null, "jenkins", "old"));
            DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
            String url = "http://127.0.0.1:" + gerrit.getAddress().getPort() + "/";

            FormValidation ok = d.doTestConnection("gerrit", url, "good");
            assertEquals(FormValidation.Kind.OK, ok.kind, ok.getMessage());
            assertTrue(ok.getMessage().contains("Authenticated to Gerrit as jenkins"));

            // a 200 sign-in page is not proof of authentication
            store.add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "proxied", null, "proxied", "pw"));
            FormValidation login = d.doTestConnection("gerrit", url, "proxied");
            assertEquals(FormValidation.Kind.ERROR, login.kind, login.getMessage());
            assertTrue(login.getMessage().contains("not a Gerrit account"), login.getMessage());

            FormValidation rejected = d.doTestConnection("gerrit", url + "a/", "stale");
            assertEquals(FormValidation.Kind.ERROR, rejected.kind);
            assertTrue(rejected.getMessage().contains("HTTP password"), rejected.getMessage());
            assertTrue(!rejected.getMessage().contains("old"), "no secret in the message");

            assertEquals(FormValidation.Kind.ERROR, d.doTestConnection("gerrit", "", "good").kind);

            // A username marked secret is never shown, on success or rejection
            UsernamePasswordCredentialsImpl hiddenOk =
                    new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "hidden-ok", null, "jenkins", "good");
            hiddenOk.setUsernameSecret(true);
            UsernamePasswordCredentialsImpl hiddenBad =
                    new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "hidden-bad", null, "jenkins", "x");
            hiddenBad.setUsernameSecret(true);
            store.add(hiddenOk);
            store.add(hiddenBad);
            FormValidation secretOk = d.doTestConnection("gerrit", url, "hidden-ok");
            assertEquals(FormValidation.Kind.OK, secretOk.kind, secretOk.getMessage());
            assertTrue(!secretOk.getMessage().contains("jenkins"), secretOk.getMessage());
            FormValidation secretBad = d.doTestConnection("gerrit", url, "hidden-bad");
            assertEquals(FormValidation.Kind.ERROR, secretBad.kind);
            assertTrue(!secretBad.getMessage().contains("jenkins"), secretBad.getMessage());

            // A token typed into the URL is refused before any message could echo it
            for (String cred : new String[] {"good", ""}) {
                FormValidation tokened = d.doTestConnection("gerrit", "http://bot:dummy@gerrit.example", cred);
                assertEquals(FormValidation.Kind.ERROR, tokened.kind);
                assertTrue(!tokened.getMessage().contains("dummy"), tokened.getMessage());
            }
            String field =
                    DiscoverySource.checkDiscoveryCredentials("gerrit", "good", "http://bot:dummy@gerrit.example");
            assertTrue(field != null && !field.contains("dummy"), field);

            // A URL without a scheme is a field error, not a failed request
            FormValidation noScheme = d.doTestConnection("gerrit", "gerrit.example.com", "");
            assertEquals(FormValidation.Kind.ERROR, noScheme.kind);
            assertTrue(noScheme.getMessage().contains("Invalid server URL"), noScheme.getMessage());

            // a credential whose domain excludes the host is never sent there
            var domain = new com.cloudbees.plugins.credentials.domains.Domain(
                    "gerrit",
                    null,
                    java.util.List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification(
                            "gerrit.example.com", null)));
            SystemCredentialsProvider.getInstance()
                    .getDomainCredentialsMap()
                    .put(
                            domain,
                            new java.util.ArrayList<>(java.util.List.of(new UsernamePasswordCredentialsImpl(
                                    CredentialsScope.GLOBAL, "scoped", null, "jenkins", "good"))));
            int before = requests.get();
            FormValidation scoped = d.doTestConnection("gerrit", url, "scoped");
            assertEquals(FormValidation.Kind.ERROR, scoped.kind);
            assertTrue(scoped.getMessage().contains("not available for"), scoped.getMessage());
            assertEquals(before, requests.get(), "no request was made");

            // No credentials and a 401 must explain, not crash
            FormValidation anonymous = d.doTestConnection("gerrit", url, "");
            assertEquals(FormValidation.Kind.ERROR, anonymous.kind);
            assertTrue(anonymous.getMessage().contains("Anonymous access denied"), anonymous.getMessage());
            assertEquals(FormValidation.Kind.WARNING, d.doTestConnection("git", url, "good").kind);
        } finally {
            gerrit.stop(0);
        }
    }

    /** A proxy that sends 200 and part of a body, then stalls, is cut off by the deadline. */
    @Test
    void stalledBodyIsCutOff(JenkinsRule j) throws Exception {
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        proxy.createContext("/config/server/version", ex -> {
            ex.sendResponseHeaders(200, 100);
            ex.getResponseBody().write(")]}'\n".getBytes(StandardCharsets.UTF_8));
            ex.getResponseBody().flush();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.close();
        });
        proxy.start();
        java.time.Duration before = DiscoverySource.answerDeadline;
        DiscoverySource.answerDeadline = java.time.Duration.ofSeconds(1);
        try {
            DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
            long start = System.nanoTime();
            FormValidation v = d.doTestConnection(
                    "gerrit", "http://127.0.0.1:" + proxy.getAddress().getPort() + "/", "");
            assertEquals(FormValidation.Kind.ERROR, v.kind, v.getMessage());
            assertTrue(v.getMessage().contains("not complete within 1 seconds"), v.getMessage());
            assertTrue(System.nanoTime() - start < java.util.concurrent.TimeUnit.SECONDS.toNanos(10));
        } finally {
            DiscoverySource.answerDeadline = before;
            release.countDown();
            proxy.stop(0);
        }
    }

    /** A loopback Gerrit is tested directly: never through Jenkins' proxy, which would see the password. */
    @Test
    void loopbackIsNeverProxied(JenkinsRule j) throws Exception {
        HttpServer gerrit = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gerrit.createContext("/config/server/version", ex -> {
            byte[] body = ")]}'\n\"3.9.1\"".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        gerrit.start();
        j.jenkins.setProxy(new hudson.ProxyConfiguration("proxy.invalid", 3128));
        try {
            DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
            FormValidation v = d.doTestConnection(
                    "gerrit", "http://127.0.0.1:" + gerrit.getAddress().getPort() + "/", "");
            assertTrue(v.getMessage().contains("Reached Gerrit"), v.getMessage());
        } finally {
            j.jenkins.setProxy(null);
            gerrit.stop(0);
        }
    }

    /** Plain HTTP with credentials only to a literal loopback address, never a host name. */
    @Test
    void onlyLiteralLoopbackMayUsePlainHttp() {
        assertTrue(DiscoverySource.secureForPasswords("https://gerrit.example.com/"));
        assertTrue(DiscoverySource.secureForPasswords("http://127.0.0.1:8080/"));
        assertTrue(DiscoverySource.secureForPasswords("http://[::1]:8080/"));
        assertTrue(!DiscoverySource.secureForPasswords("http://localhost:8080/"), "a name, resolved again later");
        assertTrue(!DiscoverySource.secureForPasswords("http://gerrit.example.com/"));
        assertTrue(!DiscoverySource.secureForPasswords("http://10.0.0.1/"));
    }

    /** The form never links Gerrit classes, so it works without the optional plugin. */
    @Test
    void formDoesNotNeedTheGerritPlugin() throws Exception {
        for (String c : new String[] {"DiscoverySource", "DiscoverySource$DescriptorImpl"}) {
            try (java.io.InputStream in = DiscoverySource.class.getResourceAsStream(c + ".class")) {
                String bytes = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                assertTrue(!bytes.contains("GerritProviderAdapter") && !bytes.contains("jenkins/plugins/gerrit"), c);
            }
        }
    }

    /** Anonymously, only Gerrit's version answer proves the URL is Gerrit. */
    @Test
    void anonymousTestNeedsAGerritVersion(JenkinsRule j) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String[] answer = {")]}'\n\"3.9.1\""};
        server.createContext("/config/server/version", ex -> {
            byte[] body = answer[0].getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, 0); // chunked: no Content-Length announced
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            assertEquals(FormValidation.Kind.WARNING, d.doTestConnection("gerrit", url, "").kind);
            // A huge 200 answer without Content-Length is not buffered whole
            answer[0] = "x".repeat(DiscoverySource.MAX_ANSWER_BYTES * 4);
            FormValidation huge = d.doTestConnection("gerrit", url, "");
            assertEquals(FormValidation.Kind.ERROR, huge.kind);
            assertTrue(huge.getMessage().contains("too large"), huge.getMessage());
            answer[0] = "<html><body>Sign in</body></html>"; // a proxy's page, also with 200
            FormValidation proxy = d.doTestConnection("gerrit", url, "");
            assertEquals(FormValidation.Kind.ERROR, proxy.kind, proxy.getMessage());
            assertTrue(proxy.getMessage().contains("sign-in page from a proxy"), proxy.getMessage());
        } finally {
            server.stop(0);
        }
    }
}
