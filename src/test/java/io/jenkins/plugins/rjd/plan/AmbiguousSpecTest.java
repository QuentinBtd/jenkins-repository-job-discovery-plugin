package io.jenkins.plugins.rjd.plan;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import hudson.plugins.git.BranchSpec;
import hudson.plugins.git.GitSCM;
import hudson.plugins.git.UserRemoteConfig;
import java.util.List;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Git resolves a bare branch spec like rev-parse (tag or commit first): such a checkout is not trusted to build the branch head. */
@WithJenkins
class AmbiguousSpecTest {
    private static ScmFields read(WorkflowJob job, String spec) {
        job.setDefinition(new CpsScmFlowDefinition(
                new GitSCM(
                        List.of(new UserRemoteConfig("https://h/app.git", null, null, null)),
                        List.of(new BranchSpec(spec)),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        return ScmFields.read(job);
    }

    @Test
    void bareSpecIsACheckoutOption(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        assertNotNull(read(job, "deadbeef").checkoutOptions());
        assertNotNull(read(job, "release/1").checkoutOptions(), "a tag of that name would win");
        assertNotNull(read(job, "origin/main").checkoutOptions());
        assertNull(read(job, "refs/heads/deadbeef").checkoutOptions());
        assertNull(read(job, "*/main").checkoutOptions());
    }
}
