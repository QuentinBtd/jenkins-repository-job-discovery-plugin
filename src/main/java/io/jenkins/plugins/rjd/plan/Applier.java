package io.jenkins.plugins.rjd.plan;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.Item;
import hudson.model.TopLevelItem;
import io.jenkins.plugins.rjd.ownership.ManagedFolderProperty;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.PlanAction.Type;
import io.jenkins.plugins.rjd.postsync.PostSyncService;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import io.jenkins.plugins.rjd.util.Paths;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.model.ModifiableTopLevelItemGroup;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Applies a plan through Jenkins item APIs. Each mutation, from any source, runs under the configuration's
 * {@link io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration#MUTATIONS} lock, one action at a time,
 * so a configuration save lands between two actions; every action rechecks its precondition first, so a plan computed before a concurrent
 * change is skipped rather than misapplied. Ownership fingerprints only advance after the item was saved, so a
 * failed apply is retried by the next scan.
 */
public final class Applier {
    private static final Logger AUDIT = Logger.getLogger("io.jenkins.plugins.rjd.audit");
    private static final ReentrantLock LOCK =
            io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.MUTATIONS;

    private final String source;
    private final List<String> failures = new ArrayList<>();

    public Applier(String source) {
        this.source = source;
    }

    /** Post-sync actions by item, so the job update that consumes a change also records the pending build. */
    private final java.util.Map<String, PlanAction> pendingBuilds =
            new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    private java.util.Map<String, String> retryOf = java.util.Map.of();
    private java.util.Map<String, String> releasedFolderOwners = java.util.Map.of();
    /** Allowed destination globs of the plan; null for hand-built plans (tests), which are not checked. */
    private List<String> destinations;

    /** Adoption policy of the plan being applied; null means adoption is refused. */
    private io.jenkins.plugins.rjd.config.ReconciliationSettings reconciliation;

    private boolean caseSensitive = true;

    /** Items whose update failed: their later actions (notably builds) are skipped in this apply. */
    private final java.util.Set<String> failedItems = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    public List<String> apply(Plan plan) throws InterruptedException {
        return apply(plan, () -> true);
    }

    /**
     * @param stillCurrent checked under the mutation lock before every mutating action; false (the source was
     *     disabled or its configuration changed since the scan started) stops the apply, because the plan was
     *     computed with authority that may have been revoked.
     */
    public List<String> apply(Plan plan, java.util.function.BooleanSupplier stillCurrent) throws InterruptedException {
        this.reconciliation = plan.reconciliation;
        this.caseSensitive = plan.caseSensitive;
        this.retryOf = plan.retryOf;
        this.destinations = plan.destinations;
        this.releasedFolderOwners = plan.releasedFolderOwners;
        for (PlanAction a : plan.actions) {
            // build requests, run or held back by policy, are saved with the job update that consumes the change
            if (a.type() == Type.POST_SYNC || a.type() == Type.POST_SYNC_SUPPRESSED) {
                pendingBuilds.put(a.item(), a);
            }
        }
        for (PlanAction a : plan.actions) {
            if (!a.mutates()) {
                continue;
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("scan interrupted: remaining actions not applied");
            }
            // a remote read, never under the lock: a hung server must not stall saves and every source's apply
            // never for a source stopped or changed since the plan: no credentialed call to a remote taken out of use
            Head head = (a.type() == Type.POST_SYNC || a.type() == Type.POST_SYNC_RETRY) && stillCurrent.getAsBoolean()
                    ? readHead(a)
                    : null;
            // per action: a configuration save waits for one action, not the whole plan
            LOCK.lockInterruptibly();
            try {
                if (!stillCurrent.getAsBoolean()) {
                    failures.add("configuration changed or source disabled during the scan: remaining actions skipped");
                    break;
                }
                applyOne(a, head);
            } catch (IOException | RuntimeException e) {
                failedItems.add(a.item());
                failures.add(a.item() + ": " + a.type() + " failed: " + e);
            } finally {
                LOCK.unlock();
            }
        }
        return failures;
    }

    /** The checkout head a retry would load, with the checkout it was read from. */
    /** @param busy no read slot was free: nothing is known about the branch, so nothing is decided on it */
    private record Head(String remote, String credentialsId, String branch, String revision, boolean busy) {}

    /** End of this apply's one wait for branch-head read capacity (nanoTime); 0 until the first read. */
    private long slotWaitEnd;

    /**
     * What is left of one wait budget (the source's timeout) for the whole apply: behind stuck reads, the remaining
     * builds stay pending for the next scan instead of each waiting a full timeout.
     */
    private long slotWaitMillis() {
        if (slotWaitEnd == 0) {
            slotWaitEnd = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(timeoutSeconds());
        }
        return Math.max(0, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(slotWaitEnd - System.nanoTime()));
    }

    private long timeoutSeconds() {
        var cfg = io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get();
        var s = cfg.getSource(source);
        return s == null ? 0 : cfg.effective(s).scan().getTimeoutSeconds();
    }

    private Head readHead(PlanAction a) throws InterruptedException {
        // one budget (the source's timeout) for the reads of this whole apply, waits and remote calls alike: past
        // it, the remaining builds stay pending for the next scan instead of each taking a fresh timeout
        boolean spent = slotWaitMillis() == 0;
        if (!(Jenkins.get().getItemByFullName(a.item()) instanceof WorkflowJob job)) {
            return null;
        }
        ManagedJobProperty p = ManagedJobProperty.ownedAt(job);
        if (p == null || !p.ownerKey().equals(ManagedJobProperty.key(source, a.repository()))) {
            return null;
        }
        String remote = p.remote;
        String credentialsId = p.credentialsId;
        String branch = p.branch;
        if (spent) {
            return new Head(remote, credentialsId, branch, null, true);
        }
        try {
            return new Head(
                    remote,
                    credentialsId,
                    branch,
                    io.jenkins.plugins.rjd.scan.ScanService.checkoutHead(
                            job, source, remote, credentialsId, branch, slotWaitMillis()),
                    false);
        } catch (io.jenkins.plugins.rjd.scan.ScanService.HeadBusyException e) {
            return new Head(remote, credentialsId, branch, null, true);
        }
    }

    /** An interruption is not this item's failure: it propagates and stops the whole apply. */
    private void applyOne(PlanAction a, Head head) throws IOException, InterruptedException {
        if (failedItems.contains(a.item())) {
            skip(a, "an earlier action on this item failed");
            return;
        }
        // every mutating action, deletions included, re-checked on the name Jenkins actually uses
        // (an ancestor may have been renamed since planning)
        if (destinations != null && !Planner.allowedIn(destinations, a.item())) {
            skip(a, "outside the allowed destinations as Jenkins names it");
            return;
        }
        switch (a.type()) {
            case CREATE_FOLDER -> createFolder(a);
            case UPDATE_FOLDER -> updateFolder(a);
            case CREATE_JOB -> createJob(a);
            case ADOPT_JOB, UPDATE_JOB, SYNC_STATE -> updateJob(a);
            case DISABLE_ORPHAN -> markOrphan(a, true);
            case MARK_ORPHAN -> markOrphan(a, false);
            case DELETE_ORPHAN -> deleteOrphan(a);
            case POST_SYNC, POST_SYNC_RETRY -> postSync(a, head);
            default -> {}
        }
    }

    private void skip(PlanAction a, String why) {
        failures.add(a.item() + ": " + a.type() + " skipped: " + why);
    }

    private static ModifiableTopLevelItemGroup group(String path) {
        if (path.isEmpty()) {
            return Jenkins.get();
        }
        Item i = Jenkins.get().getItemByFullName(path);
        return i instanceof Folder f ? f : null;
    }

    private void createFolder(PlanAction a) throws IOException {
        String path = a.item();
        if (Jenkins.get().getItemByFullName(path) != null) {
            skip(a, "item appeared concurrently");
            return;
        }
        ModifiableTopLevelItemGroup parent = group(Paths.parent(path));
        if (parent == null) {
            skip(a, "parent folder missing");
            return;
        }
        TopLevelItem created = parent.createProject(
                Jenkins.get().getDescriptorByType(Folder.DescriptorImpl.class), Paths.leaf(path), true);
        Folder folder = (Folder) created;
        // as published: a creation listener may already have set them, and a failure must not erase its work
        String liveDescription = folder.getDescription();
        String liveDisplayName = folder.getDisplayNameOrNull();
        ManagedFolderProperty fp = new ManagedFolderProperty();
        fp.managedPath = folder.getFullName();
        // metadata and its record in one save: never "recorded" without being applied
        try (hudson.BulkChange bc = new hudson.BulkChange(folder)) {
            if (a.folder() != null && a.folder().declared()) {
                fp.metadataOwner = ManagedJobProperty.key(source, a.repository());
                fp.displayName = a.folder().displayName();
                fp.description = a.folder().description();
                folder.setDescription(a.folder().description());
                folder.setDisplayName(a.folder().displayName());
            }
            folder.addProperty(fp);
            bc.commit();
        } catch (IOException | RuntimeException e) {
            // never delete it: the folder was already published, and a listener may have put items in it.
            // It stays unmanaged, also in memory, so a later ordinary save cannot persist the failed ownership.
            try (hudson.BulkChange undo = new hudson.BulkChange(folder)) { // memory only
                folder.getProperties().remove(fp);
                folder.setDescription(liveDescription);
                folder.setDisplayName(liveDisplayName);
            } catch (IOException | RuntimeException ignored) {
                // nothing is saved inside an uncommitted BulkChange
            }
            throw new IOException("folder " + path + " was created but its discovery ownership could not be saved", e);
        }
        AUDIT.info(() -> "created folder " + path + " for " + source + "/" + a.repository());
    }

    private void updateFolder(PlanAction a) throws IOException {
        if (!(Jenkins.get().getItemByFullName(a.item()) instanceof AbstractFolder<?> folder)) {
            skip(a, "folder vanished");
            return;
        }
        ManagedFolderProperty fp = folder.getProperties().get(ManagedFolderProperty.class);
        String me = ManagedJobProperty.key(source, a.repository());
        // a release planned for an owner applies only while that owner still holds this folder
        String released = releasedFolderOwners.get(a.item());
        if (fp == null
                || (released != null
                        // a release only where it was recorded: never on a folder moved here since the plan
                        ? !released.equals(fp.metadataOwner)
                                || !folder.getFullName().equalsIgnoreCase(fp.managedPath)
                        : fp.metadataOwner != null && !fp.metadataOwner.equals(me))) {
            skip(a, "folder ownership changed");
            return;
        }
        String oldOwner = fp.metadataOwner;
        String oldName = fp.displayName;
        String oldDescription = fp.description;
        String oldPath = fp.managedPath;
        String liveName = folder.getDisplayNameOrNull();
        String liveDescription = folder.getDescription();
        // live metadata and its record in one save; on failure both stay as they were, so the next scan retries
        try (hudson.BulkChange bc = new hudson.BulkChange(folder)) {
            String name = a.folder().displayName();
            String description = a.folder().description();
            // a release that nobody takes over leaves the folder unowned, free for the next declarer
            fp.metadataOwner = released != null && !a.folder().declared() ? null : me;
            // each field is set by the declaration or cleared if this plugin recorded it; a field neither set is
            // an operator's and stays as it is
            // REPORT/IGNORE, same owner: only a field the declaration changed is written, never a manual edit
            boolean keep = keepsEdits(reconciliation) && released == null && me.equals(oldOwner);
            if ((description != null || oldDescription != null)
                    && !(keep && Objects.equals(description, oldDescription))) {
                folder.setDescription(description);
            }
            if ((name != null || oldName != null) && !(keep && Objects.equals(name, oldName))) {
                folder.setDisplayName(name);
            }
            fp.displayName = name;
            fp.description = description;
            fp.managedPath = folder.getFullName();
            bc.commit();
        } catch (IOException | RuntimeException e) {
            fp.metadataOwner = oldOwner;
            fp.displayName = oldName;
            fp.description = oldDescription;
            fp.managedPath = oldPath;
            try (hudson.BulkChange undo = new hudson.BulkChange(folder)) { // in memory only
                folder.setDescription(liveDescription);
                folder.setDisplayName(liveName);
            } catch (IOException ignored) {
                // nothing is saved inside an uncommitted BulkChange
            }
            throw e;
        }
    }

    /** Plugin-owned live fields of a job, restored in memory when a write could not be saved. */
    private record LiveFields(
            org.jenkinsci.plugins.workflow.flow.FlowDefinition definition,
            String displayName,
            String description,
            boolean disabled) {
        static LiveFields of(WorkflowJob job) {
            return new LiveFields(
                    job.getDefinition(), job.getDisplayNameOrNull(), job.getDescription(), job.isDisabled());
        }

        /**
         * The rest of {@code makeDisabled(true)}, run only once a disable set with {@code setDisabled} was saved:
         * a failed save must not have cancelled queued builds it cannot bring back.
         */
        void disabledSaved(WorkflowJob job) {
            if (!disabled && job.isDisabled()) {
                // Queue.cancel(task) stops at the first item: each waiting build of the job is cancelled
                hudson.model.Queue queue = Jenkins.get().getQueue();
                hudson.model.Queue.withLock(() -> queue.getItems(job).forEach(queue::cancel));
                hudson.model.listeners.ItemListener.fireOnUpdated(job);
            }
        }

        /**
         * {@code makeDisabled(true)} cancels the queue before the job is saved; this sets only the flag, and
         * {@link #disabledSaved} does the rest once the save succeeded. The setter is meant for core only, but it
         * is the only way to keep an operator's queued builds when the save fails.
         */
        @org.kohsuke.accmod.restrictions.suppressions.SuppressRestrictedWarnings(WorkflowJob.class)
        static void disableUnsaved(WorkflowJob job) {
            job.setDisabled(true);
        }

        void restore(WorkflowJob job) {
            try (hudson.BulkChange undo = new hudson.BulkChange(job)) { // never committed: memory only
                job.setDefinition(definition);
                job.setDisplayName(displayName);
                job.setDescription(description);
                if (job.isDisabled() != disabled) {
                    job.makeDisabled(disabled); // back to the saved state: nothing to cancel there
                }
            } catch (IOException | RuntimeException ignored) {
                // nothing is saved inside an uncommitted BulkChange
            }
        }
    }

    private void createJob(PlanAction a) throws IOException {
        String path = a.item();
        if (Jenkins.get().getItemByFullName(path) != null) {
            skip(a, "item appeared concurrently");
            return;
        }
        ModifiableTopLevelItemGroup parent = group(Paths.parent(path));
        if (parent == null) {
            skip(a, "parent folder missing");
            return;
        }
        WorkflowJob job = (WorkflowJob) parent.createProject(
                Jenkins.get().getDescriptorByType(WorkflowJob.DescriptorImpl.class), Paths.leaf(path), true);
        ManagedJobProperty p = new ManagedJobProperty();
        p.source = source;
        p.repository = a.repository();
        // the job is already published: listeners may have configured it or queued a build
        LiveFields live = LiveFields.of(job);
        try (hudson.BulkChange bc = new hudson.BulkChange(job)) {
            write(job, p, a.job(), false);
            recordPendingBuild(job, p, path);
            job.addProperty(p);
            bc.commit();
        } catch (IOException | RuntimeException e) {
            // never delete it: keep the published job, undo only this plugin's unsaved changes, and report
            detach(job, p);
            live.restore(job);
            throw new IOException("job " + path + " was created but its discovery ownership could not be saved", e);
        }
        live.disabledSaved(job);
        AUDIT.info(() -> "created job " + path + " for " + source + "/" + a.repository());
    }

    /**
     * Persists the planned post-sync request in the same save that advances the job's fingerprints. If the
     * controller stops before it is enqueued, the next scan finds it in flight with no queue item or build,
     * marks it lost and retries it, instead of seeing unchanged fingerprints and no work.
     */
    private void recordPendingBuild(WorkflowJob job, ManagedJobProperty p, String item) {
        PlanAction ps = pendingBuilds.get(item);
        if (ps == null) {
            return;
        }
        PostSyncState st = new PostSyncState();
        st.intentId = ps.intentId();
        st.reasons = ps.postSyncReasons();
        st.revision = ps.job().executionRevision();
        st.inputs = PostSyncService.inputs(job, p); // so a request lost before its first enqueue can be retried
        if (ps.type() == Type.POST_SYNC_SUPPRESSED) {
            // held back by policy: still recorded now, so it can be replayed once trust is granted
            st.status = PostSyncState.Status.SUPPRESSED;
            st.message = ps.detail();
        } else {
            st.status = PostSyncState.Status.SCHEDULING;
            st.message = "pending";
        }
        p.postSync = st;
    }

    private void updateJob(PlanAction a) throws IOException {
        if (!(Jenkins.get().getItemByFullName(a.item()) instanceof WorkflowJob job)) {
            skip(a, "job vanished");
            return;
        }
        ManagedJobProperty p = ManagedJobProperty.owned(job);
        String me = ManagedJobProperty.key(source, a.repository());
        if (a.type() == Type.ADOPT_JOB) {
            if (p != null) {
                skip(a, "job became owned concurrently");
                return;
            }
            ManagedJobProperty forged = job.getProperty(ManagedJobProperty.class);
            // the job may have been redefined since planning: adopt only what still matches the policy now
            String why = reconciliation == null
                    ? "no adoption policy"
                    : Planner.adoptable(job, a.job(), a.repository(), reconciliation, caseSensitive);
            if (why != null) {
                skip(a, "no longer adoptable: " + why);
                return;
            }
            p = new ManagedJobProperty();
            p.source = source;
            p.repository = a.repository();
            p.adoptedFrom = "unowned";
            LiveFields live = LiveFields.of(job);
            // definition, metadata and ownership in one save: a failed adoption leaves the job untouched
            try (hudson.BulkChange bc = new hudson.BulkChange(job)) {
                // p is not published yet: no other thread can lock it
                write(job, p, a.job(), false);
                recordPendingBuild(job, p, a.item());
                if (forged != null) {
                    job.removeProperty(forged); // an unsealed marker is replaced, never kept next to ownership
                }
                job.addProperty(p);
                bc.commit();
            } catch (IOException | RuntimeException e) {
                detach(job, p); // not adopted unless the ownership is on disk
                live.restore(job);
                throw e;
            }
            live.disabledSaved(job);
            AUDIT.info(() -> "adopted job " + a.item() + " for " + me);
            return;
        }
        if (p == null || !p.ownerKey().equals(me)) {
            skip(a, "ownership changed");
            return;
        }
        synchronized (p) {
            ManagedJobProperty before = p.copy();
            PostSyncState replaced = p.postSync;
            LiveFields live = LiveFields.of(job);
            try (hudson.BulkChange bc = new hudson.BulkChange(job)) {
                if (a.type() == Type.SYNC_STATE) {
                    observe(p, a.job());
                    p.managedPath = job.getFullName(); // a job moved in Jenkins and declared at its new path
                    p.seal();
                } else {
                    // REPORT/IGNORE: a manifest change rewrites only the fields it changed, never a manual edit
                    write(job, p, a.job(), keepsEdits(reconciliation));
                }
                recordPendingBuild(job, p, a.item());
                bc.commit();
            } catch (IOException | RuntimeException e) {
                // job fields, hashes and the pending request only change together with a successful save
                p.restoreFrom(before);
                live.restore(job);
                throw e;
            }
            live.disabledSaved(job);
            cancelReplaced(job, replaced, p.postSync);
        }
    }

    /**
     * A still-queued build of the attempt this update replaced or retired would run with outdated parameters (or
     * after post-sync was turned off), and nothing would record its result. Cancelled only once that is saved.
     */
    private static void cancelReplaced(WorkflowJob job, PostSyncState old, PostSyncState now) {
        if (old != null
                && old.queueId >= 0
                && now != null
                && (!Objects.equals(now.intentId, old.intentId) || old.inFlight() && !now.inFlight())) {
            PostSyncService.cancelSuperseded(job, old.queueId, old);
        }
    }

    private static void detach(WorkflowJob job, ManagedJobProperty p) {
        try (hudson.BulkChange undo = new hudson.BulkChange(job)) { // memory only: the file never had it
            job.removeProperty(p);
        } catch (IOException | RuntimeException ignored) {
            // nothing is saved inside an uncommitted BulkChange
        }
    }

    /** Orphan actions need the exact owner the planner saw, at the path it was managed at. */
    private boolean stillOwnedOrphan(WorkflowJob job, ManagedJobProperty p, PlanAction a) {
        return p != null
                && p.isSealed()
                && p.ownerKey().equals(ManagedJobProperty.key(source, a.repository()))
                && p.managedPath.equalsIgnoreCase(job.getFullName());
    }

    /** Writes only plugin-owned fields; other properties, parameters, triggers and history stay untouched. */
    /** Drift policy REPORT or IGNORE: manual edits of fields the manifest did not change are kept. */
    static boolean keepsEdits(io.jenkins.plugins.rjd.config.ReconciliationSettings r) {
        return r != null && r.getDriftPolicy() != io.jenkins.plugins.rjd.config.DriftPolicy.RECONCILE;
    }

    /**
     * The checkout an update leaves, or null to leave the live definition as it is. With edits kept, each field
     * the manifest did not change keeps its live value (remote and credential only as a pair); a live definition that cannot be merged field by field
     * (not a plain Git checkout, or with extra checkout options) is only replaced when the declared checkout changed.
     */
    static ScmFields checkoutAfter(DesiredJob d, ManagedJobProperty p, ScmFields live, boolean keepEdits) {
        ScmFields want = desired(d);
        if (!keepEdits || p == null) {
            return want;
        }
        if (want.equals(new ScmFields(p.remote, p.credentialsId, p.branch, p.scriptPath, p.lightweight, p.yaml))) {
            return null;
        }
        if (live == null || live.checkoutOptions() != null) {
            return want;
        }
        // remote and credential go together: a mixed pair could send a credential to a server it was never for
        boolean keepPair = Objects.equals(d.remote(), p.remote) && Objects.equals(d.credentialsId(), p.credentialsId);
        // format and script path go together too: a file of one format is never handed to the other's parser
        boolean keepScript = Objects.equals(d.scriptPath(), p.scriptPath) && d.yaml() == p.yaml;
        return new ScmFields(
                keepPair ? live.remote() : d.remote(),
                keepPair ? live.credentialsId() : d.credentialsId(),
                Objects.equals(d.branch(), p.branch) ? live.branch() : d.branch(),
                keepScript ? live.scriptPath() : d.scriptPath(),
                d.lightweight() == p.lightweight ? live.lightweight() : d.lightweight(),
                keepScript ? live.yaml() : d.yaml());
    }

    static ScmFields desired(DesiredJob d) {
        return new ScmFields(d.remote(), d.credentialsId(), d.branch(), d.scriptPath(), d.lightweight(), d.yaml());
    }

    /**
     * @param keepEdits a field whose desired value is the one last applied keeps its live value (drift policy
     *     REPORT or IGNORE): only what the manifest changed is written
     */
    private static void write(WorkflowJob job, ManagedJobProperty p, DesiredJob d, boolean keepEdits)
            throws IOException {
        ScmFields live = ScmFields.read(job);
        ScmFields next = checkoutAfter(d, p, live, keepEdits);
        if (next != null && !next.equals(live)) {
            job.setDefinition(next.toDefinition(job));
        }
        if ((!keepEdits || !Objects.equals(d.displayName(), p.displayName))
                && !Objects.equals(job.getDisplayNameOrNull(), d.displayName())) {
            job.setDisplayName(d.displayName());
        }
        if ((!keepEdits || !Objects.equals(Planner.emptyToNull(d.description()), Planner.emptyToNull(p.description)))
                && !Objects.equals(Planner.emptyToNull(job.getDescription()), Planner.emptyToNull(d.description()))) {
            job.setDescription(d.description());
        }
        boolean orphanDisabled = p.orphaned && p.disabledReason != null && p.disabledReason.startsWith("orphan: ");
        if (keepEdits && !orphanDisabled && d.disabled() == p.managedDisabled) {
            // unchanged in the manifest: an operator's enable or disable stays (a returning orphan is re-enabled)
        } else if (d.disabled() && !job.isDisabled()) {
            // Manual disable is preserved: only undo a disable the plugin itself made.
            LiveFields.disableUnsaved(job);
            p.disabledByPlugin = true;
            p.disabledReason = "manifest";
        } else if (d.disabled() && job.isDisabled() && p.disabledByPlugin) {
            p.disabledReason = "manifest";
        } else if (!d.disabled() && p.disabledByPlugin && job.isDisabled()) {
            job.makeDisabled(false);
            p.disabledByPlugin = false;
            p.disabledReason = null;
        } else if (!d.disabled()) {
            p.disabledByPlugin = false;
            p.disabledReason = null;
        }
        // post-sync turned off: the automatic attempt that has not started is retired; its queued build is
        // cancelled once this is saved (cancelReplaced). An operator's build, and anything Jenkins merged into the
        // same queue item, is kept
        if (!d.postSyncEnabled()) {
            retirePending(p, PostSyncState.Status.CANCELLED, "post-sync turned off before the build started");
        }
        p.orphaned = false;
        p.managedPath = job.getFullName();
        p.pipelineId = d.pipelineId();
        p.origin = d.origin();
        p.remote = d.remote();
        p.credentialsId = d.credentialsId();
        p.branch = d.branch();
        p.configBranch = d.configBranch();
        p.scriptPath = d.scriptPath();
        p.lightweight = d.lightweight();
        p.yaml = d.yaml();
        p.displayName = d.displayName();
        p.description = d.description();
        p.managedDisabled = d.disabled();
        p.postSyncParameters = new java.util.LinkedHashMap<>(d.postSyncParameters());
        p.postSyncQuietPeriod = d.postSyncQuietPeriod();
        p.postSyncByRevision =
                d.postSyncEvents().contains(io.jenkins.plugins.rjd.config.PostSyncEvent.REPOSITORY_CHANGED.id());
        p.lastAppliedHash = d.configHash();
        p.lastAppliedMillis = System.currentTimeMillis();
        observe(p, d);
        p.seal();
    }

    /** Retires the automatic attempt that has not started; an operator's build is kept. */
    private static void retirePending(ManagedJobProperty p, PostSyncState.Status status, String message) {
        if (p.postSync != null && p.postSync.pendingAutomatic()) {
            PostSyncState st = p.postSync.copy();
            st.status = status;
            st.message = message;
            p.postSync = st;
        }
    }

    private static void observe(ManagedJobProperty p, DesiredJob d) {
        p.executionRevision = d.executionRevision();
        p.jenkinsfileHash = d.jenkinsfileHash();
        p.watchedFilesHash = d.watchedFilesHash();
    }

    private void markOrphan(PlanAction a, boolean disable) throws IOException {
        if (!(Jenkins.get().getItemByFullName(a.item()) instanceof WorkflowJob job)) {
            return;
        }
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        if (!stillOwnedOrphan(job, p, a)) {
            skip(a, "ownership changed");
            return;
        }
        synchronized (p) {
            ManagedJobProperty before = p.copy();
            LiveFields live = LiveFields.of(job);
            try (hudson.BulkChange bc = new hudson.BulkChange(job)) {
                p.orphaned = true;
                // withdrawn now, not only refused at dispatch: the orphan mark is not sealed, a config.xml post can
                // clear it. CANCELLED, as an operator's cancel: only ever replayed as a checked retry
                retirePending(
                        p, PostSyncState.Status.CANCELLED, "withdrawn: the job became an orphan (" + a.detail() + ")");
                if (disable && !live.disabled()) {
                    p.disabledByPlugin = true;
                    p.disabledReason = "orphan: " + a.detail();
                    LiveFields.disableUnsaved(job);
                }
                bc.commit();
            } catch (IOException | RuntimeException e) {
                p.restoreFrom(before);
                live.restore(job);
                throw e;
            }
            live.disabledSaved(job);
            cancelReplaced(job, before.postSync, p.postSync);
        }
        AUDIT.info(() -> (disable ? "disabled" : "marked") + " orphan " + a.item() + ": " + a.detail());
    }

    private void deleteOrphan(PlanAction a) throws IOException, InterruptedException {
        if (!(Jenkins.get().getItemByFullName(a.item()) instanceof WorkflowJob job)) {
            return;
        }
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        // no new build is admitted from the last idle check until the job is gone: deletion would cancel it
        boolean[] owned = {false};
        boolean[] idle = {false};
        try {
            // guard and idle check under the queue lock, which admission also holds: a submission is either
            // already visible here, or is refused by the guard
            hudson.model.Queue.withLock(() -> {
                DELETING.add(job);
                owned[0] = stillOwnedOrphan(job, p, a);
                idle[0] = owned[0] && !Planner.busy(job);
            });
            if (!owned[0]) {
                skip(a, "ownership changed");
                return;
            }
            if (!idle[0]) {
                skip(a, "running or queued: kept, marked orphan");
                return; // marked below, outside the queue lock and the deletion guard
            }
            // the locks a rename holds (parent, then the item): the job deleted is the one at the planned name
            synchronized (job.getParent()) {
                synchronized (job) {
                    if (!job.getFullName().equalsIgnoreCase(a.item())) {
                        skip(a, "renamed to " + job.getFullName() + " since the plan");
                        return;
                    }
                    // deleted and replaced at the same path since: delete() would remove the replacement's files
                    if (Jenkins.get().getItemByFullName(a.item()) != job
                            || job.getProperty(ManagedJobProperty.class) != p) {
                        skip(a, "replaced since the plan");
                        return;
                    }
                    job.delete();
                }
            }
        } finally {
            DELETING.remove(job);
            if (owned[0] && !idle[0] && !Planner.markedOrphan(p)) {
                // became busy since the plan: kept, marked as the planner marks a busy orphan
                markOrphan(a, false);
            }
        }
        AUDIT.info(() -> "deleted orphan " + a.item() + ": " + a.detail());
    }

    static final java.util.Set<hudson.model.Queue.Task> DELETING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Refuses builds of an orphan while its deletion is decided and carried out. */
    @hudson.Extension
    public static class DeletionGuard extends hudson.model.Queue.QueueDecisionHandler {
        @Override
        public boolean shouldSchedule(hudson.model.Queue.Task p, List<hudson.model.Action> actions) {
            return !DELETING.contains(p);
        }
    }

    /** @return the first security-relevant field where the live SCM definition differs, or null. */
    static String liveMismatch(WorkflowJob job, DesiredJob d) {
        return liveMismatch(job, approved(d));
    }

    /**
     * The live checkout Jenkins will run, as text; null when it cannot be verified: not a single-branch Git
     * checkout, or with options (merge, build chooser, refspec, ...) whose settings may pick other code.
     */
    public static String liveDefinition(WorkflowJob job) {
        ScmFields f = ScmFields.read(job);
        return f == null || f.checkoutOptions() != null ? null : f.toString();
    }

    /**
     * Why the live checkout must not run with credentials, or null: a credentialed remote over plain HTTP, one that
     * cannot be verified (blank, or holding a variable expanded at checkout), or submodules given the parent's
     * credentials. The live one:
     * an operator's edit kept under REPORT or IGNORE is what runs, whatever discovery recorded.
     */
    public static String unsafeCheckout(WorkflowJob job) {
        // any Pipeline-from-SCM definition, Groovy or YAML, a subclass included: whatever it does with the file, it
        // checks out this SCM
        org.jenkinsci.plugins.workflow.flow.FlowDefinition definition = job.getDefinition();
        hudson.scm.SCM scm = definition instanceof org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition d
                ? d.getScm()
                : yaml(definition) ? YamlDefinition.source(definition).scm() : null;
        if (scm instanceof hudson.plugins.git.GitSCM git) {
            // submodules given the parent's credentials: their URLs (in the repository) cannot be checked here
            boolean forwarded = git.getExtensions().stream()
                    .anyMatch(e -> e instanceof hudson.plugins.git.extensions.impl.SubmoduleOption so
                            && !so.isDisableSubmodules()
                            && so.isParentCredentials());
            if (forwarded
                    && git.getUserRemoteConfigs().stream()
                            .anyMatch(r -> hudson.Util.fixEmptyAndTrim(r.getCredentialsId()) != null
                                    || io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(r.getUrl()))) {
                return "the job forwards its credentials to submodules, whose URLs cannot be verified: disable"
                        + " \"Use credentials from default remote of parent repository\" first";
            }
            // every remote, whatever the branches: a second remote is fetched with its own credentials too
            for (hudson.plugins.git.UserRemoteConfig r : git.getUserRemoteConfigs()) {
                // a variable may expand to http:// at checkout: never trusted with credentials either
                String url = r.getUrl();
                // a variable may expand to http:// or another host at checkout: only one in the path after a fixed
                // scheme and host is checked like the rest
                boolean variable = url != null && url.contains("$");
                String fixed = variable ? url.substring(0, url.indexOf('$')) : url;
                // a password in the URL itself counts as credentials too
                // (a variable scheme or host, which could supply one, is refused below whatever the credentials)
                boolean credentials = hudson.Util.fixEmptyAndTrim(r.getCredentialsId()) != null
                        || io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(url);
                // a variable outside the path (after scheme://host/ or Git's [user@]host:path spelling, with a fixed
                // path start: right after the colon it could expand to "//another-host") may supply the whole URL,
                // a password included: refused whatever the credentials ID
                if (variable && !fixed.matches("(?i)[a-z][a-z0-9+.-]*://[^/]+/.*|([^@/:]+@)?[^@/:]+:[^/].*")) {
                    return "the job's remote holds a variable outside its path: fix its scheme and host first";
                }
                if (credentials
                        && (fixed == null
                                || !io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords(fixed))) {
                    return "the job checks out over plain http:// with credentials: use https:// or SSH first";
                }
            }
        }
        return null;
    }

    /** The optional YAML definition or a subclass of it, by name: its class exists only with that plugin. */
    private static boolean yaml(Object definition) {
        for (Class<?> c = definition == null ? null : definition.getClass(); c != null; c = c.getSuperclass()) {
            if (c.getName().equals(YamlDefinition.CLASS)) {
                return true;
            }
        }
        return false;
    }

    /** @return whether the job's supported definition checks out lightweight, or null for any other definition */
    public static Boolean lightweight(WorkflowJob job) {
        return ScmFields.lightweight(job.getDefinition());
    }

    static PostSyncService.Approved approved(DesiredJob d) {
        return new PostSyncService.Approved(
                d.remote(),
                d.credentialsId(),
                d.branch(),
                d.scriptPath(),
                d.yaml(),
                List.copyOf(d.settingsBranches()),
                d.fullName());
    }

    /** Whether the live checkout is still the one discovery last applied (operator-requested builds). */
    public static String liveMismatch(WorkflowJob job, ManagedJobProperty p) {
        return liveMismatch(
                job,
                new PostSyncService.Approved(
                        p.remote, p.credentialsId, p.branch, p.scriptPath, p.yaml, List.of(), job.getFullName()));
    }

    /** Also checked when an automatic build is dispatched, since Jenkins reads the definition only then. */
    public static String liveMismatch(WorkflowJob job, PostSyncService.Approved d) {
        ScmFields live = ScmFields.read(job);
        if (live == null) {
            return "definition";
        }
        if (!ScmFields.sameRemote(live.remote(), d.remote())) {
            return "remote";
        }
        if (live.remote() != null && live.remote().contains("$")) {
            return "remote with a variable the Git plugin would expand"; // also for jobs saved before the check
        }
        if (!Objects.equals(live.credentialsId(), d.credentialsId())) {
            return "credentials";
        }
        if (!Objects.equals(live.branch(), d.branch())) {
            return "branch";
        }
        if (!Objects.equals(live.scriptPath(), d.scriptPath())) {
            return "script path";
        }
        if (live.yaml() != d.yaml()) {
            return "definition type";
        }
        if (live.checkoutOptions() != null) {
            return "checkout options: " + live.checkoutOptions();
        }
        return null;
    }

    private void postSync(PlanAction a, Head read) throws IOException, InterruptedException {
        if (!(Jenkins.get().getItemByFullName(a.item()) instanceof WorkflowJob job)) {
            return;
        }
        ManagedJobProperty p = ManagedJobProperty.owned(job);
        DesiredJob d = a.job();
        // a failed apply or a disabled job never triggers an automatic build
        if (p == null
                || !p.ownerKey().equals(ManagedJobProperty.key(source, a.repository()))
                || !Objects.equals(p.lastAppliedHash, d.configHash())
                || job.isDisabled()) {
            skip(a, "job not in the applied desired state");
            return;
        }
        // The build runs the job's live definition, which drift (IGNORE/REPORT) may have changed: only run
        // automatically what the administrator's trust check approved.
        String mismatch = liveMismatch(job, d);
        if (mismatch != null && a.type() == Type.POST_SYNC_RETRY) {
            // the failed attempt stays as it is (parameters, attempt count): restoring the checkout must not
            // turn its retry into a new build that is no longer compared with it
            skip(a, "retry not run: live " + mismatch + " differs from the approved definition");
            return;
        }
        if (mismatch != null) {
            synchronized (p) {
                PostSyncState previous = p.postSync;
                // only the request this scan recorded: an operator's build requested since is newer
                if (previous != null && !a.intentId().equals(previous.intentId)) {
                    skip(a, "replaced by a newer request (e.g. an operator's build) since the scan recorded it");
                    return;
                }
                PostSyncState st = new PostSyncState();
                st.intentId = a.intentId();
                st.reasons = a.postSyncReasons();
                st.status = PostSyncState.Status.SUPPRESSED;
                st.message = "live job definition differs from the approved one (" + mismatch + ")";
                p.postSync = st;
                PostSyncService.saveOrRestore(job, p, previous);
            }
            skip(a, "automatic build suppressed: live " + mismatch + " differs from the approved definition");
            return;
        }
        // the commit the build will load, on the job's checkout remote (read before the lock): what discovery read
        // may differ (a mirror). A checkout changed since that read is not the one it describes. Unread, the build
        // records no commit, so it gets no retry
        if (read != null && read.busy()) {
            // the request stays recorded: the next scan finds it never submitted and requests it then
            skip(a, "not requested now: no branch-head read capacity (busy); the next scan requests it");
            return;
        }
        String head = read != null
                        && Objects.equals(read.remote(), p.remote)
                        && Objects.equals(read.credentialsId(), p.credentialsId)
                        && Objects.equals(read.branch(), p.branch)
                ? read.revision()
                : null;
        if (a.type() == Type.POST_SYNC_RETRY) {
            PostSyncState failed = p.postSync;
            // lost before its first submission: no build ran, so there is no commit to match
            boolean neverRan = failed != null && failed.attempts == 0 && failed.requestId == null;
            if (head != null && failed != null && !neverRan && PostSyncService.branchMoved(failed, head)) {
                // known for certain: this attempt can never be replayed, so it stops being offered and retried
                synchronized (p) {
                    // only the attempt this plan meant to retry, still retryable: never a newer request since
                    if (p.postSync == failed
                            && failed.retryable()
                            && a.intentId().equals(failed.intentId)
                            && Objects.equals(failed.requestId, retryOf.get(a.item()))) {
                        PostSyncState st = failed.copy();
                        st.status = PostSyncState.Status.INPUTS_CHANGED;
                        st.message = PostSyncService.BRANCH_MOVED;
                        p.postSync = st;
                        PostSyncService.saveOrRestore(job, p, failed);
                    }
                }
            }
            // a request that never ran is submitted like a first one: an unknown head only means no retry later
            if (head == null && !neverRan || failed == null || !neverRan && PostSyncService.branchMoved(failed, head)) {
                skip(
                        a,
                        "retry not run: "
                                + (head == null
                                        ? "the branch could not be read on the checkout remote"
                                        : PostSyncService.BRANCH_MOVED));
                return;
            }
        }
        PostSyncState st = PostSyncService.schedule(
                job,
                p,
                new PostSyncService.Request(
                        source,
                        a.repository(),
                        d.branch(),
                        head,
                        a.postSyncReasons(),
                        a.intentId(),
                        d.postSyncParameters(),
                        d.postSyncQuietPeriod(),
                        approved(d),
                        // a retry only of the failed attempt the planner saw, still current and retryable
                        a.type() == Type.POST_SYNC_RETRY,
                        retryOf.get(a.item())));
        if (st == null) {
            skip(
                    a,
                    a.type() == Type.POST_SYNC_RETRY
                            ? "retry no longer applicable: the attempt was already retried, or what it would run changed"
                            : "replaced by a newer request (e.g. an operator's build) since the scan recorded it");
            return;
        }
        if (st.status == PostSyncState.Status.BIND_ERROR || st.status == PostSyncState.Status.REFUSED) {
            // the requested build never started: the scan must not look healthy
            failures.add(a.item() + ": post-sync " + st.status + ": " + st.message);
        }
    }

    /**
     * Recover in-flight post-sync state for the source's jobs.
     *
     * @param scope repositories the scan is about (a targeted scan never touches the others), or null for all
     * @param stillCurrent checked under the mutation lock before each job, like {@link #apply}
     * @return one error per job whose recovered state could not be saved; the other jobs are still recovered
     */
    public static List<String> recover(
            String source, java.util.Set<String> scope, java.util.function.BooleanSupplier stillCurrent)
            throws InterruptedException {
        List<String> errors = new ArrayList<>();
        var queued = PostSyncService.queueByTask(); // once for all jobs, not one queue walk per job
        for (WorkflowJob job : Jenkins.get().allItems(WorkflowJob.class)) {
            ManagedJobProperty p = ManagedJobProperty.owned(job); // a broken seal is no ownership: nothing written
            if (p != null && source.equals(p.source) && (scope == null || scope.contains(p.repository))) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("scan interrupted: recovery of the remaining jobs skipped");
                }
                LOCK.lockInterruptibly();
                try {
                    if (!stillCurrent.getAsBoolean()) {
                        errors.add("configuration changed or source disabled during the scan: recovery skipped");
                        break;
                    }
                    PostSyncService.recover(job, p, queued);
                } catch (IOException e) {
                    errors.add("post-sync recovery of " + job.getFullName() + ": " + e.getMessage());
                } finally {
                    LOCK.unlock();
                }
            }
        }
        return errors;
    }
}
