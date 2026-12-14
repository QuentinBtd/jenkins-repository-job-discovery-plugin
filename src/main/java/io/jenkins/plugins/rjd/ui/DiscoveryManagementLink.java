package io.jenkins.plugins.rjd.ui;

import hudson.Extension;
import hudson.model.Item;
import hudson.model.ManagementLink;
import hudson.security.Permission;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.postsync.PostSyncService;
import io.jenkins.plugins.rjd.scan.ScanHistory;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanScheduler;
import io.jenkins.plugins.rjd.scan.ScanService;
import io.jenkins.plugins.rjd.scm.Enumeration;
import io.jenkins.plugins.rjd.scm.ProviderAdapter;
import io.jenkins.plugins.rjd.scm.ProviderRegistry;
import io.jenkins.plugins.rjd.util.Hashing;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;
import jenkins.management.Badge;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;

/** Manage Jenkins status page and operator actions. All mutations are POST with CSRF protection. */
@Extension
public class DiscoveryManagementLink extends ManagementLink {
    private static final Logger AUDIT = Logger.getLogger("io.jenkins.plugins.rjd.audit");
    /** Repository names a preview keeps for display; the count stays complete. */
    public static final int PREVIEW_NAMES = 500;

    /** Errors shown by a preview: a long wrong list must not make the page large. */
    static final int PREVIEW_ERRORS = 20;

    /** The first {@link #PREVIEW_ERRORS} messages, then how many more there are. */
    public static String capped(List<String> errors) {
        int more = errors.size() - PREVIEW_ERRORS;
        return String.join("; ", errors.subList(0, Math.min(errors.size(), PREVIEW_ERRORS)))
                + (more > 0 ? "; and " + more + " more" : "");
    }

    /** An operator's request waits briefly for a branch-head read slot, then is told to try again. */
    static final long HEAD_SLOT_WAIT_MILLIS = 10_000;

    public int getPreviewNames() {
        return PREVIEW_NAMES;
    }

    /** One preview: its lines and count always come from the same record. */
    public record Preview(long generation, int repositories, List<String> lines) {}

    /** Guarded by the class lock; holds only previews of {@link #previewGeneration}. */
    private static final Map<String, Preview> PREVIEWS = new java.util.HashMap<>();

    private static long previewGeneration;

    @Override
    public String getIconFileName() {
        return "symbol-search";
    }

    @Override
    public String getDisplayName() {
        return "Repository Job Discovery";
    }

    @Override
    public String getDescription() {
        return "Source health, plans, managed jobs and post-sync builds.";
    }

    @Override
    public String getUrlName() {
        return "repository-job-discovery";
    }

    @Override
    public Permission getRequiredPermission() {
        return Jenkins.ADMINISTER;
    }

    @Override
    public Category getCategory() {
        return Category.STATUS;
    }

    @Override
    public Badge getBadge() {
        if (!getConfig().isEnabled()) {
            return null;
        }
        Map<String, ScanHistory.Latest> latest = ScanHistory.latest();
        long failing = getSources().stream()
                .filter(DiscoverySource::isEnabled) // a source taken offline on purpose is not a problem
                .map(s -> latest.getOrDefault(s.getName(), ScanHistory.Latest.NONE)
                        .getFull())
                .filter(r -> r != null && !"SUCCESS".equals(r.outcome) && !"DISABLED".equals(r.outcome))
                .count();
        return failing == 0
                ? null
                : new Badge(String.valueOf(failing), failing + " source(s) with problems", Badge.Severity.WARNING);
    }

    public RepositoryJobDiscoveryConfiguration getConfig() {
        return RepositoryJobDiscoveryConfiguration.get();
    }

    public List<DiscoverySource> getSources() {
        return getConfig().getSources();
    }

    public String availability(DiscoverySource s) {
        try {
            String a = ProviderRegistry.availability(s.getType());
            if (a != null) {
                return a;
            }
            List<String> problems = ProviderAdapter.forType(s.getType()).validate(s);
            return problems.isEmpty() ? null : String.join("; ", problems);
        } catch (LinkageError e) {
            return "the provider plugin does not match this version: " + e; // the page still shows every source
        }
    }

    public String providerName(DiscoverySource s) {
        return ProviderRegistry.displayName(s.getType());
    }

    /**
     * Badge for a source: {label, modifier} where modifier is ok, warning, error or neutral.
     *
     * @param availability {@link #availability} of {@code s}, which the page already computed
     * @param r the source's last full scan, already looked up
     */
    public String[] health(DiscoverySource s, String availability, ScanRecord r) {
        if (availability != null) {
            return new String[] {"Unavailable", "error"};
        }
        if (!s.isEnabled() || !getConfig().isEnabled()) {
            return new String[] {"Disabled", "neutral"};
        }
        if (running(s.getName())) {
            return new String[] {"Scanning…", "neutral"};
        }
        if (r == null) {
            return new String[] {"Never scanned", "neutral"};
        }
        // null: a record saved by a version whose scan could end without an outcome
        String outcome = r.outcome == null ? "FAILURE" : r.outcome;
        String label = outcome.charAt(0) + outcome.substring(1).toLowerCase(java.util.Locale.ROOT);
        return switch (outcome) {
            case "SUCCESS" -> new String[] {label, "ok"};
            case "PARTIAL" -> new String[] {label, "warning"};
            default -> new String[] {label, "error"};
        };
    }

    /** Every source's latest records from one pass over the history, for one page render. */
    public Map<String, ScanHistory.Latest> latest() {
        return ScanHistory.latest();
    }

    public ScanHistory.Latest latestOf(Map<String, ScanHistory.Latest> latest, String source) {
        return latest.getOrDefault(source, ScanHistory.Latest.NONE);
    }

    public Calendar next(DiscoverySource s) {
        return ScanScheduler.next(s);
    }

    public boolean running(String source) {
        return ScanService.isRunning(source);
    }

    /** The current preview of {@code source}, or null; the page reads lines and count from this one record. */
    public Preview previewRecord(String source) {
        return current(source);
    }

    private static synchronized Preview current(String source) {
        advance(); // the version is read under the lock: a delayed caller cannot act on an older one
        return PREVIEWS.get(source);
    }

    /** Stores a preview only if no configuration was saved since it started. */
    private static synchronized void publish(String source, long started, Preview p) {
        advance();
        if (started == previewGeneration) {
            PREVIEWS.put(source, p);
        }
    }

    /** Once the configuration moved on, every preview is outdated: dropped at once, removed sources included. */
    private static void advance() {
        long generation = RepositoryJobDiscoveryConfiguration.get().getGeneration();
        if (generation > previewGeneration) { // only forward: the version never decreases
            PREVIEWS.clear();
            previewGeneration = generation;
        }
    }

    /** Managed-job rows one page renders; the name filter reaches the others. */
    public static final int JOBS_SHOWN = 500;

    public int getJobsShown() {
        return JOBS_SHOWN;
    }

    /** The page's {@code q} parameter: only jobs whose full name contains it (any case) are listed. */
    public String getJobFilter() {
        org.kohsuke.stapler.StaplerRequest2 req = org.kohsuke.stapler.Stapler.getCurrentRequest2();
        String q = req == null ? null : req.getParameter("q");
        return q == null ? "" : q.trim();
    }

    public List<WorkflowJob> getManagedJobs() {
        String filter = getJobFilter().toLowerCase(java.util.Locale.ROOT);
        List<WorkflowJob> out = new ArrayList<>();
        for (WorkflowJob j : Jenkins.get().allItems(WorkflowJob.class)) {
            if (j.getFullName().toLowerCase(java.util.Locale.ROOT).contains(filter)
                    && ManagedJobProperty.owned(j) != null) { // as the planner and the build button see it
                out.add(j);
            }
        }
        // the job named exactly so first: never beyond the rows shown, behind the jobs whose name contains its own
        out.sort(java.util.Comparator.comparing(
                        (WorkflowJob j) -> !j.getFullName().equalsIgnoreCase(filter))
                .thenComparing(Item::getFullName));
        return out;
    }

    /** The first {@link #JOBS_SHOWN} of them: thousands of rows, each with its forms, make the page slow. */
    public List<WorkflowJob> shown(List<WorkflowJob> jobs) {
        return jobs.subList(0, Math.min(jobs.size(), JOBS_SHOWN));
    }

    public ManagedJobProperty prop(WorkflowJob j) {
        return ManagedJobProperty.owned(j);
    }

    public String shortRev(String rev) {
        return rev == null ? "" : rev.length() > 12 ? rev.substring(0, 12) : rev;
    }

    @RequirePOST
    public HttpResponse doScan(
            @QueryParameter String source, @QueryParameter String repository, @QueryParameter boolean dryRun) {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        // absent: the whole source; present but blank (an empty "Scan repository" box) is not a whole-source scan
        if (repository != null && repository.isBlank()) {
            return HttpResponses.errorWithoutStack(400, "enter the repository to scan");
        }
        String repo = repository == null ? null : repository.trim();
        long requestedAt = getConfig().getGeneration(); // one version for the whole request, read before the list
        List<String> names = source == null || source.isBlank()
                ? getSources().stream().map(DiscoverySource::getName).toList()
                : List.of(source);
        List<String> busy = new ArrayList<>();
        for (String n : names) {
            if (getConfig().getSource(n) == null) {
                return HttpResponses.errorWithoutStack(404, "unknown source");
            }
            AUDIT.info(() -> Jenkins.getAuthentication2().getName() + " requested " + (dryRun ? "dry-run" : "scan")
                    + " of " + n + (repo == null ? "" : "/" + ScanService.redact(repo)));
            boolean submitted = ScanScheduler.submit(
                    n,
                    repo,
                    dryRun,
                    (dryRun ? "dry-run" : "manual") + " by "
                            + Jenkins.getAuthentication2().getName(),
                    requestedAt);
            if (!submitted) {
                busy.add(n);
            }
        }
        if (!busy.isEmpty()) {
            // say so now: the request was not queued, nothing will be applied for these sources
            return HttpResponses.errorWithoutStack(
                    409,
                    "Not started: a scan or dry run is already in progress for " + String.join(", ", busy)
                            + ". Try again when it has finished.");
        }
        return HttpResponses.redirectToDot();
    }

    @RequirePOST
    public HttpResponse doPreview(@QueryParameter String source) throws InterruptedException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        long generation = getConfig().getGeneration(); // before reading the source: a save meanwhile outdates it
        DiscoverySource s = getConfig().getSource(source);
        ProviderAdapter adapter = s == null ? null : ProviderAdapter.forType(s.getType());
        if (adapter == null) {
            return HttpResponses.errorWithoutStack(400, "source unknown or provider unavailable");
        }
        List<String> lines = new ArrayList<>();
        int count = 0;
        // the same provider checks as a scan: a selection the scan would refuse is not shown as selected
        List<String> invalid = adapter.validate(s);
        if (!invalid.isEmpty()) {
            lines.add("(invalid) " + ScanService.redact(capped(invalid)));
            publish(source, generation, new Preview(generation, 0, lines));
            return HttpResponses.redirectToDot();
        }
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(hudson.security.ACL.SYSTEM2)) {
            RepositoryMatcher m = RepositoryMatcher.of(s.getRepositories(), adapter.caseSensitive());
            // same bounded listing as a scan: a stalled server cannot hold this request, nor stack listings
            List<String> problems = new ArrayList<>();
            Enumeration en = ScanService.list(
                    getConfig().effective(s),
                    adapter,
                    m,
                    new hudson.util.StreamTaskListener(OutputStream.nullOutputStream(), StandardCharsets.UTF_8),
                    problems::add);
            if (en == null) {
                lines.add("(incomplete) " + capped(problems));
            } else {
                // the count is complete; only so many names are kept for the page, refreshed during scans
                count = en.repositories().size();
                en.repositories().keySet().stream().limit(PREVIEW_NAMES).forEach(lines::add);
                if (!en.complete()) {
                    lines.add("(incomplete) " + capped(en.errors()));
                } else if (!en.errors().isEmpty()) {
                    // e.g. a selected name the provider did not return: shown before the first scan reports it
                    lines.add("(warning) " + capped(en.errors()));
                }
            }
        } catch (ScanService.ListingBusyException e) {
            lines.add("(busy) " + e.getMessage() + "; try again in a moment");
        } catch (IllegalArgumentException e) {
            lines.add("(invalid) " + ScanService.redact(e.getMessage()));
        }
        lines.replaceAll(ScanService::redact); // provider error text may carry URL credentials
        publish(source, generation, new Preview(generation, count, lines));
        return HttpResponses.redirectToDot();
    }

    /** Explicit post-sync build requested by an operator; requires Build permission on the job. */
    @RequirePOST
    public HttpResponse doPostSync(
            @QueryParameter String item,
            @QueryParameter boolean retry,
            @QueryParameter String intent,
            @QueryParameter String attempt)
            throws IOException, InterruptedException {
        if (!(Jenkins.get().getItemByFullName(item) instanceof WorkflowJob job)) {
            return HttpResponses.errorWithoutStack(404, "unknown job");
        }
        job.checkPermission(Item.BUILD);
        // sealed only: an edited config.xml must not choose the remote and credentials fetched as SYSTEM below
        ManagedJobProperty p = ManagedJobProperty.ownedAt(job);
        if (p == null || job.isDisabled()) {
            return HttpResponses.errorWithoutStack(400, "job is not managed or is disabled");
        }
        String user = Jenkins.getAuthentication2().getName();
        PostSyncState st = p.postSync;
        // a retry names the attempt the operator saw; the scheduler re-checks it under its lock
        String seen = attempt == null || attempt.isEmpty() ? null : attempt;
        if (retry
                && (st == null
                        || intent == null
                        || !intent.equals(st.intentId)
                        || !java.util.Objects.equals(seen, st.requestId)
                        || !st.retryable())) {
            return HttpResponses.errorWithoutStack(
                    409, "that attempt is no longer the latest failure: reload the page");
        }
        if (retry && !PostSyncService.inputs(job, p).equals(st.inputs)) {
            return HttpResponses.errorWithoutStack(
                    409, "the job's inputs changed since that build: use Post-sync build to run a new one");
        }
        // the build loads the branch as it is now, from the job's checkout remote: read its head there (a scan, which
        // reads the discovery remote, may not have seen it). A new
        // build records it, so that its own retry is checked against the commit it ran; unread, it gets no retry
        String remote = p.remote;
        String credentialsId = p.credentialsId;
        String branch = p.branch;
        // the live checkout: what runs, even after a kept edit (the recorded one is only read for the branch head,
        // and checkoutHead refuses it over plain http:// itself)
        String unsafe = io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job);
        if (unsafe != null) {
            // e.g. a job saved before such checkouts were refused: its build would send the password in clear
            return HttpResponses.errorWithoutStack(409, unsafe);
        }
        // the live checkout is the one sealed (a REPORT/IGNORE edit may differ): only then is the branch read and
        // recorded as what the build runs
        boolean sealedLive = liveIsSealed(job, p);
        if (retry && !sealedLive) {
            return HttpResponses.errorWithoutStack(
                    409, "the job's live checkout differs from the recorded one: use Post-sync build to run a new one");
        }
        String head = null;
        if (sealedLive) {
            try {
                head = io.jenkins.plugins.rjd.scan.ScanService.checkoutHead(
                        job, p.source, remote, credentialsId, branch, HEAD_SLOT_WAIT_MILLIS);
            } catch (io.jenkins.plugins.rjd.scan.ScanService.HeadBusyException e) {
                return HttpResponses.errorWithoutStack(503, e.getMessage() + ": try again in a moment");
            }
        }
        // lost before its first submission: no build ran, so there is no commit to match; it runs the head now
        boolean neverRan = retry && st.attempts == 0 && st.requestId == null;
        if (retry && !neverRan) {
            if (st.revision == null) {
                return HttpResponses.errorWithoutStack(
                        409, "the commit that build ran is unknown: use Post-sync build to run a new one");
            }
            if (head == null) {
                return HttpResponses.errorWithoutStack(
                        409, "the branch could not be read to confirm the retry would run the same code: try again");
            }
            if (PostSyncService.branchMoved(st, head)) {
                return HttpResponses.errorWithoutStack(409, PostSyncService.BRANCH_MOVED);
            }
        }
        String requestIntent = retry ? intent : Hashing.sha256("manual|" + item + "|" + System.nanoTime());
        // an operator's retry is an operator's build: turning post-sync off must not cancel it
        List<String> reasons = new ArrayList<>(retry && st.reasons != null ? st.reasons : List.of());
        if (!reasons.contains("manual")) {
            reasons.add("manual");
        }
        AUDIT.info(() -> user + " requested " + (retry ? "retry of" : "manual") + " post-sync for " + item);
        PostSyncState scheduled;
        // under the lock scans hold while they update the job: the head read above describes the checkout submitted
        synchronized (p) {
            // deleted and recreated at the path during the read: the old object would save over the new job
            if (Jenkins.get().getItemByFullName(item) != job
                    || ManagedJobProperty.ownedAt(job) != p
                    || !java.util.Objects.equals(remote, p.remote)
                    || !java.util.Objects.equals(credentialsId, p.credentialsId)
                    || !java.util.Objects.equals(branch, p.branch)) {
                return HttpResponses.errorWithoutStack(
                        409, "the job's checkout changed while its branch was read: try again");
            }
            if (sealedLive != liveIsSealed(job, p)) {
                return HttpResponses.errorWithoutStack(
                        409, "the job's checkout changed while its branch was read: try again");
            }
            scheduled = PostSyncService.schedule(
                    job,
                    p,
                    new PostSyncService.Request(
                            p.source,
                            p.repository,
                            sealedLive ? branch : null, // an edited checkout: what it runs is not recorded
                            retry && !neverRan ? st.revision : head,
                            reasons,
                            requestIntent,
                            p.postSyncParameters == null ? Map.of() : p.postSyncParameters,
                            p.postSyncQuietPeriod,
                            null, // operator-requested: no automatic approval to enforce
                            retry, // two concurrent retries cannot both run
                            retry ? seen : null));
        }
        if (retry && scheduled == null) {
            PostSyncState now = p.postSync;
            return HttpResponses.errorWithoutStack(
                    409,
                    now != null && now.status == PostSyncState.Status.INPUTS_CHANGED
                            ? now.message
                            : "that attempt is no longer the latest failure: reload the page");
        }
        // nothing was queued: say so, as the scan does, rather than redirect as if it started
        if (scheduled != null
                && (scheduled.status == PostSyncState.Status.BIND_ERROR
                        || scheduled.status == PostSyncState.Status.REFUSED)) {
            return HttpResponses.errorWithoutStack(409, "no build queued: " + scheduled.message);
        }
        return HttpResponses.redirectToDot();
    }

    private static boolean liveIsSealed(WorkflowJob job, ManagedJobProperty p) {
        return io.jenkins.plugins.rjd.plan.Applier.liveMismatch(job, p) == null;
    }

    /** "true" or "false": polled by the page while a scan runs, instead of re-rendering the whole inventory. */
    // lgtm[jenkins/csrf] read-only poll: changes nothing, administrators only
    public HttpResponse doRunning() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        return HttpResponses.text(String.valueOf(isAnyRunning()));
    }

    /** True while any source has a scan or dry run queued or running: the page then refreshes itself. */
    public boolean isAnyRunning() {
        return getSources().stream().anyMatch(s -> running(s.getName()));
    }
}
