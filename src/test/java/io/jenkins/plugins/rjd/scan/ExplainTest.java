package io.jenkins.plugins.rjd.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ExplainTest {
    @Test
    void authFailureIsActionable() {
        String raw =
                "Command \"git fetch --tags --force -- origin +refs/heads/master:refs/remotes/origin/master\" returned"
                        + " status code 128:\nstdout:\nstderr: remote: Unauthorized\nfatal: Authentication failed for"
                        + " 'https://gerrit.example.com/run-tools/'";
        assertEquals(
                "authentication refused by the server for https://gerrit.example.com/run-tools/: check that the"
                        + " source's discovery credentials may read the repository over Git on that host (Gerrit:"
                        + " \"Username with password\" holding the HTTP password, not an SSH key)",
                ScanService.explain(new RuntimeException(raw)));
        assertEquals("read failed: boom", ScanService.explain(new RuntimeException("\nboom\nmore")));
    }

    /** Repository-controlled text (a long run of letters) is redacted in linear time, and redaction still works. */
    @Test
    void redactionIsLinear() {
        long start = System.nanoTime();
        String letters = "a".repeat(250_000);
        assertEquals(letters, ScanService.redact(letters));
        assertTrue(System.nanoTime() - start < 2_000_000_000L, "redaction took too long");
        assertEquals(
                "see git+https://host/x and (ssh://h/y)",
                ScanService.redact("see git+https://u:p@host/x and (ssh://me@h/y)"));
    }

    /** A token in a URL query (?access_token=) is never shown or saved, nor accepted as a checkout URL. */
    @Test
    void urlQueriesAreDropped() {
        assertEquals(
                "fatal: https://git.example.com/app.git?… not found",
                ScanService.redact("fatal: https://git.example.com/app.git?access_token=s3cr3t not found"));
        assertTrue(io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(
                "https://git.example.com/${repository}.git?access_token=s3cr3t"));
    }

    /** A clone URL pasted as the repository to scan never reaches the saved history with its token. */
    @Test
    void scopeIsRedacted() {
        assertEquals("https://git.example.com/app", ScanService.redact("https://bot:t0ken@git.example.com/app"));
    }

    /** Credentials are dropped before truncation, also with an apostrophe in them. */
    @Test
    void credentialsAreDroppedBeforeTruncation() {
        String longUrl = "x".repeat(280) + " https://bot:" + "t0ken".repeat(10) + "@gerrit.example.com/a/app";
        String quoted = "fatal: unable to access 'https://bot:pa'ss@gerrit.example.com/a/app/'";
        for (String raw : java.util.List.of(longUrl, quoted)) {
            ScanRecord rec = new ScanRecord();
            rec.addError(ScanService.explain(new RuntimeException(raw)));
            String saved = rec.errors.get(0);
            org.junit.jupiter.api.Assertions.assertFalse(
                    saved.contains("t0ken") || saved.contains("pa'ss") || saved.contains("bot:"), saved);
        }
    }

    /** Two exceptions causing each other still give the diagnostic, with debug logging on. */
    @Test
    void causeCycleIsExplained() {
        RuntimeException a = new RuntimeException("first");
        RuntimeException b = new RuntimeException("second");
        a.initCause(b);
        b.initCause(a);
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(ScanService.class.getName());
        java.util.logging.Level before = logger.getLevel();
        logger.setLevel(java.util.logging.Level.FINE);
        try {
            assertEquals("read failed: first", ScanService.explain(a));
        } finally {
            logger.setLevel(before);
        }
    }

    /** A 401 inside a host name is not an authentication failure. */
    @Test
    void fourOhOneOnlyAsAStatus() {
        assertEquals(
                "read failed: Could not resolve host: git401.example.org",
                ScanService.explain(new RuntimeException("Could not resolve host: git401.example.org")));
        assertTrue(ScanService.explain(new RuntimeException("The requested URL returned error: 401"))
                .startsWith("authentication refused"));
    }
}
