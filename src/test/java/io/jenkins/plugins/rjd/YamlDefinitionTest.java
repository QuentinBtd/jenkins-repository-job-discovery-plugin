package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.plugins.git.GitSCM;
import io.jenkins.plugins.pipeline.PipelineAsYamlScmFlowDefinition;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.postsync.PostSyncService;
import java.util.List;
import java.util.Map;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;

/** {@code definition: yaml} provisions "Pipeline as YAML from SCM"; Groovy stays the default. */
class YamlDefinitionTest extends LocalSourceTestBase {
    static final String YAML_PIPELINE =
            "pipeline:\n  agent:\n    any:\n  stages:\n    - stage: \"Build\"\n      steps:\n        - echo \"from yaml\"\n";

    static String manifest(String pipelineDefinition) {
        return "version: 1\ndefaults:\n  definition: yaml\nfolders:\n  - path: f\n    pipelines:\n"
                + "      - name: y\n        scriptPath: pipeline.yaml\n"
                + "      - name: g\n        scriptPath: Jenkinsfile\n        definition: " + pipelineDefinition + "\n";
    }

    @Test
    void defaultAndOverrideSelectTheDefinition() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                manifest("groovy"),
                "pipeline.yaml",
                YAML_PIPELINE,
                "Jenkinsfile",
                "echo 'from groovy'"));
        source(s -> {});
        scan();

        WorkflowJob y = job("f/y");
        PipelineAsYamlScmFlowDefinition def =
                assertInstanceOf(PipelineAsYamlScmFlowDefinition.class, y.getDefinition());
        assertEquals("pipeline.yaml", def.getYamlJenkinsFilePath());
        assertEquals(
                repo.toString(),
                ((GitSCM) def.getYamlJenkinsFileScm())
                        .getUserRemoteConfigs()
                        .get(0)
                        .getUrl());
        assertTrue(ManagedJobProperty.owned(y).yaml);
        j.assertLogContains("from yaml", j.buildAndAssertSuccess(y));

        WorkflowJob g = job("f/g");
        assertInstanceOf(CpsScmFlowDefinition.class, g.getDefinition());
        j.assertLogContains("from groovy", j.buildAndAssertSuccess(g));

        // the live YAML checkout is verifiable, and approved only as YAML
        ManagedJobProperty p = ManagedJobProperty.owned(y);
        assertNull(Applier.liveMismatch(y, approved(y, p, true)));
        assertEquals("definition type", Applier.liveMismatch(y, approved(y, p, false)));
    }

    @Test
    void switchingTheDefinitionRewritesTheJob() throws Exception {
        commit(Map.of(".jenkins/config.yaml", manifest("yaml"), "pipeline.yaml", YAML_PIPELINE, "Jenkinsfile", ""));
        source(s -> {});
        scan();
        assertInstanceOf(PipelineAsYamlScmFlowDefinition.class, job("f/g").getDefinition());

        commit(Map.of(".jenkins/config.yaml", manifest("groovy")));
        scan();
        assertInstanceOf(CpsScmFlowDefinition.class, job("f/g").getDefinition());
        assertEquals(false, ManagedJobProperty.owned(job("f/g")).yaml);
    }

    /** Discovery's own automatic build of a new YAML job passes its approval and runs the YAML file. */
    @Test
    void postSyncBuildsANewYamlJob() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                manifest("groovy"),
                "pipeline.yaml",
                YAML_PIPELINE,
                "Jenkinsfile",
                "echo 'from groovy'"));
        source(s -> {
            s.setPostSync(postSync(0, List.of("created"), null));
            s.setTrust(trusted());
        });
        scan();
        WorkflowJob y = job("f/y");
        assertEquals(
                io.jenkins.plugins.rjd.ownership.PostSyncState.Status.SUCCESS,
                ManagedJobProperty.owned(y).postSync.status);
        j.assertLogContains("from yaml", y.getLastBuild());
        assertEquals(
                io.jenkins.plugins.rjd.ownership.PostSyncState.Status.SUCCESS,
                ManagedJobProperty.owned(job("f/g")).postSync.status);
        j.assertLogContains("from groovy", job("f/g").getLastBuild());
    }

    /** A manual change of format alone is drift: reported under REPORT, undone under RECONCILE. */
    @Test
    void formatOnlyEditIsDrift() throws Exception {
        commit(Map.of(".jenkins/config.yaml", manifest("yaml"), "pipeline.yaml", YAML_PIPELINE, "Jenkinsfile", ""));
        io.jenkins.plugins.rjd.config.ReconciliationSettings report =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        report.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(report));
        scan();
        WorkflowJob y = job("f/y");
        PipelineAsYamlScmFlowDefinition def = (PipelineAsYamlScmFlowDefinition) y.getDefinition();
        CpsScmFlowDefinition groovy =
                new CpsScmFlowDefinition(def.getYamlJenkinsFileScm(), def.getYamlJenkinsFilePath());
        groovy.setLightweight(def.isLightweight()); // only the format changes
        y.setDefinition(groovy);

        io.jenkins.plugins.rjd.scan.ScanRecord r = scan();
        assertEquals(1L, r.counts.get("DRIFT_REPORTED"), r.actions.toString());
        assertTrue(r.actions.stream().anyMatch(a -> a.contains("definition type")), r.actions.toString());
        assertInstanceOf(CpsScmFlowDefinition.class, y.getDefinition());

        source(s -> {});
        scan();
        assertInstanceOf(PipelineAsYamlScmFlowDefinition.class, y.getDefinition());
    }

    /** Jenkins binds {@code scm} only for its own definition: a YAML job checks the repository out explicitly. */
    @Test
    void yamlJobsCheckOutExplicitly() throws Exception {
        String remote = repo.toString();
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: f\n    pipelines:\n"
                        + "      - name: scm\n        scriptPath: scm.yaml\n        definition: yaml\n"
                        + "      - name: git\n        scriptPath: git.yaml\n        definition: yaml\n",
                "scm.yaml",
                YAML_PIPELINE.replace("echo \"from yaml\"", "checkout scm"),
                "git.yaml",
                YAML_PIPELINE.replace(
                        "echo \"from yaml\"",
                        "\"git url: '" + remote + "', branch: 'master'\"\n        - \"echo readFile('data.txt')\""),
                "data.txt",
                "payload"));
        source(s -> {});
        scan();
        j.assertLogContains(
                "only available when using",
                j.assertBuildStatus(hudson.model.Result.FAILURE, job("f/scm").scheduleBuild2(0)));
        j.assertLogContains("payload", j.buildAndAssertSuccess(job("f/git")));
    }

    private static PostSyncService.Approved approved(WorkflowJob job, ManagedJobProperty p, boolean yaml) {
        return new PostSyncService.Approved(
                p.remote, p.credentialsId, p.branch, p.scriptPath, yaml, List.of(), job.getFullName());
    }
}
