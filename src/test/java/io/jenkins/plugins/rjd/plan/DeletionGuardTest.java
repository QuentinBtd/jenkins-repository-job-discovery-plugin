package io.jenkins.plugins.rjd.plan;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** No build is admitted between an orphan's last idle check and its deletion. */
@WithJenkins
class DeletionGuardTest {
    @Test
    void buildsAreRefusedWhileAnOrphanIsBeingDeleted(JenkinsRule j) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "orphan");
        Applier.DELETING.add(job);
        try {
            assertNull(job.scheduleBuild2(3600), "refused while deletion is decided");
        } finally {
            Applier.DELETING.remove(job);
        }
        assertNotNull(job.scheduleBuild2(3600), "admitted again once the guard is released");
        j.jenkins.getQueue().clear();
    }

    /** An interrupted scan stops at once: no further deletion after the interruption. */
    @Test
    void interruptionStopsTheRemainingActions(JenkinsRule j) throws Exception {
        java.util.List<String> items = java.util.List.of("a", "b");
        Plan plan = new Plan();
        for (String name : items) {
            WorkflowJob job = j.createProject(WorkflowJob.class, name);
            io.jenkins.plugins.rjd.ownership.ManagedJobProperty p =
                    new io.jenkins.plugins.rjd.ownership.ManagedJobProperty();
            p.source = "local";
            p.repository = "app";
            p.managedPath = name;
            p.seal(); // ownership as the plugin writes it
            job.addProperty(p);
            plan.actions.add(new PlanAction(
                    PlanAction.Type.DELETE_ORPHAN,
                    name,
                    "app",
                    "no longer declared",
                    null,
                    null,
                    java.util.List.of(),
                    null));
        }
        org.junit.jupiter.api.Assertions.assertThrows(
                InterruptedException.class, () -> new Applier("local").apply(plan, () -> true));
        Thread.interrupted(); // clear the flag the listener set for this test thread
        assertNull(j.jenkins.getItemByFullName("a"), "the first deletion completed");
        assertNotNull(j.jenkins.getItemByFullName("b"), "nothing after the interruption");
    }

    /** Interrupts the scan thread while the first orphan is being deleted (e.g. a shutdown). */
    @org.jvnet.hudson.test.TestExtension("interruptionStopsTheRemainingActions")
    public static class InterruptOnDelete extends hudson.model.listeners.ItemListener {
        @Override
        public void onDeleted(hudson.model.Item item) {
            if (item.getFullName().equals("a")) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** A failed rule protects jobs under its folder only, found by direct lookup. */
    @Test
    void failedRuleProtectsItsFolderOnly(JenkinsRule j) {
        var r = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "app");
        r.itemErrors.put("team/*", "discovery incomplete");
        org.junit.jupiter.api.Assertions.assertTrue(Planner.protectedByRule(r, "team/deploy"));
        org.junit.jupiter.api.Assertions.assertTrue(Planner.protectedByRule(r, "Team/sub/deploy"), "nested, any case");
        org.junit.jupiter.api.Assertions.assertFalse(Planner.protectedByRule(r, "teams/deploy"), "a sibling folder");
    }
}
