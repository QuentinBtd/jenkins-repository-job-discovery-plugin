package io.jenkins.plugins.rjd.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import io.jenkins.plugins.rjd.config.ScanSettings;
import io.jenkins.plugins.rjd.scm.Enumeration;
import io.jenkins.plugins.rjd.scm.ProviderAdapter;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import jenkins.scm.api.SCMSource;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** A stalled listing is bounded, and a queued scan never runs a newer configuration. */
@WithJenkins
class ListingTimeoutTest {
    static final CountDownLatch RELEASE = new CountDownLatch(1);

    @Test
    void stalledListingTimesOutAndDoesNotPileUp(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("stalled", "stall");
        s.setConfigBranch("master");
        ScanSettings scan = new ScanSettings();
        scan.setTimeoutSeconds(1); // listing bound: 10s
        s.setScan(scan);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        try {
            ScanRecord first = ScanService.scan("stalled", null, false, "test");
            assertTrue(first.errors.stream().anyMatch(e -> e.contains("listing timed out")), first.errors.toString());
            // the stalled thread ignored cancellation: no second listing is stacked onto it
            ScanRecord second = ScanService.scan("stalled", null, false, "test");
            assertTrue(
                    second.errors.stream().anyMatch(e -> e.contains("still running past its timeout")),
                    second.errors.toString());
            assertTrue(!ScanService.isRunning("stalled"), "the source worker was released");
            // The preview uses the same bounded listing, so it does not stack another one
            var link = j.jenkins
                    .getExtensionList(hudson.model.ManagementLink.class)
                    .get(io.jenkins.plugins.rjd.ui.DiscoveryManagementLink.class);
            link.doPreview("stalled");
            List<String> lines = link.previewRecord("stalled").lines();
            assertTrue(lines.size() == 1 && lines.get(0).contains("still running past its timeout"), lines.toString());
        } finally {
            RELEASE.countDown();
        }
    }

    @Test
    void queuedScanSkipsAConfigurationSavedAfterTheRequest(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("team", "git");
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        cfg.setSources(List.of(s));
        long requestedAt = cfg.getGeneration();
        assertTrue(ScanService.tryReserve("team"));
        DiscoverySource replacement = new DiscoverySource("team", "git");
        replacement.setConfigBranch("other"); // same name, changed before the scan starts
        cfg.setSources(List.of(replacement));
        assertNull(ScanService.scan("team", null, false, "test", requestedAt), "not run with the replacement");
        assertTrue(!ScanService.isRunning("team"), "reservation released");
        // The skip is the latest activity, with its reason; the source's health is untouched
        assertEquals(
                "SKIPPED",
                ScanHistory.latest()
                        .getOrDefault("team", ScanHistory.Latest.NONE)
                        .getLast()
                        .outcome);
        assertTrue(ScanHistory.latest()
                .getOrDefault("team", ScanHistory.Latest.NONE)
                .getLast()
                .errors
                .get(0)
                .contains("not run"));
        assertNull(ScanHistory.latest()
                .getOrDefault("team", ScanHistory.Latest.NONE)
                .getFull());
        // A "Scan all" submission carries the version read before its source list
        assertTrue(ScanScheduler.submit("team", null, false, "test", requestedAt));
        for (int i = 0; i < 100 && ScanService.isRunning("team"); i++) {
            Thread.sleep(20);
        }
        assertEquals(
                "SKIPPED",
                ScanHistory.latest()
                        .getOrDefault("team", ScanHistory.Latest.NONE)
                        .getLast()
                        .outcome,
                "the queued request did not scan the replacement");
        assertNull(ScanHistory.latest()
                .getOrDefault("team", ScanHistory.Latest.NONE)
                .getFull());
    }

    /** A cron scan waiting for a worker still runs after a configuration save; it scans the current one. */
    @Test
    void queuedCronScanSurvivesAConfigurationSave(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("cron-team", "git");
        io.jenkins.plugins.rjd.config.ScanSettings every = new io.jenkins.plugins.rjd.config.ScanSettings();
        every.setCron("* * * * *");
        s.setScan(every);
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        cfg.setSources(List.of(s));
        java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
        try {
            for (int i = 0; i < ScanScheduler.SOURCE_WORKERS; i++) { // hold every worker: the cron scan must wait
                ScanScheduler.EXECUTOR.submit(() -> {
                    busy.await();
                    return null;
                });
            }
            ScanScheduler.disabled = false;
            try {
                ScanScheduler.all().get(ScanScheduler.class).execute(hudson.model.TaskListener.NULL);
            } finally {
                ScanScheduler.disabled = true;
            }
            assertTrue(ScanService.isRunning("cron-team"), "queued by the cron tick");
            cfg.setSources(List.of(s)); // a save while it waits
        } finally {
            busy.countDown(); // never leave the shared workers blocked for later tests
        }
        for (int i = 0; i < 100 && ScanService.isRunning("cron-team"); i++) {
            Thread.sleep(20);
        }
        assertTrue(
                !"SKIPPED"
                        .equals(ScanHistory.latest()
                                .getOrDefault("cron-team", ScanHistory.Latest.NONE)
                                .getLast()
                                .outcome),
                ScanHistory.latest()
                        .getOrDefault("cron-team", ScanHistory.Latest.NONE)
                        .getLast()
                        .errors
                        .toString());
    }

    /** Without read capacity, a repository says so instead of being reported as timed out. */
    @Test
    void noReadCapacityIsReportedAsSuch(JenkinsRule j) throws Exception {
        java.nio.file.Path dir = repo(j);
        DiscoverySource s = new DiscoverySource("cap", "git");
        s.setConfigBranch("master");
        s.setRemotes(List.of(
                new io.jenkins.plugins.rjd.config.GitRemote("a", dir.toUri().toString()),
                new io.jenkins.plugins.rjd.config.GitRemote("b", dir.toUri().toString()),
                new io.jenkins.plugins.rjd.config.GitRemote("c", dir.toUri().toString())));
        ScanSettings scan = new ScanSettings();
        scan.setTimeoutSeconds(1);
        s.setScan(scan);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        ScanService.READS.acquire(ScanService.MAX_GLOBAL_READS); // every controller-wide slot taken
        try {
            long start = System.nanoTime();
            ScanRecord r = ScanService.scan("cap", null, true, "test");
            long ms = (System.nanoTime() - start) / 1_000_000;
            // One bounded wait for the batch, not one per repository
            assertTrue(ms < 2500, ms + " ms");
            assertTrue(
                    r.errors.stream()
                                    .filter(e -> e.contains("no read capacity"))
                                    .count()
                            == 3,
                    r.errors.toString());
            assertTrue(r.errors.stream().noneMatch(e -> e.contains("timed out")), r.errors.toString());
        } finally {
            ScanService.READS.release(ScanService.MAX_GLOBAL_READS);
        }
    }

    /** Waiting for a slot does not eat the read's own timeout. */
    @Test
    void readTimerStartsOnceASlotIsFree(JenkinsRule j) throws Exception {
        java.nio.file.Path dir = repo(j);
        DiscoverySource s = new DiscoverySource("late", "git");
        s.setConfigBranch("master");
        s.setRemotes(List.of(
                new io.jenkins.plugins.rjd.config.GitRemote("app", dir.toUri().toString())));
        ScanSettings scan = new ScanSettings();
        scan.setTimeoutSeconds(5);
        s.setScan(scan);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        ScanService.READS.acquire(ScanService.MAX_GLOBAL_READS);
        ScanRecord[] r = new ScanRecord[1];
        Thread t = new Thread(() -> {
            try {
                r[0] = ScanService.scan("late", null, true, "test");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        Thread.sleep(4500); // most of the 5s read timeout spent waiting for a slot
        ScanService.READS.release(ScanService.MAX_GLOBAL_READS);
        t.join(30_000);
        assertTrue(r[0].errors.isEmpty(), "read in full once a slot freed up: " + r[0].errors);
        assertTrue(ScanService.READS.availablePermits() == ScanService.MAX_GLOBAL_READS, "every slot given back");
        assertTrue(!ScanService.tracksReads("late"), "an idle source name drops out");
    }

    /** A scan overlapping a healthy listing (e.g. a preview) is skipped, not a failure. */
    @Test
    void overlapWithAHealthyListingIsSkipped(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("held", "hold");
        s.setConfigBranch("master");
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        var link = j.jenkins
                .getExtensionList(hudson.model.ManagementLink.class)
                .get(io.jenkins.plugins.rjd.ui.DiscoveryManagementLink.class);
        Thread preview = new Thread(() -> {
            try {
                link.doPreview("held");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        preview.start();
        Hold.STARTED.await();
        try {
            ScanRecord r = ScanService.scan("held", null, false, "test");
            assertEquals("SKIPPED", r.outcome, r.errors.toString());
            assertNull(
                    ScanHistory.latest()
                            .getOrDefault("held", ScanHistory.Latest.NONE)
                            .getFull(),
                    "no false failure recorded");
            // But the skip is visible as the latest activity, with its reason
            assertTrue(
                    ScanHistory.latest()
                                            .getOrDefault("held", ScanHistory.Latest.NONE)
                                            .getLast()
                                    == r
                            && r.errors.get(0).contains("not run"),
                    r.errors.toString());
        } finally {
            Hold.RELEASE.countDown();
            preview.join(10_000);
        }
    }

    /** A dry run whose configuration changed while it ran is reported stale, not as a plan. */
    @Test
    void dryRunOverAConfigurationChangeIsStale(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("moving", "hold2");
        s.setConfigBranch("master");
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        cfg.setSources(List.of(s));
        ScanRecord[] r = new ScanRecord[1];
        Thread t = new Thread(() -> {
            try {
                r[0] = ScanService.scan("moving", null, true, "test");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        Hold2.STARTED.await();
        cfg.setMaxConcurrentPostSyncBuilds(cfg.getMaxConcurrentPostSyncBuilds() + 1); // any change meanwhile
        Hold2.RELEASE.countDown();
        t.join(10_000);
        assertEquals("STALE", r[0].outcome, r[0].errors.toString());
        assertTrue(r[0].actions.isEmpty(), "no plan presented");
    }

    @TestExtension("dryRunOverAConfigurationChangeIsStale")
    public static class Hold2 extends Stall {
        static final CountDownLatch STARTED = new CountDownLatch(1);
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @Override
        public String type() {
            return "hold2";
        }

        @Override
        public Enumeration enumerate(DiscoverySource source, RepositoryMatcher matcher, TaskListener listener) {
            STARTED.countDown();
            try {
                RELEASE.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Enumeration(java.util.Map.of(), true, List.of());
        }
    }

    /** A real scan whose configuration changed while it ran is stale too: never the source's health. */
    @Test
    void scanOverAConfigurationChangeIsStale(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("moving", "hold3");
        s.setConfigBranch("master");
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        cfg.setSources(List.of(s));
        ScanRecord[] r = new ScanRecord[1];
        Thread t = new Thread(() -> {
            try {
                r[0] = ScanService.scan("moving", null, false, "test");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        t.start();
        Hold3.STARTED.await();
        cfg.setMaxConcurrentPostSyncBuilds(cfg.getMaxConcurrentPostSyncBuilds() + 1); // any change meanwhile
        Hold3.RELEASE.countDown();
        t.join(10_000);
        assertEquals("STALE", r[0].outcome, r[0].errors.toString());
        assertNull(
                ScanHistory.latest()
                        .getOrDefault("moving", ScanHistory.Latest.NONE)
                        .getFull(),
                "not recorded as the source's health");
    }

    @TestExtension("scanOverAConfigurationChangeIsStale")
    public static class Hold3 extends Hold2 {
        static final CountDownLatch STARTED = new CountDownLatch(1);
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @Override
        public String type() {
            return "hold3";
        }

        @Override
        public Enumeration enumerate(DiscoverySource source, RepositoryMatcher matcher, TaskListener listener) {
            STARTED.countDown();
            try {
                RELEASE.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Enumeration(java.util.Map.of(), true, List.of());
        }
    }

    /** A reader that outlives its scan stays counted until it ends. */
    @Test
    void lateReaderStaysCountedUntilItEnds(JenkinsRule j) throws Exception {
        DiscoverySource s = new DiscoverySource("slowread", "slowread");
        s.setConfigBranch("master");
        ScanSettings scan = new ScanSettings();
        scan.setTimeoutSeconds(1);
        s.setScan(scan);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        try {
            ScanService.scan("slowread", null, true, "test"); // its single read times out and ignores cancellation
            assertEquals(1, ScanService.readsInFlight("slowread"), "the stuck reader is still counted");
        } finally {
            SlowRead.RELEASE.countDown(); // never leave it holding a controller-wide read slot
        }
        for (int i = 0; i < 100 && ScanService.tracksReads("slowread"); i++) {
            Thread.sleep(50);
        }
        assertTrue(!ScanService.tracksReads("slowread"), "dropped when it ended, without another scan");
    }

    @TestExtension("lateReaderStaysCountedUntilItEnds")
    public static class SlowRead extends Stall {
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @Override
        public String type() {
            return "slowread";
        }

        @Override
        public Enumeration enumerate(DiscoverySource source, RepositoryMatcher matcher, TaskListener listener) {
            return new Enumeration(
                    java.util.Map.of("app", new jenkins.plugins.git.GitSCMSource("file:///nonexistent/app.git")),
                    true,
                    List.of());
        }

        @Override
        public String checkoutRemote(DiscoverySource source, String repository, SCMSource scmSource) {
            while (true) { // a read stuck in a call that ignores interruption
                try {
                    RELEASE.await();
                    return "file:///nonexistent/app.git";
                } catch (InterruptedException e) {
                    // keep waiting
                }
            }
        }
    }

    static java.nio.file.Path repo(JenkinsRule j) throws Exception {
        hudson.plugins.git.GitSCM.ALLOW_LOCAL_CHECKOUT = true;
        java.nio.file.Path dir =
                java.nio.file.Files.createTempDirectory(j.jenkins.getRootDir().toPath(), "repo");
        git(dir, "init", "-q", "-b", "master");
        java.nio.file.Files.writeString(dir.resolve("README"), "x");
        git(dir, "add", "-A");
        git(
                dir,
                "-c",
                "commit.gpgsign=false",
                "-c",
                "core.hooksPath=/dev/null",
                "-c",
                "user.name=test",
                "-c",
                "user.email=test@example.invalid",
                "commit",
                "-q",
                "-m",
                "init");
        return dir;
    }

    @TestExtension("overlapWithAHealthyListingIsSkipped")
    public static class Hold extends Stall {
        static final CountDownLatch STARTED = new CountDownLatch(1);
        static final CountDownLatch RELEASE = new CountDownLatch(1);

        @Override
        public String type() {
            return "hold";
        }

        @Override
        public Enumeration enumerate(DiscoverySource source, RepositoryMatcher matcher, TaskListener listener) {
            STARTED.countDown();
            try {
                RELEASE.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Enumeration(java.util.Map.of(), true, List.of());
        }
    }

    static void git(java.nio.file.Path dir, String... args) throws Exception {
        List<String> cmd = new java.util.ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).inheritIO().start();
        assertTrue(p.waitFor() == 0, String.join(" ", cmd));
    }

    /** An Error on the scan thread is a recorded, logged failure: the status page still renders. */
    @Test
    void scanEndedByAnErrorIsAFailureTheStatusPageShows(JenkinsRule j) throws Exception {
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(new DiscoverySource("broken", "linkage")));
        Linkage.broken = true;
        try {
            ScanRecord r = ScanService.scan("broken", null, false, "test");
            assertEquals("FAILURE", r.outcome);
            assertTrue(r.errors.get(0).contains("NoSuchMethodError"), r.errors.toString());
            assertTrue(!ScanService.isRunning("broken"), "the source worker was released");
            // while the provider is still broken: the page validates the source with it
            String page =
                    j.createWebClient().goTo("manage/repository-job-discovery/").asNormalizedText();
            assertTrue(page.contains("Unavailable"), page);
            assertTrue(page.contains("internal error: java.lang.NoSuchMethodError"), page);
        } finally {
            Linkage.broken = false;
        }
    }

    @TestExtension("scanEndedByAnErrorIsAFailureTheStatusPageShows")
    public static class Linkage extends Stall {
        static volatile boolean broken;

        @Override
        public String type() {
            return "linkage";
        }

        @Override
        public boolean caseSensitive() { // read on the scan thread itself
            if (broken) {
                throw new NoSuchMethodError("optional plugin mismatch");
            }
            return true;
        }
    }

    @TestExtension("stalledListingTimesOutAndDoesNotPileUp")
    public static class Stall extends ProviderAdapter {
        @Override
        public String type() {
            return "stall";
        }

        @Override
        public Set<Capability> capabilities() {
            return Set.of();
        }

        @Override
        public String currentCheckoutRemote(DiscoverySource source, String repository) {
            return null;
        }

        @Override
        public Enumeration enumerate(DiscoverySource source, RepositoryMatcher matcher, TaskListener listener) {
            while (true) { // ignores interruption, like a stuck socket read
                try {
                    RELEASE.await();
                    return new Enumeration(java.util.Map.of(), true, List.of());
                } catch (InterruptedException e) {
                    // keep waiting
                }
            }
        }

        @Override
        public String checkoutRemote(DiscoverySource source, String repository, SCMSource scmSource) {
            return null;
        }
    }
}
