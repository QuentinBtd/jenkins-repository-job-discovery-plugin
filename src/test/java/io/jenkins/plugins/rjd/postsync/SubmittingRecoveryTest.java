package io.jenkins.plugins.rjd.postsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import java.io.File;
import java.util.List;
import java.util.Map;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Recovery leaves an attempt alone while another thread is still submitting it. */
@WithJenkins
class SubmittingRecoveryTest {
    @Test
    void attemptBeingSubmittedIsNotLost(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.requestId = "attempt-1";
        st.status = PostSyncState.Status.SCHEDULING;
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);

        PostSyncService.SUBMITTING.add("attempt-1"); // saved as SCHEDULING, queue call not finished yet
        try {
            PostSyncService.recover(job, prop, null);
            assertEquals(PostSyncState.Status.SCHEDULING, prop.postSync.status);
        } finally {
            PostSyncService.SUBMITTING.remove("attempt-1");
        }
        // no submission in progress (e.g. after a restart): normal recovery applies
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.LOST, prop.postSync.status);
    }

    static PostSyncService.Request request(boolean retry, String retryOf) {
        return new PostSyncService.Request(
                "local", "app", "master", "r", List.of("manual"), "X", Map.of(), 3600, null, retry, retryOf);
    }

    /** A failed save never leaves the attempt marked as being submitted. */
    @Test
    void failedSaveDoesNotBlockRecovery(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        PostSyncState pending = new PostSyncState(); // saved by the job update, as a scan does
        pending.intentId = "X";
        pending.status = PostSyncState.Status.SCHEDULING;
        prop.postSync = pending;
        job.addProperty(prop);
        sealed(job);
        File dir = job.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            assertThrows(java.io.IOException.class, () -> PostSyncService.schedule(job, prop, request(false, null)));
        } finally {
            dir.setWritable(true);
        }
        // The failed save counts no attempt and leaves the saved state in memory
        assertSame(pending, prop.postSync);
        assertEquals(0, prop.postSync.attempts);
        assertNull(prop.postSync.requestId);
        assertTrue(PostSyncService.SUBMITTING.isEmpty());
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.LOST, prop.postSync.status, "recoverable without a restart");
        assertEquals(0, prop.postSync.attempts, "a retry is still within maxAttempts: 1");
    }

    /** A retry decided for a failed attempt does nothing once that attempt was retried. */
    @Test
    void retryOnlyOfTheAttemptItWasDecidedFor(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.requestId = "failed-attempt";
        st.status = PostSyncState.Status.FAILURE;
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);
        // an operator retried meanwhile and it succeeded
        synchronized (prop) {
            prop.postSync.requestId = "operator-attempt";
            prop.postSync.status = PostSyncState.Status.SUCCESS;
        }
        assertNull(PostSyncService.schedule(job, prop, request(true, "failed-attempt")));
        assertTrue(j.jenkins.getQueue().getItems(job).isEmpty(), "nothing scheduled");
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status);
    }

    /** A request recovered as LOST (no attempt ID) is not retried twice either. */
    @Test
    void retryOfANeverEnqueuedRequestIsChecked(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.status = PostSyncState.Status.SCHEDULING; // saved with the job update, never enqueued
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.LOST, prop.postSync.status);
        assertNull(prop.postSync.requestId);
        // the scan planned a retry of that null attempt; an operator retried it first and it succeeded
        synchronized (prop) {
            prop.postSync.requestId = "operator-attempt";
            prop.postSync.status = PostSyncState.Status.SUCCESS;
        }
        assertNull(PostSyncService.schedule(job, prop, request(true, null)), "not submitted again");
        assertTrue(j.jenkins.getQueue().getItems(job).isEmpty());
    }

    static PostSyncService.Request now(boolean retry, String retryOf) {
        return new PostSyncService.Request(
                "local", "app", "master", "r", List.of("manual"), "X", Map.of(), 0, null, retry, retryOf);
    }

    static WorkflowJob failing(JenkinsRule j, String script) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition(script, true));
        job.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("ENV", "staging")));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        return job;
    }

    /** A run that set FAILURE but is still rolling back is not final yet. */
    @Test
    void runStillBuildingIsNotRecoveredAsFinished(JenkinsRule j) throws Exception {
        WorkflowJob job = failing(j, "currentBuild.result = 'FAILURE'; echo 'rolling back'; sleep 60");
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        org.jenkinsci.plugins.workflow.job.WorkflowRun run = null;
        for (int i = 0; i < 300 && (run == null || run.getResult() == null); i++) {
            Thread.sleep(100);
            run = job.getLastBuild();
        }
        assertEquals(hudson.model.Result.FAILURE, run.getResult());
        assertTrue(run.isBuilding());
        prop.postSync.status = PostSyncState.Status.QUEUED; // as if the start event was missed
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.RUNNING, prop.postSync.status, "not retryable while it still runs");
        // Recovering it again while it still runs as recorded writes nothing
        Saves.count.set(0);
        PostSyncService.recover(job, prop, null);
        assertEquals(0, Saves.count.get(), "no config.xml rewrite per scan");
        run.doStop();
        j.waitForCompletion(run);
    }

    /** A retry is refused once what it would run changed, checked under the lock. */
    @Test
    void retryRefusedWhenParametersOrInputsChanged(JenkinsRule j) throws Exception {
        WorkflowJob job = failing(j, "error 'boom'");
        job.setDefinition(scm("Jenkinsfile")); // a verifiable checkout, whose clone fails
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        String failed = prop.postSync.requestId;
        // only the job's default changes: same manifest, but the retry would deploy elsewhere
        job.removeProperty(hudson.model.ParametersDefinitionProperty.class);
        job.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.StringParameterDefinition("ENV", "production")));
        assertNull(PostSyncService.schedule(job, prop, now(true, failed)));
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);
        assertFalse(prop.postSync.retryable(), "an explicit new build is needed");
        j.waitUntilNoActivity();
        assertEquals(1, job.getLastBuild().getNumber());

        // a scan updated the job between the operator's check and the scheduler: refused under the lock
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        String second = prop.postSync.requestId;
        prop.lastAppliedHash = "updated by a scan";
        assertNull(PostSyncService.schedule(job, prop, now(true, second)));
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);
        assertEquals(2, job.getLastBuild().getNumber());
    }

    /** A retry is refused once the live checkout was edited, also while it is queued. */
    @Test
    void retryRefusedAfterALiveScriptPathEdit(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(scm("deploy/staging.Jenkinsfile")); // the checkout fails: a failed attempt
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        discovered(prop, "deploy/staging.Jenkinsfile");
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        String failed = prop.postSync.requestId;
        job.setDefinition(scm("deploy/production.Jenkinsfile")); // e.g. a scan applied a new script path
        discovered(prop, "deploy/production.Jenkinsfile");
        assertNull(PostSyncService.schedule(job, prop, now(true, failed)));
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);

        // edited after the retry was accepted: refused when the queue dispatches it
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        String second = prop.postSync.requestId;
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        PostSyncService.schedule(job, prop, request(true, second)); // long quiet period: still queued
        hudson.model.Queue.Item queued = j.jenkins.getQueue().getItems(job).get(0);
        job.setDefinition(scm("deploy/staging.Jenkinsfile"));
        assertTrue(new ApprovedDefinitionDispatcher().canRun(queued) != null, "blocked at dispatch");
        for (int i = 0;
                i < 100
                        && (prop.postSync.status != PostSyncState.Status.INPUTS_CHANGED
                                || !j.jenkins.getQueue().getItems(job).isEmpty());
                i++) {
            Thread.sleep(100);
        }
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status, prop.postSync.message);
        assertTrue(j.jenkins.getQueue().getItems(job).isEmpty(), "cancelled");
        assertEquals(2, job.getLastBuild().getNumber());
    }

    /** The checkout a scan recorded as discovered, here the one {@link #scm} defines. */
    static void discovered(ManagedJobProperty prop, String scriptPath) {
        prop.remote = "file:///nonexistent/app.git";
        prop.branch = "master";
        prop.scriptPath = scriptPath;
        if (prop.managedPath != null) {
            prop.seal(); // as a scan writes it
        }
    }

    static org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition scm(String scriptPath) {
        return new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "file:///nonexistent/app.git", null, null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("refs/heads/master")),
                        null,
                        null,
                        List.of()),
                scriptPath);
    }

    /** The parameter type counts, the definitions' order does not. */
    @Test
    void parametersKeyHasTypesNotOrder(JenkinsRule j) {
        var bool = new hudson.model.BooleanParameterValue("DEPLOY", false);
        var text = new hudson.model.StringParameterValue("DEPLOY", "false");
        var env = new hudson.model.StringParameterValue("ENV", "staging");
        assertFalse(PostSyncService.parametersKey(List.of(bool)).equals(PostSyncService.parametersKey(List.of(text))));
        assertEquals(
                PostSyncService.parametersKey(List.of(bool, env)), PostSyncService.parametersKey(List.of(env, bool)));
    }

    /** Checking a retry never recreates a parameter definition an operator removed. */
    @Test
    void retryDoesNotRecreateARemovedParameter(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(scm("Jenkinsfile"));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.Request first = new PostSyncService.Request(
                "local", "app", "master", "r", List.of("manual"), "X", Map.of("TARGET", "eu"), 0, null, false, null);
        PostSyncService.schedule(job, prop, first); // bootstraps TARGET
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        job.removeProperty(hudson.model.ParametersDefinitionProperty.class);
        PostSyncService.Request retry = new PostSyncService.Request(
                "local",
                "app",
                "master",
                "r",
                List.of("manual"),
                "X",
                Map.of("TARGET", "eu"),
                0,
                null,
                true,
                prop.postSync.requestId);
        assertNull(PostSyncService.schedule(job, prop, retry));
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);
        assertNull(job.getProperty(hudson.model.ParametersDefinitionProperty.class), "not recreated");
    }

    /** An inline script cannot be verified, so it is never retried as the same build. */
    @Test
    void inlineScriptIsNotRetried(JenkinsRule j) throws Exception {
        WorkflowJob job = failing(j, "error 'boom'");
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition("echo 'other code'", true));
        assertNull(PostSyncService.schedule(job, prop, now(true, prop.postSync.requestId)));
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);
        assertTrue(prop.postSync.message.contains("cannot") || prop.postSync.message.contains("verified"));
    }

    /** Dispatch checks what the queued retry carries, and an automatic one's approval. */
    @Test
    void queuedRetryCheckedOnItsOwnAndAgainstItsApproval(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(scm("deploy/staging.Jenkinsfile"));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        String staging = PostSyncService.inputs(job, prop);
        hudson.model.Queue.Item retry = queue(j, job, "old-attempt", null, staging);
        job.setDefinition(scm("deploy/production.Jenkinsfile"));
        prop.postSync = new PostSyncState();
        prop.postSync.requestId = "newer-attempt"; // a newer request replaced the latest attempt
        assertTrue(new ApprovedDefinitionDispatcher().canRun(retry) != null, "still checked against its own inputs");
        j.jenkins.getQueue().clear();

        // automatic retry, inputs unchanged, but its source no longer approves automatic builds (here: removed)
        prop.source = "local";
        prop.repository = "app";
        prop.managedPath = "p";
        prop.seal(); // ownership as the plugin writes it
        String production = PostSyncService.inputs(job, prop);
        PostSyncService.Approved approved = new PostSyncService.Approved(
                "file:///nonexistent/app.git", null, "master", "deploy/production.Jenkinsfile", false, List.of(), "p");
        hudson.model.Queue.Item auto = queue(j, job, "auto-attempt", approved, production);
        var blocked = new ApprovedDefinitionDispatcher().canRun(auto);
        assertTrue(blocked != null && blocked.getShortDescription().contains("source"), String.valueOf(blocked));
        j.jenkins.getQueue().clear();
    }

    static hudson.model.Queue.Item queue(
            JenkinsRule j, WorkflowJob job, String attempt, PostSyncService.Approved approved, String inputs) {
        RepositorySyncCause cause = new RepositorySyncCause(
                "local", "app", "master", "r", List.of("manual"), "X", attempt, approved, inputs);
        return hudson.model.Queue.getInstance()
                .schedule2(job, 3600, List.of(new hudson.model.CauseAction(cause)))
                .getItem();
    }

    /** A merge target (or any checkout option) cannot be verified, so it is not retried. */
    @Test
    void checkoutWithMergeOptionIsNotRetried(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(merging("staging"));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        job.setDefinition(merging("production")); // only the merge target changes
        assertNull(PostSyncService.schedule(job, prop, now(true, prop.postSync.requestId)));
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);
    }

    static org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition merging(String target) {
        hudson.plugins.git.GitSCM git = new hudson.plugins.git.GitSCM("file:///nonexistent/app.git");
        git.getExtensions()
                .add(new hudson.plugins.git.extensions.impl.PreBuildMerge(
                        new hudson.plugins.git.UserMergeOptions("origin", target, null, null)));
        return new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(git, "Jenkinsfile");
    }

    /** A retry and a new build never share a queue item, so rejecting one keeps the other. */
    @Test
    void rejectedRetryLeavesTheNewBuildQueued(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(scm("deploy/staging.Jenkinsfile"));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        discovered(prop, "deploy/staging.Jenkinsfile");
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        PostSyncService.schedule(job, prop, request(true, prop.postSync.requestId)); // quiet period: queued
        hudson.model.Queue.Item retry = j.jenkins.getQueue().getItems(job).get(0);
        job.setDefinition(scm("deploy/production.Jenkinsfile"));
        PostSyncService.schedule(job, prop, request(false, null)); // the explicit new build, same parameters
        assertEquals(2, j.jenkins.getQueue().getItems(job).size(), "not merged");
        assertTrue(new ApprovedDefinitionDispatcher().canRun(retry) != null);
        for (int i = 0; i < 100 && j.jenkins.getQueue().getItems(job).size() != 1; i++) {
            Thread.sleep(100);
        }
        assertEquals(1, j.jenkins.getQueue().getItems(job).size(), "only the stale retry is cancelled");
        j.jenkins.getQueue().clear();
    }

    /** A parameter persisted without a value is a named binding error, not a crash. */
    @Test
    void parameterWithoutValueIsABindError(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.BooleanParameterDefinition("DEPLOY", false, null)));
        java.util.Map<String, Object> values = new java.util.HashMap<>();
        values.put("DEPLOY", null);
        ParameterBinder.BindException e =
                assertThrows(ParameterBinder.BindException.class, () -> ParameterBinder.bind(job, values));
        assertTrue(e.getMessage().contains("'DEPLOY' has no value"), e.getMessage());
    }

    /** A failed recovery save leaves memory as on disk; the next recovery persists it. */
    @Test
    void failedRecoverySaveIsRetried(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition("echo 'ok'", true));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status);
        prop.postSync.status = PostSyncState.Status.RUNNING; // as saved before the completion event was missed
        prop.lastSuccessfulPostSyncHash = null;
        job.save();
        File dir = job.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            assertThrows(java.io.IOException.class, () -> PostSyncService.recover(job, prop, null));
        } finally {
            dir.setWritable(true);
        }
        assertEquals(PostSyncState.Status.RUNNING, prop.postSync.status, "memory matches what is on disk");
        assertNull(prop.lastSuccessfulPostSyncHash);
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status, "persisted once storage is back");
        assertEquals("X", prop.lastSuccessfulPostSyncHash);
    }

    @org.jvnet.hudson.test.TestExtension("runStillBuildingIsNotRecoveredAsFinished")
    public static class Saves extends hudson.model.listeners.SaveableListener {
        static final java.util.concurrent.atomic.AtomicInteger count = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public void onChange(hudson.model.Saveable o, hudson.XmlFile file) {
            if (o instanceof WorkflowJob) {
                count.incrementAndGet();
            }
        }
    }

    /** A failed save when a build completes leaves it in flight; recovery then records it. */
    @Test
    void failedCompletionSaveIsRecovered(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition("echo 'ok'", true));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        org.jenkinsci.plugins.workflow.job.WorkflowRun run = job.getLastBuild();
        prop.postSync.status = PostSyncState.Status.RUNNING; // as saved when it started
        prop.lastSuccessfulPostSyncHash = null;
        job.save();
        File dir = job.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            j.jenkins
                    .getExtensionList(hudson.model.listeners.RunListener.class)
                    .get(PostSyncService.Runs.class)
                    .onCompleted(run, hudson.model.TaskListener.NULL);
        } finally {
            dir.setWritable(true);
        }
        assertEquals(PostSyncState.Status.RUNNING, prop.postSync.status, "memory matches what is on disk");
        assertNull(prop.lastSuccessfulPostSyncHash);
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.SUCCESS, prop.postSync.status);
        assertEquals("X", prop.lastSuccessfulPostSyncHash);
    }

    /** With repositoryChanged, a new commit makes a queued retry another build. */
    @Test
    void revisionCountsForRetriesOnlyWhenRepositoryChangesTrigger(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(scm("Jenkinsfile"));
        ManagedJobProperty prop = new ManagedJobProperty();
        job.addProperty(prop);
        sealed(job);
        prop.executionRevision = "A";
        String atA = PostSyncService.inputs(job, prop);
        prop.executionRevision = "B";
        assertEquals(atA, PostSyncService.inputs(job, prop), "an unwatched commit is not an input by default");
        prop.postSyncByRevision = true;
        String atB = PostSyncService.inputs(job, prop);
        prop.executionRevision = "A";
        assertFalse(atB.equals(PostSyncService.inputs(job, prop)), "but is with repositoryChanged");
    }

    /** A refusal that cannot be saved leaves the attempt retryable, as it is on disk. */
    @Test
    void unsavedRefusalKeepsTheAttemptRetryable(JenkinsRule j) throws Exception {
        WorkflowJob job = failing(j, "error 'boom'"); // inline script: a retry of it is refused
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        PostSyncService.schedule(job, prop, now(false, null));
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        String failed = prop.postSync.requestId;
        File dir = job.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            assertThrows(java.io.IOException.class, () -> PostSyncService.schedule(job, prop, now(true, failed)));
        } finally {
            dir.setWritable(true);
        }
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        assertTrue(prop.postSync.retryable());
    }

    /** Rejecting a merged item records the job's current attempt, whichever cause it is. */
    @Test
    void mergedRejectionRecordsTheCurrentAttempt(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "app";
        PostSyncState st = new PostSyncState();
        st.intentId = "B";
        st.requestId = "b-attempt";
        st.status = PostSyncState.Status.QUEUED; // the newer request, merged after A
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);
        PostSyncService.Approved ok = new PostSyncService.Approved(
                "file:///nonexistent/app.git", null, "master", "Jenkinsfile", false, List.of(), "p");
        hudson.model.Queue q = j.jenkins.getQueue();
        q.schedule2(
                job,
                3600,
                List.of(new hudson.model.CauseAction(
                        new RepositorySyncCause(
                                "local", "app", "master", "r1", List.of("created"), "A", "a-attempt", ok, null),
                        new RepositorySyncCause(
                                "local", "app", "master", "r2", List.of("created"), "B", "b-attempt", ok, null))));
        hudson.model.Queue.Item item = q.getItems(job).get(0);
        // the source "local" is not configured: automatic builds are no longer approved
        assertTrue(new ApprovedDefinitionDispatcher().canRun(item) != null);
        for (int i = 0; i < 100 && !q.getItems(job).isEmpty(); i++) {
            Thread.sleep(50);
        }
        assertEquals(PostSyncState.Status.SUPPRESSED, prop.postSync.status, "held back by policy, not cancelled");
        assertTrue(prop.postSync.message.contains("rejected at dispatch"), prop.postSync.message);
    }

    /** An older attempt's build never matches a newer request that was never enqueued. */
    @Test
    void numberedBuildNeverMatchesAnUnenqueuedRequest(JenkinsRule j) {
        PostSyncState held = new PostSyncState();
        held.intentId = "A"; // the same inputs again (a rollback), held back by policy: no attempt ID
        held.status = PostSyncState.Status.SUPPRESSED;
        RepositorySyncCause oldBuild = new RepositorySyncCause(
                "local", "app", "master", "r", List.of("created"), "A", "old-attempt", null, null);
        assertFalse(PostSyncService.matches(List.of(oldBuild), held));
        // causes from before attempts were tracked still match a state without one
        RepositorySyncCause legacy =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "A", null, null, null);
        assertTrue(PostSyncService.matches(List.of(legacy), held));
    }

    /** Filters of removed sources are dropped once the configuration moves on. */
    @Test
    void removedSourcesDropTheirCompiledFilters(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        job.addProperty(prop);
        sealed(job);
        var cfg = io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get();
        for (String name : List.of("temp", "kept")) {
            io.jenkins.plugins.rjd.config.DiscoverySource s =
                    new io.jenkins.plugins.rjd.config.DiscoverySource(name, "git");
            s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://git.example.com/app")));
            cfg.setSources(List.of(s));
            prop.source = name;
            prop.repository = "app";
            prop.managedPath = "p";
            prop.seal(); // ownership as the plugin writes it
            ApprovedDefinitionDispatcher.rejection(
                    job,
                    new RepositorySyncCause(
                            name,
                            "app",
                            "master",
                            "r",
                            List.of("created"),
                            "X",
                            "x",
                            new PostSyncService.Approved(
                                    "https://git.example.com/app",
                                    null,
                                    "master",
                                    "Jenkinsfile",
                                    false,
                                    List.of(),
                                    "p"),
                            null));
        }
        assertEquals(1, ApprovedDefinitionDispatcher.cachedMatchers(), "only the current configuration's source");
    }

    /** A default resolved anew on each lookup, like "last successful build": "41" twice, then "42". */
    public static class Moving extends hudson.model.StringParameterDefinition {
        static final java.util.concurrent.atomic.AtomicInteger LOOKUPS =
                new java.util.concurrent.atomic.AtomicInteger();

        public Moving() {
            super("UPSTREAM", "");
        }

        @Override
        public hudson.model.StringParameterValue getDefaultParameterValue() {
            return new hudson.model.StringParameterValue("UPSTREAM", LOOKUPS.incrementAndGet() <= 2 ? "41" : "42");
        }
    }

    /** A retry queues exactly the parameter values it compared. */
    @Test
    void retryQueuesTheValuesItCompared(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(scm("Jenkinsfile"));
        job.addProperty(new hudson.model.ParametersDefinitionProperty(new Moving()));
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        discovered(prop, "Jenkinsfile");
        Moving.LOOKUPS.set(0);
        PostSyncService.schedule(job, prop, now(false, null)); // lookup 1: 41
        j.waitUntilNoActivity();
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        PostSyncService.schedule(
                job, prop, request(true, prop.postSync.requestId)); // lookup 2: 41, compared and queued
        hudson.model.Queue.Item queued = j.jenkins.getQueue().getItems(job).get(0);
        assertEquals(
                "41",
                queued.getAction(hudson.model.ParametersAction.class)
                        .getParameter("UPSTREAM")
                        .getValue());
        j.jenkins.getQueue().clear();
    }

    /** A retry rejected at dispatch needs an explicit new build; it is never replayed. */
    @Test
    void retryRejectedAtDispatchIsNotReplayable(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "app";
        PostSyncState st = new PostSyncState();
        st.intentId = "A";
        st.requestId = "retry-attempt";
        st.status = PostSyncState.Status.QUEUED;
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);
        PostSyncService.Approved ok = new PostSyncService.Approved(
                "file:///nonexistent/app.git", null, "master", "Jenkinsfile", false, List.of(), "p");
        hudson.model.Queue q = j.jenkins.getQueue();
        q.schedule2(
                job,
                3600,
                List.of(new hudson.model.CauseAction(new RepositorySyncCause(
                        "local", "app", "master", "r", List.of("created"), "A", "retry-attempt", ok, "inputs"))));
        // the source no longer approves automatic builds (here: not configured)
        assertTrue(new ApprovedDefinitionDispatcher().canRun(q.getItems(job).get(0)) != null);
        for (int i = 0; i < 100 && !q.getItems(job).isEmpty(); i++) {
            Thread.sleep(50);
        }
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status, prop.postSync.message);
        assertFalse(prop.postSync.retryable());
    }

    /** A refusal is decided again on the live job before it is recorded: a rolled-back change refuses nothing. */
    @Test
    void refusalIsRecheckedBeforeItIsRecorded(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig("https://git.example/app", null, null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("refs/heads/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        ManagedJobProperty prop = new ManagedJobProperty();
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.requestId = "attempt-2";
        st.status = PostSyncState.Status.QUEUED;
        prop.postSync = st;
        prop.source = "local";
        prop.repository = "app";
        prop.managedPath = "p";
        prop.seal(); // ownership as the plugin writes it
        job.addProperty(prop);
        sealed(job);
        prop.lastAppliedHash = "applied";
        RepositorySyncCause retry = new RepositorySyncCause(
                "local",
                "app",
                "master",
                "r",
                List.of("manual"),
                "X",
                "attempt-2",
                null,
                PostSyncService.inputs(job, prop));
        assertTrue(jenkins.model.ParameterizedJobMixIn.scheduleBuild2(job, 3600, new hudson.model.CauseAction(retry))
                != null);
        long id = j.jenkins.getQueue().getItem(job).getId();
        // canRun saw other inputs, but the save that changed them was rolled back: nothing to refuse any more
        ApprovedDefinitionDispatcher.reject(job, id);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status, "nothing recorded");
        assertTrue(j.jenkins.getQueue().getItem(job) != null, "not cancelled");
        // inputs really changed: refused when checked again, then recorded and cancelled
        prop.lastAppliedHash = "changed";
        ApprovedDefinitionDispatcher.reject(job, id);
        assertEquals(PostSyncState.Status.INPUTS_CHANGED, prop.postSync.status);
        assertNull(j.jenkins.getQueue().getItem(job), "cancelled");
    }

    /** Recovery from a queue view taken before an item was queued still finds it: never marked lost. */
    @Test
    void itemQueuedAfterTheQueueViewIsFound(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        PostSyncState st = new PostSyncState();
        st.intentId = "X";
        st.requestId = "attempt-1";
        st.status = PostSyncState.Status.QUEUED;
        prop.postSync = st;
        job.addProperty(prop);
        sealed(job);
        var before = PostSyncService.queueByTask();
        jenkins.model.ParameterizedJobMixIn.scheduleBuild2(
                job,
                3600,
                new hudson.model.CauseAction(new RepositorySyncCause(
                        "local", "app", "master", "r", List.of("manual"), "X", "attempt-1", null, null)));
        PostSyncService.recover(job, prop, before);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status);
        assertEquals(j.jenkins.getQueue().getItem(job).getId(), prop.postSync.queueId);
        // from a view that has it, without another lookup
        prop.postSync.queueId = -1;
        PostSyncService.recover(job, prop, PostSyncService.queueByTask());
        assertEquals(j.jenkins.getQueue().getItem(job).getId(), prop.postSync.queueId);
    }

    /** A queue result that cannot be saved leaves memory as on disk; recovery then finds the queued build. */
    @Test
    void unsavedQueueResultStaysAsOnDisk(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        job.addProperty(new ManagedJobProperty());
        sealed(job);
        ManagedJobProperty prop = job.getProperty(ManagedJobProperty.class);
        ReadOnlyOnceQueued.dir = job.getRootDir(); // the scheduling save succeeded, the next one fails
        try {
            assertThrows(java.io.IOException.class, () -> PostSyncService.schedule(job, prop, request(false, null)));
        } finally {
            ReadOnlyOnceQueued.dir = null;
            job.getRootDir().setWritable(true);
        }
        assertEquals(PostSyncState.Status.SCHEDULING, prop.postSync.status, "as saved");
        PostSyncService.recover(job, prop, null);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status);
        assertEquals(j.jenkins.getQueue().getItem(job).getId(), prop.postSync.queueId);
    }

    @org.jvnet.hudson.test.TestExtension("unsavedQueueResultStaysAsOnDisk")
    public static class ReadOnlyOnceQueued extends hudson.model.queue.QueueListener {
        static volatile File dir;

        @Override
        public void onEnterWaiting(hudson.model.Queue.WaitingItem wi) {
            File d = dir;
            if (d != null) {
                d.setWritable(false);
            }
        }
    }

    /** Ownership as the plugin writes it: sealed at the job's path (listeners and recovery ignore anything else). */
    static void sealed(org.jenkinsci.plugins.workflow.job.WorkflowJob job) {
        io.jenkins.plugins.rjd.ownership.ManagedJobProperty p =
                job.getProperty(io.jenkins.plugins.rjd.ownership.ManagedJobProperty.class);
        p.managedPath = job.getFullName();
        p.seal();
    }
}
