package io.jenkins.plugins.rjd.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import jenkins.plugins.git.GitSCMSource;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class CredentialHintTest {
    @Test
    void tellsWhetherCredentialsWereSent(JenkinsRule j) throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "http", null, "jenkins", "s3cr3t"));
        GitSCMSource src = new GitSCMSource("https://gerrit.example.com/a/run-tools");
        src.setCredentialsId("http");
        String sent = ScanService.credentialHint(src);
        assertTrue(sent.contains("were sent") && sent.contains("user 'jenkins'"), sent);
        assertFalse(sent.contains("s3cr3t"));

        // A username marked secret stays out of the hint
        UsernamePasswordCredentialsImpl hidden =
                new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "hidden", null, "deployer", "pw");
        hidden.setUsernameSecret(true);
        SystemCredentialsProvider.getInstance().getCredentials().add(hidden);
        src.setCredentialsId("hidden");
        String secret = ScanService.credentialHint(src);
        assertTrue(secret.contains("were sent") && !secret.contains("deployer"), secret);

        // A token in the remote URL never reaches the hint or saved history
        GitSCMSource tokened = new GitSCMSource("https://bot:t0ken@gerrit.example.com/a/run-tools");
        tokened.setCredentialsId("missing");
        assertFalse(ScanService.credentialHint(tokened).contains("t0ken"));
        assertEquals(
                "fatal: could not read from https://gerrit.example.com/a/x and ssh://gerrit.example.com:29418/y",
                ScanService.redact("fatal: could not read from https://bot:t0ken@gerrit.example.com/a/x and "
                        + "ssh://bot@gerrit.example.com:29418/y"));
        Throwable logged = ScanService.redacted(new java.io.IOException(
                "fetch https://bot:t0ken@gerrit.example.com/a/x", new RuntimeException("ssh://bot:t0ken@h/y")));
        assertFalse(logged.getMessage().contains("t0ken")
                || logged.getCause().getMessage().contains("t0ken"));
        ScanRecord rec = new ScanRecord();
        rec.addError("read failed: https://bot:t0ken@gerrit.example.com/a/x");
        assertFalse(rec.errors.get(0).contains("t0ken"));
        rec.addAction("ERROR team/app: https://bot:t0ken@gerrit.example.com/a/x");
        assertFalse(rec.actions.get(0).contains("t0ken"));

        src.setCredentialsId("missing");
        assertTrue(ScanService.credentialHint(src).contains("were NOT found"));
        src.setCredentialsId(null);
        assertTrue(ScanService.credentialHint(src).contains("anonymously"));
    }
}
