package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.scan.ScanRecord;
import java.nio.file.Files;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/** A YAML job saved while the plugin was installed survives a restart without it, history included. */
@ExtendWith(GitSampleRepoExtension.class)
class YamlPluginRemovedTest {
    @RegisterExtension
    private final RealJenkinsExtension rr = new RealJenkinsExtension();

    static final String YAML =
            "version: 1\nfolders:\n  - path: f\n    pipelines:\n      - name: y\n        scriptPath: p.yaml\n"
                    + "        definition: yaml\n";

    @Test
    void savedYamlJobSurvivesThePluginsRemoval(GitSampleRepoRule repo) throws Throwable {
        repo.init();
        repo.git("checkout", "-B", "master");
        Files.writeString(
                repo.getRoot().toPath().resolve("p.yaml"),
                "pipeline:\n  agent:\n    any:\n  stages:\n    - stage: \"A\"\n      steps:\n        - echo \"x\"\n");
        Files.writeString(repo.getRoot().toPath().resolve("Jenkinsfile"), "echo 'x'");
        Files.createDirectories(repo.getRoot().toPath().resolve(".jenkins"));
        Files.writeString(repo.getRoot().toPath().resolve(".jenkins/config.yaml"), YAML);
        repo.git("add", "-A");
        repo.git("commit", "--message=yaml");
        String remote = repo.toString();
        rr.then(r -> {
            YamlWithoutPluginTest.scan(r, remote);
            r.buildAndAssertSuccess(YamlWithoutPluginTest.job(r, "f/y"));
        });

        // a Groovy sibling appears while the plugin is gone: the same scan must still create it
        Files.writeString(
                repo.getRoot().toPath().resolve(".jenkins/config.yaml"),
                YAML + "      - name: g\n        scriptPath: Jenkinsfile\n");
        repo.git("commit", "-am", "sibling");
        // uninstalled as an administrator would: the plugin's file leaves JENKINS_HOME
        try (var files = Files.list(rr.getHome().toPath().resolve("plugins"))) {
            for (var p : files.filter(p -> p.getFileName().toString().startsWith("pipeline-as-yaml."))
                    .toList()) {
                Files.delete(p);
            }
        }
        rr.then(r -> {
            assertTrue(r.jenkins.getPlugin("pipeline-as-yaml") == null, "plugin removed");
            WorkflowJob y = YamlWithoutPluginTest.job(r, "f/y");
            assertNotNull(y, "the job still loads");
            assertNotNull(y.getBuildByNumber(1), "its history is kept");
            ScanRecord rec = YamlWithoutPluginTest.scan(r, remote);
            assertTrue(rec.errors.stream().anyMatch(e -> e.contains("pipeline-as-yaml")), String.valueOf(rec.errors));
            y = YamlWithoutPluginTest.job(r, "f/y");
            assertFalse(y.isDisabled(), "kept as it is, not treated as removed");
            assertNotNull(io.jenkins.plugins.rjd.ownership.ManagedJobProperty.owned(y), "still managed");
            assertNotNull(y.getBuildByNumber(1));
            assertNotNull(YamlWithoutPluginTest.job(r, "f/g"));
        });
    }
}
