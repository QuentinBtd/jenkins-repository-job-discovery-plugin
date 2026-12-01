package io.jenkins.plugins.rjd.scan;

import hudson.Extension;
import hudson.model.AsyncPeriodicWork;
import hudson.model.TaskListener;
import hudson.scheduler.CronTabList;
import hudson.scheduler.Hash;
import hudson.util.DaemonThreadFactory;
import hudson.util.NamingThreadFactory;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Evaluates each source's cron once a minute against the current configuration. There are no per-source timers,
 * so configuration reloads cannot leave duplicate schedules; a source with a scan in flight is skipped.
 */
@Extension
public class ScanScheduler extends AsyncPeriodicWork {
    private static final Logger LOGGER = Logger.getLogger(ScanScheduler.class.getName());
    /** Turns periodic scans off (tests, or an emergency stop); manual and dry-run scans still work. */
    static volatile boolean disabled =
            jenkins.util.SystemProperties.getBoolean(ScanScheduler.class.getName() + ".disabled");

    /** Sources scanned at once controller-wide; each still reads up to its own parallelism. Others wait. */
    static final int SOURCE_WORKERS = 4;

    static final int MAX_CATCH_UP = 5;

    /** Last minute (epoch minutes) whose cron matches were evaluated; -1 before the first tick. */
    private volatile long lastMinute = -1;

    static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(
            SOURCE_WORKERS, new NamingThreadFactory(new DaemonThreadFactory(), "RepositoryJobDiscovery scan"));

    public ScanScheduler() {
        super("Repository Job Discovery scheduler");
    }

    @Override
    public long getRecurrencePeriod() {
        return MIN;
    }

    @Override
    protected void execute(TaskListener listener) {
        long minute = System.currentTimeMillis() / 60_000;
        // a tick run late past a minute boundary must not lose that minute's match (as Jenkins' own cron triggers);
        // after a long gap (startup, suspended controller) only the current minute counts: no burst of old matches.
        // Advanced before the enabled check: minutes spent disabled are never caught up
        long from = lastMinute < 0 || minute - lastMinute > MAX_CATCH_UP ? minute : lastMinute + 1;
        lastMinute = minute;
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        if (disabled || !cfg.isEnabled()) {
            return;
        }
        List<Calendar> minutes = new ArrayList<>();
        for (long m = from; m <= minute; m++) {
            Calendar c = new GregorianCalendar();
            c.setTimeInMillis(m * 60_000);
            minutes.add(c);
        }
        for (DiscoverySource s : cfg.getSources()) {
            if (!s.isEnabled() || ScanService.isRunning(s.getName())) {
                continue;
            }
            String cron = cfg.effective(s).scan().getCron();
            try {
                CronTabList tabs = CronTabList.create(cron, Hash.from(s.getName()));
                if (minutes.stream().anyMatch(tabs::check)) {
                    // -1: a cron run scans whatever configuration is current when it starts; a save while it waits
                    // for a worker must not drop it until the next cron match (scan start still refuses a
                    // disabled source, and the apply stops if the configuration changes mid-scan)
                    submit(s.getName(), null, false, "cron", -1);
                }
            } catch (Exception e) {
                LOGGER.log(Level.WARNING, "invalid cron for source " + s.getName(), e);
            }
        }
    }

    /** Next cron fire time for display, or null. */
    public static Calendar next(DiscoverySource s) {
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        if (disabled || !cfg.isEnabled() || !s.isEnabled()) {
            return null; // nothing will run: the page must not promise a scan
        }
        String cron;
        try {
            cron = cfg.effective(s).scan().getCron();
        } catch (RuntimeException e) {
            return null;
        }
        // CronTabList#next is restricted API: ask each line's CronTab, parsed the way CronTabList.create does
        Hash hash = Hash.from(s.getName());
        String tz = null;
        Calendar best = null;
        long from = System.currentTimeMillis() / 60_000 * 60_000 + 60_000; // the next whole minute
        int lineNumber = 0;
        for (String line : cron.split("\\r?\\n")) {
            lineNumber++;
            line = line.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (lineNumber == 1 && line.startsWith("TZ=")) {
                tz = CronTabList.getValidTimezone(line.substring(3));
                continue;
            }
            try {
                // in the entry's time zone, as the scheduler evaluates it (ceil works on the calendar's fields)
                Calendar c = Calendar.getInstance(
                        tz == null ? java.util.TimeZone.getDefault() : java.util.TimeZone.getTimeZone(tz));
                c.setTimeInMillis(from);
                c = new hudson.scheduler.CronTab(line, lineNumber, hash, tz).ceil(c);
                if (best == null || c.before(best)) {
                    best = c;
                }
            } catch (Exception e) {
                // invalid or impossible line: it never fires
            }
        }
        return best;
    }

    /**
     * @return false, without submitting anything, when the source already has a scan queued or running
     * @param requestedAt the configuration generation the request was made against, read before the source list:
     *     every source of one "Scan all" shares it, so none can run a configuration saved after it. -1 (cron
     *     ticks): the configuration current when the scan starts
     */
    public static boolean submit(String source, String repository, boolean dryRun, String trigger, long requestedAt) {
        if (!ScanService.tryReserve(source)) {
            return false;
        }
        EXECUTOR.submit(() -> {
            try {
                ScanService.scan(source, repository, dryRun, trigger, requestedAt);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "scan of " + source + " failed", e);
            }
        });
        return true;
    }
}
