package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.plugins.git.BranchSpec;
import hudson.plugins.git.GitSCM;
import hudson.plugins.git.UserRemoteConfig;
import io.jenkins.plugins.rjd.config.AdoptionPolicy;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.OrphanedJobAction;
import io.jenkins.plugins.rjd.config.PostSyncParameter;
import io.jenkins.plugins.rjd.config.PostSyncSettings;
import io.jenkins.plugins.rjd.config.ReconciliationSettings;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.Planner;
import io.jenkins.plugins.rjd.postsync.PostSyncService;
import io.jenkins.plugins.rjd.postsync.RepositorySyncCause;
import io.jenkins.plugins.rjd.resolve.DesiredFolder;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import io.jenkins.plugins.rjd.resolve.RepositoryResult;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Shared fixture: one local Git repository behind a source named "local". */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
abstract class LocalSourceTestBase {
    JenkinsRule j;
    GitSampleRepoRule repo;

    @BeforeEach
    void setUp(JenkinsRule j, GitSampleRepoRule repo) throws Exception {
        this.j = j;
        this.repo = repo;
        GitSCM.ALLOW_LOCAL_CHECKOUT = true;
        repo.init();
        repo.git("checkout", "-B", "master");
    }

    void commit(Map<String, String> files) throws Exception {
        for (Map.Entry<String, String> f : files.entrySet()) {
            Path p = repo.getRoot().toPath().resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, f.getValue());
        }
        repo.git("add", "-A");
        repo.git("commit", "--message=update");
    }

    static PostSyncSettings postSync(int quietPeriod, List<String> events, String param) {
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(quietPeriod);
        if (events != null) {
            ps.setEvents(events);
        }
        if (param != null) {
            ps.setParameters(List.of(new PostSyncParameter("p", param)));
        }
        return ps;
    }

    static TrustSettings trusted() {
        return new TrustSettings(true, List.of("master"), List.of("**"));
    }

    ScanRecord scan() throws Exception {
        ScanRecord r = ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        return r;
    }

    static String job(String folder, String name) {
        return job(folder, name, "");
    }

    WorkflowJob job(String path) {
        return j.jenkins.getItemByFullName(path, WorkflowJob.class);
    }

    static void waitFor(java.util.function.BooleanSupplier c) throws InterruptedException {
        for (int i = 0; i < 300 && !c.getAsBoolean(); i++) {
            Thread.sleep(50);
        }
    }

    static String withEnv(String env) {
        return "version: 1\nfolders:\n  - path: f\n    pipelines:\n      - name: p\n        scriptPath: Jenkinsfile\n"
                + "        postSync:\n          parameters:\n            environment: " + env + "\n";
    }

    void source(Consumer<DiscoverySource> c, GitRemote... remotes) {
        DiscoverySource s = new DiscoverySource("local", "git");
        s.setConfigBranch("master");
        List<GitRemote> all = new ArrayList<>(List.of(new GitRemote("app", repo.toString())));
        all.addAll(List.of(remotes));
        s.setRemotes(all);
        c.accept(s);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
    }

    /** Retry as the page shows it now. */
    int retry() throws Exception {
        PostSyncState st =
                j.jenkins.getItemByFullName("f/p", WorkflowJob.class).getProperty(ManagedJobProperty.class).postSync;
        return retry(st.intentId, st.requestId);
    }

    /** Submit a Retry form showing that attempt. */
    int retry(String intent, String attempt) throws Exception {
        return post("postSync?item=f/p&retry=true&intent=" + intent + "&attempt=" + (attempt == null ? "" : attempt));
    }

    int post(String path) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.setRedirectEnabled(false);
        WebRequest req = new WebRequest(
                new java.net.URL(j.getURL(), "manage/repository-job-discovery/" + path), HttpMethod.POST);
        int code = wc.getPage(wc.addCrumb(req)).getWebResponse().getStatusCode();
        return code == 302 ? 200 : code;
    }

    static void git(Path dir, String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(
                "git",
                "-C",
                dir.toString(),
                "-c",
                "user.name=t",
                "-c",
                "user.email=t@t",
                "-c",
                "commit.gpgsign=false",
                "-c",
                "core.hooksPath=/dev/null"));
        cmd.addAll(List.of(args));
        assertEquals(0, new ProcessBuilder(cmd).inheritIO().start().waitFor(), cmd.toString());
    }

    static ScanRecord record(String source, String outcome) {
        ScanRecord r = new ScanRecord();
        r.source = source;
        r.outcome = outcome;
        return r;
    }

    static ReconciliationSettings deleteOrphans() {
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        return rs;
    }

    static PostSyncSettings postSync(String value) {
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        if (value != null) {
            ps.setParameters(List.of(new PostSyncParameter("p", value)));
        }
        return ps;
    }

    RepositoryResult result(String repoName, String folder, String jobPath) {
        RepositoryResult rr = new RepositoryResult("local", repoName);
        rr.status = RepositoryResult.Status.OK;
        rr.folders.add(new DesiredFolder(folder, null, null, false));
        rr.jobs.add(new DesiredJob(
                jobPath,
                null,
                "test",
                repo.toString(),
                null,
                "Jenkinsfile",
                "master",
                "master",
                true,
                false,
                null,
                null,
                false,
                Map.of("enabled", false, "events", List.of(), "parameters", Map.of()),
                "r",
                "jf",
                null,
                "cfg-" + jobPath,
                List.of("master")));
        return rr;
    }

    static ReconciliationSettings policy(OrphanedJobAction orphans, AdoptionPolicy adoption) {
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(orphans);
        rs.setAdoptionPolicy(adoption);
        return rs;
    }

    static String job(String folder, String name, String extra) {
        return "version: 1\nfolders:\n  - path: " + folder + "\n    pipelines:\n      - name: " + name
                + "\n        scriptPath: Jenkinsfile\n" + extra;
    }

    DesiredJob desired(String path, String remote, String branch) {
        return new DesiredJob(
                path,
                null,
                "test",
                remote,
                null,
                "Jenkinsfile",
                branch,
                "master",
                true,
                false,
                null,
                null,
                false,
                Map.of("enabled", false, "events", List.of(), "parameters", Map.of()),
                "r",
                "jf",
                null,
                "cfg",
                List.of("master"));
    }

    RepositoryResult result(String repoName, List<DesiredFolder> folders, List<DesiredJob> jobs) {
        RepositoryResult rr = new RepositoryResult("local", repoName);
        rr.status = RepositoryResult.Status.OK;
        rr.folders.addAll(folders);
        rr.jobs.addAll(jobs);
        return rr;
    }

    Plan plan(List<RepositoryResult> results) {
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        return new Planner(cfg.effective(cfg.getSource("local")), results, null, null, repo -> true).plan();
    }

    void scmDefinition(WorkflowJob job, String remote, String branch) throws Exception {
        job.setDefinition(new CpsScmFlowDefinition(
                new GitSCM(
                        List.of(new UserRemoteConfig(remote, "origin", null, null)),
                        List.of(new BranchSpec("refs/heads/" + branch)),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
    }

    static PostSyncSettings postSync(int quietPeriod) {
        return postSync(quietPeriod, null, null);
    }

    static PostSyncSettings postSync(int quietPeriod, String p) {
        return postSync(quietPeriod, null, p);
    }

    static String folderJob(String folder, String name, String folderKeys) {
        return "version: 1\nfolders:\n  - path: " + folder + "\n" + folderKeys + "    pipelines:\n      - name: " + name
                + "\n        scriptPath: Jenkinsfile\n";
    }

    static RepositorySyncCause cause(String intent, String attempt) {
        return new RepositorySyncCause("local", "app", "master", "r", List.of("created"), intent, attempt, null, null);
    }

    static void schedule(WorkflowJob p, ManagedJobProperty prop, PostSyncService.Request r) {
        try {
            PostSyncService.schedule(p, prop, r);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    String savedConfig() throws Exception {
        return Files.readString(
                j.jenkins.getRootDir().toPath().resolve(RepositoryJobDiscoveryConfiguration.class.getName() + ".xml"));
    }
}
