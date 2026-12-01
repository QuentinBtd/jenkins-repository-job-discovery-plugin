package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.Item;
import hudson.model.listeners.ItemListener;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedFolderProperty;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.PlanAction;
import io.jenkins.plugins.rjd.plan.Planner;
import io.jenkins.plugins.rjd.resolve.DesiredFolder;
import io.jenkins.plugins.rjd.resolve.RepositoryResult;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Folder metadata ownership, and paths two declarations compete for. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class FoldersAndConflictsTest extends LocalSourceTestBase {
    /** A folder whose ownership cannot be saved is reported, never deleted (a listener may have filled it). */
    @Test
    void folderIsNotDeletedWhenItsOwnershipCannotBeSaved() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        try {
            ScanRecord r = scan();
            Folder team = j.jenkins.getItemByFullName("team", Folder.class);
            assertNotNull(team, "kept");
            // What another listener set on creation survives the failed save
            assertEquals("set by another plugin", team.getDescription());
            assertTrue(
                    r.errors.stream().anyMatch(e -> e.contains("ownership could not be saved")), r.errors.toString());
        } finally {
            ReadOnlyOnCreate.restore();
        }
    }

    /** The recorded owner keeps folder metadata when another repository agrees with it. */
    @Test
    void recordedFolderOwnerIsPreferred() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::z-tools";
        fp.description = "same";
        f.addProperty(fp);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        List<io.jenkins.plugins.rjd.resolve.RepositoryResult> results = new java.util.ArrayList<>();
        for (String repoName : List.of("a-tools", "z-tools")) {
            var rr = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", repoName);
            rr.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
            rr.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "same", true));
            results.add(rr);
        }
        Plan plan = new Planner(cfg.effective(cfg.getSource("local")), results, null, null, repo -> true).plan();
        assertTrue(plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
    }

    /** The owner clears its folder metadata even while another repository declares some. */
    @Test
    void ownerClearsMetadataDespiteAnotherDeclarer() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        owner.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, null, true)); // removed it
        var other = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "b-tools");
        other.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        other.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "Release jobs", true));
        Plan plan =
                new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, other), null, null, r -> true).plan();
        assertTrue(
                plan.actions.stream()
                        .anyMatch(a -> a.type() == PlanAction.Type.UPDATE_FOLDER
                                && a.repository().equals("a-tools")),
                plan.actions.toString());
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
    }

    /** The owner's new metadata applies even while another repository keeps the old one. */
    @Test
    void ownerEditAppliesDespiteAnotherDeclarer() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        owner.folders.add(
                new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "Production releases", true));
        var other = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "b-tools");
        other.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        other.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "Release jobs", true));
        Plan plan =
                new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, other), null, null, r -> true).plan();
        assertTrue(
                plan.actions.stream()
                        .anyMatch(a -> a.type() == PlanAction.Type.UPDATE_FOLDER
                                && a.repository().equals("a-tools")
                                && "Production releases".equals(a.folder().description())),
                plan.actions.toString());
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
    }

    /** An owner that no longer declares a folder (manifest removed) releases its metadata to the next declarer. */
    @Test
    void ownerThatStopsDeclaringReleasesFolderMetadata() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.ABSENT;
        var other = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "b-tools");
        other.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        other.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "Build jobs", true));
        Plan plan =
                new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, other), null, null, r -> true).plan();
        assertTrue(plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
        assertTrue(new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan).isEmpty());
        assertEquals("local::b-tools", fp.metadataOwner);
        assertEquals("Build jobs", f.getDescription());

        // b-tools in turn keeps the folder but drops its metadata: cleared, and nobody owns it any more
        var quiet = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "b-tools");
        quiet.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        quiet.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, null, false));
        plan = new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, quiet), null, null, r -> true).plan();
        assertTrue(new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan).isEmpty(), plan.actions.toString());
        assertNull(fp.metadataOwner);
        assertTrue(f.getDescription() == null || f.getDescription().isEmpty(), f.getDescription());
    }

    /**
     * An owner whose repository is gone from a complete, authoritative listing releases its folder, like its orphan
     * jobs; a partial listing, a listing that cannot prove absence, or a targeted scan keeps it.
     */
    @Test
    void ownerRemovedFromListingReleasesFolder() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var other = new RepositoryResult("local", "b-tools");
        other.status = RepositoryResult.Status.OK;
        other.folders.add(new DesiredFolder("shared", null, "Build jobs", true));
        var es = cfg.effective(cfg.getSource("local"));
        java.util.Set<String> listed = java.util.Set.of("b-tools");
        for (Plan kept : List.of(
                new Planner(es, List.of(other), null, null, r -> true).plan(),
                new Planner(es, List.of(other), listed, null, r -> false).plan(),
                new Planner(es, List.of(other), listed, java.util.Set.of("b-tools"), r -> true).plan())) {
            assertTrue(
                    kept.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT), kept.actions.toString());
        }
        Plan plan = new Planner(es, List.of(other), listed, null, r -> true).plan();
        assertTrue(plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
        assertTrue(new Applier("local").apply(plan).isEmpty(), plan.actions.toString());
        assertEquals("local::b-tools", fp.metadataOwner);
        assertEquals("Build jobs", f.getDescription());
    }

    /** A manual edit of owned folder metadata is drift: repaired under RECONCILE, only reported under REPORT. */
    @Test
    void folderMetadataDriftFollowsThePolicy() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                folderJob("team", "p", "    description: Release jobs\n"),
                "Jenkinsfile",
                "echo 'x'"));
        source(s -> {});
        scan();
        Folder team = j.jenkins.getItemByFullName("team", Folder.class);
        team.setDescription("Old jobs");
        var rs = new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(rs));
        ScanRecord report = scan();
        assertEquals("Old jobs", team.getDescription());
        assertTrue(
                report.actions.stream().anyMatch(a -> a.startsWith("DRIFT_REPORTED team")), report.actions.toString());
        source(s -> {});
        ScanRecord r = scan();
        assertEquals("Release jobs", team.getDescription(), r.actions.toString());
    }

    /** An empty declared description is no drift: a second scan plans nothing for the folder. */
    @Test
    void emptyFolderDescriptionIsNotDrift() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml", folderJob("team", "p", "    description: ''\n"), "Jenkinsfile", "echo 'x'"));
        var rs = new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(rs));
        scan();
        ScanRecord again = scan();
        assertTrue(
                again.actions.stream().noneMatch(a -> a.contains(" team ") || a.contains(" team [")),
                again.actions.toString());
    }

    /** A released owner's folder is cleared even when no repository contributes it any more. */
    @Test
    void releasedFolderNobodyContributesIsCleared() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        f.setDescription("manual, not recorded");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.displayName = "Releases";
        fp.managedPath = "shared"; // as the plugin records it
        f.addProperty(fp);
        f.setDisplayName("Releases");
        Folder empty = j.jenkins.createProject(Folder.class, "empty");
        var ep = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        ep.metadataOwner = "local::a-tools"; // owner that had cleared its metadata: still released
        ep.managedPath = "empty";
        empty.addProperty(ep);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.ABSENT;
        Plan plan = new Planner(cfg.effective(cfg.getSource("local")), List.of(owner), null, null, r -> true).plan();
        assertTrue(new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan).isEmpty(), plan.actions.toString());
        assertNull(fp.metadataOwner);
        assertNull(ep.metadataOwner);
        assertNull(f.getDisplayNameOrNull());
        assertEquals("manual, not recorded", f.getDescription(), "only what the owner recorded is cleared");
    }

    /**
     * Folders outside narrowed destinations are left alone when their owner drops them, like orphan jobs there:
     * one nobody contributes any more, and one that is now only the implicit parent of an allowed folder.
     */
    @Test
    void releaseOutsideDestinationsIsNotAnError() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: legacy\n    description: Old\n    pipelines:\n"
                        + "      - {name: p, scriptPath: Jenkinsfile}\n"
                        + "  - path: old\n    description: Gone\n    pipelines:\n"
                        + "      - {name: p, scriptPath: Jenkinsfile}\n",
                "Jenkinsfile",
                "echo 'x'"));
        source(s -> {});
        assertEquals("SUCCESS", scan().outcome);
        Folder legacy = j.jenkins.getItemByFullName("legacy", Folder.class);
        Folder old = j.jenkins.getItemByFullName("old", Folder.class);
        commit(Map.of(".jenkins/config.yaml", job("legacy/team", "x")));
        source(s -> s.setTrust(new TrustSettings(null, null, List.of("legacy/team/**"))));
        ScanRecord r = scan();
        assertEquals("SUCCESS", r.outcome, r.errors + " " + r.actions);
        assertNotNull(j.jenkins.getItemByFullName("legacy/team/x"), r.actions.toString());
        assertEquals("Old", legacy.getDescription(), "implicit parent outside its authority: left as it is");
        assertEquals("Gone", old.getDescription(), "outside its authority: left as it is");
        for (Folder f : List.of(legacy, old)) {
            var fp = f.getProperties().get(io.jenkins.plugins.rjd.ownership.ManagedFolderProperty.class);
            assertEquals("local::app", fp.metadataOwner, f.getFullName() + " keeps its owner");
        }
    }

    /** A handoff changes only fields the old owner recorded or the new one declares; an operator's stay. */
    @Test
    void folderHandoffKeepsOperatorFields() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        f.setDescription("operator note");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.displayName = "Releases";
        fp.managedPath = "shared"; // as the plugin records it
        f.addProperty(fp);
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.ABSENT;
        var other = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "b-tools");
        other.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        other.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", "Builds", null, true));
        Plan plan =
                new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, other), null, null, r -> true).plan();
        assertTrue(new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan).isEmpty(), plan.actions.toString());
        assertEquals("local::b-tools", fp.metadataOwner);
        assertEquals("Builds", f.getDisplayNameOrNull());
        assertEquals("operator note", f.getDescription());
        // the new owner's next edit does not erase it either
        other.folders.set(0, new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", "Nightly", null, true));
        plan = new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, other), null, null, r -> true).plan();
        assertTrue(new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan).isEmpty(), plan.actions.toString());
        assertEquals("Nightly", f.getDisplayNameOrNull());
        assertEquals("operator note", f.getDescription());
    }

    /** A folder declaration its owner rejected (here: also declared as a job) is not a withdrawal. */
    @Test
    void rejectedFolderDeclarationKeepsOwnership() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        f.setDescription("Release jobs");
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        owner.itemErrors.put("shared", "job path is also used as a folder");
        Plan plan = new Planner(cfg.effective(cfg.getSource("local")), List.of(owner), null, null, r -> true).plan();
        new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan);
        assertEquals("local::a-tools", fp.metadataOwner, plan.actions.toString());
        assertEquals("Release jobs", f.getDescription());
    }

    /** A planned release no longer applies once the folder's owner changed before the apply. */
    @Test
    void staleFolderReleaseIsSkipped() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        f.setDescription("Release jobs");
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.ABSENT;
        var other = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "b-tools");
        other.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
        other.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "Build jobs", true));
        Plan plan =
                new Planner(cfg.effective(cfg.getSource("local")), List.of(owner, other), null, null, r -> true).plan();
        fp.metadataOwner = null; // e.g. replaced by an unowned managed folder between plan and apply
        new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan);
        assertNull(fp.metadataOwner);
        assertEquals("Release jobs", f.getDescription());
    }

    /** The departed owner leaves even while the remaining declarers conflict; neither of them takes it. */
    @Test
    void departedOwnerLeavesDespiteConflictingSuccessors() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "shared");
        var fp = new io.jenkins.plugins.rjd.ownership.ManagedFolderProperty();
        fp.metadataOwner = "local::a-tools";
        fp.managedPath = "shared"; // as the plugin records it
        fp.description = "Release jobs";
        f.addProperty(fp);
        f.setDescription("Release jobs");
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a-tools");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.ABSENT;
        List<io.jenkins.plugins.rjd.resolve.RepositoryResult> results = new java.util.ArrayList<>(List.of(owner));
        for (String name : List.of("b-tools", "c-tools")) {
            var rr = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", name);
            rr.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK;
            rr.folders.add(new io.jenkins.plugins.rjd.resolve.DesiredFolder("shared", null, "by " + name, true));
            results.add(rr);
        }
        Plan plan = new Planner(cfg.effective(cfg.getSource("local")), results, null, null, r -> true).plan();
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
        assertTrue(new io.jenkins.plugins.rjd.plan.Applier("local").apply(plan).isEmpty(), plan.actions.toString());
        assertNull(fp.metadataOwner);
        assertTrue(f.getDescription() == null || f.getDescription().isEmpty(), f.getDescription());
    }

    /** Makes a newly created "team" folder unwritable, as if its first ownership save failed. */
    @TestExtension("folderIsNotDeletedWhenItsOwnershipCannotBeSaved")
    public static class ReadOnlyOnCreate extends ItemListener {
        static volatile File dir;

        @Override
        public void onCreated(Item item) {
            if (item instanceof Folder f && f.getFullName().equals("team")) {
                try {
                    f.setDescription("set by another plugin");
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                dir = f.getRootDir();
                dir.setWritable(false);
            }
        }

        static void restore() {
            if (dir != null) {
                dir.setWritable(true);
            }
        }
    }

    /** A manifest declaring one path as both job and folder creates neither; fixing it creates the job. */
    @Test
    void jobFolderCollisionInOneManifestCreatesNeither() throws Exception {
        // A nested empty folder must not bring the rejected folder back as its parent
        String both = "version: 1\nfolders:\n  - path: team/release\n  - path: team/release/tools\n  - path: team\n"
                + "    pipelines:\n      - {name: release, scriptPath: Jenkinsfile}\n";
        commit(Map.of(".jenkins/config.yaml", both, "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        assertNull(j.jenkins.getItemByFullName("team/release"), "neither the folder nor the job");
        commit(Map.of(".jenkins/config.yaml", job("team", "release")));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("team/release", WorkflowJob.class), "no manual cleanup needed");
    }

    /** A folder metadata update outside the actual destination is refused already when planning. */
    @Test
    void folderUpdateOutsideDestinationIsAPlanError() throws Exception {
        source(s -> s.setTrust(new TrustSettings(null, null, List.of("team/**"))));
        Folder team = j.jenkins.createProject(Folder.class, "Team");
        ManagedFolderProperty fp = new ManagedFolderProperty();
        fp.metadataOwner = "local::app";
        fp.description = "old";
        team.addProperty(fp);
        RepositoryResult rr = new RepositoryResult("local", "app");
        rr.status = RepositoryResult.Status.OK;
        rr.folders.add(new DesiredFolder("team", null, "new", true));
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        Plan plan = new Planner(cfg.effective(cfg.getSource("local")), List.of(rr), null, null, r -> true).plan();
        assertTrue(
                plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.UPDATE_FOLDER),
                plan.actions.toString());
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.ERROR));
    }

    /** No folder is promised under a parent that is a job. */
    @Test
    void noFolderIsPlannedUnderAJob() throws Exception {
        source(s -> {});
        j.createProject(WorkflowJob.class, "teams");
        RepositoryResult rr = new RepositoryResult("local", "app");
        rr.status = RepositoryResult.Status.OK;
        rr.folders.add(new DesiredFolder("teams/api", null, null, true));
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        Plan plan = new Planner(cfg.effective(cfg.getSource("local")), List.of(rr), null, null, r -> true).plan();
        assertTrue(
                plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.CREATE_FOLDER),
                plan.actions.toString());
        assertTrue(
                plan.actions.stream()
                        .anyMatch(a ->
                                a.type() == PlanAction.Type.ERROR && a.item().equals("teams/api")),
                plan.actions.toString());
    }

    /** A job declaration that failed to resolve still keeps the clashing folder from being created. */
    @Test
    void failedJobStillBlocksTheClashingFolder() throws Exception {
        String both = "version: 1\nfolders:\n  - path: team/release\n  - path: team\n"
                + "    pipelines:\n      - {name: release, scriptPath: Missingfile}\n";
        commit(Map.of(".jenkins/config.yaml", both, "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        assertNull(j.jenkins.getItemByFullName("team/release"), "no folder in the job's way");
        commit(
                Map.of(
                        ".jenkins/config.yaml",
                        "version: 1\nfolders:\n  - path: team\n    pipelines:\n      - {name: release, scriptPath: Jenkinsfile}\n"));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("team/release", WorkflowJob.class));
    }

    /** A job declaration that failed in one repository keeps another repository's folder off its path. */
    @Test
    void failedJobReservesItsPathAcrossRepositories(@TempDir Path other) throws Exception {
        String job =
                "version: 1\nfolders:\n  - path: team\n    pipelines:\n      - {name: release, scriptPath: Jenkinsfile}\n";
        commit(Map.of(".jenkins/config.yaml", job)); // Jenkinsfile missing
        git(other, "init", "-q", "-b", "master");
        Files.createDirectories(other.resolve(".jenkins"));
        Files.writeString(other.resolve(".jenkins/config.yaml"), "version: 1\nfolders:\n  - path: team/release\n");
        git(other, "add", "-A");
        git(other, "commit", "-q", "-m", "folder");
        source(s -> {}, new GitRemote("other", other.toString()));
        scan();
        assertNull(j.jenkins.getItemByFullName("team/release"), "neither contender is created");
        commit(Map.of("Jenkinsfile", "echo 'x'"));
        Files.writeString(other.resolve(".jenkins/config.yaml"), "version: 1\nfolders: []\n");
        git(other, "commit", "-q", "-am", "drop");
        scan();
        assertNotNull(j.jenkins.getItemByFullName("team/release", WorkflowJob.class));
    }

    /** Another repository's job does not take the path of a declaration that failed to read. */
    @Test
    void failedJobReservesItsPathAgainstAnotherJob(@TempDir Path other) throws Exception {
        String job =
                "version: 1\nfolders:\n  - path: team\n    pipelines:\n      - {name: release, scriptPath: Jenkinsfile}\n";
        commit(Map.of(".jenkins/config.yaml", job)); // Jenkinsfile missing
        git(other, "init", "-q", "-b", "master");
        Files.createDirectories(other.resolve(".jenkins"));
        Files.writeString(other.resolve(".jenkins/config.yaml"), job);
        Files.writeString(other.resolve("Jenkinsfile"), "echo 'other'");
        git(other, "add", "-A");
        git(other, "commit", "-q", "-m", "job");
        source(s -> {}, new GitRemote("other", other.toString()));
        ScanRecord r = scan();
        assertNull(j.jenkins.getItemByFullName("team/release"), "nobody gets it while one claim is unreadable");
        assertTrue(r.actions.stream().anyMatch(a -> a.contains("CONFLICT")), r.actions.toString());
    }

    /** Two repository IDs on one remote are two claimants, even with equal declarations. */
    @Test
    void aliasesOfOneRemoteConflict() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "release"), "Jenkinsfile", "echo 'x'"));
        source(s -> {}, new GitRemote("app-mirror", repo.toString()));
        ScanRecord r = scan();
        assertNull(j.jenkins.getItemByFullName("team/release"), r.actions.toString());
        assertTrue(r.actions.stream().anyMatch(a -> a.contains("CONFLICT")), r.actions.toString());
    }

    /** Mixed-case folder spellings from two repositories provision both jobs in one scan. */
    @Test
    void mixedCaseFoldersProvisionInOneScan() throws Exception {
        source(s -> {});
        var es = RepositoryJobDiscoveryConfiguration.get()
                .effective(RepositoryJobDiscoveryConfiguration.get().getSource("local"));
        List<RepositoryResult> results = new ArrayList<>();
        results.add(result("a", "Team", "Team/a"));
        results.add(result("b", "team", "team/b"));
        Plan plan = new Planner(es, results, null, null, repo -> true).plan();
        assertTrue(plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.ERROR), plan.actions.toString());
        new Applier("local").apply(plan);
        assertNotNull(job("Team/a"));
        assertNotNull(job("team/b"));
    }

    /** A job and a folder at the same path from two repositories: the dry run reports the clash. */
    @Test
    void jobAndFolderAtTheSamePathConflict() throws Exception {
        source(s -> {});
        Plan plan = plan(List.of(
                result(
                        "a",
                        List.of(new DesiredFolder("team", null, null, false)),
                        List.of(desired("team/release", repo.toString(), "master"))),
                result("b", List.of(new DesiredFolder("team/release", "Release", null, true)), List.of())));
        assertTrue(
                plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.CREATE_JOB), plan.actions.toString());
        assertTrue(plan.actions.stream()
                .anyMatch(a -> a.type() == PlanAction.Type.CONFLICT && a.item().equals("team/release")));
        // the folder is not created either, so fixing either manifest is enough
        assertTrue(
                plan.actions.stream()
                        .noneMatch(a -> a.type() == PlanAction.Type.CREATE_FOLDER
                                && a.item().equals("team/release")),
                plan.actions.toString());
        new Applier("local").apply(plan);
        assertNull(j.jenkins.getItemByFullName("team/release"));
    }

    /** Removing a folder's description while keeping its declaration clears the description. */
    @Test
    void removedFolderMetadataIsCleared() throws Exception {
        String withDescription =
                "version: 1\nfolders:\n  - path: team\n    description: 'Prod: call ops before deploying'\n"
                        + "    pipelines:\n      - {name: p, scriptPath: Jenkinsfile}\n";
        commit(Map.of(".jenkins/config.yaml", withDescription, "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        Folder team = j.jenkins.getItemByFullName("team", Folder.class);
        assertEquals("Prod: call ops before deploying", team.getDescription());
        commit(Map.of(".jenkins/config.yaml", job("team", "p")));
        scan();
        assertTrue(team.getDescription() == null || team.getDescription().isEmpty(), team.getDescription());
    }

    /** A folder metadata update that cannot be saved is neither applied nor recorded; the next scan finishes it. */
    @Test
    void folderMetadataUpdateIsAtomic() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                folderJob("team", "p", "    displayName: Old\n    description: old\n"),
                "Jenkinsfile",
                "echo 'x'"));
        source(s -> {});
        scan();
        Folder team = j.jenkins.getItemByFullName("team", Folder.class);
        commit(Map.of(".jenkins/config.yaml", folderJob("team", "p", "    displayName: New\n    description: new\n")));
        File dir = team.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            scan();
            ManagedFolderProperty fp = team.getProperties().get(ManagedFolderProperty.class);
            assertEquals("old", fp.description, "not recorded");
            assertEquals("Old", team.getDisplayName(), "not applied");
        } finally {
            dir.setWritable(true);
        }
        scan();
        assertEquals("New", team.getDisplayName());
        assertEquals("new", team.getDescription());
    }

    /** A scan whose only path is blocked by a conflict is not a success. */
    @Test
    void conflictOnlyScanIsPartial() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        j.jenkins
                .createProject(com.cloudbees.hudson.plugins.folder.Folder.class, "f")
                .createProject(WorkflowJob.class, "p");
        source(s -> {});
        ScanRecord r = scan();
        assertEquals("PARTIAL", r.outcome, r.actions.toString());
    }

    /** Three repositories declaring different metadata for one folder stay in conflict. */
    @Test
    void threeWayFolderConflictStaysConflicting() throws Exception {
        source(s -> {});
        var es = RepositoryJobDiscoveryConfiguration.get()
                .effective(RepositoryJobDiscoveryConfiguration.get().getSource("local"));
        List<RepositoryResult> results = new java.util.ArrayList<>();
        for (String r : List.of("a", "b", "c")) {
            RepositoryResult rr = new RepositoryResult("local", r);
            rr.status = RepositoryResult.Status.OK;
            rr.folders.add(new DesiredFolder("shared", null, "from " + r, true));
            results.add(rr);
        }
        Plan plan = new Planner(es, results, null, null, repo -> true).plan();
        PlanAction create = plan.actions.stream()
                .filter(a -> a.type() == PlanAction.Type.CREATE_FOLDER)
                .findFirst()
                .orElseThrow();
        assertNull(create.folder().description(), "no repository's metadata is applied");
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT));
    }
}
