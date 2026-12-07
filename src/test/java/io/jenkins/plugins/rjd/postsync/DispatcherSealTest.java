package io.jenkins.plugins.rjd.postsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import java.util.List;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class DispatcherSealTest {
    private static final String CHANGED = "job ownership changed since the request was approved";

    /** A queued retry refused for a plain-HTTP checkout is retired: never replayed as a new build once fixed. */
    @Test
    void plainHttpRefusalRetiresRetries(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "plain");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "http://127.0.0.1:9/app.git", null, null, "creds")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        RepositorySyncCause retry =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "i", "a2", null, "inputs");
        job.scheduleBuild2(3600, new hudson.model.CauseAction(retry));
        assertEquals(
                io.jenkins.plugins.rjd.ownership.PostSyncState.Status.INPUTS_CHANGED,
                ApprovedDefinitionDispatcher.refusal(job, j.jenkins.getQueue().getItem(job))
                        .status());
        j.jenkins.getQueue().clear();
        RepositorySyncCause first =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "i", "a", null, null);
        job.scheduleBuild2(3600, new hudson.model.CauseAction(first));
        assertEquals(
                io.jenkins.plugins.rjd.ownership.PostSyncState.Status.SUPPRESSED,
                ApprovedDefinitionDispatcher.refusal(job, j.jenkins.getQueue().getItem(job))
                        .status());
        j.jenkins.getQueue().clear();
        // merged into one item (an older request and the current retry): the current attempt decides, either order
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.postSync = new io.jenkins.plugins.rjd.ownership.PostSyncState();
        prop.postSync.intentId = "i";
        prop.postSync.requestId = "a2";
        job.addProperty(prop);
        for (List<hudson.model.Cause> order :
                List.of(List.<hudson.model.Cause>of(first, retry), List.<hudson.model.Cause>of(retry, first))) {
            job.scheduleBuild2(3600, new hudson.model.CauseAction(order));
            assertEquals(
                    io.jenkins.plugins.rjd.ownership.PostSyncState.Status.INPUTS_CHANGED,
                    ApprovedDefinitionDispatcher.refusal(
                                    job, j.jenkins.getQueue().getItem(job))
                            .status(),
                    order.toString());
            j.jenkins.getQueue().clear();
        }
    }

    /** A queued automatic build is refused once its job's ownership seal is broken, as the scanner sees it. */
    @Test
    void dispatchNeedsSealedOwnership(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "p");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "app";
        prop.managedPath = "p";
        prop.seal();
        job.addProperty(prop);
        PostSyncService.Approved approved =
                new PostSyncService.Approved("https://h/app", null, "master", "Jenkinsfile", false, List.of(), "p");
        RepositorySyncCause cause =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "i", "a", approved, null);
        assertNotEquals(CHANGED, ApprovedDefinitionDispatcher.rejection(job, cause));
        RepositorySyncCause elsewhere = new RepositorySyncCause(
                "local",
                "app",
                "master",
                "r",
                List.of("created"),
                "i",
                "a",
                new PostSyncService.Approved(
                        "https://h/app", null, "master", "Jenkinsfile", false, List.of(), "team-a/p"),
                null);
        assertEquals(
                "the job moved since the request was approved", ApprovedDefinitionDispatcher.rejection(job, elsewhere));
        prop.remote = "https://elsewhere.example.com/x"; // e.g. a restored config.xml
        assertEquals(CHANGED, ApprovedDefinitionDispatcher.rejection(job, cause));
    }

    /** A cancellation recorded after the job was deleted never writes the deleted job back to disk. */
    @Test
    void lateCancellationNeverRecreatesADeletedJob(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "gone");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "app";
        prop.managedPath = "gone";
        prop.seal();
        io.jenkins.plugins.rjd.ownership.PostSyncState st = new io.jenkins.plugins.rjd.ownership.PostSyncState();
        st.intentId = "i";
        st.requestId = "a";
        st.queueId = -1;
        st.status = io.jenkins.plugins.rjd.ownership.PostSyncState.Status.QUEUED;
        prop.postSync = st;
        job.addProperty(prop);
        java.io.File dir = job.getRootDir();
        job.delete();
        RepositorySyncCause cause =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "i", "a", null, null);
        PostSyncService.recordCancellation(job, prop, List.of(cause), 7);
        org.junit.jupiter.api.Assertions.assertFalse(dir.exists(), "no config.xml written back");
        assertEquals(io.jenkins.plugins.rjd.ownership.PostSyncState.Status.QUEUED, prop.postSync.status);
    }

    /** A recorded queue ID never cancels another job's build, even with matching attempt IDs. */
    @Test
    void supersededCancelsOnlyItsOwnJobsItem(JenkinsRule j) throws Exception {
        WorkflowJob mine = j.createProject(WorkflowJob.class, "mine");
        WorkflowJob other = j.createProject(WorkflowJob.class, "other");
        RepositorySyncCause cause =
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "i", "a", null, null);
        other.scheduleBuild2(3600, new hudson.model.CauseAction(cause));
        hudson.model.Queue.Item q = j.jenkins.getQueue().getItem(other);
        org.junit.jupiter.api.Assertions.assertNotNull(q);
        io.jenkins.plugins.rjd.ownership.PostSyncState st = new io.jenkins.plugins.rjd.ownership.PostSyncState();
        st.intentId = "i";
        st.requestId = "a";
        PostSyncService.cancelSuperseded(mine, q.getId(), st);
        org.junit.jupiter.api.Assertions.assertNotNull(j.jenkins.getQueue().getItem(other), "still queued");
        j.jenkins.getQueue().clear();
    }
}
