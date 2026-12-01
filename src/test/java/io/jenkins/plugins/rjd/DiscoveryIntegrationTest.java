package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.ParametersDefinitionProperty;
import hudson.plugins.git.GitSCM;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.postsync.RepositorySyncCause;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class DiscoveryIntegrationTest {
    static final String EX = "examples/repository/";

    JenkinsRule j;
    GitSampleRepoRule repo;

    @BeforeEach
    void setUp(JenkinsRule j, GitSampleRepoRule repo) throws Exception {
        this.j = j;
        this.repo = repo;
        GitSCM.ALLOW_LOCAL_CHECKOUT = true;
        repo.init();
        repo.git("checkout", "-B", "master");
        for (String f : List.of(
                ".jenkins/config.yaml",
                ".jenkins/pipelines/renovate/config.yaml",
                ".jenkins/pipelines/renovate/pipeline.Jenkinsfile",
                ".jenkins/pipelines/backup/pipeline.Jenkinsfile",
                ".jenkins/pipelines/legacy/pipeline.Jenkinsfile")) {
            repo.write(f, Files.readString(Path.of(EX + f)));
        }
        repo.git("add", ".");
        repo.git("commit", "--message=manifest");
        repo.git("checkout", "-b", "develop");
        repo.write(
                ".jenkins/pipelines/deploy/Jenkinsfile",
                Files.readString(Path.of(EX + ".jenkins/pipelines/deploy/Jenkinsfile")));
        repo.git("add", ".");
        repo.git("commit", "--message=deploy only on develop");
        repo.git("checkout", "master");
    }

    void configure(Consumer<DiscoverySource> c) {
        DiscoverySource s = new DiscoverySource("local", "git");
        s.setConfigBranch("master");
        s.setRemotes(List.of(new GitRemote("team/app", repo.toString())));
        c.accept(s);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
    }

    static TrustSettings trusted() {
        return new TrustSettings(true, List.of("master", "develop"), List.of("**"));
    }

    ScanRecord scan() throws Exception {
        ScanRecord r = ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        return r;
    }

    void commit(String path, String content) throws Exception {
        repo.write(path, content);
        repo.git("add", ".");
        repo.git("commit", "--message=change " + path);
    }

    WorkflowJob job(String path) {
        return j.jenkins.getItemByFullName(path, WorkflowJob.class);
    }

    @Test
    void dryRunThenProvisionNativeItems() throws Exception {
        configure(s -> {});
        ScanRecord dry = ScanService.dryRun("local", null);
        assertEquals("SUCCESS", dry.outcome, dry.errors.toString());
        assertEquals(4L, dry.counts.get("CREATE_JOB"));
        assertNull(j.jenkins.getItem("example"), "dry run must not create items");
        assertTrue(j.jenkins.getQueue().isEmpty());

        ScanRecord r = scan();
        assertEquals("SUCCESS", r.outcome, r.errors.toString());
        Folder example = j.jenkins.getItemByFullName("example", Folder.class);
        assertEquals("📁 Example", example.getDisplayName());
        assertEquals("Example pipelines", example.getDescription());

        WorkflowJob deploy = job("example/deploy");
        assertEquals("🚀 Deploy", deploy.getDisplayName());
        CpsScmFlowDefinition def = (CpsScmFlowDefinition) deploy.getDefinition();
        assertTrue(def.isLightweight());
        assertEquals(".jenkins/pipelines/deploy/Jenkinsfile", def.getScriptPath());
        GitSCM scm = (GitSCM) def.getScm();
        assertEquals("refs/heads/develop", scm.getBranches().get(0).getName());
        assertEquals(repo.toString(), scm.getUserRemoteConfigs().get(0).getUrl());
        assertEquals("team/app", deploy.getProperty(ManagedJobProperty.class).repository);

        assertEquals("🤖 Renovate", job("team_run/jenkins/renovate").getDisplayName());
        assertEquals(
                "Automated dependency updates", job("team_run/jenkins/renovate").getDescription());
        assertTrue(job("team_run/jenkins/legacy").isDisabled());
        assertTrue(job("team_run/jenkins/legacy").getProperty(ManagedJobProperty.class).disabledByPlugin);
        assertEquals("🛠️ Team RUN", j.jenkins.getItemByFullName("team_run").getDisplayName());

        // the job runs its Jenkinsfile from the execution branch through lightweight checkout
        WorkflowRun b = j.buildAndAssertSuccess(deploy);
        j.assertLogContains("deploying", b);

        // repeated scans are no-ops: nothing changes, nothing is saved
        long saved = deploy.getConfigFile().getFile().lastModified();
        ScanRecord again = scan();
        assertNull(again.counts.get("UPDATE_JOB"));
        assertNull(again.counts.get("CREATE_JOB"));
        assertEquals(saved, deploy.getConfigFile().getFile().lastModified());
    }

    @Test
    void postSyncBootstrapsParametersAndJenkinsfileTakesOver() throws Exception {
        configure(s -> {
            s.setTrust(trusted());
            io.jenkins.plugins.rjd.config.PostSyncSettings ps = new io.jenkins.plugins.rjd.config.PostSyncSettings();
            ps.setEnabled(true);
            s.setPostSync(ps);
        });
        scan();
        WorkflowJob renovate = job("team_run/jenkins/renovate");
        WorkflowRun first = renovate.getBuildByNumber(1);
        assertNotNull(first, "created job gets exactly one post-sync build");
        assertNull(renovate.getBuildByNumber(2));
        j.assertBuildStatusSuccess(first);
        j.assertLogContains("updatePipelineOnly=true", first);
        j.assertLogContains("[Pipeline] { (Update pipeline)", first);
        j.assertLogNotContains("BUSINESS", first);
        j.assertLogContains("Stage \"Renovate\" skipped due to when conditional", first);
        RepositorySyncCause cause = first.getCause(RepositorySyncCause.class);
        assertEquals(List.of("created"), cause.getReasons());

        // bootstrap released; the Jenkinsfile-owned definition remains, ownership survived the properties step
        List<ParametersDefinitionProperty> pdps = renovate.getAllProperties().stream()
                .filter(p -> p instanceof ParametersDefinitionProperty)
                .map(p -> (ParametersDefinitionProperty) p)
                .toList();
        assertEquals(1, pdps.size());
        assertEquals(
                "Only refresh job properties, skip business stages",
                pdps.get(0).getParameterDefinition("updatePipelineOnly").getDescription());
        ManagedJobProperty p = renovate.getProperty(ManagedJobProperty.class);
        assertNotNull(p);
        assertEquals(PostSyncState.Status.SUCCESS, p.postSync.status);
        assertTrue(p.bootstrappedParameters.isEmpty());

        // jobs without post-sync parameters still build once on creation; disabled jobs never
        assertNull(job("team_run/jenkins/legacy").getLastBuild());

        // unrelated commit: no build
        commit("README.md", "unrelated");
        scan();
        assertNull(renovate.getBuildByNumber(2));

        // watched file changes
        commit(".jenkins/pipelines/renovate/renovate.json", "{}");
        scan();
        assertEquals(
                List.of("watchedFilesChanged"),
                renovate.getBuildByNumber(2).getCause(RepositorySyncCause.class).getReasons());

        // Jenkinsfile changes
        commit(
                ".jenkins/pipelines/renovate/pipeline.Jenkinsfile",
                Files.readString(Path.of(EX + ".jenkins/pipelines/renovate/pipeline.Jenkinsfile")) + "\n// v2\n");
        scan();
        WorkflowRun third = renovate.getBuildByNumber(3);
        assertTrue(third.getCause(RepositorySyncCause.class).getReasons().contains("jenkinsfileChanged"));
        j.assertLogContains("updatePipelineOnly=true", third);
        scan();
        assertNull(renovate.getBuildByNumber(4), "repeated scans do not duplicate");
    }

    @Test
    void untrustedBranchSuppressesAutomaticBuilds() throws Exception {
        configure(s -> {
            s.setTrust(new TrustSettings(true, List.of("main"), List.of("**")));
            io.jenkins.plugins.rjd.config.PostSyncSettings ps = new io.jenkins.plugins.rjd.config.PostSyncSettings();
            ps.setEnabled(true);
            s.setPostSync(ps);
        });
        ScanRecord r = scan();
        assertTrue(r.counts.get("POST_SYNC_SUPPRESSED") > 0);
        assertNull(job("team_run/jenkins/renovate").getLastBuild());
        assertEquals(
                PostSyncState.Status.SUPPRESSED,
                job("team_run/jenkins/renovate").getProperty(ManagedJobProperty.class).postSync.status);

        // once the administrator trusts the branches, the held-back sync runs exactly once
        configure(s -> {
            s.setTrust(trusted());
            io.jenkins.plugins.rjd.config.PostSyncSettings ps = new io.jenkins.plugins.rjd.config.PostSyncSettings();
            ps.setEnabled(true);
            s.setPostSync(ps);
        });
        scan();
        WorkflowRun first = job("team_run/jenkins/renovate").getBuildByNumber(1);
        assertNotNull(first, "suppressed sync replayed after trust was granted");
        assertEquals(
                List.of("created"), first.getCause(RepositorySyncCause.class).getReasons());
        scan();
        assertNull(job("team_run/jenkins/renovate").getBuildByNumber(2), "not replayed twice");
    }

    @Test
    void orphanLifecycleAndFailSafeOnInvalidManifest() throws Exception {
        configure(s -> {});
        scan();
        WorkflowJob backup = job("team_run/jenkins/backup");
        j.buildAndAssertSuccess(job("team_run/jenkins/renovate"));

        // invalid manifest protects everything
        commit(".jenkins/config.yaml", "version: 1\nunknown: true\n");
        ScanRecord bad = scan();
        assertEquals("PARTIAL", bad.outcome);
        assertFalse(job("example/deploy").isDisabled());

        // removing a pipeline from a valid manifest disables it, keeping history
        String manifest = Files.readString(Path.of(EX + ".jenkins/config.yaml"));
        commit(".jenkins/config.yaml", manifest);
        repo.git("rm", "-r", ".jenkins/pipelines/renovate");
        repo.git("commit", "--message=drop renovate");
        ScanRecord r = scan();
        assertEquals(1L, r.counts.get("DISABLE_ORPHAN"), r.actions.toString());
        WorkflowJob renovate = job("team_run/jenkins/renovate");
        assertTrue(renovate.isDisabled());
        assertNotNull(renovate.getBuildByNumber(1), "history preserved");
        assertFalse(backup.isDisabled());

        // returning pipeline is reactivated
        commit(
                ".jenkins/pipelines/renovate/pipeline.Jenkinsfile",
                Files.readString(Path.of(EX + ".jenkins/pipelines/renovate/pipeline.Jenkinsfile")));
        scan();
        assertFalse(renovate.isDisabled());
        assertFalse(renovate.getProperty(ManagedJobProperty.class).orphaned);

        // a manual disable is not undone
        backup.makeDisabled(true);
        scan();
        assertTrue(backup.isDisabled());

        // missing manifest (authoritative absence) orphans all jobs of the repository
        repo.git("rm", ".jenkins/config.yaml");
        repo.git("commit", "--message=opt out");
        ScanRecord gone = scan();
        assertTrue(gone.counts.get("DISABLE_ORPHAN") >= 3, gone.actions.toString());
    }

    @Test
    void ownershipConflictsAdoptionAndDrift() throws Exception {
        // an unrelated existing job at a target path is never overwritten
        Folder example = j.jenkins.createProject(Folder.class, "example");
        WorkflowJob manual = example.createProject(WorkflowJob.class, "deploy");
        manual.setDescription("hand made");
        manual.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition("echo 'manual'", true));
        j.buildAndAssertSuccess(manual);
        configure(s -> {});
        ScanRecord r = scan();
        assertTrue(r.actions.stream().anyMatch(a -> a.startsWith("CONFLICT example/deploy")), r.actions.toString());
        assertNull(manual.getProperty(ManagedJobProperty.class));
        assertEquals("hand made", manual.getDescription());

        // MATCH_SCM adoption keeps the URL, build numbers and history
        manual.setDefinition(new CpsScmFlowDefinition(
                new GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(repo.toString(), "origin", null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("*/develop")),
                        null,
                        null,
                        List.of()),
                ".jenkins/pipelines/deploy/Jenkinsfile"));
        configure(s -> {
            io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                    new io.jenkins.plugins.rjd.config.ReconciliationSettings();
            rs.setAdoptionPolicy(io.jenkins.plugins.rjd.config.AdoptionPolicy.MATCH_SCM);
            s.setReconciliation(rs);
        });
        r = scan();
        assertEquals(1L, r.counts.get("ADOPT_JOB"), r.actions.toString());
        WorkflowJob adopted = job("example/deploy");
        assertEquals(manual, adopted);
        assertNotNull(adopted.getBuildByNumber(1));
        assertEquals("🚀 Deploy", adopted.getDisplayName());
        assertEquals(
                "refs/heads/develop",
                ((GitSCM) ((CpsScmFlowDefinition) adopted.getDefinition()).getScm())
                        .getBranches()
                        .get(0)
                        .getName());

        // drift on an owned field is reconciled; unrelated properties are preserved
        adopted.addProperty(new jenkins.model.BuildDiscarderProperty(new hudson.tasks.LogRotator(1, 1, 1, 1)));
        adopted.setDisplayName("renamed by hand");
        r = scan();
        assertEquals("🚀 Deploy", adopted.getDisplayName());
        assertNotNull(adopted.getProperty(jenkins.model.BuildDiscarderProperty.class));

        // REPORT leaves drift in place
        configure(s -> {
            io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                    new io.jenkins.plugins.rjd.config.ReconciliationSettings();
            rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
            s.setReconciliation(rs);
        });
        adopted.setDisplayName("renamed again");
        r = scan();
        assertEquals("renamed again", adopted.getDisplayName());
        assertEquals(1L, r.counts.get("DRIFT_REPORTED"));

        // another source targeting the same items reports conflicts and does not take ownership
        DiscoverySource other = new DiscoverySource("other", "git");
        other.setConfigBranch("master");
        other.setRemotes(List.of(new GitRemote("team/app", repo.toString())));
        RepositoryJobDiscoveryConfiguration.get()
                .setSources(List.of(RepositoryJobDiscoveryConfiguration.get().getSource("local"), other));
        ScanRecord o = ScanService.scan("other", null, false, "test");
        assertTrue(o.counts.get("CONFLICT") >= 4, o.actions.toString());
        assertEquals("local", adopted.getProperty(ManagedJobProperty.class).source);
    }
}
