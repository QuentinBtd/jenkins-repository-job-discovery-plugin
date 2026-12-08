package io.jenkins.plugins.rjd.postsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.CauseAction;
import hudson.model.Descriptor.FormException;
import hudson.model.Queue;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.QueueTaskDispatcher;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import java.util.List;
import java.util.Map;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

/** The global maximum of post-sync builds running at once. */
class ConcurrencyDispatcherTest {
    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    /** Two builds ready in the same queue pass: only one starts. */
    @Test
    void secondBuildWaitsForTheFirst() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration config = RepositoryJobDiscoveryConfiguration.get();
            assertEquals(10, config.getMaxConcurrentPostSyncBuilds(), "default");
            assertThrows(IllegalArgumentException.class, () -> config.setMaxConcurrentPostSyncBuilds(0));
            for (String typo : List.of("1.9", "abc", "0")) {
                assertThrows(
                        FormException.class,
                        () -> config.configure(
                                (org.kohsuke.stapler.StaplerRequest2) null,
                                JSONObject.fromObject(Map.of("maxConcurrentPostSyncBuilds", typo))),
                        typo);
            }
            config.setMaxConcurrentPostSyncBuilds(1);
            WorkflowJob a = job(j, "a");
            WorkflowJob b = job(j, "b");
            Queue.withLock(() -> {
                schedule(a);
                schedule(b);
            });
            WorkflowRun first = waitForStart(a, b);
            WorkflowJob held = first.getParent() == a ? b : a;
            Queue.getInstance().maintain();
            assertNull(held.getLastBuild(), "only one started");
            Queue.Item waiting = Queue.getInstance().getItem(held);
            assertTrue(
                    waiting.getCauseOfBlockage().getShortDescription().contains("limit reached"), "held in the queue");
            // a build without the plugin's cause is not limited
            WorkflowJob other = j.createProject(WorkflowJob.class, "other");
            other.setDefinition(new CpsFlowDefinition("echo 'x'", true));
            j.buildAndAssertSuccess(other);
            first.doStop();
            j.waitForCompletion(first);
            WorkflowRun second = waitForStart(held);
            second.doStop();
            j.waitForCompletion(second);
        });
    }

    /** A post-sync build resumed after a restart still holds its slot. */
    @Test
    void resumedBuildKeepsItsSlot() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(1);
            WorkflowJob a = job(j, "a");
            schedule(a);
            j.waitForMessage("Sleeping for", waitForStart(a)); // the program is saved, so it resumes
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            schedule(b);
        });
        sessions.then(j -> {
            WorkflowJob a = j.jenkins.getItemByFullName("a", WorkflowJob.class);
            WorkflowJob b = j.jenkins.getItemByFullName("b", WorkflowJob.class);
            WorkflowRun first = a.getLastBuild();
            // held by the limit, not only by the startup gate, while the reattachment is held back
            assertBlockedByLimit(b, "held by the limit");
            assertTrue(first.isBuilding(), "resumed");
            assertNull(first.getExecutor(), "not reattached yet");
            assertNull(b.getLastBuild(), "the queued build waits for the resumed one");
            assertNotNull(Queue.getInstance().getItem(b));
            HoldReattachment.held = false;
            Queue.getInstance().scheduleMaintenance();
            for (int i = 0; i < 300 && first.getExecutor() == null; i++) { // a stop before that waits for the sleep
                Thread.sleep(100);
            }
            assertNotNull(first.getExecutor(), "reattached");
            // reattached, it is in the resumed set and on an executor: still one slot
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(2);
            Queue.getInstance().scheduleMaintenance();
            j.assertBuildStatusSuccess(j.waitForCompletion(waitForStart(b)));
            WorkflowJob c = job(j, "c");
            schedule(c);
            WorkflowRun third = waitForStart(c);
            j.waitForMessage("Sleeping for", third);
            WorkflowJob d = job(j, "d");
            schedule(d);
            assertBlockedByLimit(d, "a third waits");
            for (WorkflowRun r : List.of(first, third)) {
                r.doStop();
                j.waitForCompletion(r);
            }
            WorkflowRun fourth = waitForStart(d);
            j.waitForMessage("Sleeping for", fourth);
            fourth.doStop();
            j.waitForCompletion(fourth);
        });
    }

    /** A run missing from the saved list of running Pipelines (abrupt stop) still holds its slot. */
    @Test
    void runMissingFromTheSavedListKeepsItsSlot() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(1);
            WorkflowJob a = job(j, "a");
            schedule(a);
            WorkflowRun run = waitForStart(a);
            j.waitForMessage("Sleeping for", run);
            ManagedJobProperty p = new ManagedJobProperty();
            p.postSync = new PostSyncState(); // a newer request replaced the one that started it: no build number
            p.postSync.status = PostSyncState.Status.QUEUED;
            a.addProperty(p);
            org.jenkinsci.plugins.workflow.flow.FlowExecutionList.get().unregister(run.asFlowExecutionOwner());
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            schedule(b);
        });
        sessions.then(j -> {
            WorkflowJob b = j.jenkins.getItemByFullName("b", WorkflowJob.class);
            assertBlockedByLimit(b, "held by the run missing from the list");
            WorkflowRun first =
                    j.jenkins.getItemByFullName("a", WorkflowJob.class).getLastBuild();
            for (int i = 0; i < 300 && first.getExecutor() == null; i++) {
                Thread.sleep(100);
            }
            first.doStop();
            j.waitForCompletion(first);
            j.assertBuildStatusSuccess(j.waitForCompletion(waitForStart(b)));
        });
    }

    /** A build record saved without its Pipeline (stopped while starting) holds no slot. */
    @Test
    void recordWithoutPipelineHoldsNoSlot() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(1);
            WorkflowJob a = job(j, "a");
            WorkflowRun partial = a.createExecutable(); // saved, never started: no execution, no result
            ManagedJobProperty p = new ManagedJobProperty(); // the attempt it was for, so restart recovery reads it
            p.postSync = new PostSyncState();
            p.postSync.status = PostSyncState.Status.RUNNING;
            p.postSync.buildNumber = partial.getNumber();
            a.addProperty(p);
            partial.addAction(new CauseAction(
                    new RepositorySyncCause("local", "app", "master", "r", List.of("manual"), "i-a", "a", null, null)));
            partial.save();
        });
        sessions.then(j -> {
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            schedule(b);
            j.assertBuildStatusSuccess(j.waitForCompletion(waitForStart(b)));
        });
    }

    /**
     * An ordinary request for a job whose post-sync request waits for a slot runs at once: the post-sync build
     * holding the slot may be waiting for it (a build step).
     */
    @Test
    void ordinaryRequestRunsBesideAWaitingOne() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(1);
            WorkflowJob a = job(j, "a");
            schedule(a);
            WorkflowRun first = waitForStart(a);
            // an operator's request: kept apart from any other, one without causes included
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            ManagedJobProperty p = new ManagedJobProperty();
            b.addProperty(p);
            PostSyncService.schedule(
                    b,
                    p,
                    new PostSyncService.Request(
                            "local", "app", "master", "r", List.of("manual"), "i-b", Map.of(), 0, null, false, null));
            assertBlockedByLimit(b, "the post-sync request waits");
            WorkflowRun separate = b.scheduleBuild2(0).get();
            assertTrue(separate.getCauses().stream().noneMatch(c -> c instanceof RepositorySyncCause), "not merged");
            // a request queued before post-sync requests were all keyed: not held
            WorkflowJob c = j.createProject(WorkflowJob.class, "c");
            c.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            Queue.getInstance()
                    .schedule2(
                            c,
                            0,
                            List.of(new CauseAction(new RepositorySyncCause(
                                    "local", "app", "master", "r", List.of("manual"), "i-c", "a", null, null))));
            WorkflowRun unkeyed = j.waitForCompletion(waitForStart(c));
            // a keyed request with another cause folded into it: not held
            WorkflowJob d = j.createProject(WorkflowJob.class, "d");
            d.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            Queue.withLock(() -> {
                schedule(d);
                new CauseAction(new hudson.model.Cause.UserIdCause())
                        .foldIntoExisting(Queue.getInstance().getItem(d), d, List.of());
            });
            WorkflowRun mixed = j.waitForCompletion(waitForStart(d));
            for (WorkflowRun r : List.of(separate, unkeyed, mixed)) {
                j.assertBuildStatusSuccess(r);
            }
            assertTrue(first.isBuilding(), "both ran while the slot is held");
            first.doStop();
            j.waitForCompletion(first);
            j.waitUntilNoActivity(); // the post-sync request it released
        });
    }

    /** Waits until the job's queued request is held by the limit, not by anything else. */
    private static void assertBlockedByLimit(WorkflowJob job, String what) throws InterruptedException {
        String why = null;
        for (int i = 0; i < 300 && (why == null || !why.contains("limit reached")); i++) {
            Queue.getInstance().maintain();
            Thread.sleep(100);
            Queue.Item item = Queue.getInstance().getItem(job);
            why = item == null || item.getCauseOfBlockage() == null
                    ? null
                    : item.getCauseOfBlockage().getShortDescription();
        }
        assertTrue(why != null && why.contains("limit reached"), what + ": " + job.getName() + " held by " + why);
    }

    /** A build finished but still on its executor (being finalized) holds no slot, then or afterwards. */
    @Test
    void finishedBuildReleasesItsSlotBeforeItsExecutorGoes() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(1);
            WorkflowJob a = job(j, "a");
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            schedule(a);
            WorkflowRun first = waitForStart(a);
            schedule(b);
            assertBlockedByLimit(b, "held while a runs");
            first.doStop(); // a queue check runs while it is finalized (CheckWhileFinalizing)
            j.waitForCompletion(first);
            j.assertBuildStatusSuccess(j.waitForCompletion(waitForStart(b)));
            assertTrue(CheckWhileFinalizing.checked, "checked while a was finalized");
            assertFalse(CheckWhileFinalizing.heldThen, "already free while a still had its executor");
        });
    }

    /** Checks the queue while job a's build is finalized, on its executor (before the executor is removed). */
    @TestExtension("finishedBuildReleasesItsSlotBeforeItsExecutorGoes")
    public static class CheckWhileFinalizing extends hudson.model.listeners.RunListener<WorkflowRun> {
        static volatile boolean checked;
        static volatile boolean heldThen;

        @Override
        public void onFinalized(WorkflowRun run) {
            if (run.getParent().getName().equals("a")) {
                Queue.getInstance().maintain();
                WorkflowJob b = (WorkflowJob) jenkins.model.Jenkins.get().getItem("b");
                Queue.Item item = Queue.getInstance().getItem(b);
                heldThen = item != null
                        && item.getCauseOfBlockage() != null
                        && item.getCauseOfBlockage().getShortDescription().contains("limit reached");
                checked = true;
            }
        }
    }

    /** A configuration saved before the limit existed gets the default, and post-sync builds run. */
    @Test
    void configurationWithoutTheLimitGetsTheDefault() throws Throwable {
        sessions.then(j -> {
            RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(3);
            java.io.File xml = new java.io.File(
                    j.jenkins.getRootDir(), RepositoryJobDiscoveryConfiguration.class.getName() + ".xml");
            String saved = java.nio.file.Files.readString(xml.toPath());
            assertTrue(saved.contains("<maxConcurrentPostSyncBuilds>3</maxConcurrentPostSyncBuilds>"), saved);
            java.nio.file.Files.writeString(
                    xml.toPath(), saved.replace("<maxConcurrentPostSyncBuilds>3</maxConcurrentPostSyncBuilds>", ""));
        });
        sessions.then(j -> {
            assertEquals(10, RepositoryJobDiscoveryConfiguration.get().getMaxConcurrentPostSyncBuilds());
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            schedule(b);
            j.assertBuildStatusSuccess(j.waitForCompletion(waitForStart(b)));
        });
    }

    /** Managed jobs that could not be listed after the restart keep post-sync builds back until a retry lists them. */
    @Test
    void failedReadIsRetriedThenTheQueueOpens() throws Throwable {
        sessions.then(j -> {
            j.jenkins.createProject(FailingFolder.class, "f");
            WorkflowJob b = j.createProject(WorkflowJob.class, "b");
            b.setDefinition(new CpsFlowDefinition("echo 'started'", true));
            FailingFolder.fail = true;
        });
        sessions.then(j -> {
            WorkflowJob b = j.jenkins.getItemByFullName("b", WorkflowJob.class);
            schedule(b);
            String why = null;
            for (int i = 0; i < 300 && (why == null || !why.contains("could not count")); i++) {
                Queue.getInstance().maintain();
                Thread.sleep(100);
                Queue.Item item = Queue.getInstance().getItem(b);
                why = item == null || item.getCauseOfBlockage() == null
                        ? null
                        : item.getCauseOfBlockage().getShortDescription();
            }
            assertTrue(why != null && why.contains("could not count"), "held while f cannot be listed: " + why);
            FailingFolder.fail = false; // the retry, 30 seconds later, lists it
            WorkflowRun run = null;
            for (int i = 0; i < 600 && (run = b.getLastBuild()) == null; i++) {
                Queue.getInstance().maintain();
                Thread.sleep(100);
            }
            assertNotNull(run, "started once the retry listed the jobs");
            j.assertBuildStatusSuccess(j.waitForCompletion(run));
        });
    }

    /** A folder whose jobs the dispatcher cannot list while {@link #fail} is set. */
    public static class FailingFolder extends com.cloudbees.hudson.plugins.folder.Folder {
        static volatile boolean fail;

        public FailingFolder(hudson.model.ItemGroup parent, String name) {
            super(parent, name);
        }

        @Override
        public java.util.Collection<hudson.model.TopLevelItem> getItems() {
            check();
            return super.getItems();
        }

        @Override
        public java.util.Collection<hudson.model.TopLevelItem> getItems(
                java.util.function.Predicate<hudson.model.TopLevelItem> pred) {
            check();
            return super.getItems(pred);
        }

        private static void check() {
            // only for the dispatcher's restart count: Jenkins lists it too while starting
            if (fail
                    && StackWalker.getInstance()
                            .walk(frames -> frames.anyMatch(
                                    f -> f.getClassName().equals(ConcurrencyDispatcher.class.getName())))) {
                throw new IllegalStateException("unreadable (test)");
            }
        }

        @TestExtension("failedReadIsRetriedThenTheQueueOpens")
        public static class DescriptorImpl extends com.cloudbees.hudson.plugins.folder.Folder.DescriptorImpl {
            @Override
            public hudson.model.TopLevelItem newInstance(hudson.model.ItemGroup parent, String name) {
                return new FailingFolder(parent, name);
            }
        }
    }

    /** Keeps resumed Pipelines off their executor: the gap between resumption and reattachment. */
    @TestExtension("resumedBuildKeepsItsSlot")
    public static class HoldReattachment extends QueueTaskDispatcher {
        static volatile boolean held = true;

        @Override
        public CauseOfBlockage canRun(Queue.Item item) {
            return held && item.task.getClass().getSimpleName().equals("AfterRestartTask")
                    ? new CauseOfBlockage() {
                        @Override
                        public String getShortDescription() {
                            return "held by the test";
                        }
                    }
                    : null;
        }
    }

    private static WorkflowJob job(JenkinsRule j, String name) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition("sleep 120", true));
        return job;
    }

    private static void schedule(WorkflowJob job) {
        Queue.getInstance()
                .schedule2(
                        job,
                        0,
                        List.of(
                                new CauseAction(new RepositorySyncCause(
                                        "local",
                                        "app",
                                        "master",
                                        "r",
                                        List.of("manual"),
                                        "i-" + job.getName(),
                                        "a",
                                        null,
                                        null)),
                                new ApprovalAction("manual")));
    }

    /** The first of these jobs to start a build. */
    private static WorkflowRun waitForStart(WorkflowJob... jobs) throws Exception {
        for (int i = 0; i < 300; i++) {
            for (WorkflowJob job : jobs) {
                if (job.getLastBuild() != null) {
                    return job.getLastBuild();
                }
            }
            Thread.sleep(100);
        }
        throw new AssertionError("no build started");
    }
}
