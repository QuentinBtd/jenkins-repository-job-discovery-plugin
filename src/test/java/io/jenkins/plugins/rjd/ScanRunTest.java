package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.PlanAction;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** How a scan runs and is reported: busy sources, targets, history and health. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class ScanRunTest extends LocalSourceTestBase {
    /** A manual scan requested while the source is busy is refused right away, not silently dropped. */
    @Test
    void busySourceIsReportedToTheOperator() throws Exception {
        source(s -> {});
        assertTrue(ScanService.tryReserve("local")); // e.g. a dry run is queued
        try {
            JenkinsRule.WebClient wc = j.createWebClient();
            wc.setThrowExceptionOnFailingStatusCode(false);
            WebRequest req = new WebRequest(
                    new java.net.URL(j.getURL(), "manage/repository-job-discovery/scan?source=local"), HttpMethod.POST);
            WebResponse res = wc.getPage(wc.addCrumb(req)).getWebResponse();
            assertEquals(409, res.getStatusCode());
            assertTrue(res.getContentAsString().contains("already in progress"));
        } finally {
            ScanService.scan("local", null, true, "test"); // releases the reservation
        }
        assertTrue(ScanService.tryReserve("local"), "free again once the scan ran");
        ScanService.scan("local", null, true, "test");
    }

    /** An empty "Scan repository" box is refused: it never becomes a scan of the whole source. */
    @Test
    void blankRepositoryIsNotAWholeSourceScan() throws Exception {
        source(s -> {});
        assertEquals(400, post("scan?source=local&repository=%20%20"));
        assertTrue(ScanService.tryReserve("local"), "nothing was queued");
        ScanService.scan("local", null, true, "test"); // releases the reservation
    }

    /** A healthy one-repository scan does not clear the warning of the last full scan. */
    @Test
    void targetedScanDoesNotClearSourceHealth(@TempDir Path missing) throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        // A repository named "source" is still a targeted scan
        source(
                s -> {},
                new GitRemote("gone", missing.resolve("nope").toString()),
                new GitRemote("source", repo.toString()));
        assertEquals("PARTIAL", scan().outcome);
        ScanRecord targeted = ScanService.scan("local", "source", false, "test");
        assertEquals("SUCCESS", targeted.outcome);
        var page = hudson.ExtensionList.lookupSingleton(io.jenkins.plugins.rjd.ui.DiscoveryManagementLink.class);
        DiscoverySource s = RepositoryJobDiscoveryConfiguration.get().getSource("local");
        // as the page computes it
        var latest = page.latestOf(page.latest(), "local");
        assertEquals("warning", page.health(s, page.availability(s), latest.getFull())[1]);
        org.junit.jupiter.api.Assertions.assertNotSame(
                targeted,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("local", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getOk(),
                "not a source success");
    }

    /** Other sources' activity never pushes a source's last health out of history. */
    @Test
    void sourceHealthSurvivesUnrelatedActivity() throws Exception {
        DiscoverySource a = new DiscoverySource("a", "git");
        DiscoverySource b = new DiscoverySource("b", "git");
        io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get().setSources(List.of(a, b));
        ScanRecord failed = record("a", "FAILURE");
        io.jenkins.plugins.rjd.scan.ScanHistory.add(failed);
        for (int i = 0; i < 150; i++) {
            io.jenkins.plugins.rjd.scan.ScanHistory.add(record("b", "SUCCESS"));
        }
        assertSame(
                failed,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("a", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getFull(),
                "warning kept");
        ScanRecord fixed = record("a", "SUCCESS");
        io.jenkins.plugins.rjd.scan.ScanHistory.add(fixed);
        assertSame(
                fixed,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("a", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getFull(),
                "cleared by a full scan of a");
        // A's newest activity (a dry run) also survives other sources' activity
        ScanRecord dry = record("a", "SUCCESS");
        dry.dryRun = true;
        io.jenkins.plugins.rjd.scan.ScanHistory.add(dry);
        for (int i = 0; i < 150; i++) {
            io.jenkins.plugins.rjd.scan.ScanHistory.add(record("b", "SUCCESS"));
        }
        assertSame(
                dry,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("a", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getLast(),
                "newest activity kept");
        assertSame(
                fixed,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("a", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getFull(),
                "health still from the full scan");
        // The page's single pass agrees with the per-source lookups
        var latest = io.jenkins.plugins.rjd.scan.ScanHistory.latest();
        assertSame(fixed, latest.get("a").getFull());
        assertSame(fixed, latest.get("a").getOk());
        assertSame(dry, latest.get("a").getLast());
    }

    /** Kept health records never push out the dry run that just finished. */
    @Test
    void newestRecordsAreAlwaysKept() throws Exception {
        List<DiscoverySource> many = new java.util.ArrayList<>();
        for (int i = 0; i < 100; i++) {
            many.add(new DiscoverySource("s" + i, "git"));
        }
        io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.get().setSources(many);
        ScanRecord full = record("s0", "SUCCESS");
        io.jenkins.plugins.rjd.scan.ScanHistory.add(full);
        for (int i = 1; i < 100; i++) {
            io.jenkins.plugins.rjd.scan.ScanHistory.add(record("s" + i, "SUCCESS"));
        }
        ScanRecord dry = record("s0", "SUCCESS");
        dry.dryRun = true;
        io.jenkins.plugins.rjd.scan.ScanHistory.add(dry);
        assertSame(
                dry,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("s0", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getLast(),
                "the dry run to review");
        assertSame(
                full,
                io.jenkins.plugins.rjd.scan.ScanHistory.latest()
                        .getOrDefault("s0", io.jenkins.plugins.rjd.scan.ScanHistory.Latest.NONE)
                        .getFull(),
                "and the source's health");
    }

    /** A plan whose authority changed (configuration saved, source disabled) is not applied. */
    @Test
    void stalePlanIsNotApplied() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        long before = RepositoryJobDiscoveryConfiguration.get().getGeneration();
        RepositoryJobDiscoveryConfiguration.get().setEnabled(true);
        assertEquals(before, RepositoryJobDiscoveryConfiguration.get().getGeneration(), "saved unchanged: no change");
        // as after a restart: loaded from disk, then saved unchanged
        var reloaded = new RepositoryJobDiscoveryConfiguration();
        before = reloaded.getGeneration();
        reloaded.save();
        assertEquals(before, reloaded.getGeneration(), "loaded, saved unchanged: no change");
        RepositoryJobDiscoveryConfiguration.get().setMaxConcurrentPostSyncBuilds(3);
        assertNotEquals(before, RepositoryJobDiscoveryConfiguration.get().getGeneration(), "any change bumps it");
        Plan plan = new Plan();
        plan.actions.add(
                new PlanAction(PlanAction.Type.DELETE_ORPHAN, "f/p", "app", "test", null, null, List.of(), null));
        List<String> failures = new Applier("local").apply(plan, () -> false);
        assertNotNull(job("f/p"), "nothing deleted");
        assertTrue(failures.get(0).contains("configuration changed"), failures.toString());
    }

    /** A saved checkout over plain HTTP with credentials is never contacted, e.g. for a post-sync build. */
    @Test
    void plainHttpCheckoutHeadIsNeverRead() throws Exception {
        source(s -> {});
        long start = System.nanoTime();
        assertNull(ScanService.checkoutHead(null, "local", "http://10.255.255.1/app.git", "creds", "master", 0));
        assertTrue(System.nanoTime() - start < 2_000_000_000L, "refused before any connection attempt");
    }

    /** A targeted scan of a repository the source does not have fails instead of reporting success. */
    @Test
    void targetedScanOfUnknownRepositoryFails() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", ""), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        ScanRecord r = ScanService.scan("local", "appp", false, "test");
        assertEquals("FAILURE", r.outcome);
        assertTrue(r.errors.get(0).startsWith("appp: selected but not found"), r.errors.toString());
    }
}
