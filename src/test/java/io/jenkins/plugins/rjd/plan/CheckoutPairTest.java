package io.jenkins.plugins.rjd.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** With edits kept, the remote and its credential are never mixed from two different configurations. */
class CheckoutPairTest {
    private static DesiredJob desired(String remote, String cred, String branch) {
        return new DesiredJob(
                "j",
                "p",
                "o",
                remote,
                cred,
                "Jenkinsfile",
                branch,
                "main",
                true,
                null,
                null,
                false,
                Map.of(),
                null,
                null,
                null,
                null,
                List.of());
    }

    private static ManagedJobProperty applied() {
        ManagedJobProperty p = new ManagedJobProperty();
        p.remote = "https://src/repo.git";
        p.credentialsId = "old";
        p.branch = "main";
        p.scriptPath = "Jenkinsfile";
        p.lightweight = true;
        return p;
    }

    private static final ScmFields MIRROR =
            new ScmFields("https://mirror/repo.git", "old", "main", "Jenkinsfile", true);

    @Test
    void rotatedCredentialIsNotPairedWithTheOperatorsMirror() {
        ScmFields next = Applier.checkoutAfter(desired("https://src/repo.git", "new", "main"), applied(), MIRROR, true);
        assertEquals("https://src/repo.git", next.remote());
        assertEquals("new", next.credentialsId());
    }

    @Test
    void untouchedPairKeepsTheOperatorsMirror() {
        ScmFields next = Applier.checkoutAfter(desired("https://src/repo.git", "old", "dev"), applied(), MIRROR, true);
        assertEquals("https://mirror/repo.git", next.remote());
        assertEquals("dev", next.branch());
    }
}
