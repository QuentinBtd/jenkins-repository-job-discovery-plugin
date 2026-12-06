package io.jenkins.plugins.rjd.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** With edits kept, the remote and its credential are never mixed from two different configurations. */
class CheckoutPairTest {
    private static DesiredJob desired(String remote, String cred, String branch) {
        return desired(remote, cred, branch, false);
    }

    private static DesiredJob desired(String remote, String cred, String branch, boolean yaml) {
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
                yaml,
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
            new ScmFields("https://mirror/repo.git", "old", "main", "Jenkinsfile", true, false);

    /** The live definition's fingerprint saved with post-sync attempts before YAML support. */
    @Test
    void groovyFingerprintKeepsThePreYamlFormat() {
        assertEquals(
                "ScmFields[remote=https://mirror/repo.git, credentialsId=old, branch=main, scriptPath=Jenkinsfile,"
                        + " lightweight=true, checkoutOptions=null]",
                MIRROR.toString());
        assertNotEquals(
                MIRROR.toString(),
                new ScmFields("https://mirror/repo.git", "old", "main", "Jenkinsfile", true, true).toString());
        assertNotEquals(
                new ScmFields("https://mirror/repo.git", "old", "main", null, true, true).toString(),
                new ScmFields("https://mirror/repo.git", "old", "main", "null", true, true).toString());
    }

    /** Switching an edited YAML job (blank or another path) back to Groovy uses the manifest's path. */
    @Test
    void typeSwitchFromAPathlessYamlJobUsesTheManifestPath() {
        ManagedJobProperty p = applied();
        p.yaml = true;
        for (String blank : new String[] {null, "", "   ", "hotfix.yaml"}) {
            ScmFields live = new ScmFields("https://src/repo.git", "old", "main", blank, true, true);
            ScmFields next = Applier.checkoutAfter(desired("https://src/repo.git", "old", "main"), p, live, true);
            assertEquals("Jenkinsfile", next.scriptPath());
            assertEquals(false, next.yaml());
        }
    }

    /** The reverse switch too: an edited Groovy path (cleared or another Groovy file) gives way to the manifest's. */
    @Test
    void typeSwitchFromAnEditedGroovyJobUsesTheManifestPath() {
        for (String edited : new String[] {"", "hotfix.groovy"}) {
            ScmFields live = new ScmFields("https://src/repo.git", "old", "main", edited, true, false);
            ScmFields next =
                    Applier.checkoutAfter(desired("https://src/repo.git", "old", "main", true), applied(), live, true);
            assertEquals("Jenkinsfile", next.scriptPath());
            assertEquals(true, next.yaml());
        }
    }

    /** An operator's switch to YAML gives way when the manifest changes the (Groovy) path: never a mixed pair. */
    @Test
    void pathChangeReplacesAnOperatorsFormatSwitch() {
        ScmFields live = new ScmFields("https://src/repo.git", "old", "main", "hotfix.yaml", true, true);
        DesiredJob d = desired("https://src/repo.git", "old", "main");
        ManagedJobProperty p = applied();
        p.scriptPath = "old/Jenkinsfile";
        ScmFields next = Applier.checkoutAfter(d, p, live, true);
        assertEquals("Jenkinsfile", next.scriptPath());
        assertEquals(false, next.yaml());
    }

    /** A Groovy job keeps the operator's cleared path when the manifest changes something else. */
    @Test
    void clearedGroovyPathIsKeptOnAnUnrelatedChange() {
        ScmFields live = new ScmFields("https://src/repo.git", "old", "main", "", true, false);
        ScmFields next = Applier.checkoutAfter(desired("https://src/repo.git", "old", "dev"), applied(), live, true);
        assertEquals("", next.scriptPath());
    }

    /** A job staying YAML keeps the operator's cleared path when the manifest changes something else. */
    @Test
    void pathlessYamlJobKeepsItsPathOnAnUnrelatedChange() {
        ManagedJobProperty p = applied();
        p.yaml = true;
        ScmFields live = new ScmFields("https://src/repo.git", "old", "main", null, true, true);
        ScmFields next = Applier.checkoutAfter(desired("https://src/repo.git", "old", "dev", true), p, live, true);
        assertEquals(null, next.scriptPath());
        assertEquals("dev", next.branch());
    }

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
