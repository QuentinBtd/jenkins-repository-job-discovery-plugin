package io.jenkins.plugins.rjd.plan;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.plugins.git.BranchSpec;
import hudson.plugins.git.GitSCM;
import hudson.plugins.git.UserRemoteConfig;
import io.jenkins.plugins.pipeline.PipelineAsYamlScmFlowDefinition;
import io.jenkins.plugins.pipeline.cps.PipelineCpsScmFlowDefinition;
import io.jenkins.plugins.rjd.config.AdoptionPolicy;
import io.jenkins.plugins.rjd.config.ReconciliationSettings;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import java.util.List;
import java.util.Map;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Only the exact supported definition classes are read; anything else is an unverifiable definition. */
@WithJenkins
class YamlReadTest {
    static GitSCM git() {
        return new GitSCM(
                List.of(new UserRemoteConfig("https://h/app.git", "origin", null, null)),
                List.of(new BranchSpec("refs/heads/main")),
                null,
                null,
                List.of(new hudson.plugins.git.extensions.impl.GitLFSPull()));
    }

    static DesiredJob desired(String scriptPath, boolean yaml) {
        return new DesiredJob(
                "p",
                null,
                "o",
                "https://h/app.git",
                null,
                scriptPath,
                "main",
                "main",
                false,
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

    /** Rewriting a definition this plugin does not read still keeps its workspace settings. */
    @Test
    void rewriteKeepsSafeExtensionsOfASubclass(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new PipelineCpsScmFlowDefinition(git(), "Jenkinsfile"));
        PipelineAsYamlScmFlowDefinition next = (PipelineAsYamlScmFlowDefinition)
                new ScmFields("https://h/app.git", null, "main", "p.yaml", false, true).toDefinition(job);
        assertNotNull(((GitSCM) next.getYamlJenkinsFileScm())
                .getExtensions()
                .get(hudson.plugins.git.extensions.impl.GitLFSPull.class));
    }

    @Test
    void groovySubclassParsingYamlIsNotGroovy(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new PipelineCpsScmFlowDefinition(git(), "Jenkinsfile"));
        assertNull(ScmFields.read(job));
        job.setDefinition(new PipelineAsYamlScmFlowDefinition("p.yaml", git(), false));
        assertTrue(ScmFields.read(job).yaml());
    }

    @Test
    void matchScmAdoptionComparesTheDefinitionType(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setAdoptionPolicy(AdoptionPolicy.MATCH_SCM);
        job.setDefinition(new PipelineAsYamlScmFlowDefinition("p.yaml", git(), false));
        assertNull(Planner.adoptable(job, desired("p.yaml", true), "app", rs, true));
        assertNotNull(Planner.adoptable(job, desired("p.yaml", false), "app", rs, true), "YAML job, Groovy manifest");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(git(), "p.yaml"));
        assertNotNull(Planner.adoptable(job, desired("p.yaml", true), "app", rs, true), "Groovy job, YAML manifest");
        // a YAML definition saved without a path is a conflict, not an error stopping the scan
        job.setDefinition(new PipelineAsYamlScmFlowDefinition(null, git(), false));
        assertNotNull(Planner.adoptable(job, desired("p.yaml", true), "app", rs, true));
    }

    /** An explicit adoption names the repository as the provider spells it: case-insensitive for GitHub. */
    @Test
    void explicitAdoptionFollowsTheProvidersCaseRule(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setAdoptionPolicy(AdoptionPolicy.EXPLICIT);
        rs.setAdoptions(List.of(new io.jenkins.plugins.rjd.config.ExplicitAdoption("p", "Acme/Tools")));
        assertNull(Planner.adoptable(job, desired("p.yaml", true), "acme/tools", rs, false));
        assertNotNull(Planner.adoptable(job, desired("p.yaml", true), "acme/tools", rs, true), "generic Git");
    }
}
