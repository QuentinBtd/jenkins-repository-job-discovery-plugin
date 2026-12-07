package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.CauseAction;
import hudson.model.Result;
import io.jenkins.plugins.rjd.config.PostSyncSettings;
import io.jenkins.plugins.rjd.config.ReconciliationSettings;
import io.jenkins.plugins.rjd.config.RetrySettings;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.postsync.PostSyncService;
import io.jenkins.plugins.rjd.postsync.RepositorySyncCause;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Retries of failed post-sync builds, and recovery of interrupted requests. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class PostSyncRetryTest extends LocalSourceTestBase {
    /** Recovery of a single-repository scan never touches another repository's jobs. */
    @Test
    void targetedRecoveryStaysInScope() throws Exception {
        WorkflowJob other = j.createProject(WorkflowJob.class, "other");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "b";
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.status = PostSyncState.Status.SCHEDULING; // saved, never enqueued
        prop.postSync = st;
        other.addProperty(prop);
        sealed(other);
        Applier.recover("local", Set.of("a"), () -> true);
        assertEquals(PostSyncState.Status.SCHEDULING, prop.postSync.status, "out of scope: untouched");
        Applier.recover("local", null, () -> false); // Source disabled meanwhile
        assertEquals(PostSyncState.Status.SCHEDULING, prop.postSync.status, "no write once the source is disabled");
        Applier.recover("local", null, () -> true);
        assertEquals(PostSyncState.Status.LOST, prop.postSync.status, "a full scan still recovers it");
    }

    /** An interrupted recovery writes nothing more. */
    @Test
    void interruptedRecoveryWritesNothing() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "pending");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "app";
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.status = PostSyncState.Status.SCHEDULING; // never enqueued: recovery would mark it LOST and save
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);
        Thread.currentThread().interrupt();
        try {
            org.junit.jupiter.api.Assertions.assertThrows(
                    InterruptedException.class, () -> Applier.recover("local", null, () -> true));
        } finally {
            Thread.interrupted();
        }
        assertEquals(PostSyncState.Status.SCHEDULING, prop.postSync.status, "untouched");
    }

    /** A failed build is not retried with parameters that changed since: that would be another build. */
    @Test
    void retryNeverRunsChangedParameters() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(2);
        retry.setDelay(0);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        commit(Map.of(".jenkins/config.yaml", withEnv("production")));
        ScanRecord r = scan();
        assertNull(r.counts.get("POST_SYNC_RETRY"), r.actions.toString());
        assertEquals(1, p.getLastBuild().getNumber(), "no build with production parameters");
    }

    /** A queued retry withdrawn from an orphan is not replayed as a first request once the job is declared again. */
    @Test
    void orphanedRetryIsNotReplayedAsAFirstRequest() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(2);
        retry.setDelay(0);
        ps.setRetry(retry);
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setOrphanedJobAction(io.jenkins.plugins.rjd.config.OrphanedJobAction.KEEP);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        j.jenkins.doQuietDown(); // the retry stays queued
        try {
            ScanRecord r = ScanService.scan("local", null, false, "test");
            assertEquals(1L, r.counts.get("POST_SYNC_RETRY"), r.actions.toString());
            assertEquals(1, j.jenkins.getQueue().getItems(p).size());
            commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
            ScanService.scan("local", null, false, "test");
            assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "withdrawn");
            assertEquals(PostSyncState.Status.CANCELLED, prop.postSync.status, prop.postSync.toString());
            commit(Map.of(".jenkins/config.yaml", withEnv("staging")));
            r = ScanService.scan("local", null, false, "test");
            assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), r.actions.toString());
        } finally {
            j.jenkins.doCancelQuietDown();
        }
        j.waitUntilNoActivity();
        assertEquals(1, p.getLastBuild().getNumber(), "the retry never ran");
    }

    /** An automatic retry after an operator's retry is still automatic: an orphan withdraws it. */
    @Test
    void automaticRetryAfterOperatorRetryIsWithdrawnFromAnOrphan() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(3);
        retry.setDelay(0);
        ps.setRetry(retry);
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setOrphanedJobAction(io.jenkins.plugins.rjd.config.OrphanedJobAction.KEEP);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(200, retry(), "the operator's retry");
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        assertTrue(prop.postSync.reasons.contains("manual"), prop.postSync.toString());
        j.jenkins.doQuietDown(); // the automatic retry stays queued
        try {
            ScanRecord r = ScanService.scan("local", null, false, "test");
            assertEquals(1L, r.counts.get("POST_SYNC_RETRY"), r.actions.toString());
            assertFalse(prop.postSync.reasons.contains("manual"), prop.postSync.toString());
            synchronized (prop) { // as saved by a version whose automatic retries inherited the operator's reason
                PostSyncState old = prop.postSync.copy();
                old.reasons = List.of("created", "manual");
                prop.postSync = old;
            }
            commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
            ScanService.scan("local", null, false, "test");
            assertTrue(j.jenkins.getQueue().getItems(p).isEmpty(), "withdrawn");
            assertEquals(PostSyncState.Status.CANCELLED, prop.postSync.status, prop.postSync.toString());
        } finally {
            j.jenkins.doCancelQuietDown();
        }
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber(), "attempt 3 never ran");
    }

    /** An operator's queued retry is the operator's build: an orphan keeps it. */
    @Test
    void operatorRetryIsKeptByAnOrphan() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setOrphanedJobAction(io.jenkins.plugins.rjd.config.OrphanedJobAction.KEEP);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        j.jenkins.doQuietDown(); // the operator's retry stays queued
        try {
            assertEquals(200, retry(), "the operator's retry");
            assertEquals(1, j.jenkins.getQueue().getItems(p).size());
            commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
            ScanRecord r = ScanService.scan("local", null, false, "test");
            assertTrue(prop.orphaned, r.actions.toString());
            assertEquals(1, j.jenkins.getQueue().getItems(p).size(), "kept");
            assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, prop.postSync.toString());
        } finally {
            j.jenkins.doCancelQuietDown();
        }
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber(), "the kept retry ran");
    }

    /** A job disabled as an orphan (DISABLE) gets its eligible retry in the scan that declares it again. */
    @Test
    void returningDisabledOrphanRetriesInTheSameScan() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(2);
        retry.setDelay(0);
        ps.setRetry(retry);
        java.util.function.Consumer<io.jenkins.plugins.rjd.config.DiscoverySource> base = s -> {
            s.setPostSync(ps);
            s.setTrust(new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("**")));
        };
        source(base);
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        // no longer selected: the same commit stays, so the failed attempt remains retryable
        source(base.andThen(s -> s.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                io.jenkins.plugins.rjd.config.SelectionMode.ALL, List.of(), List.of("app")))));
        ScanRecord r = scan();
        assertTrue(p.isDisabled(), r.actions.toString());
        source(base);
        r = scan();
        assertFalse(p.isDisabled(), r.actions.toString());
        assertEquals(1L, r.counts.get("POST_SYNC_RETRY"), r.actions.toString());
        assertEquals(2, p.getLastBuild().getNumber(), r.actions.toString());
    }

    /** One job whose recovered state cannot be saved does not stop recovery of the others. */
    @Test
    void recoveryContinuesPastAnUnsavableJob() throws Exception {
        WorkflowJob a = j.createProject(WorkflowJob.class, "a");
        WorkflowJob b = j.createProject(WorkflowJob.class, "b");
        for (WorkflowJob job : List.of(a, b)) {
            ManagedJobProperty prop = new ManagedJobProperty();
            prop.source = "local";
            prop.repository = "app";
            PostSyncState st = new PostSyncState();
            st.intentId = "X";
            st.status = PostSyncState.Status.SCHEDULING;
            prop.postSync = st;
            job.addProperty(prop);
            sealed(job);
        }
        File dir = a.getRootDir();
        assertTrue(dir.setWritable(false));
        List<String> errors;
        try {
            errors = Applier.recover("local", null, () -> true);
        } finally {
            dir.setWritable(true);
        }
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("a"), errors.toString());
        assertEquals(PostSyncState.Status.LOST, b.getProperty(ManagedJobProperty.class).postSync.status);
    }

    /** The Retry button refuses to replay a failed build whose inputs changed since. */
    @Test
    void operatorRetryChecksTheInputs() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(1);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        assertEquals(200, retry(), "unchanged inputs: retry allowed");
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber());
        commit(Map.of(".jenkins/config.yaml", withEnv("production")));
        scan();
        assertEquals(409, retry());
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber(), "no production build under the staging attempt");
    }

    /**
     * A retry never runs newer code than the failed build: refused once the branch moved, whether a scan saw the
     * commit or not.
     */
    @Test
    void retryIsRefusedOnceTheBranchMoved() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(3);
        retry.setDelay(0);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        // e.g. a fix in a file the pipeline reads: same Jenkinsfile and configuration, but newer code
        commit(Map.of("deploy.sh", "fixed")); // no scan: only the branch itself knows
        assertEquals(409, retry());
        j.waitUntilNoActivity();
        assertEquals(1, p.getLastBuild().getNumber(), "the newer code did not run as a retry");
        ScanRecord r = scan(); // the automatic retry is refused too
        j.waitUntilNoActivity();
        assertEquals(1, p.getLastBuild().getNumber(), r.actions.toString());
        assertTrue(r.actions.stream().anyMatch(a -> a.contains("branch moved")), r.actions.toString());
        // known moved: the attempt is no longer offered, and the following scan does not try it again
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, p.getProperty(ManagedJobProperty.class).postSync.status);
        ScanRecord next = scan();
        assertTrue(next.actions.stream().noneMatch(a -> a.contains("POST_SYNC_RETRY")), next.actions.toString());
    }

    /** A retry is checked on the remote the job checks out from, which can be ahead of the one discovery reads. */
    @Test
    void retryChecksTheRemoteTheJobChecksOut(@org.junit.jupiter.api.io.TempDir java.nio.file.Path mirrors)
            throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        git(mirrors, "clone", repo.toString(), "app");
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(3);
        retry.setDelay(0);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
            s.setCheckoutUrlTemplate(mirrors + "/${repository}");
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        git(mirrors.resolve("app"), "commit", "--allow-empty", "--message=ahead"); // discovery still reads the old head
        assertEquals(409, retry());
        ScanRecord r = scan();
        assertEquals(1, p.getLastBuild().getNumber(), r.actions.toString());
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("branch moved")), r.errors.toString());
    }

    /**
     * An automatic build records the commit of the remote it checks out from: with a mirror at another commit than
     * discovery reads, its retry is accepted while the mirror stays there.
     */
    @Test
    void automaticBuildRecordsTheCheckoutHead(@org.junit.jupiter.api.io.TempDir java.nio.file.Path mirrors)
            throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        git(mirrors, "clone", repo.toString(), "app");
        git(mirrors.resolve("app"), "commit", "--allow-empty", "--message=mirror ahead");
        String mirrorHead = new String(
                        new ProcessBuilder("git", "-C", mirrors.resolve("app").toString(), "rev-parse", "HEAD")
                                .start()
                                .getInputStream()
                                .readAllBytes())
                .trim();
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(1);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
            s.setCheckoutUrlTemplate(mirrors + "/${repository}");
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        PostSyncState st = p.getProperty(ManagedJobProperty.class).postSync;
        assertEquals(PostSyncState.Status.FAILURE, st.status);
        assertEquals(mirrorHead, st.revision, "the commit the build loaded, not the one discovery read");
        assertEquals(200, retry(), "the mirror has not moved: the retry runs the same code");
        j.waitUntilNoActivity();
    }

    /** A manual build records the commit it was requested at, not the last scan's: its retry is then allowed. */
    @Test
    void manualBuildRecordsTheHeadItRuns() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        commit(Map.of("deploy.sh", "b")); // no scan: the last scan saw the previous commit
        assertEquals(200, post("postSync?item=f/p"));
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber());
        assertEquals(repo.head(), p.getProperty(ManagedJobProperty.class).postSync.revision);
        assertEquals(200, retry(), "the branch has not moved since that build");
        j.waitUntilNoActivity();
        assertEquals(3, p.getLastBuild().getNumber());
    }

    /** A retry is refused while the live checkout is not the discovered one: its branch head is not verified. */
    @Test
    void retryIsRefusedOnAnEditedLiveBranch() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
            io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                    new io.jenkins.plugins.rjd.config.ReconciliationSettings();
            rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
            s.setReconciliation(rs);
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        scmDefinition(p, repo.toString(), "release"); // edited in Jenkins, kept under REPORT
        synchronized (prop) {
            PostSyncState st = prop.postSync.copy(); // as if the failed attempt had run that live checkout
            st.inputs = io.jenkins.plugins.rjd.postsync.PostSyncService.inputs(p, prop);
            prop.postSync = st;
        }
        assertEquals(409, retry());
        j.waitUntilNoActivity();
        assertEquals(1, p.getLastBuild().getNumber());
    }

    /** A stale Retry form is refused; a failed manual build can be retried unchanged. */
    @Test
    void retryTargetsTheAttemptTheOperatorSaw() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        PostSyncState seen = p.getProperty(ManagedJobProperty.class).postSync;
        String intent = seen.intentId;
        String attempt = seen.requestId;
        assertEquals(200, post("postSync?item=f/p"), "a new manual build, which fails too");
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber());
        assertEquals(409, retry(intent, attempt), "the page showed the first failure");
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber());
        assertEquals(200, retry(), "the manual failure itself can be retried: nothing changed");
        j.waitUntilNoActivity();
        assertEquals(3, p.getLastBuild().getNumber());
    }

    /** A request lost before its first enqueue can be retried from the page. */
    @Test
    void lostBeforeEnqueueIsRetryableFromThePage() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        // what the job update saves before scheduling, as if the controller stopped right after
        PostSyncState pending = new PostSyncState();
        pending.intentId = "pending-intent";
        pending.status = PostSyncState.Status.SCHEDULING;
        // as the job update saves it: the discovery head, which a checkout mirror may not have
        pending.revision = "0".repeat(40);
        pending.inputs = io.jenkins.plugins.rjd.postsync.PostSyncService.inputs(p, prop);
        prop.postSync = pending;
        io.jenkins.plugins.rjd.postsync.PostSyncService.recover(p, prop, null);
        assertEquals(PostSyncState.Status.LOST, prop.postSync.status);
        assertEquals(200, retry("pending-intent", null));
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber());
    }

    /** After a restart, a dry run shows the retry the real scan will then queue. */
    @Test
    void dryRunAfterARestartShowsTheRetry() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        // saved with the job update, controller stopped before the build was queued
        PostSyncState pending = new PostSyncState();
        pending.intentId = prop.postSync.intentId;
        pending.status = PostSyncState.Status.SCHEDULING;
        pending.revision = prop.executionRevision; // as the job update saves it
        pending.inputs = io.jenkins.plugins.rjd.postsync.PostSyncService.inputs(p, prop); // as the job update saves
        prop.postSync = pending;
        prop.lastSuccessfulPostSyncHash = null;
        p.save();
        ScanRecord dry = ScanService.scan("local", null, true, "test");
        j.waitUntilNoActivity();
        assertTrue(dry.actions.stream().anyMatch(a -> a.contains("POST_SYNC_RETRY")), dry.actions.toString());
        assertSame(pending, prop.postSync, "the dry run wrote nothing");
        assertEquals(1, p.getLastBuild().getNumber(), "and queued nothing");
        ScanRecord real = scan();
        assertTrue(real.actions.stream().anyMatch(a -> a.contains("POST_SYNC_RETRY")), real.actions.toString());
        assertEquals(2, p.getLastBuild().getNumber(), "the real scan did what the dry run showed");
    }

    /** A dry run says a retry will be refused when the job's parameters changed since. */
    @Test
    void dryRunShowsARefusedRetry() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "error 'boom'"));
        io.jenkins.plugins.rjd.config.RetrySettings retry = new io.jenkins.plugins.rjd.config.RetrySettings();
        retry.setMaxAttempts(3);
        retry.setDelay(0);
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        // a parameter default changed in Jenkins: the retry would deploy with other values
        p.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("ENV", "prod")));
        ScanRecord dry = ScanService.scan("local", null, true, "test");
        j.waitUntilNoActivity();
        assertTrue(
                dry.actions.stream().anyMatch(a -> a.contains("POST_SYNC_RETRY") && a.contains("will be refused")),
                dry.actions.toString());
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status, "the preview changed nothing");
        assertEquals(1, p.getLastBuild().getNumber());
    }

    /** A retry after a planned repair is shown as conditional, and the real scan runs it. */
    @Test
    void retryAfterARepairIsConditional() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "error 'boom'"));
        io.jenkins.plugins.rjd.config.RetrySettings retry = new io.jenkins.plugins.rjd.config.RetrySettings();
        retry.setMaxAttempts(3);
        retry.setDelay(0);
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        var def = (org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition) p.getDefinition();
        p.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(def.getScm(), "Other.Jenkinsfile"));
        ScanRecord dry = ScanService.scan("local", null, true, "test");
        j.waitUntilNoActivity();
        assertTrue(
                dry.actions.stream().anyMatch(a -> a.contains("POST_SYNC_RETRY") && a.contains("runs only if")),
                dry.actions.toString());
        scan();
        assertEquals(2, p.getLastBuild().getNumber(), "the repaired job was retried");
    }

    /** A retry skipped for a changed checkout keeps the failed attempt it must match. */
    @Test
    void skippedRetryKeepsTheFailedAttempt() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "error 'boom'"));
        io.jenkins.plugins.rjd.config.RetrySettings retry = new io.jenkins.plugins.rjd.config.RetrySettings();
        retry.setMaxAttempts(3);
        retry.setDelay(0);
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setRetry(retry);
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> {
            s.setPostSync(ps);
            s.setReconciliation(rs);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        String failedParameters = prop.postSync.parameters;
        var original = (org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition) p.getDefinition();
        p.setDefinition(
                new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(original.getScm(), "Other.Jenkinsfile"));
        p.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("ENV", "prod")));
        // The preview says the retry waits for the checkout, not that a new build is needed
        ScanRecord dry = ScanService.scan("local", null, true, "test");
        assertTrue(
                dry.actions.stream().anyMatch(a -> a.contains("skipped until the approved checkout is restored")),
                dry.actions.toString());
        scan(); // retry skipped: the checkout differs
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status, "the failed attempt is kept");
        assertEquals(failedParameters, prop.postSync.parameters);
        p.setDefinition(original); // only the checkout is restored
        scan();
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status, "still compared, and refused");
        assertEquals(1, p.getLastBuild().getNumber(), "nothing ran with ENV=prod");
    }

    /** A known build number is used even when many newer builds ran since. */
    @Test
    void knownBuildNumberIsUsedForRecovery() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob p = job("f/p");
        RepositorySyncCause x =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "X", null, null, null);
        long attempted = System.currentTimeMillis();
        j.assertBuildStatusSuccess(p.scheduleBuild2(0, new CauseAction(x)));
        int syncBuild = p.getLastBuild().getNumber();
        for (int i = 0; i < 21; i++) {
            j.buildAndAssertSuccess(p);
        }
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        synchronized (prop) {
            PostSyncState st = new PostSyncState();
            st.intentId = "X";
            st.status = PostSyncState.Status.RUNNING;
            st.buildNumber = syncBuild;
            prop.postSync = st;
        }
        PostSyncService.recover(p, prop, null);
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status, prop.postSync.toString());
        // Unknown build number: searched back to the attempt's time, not only 20 builds
        synchronized (prop) {
            PostSyncState st = new PostSyncState();
            st.intentId = "X";
            st.status = PostSyncState.Status.RUNNING;
            st.lastAttemptMillis = attempted;
            prop.postSync = st;
        }
        PostSyncService.recover(p, prop, null);
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status, "found, not LOST");
        assertEquals(syncBuild, prop.postSync.buildNumber);
    }

    /** A pending request never enqueued is rescheduled, not matched to an older build with the same content. */
    @Test
    void neverEnqueuedRequestIsNotMatchedToHistory() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob p = job("f/p");
        // first deployment of configuration A succeeded
        j.assertBuildStatusSuccess(p.scheduleBuild2(
                0,
                new CauseAction(new RepositorySyncCause(
                        "local", "app", "master", "r", List.of("created"), "A", "attempt-1", null, null))));
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        // revert to A: saved as pending with the job update, then the controller stopped before enqueue
        synchronized (prop) {
            PostSyncState st = new PostSyncState();
            st.intentId = "A";
            st.status = PostSyncState.Status.SCHEDULING;
            st.message = "pending";
            prop.postSync = st;
        }
        PostSyncService.recover(p, prop, null);
        assertEquals(PostSyncState.Status.LOST, prop.postSync.status, "rescheduled, not reported as done");
    }

    /** A success for A, a failed attempt for B, then back to A: A builds again (rollback). */
    @Test
    void rollbackAfterAFailedAttemptBuilds() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                job("f", "p"),
                "Jenkinsfile",
                "if (params.p == 'B') { error 'B failed' }\necho \"deployed ${params.p}\""));
        source(s -> {
            s.setPostSync(postSync(0, "A"));
            s.setTrust(trusted());
        });
        scan();
        WorkflowJob p = job("f/p");
        j.assertBuildStatus(Result.SUCCESS, p.getBuildByNumber(1));
        source(s -> {
            s.setPostSync(postSync(0, "B"));
            s.setTrust(trusted());
        });
        scan();
        j.assertBuildStatus(Result.FAILURE, p.getBuildByNumber(2));
        source(s -> {
            s.setPostSync(postSync(0, "A"));
            s.setTrust(trusted());
        });
        scan();
        assertNotNull(p.getBuildByNumber(3), "rollback to A was built");
        j.assertLogContains("deployed A", p.getBuildByNumber(3));
    }

    /** Concurrent retries of one request carry distinct attempt IDs on their causes. */
    @Test
    void concurrentRetriesHaveDistinctAttemptIds() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob p = job("f/p");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        PostSyncService.Request r = new PostSyncService.Request(
                "local", "app", "master", "r", List.of("manual"), "X", Map.of(), 3600, null, false, null);
        Thread t1 = new Thread(() -> schedule(p, prop, r));
        Thread t2 = new Thread(() -> schedule(p, prop, r));
        t1.start();
        t2.start();
        t1.join();
        t2.join();
        Set<String> ids = j.jenkins.getQueue().getItems(p).stream()
                .flatMap(i -> i.getCauses().stream())
                .filter(c -> c instanceof RepositorySyncCause)
                .map(c -> ((RepositorySyncCause) c).getRequestId())
                .collect(Collectors.toSet());
        assertEquals(2, ids.size(), ids.toString());
        assertTrue(ids.contains(prop.postSync.requestId), "the recorded attempt is one of them");
        j.jenkins.getQueue().clear();
    }

    /** A post-sync request persisted with the job update is recovered after an interruption. */
    @Test
    void pendingBuildSurvivesInterruption() throws Exception {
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
        String intent = prop.postSync.intentId;
        // simulate a stop after the job save but before the enqueue: no queue item, state still pending
        j.jenkins.getQueue().clear();
        synchronized (prop) {
            prop.postSync.status = PostSyncState.Status.SCHEDULING;
            prop.postSync.queueId = -1;
            prop.postSync.attempts = 0;
            prop.postSync.lastAttemptMillis = 0;
            p.save();
        }
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertEquals(1L, r.counts.get("POST_SYNC_RETRY"), r.actions.toString());
        var queued = j.jenkins.getQueue().getItems(p);
        assertEquals(1, queued.size(), "pending build recovered into the queue");
        assertEquals(
                intent,
                queued.get(0).getCauses().stream()
                        .filter(c -> c instanceof io.jenkins.plugins.rjd.postsync.RepositorySyncCause)
                        .map(c -> ((io.jenkins.plugins.rjd.postsync.RepositorySyncCause) c).getIntentId())
                        .findFirst()
                        .orElseThrow());
        assertEquals(intent, prop.postSync.intentId);
    }

    /** Ownership as the plugin writes it: sealed at the job's path (listeners and recovery ignore anything else). */
    static void sealed(org.jenkinsci.plugins.workflow.job.WorkflowJob job) {
        io.jenkins.plugins.rjd.ownership.ManagedJobProperty p =
                job.getProperty(io.jenkins.plugins.rjd.ownership.ManagedJobProperty.class);
        p.managedPath = job.getFullName();
        p.seal();
    }
}
