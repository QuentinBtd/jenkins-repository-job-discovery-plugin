package io.jenkins.plugins.rjd.scm;

import hudson.ProxyConfiguration;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * JSON GET requests to one configured server, carrying its credentials: never redirected (a credential header
 * would follow the redirect to another host), and bounded in time, body included, and in size. Provider clients
 * that follow redirects or the server's next-page links are not used for that reason.
 */
final class RestClient implements AutoCloseable {
    /** Bounds what one response may hold in memory (a page of repositories is far smaller). */
    static final int MAX_BYTES = 8 * 1024 * 1024;
    /** Bounds a server that keeps announcing a next page. */
    static final int MAX_PAGES = 1000;
    /** Per request, headers and body: the client's own timeout ends with the headers. Tests shorten it. */
    static Duration deadline = Duration.ofSeconds(90);

    /**
     * One link parameter: {@code ; name=token} or {@code ; name="quoted"} (RFC 8288), read in sequence so a quoted
     * value (e.g. a title holding "rel=next") is consumed whole.
     */
    private static final java.util.regex.Pattern PARAM =
            java.util.regex.Pattern.compile(";\\s*([^=;,\\s]+)\\s*=\\s*(\"([^\"]*)\"|([^;,\\s\"]*))");

    /** One response over {@link #MAX_BYTES}: that request's own problem, never the connection's. */
    static final class TooLarge extends IOException {
        TooLarge(String message) {
            super(message);
        }
    }

    /** One response not complete within {@link #deadline}: that request's own problem, the next get a new client. */
    static final class Stalled extends IOException {
        Stalled(String message) {
            super(message);
        }
    }

    record Response(int status, String body, HttpHeaders headers) {
        String header(String name) {
            return headers.firstValue(name).orElse("");
        }

        /** Whether a {@code Link} header announces a next page; its URL itself is never followed. */
        boolean nextLink() {
            // the parameters after each target only (a URL may itself hold "rel=next"), and the rel parameter's
            // own relations only (a title may mention one)
            return headers.allValues("Link").stream()
                    .flatMap(l -> links(l).stream())
                    .map(l -> l.substring(l.indexOf('>') + 1))
                    .anyMatch(Response::relNext);
        }

        /** A header's links, split at commas outside a {@code <target>} and a quoted string (a title may hold one). */
        private static List<String> links(String header) {
            List<String> out = new java.util.ArrayList<>();
            boolean quoted = false;
            boolean target = false;
            int start = 0;
            for (int i = 0; i < header.length(); i++) {
                char c = header.charAt(i);
                if (c == '"' && !target) {
                    quoted = !quoted;
                } else if (!quoted && (c == '<' || c == '>')) {
                    target = c == '<';
                } else if (c == ',' && !quoted && !target) {
                    out.add(header.substring(start, i));
                    start = i + 1;
                }
            }
            out.add(header.substring(start));
            return out;
        }

        private static boolean relNext(String params) {
            java.util.regex.Matcher m = PARAM.matcher(params);
            while (m.find()) {
                if (m.group(1).equalsIgnoreCase("rel")) {
                    String value = m.group(3) != null ? m.group(3) : m.group(4);
                    if (java.util.Arrays.stream(value.trim().split("\\s+")).anyMatch("next"::equalsIgnoreCase)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private final String base;
    private final Map<String, String> credentialHeaders;
    /** Replaced after a request's deadline shut it down: one stalled answer never fails the next requests. */
    private volatile HttpClient client = newClient();

    private static HttpClient newClient() {
        return HttpClient.newBuilder()
                .proxy(jenkinsProxy())
                .connectTimeout(Duration.ofSeconds(30))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * Jenkins' proxy and its no-proxy hosts, without Jenkins' proxy authenticator: with one installed, the JDK drops
     * the explicit {@code Authorization} header, and listings would silently become anonymous.
     * shortcut: a proxy that requires credentials is not supported here; support it with a client that sends
     * {@code Proxy-Authorization} itself if needed.
     */
    private static ProxySelector jenkinsProxy() {
        jenkins.model.Jenkins j = jenkins.model.Jenkins.getInstanceOrNull();
        ProxyConfiguration p = j == null ? null : j.getProxy();
        if (p == null) {
            return HttpClient.Builder.NO_PROXY;
        }
        return new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                // credentials may go over plain HTTP to a literal loopback address only: never through a proxy
                return List.of(
                        io.jenkins.plugins.rjd.config.DiscoverySource.literalLoopback(uri.getHost())
                                ? Proxy.NO_PROXY
                                : p.createProxy(uri.getHost()));
            }

            @Override
            public void connectFailed(URI uri, SocketAddress sa, IOException ioe) {}
        };
    }

    /** @param base API root, e.g. {@code https://gitea.example.com/api/v1}, without a trailing slash */
    RestClient(String base, Map<String, String> credentialHeaders) {
        this.base = base;
        this.credentialHeaders = credentialHeaders;
    }

    /** One path segment, {@code /} included (GitLab project paths), percent-encoded. */
    static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    Response get(String path) throws IOException, InterruptedException {
        return get(path, credentialHeaders);
    }

    /** With these credential headers instead: e.g. the credentials resolved for this very path. */
    Response get(String path, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(60))
                .header("Accept", "application/json");
        try {
            headers.forEach(req::header);
        } catch (IllegalArgumentException e) {
            // the JDK's message quotes the value: never reported, it may be the token itself
            throw new IOException("the discovery credentials hold an invalid character (e.g. a line break)");
        }
        Duration limit = deadline;
        // a server sending headers and then stalling the body must not hold the listing slot: past the deadline
        // the client is shut down, which fails the pending read
        AtomicBoolean expired = new AtomicBoolean();
        HttpClient used = client;
        // Jenkins' own timer: the common pool may be busy with other work exactly when this is needed
        java.util.concurrent.ScheduledFuture<?> timer = jenkins.util.Timer.get()
                .schedule(
                        () -> {
                            expired.set(true);
                            used.shutdownNow();
                        },
                        limit.toMillis(),
                        TimeUnit.MILLISECONDS);
        try {
            HttpResponse<InputStream> res = used.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = res.body()) {
                byte[] body = in.readNBytes(MAX_BYTES + 1);
                if (body.length > MAX_BYTES) {
                    throw new TooLarge("response of " + base + path + " larger than " + MAX_BYTES + " bytes");
                }
                return new Response(res.statusCode(), new String(body, StandardCharsets.UTF_8), res.headers());
            }
        } catch (IOException e) {
            if (expired.get()) {
                client = newClient(); // the next requests of this listing get a working client
                throw new Stalled("no complete answer within " + limit.toSeconds() + "s from " + base + path);
            }
            throw e;
        } finally {
            timer.cancel(false);
        }
    }

    @Override
    public void close() {
        client.close();
    }
}
