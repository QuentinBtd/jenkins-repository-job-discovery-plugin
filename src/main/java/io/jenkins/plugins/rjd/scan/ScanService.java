package io.jenkins.plugins.rjd.scan;

import hudson.model.TaskListener;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.util.StreamTaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.EffectiveSource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.PlanAction;
import io.jenkins.plugins.rjd.plan.Planner;
import io.jenkins.plugins.rjd.resolve.RepositoryResult;
import io.jenkins.plugins.rjd.resolve.Resolver;
import io.jenkins.plugins.rjd.scm.Enumeration;
import io.jenkins.plugins.rjd.scm.ProviderAdapter;
import io.jenkins.plugins.rjd.scm.ProviderRegistry;
import io.jenkins.plugins.rjd.scm.ScmBranchReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.scm.api.SCMSource;

/**
 * discovery -> validation -> plan -> apply -> post-sync for one source. At most one scan per source runs at a
 * time (manual and scheduled alike); repositories are read in parallel with a per-repository timeout.
 */
public final class ScanService {
    private static final Logger LOGGER = Logger.getLogger(ScanService.class.getName());
    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();

    private ScanService() {}

    /** Scans requested from the UI or cron that have not started yet. */
    private static final java.util.Set<String> QUEUED = ConcurrentHashMap.newKeySet();

    /**
     * Per source name: repository reads whose threads are still running, including ones past their timeout.
     * Counted by name, so a reader outliving its scan counts against the next scan of that source; idle names drop out.
     */
    private static final Map<String, Integer> IN_FLIGHT_READS = new ConcurrentHashMap<>();

    static final int MAX_GLOBAL_READS = 64;

    /**
     * Controller-wide repository reads: a permit is taken before a read starts and given back only when its
     * thread leaves the read, past its timeout included.
     */
    static final java.util.concurrent.Semaphore READS = new java.util.concurrent.Semaphore(MAX_GLOBAL_READS);

    static final int MAX_LISTINGS = 8;

    /** Sources whose repository listing still holds a thread; the flag says its caller gave up on it (overdue). */
    private static final Map<String, java.util.concurrent.atomic.AtomicBoolean> LISTING = new ConcurrentHashMap<>();

    /** Another listing of the source is in progress, within its deadline: this one is simply not started. */
    public static final class ListingBusyException extends RuntimeException {
        ListingBusyException(String source) {
            super("a repository listing of " + source + " is already in progress");
        }
    }

    /** At most {@link #MAX_LISTINGS} listing threads, stuck ones included; beyond, a listing is refused. */
    private static final java.util.concurrent.ExecutorService LISTINGS = new java.util.concurrent.ThreadPoolExecutor(
            0,
            MAX_LISTINGS,
            60,
            java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<>(),
            new hudson.util.NamingThreadFactory(
                    new hudson.util.DaemonThreadFactory(), "RepositoryJobDiscovery listing"));

    static final int MAX_HEAD_READS = 2;

    /**
     * Branch-head reads for post-sync: their own threads, so reads stuck on a hung remote never take the listing
     * threads every scan needs. A slot is held until the reading thread really ends, past its timeout included.
     */
    private static final java.util.concurrent.Semaphore HEAD_SLOTS = new java.util.concurrent.Semaphore(MAX_HEAD_READS);

    private static final java.util.concurrent.ExecutorService HEADS =
            java.util.concurrent.Executors.newCachedThreadPool(new hudson.util.NamingThreadFactory(
                    new hudson.util.DaemonThreadFactory(), "RepositoryJobDiscovery branch head"));

    /** No branch-head read slot became free in time: nothing was read, the head is not known to be unreadable. */
    public static final class HeadBusyException extends Exception {
        HeadBusyException() {
            super("no capacity: " + MAX_HEAD_READS + " branch-head reads are already running");
        }
    }

    /** Reads of {@code source} still running (tests). */
    static int readsInFlight(String source) {
        return IN_FLIGHT_READS.getOrDefault(source, 0);
    }

    /** Whether {@code source} still has an entry (tests: an idle name must drop out, not stay at zero). */
    static boolean tracksReads(String source) {
        return IN_FLIGHT_READS.containsKey(source);
    }

    public static boolean isRunning(String source) {
        return RUNNING.contains(source) || QUEUED.contains(source);
    }

    /**
     * Reserves the source for a scan handed to a background thread, so the status page shows it at once.
     *
     * @return false when a scan or dry run of the source is already queued or running
     */
    public static synchronized boolean tryReserve(String source) {
        return !RUNNING.contains(source) && QUEUED.add(source);
    }

    /**
     * @param repository restrict the scan to one repository (manual repository scan), or null
     * @return the record, or null if a scan of this source is already running
     */
    public static ScanRecord scan(String sourceName, String repository, boolean dryRun, String trigger)
            throws InterruptedException {
        return scan(sourceName, repository, dryRun, trigger, -1);
    }

    /**
     * @param requestedAt configuration generation the request is pinned to: a queued scan never runs a
     *     configuration saved after it was requested, which nobody asked to scan (or apply). -1: not pinned, the
     *     configuration current when the scan starts is used (cron runs)
     */
    public static ScanRecord scan(
            String sourceName, String repository, boolean dryRun, String trigger, long requestedAt)
            throws InterruptedException {
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        long generation = cfg.getGeneration(); // read before the configuration it guards
        if (requestedAt >= 0 && requestedAt != generation) {
            // shown as the source's latest activity (never as its health), so a stale plan is not mistaken for it
            ScanRecord skipped = new ScanRecord();
            skipped.source = sourceName;
            skipped.scope = redact(repository); // a pasted clone URL may carry a token
            skipped.dryRun = dryRun;
            skipped.trigger = trigger;
            skipped.started = skipped.finished = System.currentTimeMillis();
            skipped.outcome = "SKIPPED";
            skipped.addError("not run: the configuration was saved after this was requested; request it again");
            ScanHistory.add(skipped);
            QUEUED.remove(sourceName);
            LOGGER.log(
                    Level.INFO,
                    "skipped the queued scan of {0}: the configuration changed after it was requested",
                    sourceName);
            return null;
        }
        DiscoverySource s = cfg.getSource(sourceName);
        if (s == null) {
            QUEUED.remove(sourceName);
            throw new IllegalArgumentException("unknown source " + sourceName);
        }
        boolean started = RUNNING.add(sourceName);
        QUEUED.remove(sourceName);
        if (!started) {
            return null;
        }
        ScanRecord rec = new ScanRecord();
        rec.source = sourceName;
        rec.scope = redact(repository); // null: the whole source (a pasted clone URL may carry a token)
        rec.dryRun = dryRun;
        rec.trigger = trigger;
        rec.started = System.currentTimeMillis();
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            run(cfg.effective(s), repository, dryRun, rec, generation);
        } catch (InterruptedException e) {
            rec.outcome = "ABORTED";
            throw e;
        } catch (RuntimeException | LinkageError e) {
            // a LinkageError too (e.g. a NoSuchMethodError from a mismatched optional plugin): the worker pool would
            // swallow it unlogged. Any other Error (e.g. out of memory) is not handled here
            rec.outcome = "FAILURE";
            rec.addError("internal error: " + e);
            LOGGER.log(Level.WARNING, "scan of " + sourceName + " failed", redacted(e));
        } finally {
            if (rec.outcome == null) {
                rec.outcome = "FAILURE"; // an Error on its way out: a record without an outcome would break the page
            }
            rec.finished = System.currentTimeMillis();
            try {
                ScanHistory.add(rec); // still reserved: a later scan of this source cannot publish first
            } finally {
                RUNNING.remove(sourceName);
            }
        }
        return rec;
    }

    /** Plan only, for previews and tests. Same code path as a real scan with zero mutations. */
    public static ScanRecord dryRun(String sourceName, String repository) throws InterruptedException {
        return scan(sourceName, repository, true, "dry-run");
    }

    private static void run(EffectiveSource es, String only, boolean dryRun, ScanRecord rec, long generation)
            throws InterruptedException {
        DiscoverySource s = es.source();
        ProviderAdapter adapter = ProviderAdapter.forType(s.getType());
        if (!RepositoryJobDiscoveryConfiguration.get().isEnabled() || !s.isEnabled()) {
            rec.outcome = "DISABLED";
            return;
        }
        if (adapter == null) {
            rec.outcome = "FAILURE";
            rec.addError(ProviderRegistry.availability(s.getType()));
            return;
        }
        List<String> problems = adapter.validate(s);
        if (!problems.isEmpty()) {
            rec.outcome = "FAILURE";
            problems.forEach(rec::addError);
            return;
        }
        TaskListener listener = new StreamTaskListener(OutputStream.nullOutputStream(), StandardCharsets.UTF_8);
        RepositoryMatcher matcher = RepositoryMatcher.of(s.getRepositories(), adapter.caseSensitive());
        if (only != null && !matcher.matches(only)) {
            rec.outcome = "FAILURE";
            rec.addError(only + " is not selected by source " + s.getName());
            return;
        }
        // one approved repository is looked up directly, not by listing the whole server
        Enumeration en;
        try {
            en = list(es, adapter, only == null ? matcher : exactly(only, adapter), listener, rec::addError);
        } catch (ListingBusyException e) {
            rec.outcome = "SKIPPED"; // shown as activity, never counted for the source's health
            rec.addError("not run: " + e.getMessage() + " (e.g. a filter preview); request it again");
            LOGGER.log(Level.INFO, "scan of {0} skipped: {1}", new Object[] {s.getName(), e.getMessage()});
            return;
        }
        if (en == null) {
            rec.outcome = "FAILURE";
            return;
        }
        en.errors().forEach(rec::addError);
        rec.enumerationComplete = en.complete();
        Map<String, SCMSource> repos = new java.util.TreeMap<>(en.repositories());
        if (only != null) {
            repos.keySet().retainAll(Set.of(matcher.normalize(only)));
            // seen but filtered out (e.g. archived): planned like in a full scan, so its jobs follow the orphan policy
            // only a complete listing confirms it: a partial one may hold an answer a later page would replace
            boolean excluded = en.confirmedExclusions().contains(matcher.normalize(only));
            if (repos.isEmpty() && !excluded) {
                // never report a repository as checked when it was not read
                rec.outcome = "FAILURE";
                if (!en.complete()) {
                    // when complete, the listing already reported it as selected but not found
                    rec.addError("repository " + only + " could not be found: the repository listing was incomplete");
                }
                return;
            }
        }
        rec.repositories = repos.size();

        List<RepositoryResult> results = resolveAll(es, adapter, repos, listener, rec);
        for (RepositoryResult r : results) {
            r.errors.forEach(e -> rec.addError(r.repository + ": " + e));
            r.warnings.forEach(w -> rec.addWarning(r.repository + ": " + w));
        }
        // a targeted scan only reaches here with its repository read, or seen and filtered out (then absent)
        Set<String> enumerated = en.complete() ? repos.keySet() : null;
        Set<String> scope = only == null ? null : Set.of(matcher.normalize(only));
        String name = s.getName();
        java.util.function.BooleanSupplier stillCurrent = () -> {
            // the plan used this generation's policy: stop if it changed or the source was disabled
            RepositoryJobDiscoveryConfiguration c = RepositoryJobDiscoveryConfiguration.get();
            DiscoverySource now = c.getSource(name);
            return c.getGeneration() == generation && c.isEnabled() && now != null && now.isEnabled();
        };
        if (!dryRun) {
            Applier.recover(name, scope, stillCurrent).forEach(rec::addError);
        }
        Plan plan = new Planner(
                        es,
                        results,
                        enumerated,
                        scope,
                        repo -> adapter.listingIsAuthoritative()
                                || !matcher.matches(repo)
                                // seen but filtered out (a complete listing's, or a direct lookup's), or e.g. the
                                // previous group of a GitLab source, is out of scope, not a lost access
                                || en.excluded().contains(repo)
                                || !adapter.inScope(s, repo))
                // a dry run plans from the same recovered state, computed without saving: both show the same builds
                // confirmed exclusions act even when another repository failed (a direct lookup's answer is final)
                .excluding(en.confirmedExclusions())
                .simulatingRecovery(dryRun)
                .plan();
        if (dryRun && !stillCurrent.getAsBoolean()) {
            // planned with settings that are no longer the configuration: never shown as what a scan would do
            rec.outcome = "STALE";
            rec.addError("the configuration changed during this dry run: its plan is outdated; run it again");
            return;
        }
        // destructive actions first: when the list is cut, the jobs that would be deleted or disabled stay named
        List<PlanAction> shown = new ArrayList<>(plan.actions);
        shown.sort(java.util.Comparator.comparing(
                a -> a.type() == PlanAction.Type.DELETE_ORPHAN || a.type() == PlanAction.Type.DISABLE_ORPHAN ? 0 : 1));
        for (PlanAction a : shown) {
            rec.counts.merge(a.type().name(), 1L, Long::sum);
            // repository-level failures are already listed under errors
            if (a.type() != PlanAction.Type.NOOP && !"(repository)".equals(a.item())) {
                rec.addAction(a.toString());
            }
        }
        if (!dryRun) {
            new Applier(name).apply(plan, stillCurrent).forEach(rec::addError);
            if (!stillCurrent.getAsBoolean()) {
                // read with settings that are no longer the configuration: never the source's health
                rec.outcome = "STALE";
                rec.addError("the configuration changed during this scan: scan again");
                return;
            }
        }
        // conflicts and planner errors mean something requested could not be provisioned
        boolean planClean = plan.actions.stream()
                .noneMatch(a -> a.type() == PlanAction.Type.ERROR || a.type() == PlanAction.Type.CONFLICT);
        boolean clean = rec.errors.isEmpty() && en.complete() && planClean;
        rec.outcome = clean ? "SUCCESS" : "PARTIAL";
        if (plan.hasChanges() || !clean) {
            LOGGER.log(Level.INFO, "{0} scan of {1}: {2} {3}", new Object[] {
                dryRun ? "dry-run" : "", s.getName(), rec.outcome, rec.counts
            });
        }
    }

    /**
     * The listing, bounded in time so that a stalled SCM server cannot hold a source worker forever. A listing
     * that ignores cancellation keeps its source from starting another one until its thread ends.
     *
     * @return null when it did not finish (the reason is recorded)
     */
    /**
     * Reports each selected exact name a complete listing did not return (scans and previews alike). Errors only:
     * whether all pages were read is unchanged, and the planner decides per repository what absence means.
     */
    static Enumeration withMissingTargets(Enumeration en, RepositoryMatcher m) {
        if (en == null || !en.complete() || m.targets() == null) {
            return en;
        }
        List<String> errors = new ArrayList<>(en.errors());
        for (String t : m.targets()) { // already sorted
            if (m.matches(t)
                    && !en.repositories().containsKey(t)
                    && !en.excluded().contains(t)) {
                errors.add(
                        t + ": selected but not found in the source, or not readable with its discovery credentials");
            }
        }
        return new Enumeration(en.repositories(), true, errors, en.excluded());
    }

    public static Enumeration list(
            EffectiveSource es,
            ProviderAdapter adapter,
            RepositoryMatcher m,
            TaskListener listener,
            java.util.function.Consumer<String> error)
            throws InterruptedException {
        String name = es.name();
        java.util.concurrent.atomic.AtomicBoolean overdue = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicBoolean other = LISTING.putIfAbsent(name, overdue);
        if (other != null) {
            if (!other.get()) {
                throw new ListingBusyException(name); // healthy overlap (e.g. a preview): not a failure
            }
            error.accept("the previous repository listing of this source is still running past its timeout");
            return null;
        }
        // whoever flips it first owns releasing the mark: the worker once it starts, the caller if it never will
        java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        // shortcut: a whole-server listing gets 10 x the per-repository timeout; make it its own setting if needed
        long timeout = es.scan().getTimeoutSeconds() * 10L;
        java.util.concurrent.Future<Enumeration> f;
        try {
            f = LISTINGS.submit(() -> {
                if (!claimed.compareAndSet(false, true)) {
                    return null; // given up before it started; the caller released the mark
                }
                try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                    return adapter.enumerate(es.source(), m, listener);
                } finally {
                    LISTING.remove(name, overdue);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            LISTING.remove(name, overdue);
            error.accept("no listing capacity: " + MAX_LISTINGS + " repository listings are already running");
            return null;
        }
        try {
            return withMissingTargets(f.get(timeout, java.util.concurrent.TimeUnit.SECONDS), m);
        } catch (java.util.concurrent.TimeoutException e) {
            overdue.set(true);
            giveUp(f, claimed, name, overdue);
            error.accept("repository listing timed out after " + timeout + "s");
            return null;
        } catch (InterruptedException e) {
            overdue.set(true);
            giveUp(f, claimed, name, overdue);
            throw e;
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof InterruptedException ie) {
                throw ie;
            }
            throw e.getCause() instanceof RuntimeException r ? r : new IllegalStateException(e.getCause());
        }
    }

    private static void giveUp(
            java.util.concurrent.Future<?> f,
            java.util.concurrent.atomic.AtomicBoolean claimed,
            String name,
            java.util.concurrent.atomic.AtomicBoolean mark) {
        f.cancel(true);
        if (claimed.compareAndSet(false, true)) {
            LISTING.remove(name, mark); // it never started, so nothing else will
        }
    }

    private static List<RepositoryResult> resolveAll(
            EffectiveSource es,
            ProviderAdapter adapter,
            Map<String, SCMSource> repos,
            TaskListener listener,
            ScanRecord rec)
            throws InterruptedException {
        if (repos.isEmpty()) {
            return new ArrayList<>(); // nothing to read: never wait for read capacity
        }
        long timeout = es.scan().getTimeoutSeconds();
        String name = es.name();
        Map<String, java.util.concurrent.Callable<RepositoryResult>> tasks = new java.util.TreeMap<>();
        repos.forEach((repo, src) -> tasks.put(repo, () -> {
            if (src instanceof jenkins.plugins.git.AbstractGitSCMSource git
                    && git.getCredentialsId() != null
                    && !io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords(git.getRemote())) {
                return failed(
                        es,
                        repo,
                        "manifest reads would send the discovery credentials over plain http:// to "
                                + redact(git.getRemote()) + ": use https:// or SSH");
            }
            IN_FLIGHT_READS.merge(name, 1, Integer::sum);
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2);
                    ScmBranchReader reader = new ScmBranchReader(src, adapter, listener)) {
                String remote = adapter.checkoutRemote(es.source(), repo, src);
                RepositoryResult r = new Resolver(es, repo, remote, reader).resolve();
                r.discoveryRemote =
                        src instanceof jenkins.plugins.git.AbstractGitSCMSource git ? git.getRemote() : null;
                return r;
            } finally {
                IN_FLIGHT_READS.computeIfPresent(name, (k, n) -> n == 1 ? null : n - 1);
            }
        }));
        List<RepositoryResult> out = new ArrayList<>();
        int stuck = readsInFlight(name);
        int available = es.scan().getParallelism() - stuck;
        if (available <= 0) {
            // reads from earlier scans ignored their deadline and still hold threads: do not add more
            tasks.keySet()
                    .forEach(repo -> out.add(failed(
                            es, repo, stuck + " reads from earlier scans are still running past their timeout")));
            return out;
        }
        // each read takes a controller-wide slot before its own timeout starts, and gives it back when it ends;
        // the whole batch waits at most one timeout for slots
        Map<String, Deadlines.Outcome<RepositoryResult>> outcomes = Deadlines.run(
                tasks, available, timeout * 1000, "RepositoryJobDiscovery-" + name, READS, timeout * 1000);
        String noCapacity = "no read capacity: " + MAX_GLOBAL_READS + " repository reads are already running on this"
                + " controller (some may be stuck past their timeout); try again later";
        outcomes.forEach((repo, o) -> {
            if (o.timedOut()) {
                out.add(failed(es, repo, "timed out after " + timeout + "s"));
            } else if (o.error() instanceof Deadlines.NoCapacity) {
                out.add(failed(es, repo, noCapacity));
            } else if (o.error() != null) {
                String msg = explain(o.error());
                if (msg.startsWith("authentication refused")) {
                    msg += "; " + credentialHint(repos.get(repo));
                }
                out.add(failed(es, repo, msg));
            } else {
                RepositoryResult r = o.value();
                // an auth failure the resolver caught itself gets the same credential diagnosis
                if (r.errors.stream().anyMatch(e -> e.contains("authentication refused"))) {
                    r.errors.add(credentialHint(repos.get(repo)));
                }
                out.add(r);
            }
        });
        return out;
    }

    /**
     * Repeats the git plugin's own credential lookup (global store, URL domain requirement) so an auth failure
     * says whether credentials were sent at all. Never includes secrets.
     */
    static String credentialHint(SCMSource src) {
        if (!(src instanceof jenkins.plugins.git.AbstractGitSCMSource git)) {
            return "credentials could not be inspected";
        }
        String id = git.getCredentialsId();
        if (id == null) {
            return "no discovery credentials are configured, so Git connected anonymously";
        }
        var c = com.cloudbees.plugins.credentials.CredentialsProvider.findCredentialByIdInItem(
                id,
                com.cloudbees.plugins.credentials.common.StandardUsernameCredentials.class,
                null,
                ACL.SYSTEM2,
                com.cloudbees.plugins.credentials.domains.URIRequirementBuilder.fromUri(git.getRemote())
                        .build());
        if (c == null) {
            return "credentials '" + id + "' were NOT found for " + redact(git.getRemote())
                    + " (they must be in the global store, and any credentials domain must match this host),"
                    + " so Git connected without them";
        }
        if (!org.jenkinsci.plugins.gitclient.GitClient.CREDENTIALS_MATCHER.matches(c)) {
            return "credentials '" + id + "' (" + c.getDescriptor().getDisplayName()
                    + ") are not usable by Git, so Git connected without them";
        }
        // a username marked secret is never copied into scan history
        String user = c.isUsernameSecret() ? "" : ", user '" + c.getUsername() + "'";
        return "credentials '" + id + "' (" + c.getDescriptor().getDisplayName() + user
                + ") were sent and rejected by the server: check that this password or token may read the"
                + " repository over Git on that host (Gerrit: the HTTP password, not the account password)";
    }

    /** Short, actionable text for a read failure; the full cause goes to the log. */
    public static String explain(Throwable t) {
        String msg = redact(String.valueOf(t.getMessage())); // before any extraction or truncation
        if (LOGGER.isLoggable(Level.FINE)) {
            LOGGER.log(Level.FINE, "repository read failed", redacted(t));
        }
        // a 401 only in context (a status), never as part of a host name such as git401.example.org
        if (msg.contains("Authentication failed")
                || msg.contains("Unauthorized")
                || java.util.regex.Pattern.compile(
                                "(?i)(HTTP/?[0-9.]*\\s+401|error:\\s*401|status(\\s+code)?:?\\s*401)\\b")
                        .matcher(msg)
                        .find()) {
            java.util.regex.Matcher m =
                    java.util.regex.Pattern.compile("for '([^']+)'").matcher(msg);
            return "authentication refused by the server" + (m.find() ? " for " + m.group(1) : "")
                    + ": check that the source's discovery credentials may read the repository over Git on that host"
                    + " (Gerrit: \"Username with password\" holding the HTTP password, not an SSH key)";
        }
        String first = msg.lines()
                .filter(l -> !l.isBlank())
                .findFirst()
                .orElse(t.getClass().getSimpleName());
        return "read failed: " + (first.length() > 300 ? first.substring(0, 300) + "…" : first);
    }

    private static final java.util.regex.Pattern USERINFO =
            java.util.regex.Pattern.compile("(?<![A-Za-z0-9+.-])([A-Za-z][A-Za-z0-9+.-]*+://)[^/@\\s?#]++@");

    /** A URL's query (where tokens travel, e.g. ?access_token=): dropped, also linear on repository text. */
    private static final java.util.regex.Pattern QUERY =
            java.util.regex.Pattern.compile("(?<![A-Za-z0-9+.-])([A-Za-z][A-Za-z0-9+.-]*+://[^\\s?#]*+)\\?[^\\s#]*+");

    /** Drops user info (user:token@) and query strings from every URL in a message that is shown or saved. */
    public static String redact(String msg) {
        // a scheme starts at a token boundary and never backtracks: linear on long letter runs (repository text)
        return msg == null
                ? null
                : QUERY.matcher(USERINFO.matcher(msg).replaceAll("$1")).replaceAll("$1?…");
    }

    /** The same stack trace with URL credentials dropped from every message in the cause chain. */
    static Throwable redacted(Throwable t) {
        return redacted(t, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
    }

    /** Stops at a cause already seen (Java allows cycles) and after 20 levels. */
    private static Throwable redacted(Throwable t, java.util.Set<Throwable> seen) {
        if (t == null || seen.size() >= 20 || !seen.add(t)) {
            return null;
        }
        Throwable copy =
                new Exception(redact(t.getClass().getName() + ": " + t.getMessage()), redacted(t.getCause(), seen));
        copy.setStackTrace(t.getStackTrace());
        return copy;
    }

    private static RepositoryResult failed(EffectiveSource es, String repo, String msg) {
        RepositoryResult r = new RepositoryResult(es.name(), repo);
        r.status = RepositoryResult.Status.ERROR;
        r.errors.add(redact(msg));
        return r;
    }

    /**
     * The head commit of {@code branch} on the remote a job checks out from (which a checkout URL template can make
     * another one than discovery reads), read now: one remote call, bounded by the source's per-repository
     * timeout. Null when it cannot be read (unknown source, read failure, timeout, no free thread). Credentials are
     * looked up in {@code job}'s context, as its checkout does (folder credentials included, and shadowing global
     * ones of the same ID).
     */
    public static String checkoutHead(
            org.jenkinsci.plugins.workflow.job.WorkflowJob job,
            String source,
            String remote,
            String credentialsId,
            String branch,
            long slotWaitMillis)
            throws InterruptedException, HeadBusyException {
        DiscoverySource s = RepositoryJobDiscoveryConfiguration.get().getSource(source);
        if (s == null || remote == null || branch == null) {
            return null;
        }
        if (credentialsId != null && !DiscoverySource.secureForGitPasswords(remote)) {
            return null; // e.g. a job saved before plain-HTTP checkouts were refused: its password is never sent
        }
        long timeout =
                RepositoryJobDiscoveryConfiguration.get().effective(s).scan().getTimeoutSeconds();
        // resolved here, then the job re-checked: a move meanwhile would make the ID name another folder's secret
        com.cloudbees.plugins.credentials.common.StandardUsernameCredentials c;
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            c = checkoutCredentials(job, credentialsId, remote);
        }
        io.jenkins.plugins.rjd.ownership.ManagedJobProperty now =
                io.jenkins.plugins.rjd.ownership.ManagedJobProperty.ownedAt(job);
        if (now == null
                || !java.util.Objects.equals(now.remote, remote)
                || !java.util.Objects.equals(now.credentialsId, credentialsId)
                || !java.util.Objects.equals(now.branch, branch)) {
            return null;
        }
        if (!HEAD_SLOTS.tryAcquire(Math.max(0, slotWaitMillis), java.util.concurrent.TimeUnit.MILLISECONDS)) {
            throw new HeadBusyException();
        }
        // whoever flips it first gives the slot back: the worker once it starts, the caller if it never will
        java.util.concurrent.atomic.AtomicBoolean claimed = new java.util.concurrent.atomic.AtomicBoolean();
        TaskListener listener = new StreamTaskListener(OutputStream.nullOutputStream(), StandardCharsets.UTF_8);
        java.util.concurrent.Future<String> f;
        try {
            f = HEADS.submit(() -> {
                if (!claimed.compareAndSet(false, true)) {
                    return null; // given up before it started; the caller gave the slot back
                }
                try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                    org.jenkinsci.plugins.gitclient.GitClient git = org.jenkinsci.plugins.gitclient.Git.with(
                                    listener, new hudson.EnvVars())
                            .using("jgit")
                            .getClient();
                    if (c != null) {
                        git.addDefaultCredentials(c);
                    }
                    // exact key: getHeadRev(url, branch) treats the branch as a pattern ("release+1" would miss)
                    org.eclipse.jgit.lib.ObjectId rev = git.getHeadRev(remote).get("refs/heads/" + branch);
                    return rev == null ? null : rev.name();
                } finally {
                    HEAD_SLOTS.release(); // when the thread really leaves the read
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            HEAD_SLOTS.release();
            return null;
        }
        try {
            return f.get(timeout, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            giveUpHead(f, claimed);
            return null;
        } catch (InterruptedException e) {
            giveUpHead(f, claimed);
            throw e;
        }
    }

    private static void giveUpHead(
            java.util.concurrent.Future<?> f, java.util.concurrent.atomic.AtomicBoolean claimed) {
        f.cancel(true);
        if (claimed.compareAndSet(false, true)) {
            HEAD_SLOTS.release(); // it never started, so nothing else will
        }
    }

    /** Git credentials {@code id} as {@code job}'s checkout finds them (its folders first, then global), or null. */
    public static com.cloudbees.plugins.credentials.common.StandardUsernameCredentials checkoutCredentials(
            hudson.model.Item job, String id, String remote) {
        if (id == null) {
            return null;
        }
        return com.cloudbees.plugins.credentials.CredentialsMatchers.firstOrNull(
                com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItem(
                        com.cloudbees.plugins.credentials.common.StandardUsernameCredentials.class,
                        job,
                        ACL.SYSTEM2,
                        com.cloudbees.plugins.credentials.domains.URIRequirementBuilder.fromUri(remote)
                                .build()),
                com.cloudbees.plugins.credentials.CredentialsMatchers.allOf(
                        com.cloudbees.plugins.credentials.CredentialsMatchers.withId(id),
                        org.jenkinsci.plugins.gitclient.GitClient.CREDENTIALS_MATCHER));
    }

    /** A matcher selecting just {@code repository}; providers read the archived and fork filters from the source. */
    private static RepositoryMatcher exactly(String repository, ProviderAdapter adapter) {
        return RepositoryMatcher.of(
                new io.jenkins.plugins.rjd.config.RepositorySelection(
                        io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT, List.of(repository), List.of()),
                adapter.caseSensitive());
    }
}
