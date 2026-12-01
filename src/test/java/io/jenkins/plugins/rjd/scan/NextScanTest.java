package io.jenkins.plugins.rjd.scan;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.ScanSettings;
import java.util.Calendar;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** A valid but distant schedule still shows its next run. */
@WithJenkins
class NextScanTest {
    @Test
    void yearlyScheduleHasANextRun(JenkinsRule j) {
        DiscoverySource s = new DiscoverySource("local", "git");
        ScanSettings scan = new ScanSettings();
        Calendar target = Calendar.getInstance();
        target.add(Calendar.DAY_OF_YEAR, 200);
        scan.setCron("0 3 " + target.get(Calendar.DAY_OF_MONTH) + " " + (target.get(Calendar.MONTH) + 1) + " *");
        s.setScan(scan);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        // No next run while periodic scans are stopped (as in this test suite)
        assertNull(ScanScheduler.next(s));
        Calendar next;
        ScanScheduler.disabled = false;
        try {
            next = ScanScheduler.next(s);
            s.setEnabled(false);
            assertNull(ScanScheduler.next(s), "source disabled");
        } finally {
            ScanScheduler.disabled = true;
        }
        assertNotNull(next);
        assertTrue(
                next.getTimeInMillis() - System.currentTimeMillis() > 100L * 24 * 3600 * 1000,
                next.getTime().toString());
    }

    /** The next run shown is one the scheduler, in the entry's time zone, really fires at. */
    @Test
    void nextRunHonoursTheCronTimeZone(JenkinsRule j) throws Exception {
        String cron = "TZ=Asia/Tokyo\n0 9 * * *";
        DiscoverySource s = new DiscoverySource("tz", "git");
        ScanSettings scan = new ScanSettings();
        scan.setCron(cron);
        s.setScan(scan);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        Calendar next;
        ScanScheduler.disabled = false;
        try {
            next = ScanScheduler.next(s);
        } finally {
            ScanScheduler.disabled = true;
        }
        assertNotNull(next);
        Calendar local = Calendar.getInstance(); // the scheduler checks the controller's clock
        local.setTimeInMillis(next.getTimeInMillis());
        assertTrue(
                hudson.scheduler.CronTabList.create(cron, hudson.scheduler.Hash.from("tz"))
                        .check(local),
                next.getTime().toString());
    }
}
