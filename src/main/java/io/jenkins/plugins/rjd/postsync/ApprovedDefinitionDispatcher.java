package io.jenkins.plugins.rjd.postsync;

import hudson.Extension;
import hudson.model.Cause;
import hudson.model.Queue;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.QueueTaskDispatcher;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.EffectiveSource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.util.AntGlob;
import java.io.IOException;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Jenkins reads a job's definition when the build starts, not when it is queued. An automatic post-sync request
 * therefore re-checks, at dispatch, that the job still has the approved checkout and owner and that the source
 * still trusts automatic builds for that branch. Otherwise the item is cancelled and the request recorded as
 * suppressed.
 *
 * <p>shortcut: a reconfiguration between this check and the run reading its definition (milliseconds, needs
 * Configure) still runs the new definition; closing it needs workflow-job to bind the run to a definition.
 */
@Extension
public class ApprovedDefinitionDispatcher extends QueueTaskDispatcher {
    private static final Logger LOGGER = Logger.getLogger(ApprovedDefinitionDispatcher.class.getName());

    @Override
    public CauseOfBlockage canRun(Queue.Item item) {
        if (!(item.task instanceof WorkflowJob job)) {
            return null;
        }
        if (superseded(job.getProperty(ManagedJobProperty.class), item.getCauses())) {
            // normally cancelled when replaced; a controller stop between saving the replacement and cancelling
            // leaves it in the persisted queue, where it would run outdated parameters untracked
            String why = "superseded by a newer post-sync request";
            long id = item.getId();
            jenkins.util.Timer.get().execute(() -> cancelIfSuperseded(job, id));
            return new CauseOfBlockage() {
                @Override
                public String getShortDescription() {
                    return "Repository Job Discovery: " + why;
                }
            };
        }
        Refusal refusal = refusal(job, item);
        if (refusal != null) {
            // called under the queue lock: record and cancel afterwards, outside it, after checking again
            long id = item.getId();
            jenkins.util.Timer.get().execute(() -> reject(job, id));
            return new CauseOfBlockage() {
                @Override
                public String getShortDescription() {
                    return "Repository Job Discovery: " + refusal.why();
                }
            };
        }
        return null;
    }

    record Refusal(String why, PostSyncState.Status status) {}

    /**
     * The job's parameters are no longer the queued ones, in either direction: a removed one is dropped from the
     * build, an added one gives the script its default. Either way the build would not run as it was bound.
     * Null when the names match (no parameters queued counts as none).
     */
    public static String parametersChanged(WorkflowJob job, hudson.model.ParametersAction queued) {
        java.util.Set<String> was = new java.util.TreeSet<>();
        if (queued != null) {
            queued.getAllParameters().forEach(v -> was.add(v.getName()));
        }
        java.util.Set<String> now = new java.util.TreeSet<>();
        hudson.model.ParametersDefinitionProperty pdp =
                job.getProperty(hudson.model.ParametersDefinitionProperty.class);
        if (pdp != null) {
            now.addAll(pdp.getParameterDefinitionNames());
        }
        if (!was.equals(now)) {
            return "the job's parameters changed since the build was queued (" + was + " -> " + now + ")";
        }
        for (hudson.model.ParameterValue v :
                queued == null ? List.<hudson.model.ParameterValue>of() : queued.getAllParameters()) {
            // e.g. a choice removed since: the value is never echoed (it may be a secret)
            hudson.model.ParameterDefinition d = pdp == null ? null : pdp.getParameterDefinition(v.getName());
            if (d == null || !d.isValid(v)) {
                return "parameter '" + v.getName() + "' no longer accepts its queued value";
            }
        }
        return null;
    }

    /** Why an automatic request or a retry among these causes must not run now, or null. */
    static Refusal refusal(WorkflowJob job, Queue.Item item) {
        String unsafe = item.getCauses().stream().anyMatch(c -> c instanceof RepositorySyncCause)
                ? io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job)
                : null;
        if (unsafe != null) {
            // any build this plugin queued, an operator's too, against the live checkout that would run; the job's
            // current attempt, whichever of the merged causes it is, decides the status: a retry never becomes
            // replayable as a new build once the checkout is fixed
            ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
            PostSyncState current = p == null ? null : p.postSync;
            boolean retry = item.getCauses().stream()
                    .anyMatch(c -> c instanceof RepositorySyncCause r
                            && r.isRetry()
                            && (current == null || PostSyncService.matches(List.of(c), current)));
            return new Refusal(unsafe, retry ? PostSyncState.Status.INPUTS_CHANGED : PostSyncState.Status.SUPPRESSED);
        }
        for (Cause c : item.getCauses()) {
            if (c instanceof RepositorySyncCause r && (r.getApproved() != null || r.isRetry())) {
                // an automatic retry passes both: the source's live approval, then its own inputs
                String denied = r.getApproved() == null ? null : rejection(job, r);
                String why = denied == null && r.isRetry() ? retryRejection(job, r) : denied;
                if (why == null) {
                    // a first request too: Jenkins only passes on the parameters the job still defines
                    String changed = parametersChanged(job, item.getAction(hudson.model.ParametersAction.class));
                    if (changed != null && !r.isRetry()) {
                        return new Refusal(changed, PostSyncState.Status.BIND_ERROR);
                    }
                    why = changed;
                }
                if (why != null) {
                    // a retry never becomes replayable as a new build: only a first request is held back for later
                    return new Refusal(
                            why,
                            denied == null || r.isRetry()
                                    ? PostSyncState.Status.INPUTS_CHANGED
                                    : PostSyncState.Status.SUPPRESSED);
                }
            }
        }
        return null;
    }

    /**
     * Every cause is a post-sync request, and none is the job's current, live one: nothing still wants this item. An
     * item Jenkins merged with another kind of request is kept, so that request still runs.
     */
    static boolean superseded(ManagedJobProperty p, List<Cause> causes) {
        PostSyncState current = p == null ? null : p.postSync;
        return current != null
                && current.intentId != null
                && !causes.isEmpty()
                && causes.stream().allMatch(c -> c instanceof RepositorySyncCause)
                // the exact attempt, not only its intent: an older attempt of the same intent is not tracked either;
                // nor is a retired one (post-sync turned off), whose cancellation a controller stop interrupted
                // nor a refused retry (INPUTS_CHANGED), whose cancellation a stop interrupted after it was recorded
                && (!PostSyncService.matches(causes, current)
                        || current.status == PostSyncState.Status.CANCELLED
                        || current.status == PostSyncState.Status.INPUTS_CHANGED);
    }

    /**
     * Cancels the item if it is still superseded, rechecked on the live item: canRun saw state that a failed save
     * may have rolled back since, and Jenkins may have merged another request into the item. Job-property lock,
     * then queue lock, as everywhere else.
     */
    public static void cancelIfSuperseded(WorkflowJob job, long queueId) {
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        if (p == null) {
            return;
        }
        synchronized (p) {
            Queue.withLock(() -> {
                Queue.Item q = Queue.getInstance().getItem(queueId);
                // the locked property must still be the job's: a configuration update may have replaced it, and
                // the replacement's state is not protected by this lock (the next dispatch check sees it)
                if (q != null
                        && !(q instanceof Queue.LeftItem)
                        && job.getProperty(ManagedJobProperty.class) == p
                        && superseded(p, q.getCauses())) {
                    Queue.getInstance().cancel(q);
                    LOGGER.log(Level.INFO, "cancelled superseded post-sync build of {0}", job.getFullName());
                }
            });
        }
    }

    /** A retry replays its attempt only while the job, including its live checkout, still matches it. */
    static String retryRejection(WorkflowJob job, RepositorySyncCause r) {
        ManagedJobProperty p = ManagedJobProperty.owned(job);
        // against what the retry carries, not the job's latest attempt, which a newer request may have replaced
        if (p == null || io.jenkins.plugins.rjd.plan.Applier.liveDefinition(job) == null) {
            return "the job's definition can no longer be verified";
        }
        return PostSyncService.inputs(job, p).equals(r.getRetryInputs())
                ? null
                : "the job's configuration changed since the retry was requested";
    }

    /** Compiled filters of the current configuration version only; dispatch runs under the queue lock. */
    private static final java.util.Map<String, io.jenkins.plugins.rjd.config.RepositoryMatcher> MATCHERS =
            new java.util.HashMap<>();

    private static long matchersGeneration = -1;

    /** @param generation read before {@code s}: a source saved after it is never cached under it */
    private static synchronized io.jenkins.plugins.rjd.config.RepositoryMatcher matcher(
            long generation, DiscoverySource s) {
        if (generation < matchersGeneration) {
            return compile(s); // a caller that read an older version: correct, just not cached
        }
        if (generation > matchersGeneration) {
            MATCHERS.clear(); // removed or replaced sources do not keep theirs
            matchersGeneration = generation;
        }
        return MATCHERS.computeIfAbsent(s.getName(), k -> compile(s));
    }

    private static io.jenkins.plugins.rjd.config.RepositoryMatcher compile(DiscoverySource s) {
        return io.jenkins.plugins.rjd.config.RepositoryMatcher.of(
                s.getRepositories(), io.jenkins.plugins.rjd.scm.ProviderRegistry.caseSensitive(s.getType()));
    }

    static int cachedMatchers() {
        synchronized (ApprovedDefinitionDispatcher.class) {
            return MATCHERS.size();
        }
    }

    static String rejection(WorkflowJob job, RepositorySyncCause r) {
        ManagedJobProperty p = ManagedJobProperty.owned(job); // as the scanner sees it: a broken seal is no owner
        if (p == null || !p.ownerKey().equals(ManagedJobProperty.key(r.getSource(), r.getRepository()))) {
            return "job ownership changed since the request was approved";
        }
        if (r.getApproved().path() == null || !r.getApproved().path().equalsIgnoreCase(job.getFullName())) {
            // the same credentials ID can name another credential in the folder it moved to
            return "the job moved since the request was approved";
        }
        if (job.isDisabled()) {
            return "job disabled";
        }
        if (r.getApproved().credentialsId() != null
                && !io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords(
                        r.getApproved().remote())) {
            // e.g. approved before plain-HTTP checkouts were refused: its checkout would send the password in clear
            return "the job checks out over plain http:// with credentials";
        }
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        long generation = cfg.getGeneration();
        DiscoverySource s = cfg.getSource(r.getSource());
        if (!cfg.isEnabled() || s == null || !s.isEnabled()) {
            return "source " + r.getSource() + " is disabled or removed";
        }
        try {
            if (!matcher(generation, s).matches(r.getRepository())) {
                return "repository " + r.getRepository() + " is no longer selected by the source";
            }
        } catch (IllegalArgumentException e) {
            return "the source's repository selection is invalid";
        }
        EffectiveSource es = cfg.effective(s);
        // the repository must still be declared, with the checkout the request was approved for
        io.jenkins.plugins.rjd.scm.ProviderAdapter adapter =
                io.jenkins.plugins.rjd.scm.ProviderAdapter.forType(s.getType());
        String currentRemote = adapter == null ? null : adapter.currentCheckoutRemote(s, r.getRepository());
        if (currentRemote == null) {
            return "repository " + r.getRepository() + " is no longer declared by the source";
        }
        if (!currentRemote
                .trim()
                .equals(String.valueOf(r.getApproved().remote()).trim())) {
            return "the source now checks " + r.getRepository() + " out from another remote";
        }
        if (!java.util.Objects.equals(
                es.checkoutCredentialsId(), r.getApproved().credentialsId())) {
            return "the source's checkout credentials changed";
        }
        if (!Boolean.TRUE.equals(es.trust().getAllowAutomaticBuilds())) {
            return "automatic builds are no longer allowed for source " + r.getSource();
        }
        // every branch the approval relied on, against the live policy
        java.util.List<String> branches =
                new java.util.ArrayList<>(r.getApproved().settingsBranches());
        branches.add(r.getApproved().branch());
        for (String branch : branches) {
            if (es.trust().getTrustedBranches().stream()
                    .noneMatch(b -> AntGlob.compile(b, true).matches(branch))) {
                return "branch " + branch + " is no longer trusted";
            }
        }
        if (es.trust().getDestinations().stream()
                .noneMatch(d -> AntGlob.compile(d, true).matches(job.getFullName()))) {
            return "the job is no longer inside the source's allowed destinations";
        }
        String m = Applier.liveMismatch(job, r.getApproved());
        return m == null ? null : "live " + m + " differs from the approved definition";
    }

    /**
     * Records and cancels a refusal seen by {@link #canRun}, decided again on the live item under the job-property
     * lock that scans hold while they save: canRun may have seen fields a failed save has rolled back since. No
     * refusal any more: nothing happens, and the next dispatch check runs the item.
     */
    static void reject(WorkflowJob job, long queueId) {
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        synchronized (p != null ? p : job) {
            Queue.Item q = Queue.getInstance().getItem(queueId);
            if (q == null || q instanceof Queue.LeftItem) {
                return;
            }
            List<Cause> causes = List.copyOf(q.getCauses());
            Refusal r = refusal(job, q);
            if (r == null) {
                return;
            }
            if (p != null) {
                try {
                    PostSyncState previous = p.postSync;
                    // the job's current attempt, whichever of the item's merged causes it is (Jenkins merges
                    // equal requests); a delayed callback for an older attempt changes nothing
                    if (previous != null && previous.inFlight() && PostSyncService.matches(causes, previous)) {
                        PostSyncState st = previous.copy();
                        st.status = r.status();
                        st.message = r.status() == PostSyncState.Status.INPUTS_CHANGED
                                ? "retry refused at dispatch: " + r.why() + "; start a new post-sync build"
                                : "rejected at dispatch: " + r.why();
                        p.postSync = st;
                        PostSyncService.saveOrRestore(job, p, previous);
                    }
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "could not record dispatch rejection for " + job.getFullName(), e);
                }
            }
            // the queue replaces the item object when it becomes blocked: cancel whatever now holds this ID
            Queue.Item current = Queue.getInstance().getItem(queueId);
            if (current != null) {
                Queue.getInstance().cancel(current);
            }
            LOGGER.log(Level.INFO, "cancelled post-sync build of {0}: {1}", new Object[] {job.getFullName(), r.why()});
        }
    }
}
