package io.jenkins.plugins.rjd.postsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import hudson.plugins.git.BranchSpec;
import hudson.plugins.git.GitSCM;
import hudson.plugins.git.UserRemoteConfig;
import io.jenkins.plugins.pipeline.PipelineAsYamlScmFlowDefinition;
import java.util.List;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** A full checkout of a YAML definition records the commit it loaded, as a Groovy one does; a lightweight one cannot. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class YamlLoadedRevisionTest {
    @Test
    void fullYamlCheckoutRecordsItsCommit(JenkinsRule j, GitSampleRepoRule repo) throws Exception {
        GitSCM.ALLOW_LOCAL_CHECKOUT = true;
        repo.init();
        repo.git("checkout", "-B", "master");
        repo.write(
                "p.yaml",
                "pipeline:\n  agent:\n    any:\n  stages:\n    - stage: \"A\"\n      steps:\n        - echo \"x\"\n");
        repo.git("add", "p.yaml");
        repo.git("commit", "--message=yaml");
        String remote = repo.toString();
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        GitSCM scm = new GitSCM(
                List.of(new UserRemoteConfig(remote, "origin", null, null)),
                List.of(new BranchSpec("refs/heads/master")),
                null,
                null,
                List.of());

        job.setDefinition(new PipelineAsYamlScmFlowDefinition("p.yaml", scm, false));
        WorkflowRun full = j.buildAndAssertSuccess(job);
        assertEquals(repo.head(), PostSyncService.loadedRevision(full, remote));

        // a lightweight load records nothing: the pipeline's own checkout of the same repository is not the YAML's
        repo.write(
                "light.yaml",
                "pipeline:\n  agent:\n    any:\n  stages:\n    - stage: \"A\"\n      steps:\n        - \"git url: '"
                        + remote + "', branch: 'master'\"\n");
        repo.git("add", "light.yaml");
        repo.git("commit", "--message=light");
        job.setDefinition(new PipelineAsYamlScmFlowDefinition("light.yaml", scm, true));
        WorkflowRun light = j.buildAndAssertSuccess(job);
        assertNotNull(light.getAction(hudson.plugins.git.util.BuildData.class), "the pipeline's own checkout");
        assertNull(PostSyncService.loadedRevision(light, remote));
    }
}
