package io.jenkins.plugins.rjd.postsync;

import hudson.Extension;
import hudson.init.InitMilestone;
import hudson.init.Initializer;
import hudson.model.Computer;
import hudson.model.Executor;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.QueueTaskDispatcher;
import hudson.model.queue.WorkUnit;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionList;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionListener;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;

/**
 * Holds post-sync builds in the queue while the global maximum of them is already running, so a scan that requests
 * many builds at once does not start them all together.
 */
@Extension
public class ConcurrencyDispatcher extends QueueTaskDispatcher {
    private static final Logger LOGGER = Logger.getLogger(ConcurrencyDispatcher.class.getName());

    /**
     * Post-sync runs started, or resumed since the last restart, until finalized: counted wherever their executor
     * is (a removed agent, say), and a resumed one before it gets an executor back.
     */
    private static final Set<Run<?, ?>> RUNNING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final String COUNT_FAILED =
            "could not count the running post-sync builds; retrying in 30 seconds, see the controller log";
    private static final String RESUMING = "waiting for running Pipelines to resume after the restart";
    /**
     * Checks that the slots which last showed the limit reached are still taken: while they all hold, no executor
     * scan per waiting item. Read and written under the queue lock, as canRun is called.
     */
    private static volatile List<BooleanSupplier> proof = List.of();
    /** Why no post-sync build may start yet, null once {@link #RUNNING} is known. */
    private static volatile String notReady = RESUMING; // shut until counted: the queue may be restored first

    @Override
    public CauseOfBlockage canRun(Queue.Item item) {
        // only post-sync requests the plugin keys: no other request merges into those, so none waits behind the
        // limit (a build step of the post-sync build holding the last slot, say). One with another cause folded in,
        // or queued before the keys existed, starts unheld and counts when running
        if (!heldBack(item)) {
            return null;
        }
        String wait = notReady;
        if (wait != null) {
            return blockage(wait);
        }
        int max = RepositoryJobDiscoveryConfiguration.get().getMaxConcurrentPostSyncBuilds();
        return full(max) ? blockage("post-sync build limit reached (limit: " + max + ")") : null;
    }

    private static CauseOfBlockage blockage(String why) {
        return new CauseOfBlockage() {
            @Override
            public String getShortDescription() {
                return "Repository Job Discovery: " + why;
            }
        };
    }

    /**
     * Whether {@code max} post-sync builds are started or handed to an executor. Called under the queue lock, as
     * Jenkins calls canRun: the queue's own lists are only refreshed after the whole pass, so work is read from
     * the executors, which a Pipeline gets synchronously when the queue dispatches it.
     */
    // shortcut: a Pipeline whose agent is removed between its run's creation and onStarted (startup, outside the
    // queue lock) is seen neither on an executor nor in RUNNING; track the queue item from dispatch if that matters
    // shortcut: Run.isBuilding is read under the queue lock; for a Pipeline that set its result and keeps running it
    // can wait on the execution's lock (e.g. while it flushes to slow storage), delaying the queue meanwhile; track
    // completion from the run listeners instead if that shows up
    static boolean full(int max) {
        List<BooleanSupplier> last = proof;
        if (last.size() >= max && last.stream().allMatch(BooleanSupplier::getAsBoolean)) {
            return true;
        }
        // by build: a resumed run counts once, before and after it reattaches
        Map<Object, BooleanSupplier> taken = new HashMap<>();
        for (Run<?, ?> run : RUNNING) {
            if (run.isBuilding() && taken.putIfAbsent(run, run::isBuilding) == null && taken.size() >= max) {
                proof = List.copyOf(taken.values());
                return true;
            }
        }
        Jenkins jenkins = Jenkins.get();
        int[] uncertain = {0}; // interrupted executors: each may hide one post-sync build
        // the controller first: where Pipelines usually run
        boolean full = counts(jenkins.toComputer(), taken, max, uncertain);
        if (!full) {
            for (hudson.model.Node n : jenkins.getNodes()) { // not getComputers(): it copies and sorts each call
                if (counts(n.toComputer(), taken, max, uncertain)) {
                    full = true;
                    break;
                }
            }
        }
        proof = full ? List.copyOf(taken.values()) : List.of();
        // an interrupted executor's work is unknown: counted as one possible build for this pass, never cached
        return full || taken.size() + uncertain[0] >= max;
    }

    /**
     * Whether a queue item or run carries a post-sync request. Its stored actions only: neither its causes (a copy)
     * nor getActions(Class), which also asks plugins to build their transient actions.
     */
    private static boolean synced(hudson.model.Actionable a) {
        for (hudson.model.Action action : a.getActions()) {
            if (action instanceof hudson.model.CauseAction ca && ca.findCause(RepositorySyncCause.class) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean heldBack(Queue.Item item) {
        boolean keyed = false;
        boolean synced = false;
        for (hudson.model.Action action : item.getActions()) { // stored only, as in synced
            if (action instanceof ApprovalAction) {
                keyed = true;
            } else if (action instanceof hudson.model.CauseAction ca) {
                for (hudson.model.Cause c : ca.getCauseCounts().keySet()) {
                    if (!(c instanceof RepositorySyncCause)) {
                        return false;
                    }
                    synced = true;
                }
            }
        }
        return keyed && synced;
    }

    /** Adds the post-sync builds on this computer to {@code taken}: whether that reached {@code max}. */
    private static boolean counts(Computer c, Map<Object, BooleanSupplier> taken, int max, int[] uncertain) {
        if (c == null) {
            return false; // a node without a computer (offline, being removed) runs nothing
        }
        for (Executor e : c.getOneOffExecutors()) { // Pipeline runs are flyweight tasks
            // as Queue.maintain does: an interrupted executor's lock is not taken under the queue lock (deadlock)
            if (e.isInterrupted()) {
                uncertain[0]++;
                continue;
            }
            WorkUnit w = e.getCurrentWorkUnit();
            Object slot = slot(e, w);
            if (slot != null && taken.putIfAbsent(slot, () -> occupied(e, w)) == null && taken.size() >= max) {
                return true;
            }
        }
        return false;
    }

    /** The post-sync build an executor holds (its run, or its queue item before the run exists), or null. */
    private static Object slot(Executor e, WorkUnit w) {
        if (w == null || !occupied(e, w)) {
            return null;
        }
        if (e.getCurrentExecutable() instanceof Run<?, ?> run && synced(run)) {
            return run;
        }
        return synced(w.context.item) ? w.context.item : null; // a new run gets its causes only after it is created
    }

    /**
     * Whether the executor still holds this work, from dispatch to the end of the run: a finished run keeps its
     * executor (and work unit) until it is removed, after the run is finalized.
     */
    private static boolean occupied(Executor e, WorkUnit w) {
        if (e.isInterrupted()) {
            return false; // its lock is not taken under the queue lock: counted again, then deferred
        }
        return e.getCurrentWorkUnit() == w
                && e.isActive()
                && !(e.getCurrentExecutable() instanceof Run<?, ?> run && !run.isBuilding());
    }

    @Initializer(after = InitMilestone.JOB_CONFIG_ADAPTED)
    public static void collectResumed() {
        notReady = RESUMING;
        RUNNING.clear(); // tests restart Jenkins in the same JVM
        proof = List.of();
        awaitResumption();
    }

    // beta: the only signal that resumed builds are loaded; shortcut: if removed, wait for InitMilestone.COMPLETED
    @org.kohsuke.accmod.restrictions.suppressions.SuppressRestrictedWarnings(org.kohsuke.accmod.restrictions.Beta.class)
    private static void awaitResumption() {
        FlowExecutionList list = FlowExecutionList.get();
        if (!list.isResumptionComplete()) {
            jenkins.util.Timer.get().schedule(ConcurrencyDispatcher::awaitResumption, 1, TimeUnit.SECONDS);
            return;
        }
        try {
            for (FlowExecution e : list) { // outside the queue lock: loading an execution takes the run's lock
                new Resumed().onResumed(e);
            }
        } catch (RuntimeException x) {
            retry("the running Pipelines", ConcurrencyDispatcher::awaitResumption, x);
            return;
        }
        loadManaged(() -> Jenkins.get().allItems(WorkflowJob.class));
    }

    /**
     * A run missing from that list (saved asynchronously, so after an abrupt stop) resumes when its record is
     * loaded: loads the managed jobs' unfinished builds before any new build is admitted. The newest ones, as a
     * newer request may have replaced the one that started them in the job's post-sync state. A job that fails is
     * tried again alone, the queue staying shut.
     * shortcut: the walk stops at the first finished build; an older one still running behind it is only found
     * when it is the recorded attempt
     */
    private static void loadManaged(java.util.function.Supplier<Iterable<WorkflowJob>> jobs) {
        List<WorkflowJob> failed = new java.util.ArrayList<>();
        try {
            for (WorkflowJob job : jobs.get()) {
                try {
                    loadManaged(job);
                } catch (RuntimeException x) {
                    LOGGER.log(Level.WARNING, "could not read the builds of " + job.getFullName(), x);
                    failed.add(job);
                }
            }
        } catch (RuntimeException x) { // listing them (a folder failing to load its jobs, say)
            retry("the managed jobs", () -> loadManaged(jobs), x);
            return;
        }
        if (!failed.isEmpty()) {
            // the names are in the log only: the queue shows this to users who may not see those jobs
            notReady = COUNT_FAILED;
            // the job now at each one's path (followed if renamed): one reloaded meanwhile is a new object
            jenkins.util.Timer.get()
                    .schedule(
                            () -> loadManaged(() -> failed.stream()
                                    .map(job -> Jenkins.get().getItemByFullName(job.getFullName(), WorkflowJob.class))
                                    .filter(java.util.Objects::nonNull) // deleted: its builds went with it
                                    .toList()),
                            30,
                            TimeUnit.SECONDS);
            return;
        }
        notReady = null;
        Queue.getInstance().scheduleMaintenance();
    }

    private static void loadManaged(WorkflowJob job) {
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        if (p == null || p.postSync == null) { // never requested a post-sync build: no history to load
            return;
        }
        for (Run<?, ?> run = job.getLastBuild(); run != null && run.isBuilding(); run = run.getPreviousBuild()) {
            trackLoaded(run);
        }
        PostSyncState st = p.postSync;
        if (st.inFlight() && st.buildNumber > 0) {
            trackLoaded(job.getBuildByNumber(st.buildNumber));
        }
    }

    private static void retry(String what, Runnable again, RuntimeException x) {
        LOGGER.log(Level.WARNING, "could not count the post-sync builds of " + what + " after the restart", x);
        notReady = COUNT_FAILED;
        jenkins.util.Timer.get().schedule(again, 30, TimeUnit.SECONDS);
    }

    /** A run loaded from its record after a restart. */
    private static void trackLoaded(Run<?, ?> run) {
        // a record saved without its Pipeline (stopped while starting) looks unfinished but never runs or ends
        if (!(run instanceof WorkflowRun w && w.getExecution() == null)) {
            track(run);
        }
    }

    static void finalized(Run<?, ?> run) {
        if (RUNNING.remove(run)) {
            proof = List.of(); // keeps no finished run alive: recounted on the next check
        }
    }

    /** Counts a post-sync run until it is finalized. */
    static void track(Run<?, ?> run) {
        if (run != null && synced(run)) {
            RUNNING.add(run);
            if (!run.isBuilding()) { // finalized meanwhile: its removal ran before the add
                RUNNING.remove(run);
            }
        }
    }

    /** Also a run resumed after the startup snapshot, e.g. missing from the list after an abrupt stop. */
    @Extension
    public static class Resumed extends FlowExecutionListener {
        @Override
        public void onResumed(FlowExecution e) {
            try {
                if (e.getOwner().getExecutable() instanceof Run<?, ?> run) {
                    track(run);
                }
            } catch (java.io.IOException x) {
                // not resumable: it never runs again, so it holds no slot
            }
        }
    }
}
