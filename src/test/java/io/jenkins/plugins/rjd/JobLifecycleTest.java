package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import io.jenkins.plugins.rjd.config.AdoptionPolicy;
import io.jenkins.plugins.rjd.config.ExplicitAdoption;
import io.jenkins.plugins.rjd.config.OrphanedJobAction;
import io.jenkins.plugins.rjd.config.ReconciliationSettings;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.ScanSettings;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.plan.Applier;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.PlanAction;
import io.jenkins.plugins.rjd.plan.Planner;
import io.jenkins.plugins.rjd.resolve.DesiredFolder;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** What happens to managed jobs: protection, orphans, deletion and adoption. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class JobLifecycleTest extends LocalSourceTestBase {
    /** A still-selected repository missing from a non-authoritative listing (Gerrit) is retained. */
    @Test
    void unlistedButSelectedRepositoryIsRetained() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        var es = cfg.effective(cfg.getSource("local"));
        Plan gerritLike = new Planner(es, List.of(), Set.of(), null, repo -> false).plan();
        assertTrue(gerritLike.actions.stream()
                .anyMatch(a ->
                        a.type() == PlanAction.Type.RETAIN_ORPHAN && a.detail().contains("access lost")));
        // Kept, but reported, so the scan is not a green success
        assertEquals(
                1,
                gerritLike.actions.stream()
                        .filter(a -> a.type() == PlanAction.Type.ERROR)
                        .count());
        Plan authoritative = new Planner(es, List.of(), Set.of(), null, repo -> true).plan();
        assertTrue(authoritative.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.DISABLE_ORPHAN));
    }

    /** Lists like a hosted provider (not authoritative) and can report the repository as filtered out (archived). */
    @org.jvnet.hudson.test.TestExtension("filteredRepositoryFollowsTheOrphanPolicy")
    public static class FilteringGit extends io.jenkins.plugins.rjd.scm.GitProviderAdapter {
        static volatile boolean archived;
        static volatile boolean outOfScope;
        static volatile boolean incomplete;
        static volatile boolean direct;

        @Override
        public boolean inScope(io.jenkins.plugins.rjd.config.DiscoverySource s, String repository) {
            return !outOfScope;
        }

        @Override
        public String type() {
            return "filtering-git";
        }

        @Override
        public boolean listingIsAuthoritative() {
            return false;
        }

        @Override
        public io.jenkins.plugins.rjd.scm.Enumeration enumerate(
                io.jenkins.plugins.rjd.config.DiscoverySource s,
                io.jenkins.plugins.rjd.config.RepositoryMatcher matcher,
                hudson.model.TaskListener listener) {
            io.jenkins.plugins.rjd.scm.Enumeration en = super.enumerate(s, matcher, listener);
            if (outOfScope) {
                return new io.jenkins.plugins.rjd.scm.Enumeration(Map.of(), true, List.of());
            }
            return archived
                    ? new io.jenkins.plugins.rjd.scm.Enumeration(
                            Map.of(),
                            !incomplete,
                            incomplete ? List.of("other: HTTP 451") : List.of(),
                            en.repositories().keySet(),
                            direct)
                    : en;
        }
    }

    /** Lists one repository whose clone URL is plain HTTP, as a hosted provider on a plain-HTTP server would. */
    @org.jvnet.hudson.test.TestExtension("plainHttpReadsWithCredentialsAreRefused")
    public static class PlainHttpProvider extends io.jenkins.plugins.rjd.scm.GitProviderAdapter {
        @Override
        public String type() {
            return "plain-http";
        }

        @Override
        public io.jenkins.plugins.rjd.scm.Enumeration enumerate(
                io.jenkins.plugins.rjd.config.DiscoverySource s,
                io.jenkins.plugins.rjd.config.RepositoryMatcher matcher,
                hudson.model.TaskListener listener) {
            return new io.jenkins.plugins.rjd.scm.Enumeration(
                    Map.of("app", gitSource(s, "app", "http://127.0.0.1:9/app.git")), true, List.of());
        }
    }

    /** No manifest read sends discovery credentials over plain HTTP, whichever provider listed the repository. */
    @Test
    void plainHttpReadsWithCredentialsAreRefused() throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "token", null, "u", "p"));
        io.jenkins.plugins.rjd.config.DiscoverySource s =
                new io.jenkins.plugins.rjd.config.DiscoverySource("local", "plain-http");
        s.setConfigBranch("master");
        s.setCredentialsId("token");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://unused.invalid/app.git")));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        ScanRecord r = scan();
        assertTrue(
                r.errors.stream().anyMatch(e -> e.contains("would send the discovery credentials over plain http://")),
                r.errors.toString());
    }

    /** One plain-HTTP remote with credentials fails its own reads only: another repository's removal applies. */
    @Test
    void plainHttpRemoteDoesNotBlockOtherRemovals() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "token", null, "u", "p"));
        io.jenkins.plugins.rjd.config.GitRemote bad =
                new io.jenkins.plugins.rjd.config.GitRemote("bad", "http://127.0.0.1:9/bad.git");
        source(
                s -> {
                    s.setReconciliation(policy(OrphanedJobAction.DISABLE, AdoptionPolicy.MATCH_SCM));
                    s.setCredentialsId("token");
                },
                bad);
        ScanRecord r = scan();
        assertFalse(job("f/p").isDisabled(), r.actions + " " + r.errors);
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("plain http://")), r.errors.toString());
        source(s -> {
            s.setReconciliation(policy(OrphanedJobAction.DISABLE, AdoptionPolicy.MATCH_SCM));
            s.setCredentialsId("token");
            s.setRemotes(List.of(bad));
        });
        r = scan();
        assertTrue(job("f/p").isDisabled(), r.actions + " " + r.errors);
    }

    /** A repository the provider still lists but a filter now excludes is an orphan, not a lost access. */
    @Test
    void filteredRepositoryFollowsTheOrphanPolicy() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "    displayName: Team F\n"), "Jenkinsfile", "echo 'x'"));
        io.jenkins.plugins.rjd.config.DiscoverySource s =
                new io.jenkins.plugins.rjd.config.DiscoverySource("local", "filtering-git");
        s.setConfigBranch("master");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", repo.toString())));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        FilteringGit.archived = false;
        FilteringGit.outOfScope = false;
        scan();
        assertFalse(job("f/p").isDisabled());
        FilteringGit.archived = true;
        // a scan of that repository alone decides like a full scan
        assertNotNull(folderOwner(), "the repository claims its folder's metadata");
        ScanRecord r = ScanService.scan("local", "app", false, "test");
        assertTrue(job("f/p").isDisabled(), r.actions + " " + r.errors);
        assertNull(folderOwner(), "released by the targeted scan as by a full one: " + r.actions);
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        job("f/p").makeDisabled(false);
        r = scan();
        assertTrue(job("f/p").isDisabled(), r.actions + " " + r.errors);
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        // the source's owner or group changed: the previous scope's jobs are orphans, not a lost access
        FilteringGit.archived = false;
        FilteringGit.outOfScope = true;
        job("f/p").makeDisabled(false);
        r = scan();
        assertTrue(job("f/p").isDisabled(), r.actions + " " + r.errors);
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        // archived in an incomplete listing: never acted on (a later page could have replaced that answer); the
        // failure is reported
        FilteringGit.outOfScope = false;
        FilteringGit.archived = true;
        FilteringGit.incomplete = true;
        try {
            job("f/p").makeDisabled(false);
            r = scan();
            assertFalse(job("f/p").isDisabled(), r.actions + " " + r.errors);
            assertTrue(r.errors.toString().contains("HTTP 451"), r.errors.toString());
            r = ScanService.scan("local", "app", false, "test");
            assertFalse(job("f/p").isDisabled(), r.actions + " " + r.errors);
            // a direct lookup's answer is final: acted on although another lookup failed
            FilteringGit.direct = true;
            r = scan();
            assertTrue(job("f/p").isDisabled(), r.actions + " " + r.errors);
            assertTrue(r.errors.toString().contains("HTTP 451"), r.errors.toString());
        } finally {
            FilteringGit.direct = false;
            FilteringGit.incomplete = false;
        }
    }

    private String folderOwner() {
        var p = ((com.cloudbees.hudson.plugins.folder.AbstractFolder<?>) j.jenkins.getItemByFullName("f"))
                .getProperties()
                .get(io.jenkins.plugins.rjd.ownership.ManagedFolderProperty.class);
        return p == null ? null : p.metadataOwner;
    }

    /** A named repository the source does not return is reported, while the others are still managed. */
    @Test
    void missingExplicitTargetIsReported() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                io.jenkins.plugins.rjd.config.SelectionMode.EXPLICIT, List.of("app", "ghost"), List.of())));
        ScanRecord r = scan();
        assertNotNull(job("f/p"), r.errors.toString());
        assertEquals(
                List.of("ghost: selected but not found in the source, or not readable with its discovery credentials"),
                r.errors);
        // reported only: all pages were read, so other repositories still get their full lifecycle
        assertTrue(r.enumerationComplete);
    }

    /** Destinations are matched on the name Jenkins uses, not the manifest's spelling. */
    @Test
    void destinationsUseTheActualJenkinsName() throws Exception {
        j.jenkins.createProject(Folder.class, "Team"); // existing, spelled differently
        commit(Map.of(".jenkins/config.yaml", job("team", "build"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setTrust(new TrustSettings(null, null, List.of("team/**"))));
        ScanRecord r = scan();
        assertNull(j.jenkins.getItemByFullName("Team/build"), r.actions.toString());
        assertTrue(r.actions.stream().anyMatch(a -> a.contains("Team/build")), r.actions.toString());
    }

    /** A deletion planned under "team/**" is refused once the folder is renamed "Team" before apply. */
    @Test
    void deletionRechecksTheActualDestination() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "build"), "Jenkinsfile", "echo 'x'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> {
            s.setReconciliation(rs);
            s.setTrust(new TrustSettings(null, null, List.of("team/**")));
        });
        scan();
        Plan plan = new Plan();
        plan.destinations = List.of("team/**");
        plan.actions.add(new PlanAction(
                PlanAction.Type.DELETE_ORPHAN, "team/build", "app", "no longer declared", null, null, List.of(), null));
        j.jenkins.getItemByFullName("team", Folder.class).renameTo("Team");
        List<String> failures = new Applier("local").apply(plan);
        assertNotNull(j.jenkins.getItemByFullName("Team/build"), failures.toString());
        assertTrue(
                failures.stream().anyMatch(f -> f.contains("outside the allowed destinations")), failures.toString());
    }

    /** A job whose ownership cannot be saved is kept with what listeners did to it. */
    @Test
    void publishedJobIsKeptWhenOwnershipCannotBeSaved() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        try {
            ScanRecord r = scan();
            WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
            assertNotNull(p, "not deleted");
            assertEquals("configured by another listener", p.getDescription());
            assertNull(p.getProperty(ManagedJobProperty.class), "ownership not kept in memory");
            assertTrue(
                    r.errors.stream().anyMatch(e -> e.contains("ownership could not be saved")), r.errors.toString());
        } finally {
            ListenerThenReadOnly.restore();
        }
    }

    /** Another plugin configures the new job on creation; then its directory refuses writes. */
    @org.jvnet.hudson.test.TestExtension("publishedJobIsKeptWhenOwnershipCannotBeSaved")
    public static class ListenerThenReadOnly extends hudson.model.listeners.ItemListener {
        static volatile java.io.File dir;

        @Override
        public void onCreated(hudson.model.Item item) {
            if (item instanceof WorkflowJob job && job.getFullName().equals("f/p")) {
                try {
                    job.setDescription("configured by another listener");
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
                dir = job.getRootDir();
                dir.setWritable(false);
            }
        }

        static void restore() {
            if (dir != null) {
                dir.setWritable(true);
            }
        }
    }

    /** A wildcard match replaced by a symbolic link is an error, never a removal. */
    @Test
    void wildcardSymlinkIsNotADeletion() throws Exception {
        String discovery = "version: 1\nfolders:\n  - path: f\n    discovery:\n"
                + "      - {pattern: 'pipelines/*/Jenkinsfile', nameStrategy: parentDirectory}\n";
        commit(Map.of(".jenkins/config.yaml", discovery, "pipelines/a/Jenkinsfile", "echo 'x'", "real", "echo 'y'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("f/a", WorkflowJob.class));
        Path jf = repo.getRoot().toPath().resolve("pipelines/a/Jenkinsfile");
        Files.delete(jf);
        Files.createSymbolicLink(jf, Path.of("../../real"));
        repo.git("add", "-A");
        repo.git("commit", "--message=link");
        ScanRecord r = scan();
        assertNotNull(j.jenkins.getItemByFullName("f/a", WorkflowJob.class), "kept");
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("symbolic links are not followed")), r.errors.toString());
    }

    /** An unrelated link is ignored; a link where a match could be still protects the job. */
    @Test
    void onlyLinksThatCouldHideAMatchStopDiscovery() throws Exception {
        String discovery = "version: 1\nfolders:\n  - path: f\n    discovery:\n"
                + "      - {pattern: 'pipelines/service-*/Jenkinsfile', nameStrategy: parentDirectory}\n";
        commit(Map.of(".jenkins/config.yaml", discovery, "pipelines/service-a/Jenkinsfile", "echo 'x'", "docs/x", "y"));
        Files.createSymbolicLink(repo.getRoot().toPath().resolve("pipelines/docs"), Path.of("../docs"));
        repo.git("add", "-A");
        repo.git("commit", "--message=docs link");
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        ScanRecord r = scan();
        assertNotNull(j.jenkins.getItemByFullName("f/service-a", WorkflowJob.class), r.errors.toString());
        Path dir = repo.getRoot().toPath().resolve("pipelines/service-a");
        Files.delete(dir.resolve("Jenkinsfile"));
        Files.delete(dir);
        Files.createSymbolicLink(dir, Path.of("../docs"));
        repo.git("add", "-A");
        repo.git("commit", "--message=link");
        r = scan();
        assertNotNull(j.jenkins.getItemByFullName("f/service-a", WorkflowJob.class), "kept");
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("symbolic links are not followed")), r.errors.toString());
    }

    /** A script path Jenkins would expand is refused: the build would load another file than the one read. */
    @Test
    void expandableScriptPathIsRefused() throws Exception {
        String m = "version: 1\nfolders:\n  - path: f\n    pipelines:\n"
                + "      - {name: p, scriptPath: 'ci/$BUILD_NUMBER/Jenkinsfile'}\n";
        commit(Map.of(".jenkins/config.yaml", m, "ci/$BUILD_NUMBER/Jenkinsfile", "echo 'x'"));
        source(s -> {});
        ScanRecord r = scan();
        assertNull(j.jenkins.getItemByFullName("f/p"));
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("would be rewritten by Jenkins")), r.errors.toString());
    }

    /** A discovered directory replaced by a symbolic link is an error, never a removal. */
    @Test
    void wildcardDirectorySymlinkIsNotADeletion() throws Exception {
        String discovery = "version: 1\nfolders:\n  - path: f\n    discovery:\n"
                + "      - {pattern: 'pipelines/*/Jenkinsfile', nameStrategy: parentDirectory}\n";
        commit(Map.of(
                ".jenkins/config.yaml",
                discovery,
                "pipelines/a/Jenkinsfile",
                "echo 'x'",
                "real/Jenkinsfile",
                "echo 'y'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("f/a", WorkflowJob.class));
        Path dir = repo.getRoot().toPath().resolve("pipelines/a");
        Files.delete(dir.resolve("Jenkinsfile"));
        Files.delete(dir);
        Files.createSymbolicLink(dir, Path.of("../real"));
        repo.git("add", "-A");
        repo.git("commit", "--message=link");
        ScanRecord r = scan();
        assertNotNull(j.jenkins.getItemByFullName("f/a", WorkflowJob.class), "kept");
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("symbolic links are not followed")), r.errors.toString());
    }

    /** A duplicate stable id is rejected even when one of its Jenkinsfiles is missing. */
    @Test
    void duplicateIdWithAMissingJenkinsfile() throws Exception {
        String m = "version: 1\nfolders:\n  - path: f\n    pipelines:\n"
                + "      - {name: build, id: same, scriptPath: Missing}\n"
                + "      - {name: release, id: same, scriptPath: Jenkinsfile}\n";
        commit(Map.of(".jenkins/config.yaml", m, "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        ScanRecord r = scan();
        assertNull(j.jenkins.getItemByFullName("f/release"), r.actions.toString());
        assertTrue(
                r.errors.stream().anyMatch(e -> e.contains("duplicate stable id"))
                        || r.actions.toString().contains("duplicate stable id"),
                r.errors + " " + r.actions);
    }

    /** A manifest with an invalid UTF-8 byte is a read error, not an emptier manifest. */
    @Test
    void invalidUtf8ManifestKeepsJobs() throws Exception {
        String discovery = "version: 1\nfolders:\n  - path: f\n    discovery:\n"
                + "      - {pattern: 'pipelines/*/Jenkinsfile', nameStrategy: parentDirectory}\n";
        commit(Map.of(".jenkins/config.yaml", discovery, "pipelines/a/Jenkinsfile", "echo 'x'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("f/a", WorkflowJob.class));
        byte[] damaged = discovery.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        damaged[discovery.indexOf("pipelines/*")] = (byte) 0xff; // "\uFFFDipelines/*/..." would match nothing
        Files.write(repo.getRoot().toPath().resolve(".jenkins/config.yaml"), damaged);
        repo.git("add", "-A");
        repo.git("commit", "--message=damaged");
        ScanRecord r = scan();
        assertNotNull(j.jenkins.getItemByFullName("f/a", WorkflowJob.class), "kept");
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("not valid UTF-8")), r.errors.toString());
    }

    /** Splitting a folder into two entries by mistake rejects the manifest instead of deleting jobs. */
    @Test
    void duplicateFolderEntriesProtectJobs() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: team\n    pipelines:\n"
                        + "      - {name: build, scriptPath: Jenkinsfile}\n      - {name: deploy, scriptPath: Jenkinsfile}\n",
                "Jenkinsfile",
                "echo 'x'"));
        source(s -> s.setReconciliation(deleteOrphans()));
        scan();
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: team\n    pipelines:\n      - {name: build, scriptPath: Jenkinsfile}\n"
                        + "  - path: Team\n    pipelines:\n      - {name: deploy, scriptPath: Jenkinsfile}\n"));
        ScanRecord r = scan();
        assertNotNull(job("team/build"));
        assertNotNull(job("team/deploy"), r.actions.toString());
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("already declared")), r.errors.toString());
    }

    /** A copied managed job starts unmanaged and survives orphan deletion. */
    @Test
    void copiedJobIsNotAnOrphan() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "deploy", ""), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setReconciliation(policy(OrphanedJobAction.DELETE, AdoptionPolicy.NEVER)));
        scan();
        Folder team = j.jenkins.getItemByFullName("team", Folder.class);
        WorkflowJob copy = team.copy(job("team/deploy"), "deploy-debug");
        assertNull(copy.getProperty(ManagedJobProperty.class), "ownership cleared on the copy");
        copy.save(); // Jenkins holds builds of a copy until its configuration is saved once
        j.buildAndAssertSuccess(copy);
        ScanRecord r = scan();
        assertTrue(r.actions.stream().noneMatch(a -> a.contains("deploy-debug")), r.actions.toString());
        assertNotNull(job("team/deploy-debug"), r.actions.toString());
        assertNotNull(job("team/deploy").getProperty(ManagedJobProperty.class), "original still managed");
    }

    /** Adoptions: [] approves nothing, even when defaults approve the job; omitted inherits. */
    @Test
    void emptyAdoptionListDoesNotInherit() {
        io.jenkins.plugins.rjd.config.ReconciliationSettings base =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        base.setAdoptions(List.of(new io.jenkins.plugins.rjd.config.ExplicitAdoption("team/release", "app")));
        io.jenkins.plugins.rjd.config.ReconciliationSettings none =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        none.setAdoptions(List.of());
        assertTrue(io.jenkins.plugins.rjd.config.ReconciliationSettings.merge(none, base)
                .getAdoptions()
                .isEmpty());
        assertEquals(
                1,
                io.jenkins.plugins.rjd.config.ReconciliationSettings.merge(
                                new io.jenkins.plugins.rjd.config.ReconciliationSettings(), base)
                        .getAdoptions()
                        .size());
    }

    /** Failed disable (queued builds kept), successful retry, then removal of disabled: true. */
    @Test
    void failedDisableIsRolledBackAndRetried() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", ""), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob p = job("f/p");
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        disabled: true\n")));
        File dir = p.getRootDir();
        // two operator builds waiting in the queue, kept apart by their parameters
        p.addProperty(
                new hudson.model.ParametersDefinitionProperty(new hudson.model.StringParameterDefinition("X", "")));
        for (String x : new String[] {"1", "2"}) {
            assertNotNull(jenkins.model.ParameterizedJobMixIn.scheduleBuild2(
                    p, 3600, new hudson.model.ParametersAction(new hudson.model.StringParameterValue("X", x))));
        }
        assertEquals(2, j.jenkins.getQueue().getItems(p).size());
        assertTrue(dir.setWritable(false));
        try {
            ScanRecord r = ScanService.scan("local", null, false, "test"); // not scan(): the queue is not idle
            assertTrue(r.errors.stream().anyMatch(e -> e.contains("failed")), r.errors.toString());
            assertFalse(p.isDisabled(), "live flag rolled back");
            assertFalse(p.getProperty(ManagedJobProperty.class).disabledByPlugin);
            assertEquals(2, j.jenkins.getQueue().getItems(p).size(), "a failed disable keeps the queued builds");
        } finally {
            dir.setWritable(true);
        }
        ScanService.scan("local", null, false, "test");
        assertEquals(0, j.jenkins.getQueue().getItems(p).size(), "the saved disable cancels them all");
        assertTrue(p.isDisabled());
        assertTrue(p.getProperty(ManagedJobProperty.class).disabledByPlugin, "the retry owns the disable");
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "")));
        scan();
        assertFalse(p.isDisabled(), "re-enabled once disabled: true is removed");
    }

    /** A job redefined between planning and applying is not adopted. */
    @Test
    void adoptionIsRecheckedAtApplyTime() throws Exception {
        source(s -> s.setReconciliation(policy(OrphanedJobAction.DISABLE, AdoptionPolicy.MATCH_SCM)));
        Folder f = j.jenkins.createProject(Folder.class, "f");
        WorkflowJob existing = f.createProject(WorkflowJob.class, "p");
        scmDefinition(existing, repo.toString(), "master");
        Plan plan = plan(List.of(result(
                "app",
                List.of(new DesiredFolder("f", null, null, false)),
                List.of(desired("f/p", repo.toString(), "master")))));
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.ADOPT_JOB), plan.actions.toString());
        scmDefinition(existing, repo.toString(), "something-else"); // e.g. a seed job ran meanwhile
        List<String> failures = new Applier("local").apply(plan);
        assertNull(existing.getProperty(ManagedJobProperty.class), "not adopted");
        assertTrue(failures.stream().anyMatch(x -> x.contains("no longer adoptable")), failures.toString());
    }

    /** MATCH_SCM never adopts a job whose checkout builds another revision (here a pre-build merge). */
    @Test
    void matchScmRefusesCheckoutOptions() throws Exception {
        source(s -> s.setReconciliation(policy(OrphanedJobAction.DISABLE, AdoptionPolicy.MATCH_SCM)));
        Folder f = j.jenkins.createProject(Folder.class, "f");
        WorkflowJob existing = f.createProject(WorkflowJob.class, "p");
        existing.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(repo.toString(), "origin", null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("refs/heads/master")),
                        null,
                        null,
                        List.of(new hudson.plugins.git.extensions.impl.PreBuildMerge(
                                new hudson.plugins.git.UserMergeOptions(
                                        "origin",
                                        "other",
                                        "default",
                                        org.jenkinsci.plugins.gitclient.MergeCommand.GitPluginFastForwardMode.FF)))),
                "Jenkinsfile"));
        Plan plan = plan(List.of(result(
                "app",
                List.of(new DesiredFolder("f", null, null, false)),
                List.of(desired("f/p", repo.toString(), "master")))));
        assertTrue(
                plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.ADOPT_JOB), plan.actions.toString());
        assertTrue(
                plan.actions.stream()
                        .anyMatch(a -> a.type() == PlanAction.Type.CONFLICT
                                && a.detail().contains("checkout options")),
                plan.actions.toString());
    }

    /** A job adopted while already disabled, whose manifest says disabled: true, is disabled again once enabled. */
    @Test
    void manifestDisableIsReconciledOnAnAdoptedDisabledJob() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        disabled: true\n"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setReconciliation(policy(OrphanedJobAction.DISABLE, AdoptionPolicy.MATCH_SCM)));
        Folder f = j.jenkins.createProject(Folder.class, "f");
        WorkflowJob existing = f.createProject(WorkflowJob.class, "p");
        scmDefinition(existing, repo.toString(), "master");
        existing.makeDisabled(true);
        scan();
        ManagedJobProperty prop = existing.getProperty(ManagedJobProperty.class);
        assertNotNull(prop, "adopted");
        assertFalse(prop.disabledByPlugin, "the operator's disable is not claimed");
        existing.makeDisabled(false);
        ScanRecord r = scan();
        assertTrue(existing.isDisabled(), r.actions.toString());
    }

    /** A configuration save waits for the action in flight only: the next action sees it and stops. */
    @Test
    void configurationSaveLandsBetweenTwoActions() throws Exception {
        source(s -> {});
        Plan plan = plan(List.of(result("app", "f", "f/p")));
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        long generation = cfg.getGeneration();
        Thread saver = new Thread(() -> cfg.setMaxConcurrentPostSyncBuilds(3)); // a change, not a plain re-save
        List<String> failures = new Applier("local").apply(plan, () -> {
            if (saver.getState() == Thread.State.NEW) {
                saver.start();
                for (int i = 0; i < 500 && !RepositoryJobDiscoveryConfiguration.MUTATIONS.hasQueuedThread(saver); i++) {
                    java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
                }
            }
            return cfg.getGeneration() == generation;
        });
        saver.join(10_000);
        assertNotNull(j.jenkins.getItem("f"), "the action in flight completed");
        assertNull(job("f/p"), "the next one saw the save");
        assertTrue(failures.stream().anyMatch(x -> x.contains("configuration changed")), failures.toString());
    }

    /**
     * A job its owner no longer declares is an orphan even while another repository declares its path (a
     * conflict): a full scan and a scan of the owner alone agree.
     */
    @Test
    void otherRepositoryDeclarationDoesNotKeepAnOrphan() throws Exception {
        source(s -> {});
        Folder f = j.jenkins.createProject(Folder.class, "f");
        WorkflowJob job = f.createProject(WorkflowJob.class, "p");
        scmDefinition(job, repo.toString(), "master");
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = "a";
        prop.managedPath = "f/p";
        prop.seal(); // ownership as the plugin writes it
        job.addProperty(prop);
        var owner = new io.jenkins.plugins.rjd.resolve.RepositoryResult("local", "a");
        owner.status = io.jenkins.plugins.rjd.resolve.RepositoryResult.Status.OK; // removed its declaration
        Plan plan = plan(List.of(owner, result("b", "f", "f/p")));
        assertTrue(
                plan.actions.stream()
                        .anyMatch(a -> a.type() == PlanAction.Type.DISABLE_ORPHAN
                                && a.item().equals("f/p")),
                plan.actions.toString());
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT), plan.actions.toString());
    }

    /** A remote that differs only by ".git" is a different repository for adoption. */
    @Test
    void remoteSpellingsAreNotAliases() throws Exception {
        source(s -> s.setReconciliation(policy(OrphanedJobAction.DISABLE, AdoptionPolicy.MATCH_SCM)));
        Folder f = j.jenkins.createProject(Folder.class, "f");
        scmDefinition(f.createProject(WorkflowJob.class, "p"), "https://git.example.com/repos/app.git", "master");
        Plan plan = plan(List.of(result(
                "app",
                List.of(new DesiredFolder("f", null, null, false)),
                List.of(desired("f/p", "https://git.example.com/repos/app", "master")))));
        assertTrue(
                plan.actions.stream().noneMatch(a -> a.type() == PlanAction.Type.ADOPT_JOB), plan.actions.toString());
        assertTrue(plan.actions.stream().anyMatch(a -> a.type() == PlanAction.Type.CONFLICT));
    }

    /** An exact watch path is read directly, however large the rest of the repository. */
    @Test
    void literalWatchPathDoesNotWalkTheRepository() throws Exception {
        Map<String, String> files = new HashMap<>();
        files.put(".jenkins/config.yaml", job("f", "p", "        watchPaths: [pom.xml, '*.md']\n"));
        files.put("Jenkinsfile", "echo 'x'");
        files.put("pom.xml", "<project/>");
        files.put("README.md", "x");
        for (int i = 0; i < 40; i++) {
            files.put("vendor/lib" + i + "/file.txt", "x");
        }
        commit(files);
        source(s -> s.setScan(new ScanSettings(null, null, null, 20)));
        ScanRecord r = scan();
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        assertNotNull(job("f/p").getProperty(ManagedJobProperty.class).watchedFilesHash);
    }

    /** An older build still running after a newer one finished protects the job from deletion. */
    @Test
    void olderRunningBuildBlocksDeletion() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                job("f", "p"),
                "Jenkinsfile",
                "if (currentBuild.number == 1) { sleep 120 }\necho 'done'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        WorkflowJob p = job("f/p");
        WorkflowRun b1 = p.scheduleBuild2(0).waitForStart();
        j.waitForMessage("Sleeping for", b1);
        j.buildAndAssertSuccess(p); // build 2 finishes first
        assertTrue(b1.isBuilding());
        commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        try {
            assertNotNull(job("f/p"), r.actions.toString());
            assertTrue(r.actions.stream().anyMatch(a -> a.startsWith("MARK_ORPHAN f/p")), r.actions.toString());
            assertTrue(job("f/p").getProperty(ManagedJobProperty.class).orphaned, "kept, but marked");
        } finally {
            b1.doStop();
            j.waitForCompletion(b1);
        }
    }

    /** A kept orphan (KEEP) declared again unchanged keeps an operator's enable under REPORT. */
    @Test
    void returningKeptOrphanKeepsManualEnable() throws Exception {
        String declared = job("f", "p", "        disabled: true\n");
        commit(Map.of(".jenkins/config.yaml", declared, "Jenkinsfile", "echo 'x'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.KEEP);
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(rs));
        scan();
        WorkflowJob p = job("f/p");
        assertTrue(p.isDisabled());
        p.makeDisabled(false); // the operator's choice
        commit(Map.of(".jenkins/config.yaml", "version: 1\nfolders: []\n"));
        scan();
        assertTrue(p.getProperty(ManagedJobProperty.class).orphaned);
        commit(Map.of(".jenkins/config.yaml", declared));
        ScanRecord r = scan();
        assertFalse(p.getProperty(ManagedJobProperty.class).orphaned, r.actions.toString());
        assertFalse(p.isDisabled(), "manual enable kept: " + r.actions);
    }

    /** An orphan that became busy between planning and deleting is kept and marked, as a busy one at planning. */
    @Test
    void orphanBusyAtApplyIsMarked() throws Exception {
        String both = "version: 1\nfolders:\n  - path: f\n    pipelines:\n      - {name: p, scriptPath: Jenkinsfile}\n"
                + "      - {name: a, scriptPath: Jenkinsfile";
        commit(Map.of(".jenkins/config.yaml", both + "}\n", "Jenkinsfile", "echo 'x'"));
        source(s -> s.setReconciliation(deleteOrphans()));
        scan();
        WorkflowJob p = job("f/p");
        // f/a's update is applied before f/p's deletion (item order): a build of f/p is queued in between
        QueueOnSave.armed = true;
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: f\n    pipelines:\n"
                        + "      - {name: a, scriptPath: Jenkinsfile, description: changed}\n"));
        ScanRecord r = ScanService.scan("local", null, false, "test");
        try {
            assertTrue(r.actions.stream().anyMatch(a -> a.startsWith("DELETE_ORPHAN f/p")), r.actions.toString());
            assertNotNull(job("f/p"), "kept: " + r.errors);
            assertTrue(p.getProperty(ManagedJobProperty.class).orphaned, r.errors.toString());
        } finally {
            j.jenkins.getQueue().clear();
        }
    }

    @org.jvnet.hudson.test.TestExtension("orphanBusyAtApplyIsMarked")
    public static class QueueOnSave extends hudson.model.listeners.SaveableListener {
        static volatile boolean armed;

        @Override
        public void onChange(hudson.model.Saveable o, hudson.XmlFile file) {
            if (o instanceof WorkflowJob w && w.getFullName().equals("f/a") && armed) {
                armed = false;
                WorkflowJob p = (WorkflowJob) jenkins.model.Jenkins.get().getItemByFullName("f/p");
                p.scheduleBuild2(3600);
            }
        }
    }

    /** A copy that still carries ownership (cleanup not saved) is protected from orphan deletion. */
    @Test
    void copyWithLeftoverOwnershipIsProtected() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "deploy", ""), "Jenkinsfile", "echo 'x'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        Folder team = j.jenkins.getItemByFullName("team", Folder.class);
        WorkflowJob copy = team.createProject(WorkflowJob.class, "deploy-copy");
        // as if the copy listener's save had failed: the copy still has the original's ownership
        copy.addProperty(
                job("team/deploy").getProperty(ManagedJobProperty.class).copy());
        ScanRecord r = scan();
        assertNotNull(job("team/deploy-copy"), r.actions.toString());
        assertTrue(
                r.actions.stream().anyMatch(a -> a.contains("copied or moved from team/deploy")), r.actions.toString());
    }

    /** A job moved in Jenkins and declared at its new path still gets the orphan policy once it is dropped. */
    @Test
    void movedAndRedeclaredJobFollowsOrphanPolicy() throws Exception {
        // runs from "main": manifest commits on master leave its observed revision unchanged
        String onMain = "        branch: main\n";
        commit(Map.of(".jenkins/config.yaml", job("team", "deploy", onMain), "Jenkinsfile", "echo 'x'"));
        repo.git("branch", "main");
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        Folder other = j.jenkins.createProject(Folder.class, "other");
        hudson.model.Items.move(job("team/deploy"), other);
        commit(Map.of(".jenkins/config.yaml", job("other", "deploy", onMain)));
        scan();
        assertEquals("other/deploy", job("other/deploy").getProperty(ManagedJobProperty.class).managedPath);
        commit(Map.of(".jenkins/config.yaml", job("other", "build", onMain)));
        ScanRecord r = scan();
        assertNull(job("other/deploy"), r.actions.toString());
    }

    /** The job at a path planned for deletion was replaced by another repository's job: not deleted. */
    @Test
    void orphanActionRechecksTheFullOwner() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "deploy"), "Jenkinsfile", "echo 'x'"));
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setOrphanedJobAction(OrphanedJobAction.DELETE);
        source(s -> s.setReconciliation(rs));
        scan();
        Plan plan = new Plan();
        plan.actions.add(new PlanAction(
                PlanAction.Type.DELETE_ORPHAN,
                "team/deploy",
                "app",
                "no longer declared",
                null,
                null,
                List.of(),
                null));
        // meanwhile another repository's job of the same source took the path
        job("team/deploy").getProperty(ManagedJobProperty.class).repository = "other";
        List<String> failures = new Applier("local").apply(plan);
        assertNotNull(job("team/deploy"), failures.toString());
        assertTrue(failures.stream().anyMatch(f -> f.contains("ownership changed")), failures.toString());
    }

    /** A failed explicit adoption leaves the unmanaged job's definition untouched, in memory and on disk. */
    @Test
    void failedAdoptionLeavesTheJobUntouched() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        Folder f = j.jenkins.createProject(Folder.class, "f");
        WorkflowJob manual = f.createProject(WorkflowJob.class, "p");
        manual.setDefinition(new CpsFlowDefinition("echo 'manual'", true));
        manual.setDescription("operator job");
        manual.save();
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setAdoptionPolicy(AdoptionPolicy.EXPLICIT);
        rs.setAdoptions(List.of(new ExplicitAdoption("f/p", "app")));
        source(s -> s.setReconciliation(rs));
        File dir = manual.getRootDir();
        assertTrue(dir.setWritable(false));
        try {
            ScanRecord r = scan();
            assertTrue(r.errors.stream().anyMatch(e -> e.contains("ADOPT_JOB failed")), r.errors.toString());
        } finally {
            dir.setWritable(true);
        }
        assertNull(manual.getProperty(ManagedJobProperty.class));
        assertTrue(manual.getDefinition() instanceof CpsFlowDefinition, "definition restored in memory");
        assertEquals("operator job", manual.getDescription());
        String onDisk = manual.getConfigFile().asString();
        assertFalse(onDisk.contains("CpsScmFlowDefinition"), "nothing written to disk");
    }

    /** An adoption mapping names the Jenkins item: a manifest spelling that differs only in case still matches. */
    @Test
    void explicitAdoptionIgnoresCase() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        Folder f = j.jenkins.createProject(Folder.class, "F");
        WorkflowJob manual = f.createProject(WorkflowJob.class, "P");
        ReconciliationSettings rs = new ReconciliationSettings();
        rs.setAdoptionPolicy(AdoptionPolicy.EXPLICIT);
        rs.setAdoptions(List.of(new ExplicitAdoption("F/P", "app")));
        source(s -> s.setReconciliation(rs));
        ScanRecord r = scan();
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        assertNotNull(manual.getProperty(ManagedJobProperty.class), "adopted");
    }

    /** A case-only rename must not orphan (here: delete) the live job. */
    @Test
    void caseOnlyRenameKeepsTheJob() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team", "Deploy"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setReconciliation(deleteOrphans()));
        scan();
        WorkflowJob deploy = j.jenkins.getItemByFullName("team/Deploy", WorkflowJob.class);
        j.buildAndAssertSuccess(deploy);
        commit(Map.of(".jenkins/config.yaml", job("team", "deploy")));
        ScanRecord r = scan();
        assertNull(r.counts.get("DELETE_ORPHAN"), r.actions.toString());
        assertNotNull(j.jenkins.getItemByFullName("team/deploy", WorkflowJob.class));
        assertNotNull(deploy.getBuildByNumber(1), "history kept");
    }

    /** Narrowing destinations must stop lifecycle actions outside them. */
    @Test
    void narrowedDestinationsProtectJobs() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: team-a\n    pipelines:\n      - {name: x, scriptPath: Jenkinsfile}\n"
                        + "  - path: team-b\n    pipelines:\n      - {name: deploy, scriptPath: Jenkinsfile}\n",
                "Jenkinsfile",
                "echo 'x'"));
        source(s -> s.setReconciliation(deleteOrphans()));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("team-b/deploy"));
        commit(Map.of(".jenkins/config.yaml", job("team-a", "x")));
        source(s -> {
            s.setReconciliation(deleteOrphans());
            s.setTrust(new TrustSettings(null, null, List.of("team-a/**")));
        });
        ScanRecord r = scan();
        assertNotNull(j.jenkins.getItemByFullName("team-b/deploy"), r.actions.toString());
        assertTrue(r.actions.stream().anyMatch(a -> a.startsWith("RETAIN_ORPHAN team-b/deploy")), r.actions.toString());
    }

    /** A directory skipped for depth makes discovery fail instead of looking like a removal. */
    @Test
    void tooDeepTraversalProtectsJobs() throws Exception {
        String rule = "version: 1\nfolders:\n  - path: f\n    discovery:\n      - pattern: 'p/**/Jenkinsfile'\n";
        commit(Map.of(".jenkins/config.yaml", rule, "p/x/Jenkinsfile", "echo 'x'"));
        source(s -> s.setReconciliation(deleteOrphans()));
        scan();
        assertNotNull(j.jenkins.getItemByFullName("f/x"));
        StringBuilder deep = new StringBuilder("p");
        for (int i = 0; i < 34; i++) {
            deep.append("/d").append(i);
        }
        repo.git("rm", "-q", "p/x/Jenkinsfile");
        commit(Map.of(deep + "/x/Jenkinsfile", "echo 'x'"));
        ScanRecord r = scan();
        assertNotNull(j.jenkins.getItemByFullName("f/x"), r.actions.toString());
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("directory levels")), r.errors.toString());
        assertFalse(r.actions.stream().anyMatch(a -> a.startsWith("DELETE_ORPHAN")));
    }
}
