package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.plugins.git.GitSCM;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.nio.file.Files;
import java.util.List;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/** On a controller without the optional plugin, YAML is an error for that job only and nothing fails to load. */
@ExtendWith(GitSampleRepoExtension.class)
class YamlWithoutPluginTest {
    @RegisterExtension
    private final RealJenkinsExtension rr = new RealJenkinsExtension().omitPlugins("pipeline-as-yaml");

    static final String GROOVY =
            "version: 1\nfolders:\n  - path: f\n    pipelines:\n      - name: g\n        scriptPath: Jenkinsfile\n";
    /** g asks for YAML; h is new, so the same scan must still create it. */
    static final String YAML = GROOVY + "        definition: yaml\n      - name: h\n        scriptPath: Jenkinsfile\n";

    @Test
    void yamlJobIsKeptAndReported(GitSampleRepoRule repo) throws Throwable {
        repo.init();
        repo.git("checkout", "-B", "master");
        Files.writeString(repo.getRoot().toPath().resolve("Jenkinsfile"), "echo 'x'");
        Files.createDirectories(repo.getRoot().toPath().resolve(".jenkins"));
        Files.writeString(repo.getRoot().toPath().resolve(".jenkins/config.yaml"), GROOVY);
        repo.git("add", "-A");
        repo.git("commit", "--message=groovy");
        String remote = repo.toString();
        rr.then(r -> {
            assertTrue(r.jenkins.getPlugin("pipeline-as-yaml") == null);
            scan(r, remote);
            assertInstanceOf(CpsScmFlowDefinition.class, job(r, "f/g").getDefinition());
            assertNull(job(r, "f/h"));
        });

        Files.writeString(repo.getRoot().toPath().resolve(".jenkins/config.yaml"), YAML);
        repo.git("commit", "-am", "yaml");
        rr.then(r -> {
            ScanRecord rec = scan(r, remote);
            assertTrue(
                    rec.errors.stream().anyMatch(e -> e.contains("pipelines[0]") && e.contains("pipeline-as-yaml")),
                    String.valueOf(rec.errors));
            assertInstanceOf(CpsScmFlowDefinition.class, job(r, "f/g").getDefinition());
            assertFalse(job(r, "f/g").isDisabled());
            assertNotNull(job(r, "f/h"));
        });
    }

    static ScanRecord scan(JenkinsRule r, String remote) throws Exception {
        GitSCM.ALLOW_LOCAL_CHECKOUT = true;
        DiscoverySource s = new DiscoverySource("local", "git");
        s.setConfigBranch("master");
        s.setRemotes(List.of(new GitRemote("app", remote)));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        ScanRecord rec = ScanService.scan("local", null, false, "test");
        r.waitUntilNoActivity();
        return rec;
    }

    static WorkflowJob job(JenkinsRule r, String path) {
        return r.jenkins.getItemByFullName(path, WorkflowJob.class);
    }
}
