package io.jenkins.plugins.rjd.postsync;

import hudson.Extension;
import hudson.model.Action;
import hudson.model.CauseAction;
import hudson.model.ParameterValue;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Queue;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.model.listeners.RunListener;
import hudson.model.queue.QueueListener;
import hudson.model.queue.ScheduleResult;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;

/**
 * Schedules post-sync builds through the native queue and reconciles their state with queue/build records.
 * The intent is persisted before enqueueing, so an interruption between enqueue and saving the queue ID is
 * recovered by {@link #recover} looking up the intent in the queue and recent builds.
 */
public final class PostSyncService {
    private static final Logger LOGGER = Logger.getLogger(PostSyncService.class.getName());
    private static final Logger AUDIT = Logger.getLogger("io.jenkins.plugins.rjd.audit");
    private static final int RECENT_BUILDS = 20;
    /** Attempts between "saved as SCHEDULING" and "queue result recorded"; empty after a restart. */
    static final java.util.Set<String> SUBMITTING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private PostSyncService() {}

    public record Request(
            String source,
            String repository,
            String branch,
            String revision,
            List<String> reasons,
            String intentId,
            Map<String, Object> parameters,
            int quietPeriod,
            Approved approved,
            boolean retry,
            String retryOf) {}

    /**
     * The checkout an automatic request was approved for. Checked again when the build is dispatched, because
     * Jenkins reads the job definition only then. Null for operator-requested builds.
     */
    // a plain class, not a record: it is persisted with the build's cause and XStream must read it back
    public static final class Approved implements java.io.Serializable {
        private static final long serialVersionUID = 1L;
        private final String remote;
        private final String credentialsId;
        private final String branch;
        private final String scriptPath;
        /** "Pipeline as YAML from SCM"; false in causes saved before YAML support, which were all Groovy. */
        private final boolean yaml;

        private final List<String> settingsBranches;
        /** Full name of the job approved: a credentials ID means another credential in another folder. */
        private final String path;

        public Approved(
                String remote,
                String credentialsId,
                String branch,
                String scriptPath,
                boolean yaml,
                List<String> settingsBranches,
                String path) {
            this.path = path;
            this.yaml = yaml;
            this.remote = remote;
            this.credentialsId = credentialsId;
            this.branch = branch;
            this.scriptPath = scriptPath;
            this.settingsBranches = settingsBranches == null ? null : new ArrayList<>(settingsBranches);
        }

        public String remote() {
            return remote;
        }

        public String credentialsId() {
            return credentialsId;
        }

        public String branch() {
            return branch;
        }

        public String scriptPath() {
            return scriptPath;
        }

        public boolean yaml() {
            return yaml;
        }

        public String path() {
            return path;
        }

        public List<String> settingsBranches() {
            return settingsBranches == null ? List.of() : List.copyOf(settingsBranches);
        }

        /** Identity of the approved checkout: requests with different approvals never share a queue item. */
        String key() {
            // hashed: the key is persisted in build.xml, which cannot hold arbitrary separators
            List<Object> fields = new ArrayList<>(
                    java.util.Arrays.asList(remote, credentialsId, branch, scriptPath, settingsBranches()));
            if (yaml) {
                fields.add("yaml"); // only then: Groovy keys stay those persisted before YAML support
            }
            return io.jenkins.plugins.rjd.util.Hashing.sha256(io.jenkins.plugins.rjd.util.Hashing.canonical(fields));
        }
    }

    /**
     * Bootstrap, bind and enqueue. Never throws for binding/queue problems: they become visible state.
     *
     * @return the request state, or null when nothing is scheduled: a retry whose attempt ({@code r.retryOf()}) is
     *     no longer the current, retryable one (someone already retried it), or an automatic request that a newer
     *     one (e.g. an operator's build) replaced
     */
    public static PostSyncState schedule(WorkflowJob job, ManagedJobProperty prop, Request r) throws IOException {
        List<ParameterValue> values;
        PostSyncState st;
        PostSyncState[] result = new PostSyncState[1];
        String attempt;
        String inputs;
        // select, reset and number the attempt in one locked section; the local ID is used from here on
        synchronized (prop) {
            // a retry only of the attempt it was decided for, whose ID may be null (pending, recovered as LOST)
            if (r.retry()
                    && (prop.postSync == null
                            || !r.intentId().equals(prop.postSync.intentId)
                            || !java.util.Objects.equals(r.retryOf(), prop.postSync.requestId)
                            || !prop.postSync.retryable())) {
                return null;
            }
            // an automatic first attempt only while the request its scan recorded is still the job's current one: an
            // operator's build queued since is newer, and is never replaced (and cancelled) by it
            if (!r.retry()
                    && r.approved() != null
                    && prop.postSync != null
                    && !r.intentId().equals(prop.postSync.intentId)) {
                return null;
            }
            inputs = inputs(job, prop);
            // checked before anything is bound into the job
            String refusal = r.retry() ? definitionRefusal(job, prop) : null;
            // the branch head is checked by the caller, on the checkout remote, before any retry is requested
            if (refusal != null) {
                return refuseRetry(job, prop, refusal);
            }
            String bindError = null;
            List<ParameterValue> bound = List.of();
            try {
                // a retry of a bound attempt only checks the job's definitions: it never recreates a removed one
                // only before the first build: afterwards the Jenkinsfile owns its parameters, and one it removed
                // is a binding error, never re-added from the manifest
                if ((!r.retry() || prop.postSync.parameters == null)
                        && job.getLastBuild() == null
                        && job.getNextBuildNumber() == 1) { // never built (a pruned history does not count)
                    ParameterBinder.bootstrap(job, r.parameters(), prop);
                }
                bound = ParameterBinder.bind(job, r.parameters());
            } catch (ParameterBinder.BindException e) {
                bindError = e.getMessage();
            }
            String parameters = bindError == null ? parametersKey(bound) : null;
            // resolved once: the values compared are the values queued (a default such as "last successful
            // build" can resolve differently on a second lookup)
            if (r.retry() && prop.postSync.parameters != null && !prop.postSync.parameters.equals(parameters)) {
                return refuseRetry(job, prop, PARAMETERS_CHANGED);
            }
            values = bound;
            // changes go to a copy: a failed save puts the previous state back, so no attempt is counted for it
            PostSyncState previous = prop.postSync;
            st = previous != null && r.intentId().equals(previous.intentId) ? previous.copy() : new PostSyncState();
            st.intentId = r.intentId();
            st.inputs = inputs;
            st.reasons = List.copyOf(r.reasons());
            st.revision = r.revision();
            st.queueId = -1;
            st.buildNumber = -1;
            st.message = null;
            prop.postSync = st;
            if (bindError != null) {
                st.status = PostSyncState.Status.BIND_ERROR;
                st.message = bindError;
                saveOrRestore(job, prop, previous);
                cancelReplaced(job, previous, r.intentId());
                return st;
            }
            st.parameters = parameters;
            st.status = PostSyncState.Status.SCHEDULING;
            st.attempts++;
            st.lastAttemptMillis = System.currentTimeMillis();
            // one ID per attempt: an older build with the same content (e.g. before a revert) never counts
            attempt = java.util.UUID.randomUUID().toString();
            st.requestId = attempt;
            saveOrRestore(job, prop, previous);
            cancelReplaced(job, previous, r.intentId());
            // after a successful save, before the lock is released: recovery must not call it lost meanwhile
            SUBMITTING.add(attempt);
        }
        try { // everything after marking the attempt as submitting
            List<Action> actions = new ArrayList<>();
            actions.add(new CauseAction(new RepositorySyncCause(
                    r.source(),
                    r.repository(),
                    r.branch(),
                    r.revision(),
                    r.reasons(),
                    r.intentId(),
                    attempt,
                    r.approved(),
                    r.retry() ? inputs : null)));
            // separate queue items per approval and per retry: rejecting one at dispatch never cancels another.
            // An operator's request too: only keyed requests wait for the concurrency limit (ConcurrencyDispatcher)
            String queueKey = r.approved() == null ? "manual" : r.approved().key();
            if (r.retry()) {
                queueKey = queueKey + "|retry|" + inputs;
            }
            actions.add(new ApprovalAction(queueKey));
            if (!values.isEmpty()) {
                actions.add(new ParametersAction(values));
            }
            ScheduleResult res = Queue.getInstance().schedule2(job, r.quietPeriod(), actions);
            synchronized (prop) {
                // only this attempt, and only from SCHEDULING: a cancellation may already have been recorded
                PostSyncState cur = prop.postSync;
                result[0] = cur;
                if (cur != null && attempt.equals(cur.requestId)) {
                    // on a copy: a failed save leaves memory as on disk, where recovery finds the item or loses it
                    PostSyncState next = cur.copy();
                    Queue.Item item = res.getItem();
                    if (res.isAccepted() && item != null) {
                        next.queueId = item.getId();
                        if (next.status == PostSyncState.Status.SCHEDULING) {
                            next.status = PostSyncState.Status.QUEUED;
                        }
                    } else if (next.status == PostSyncState.Status.SCHEDULING) {
                        next.status = PostSyncState.Status.REFUSED;
                        next.message = "queue refused the build";
                    }
                    prop.postSync = next;
                    saveOrRestore(job, prop, cur);
                    result[0] = next;
                } else if (cur == null || !r.intentId().equals(cur.intentId)) {
                    // replaced by a newer request while this one was being enqueued: the replacing update could
                    // not see a queue ID yet, so this thread cancels what it just queued
                    Queue.Item item = res.getItem();
                    if (res.isAccepted() && item != null) {
                        cancelSuperseded(job, item.getId(), st);
                    }
                }
            }
        } finally {
            SUBMITTING.remove(attempt);
        }
        PostSyncState done = result[0] != null && attempt.equals(result[0].requestId) ? result[0] : st;
        AUDIT.info(() ->
                "post-sync " + done.status + " for " + job.getFullName() + " reasons=" + r.reasons() + " intent="
                        + r.intentId().substring(0, Math.min(12, r.intentId().length())));
        return done;
    }

    /**
     * A new request (e.g. an operator's) saved over one still waiting in the queue: that one would run outdated
     * parameters untracked. Scans replace theirs earlier, in the job update (Applier#cancelReplaced).
     */
    private static void cancelReplaced(WorkflowJob job, PostSyncState previous, String newIntent) {
        if (previous != null && previous.queueId >= 0 && !newIntent.equals(previous.intentId)) {
            cancelSuperseded(job, previous.queueId, previous);
        }
    }

    /**
     * Cancels the queued build of an attempt a newer request replaced: it would run outdated parameters and nothing
     * would record its result. Kept when Jenkins merged another request into the same item. Callers hold the
     * job-property lock; the queue lock comes second, the order disabling a job already uses.
     */
    public static void cancelSuperseded(WorkflowJob job, long queueId, PostSyncState attempt) {
        Queue queue = Queue.getInstance();
        String[] outcome = {null};
        // one lock across lookup and cancel: the queue replaces the item object (same ID) as it moves on
        Queue.withLock(() -> {
            Queue.Item q = queue.getItem(queueId);
            // a LeftItem has already started (or been cancelled): nothing to stop
            // the recorded queue ID is not sealed: only ever an item of this job
            if (q == null || q instanceof Queue.LeftItem || q.task != job || !matches(q.getCauses(), attempt)) {
                return;
            }
            if (q.getCauses().stream().anyMatch(c -> !matches(List.of(c), attempt))) {
                outcome[0] = "kept: it also holds another request";
            } else {
                outcome[0] = queue.cancel(q) ? "cancelled" : "could not be cancelled";
            }
        });
        if (outcome[0] != null) {
            AUDIT.info(() -> "queued post-sync build " + queueId + " replaced by a newer request: " + outcome[0]);
        }
    }

    /**
     * Re-derive in-flight state from the queue and recent builds (restart, missed listener events).
     *
     * @param queued the queue by job from {@link #queueByTask}, taken once for many jobs, or null to look it up:
     *     each Jenkins queue lookup walks the whole queue
     */
    public static void recover(
            WorkflowJob job, ManagedJobProperty prop, java.util.Map<Queue.Task, List<Queue.Item>> queued)
            throws IOException {
        synchronized (prop) {
            PostSyncState previous = prop.postSync;
            String previousHash = prop.lastSuccessfulPostSyncHash;
            if (recoverInto(job, prop, queued)) {
                // a failed save puts the previous state back, so the next recovery retries it
                save(job, () -> {
                    prop.postSync = previous;
                    prop.lastSuccessfulPostSyncHash = previousHash;
                });
            }
        }
    }

    /**
     * What {@link #recover} would decide, on a copy: nothing is saved and the job is untouched. A dry run plans
     * from it, so it shows the build a real scan would then request.
     *
     * @return the copy with the recovered state, or null when recovery changes nothing
     */
    public static ManagedJobProperty recovered(
            WorkflowJob job, ManagedJobProperty prop, java.util.Map<Queue.Task, List<Queue.Item>> queued) {
        synchronized (prop) {
            if (prop.postSync == null || !prop.postSync.inFlight()) {
                return null; // nothing to recover: no copy
            }
            ManagedJobProperty view = prop.copy();
            return recoverInto(job, view, queued) ? view : null;
        }
    }

    /**
     * Re-derives the in-flight state of {@code target} (its {@code postSync} replaced by an updated copy, and its
     * success hash), from the queue and recent builds. Caller holds the property's lock.
     *
     * @return whether anything changed that must be saved
     */
    private static boolean recoverInto(
            WorkflowJob job, ManagedJobProperty target, java.util.Map<Queue.Task, List<Queue.Item>> queued) {
        PostSyncState previous = target.postSync;
        if (previous == null
                || !previous.inFlight()
                || previous.requestId != null && SUBMITTING.contains(previous.requestId)) {
            return false; // nothing in flight, or being submitted right now by another thread
        }
        PostSyncState st = previous.copy();
        target.postSync = st;
        if (st.status == PostSyncState.Status.SCHEDULING && st.requestId == null) {
            // saved with the job update but never enqueued: there is nothing to find, schedule it again
            st.status = PostSyncState.Status.LOST;
            st.message = "never enqueued (controller stopped after the job update?)";
            return true;
        }
        // a recorded start is never undone by a view of the queue taken before it
        if (st.status != PostSyncState.Status.RUNNING) {
            Queue.Item item = queuedAttempt(
                    queued == null ? Queue.getInstance().getItems(job) : queued.getOrDefault(job, List.of()), st);
            if (item == null && queued != null) {
                item = queuedAttempt(Queue.getInstance().getItems(job), st); // queued after that view was taken
            }
            if (item != null) {
                // an automatic retry (it carries an approval) saved before automatic replays stopped inheriting an
                // operator's "manual": otherwise post-sync turned off or an orphan would leave it queued
                boolean inheritedManual = st.reasons != null
                        && st.reasons.contains(io.jenkins.plugins.rjd.config.PostSyncEvent.MANUAL.id())
                        && item.getCauses().stream()
                                .anyMatch(c -> c instanceof RepositorySyncCause r
                                        && r.getApproved() != null
                                        && matches(List.of(c), st));
                if (inheritedManual) {
                    st.reasons = st.automaticReasons();
                }
                if (inheritedManual || st.queueId != item.getId() || st.status != PostSyncState.Status.QUEUED) {
                    st.queueId = item.getId();
                    st.status = PostSyncState.Status.QUEUED;
                    return true;
                }
                return false;
            }
        }
        // a known build number is authoritative, however many builds ran since
        if (st.buildNumber > 0) {
            WorkflowRun run = job.getBuildByNumber(st.buildNumber);
            if (run != null && matches(run.getCauses(), st)) {
                recovered(st, target, run);
                return changed(previous, st); // a build still running as already recorded: nothing to write
            }
        }
        // back to the attempt's own time: newer unrelated builds must not hide it (and make it "lost")
        int n = 0;
        for (WorkflowRun run : job.getBuilds()) {
            if (st.lastAttemptMillis > 0
                    ? run.getTimeInMillis() < st.lastAttemptMillis
                    : n++ >= RECENT_BUILDS) { // attempts saved before their time was recorded
                break;
            }
            if (matches(run.getCauses(), st)) {
                recovered(st, target, run);
                return changed(previous, st);
            }
        }
        st.status = PostSyncState.Status.LOST;
        st.message = "no queue item or build found for the intent (controller restart?)";
        return true;
    }

    private static Queue.Item queuedAttempt(List<Queue.Item> items, PostSyncState st) {
        return items.stream()
                .filter(i -> matches(i.getCauses(), st))
                .findFirst()
                .orElse(null);
    }

    /** The queue by job, in one pass: for a recovery of many jobs. */
    public static java.util.Map<Queue.Task, List<Queue.Item>> queueByTask() {
        java.util.Map<Queue.Task, List<Queue.Item>> m = new java.util.HashMap<>();
        for (Queue.Item i : Queue.getInstance().getItems()) {
            m.computeIfAbsent(i.task, k -> new java.util.ArrayList<>()).add(i);
        }
        return m;
    }

    private static boolean changed(PostSyncState a, PostSyncState b) {
        return a.status != b.status
                || a.buildNumber != b.buildNumber
                || a.queueId != b.queueId
                || !java.util.Objects.equals(a.message, b.message);
    }

    private static void save(WorkflowJob job, Runnable undo) throws IOException {
        try {
            job.save();
        } catch (IOException | RuntimeException e) {
            undo.run();
            throw e;
        }
    }

    /**
     * Whether one of the causes is this request's current attempt. Jenkins may merge several requests into one
     * queue item and build, keeping all their causes, so every cause is checked.
     */
    public static boolean matches(List<? extends hudson.model.Cause> causes, PostSyncState st) {
        for (hudson.model.Cause c : causes) {
            if (c instanceof RepositorySyncCause r
                    && r.getIntentId().equals(st.intentId)
                    // the same attempt: a request never enqueued (no ID) is never matched by a numbered one's build
                    && java.util.Objects.equals(st.requestId, r.getRequestId())) {
                return true;
            }
        }
        return false;
    }

    static boolean hasSyncCause(List<? extends hudson.model.Cause> causes) {
        return causes.stream().anyMatch(c -> c instanceof RepositorySyncCause);
    }

    /** A Pipeline may set its result and keep running (e.g. a rollback): only a finished run is final. */
    private static void recovered(PostSyncState st, ManagedJobProperty prop, Run<?, ?> run) {
        if (run.isBuilding()) {
            st.buildNumber = run.getNumber();
            st.status = PostSyncState.Status.RUNNING;
        } else {
            apply(st, prop, run);
        }
    }

    static void apply(PostSyncState st, ManagedJobProperty prop, Run<?, ?> run) {
        st.buildNumber = run.getNumber();
        Result result = run.getResult();
        // what a retry must match is the commit the build loaded, which may be newer than the one requested
        // (the branch moved while it waited): the first checkout record of the job's remote is the Jenkinsfile's.
        // shortcut: a lightweight checkout records nothing (a record would come from the script's own checkouts),
        // so the requested commit stays; upgrade if workflow-cps starts recording what a lightweight checkout read
        String loaded = loadedRevision(run, prop.remote);
        if (loaded != null) {
            st.revision = loaded;
        }
        if (result == null) {
            st.status = PostSyncState.Status.RUNNING;
        } else if (result.isBetterOrEqualTo(Result.UNSTABLE)) {
            st.status = PostSyncState.Status.SUCCESS;
            st.message = null;
            prop.lastSuccessfulPostSyncHash = st.intentId;
        } else if (result == Result.ABORTED || result == Result.NOT_BUILT) {
            st.status = PostSyncState.Status.CANCELLED;
            st.message = "build " + result;
        } else {
            st.status = PostSyncState.Status.FAILURE;
            st.message = "build " + result;
        }
    }

    /** The commit the build checked its Jenkinsfile out at, from the job's own remote, or null when not recorded. */
    static String loadedRevision(Run<?, ?> run, String remote) {
        // only a full checkout of the Jenkinsfile is recorded first; a lightweight one records nothing, and a
        // later record would be the script's own checkout. shortcut: the job's definition is read at completion, a
        // switch to lightweight during the build is not seen; record the mode at start if that matters
        if (!(run.getParent() instanceof WorkflowJob job
                && Boolean.FALSE.equals(io.jenkins.plugins.rjd.plan.Applier.lightweight(job)))) {
            return null;
        }
        hudson.plugins.git.util.BuildData first = run.getAction(hudson.plugins.git.util.BuildData.class);
        hudson.plugins.git.Revision rev = first == null ? null : first.getLastBuiltRevision();
        if (remote != null
                && rev != null
                && first.getRemoteUrls().stream().anyMatch(u -> u.trim().equals(remote.trim()))) {
            return rev.getSha1String();
        }
        return null;
    }

    /** After a build, drop the bootstrap parameter property if the Jenkinsfile installed its own. */
    static void releaseBootstrap(WorkflowJob job, ManagedJobProperty prop) throws IOException {
        if (prop.bootstrappedParameters.isEmpty()) {
            return;
        }
        List<ParametersDefinitionProperty> pdps = new ArrayList<>();
        job.getAllProperties().forEach(p -> {
            if (p instanceof ParametersDefinitionProperty pdp) {
                pdps.add(pdp);
            }
        });
        if (pdps.size() > 1) {
            // scripted properties step: it appended the Jenkinsfile-owned definitions last. Jenkins reads only the
            // first list, so one merged list replaces them all: the Jenkinsfile's, then each earlier definition that
            // is neither bootstrapped nor redefined by name (e.g. an adopted job's own parameters)
            ParametersDefinitionProperty last = pdps.get(pdps.size() - 1);
            List<hudson.model.ParameterDefinition> merged = new ArrayList<>(last.getParameterDefinitions());
            java.util.Set<String> names = new java.util.HashSet<>(last.getParameterDefinitionNames());
            for (ParametersDefinitionProperty earlier : pdps.subList(0, pdps.size() - 1)) {
                for (hudson.model.ParameterDefinition d : earlier.getParameterDefinitions()) {
                    boolean bootstrapped = prop.bootstrappedParameters.contains(d.getName())
                            && ParameterBinder.BOOTSTRAP_DESCRIPTION.equals(d.getDescription());
                    if (!bootstrapped && names.add(d.getName())) {
                        merged.add(d);
                    }
                }
            }
            ParametersDefinitionProperty replacement = new ParametersDefinitionProperty(merged);
            List<String> bootstrapped = prop.bootstrappedParameters;
            try (hudson.BulkChange bc = new hudson.BulkChange(job)) { // one save: never left without its parameters
                for (ParametersDefinitionProperty pdp : pdps) {
                    job.removeProperty(pdp);
                }
                job.addProperty(replacement);
                prop.bootstrappedParameters = new ArrayList<>();
                bc.commit();
            } catch (IOException | RuntimeException e) {
                try (hudson.BulkChange undo = new hudson.BulkChange(job)) { // in memory only: never committed
                    job.removeProperty(replacement);
                    for (ParametersDefinitionProperty pdp : pdps) {
                        job.addProperty(pdp);
                    }
                }
                prop.bootstrappedParameters = bootstrapped;
                throw e;
            }
        } else if (pdps.size() == 1
                && prop.bootstrappedParameters.stream().noneMatch(name -> isBootstrap(pdps.get(0), name))) {
            // Declarative replaced the definitions in place: the Jenkinsfile owns them now
            prop.bootstrappedParameters = new ArrayList<>();
            job.save();
        }
    }

    private static boolean isBootstrap(ParametersDefinitionProperty pdp, String name) {
        hudson.model.ParameterDefinition d = pdp.getParameterDefinition(name);
        return d != null && ParameterBinder.BOOTSTRAP_DESCRIPTION.equals(d.getDescription());
    }

    @Extension
    public static class Runs extends RunListener<WorkflowRun> {
        @Override
        public void onStarted(WorkflowRun run, TaskListener listener) {
            ConcurrencyDispatcher.track(run); // causes attached, Pipeline not loaded yet: wherever its executor goes
            update(run);
        }

        @Override
        public void onFinalized(WorkflowRun run) {
            ConcurrencyDispatcher.finalized(run); // every end, a killed Pipeline's too
        }

        @Override
        public void onCompleted(WorkflowRun run, TaskListener listener) {
            update(run);
            WorkflowJob job = run.getParent();
            ManagedJobProperty prop = ManagedJobProperty.owned(job); // never write to a job with a broken seal
            if (prop != null) {
                try {
                    synchronized (prop) {
                        releaseBootstrap(job, prop);
                    }
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "could not release bootstrap parameters of " + job.getFullName(), e);
                }
            }
        }

        private void update(WorkflowRun run) {
            WorkflowJob job = run.getParent();
            ManagedJobProperty prop = ManagedJobProperty.owned(job); // never write to a job with a broken seal
            if (prop == null || !hasSyncCause(run.getCauses())) {
                return;
            }
            try {
                // read, compare and update the same request under one lock: a newer request may replace it
                synchronized (prop) {
                    PostSyncState previous = prop.postSync;
                    if (previous == null || !matches(run.getCauses(), previous)) {
                        return;
                    }
                    // as in recovery: a failed save leaves the in-flight state, so the next scan records the result
                    String previousHash = prop.lastSuccessfulPostSyncHash;
                    PostSyncState st = previous.copy();
                    apply(st, prop, run);
                    prop.postSync = st;
                    save(job, () -> {
                        prop.postSync = previous;
                        prop.lastSuccessfulPostSyncHash = previousHash;
                    });
                }
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "could not record post-sync state of " + job.getFullName(), e);
            }
        }
    }

    @Extension
    public static class QueueEvents extends QueueListener {
        @Override
        public void onLeft(Queue.LeftItem li) {
            if (!li.isCancelled() || !(li.task instanceof WorkflowJob job)) {
                return;
            }
            ManagedJobProperty prop = ManagedJobProperty.owned(job); // never write to a job with a broken seal
            if (prop == null || !hasSyncCause(li.getCauses())) {
                return;
            }
            // Called while Jenkins holds the queue lock: taking the job-property lock here could deadlock with a
            // scan that holds it while disabling the job (which takes the queue lock). Record it afterwards.
            List<hudson.model.Cause> causes = List.copyOf(li.getCauses());
            long queueId = li.getId();
            jenkins.util.Timer.get().execute(() -> recordCancellation(job, prop, causes, queueId));
        }
    }

    static void recordCancellation(
            WorkflowJob job, ManagedJobProperty prop, List<hudson.model.Cause> causes, long queueId) {
        try {
            synchronized (prop) {
                PostSyncState st = prop.postSync;
                // only the attempt this queue item belongs to; a dispatch-time rejection keeps its own status.
                // A job deleted (or replaced) since is never saved: that would write its config back to disk
                if (st == null
                        || jenkins.model.Jenkins.get().getItemByFullName(job.getFullName()) != job
                        || job.getProperty(ManagedJobProperty.class) != prop
                        || !matches(causes, st)
                        || st.queueId >= 0 && st.queueId != queueId
                        || st.status == PostSyncState.Status.SUPPRESSED
                        // already retired by a scan (post-sync off, orphan): its reason stays
                        || st.status == PostSyncState.Status.CANCELLED
                        || st.status == PostSyncState.Status.BIND_ERROR
                        || st.status == PostSyncState.Status.INPUTS_CHANGED) {
                    return;
                }
                PostSyncState next = st.copy();
                next.status = PostSyncState.Status.CANCELLED;
                next.message = "cancelled in queue";
                prop.postSync = next;
                saveOrRestore(job, prop, st);
            }
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "could not record cancellation for " + job.getFullName(), e);
        }
    }

    /**
     * What a retry must still match: the job's applied configuration, Jenkinsfile and watched files, and the live
     * checkout Jenkins will actually run (an edit in Jenkins changes it without changing the applied hash).
     */
    public static String inputs(WorkflowJob job, ManagedJobProperty p) {
        return io.jenkins.plugins.rjd.util.Hashing.sha256(
                io.jenkins.plugins.rjd.util.Hashing.canonical(java.util.Arrays.asList(
                        job.getFullName().toLowerCase(java.util.Locale.ROOT),
                        p.lastAppliedHash,
                        p.jenkinsfileHash,
                        p.watchedFilesHash,
                        // as in the planner's intent: the commit counts only when repository changes trigger builds
                        p.postSyncByRevision ? p.executionRevision : "",
                        io.jenkins.plugins.rjd.plan.Applier.liveDefinition(job))));
    }

    private static final jenkins.security.HMACConfidentialKey PARAMETERS_KEY =
            new jenkins.security.HMACConfidentialKey(PostSyncService.class, "parameters");

    /** Keyed (HMAC) so that values of password parameters cannot be guessed back from the saved job. */
    static String parametersKey(List<ParameterValue> values) {
        StringBuilder sb = new StringBuilder();
        // by name: reordering definitions changes nothing; with the type: Boolean false and "false" differ in Groovy
        List<ParameterValue> sorted = new ArrayList<>(values);
        sorted.sort(java.util.Comparator.comparing(ParameterValue::getName));
        for (ParameterValue v : sorted) {
            Object o = v.getValue();
            String value = o instanceof hudson.util.Secret secret ? secret.getPlainText() : String.valueOf(o);
            sb.append(v.getName())
                    .append('\0')
                    .append(v.getClass().getName())
                    .append('\0')
                    .append(value)
                    .append('\0');
        }
        return PARAMETERS_KEY.mac(sb.toString());
    }

    public static void saveOrRestore(WorkflowJob job, ManagedJobProperty prop, PostSyncState previous)
            throws IOException {
        save(job, () -> prop.postSync = previous);
    }

    /**
     * Why a retry of the current attempt would be refused, or null. Read-only (nothing is bound into the job):
     * the scheduler's final check, also used by the planner so a dry run shows the refusal.
     */
    public static String retryRefusal(WorkflowJob job, ManagedJobProperty prop, Map<String, Object> parameters) {
        PostSyncState st = prop.postSync;
        String definition = definitionRefusal(job, prop);
        if (definition != null) {
            return definition;
        }
        if (st.parameters != null) {
            // a retry replays the attempt: job defaults or values changed since would make it another build
            String now;
            try {
                now = parametersKey(ParameterBinder.bind(job, parameters));
            } catch (ParameterBinder.BindException e) {
                now = null;
            }
            if (!st.parameters.equals(now)) {
                return PARAMETERS_CHANGED;
            }
        }
        return null;
    }

    static final String PARAMETERS_CHANGED = "the build parameters changed since that attempt";

    /**
     * Jenkins loads the Jenkinsfile, and the pipeline checks out, the branch as it is when the build starts, and a
     * lightweight checkout cannot be pinned to a commit: a retry is only a replay while the branch has not moved.
     * Checked where the head was just read: by the scan that plans and schedules a retry, and by Retry, which reads
     * it.
     * shortcut: a commit landing while the retry waits in the queue is not detected.
     */
    public static final String BRANCH_MOVED =
            "the branch moved since that attempt: use Post-sync build to run its current code";

    /**
     * Whether a branch head read after the attempt (null: not read) is no longer the commit the attempt was
     * requested at; an attempt whose commit is unknown counts as moved.
     */
    public static boolean branchMoved(PostSyncState st, String head) {
        return head != null && !head.equals(st.revision);
    }

    /** The live checkout, configuration and files must still be those of the attempt. */
    static String definitionRefusal(WorkflowJob job, ManagedJobProperty prop) {
        if (io.jenkins.plugins.rjd.plan.Applier.liveDefinition(job) == null) {
            return "the job's definition is not a Git checkout that can be verified";
        }
        if (prop.postSync == null || !inputs(job, prop).equals(prop.postSync.inputs)) {
            return "the job's configuration or files changed since that attempt";
        }
        // the branch head is checked on the discovered checkout: a live one edited elsewhere (kept under REPORT)
        // builds another branch, whose commits nothing here verifies
        String live = io.jenkins.plugins.rjd.plan.Applier.liveMismatch(job, prop);
        if (live != null) {
            return "the job's live " + live + " differs from the discovered checkout: use Post-sync build";
        }
        return null;
    }

    /** Marks the attempt as no longer retryable: an explicit new build is needed. Caller holds the lock. */
    private static PostSyncState refuseRetry(WorkflowJob job, ManagedJobProperty prop, String why) throws IOException {
        // on a copy: if it cannot be saved, the attempt stays retryable in memory as it is on disk
        PostSyncState previous = prop.postSync;
        PostSyncState st = previous.copy();
        st.status = PostSyncState.Status.INPUTS_CHANGED;
        st.message = "retry refused: " + why + "; start a new post-sync build";
        prop.postSync = st;
        saveOrRestore(job, prop, previous);
        return null;
    }
}
