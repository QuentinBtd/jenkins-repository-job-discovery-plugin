package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.XmlFile;
import hudson.model.CauseAction;
import hudson.model.ChoiceParameterDefinition;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Queue;
import hudson.model.Saveable;
import hudson.model.listeners.SaveableListener;
import hudson.model.queue.QueueListener;
import hudson.plugins.git.BranchSpec;
import hudson.plugins.git.GitSCM;
import hudson.plugins.git.UserMergeOptions;
import hudson.plugins.git.UserRemoteConfig;
import hudson.plugins.git.extensions.impl.PreBuildMerge;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.DriftPolicy;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.PostSyncSettings;
import io.jenkins.plugins.rjd.config.ReconciliationSettings;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.RepositorySelection;
import io.jenkins.plugins.rjd.config.SelectionMode;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.manifest.Manifest;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.PlanAction;
import io.jenkins.plugins.rjd.plan.Planner;
import io.jenkins.plugins.rjd.postsync.ApprovalAction;
import io.jenkins.plugins.rjd.postsync.ParameterBinder;
import io.jenkins.plugins.rjd.postsync.PostSyncService;
import io.jenkins.plugins.rjd.postsync.RepositorySyncCause;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.gitclient.MergeCommand;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Post-sync builds in the queue: scheduling, trust, replacement and cancellation. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class PostSyncQueueTest extends LocalSourceTestBase {
    /** Removing the repository's Git remote while its build waits stops the build. */
    @Test
    void removedRemoteStopsQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(3, null, null));
            s.setTrust(trusted());
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        source(s -> {
            s.setPostSync(postSync(3, null, null));
            s.setTrust(trusted());
            s.setRemotes(List.of(new GitRemote("other", "https://git.example.com/other.git")));
        });
        waitFor(() -> j.jenkins.getQueue().getItems(p).isEmpty());
        j.waitUntilNoActivity();
        assertNull(p.getLastBuild());
        assertTrue(p.getProperty(ManagedJobProperty.class).postSync.message.contains("no longer declared"));
    }

    /** With a manual edit kept (REPORT), Jenkinsfile A -> B -> A still builds the revert. */
    @Test
    void revertIsBuiltDespiteKeptManualEdit() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'A'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setDriftPolicy(DriftPolicy.REPORT);
        source(s -> {
            s.setPostSync(postSync(0, List.of("jenkinsfileChanged"), null));
            s.setTrust(trusted());
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = job("f/p");
        p.setDescription("manual note");
        commit(Map.of("Jenkinsfile", "echo 'B'"));
        scan();
        assertNotNull(p.getBuildByNumber(1), "B built");
        commit(Map.of("Jenkinsfile", "echo 'A'"));
        ScanRecord r = scan();
        assertNotNull(p.getBuildByNumber(2), "revert to A built: " + r.actions);
        j.assertLogContains("A", p.getBuildByNumber(2));
        assertEquals("manual note", p.getDescription());
    }

    /** A rejected parameter value never appears in the job state, scan errors or the status page. */
    @Test
    void rejectedParameterValueIsNotExposed() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setTrust(trusted()));
        scan();
        WorkflowJob p = job("f/p");
        p.addProperty(new ParametersDefinitionProperty(new ChoiceParameterDefinition("p", new String[] {"a"}, null)));
        source(s -> {
            s.setPostSync(postSync(0, null, "s3cr3t-value"));
            s.setTrust(trusted());
        });
        ScanRecord r = scan();
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.BIND_ERROR, st.status);
        assertFalse(st.message.contains("s3cr3t"), st.message);
        ScanRecord again = scan(); // nothing changed: still not runnable
        assertEquals("PARTIAL", again.outcome, again.actions.toString());
        assertFalse(String.join("\n", again.actions).contains("s3cr3t"), again.actions.toString());
        assertEquals(409, post("postSync?item=f/p"), "a manual build that queued nothing is not a success");
        assertFalse(String.join("\n", r.errors).contains("s3cr3t"), r.errors.toString());
        String page = j.createWebClient()
                .goTo("manage/repository-job-discovery/")
                .getWebResponse()
                .getContentAsString();
        assertFalse(page.contains("s3cr3t"));
    }

    /** A job disabled by hand holds its build back quietly and gets it once re-enabled. */
    @Test
    void manuallyDisabledJobHoldsItsBuildBack() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        io.jenkins.plugins.rjd.config.PostSyncSettings ps = new io.jenkins.plugins.rjd.config.PostSyncSettings();
        ps.setEnabled(true);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(1, p.getLastBuild().getNumber());
        p.makeDisabled(true);
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        scan();
        assertEquals(PostSyncState.Status.SUPPRESSED, p.getProperty(ManagedJobProperty.class).postSync.status);
        ScanRecord again = scan();
        assertEquals("SUCCESS", again.outcome, again.errors + " " + again.actions);
        assertEquals(1, p.getLastBuild().getNumber());
        p.makeDisabled(false);
        scan();
        assertEquals(2, p.getLastBuild().getNumber(), "held-back build runs once re-enabled");
    }

    /** An operator's build queued between a scan's job update and its enqueue is kept; the older request yields. */
    @Test
    void operatorBuildBetweenUpdateAndEnqueueIsKept() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        source(s -> {
            s.setPostSync(postSync(null));
            s.setTrust(trusted());
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(1, p.getLastBuild().getNumber());
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        ManualOnUpdate.job = p;
        ScanRecord r;
        try {
            r = ScanService.scan("local", null, false, "test"); // not scan(): the manual build waits an hour
        } finally {
            ManualOnUpdate.job = null;
        }
        assertEquals("manual-between", p.getProperty(ManagedJobProperty.class).postSync.intentId, r.actions.toString());
        assertEquals(1, j.jenkins.getQueue().getItems(p).size(), "the operator's build is still queued");
        assertEquals(1, p.getLastBuild().getNumber(), "the older automatic request did not run instead");
    }

    /** The same, for a request the scan holds back: the operator's build is not overwritten by the older one. */
    @Test
    void operatorBuildBetweenUpdateAndSuppressionIsKept() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        source(s -> {
            s.setPostSync(postSync(null));
            s.setTrust(new TrustSettings(false, List.of("master"), List.of("**"))); // automatic builds held back
        });
        scan();
        WorkflowJob p = job("f/p");
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        ManualOnUpdate.job = p;
        ScanRecord r;
        try {
            r = ScanService.scan("local", null, false, "test");
        } finally {
            ManualOnUpdate.job = null;
        }
        assertEquals("manual-between", p.getProperty(ManagedJobProperty.class).postSync.intentId, r.actions.toString());
        assertEquals(1, j.jenkins.getQueue().getItems(p).size(), "the operator's build is still queued");
    }

    @org.jvnet.hudson.test.TestExtension
    public static class ManualOnUpdate extends hudson.model.listeners.SaveableListener {
        static volatile WorkflowJob job;

        @Override
        public void onChange(hudson.model.Saveable o, XmlFile file) {
            WorkflowJob p = job;
            if (o == p) {
                job = null; // the scan's job update was saved; its enqueue has not happened yet
                try {
                    PostSyncService.schedule(
                            p,
                            p.getProperty(ManagedJobProperty.class),
                            new PostSyncService.Request(
                                    "local",
                                    "app",
                                    "master",
                                    "r",
                                    List.of("manual"),
                                    "manual-between",
                                    Map.of(),
                                    3600,
                                    null,
                                    false,
                                    null));
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
        }
    }

    /** With automatic post-sync off, an operator's queued build survives an unrelated job update. */
    @Test
    void manualBuildSurvivesAnUpdateWhilePostSyncIsOff() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        io.jenkins.plugins.rjd.config.PostSyncSettings off = new io.jenkins.plugins.rjd.config.PostSyncSettings();
        off.setEnabled(false);
        off.setQuietPeriod(3600);
        source(s -> {
            s.setPostSync(off);
            s.setTrust(trusted());
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(200, post("postSync?item=f/p"));
        assertNotNull(j.jenkins.getQueue().getItem(p), "the manual build waits in its quiet period");
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        description: changed\n")));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertEquals("changed", p.getDescription(), r.errors.toString());
        assertNotNull(j.jenkins.getQueue().getItem(p), "kept");
        assertEquals(PostSyncState.Status.QUEUED, p.getProperty(ManagedJobProperty.class).postSync.status);
    }

    /** Under REPORT, a dry run already shows the build that a manual script path change holds back. */
    @Test
    void dryRunShowsALiveMismatchAsSuppressed() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'", "other/Jenkinsfile", "echo 'o'"));
        source(s -> {
            s.setPostSync(postSync(null));
            s.setTrust(trusted());
            ReconciliationSettings rs = new ReconciliationSettings();
            rs.setDriftPolicy(DriftPolicy.REPORT);
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(1, p.getLastBuild().getNumber());
        p.setDefinition(
                new CpsScmFlowDefinition(((CpsScmFlowDefinition) p.getDefinition()).getScm(), "other/Jenkinsfile"));
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        ScanRecord dry = ScanService.scan("local", null, true, "test");
        assertTrue(
                dry.actions.stream().anyMatch(a -> a.startsWith("POST_SYNC_SUPPRESSED f/p")), dry.actions.toString());
        assertTrue(dry.actions.stream().noneMatch(a -> a.startsWith("POST_SYNC f/p")), dry.actions.toString());
        scan();
        assertEquals(1, p.getLastBuild().getNumber());
    }

    /** Turning post-sync off cancels the automatic build still waiting in its quiet period. */
    @Test
    void turningPostSyncOffCancelsTheQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        source(s -> {
            s.setPostSync(postSync(3600));
            s.setTrust(trusted());
        });
        ScanService.scan("local", null, false, "test"); // not scan(): the build waits an hour in the queue
        WorkflowJob p = job("f/p");
        assertNotNull(j.jenkins.getQueue().getItem(p), "the creation build is queued");
        io.jenkins.plugins.rjd.config.PostSyncSettings off = new io.jenkins.plugins.rjd.config.PostSyncSettings();
        off.setEnabled(false);
        source(s -> {
            s.setPostSync(off);
            s.setTrust(trusted());
        });
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertNull(j.jenkins.getQueue().getItem(p), r.errors + " " + r.actions);
        assertEquals(PostSyncState.Status.CANCELLED, p.getProperty(ManagedJobProperty.class).postSync.status);
    }

    /** Removing disabled: true re-enables the job and runs its build in the same scan. */
    @Test
    void manifestReenableBuildsInTheSameScan() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        source(s -> {
            s.setPostSync(postSync(null));
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(1, p.getLastBuild().getNumber());
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        disabled: true\n")));
        scan();
        assertTrue(p.isDisabled());
        commit(Map.of(".jenkins/config.yaml", job("f", "p")));
        ScanRecord r = scan();
        assertFalse(p.isDisabled());
        assertEquals(2, p.getLastBuild().getNumber(), r.actions.toString());
    }

    /** A case-only rename keeps the request's identity (Jenkins names ignore case). */
    @Test
    void caseOnlyRenameKeepsTheRequest() {
        assertEquals(
                Planner.intent("team/Deploy", "c", "j", "w", ""), Planner.intent("team/deploy", "c", "j", "w", ""));
    }

    /** A queued build replaced by a newer request (parameters changed) is cancelled: only the new one runs. */
    @Test
    void replacedQueuedBuildIsCancelled() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, prop.postSync.message);
        long first = prop.postSync.queueId;
        commit(Map.of(".jenkins/config.yaml", withEnv("production")));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, r.actions.toString());
        assertTrue(
                j.jenkins.getQueue().getItem(first) instanceof hudson.model.Queue.LeftItem left && left.isCancelled(),
                "the staging build no longer waits");
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        Thread.sleep(500); // the cancellation is recorded off the queue lock: it must not touch the new attempt
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status);
        j.jenkins.getQueue().clear();
    }

    /** An operator's post-sync request replaces a queued automatic one: only the operator's waits to run. */
    @Test
    void operatorRequestReplacesQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        long first = prop.postSync.queueId;
        io.jenkins.plugins.rjd.postsync.PostSyncService.schedule(
                p,
                prop,
                new io.jenkins.plugins.rjd.postsync.PostSyncService.Request(
                        prop.source,
                        prop.repository,
                        prop.branch,
                        prop.executionRevision,
                        List.of("manual"),
                        "manual-intent",
                        Map.of("environment", "production"),
                        3600,
                        null,
                        false,
                        null));
        assertTrue(
                j.jenkins.getQueue().getItem(first) instanceof hudson.model.Queue.LeftItem left && left.isCancelled(),
                "the automatic build no longer waits");
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        j.jenkins.getQueue().clear();
    }

    /** A parameter removed while a first automatic build waits: the build would lose its value, so it never starts. */
    @Test
    void firstRequestRefusedWhenParametersChangeWhileQueued() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(2);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        p.removeProperty(hudson.model.ParametersDefinitionProperty.class);
        long deadline = System.currentTimeMillis() + 30_000;
        while (!j.jenkins.getQueue().getItems(p).isEmpty() && System.currentTimeMillis() < deadline) {
            Thread.sleep(200);
        }
        j.waitUntilNoActivity();
        assertNull(p.getLastBuild(), "the build never ran without its parameter");
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.BIND_ERROR, st.status, st.message);
    }

    /** A replacement that fails to bind its parameters still replaces, and cancels, the queued build. */
    @Test
    void replacementWithBindErrorCancelsQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        long first = prop.postSync.queueId;
        p.removeProperty(hudson.model.ParametersDefinitionProperty.class);
        p.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.BooleanParameterDefinition("environment", false, null)));
        PostSyncState st = io.jenkins.plugins.rjd.postsync.PostSyncService.schedule(
                p,
                prop,
                new io.jenkins.plugins.rjd.postsync.PostSyncService.Request(
                        prop.source,
                        prop.repository,
                        prop.branch,
                        prop.executionRevision,
                        List.of("manual"),
                        "manual-intent",
                        Map.of("environment", "production"),
                        3600,
                        null,
                        false,
                        null));
        assertEquals(PostSyncState.Status.BIND_ERROR, st.status, st.message);
        assertTrue(
                j.jenkins.getQueue().getItem(first) instanceof hudson.model.Queue.LeftItem left && left.isCancelled(),
                "the replaced build no longer waits");
    }

    /** A kept orphan (KEEP) withdraws its approved build; once declared again, a new change dispatches. */
    @Test
    void keptOrphanRefusesItsQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(io.jenkins.plugins.rjd.config.OrphanedJobAction.KEEP);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(trusted());
            s.setReconciliation(rs);
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        Queue.Item item = j.jenkins.getQueue().getItem(prop.postSync.queueId);
        assertNotNull(item);
        var dispatcher = hudson.ExtensionList.lookupSingleton(
                io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.class);
        assertNull(dispatcher.canRun(item), "dispatchable while declared");

        // still selected, same remote: only the scan's orphan decision tells the dispatcher
        commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertTrue(r.actions.stream().anyMatch(a -> a.startsWith("MARK_ORPHAN f/p")), r.actions.toString());
        assertTrue(prop.orphaned);
        assertFalse(p.isDisabled(), "KEEP leaves the job enabled");
        // withdrawn by the scan itself: clearing the unsealed mark (a config.xml post) has nothing left to revive
        assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "cancelled when marked");
        assertEquals(PostSyncState.Status.CANCELLED, prop.postSync.status);
        assertTrue(prop.postSync.message.contains("orphan"), prop.postSync.message);
        var blocked = dispatcher.canRun(item);
        assertNotNull(blocked, "refused, should a stop have left it queued");
        assertTrue(
                ScanService.scan("local", null, false, "test").actions.stream()
                        .anyMatch(a -> a.startsWith("RETAIN_ORPHAN f/p")),
                "marked once");

        commit(Map.of(".jenkins/config.yaml", job("f", "p")));
        r = ScanService.scan("local", null, false, "test");
        assertFalse(prop.orphaned, r.actions.toString());
        assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "the withdrawn build is not replayed");
        commit(Map.of("Jenkinsfile", "echo 'y'"));
        r = ScanService.scan("local", null, false, "test");
        List<Queue.Item> queued = j.jenkins.getQueue().getItems(p);
        assertEquals(1, queued.size(), r.actions.toString());
        assertNull(dispatcher.canRun(queued.get(0)), "dispatchable again");
        j.jenkins.getQueue().cancel(queued.get(0)); // not left waiting out its quiet period at teardown
    }

    /** After a restart, a queued build whose request was replaced (cancel never ran) is refused at dispatch. */
    @Test
    void supersededQueuedBuildIsRejectedAtDispatch() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        hudson.model.Queue.Item item = j.jenkins.getQueue().getItem(prop.postSync.queueId);
        synchronized (prop) { // the replacement was saved, the controller stopped before cancelling the old item
            PostSyncState newer = prop.postSync.copy();
            newer.intentId = "newer";
            newer.queueId = -1;
            prop.postSync = newer;
        }
        var dispatcher = hudson.ExtensionList.lookupSingleton(
                io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.class);
        assertNotNull(dispatcher.canRun(item), "refused");
        for (int i = 0; i < 100 && !j.jenkins.getQueue().getItems(p).isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "cancelled");
        assertEquals("newer", prop.postSync.intentId);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, "the current request is untouched");
    }

    /** The dispatch-time cancel rechecks the live state: rollbacks and later merges keep the item. */
    @Test
    void supersededCancelRechecksLiveState() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        long id = prop.postSync.queueId;
        var dispatcher = hudson.ExtensionList.lookupSingleton(
                io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.class);
        PostSyncState original = prop.postSync;

        // 1. the replacement seen at dispatch is rolled back (failed save) before the cancel runs
        synchronized (prop) { // the cancel waits for this lock
            PostSyncState newer = original.copy();
            newer.intentId = "newer";
            prop.postSync = newer;
            assertNotNull(dispatcher.canRun(j.jenkins.getQueue().getItem(id)));
            prop.postSync = original;
        }
        // the callback canRun scheduled, run here so its decision is checked, not its timing
        io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.cancelIfSuperseded(p, id);
        assertFalse(j.jenkins.getQueue().getItem(id) instanceof hudson.model.Queue.LeftItem, "kept after rollback");

        // 2. a user's request merged into the item after the check
        synchronized (prop) {
            PostSyncState newer = original.copy();
            newer.intentId = "newer";
            prop.postSync = newer;
            hudson.model.Queue.Item item = j.jenkins.getQueue().getItem(id);
            assertNotNull(dispatcher.canRun(item));
            new hudson.model.CauseAction(new hudson.model.Cause.UserIdCause()).foldIntoExisting(item, p, List.of());
        }
        io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.cancelIfSuperseded(p, id);
        assertFalse(j.jenkins.getQueue().getItem(id) instanceof hudson.model.Queue.LeftItem, "kept for the user");
        j.jenkins.getQueue().clear();

        // 3. an older attempt of the current intent is not the current attempt either
        hudson.model.Queue.Item old = j.jenkins
                .getQueue()
                .schedule2(
                        p,
                        3600,
                        List.of(new hudson.model.CauseAction(new io.jenkins.plugins.rjd.postsync.RepositorySyncCause(
                                "local",
                                "app",
                                "master",
                                "r",
                                List.of("created"),
                                original.intentId,
                                "first-attempt",
                                null,
                                null))))
                .getItem();
        synchronized (prop) {
            prop.postSync = original.copy();
            prop.postSync.requestId = "second-attempt";
        }
        assertNotNull(dispatcher.canRun(old), "older attempt of the same intent");
        for (int i = 0; i < 100 && !j.jenkins.getQueue().getItems(p).isEmpty(); i++) {
            Thread.sleep(20);
        }
        assertTrue(j.jenkins.getQueue().getItems(p).isEmpty());
    }

    /** A request replaced while it was being enqueued (no queue ID recorded yet) is cancelled by its own thread. */
    @Test
    void requestReplacedWhileEnqueuingIsCancelled() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ReplaceOnEnqueue.enabled = true;
        try {
            ScanService.scan("local", null, false, "test");
        } finally {
            ReplaceOnEnqueue.enabled = false;
        }
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals("newer", p.getProperty(ManagedJobProperty.class).postSync.intentId);
        assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "the replaced request does not wait to run");
    }

    /** Stands in for a scan that replaces the attempt between its save and the recording of its queue ID. */
    @TestExtension("requestReplacedWhileEnqueuingIsCancelled")
    public static class ReplaceOnEnqueue extends hudson.model.queue.QueueListener {
        static volatile boolean enabled;

        @Override
        public void onEnterWaiting(hudson.model.Queue.WaitingItem wi) {
            if (enabled && wi.task instanceof WorkflowJob job) {
                ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
                synchronized (p) {
                    PostSyncState newer = new PostSyncState();
                    newer.intentId = "newer";
                    newer.status = PostSyncState.Status.SCHEDULING;
                    p.postSync = newer;
                }
            }
        }
    }

    /** A replaced queued build that Jenkins merged with another request is kept: that request must still run. */
    @Test
    void replacedQueuedBuildMergedWithAnotherRequestIsKept() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        long first = p.getProperty(ManagedJobProperty.class).postSync.queueId;
        hudson.model.Queue.Item item = j.jenkins.getQueue().getItem(first);
        // as Jenkins does when it merges an equal request into the waiting item
        new hudson.model.CauseAction(new hudson.model.Cause.UserIdCause()).foldIntoExisting(item, p, List.of());
        commit(Map.of(".jenkins/config.yaml", withEnv("production")));
        ScanService.scan("local", null, false, "test");
        assertFalse(j.jenkins.getQueue().getItem(first) instanceof hudson.model.Queue.LeftItem, "still waiting");
        j.jenkins.getQueue().clear();
    }

    /** An orphan (KEEP) keeps a queued item Jenkins merged with an operator's request, and it still dispatches. */
    @Test
    void orphanKeepsMergedOperatorRequest() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(io.jenkins.plugins.rjd.config.OrphanedJobAction.KEEP);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(trusted());
            s.setReconciliation(rs);
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        long id = p.getProperty(ManagedJobProperty.class).postSync.queueId;
        new CauseAction(new hudson.model.Cause.UserIdCause())
                .foldIntoExisting(j.jenkins.getQueue().getItem(id), p, List.of());
        commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertTrue(p.getProperty(ManagedJobProperty.class).orphaned, r.actions.toString());
        Queue.Item item = j.jenkins.getQueue().getItem(id);
        assertFalse(item instanceof Queue.LeftItem, "still waiting");
        var dispatcher = hudson.ExtensionList.lookupSingleton(
                io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.class);
        assertNull(dispatcher.canRun(item), "the operator's request still runs");
        j.jenkins.getQueue().clear();
    }

    /** A job already marked orphaned next to a queued automatic attempt (a restored config.xml) still withdraws it. */
    @Test
    void premarkedOrphanStillWithdrawsItsQueuedBuild() throws Exception {
        premarkedOrphanWithdraws(io.jenkins.plugins.rjd.config.OrphanedJobAction.KEEP, "MARK_ORPHAN f/p");
    }

    /** The same under DISABLE, with the restored configuration also disabled. */
    @Test
    void premarkedDisabledOrphanStillWithdrawsItsQueuedBuild() throws Exception {
        premarkedOrphanWithdraws(io.jenkins.plugins.rjd.config.OrphanedJobAction.DISABLE, "DISABLE_ORPHAN f/p");
    }

    private void premarkedOrphanWithdraws(io.jenkins.plugins.rjd.config.OrphanedJobAction policy, String action)
            throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(policy);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(trusted());
            s.setReconciliation(rs);
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        prop.orphaned = true; // not sealed: carried by a restored configuration
        if (policy == io.jenkins.plugins.rjd.config.OrphanedJobAction.DISABLE) {
            p.setDisabled(true); // as restored: makeDisabled would also cancel the queued build
        }
        commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertTrue(r.actions.stream().anyMatch(a -> a.startsWith(action)), r.actions.toString());
        assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "withdrawn");
        assertEquals(PostSyncState.Status.CANCELLED, prop.postSync.status);
    }

    /** A job disabled as an orphan whose parameters were fixed meanwhile builds in the scan declaring it again. */
    @Test
    void returningOrphanRunsTheRequestItsFixedParametersNowBind() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setTrust(trusted()));
        scan();
        WorkflowJob p = job("f/p");
        p.addProperty(new ParametersDefinitionProperty(new ChoiceParameterDefinition("p", new String[] {"a"}, null)));
        java.util.function.Consumer<DiscoverySource> base = s -> {
            s.setPostSync(postSync(0, null, "z"));
            s.setTrust(trusted());
        };
        source(base);
        scan();
        assertEquals(PostSyncState.Status.BIND_ERROR, p.getProperty(ManagedJobProperty.class).postSync.status);
        source(base.andThen(
                s -> s.setRepositories(new RepositorySelection(SelectionMode.ALL, List.of(), List.of("app")))));
        ScanRecord r = scan();
        assertTrue(p.isDisabled(), "disabled as an orphan: " + r.actions);
        p.removeProperty(ParametersDefinitionProperty.class);
        p.addProperty(
                new ParametersDefinitionProperty(new ChoiceParameterDefinition("p", new String[] {"a", "z"}, null)));
        source(base);
        r = scan();
        assertEquals("SUCCESS", r.outcome, r.errors + " " + r.actions);
        assertFalse(p.isDisabled());
        assertNotNull(p.getLastBuild(), r.actions.toString());
    }

    /** A failed save rolls the fingerprints back and does not trigger the planned build. */
    @Test
    void failedSaveDoesNotBuildAndIsRetried() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync("1"));
            s.setTrust(new TrustSettings(true, List.of("**"), List.of("**")));
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(1, p.getLastBuild().getNumber());
        String applied = p.getProperty(ManagedJobProperty.class).lastAppliedHash;
        source(s -> {
            s.setPostSync(postSync("2")); // configurationChanged
            s.setTrust(new TrustSettings(true, List.of("**"), List.of("**")));
        });
        File dir = p.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            ScanRecord r = scan();
            assertTrue(r.errors.stream().anyMatch(e -> e.contains("UPDATE_JOB failed")), r.errors.toString());
            assertEquals(1, p.getLastBuild().getNumber(), "no build after a failed save");
            assertEquals(applied, p.getProperty(ManagedJobProperty.class).lastAppliedHash, "rolled back");
        } finally {
            dir.setWritable(true);
        }
        scan();
        assertEquals(2, p.getLastBuild().getNumber(), "retried by the next scan");
    }

    /** A full checkout with a pre-build merge is not treated as the approved branch. */
    @Test
    void preBuildMergeSuppressesAutomaticBuilds() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        source(s -> {
            s.setPostSync(postSync(null));
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
            s.setLightweight(false);
            ReconciliationSettings rs = new ReconciliationSettings();
            rs.setDriftPolicy(DriftPolicy.REPORT);
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(1, p.getLastBuild().getNumber());
        GitSCM merged = new GitSCM(
                List.of(new UserRemoteConfig(
                        repo.toString(), "origin", "+refs/heads/master:refs/remotes/origin/master", null)),
                List.of(new BranchSpec("refs/heads/master")),
                null,
                null,
                List.of(new PreBuildMerge(
                        new UserMergeOptions("origin", "other", "default", MergeCommand.GitPluginFastForwardMode.FF))));
        CpsScmFlowDefinition def = new CpsScmFlowDefinition(merged, "Jenkinsfile");
        def.setLightweight(false);
        p.setDefinition(def);
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        ScanRecord r = scan();
        assertEquals(1, p.getLastBuild().getNumber(), r.errors.toString());
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.SUPPRESSED, st.status);
        assertTrue(st.message.contains("PreBuildMerge"), st.message);
    }

    /** Two requests merged into one queue item: the current one is found among all causes. */
    @Test
    void mergedRequestsAreRecognized() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob p = job("f/p");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        synchronized (prop) {
            PostSyncState st = new PostSyncState();
            st.intentId = "B";
            st.status = PostSyncState.Status.QUEUED;
            prop.postSync = st;
            p.save();
        }
        RepositorySyncCause a =
                new RepositorySyncCause("local", "app", "master", "r1", List.of("created"), "A", null, null, null);
        RepositorySyncCause b = new RepositorySyncCause(
                "local", "app", "master", "r2", List.of("configurationChanged"), "B", null, null, null);
        p.scheduleBuild2(3600, new CauseAction(a, b));
        PostSyncService.recover(p, prop, null);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, "found in the merged queue item");
        j.jenkins.getQueue().clear();
        // the merged build completes: B is the one recorded
        synchronized (prop) {
            prop.postSync.status = PostSyncState.Status.QUEUED;
            prop.postSync.queueId = -1;
        }
        j.assertBuildStatusSuccess(p.scheduleBuild2(0, new CauseAction(a, b)));
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status);
        assertEquals("B", prop.lastSuccessfulPostSyncHash);
    }

    /** A source that lost a creation race never writes its suppressed state onto the winner's job. */
    @Test
    void losingSourceDoesNotOverwriteState() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob p = job("f/p");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        PostSyncState winner = new PostSyncState();
        winner.intentId = "winner";
        winner.status = PostSyncState.Status.QUEUED;
        prop.postSync = winner;
        Plan plan = new Plan();
        plan.actions.add(new PlanAction(
                PlanAction.Type.POST_SYNC_SUPPRESSED,
                "f/p",
                "app",
                "untrusted",
                null,
                null,
                List.of("created"),
                "loser"));
        new Applier("other").apply(plan);
        assertEquals("winner", prop.postSync.intentId);
    }

    /** The job save that consumes a change already contains the pending build request. */
    @Test
    void pendingRequestIsSavedWithTheJobUpdate() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = postSync(null);
        ps.setQuietPeriod(3600);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("**"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        assertNotNull(FirstOwnedSave.content, "observed the save that attached ownership");
        assertTrue(FirstOwnedSave.content.contains("<lastAppliedHash>"), FirstOwnedSave.content);
        assertTrue(FirstOwnedSave.content.contains("<message>pending</message>"), "pending request in the same save");
        assertTrue(FirstOwnedSave.content.contains("<status>SCHEDULING</status>"));
        assertEquals(0, FirstOwnedSave.queuedAtThatTime, "saved before the enqueue");
    }

    @TestExtension("pendingRequestIsSavedWithTheJobUpdate")
    public static class FirstOwnedSave extends SaveableListener {
        static volatile String content;
        static volatile int queuedAtThatTime = -1;

        @Override
        public void onChange(Saveable o, XmlFile file) {
            if (content != null
                    || !(o instanceof WorkflowJob job)
                    || !job.getFullName().equals("f/p")) {
                return;
            }
            try {
                String xml = file.asString();
                if (xml.contains("<lastAppliedHash>")) {
                    content = xml;
                    queuedAtThatTime =
                            hudson.model.Queue.getInstance().getItems(job).size();
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** The dispatch-time remote lookup follows every change of the remote list. */
    @Test
    void remoteLookupFollowsTheConfiguration() {
        var git = new io.jenkins.plugins.rjd.scm.GitProviderAdapter();
        DiscoverySource s = new DiscoverySource("idx", "git");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://a.example.com/app")));
        assertEquals("https://a.example.com/app", git.currentCheckoutRemote(s, "app"));
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://b.example.com/app")));
        assertEquals("https://b.example.com/app", git.currentCheckoutRemote(s, "app"), "changed remote");
        s.setRemotes(List.of(
                new io.jenkins.plugins.rjd.config.GitRemote("app", "https://b.example.com/app"),
                new io.jenkins.plugins.rjd.config.GitRemote("/app/", "https://c.example.com/app")));
        assertNull(git.currentCheckoutRemote(s, "app"), "ambiguous");
        s.setRemotes(List.of());
        assertNull(git.currentCheckoutRemote(s, "app"), "removed");
        // The same duplicate is refused when saving, so it never stops a whole source's scans
        s.setRemotes(List.of(
                new io.jenkins.plugins.rjd.config.GitRemote("app", "https://b.example.com/app"),
                new io.jenkins.plugins.rjd.config.GitRemote("/app/", "https://c.example.com/app")));
        assertTrue(RepositoryJobDiscoveryConfiguration.validateSources(List.of(s)).stream()
                .anyMatch(e -> e.contains("is declared more than once")));
    }

    /** An index of a replaced remote list, stored late by a racing lookup, is never used. */
    @Test
    void staleRemoteIndexIsNeverUsed() throws Exception {
        var git = new io.jenkins.plugins.rjd.scm.GitProviderAdapter();
        DiscoverySource s = new DiscoverySource("race", "git");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://old.example.com/app")));
        assertEquals("https://old.example.com/app", git.currentCheckoutRemote(s, "app"));
        java.lang.reflect.Field f = DiscoverySource.class.getDeclaredField("remoteIndex");
        f.setAccessible(true);
        Object oldIndex = f.get(s);
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://new.example.com/app")));
        f.set(s, oldIndex); // the lookup that started on the old list finishes after the replacement
        assertEquals("https://new.example.com/app", git.currentCheckoutRemote(s, "app"));
    }

    /** A request held back by trust policy is saved in the job save that consumes the change. */
    @Test
    void suppressedRequestIsSavedWithTheJobUpdate() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", ""), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(false, List.of("**"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        assertNotNull(FirstSuppressedSave.content);
        assertTrue(FirstSuppressedSave.content.contains("<status>SUPPRESSED</status>"), FirstSuppressedSave.content);
    }

    @TestExtension("suppressedRequestIsSavedWithTheJobUpdate")
    public static class FirstSuppressedSave extends SaveableListener {
        static volatile String content;

        @Override
        public void onChange(Saveable o, XmlFile file) {
            if (content == null
                    && o instanceof WorkflowJob job
                    && job.getFullName().equals("f/p")) {
                try {
                    String xml = file.asString();
                    if (xml.contains("<lastAppliedHash>")) {
                        content = xml;
                    }
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    }

    /** A queue cancellation never waits for the job-property lock (deadlock with a disabling scan). */
    @Test
    void cancellationDoesNotWaitForThePropertyLock() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(3600, null, null));
            s.setTrust(trusted());
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (prop) {
                held.countDown();
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                    // test thread
                }
            }
        });
        holder.start();
        held.await();
        long start = System.nanoTime();
        j.jenkins.getQueue().cancel(p); // the queue lock is held while listeners run
        long ms = (System.nanoTime() - start) / 1_000_000;
        release.countDown();
        holder.join();
        assertTrue(ms < 1000, "cancellation returned without the property lock: " + ms + " ms");
        waitFor(() -> prop.postSync.status == PostSyncState.Status.CANCELLED);
        assertEquals(PostSyncState.Status.CANCELLED, prop.postSync.status);
    }

    /** A definition edited while the approved build waits in the queue is rejected at dispatch. */
    @Test
    void definitionEditedWhileQueuedIsRejected() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(3, null, null));
            s.setTrust(trusted());
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        p.setDefinition(new CpsScmFlowDefinition(
                new GitSCM(
                        List.of(new UserRemoteConfig(repo.toString(), "origin", null, null)),
                        List.of(new BranchSpec("refs/heads/other")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        waitFor(() -> j.jenkins.getQueue().getItems(p).isEmpty());
        j.waitUntilNoActivity();
        assertNull(p.getLastBuild(), "the edited definition never ran");
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.SUPPRESSED, st.status);
        assertTrue(st.message.contains("rejected at dispatch") && st.message.contains("branch"), st.message);
    }

    /** A build request rejected by the job's parameters makes the scan partial. */
    @Test
    void rejectedBuildRequestIsAScanError() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setTrust(trusted()));
        scan();
        WorkflowJob p = job("f/p");
        p.addProperty(new ParametersDefinitionProperty(new ChoiceParameterDefinition("p", new String[] {"a"}, null)));
        source(s -> {
            s.setPostSync(postSync(0, null, "z"));
            s.setTrust(trusted());
        });
        ScanRecord r = scan();
        assertEquals("PARTIAL", r.outcome, r.errors.toString());
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("f/p: post-sync BIND_ERROR")), r.errors.toString());
        assertNull(p.getLastBuild());
        assertEquals("PARTIAL", scan().outcome, "still unhealthy while the parameter rejects the value");
        // repaired in Jenkins, nothing changed in the repository: the next scan runs the held request
        p.removeProperty(ParametersDefinitionProperty.class);
        p.addProperty(
                new ParametersDefinitionProperty(new ChoiceParameterDefinition("p", new String[] {"a", "z"}, null)));
        r = scan();
        assertEquals("SUCCESS", r.outcome, r.errors.toString());
        assertNotNull(p.getLastBuild());
        assertEquals(
                "z",
                ((hudson.model.StringParameterValue) p.getLastBuild()
                                .getAction(hudson.model.ParametersAction.class)
                                .getParameter("p"))
                        .getValue());
    }

    /** Accepted non-canonical event names are stored canonically and still schedule. */
    @Test
    void eventNamesAreCanonical() throws Exception {
        assertEquals(List.of("created"), postSync(0, List.of("CREATED"), null).getEvents());
        Manifest m =
                Manifest.parse("version: 1\ndefaults:\n  postSync:\n    events: [CREATED, JENKINSFILE_CHANGED]\n", "c");
        @SuppressWarnings("unchecked")
        Map<String, Object> ps = (Map<String, Object>) m.defaults().get("postSync");
        assertEquals(List.of("created", "jenkinsfileChanged"), ps.get("events"));
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(0, List.of("CREATED"), null));
            s.setTrust(trusted());
        });
        scan();
        assertNotNull(job("f/p").getBuildByNumber(1), "the first build was scheduled");
    }

    /** Settings read from an untrusted discovery branch hold back automatic builds. */
    @Test
    void untrustedDiscoveryBranchSuppresses() throws Exception {
        commit(
                Map.of(
                        ".jenkins/config.yaml",
                        "version: 1\nfolders:\n  - path: f\n    discovery:\n      - pattern: 'p/*/Jenkinsfile'\n"
                                + "        discoveryBranch: integration\n        configFile: config.yaml\n        branch: main\n"));
        repo.git("checkout", "-b", "main");
        commit(Map.of("p/x/Jenkinsfile", "echo 'main'"));
        repo.git("checkout", "master");
        repo.git("checkout", "-b", "integration");
        commit(Map.of("p/x/Jenkinsfile", "echo 'integration'", "p/x/config.yaml", "description: from integration\n"));
        repo.git("checkout", "master");
        source(s -> {
            s.setPostSync(postSync(0));
            s.setTrust(new TrustSettings(true, List.of("master", "main"), List.of("**")));
        });
        scan();
        WorkflowJob x = job("f/x");
        assertEquals("from integration", x.getDescription());
        assertNull(x.getLastBuild(), "no automatic build from untrusted settings");
        PostSyncState st = x.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.SUPPRESSED, st.status);
        assertTrue(st.message.contains("integration"), st.message);
    }

    /** Revoking trust for the configuration branch, or the destination, stops a queued build. */
    @Test
    void revokedAuthorityStopsQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        branch: main\n")));
        repo.git("checkout", "-b", "main");
        commit(Map.of("Jenkinsfile", "echo 'x'"));
        repo.git("checkout", "master");
        source(s -> {
            s.setPostSync(postSync(3));
            s.setTrust(new TrustSettings(true, List.of("master", "main"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        RepositorySyncCause cause = (RepositorySyncCause)
                j.jenkins.getQueue().getItems(p).get(0).getCauses().get(0);
        // the approval survives persistence with the build record
        RepositorySyncCause copy =
                (RepositorySyncCause) hudson.model.Run.XSTREAM2.fromXML(hudson.model.Run.XSTREAM2.toXML(cause));
        assertEquals(List.of("master"), copy.getApproved().settingsBranches());
        source(s -> {
            s.setPostSync(postSync(3));
            s.setTrust(new TrustSettings(true, List.of("main"), List.of("**"))); // master no longer trusted
        });
        waitFor(() -> j.jenkins.getQueue().getItems(p).isEmpty());
        j.waitUntilNoActivity();
        assertNull(p.getLastBuild());
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertTrue(st.message.contains("branch master is no longer trusted"), st.message);
    }

    @Test
    void revokedDestinationStopsQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", ""), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(3));
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        source(s -> {
            s.setPostSync(postSync(3));
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("other/**")));
        });
        waitFor(() -> j.jenkins.getQueue().getItems(p).isEmpty());
        j.waitUntilNoActivity();
        assertNull(p.getLastBuild());
        assertTrue(p.getProperty(ManagedJobProperty.class).postSync.message.contains("allowed destinations"));
    }

    /** A second bootstrap adds to the tracked names, saved with the definitions: the first is still released. */
    @Test
    void bootstrapsAccumulateTheirNames() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "params");
        ManagedJobProperty prop = new ManagedJobProperty();
        job.addProperty(prop);
        ParameterBinder.bootstrap(job, Map.of("A", "x"), prop);
        ParameterBinder.bootstrap(job, Map.of("A", "x", "B", "y"), prop);
        assertEquals(List.of("A", "B"), prop.bootstrappedParameters);
        String saved = new String(
                java.nio.file.Files.readAllBytes(job.getConfigFile().getFile().toPath()),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(saved.contains("<string>A</string>") && saved.contains("<string>B</string>"), saved);
    }

    /** Adding a parameter is one persisted change; a failed save keeps the existing definitions. */
    @Test
    void parameterBootstrapIsAtomic() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "params");
        job.addProperty(new ParametersDefinitionProperty(
                new ChoiceParameterDefinition("env", new String[] {"prod", "staging"}, "operator choice")));
        SaveCounter.target = job;
        SaveCounter.saves.set(0);
        assertEquals(
                List.of("updatePipelineOnly"),
                ParameterBinder.bootstrap(job, Map.of("updatePipelineOnly", true), null));
        assertEquals(1, SaveCounter.saves.get(), "a single save");
        ParametersDefinitionProperty pdp = job.getProperty(ParametersDefinitionProperty.class);
        assertNotNull(pdp.getParameterDefinition("env"));
        assertNotNull(pdp.getParameterDefinition("updatePipelineOnly"));

        File dir = job.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            assertThrows(java.io.IOException.class, () -> ParameterBinder.bootstrap(job, Map.of("other", "x"), null));
        } finally {
            dir.setWritable(true);
        }
        ParametersDefinitionProperty after = job.getProperty(ParametersDefinitionProperty.class);
        assertNotNull(after.getParameterDefinition("env"), "existing definitions kept in memory");
        assertNull(after.getParameterDefinition("other"));
        assertEquals(
                1,
                job.getAllProperties().stream()
                        .filter(x -> x instanceof ParametersDefinitionProperty)
                        .count());
    }

    @TestExtension("parameterBootstrapIsAtomic")
    public static class SaveCounter extends SaveableListener {
        static volatile WorkflowJob target;
        static final AtomicInteger saves = new AtomicInteger();

        @Override
        public void onChange(Saveable o, XmlFile file) {
            if (o == target) {
                saves.incrementAndGet();
            }
        }
    }

    /** A held-back build is replayed once trust is granted, even while drift keeps a build reason pending. */
    @Test
    void heldBackBuildIsReplayedDespiteDrift() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", ""), "Jenkinsfile", "echo 'v1'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setDriftPolicy(DriftPolicy.REPORT);
        source(s -> {
            s.setPostSync(postSync(0));
            s.setTrust(new TrustSettings(false, List.of("master"), List.of("**")));
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = job("f/p");
        p.setDescription("manual note");
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        scan();
        assertEquals(PostSyncState.Status.SUPPRESSED, p.getProperty(ManagedJobProperty.class).postSync.status);
        source(s -> {
            s.setPostSync(postSync(0));
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
            s.setReconciliation(rs);
        });
        scan();
        assertNotNull(p.getBuildByNumber(1), "held-back build replayed");
        scan();
        assertNull(p.getBuildByNumber(2), "exactly one build");
        assertEquals("manual note", p.getDescription(), "REPORT keeps the manual edit");
    }

    /** A cancellation recorded before scheduling finishes is not overwritten with QUEUED. */
    @Test
    void schedulingKeepsAnEarlierCancellation() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", ""), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(3600));
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        CancelOnEnter.enabled = true;
        ScanService.scan("local", null, false, "test");
        assertEquals(PostSyncState.Status.CANCELLED, job("f/p").getProperty(ManagedJobProperty.class).postSync.status);
    }

    /** Records a cancellation for the attempt as soon as its item enters the queue, before schedule2 returns. */
    @TestExtension("schedulingKeepsAnEarlierCancellation")
    public static class CancelOnEnter extends QueueListener {
        static volatile boolean enabled;

        @Override
        public void onEnterWaiting(Queue.WaitingItem wi) {
            if (enabled && wi.task instanceof WorkflowJob job) {
                ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
                if (p != null && p.postSync != null) {
                    p.postSync.status = PostSyncState.Status.CANCELLED;
                }
            }
        }
    }

    /** Excluding the repository while its automatic build is queued stops the build. */
    @Test
    void excludedRepositoryStopsQueuedBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(3, null));
            s.setTrust(trusted());
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = job("f/p");
        assertEquals(1, j.jenkins.getQueue().getItems(p).size());
        source(s -> {
            s.setPostSync(postSync(3, null));
            s.setTrust(trusted());
            s.setRepositories(new RepositorySelection(SelectionMode.ALL, List.of(), List.of("app")));
        });
        waitFor(() -> j.jenkins.getQueue().getItems(p).isEmpty());
        j.waitUntilNoActivity();
        assertNull(p.getLastBuild());
        assertTrue(p.getProperty(ManagedJobProperty.class).postSync.message.contains("no longer selected"));
    }

    /** Requests with different approved checkouts never share a queue item; equal ones still merge. */
    @Test
    void differentApprovalsAreQueuedSeparately() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "q");
        Queue q = j.jenkins.getQueue();
        q.schedule2(job, 3600, List.of(new CauseAction(cause("A", "1")), new ApprovalAction("checkout-A")));
        q.schedule2(job, 3600, List.of(new CauseAction(cause("B", "2")), new ApprovalAction("checkout-B")));
        assertEquals(2, q.getItems(job).size(), "a stale A cannot take B down with it");
        q.schedule2(job, 3600, List.of(new CauseAction(cause("B", "3")), new ApprovalAction("checkout-B")));
        assertEquals(2, q.getItems(job).size(), "same approval still merges");
        q.clear();
    }

    /** Under REPORT drift, a job moved to an unapproved branch is not built automatically. */
    @Test
    void driftedBranchIsNotBuiltAutomatically() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'v1'"));
        source(s -> {
            PostSyncSettings ps = new PostSyncSettings();
            ps.setEnabled(true);
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
            ReconciliationSettings rs = new ReconciliationSettings();
            rs.setDriftPolicy(DriftPolicy.REPORT);
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertNotNull(p.getBuildByNumber(1));
        p.setDefinition(new CpsScmFlowDefinition(
                new GitSCM(
                        List.of(new UserRemoteConfig(repo.toString(), "origin", null, null)),
                        List.of(new BranchSpec("refs/heads/other")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        commit(Map.of("Jenkinsfile", "echo 'v2'"));
        ScanRecord r = scan();
        assertNull(p.getBuildByNumber(2), r.errors.toString());
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.SUPPRESSED, st.status);
        assertTrue(st.message.contains("branch"), st.message);
        scan();
        assertNull(p.getBuildByNumber(2), "not retried while the drift remains");
    }

    /** Completion or cancellation of an older request never updates the current one. */
    @Test
    void olderRequestDoesNotUpdateTheCurrentOne() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("**"), List.of("**")));
        });
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        // a newer request B replaces the queued request A
        synchronized (prop) {
            prop.postSync.intentId = "B";
            prop.postSync.status = PostSyncState.Status.QUEUED;
            p.save();
        }
        j.jenkins.getQueue().clear(); // A leaves the queue cancelled
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, "B not cancelled by A");
        var cause = new io.jenkins.plugins.rjd.postsync.RepositorySyncCause(
                "local", "app", "master", "r", List.of("created"), "A", null, null, null);
        // merged with a user's request: the dispatcher lets it run (alone, a superseded request is refused)
        j.assertBuildStatusSuccess(
                p.scheduleBuild2(0, new hudson.model.CauseAction(cause, new hudson.model.Cause.UserIdCause())));
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, "B not completed by A");
        assertFalse("B".equals(prop.lastSuccessfulPostSyncHash));
    }
}
