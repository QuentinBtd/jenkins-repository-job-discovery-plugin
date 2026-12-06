package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.hudson.plugins.folder.Folder;
import hudson.model.Action;
import hudson.model.Queue;
import io.jenkins.plugins.rjd.config.PostSyncSettings;
import io.jenkins.plugins.rjd.config.RetrySettings;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.Plan;
import io.jenkins.plugins.rjd.plan.PlanAction;
import io.jenkins.plugins.rjd.resolve.RepositoryResult;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import java.util.List;
import java.util.Map;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Ownership integrity, copies, operator retries, refused builds and submodules. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class AuditFixesTest extends LocalSourceTestBase {
    private WorkflowJob unmanaged() throws Exception {
        Folder f = j.jenkins.createProject(Folder.class, "f");
        WorkflowJob job = f.createProject(WorkflowJob.class, "p");
        scmDefinition(job, repo.toString(), "master");
        return job;
    }

    private static ManagedJobProperty owner(String repository) {
        ManagedJobProperty prop = new ManagedJobProperty();
        prop.source = "local";
        prop.repository = repository;
        prop.managedPath = "f/p";
        return prop;
    }

    /** Ownership written into config.xml by hand (anyone with Configure can) never gets a job deleted. */
    @Test
    void forgedOwnershipIsNotOwnership() throws Exception {
        source(s -> s.setReconciliation(deleteOrphans()));
        WorkflowJob job = unmanaged();
        ManagedJobProperty forged = owner("gone");
        job.addProperty(forged);
        RepositoryResult gone = new RepositoryResult("local", "gone");
        gone.status = RepositoryResult.Status.OK; // declares nothing
        Plan plan = plan(List.of(gone));
        assertTrue(plan.actions.stream().noneMatch(a -> a.item().equals("f/p")), plan.actions.toString());
        assertEquals(400, post("postSync?item=f/p"), "a forged property cannot drive a SYSTEM fetch");

        forged.seal(); // as the plugin writes it: now it is an orphan
        plan = plan(List.of(gone));
        assertTrue(
                plan.actions.stream()
                        .anyMatch(a -> a.type() == PlanAction.Type.DELETE_ORPHAN
                                && a.item().equals("f/p")),
                plan.actions.toString());

        forged.remote = "https://evil.example.com/x"; // edited after sealing: no longer ownership
        plan = plan(List.of(gone));
        assertTrue(plan.actions.stream().noneMatch(a -> a.item().equals("f/p")), plan.actions.toString());
    }

    /** No credentials and credentials whose ID is the text "null" are different seals. */
    @Test
    void sealIsTyped() {
        ManagedJobProperty a = owner("x");
        a.seal();
        a.credentialsId = "null";
        assertTrue(!a.isSealed());
    }

    /** The branch head for a retry is read with the job's own credentials, a folder's included. */
    @Test
    void headReadUsesTheJobsCredentials() throws Exception {
        WorkflowJob job = unmanaged();
        Folder f = (Folder) job.getParent();
        for (var store : com.cloudbees.plugins.credentials.CredentialsProvider.lookupStores(f)) {
            if (store.getContext() == f) {
                store.addCredentials(
                        com.cloudbees.plugins.credentials.domains.Domain.global(),
                        new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                "git",
                                null,
                                "u",
                                "p4ssw0rd-x"));
            }
        }
        assertNotNull(io.jenkins.plugins.rjd.scan.ScanService.checkoutCredentials(job, "git", "https://h/x"));
        assertNull(
                io.jenkins.plugins.rjd.scan.ScanService.checkoutCredentials(
                        j.jenkins.createProject(WorkflowJob.class, "top"), "git", "https://h/x"),
                "not visible outside the folder");
    }

    /** A job moved to another folder is not used for a credentialed read until a scan records its new path. */
    @Test
    void movedJobIsNotReadWithItsNewFoldersCredentials() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        Folder other = j.jenkins.createProject(Folder.class, "other");
        hudson.model.Items.move(job("f/p"), other);
        assertEquals(400, post("postSync?item=other/p"));
    }

    /** Under REPORT, a manifest change to another field never restores a manual edit. */
    @Test
    void unrelatedManifestChangeKeepsManualEdits() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                job("f", "p", "        description: from the manifest\n"),
                "Jenkinsfile",
                "echo 'x'"));
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(rs));
        scan();
        job("f/p").setDescription("edited by an operator");
        commit(Map.of(
                ".jenkins/config.yaml",
                job("f", "p", "        description: from the manifest\n        displayName: Renamed\n")));
        scan();
        assertEquals("Renamed", job("f/p").getDisplayName(), "what the manifest changed is applied");
        assertEquals("edited by an operator", job("f/p").getDescription(), "the manual edit stays");
    }

    /** Under REPORT, a folder's manual description stays when the manifest changes only its display name. */
    @Test
    void unrelatedFolderChangeKeepsManualEdits() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml", folderJob("f", "p", "    description: declared\n"), "Jenkinsfile", "echo 'x'"));
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(rs));
        scan();
        Folder f = j.jenkins.getItemByFullName("f", Folder.class);
        f.setDescription("edited by an operator");
        commit(Map.of(
                ".jenkins/config.yaml", folderJob("f", "p", "    description: declared\n    displayName: Team\n")));
        scan();
        assertEquals("Team", f.getDisplayName());
        assertEquals("edited by an operator", f.getDescription());
    }

    /** Under REPORT, an update that keeps an edited checkout plans its build as suppressed, as the apply does. */
    @Test
    void dryRunSuppressesABuildOfAKeptCheckout() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> {
            s.setReconciliation(rs);
            s.setPostSync(postSync(0, List.of("configurationChanged"), null));
            s.setTrust(trusted());
        });
        scan();
        j.waitUntilNoActivity();
        // the script path edited by hand; the manifest then changes only the description
        job("f/p")
                .setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                        ((org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition)
                                        job("f/p").getDefinition())
                                .getScm(),
                        "other.Jenkinsfile"));
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        description: changed\n")));
        ScanRecord dry = io.jenkins.plugins.rjd.scan.ScanService.dryRun("local", null);
        assertTrue(
                dry.actions.stream().anyMatch(a -> a.startsWith("POST_SYNC_SUPPRESSED f/p")), dry.actions.toString());
        assertTrue(dry.actions.stream().noneMatch(a -> a.startsWith("POST_SYNC f/p")), dry.actions.toString());
    }

    /** After the first build, the Jenkinsfile owns the parameters: one it removed is never re-added. */
    @Test
    void parametersAreBootstrappedOnlyBeforeTheFirstBuild() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "echo 'x'"));
        source(s -> {
            s.setPostSync(postSync(0, List.of("created", "configurationChanged"), null));
            s.setTrust(trusted());
        });
        scan();
        j.waitUntilNoActivity();
        WorkflowJob p = job("f/p");
        assertNotNull(p.getLastBuild());
        p.removeProperty(hudson.model.ParametersDefinitionProperty.class); // e.g. the Jenkinsfile dropped it
        commit(Map.of(".jenkins/config.yaml", withEnv("production")));
        ScanRecord r = scan();
        assertNull(p.getProperty(hudson.model.ParametersDefinitionProperty.class), "not re-added");
        p.getLastBuild().delete(); // a pruned history does not make the job new
        commit(Map.of(".jenkins/config.yaml", withEnv("staging")));
        scan();
        assertNull(p.getProperty(hudson.model.ParametersDefinitionProperty.class), "still not re-added");
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("BIND_ERROR")), r.errors.toString());
    }

    /** Under REPORT, a manifest change to one checkout field keeps an operator's edit of another. */
    @Test
    void checkoutFieldsAreMergedOneByOne() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setDriftPolicy(io.jenkins.plugins.rjd.config.DriftPolicy.REPORT);
        source(s -> s.setReconciliation(rs));
        scan();
        var scm = ((org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition)
                        job("f/p").getDefinition())
                .getScm();
        job("f/p")
                .setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(scm, "edited.Jenkinsfile"));
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        lightweight: false\n")));
        scan();
        var after = (org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition)
                job("f/p").getDefinition();
        assertEquals("edited.Jenkinsfile", after.getScriptPath(), "the operator's edit stays");
        assertTrue(!after.isLightweight(), "the manifest's change is applied");
    }

    /** A folder declared without metadata belongs to its declarer: another repository cannot take it over. */
    @Test
    void explicitEmptyFolderHasAnOwner() throws Exception {
        commit(Map.of(".jenkins/config.yaml", folderJob("team", "p", ""), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        var fp = j.jenkins
                .getItemByFullName("team", Folder.class)
                .getProperties()
                .get(io.jenkins.plugins.rjd.ownership.ManagedFolderProperty.class);
        assertEquals("local::app", fp.metadataOwner);
        assertEquals("team", fp.managedPath);
    }

    /** A rewritten checkout keeps the operator's workspace settings (extensions that cannot change the revision). */
    @Test
    void rewrittenCheckoutKeepsSafeExtensions() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        var def = (org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition)
                job("f/p").getDefinition();
        hudson.plugins.git.GitSCM git = (hudson.plugins.git.GitSCM) def.getScm();
        git.getExtensions().add(new hudson.plugins.git.extensions.impl.CleanBeforeCheckout());
        commit(Map.of(".jenkins/config.yaml", job("f", "p", "        lightweight: false\n")));
        scan();
        var after = (hudson.plugins.git.GitSCM) ((org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition)
                        job("f/p").getDefinition())
                .getScm();
        assertNotNull(after.getExtensions().get(hudson.plugins.git.extensions.impl.CleanBeforeCheckout.class));
    }

    /** A plugin-made folder nobody owns is claimed by an explicit declaration without metadata. */
    @Test
    void explicitEmptyDeclarationClaimsAnUnownedFolder() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("team/svc", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        var fp = j.jenkins
                .getItemByFullName("team", Folder.class)
                .getProperties()
                .get(io.jenkins.plugins.rjd.ownership.ManagedFolderProperty.class);
        assertNull(fp.metadataOwner, "an implicit parent stays unowned");
        commit(Map.of(".jenkins/config.yaml", folderJob("team", "p", "")));
        scan();
        assertEquals("local::app", fp.metadataOwner);
    }

    /** A queued retry is refused once the job's parameters differ from the queued ones, either way. */
    @Test
    void queuedParameterMustStillBeDefined() throws Exception {
        WorkflowJob job = unmanaged();
        var queued = new hudson.model.ParametersAction(new hudson.model.StringParameterValue("X", "1"));
        assertNotNull(io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.parametersChanged(job, queued));
        assertNull(io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.parametersChanged(job, null));
        job.addProperty(
                new hudson.model.ParametersDefinitionProperty(new hudson.model.StringParameterDefinition("X", "")));
        assertNull(io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.parametersChanged(job, queued));
        assertNotNull(
                io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.parametersChanged(job, null),
                "a parameter added while a retry without parameters waits");
        job.removeProperty(hudson.model.ParametersDefinitionProperty.class);
        job.addProperty(new hudson.model.ParametersDefinitionProperty(
                new hudson.model.ChoiceParameterDefinition("X", new String[] {"2"}, null)));
        assertNotNull(
                io.jenkins.plugins.rjd.postsync.ApprovedDefinitionDispatcher.parametersChanged(job, queued),
                "a choice removed while the build waits");
    }

    /** A declaration without metadata competes like any other: the outcome never depends on scan order. */
    @Test
    void emptyDeclarationCompetesForANewFolder() throws Exception {
        source(s -> {});
        RepositoryResult a = result(
                "a", List.of(new io.jenkins.plugins.rjd.resolve.DesiredFolder("team", null, null, true)), List.of());
        RepositoryResult b = result(
                "b", List.of(new io.jenkins.plugins.rjd.resolve.DesiredFolder("team", null, "Team", true)), List.of());
        Plan plan = plan(List.of(a, b));
        assertTrue(
                plan.actions.stream()
                        .anyMatch(x ->
                                x.type() == PlanAction.Type.CONFLICT && x.item().equals("team")),
                plan.actions.toString());
    }

    /** A folder moved in Jenkins and declared at its new path by its owner records that path. */
    @Test
    void movedFolderRecordsItsNewPath() throws Exception {
        commit(Map.of(
                ".jenkins/config.yaml",
                folderJob("team/builds", "p", "    description: d\n"),
                "Jenkinsfile",
                "echo 'x'"));
        source(s -> {});
        scan();
        Folder infra = j.jenkins.createProject(Folder.class, "infra");
        Folder builds = j.jenkins.getItemByFullName("team/builds", Folder.class);
        hudson.model.Items.move(builds, infra);
        commit(Map.of(".jenkins/config.yaml", folderJob("infra/builds", "p", "    description: d\n")));
        scan();
        var fp = j.jenkins
                .getItemByFullName("infra/builds", Folder.class)
                .getProperties()
                .get(io.jenkins.plugins.rjd.ownership.ManagedFolderProperty.class);
        assertEquals("infra/builds", fp.managedPath);
    }

    /** A job under a folder this plan creates is checked against the spelling the folder will have. */
    @Test
    void plannedFolderSpellingDecidesDestinations() throws Exception {
        source(s -> s.setTrust(
                new io.jenkins.plugins.rjd.config.TrustSettings(true, List.of("master"), List.of("Team", "team/**"))));
        RepositoryResult a = result(
                "a", List.of(new io.jenkins.plugins.rjd.resolve.DesiredFolder("Team", null, null, true)), List.of());
        RepositoryResult b = result(
                "b",
                List.of(new io.jenkins.plugins.rjd.resolve.DesiredFolder("team", null, null, false)),
                List.of(desired("team/build", repo.toString(), "master")));
        Plan plan = plan(List.of(a, b));
        assertTrue(
                plan.actions.stream().noneMatch(x -> x.type() == PlanAction.Type.CREATE_JOB),
                "Team/build is outside the destinations: " + plan.actions);
    }

    /** A job restored from another controller (its seal does not verify here) is never written by a listener. */
    @Test
    void brokenSealIsNotWrittenByListeners() throws Exception {
        WorkflowJob job = unmanaged();
        job.addProperty(
                new hudson.model.ParametersDefinitionProperty(new hudson.model.StringParameterDefinition("X", "")));
        ManagedJobProperty restored = owner("app");
        restored.bootstrappedParameters.add("X"); // as recorded on the other controller
        job.addProperty(restored);
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition("echo 'x'", true));
        j.buildAndAssertSuccess(job);
        assertNotNull(
                job.getProperty(hudson.model.ParametersDefinitionProperty.class).getParameterDefinition("X"));
    }

    /** An operator's retry is recorded as an operator's build: turning post-sync off does not cancel it. */
    @Test
    void operatorRetryIsManual() throws Exception {
        commit(Map.of(".jenkins/config.yaml", withEnv("staging"), "Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setEvents(List.of("created"));
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(1);
        ps.setRetry(retry);
        source(s -> {
            s.setPostSync(ps);
            s.setTrust(new TrustSettings(true, List.of("master"), List.of("**")));
        });
        scan();
        WorkflowJob p = job("f/p");
        assertEquals(PostSyncState.Status.FAILURE, p.getProperty(ManagedJobProperty.class).postSync.status);
        assertEquals(200, retry());
        assertTrue(p.getProperty(ManagedJobProperty.class).postSync.reasons.contains("manual"));
    }

    /** A recorded plain-HTTP checkout (e.g. saved before the upgrade) is never read; a repaired live one runs. */
    @Test
    void repairedCheckoutIsPostSynced() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob job = job("f/p");
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        p.remote = "http://127.0.0.1:9/app.git";
        p.credentialsId = "creds";
        p.seal();
        job.save();
        // a recorded plain-HTTP remote is never read; the live checkout, repaired, is what runs: allowed
        assertEquals(200, post("postSync?item=f/p"));
        j.waitUntilNoActivity();
        assertNotNull(job.getLastBuild());
    }

    /** The live checkout is what runs: an operator's plain-HTTP edit kept under REPORT is refused too. */
    @Test
    void plainHttpLiveCheckoutIsNeverPostSynced() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        WorkflowJob job = job("f/p");
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        // a second remote: no longer a checkout ScmFields reads, still checked
                        List.of(
                                new hudson.plugins.git.UserRemoteConfig(
                                        "https://example.invalid/app.git", "upstream", null, "creds"),
                                new hudson.plugins.git.UserRemoteConfig(
                                        "http://127.0.0.1:9/app.git", null, null, "creds")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertEquals(409, post("postSync?item=f/p"));
        assertEquals(0, j.jenkins.getQueue().getItems().length);
        assertNull(job.getLastBuild());
        // a blank remote with credentials cannot be checked: refused as well
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig("", null, null, "creds")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertEquals(409, post("postSync?item=f/p"));
        // a subclass of the Pipeline-from-SCM definition still checks out its SCM: checked too
        job.setDefinition(new EditedDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "http://127.0.0.1:9/app.git", null, null, "creds")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertEquals(409, post("postSync?item=f/p"));
        assertNull(job.getLastBuild());
        // a variable may expand to http:// at checkout: refused as well
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig("${REMOTE}/app.git", null, null, "creds")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertEquals(409, post("postSync?item=f/p"));
        assertNull(job.getLastBuild());
    }

    /** A variable confined to the path of a fixed https:// host is checked like any remote. */
    @Test
    void variableInAFixedHttpsPathIsAllowed() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "vars");
        for (Map.Entry<String, Boolean> e : Map.of(
                        "https://git.example.com/team/${PROJECT}.git", false,
                        "git@github.com:acme/${PROJECT}.git", false,
                        "build-host:team/${PROJECT}.git", false,
                        "https:${X}", true,
                        "git@${HOST}:acme/app.git", true,
                        "${REMOTE}/app.git", true,
                        "https://${HOST}/app.git", true,
                        "http://git.example.com/team/${PROJECT}.git", true,
                        "http://u:p@127.0.0.1:9/app.git", true)
                .entrySet()) {
            job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                    new hudson.plugins.git.GitSCM(
                            List.of(new hudson.plugins.git.UserRemoteConfig(e.getKey(), null, null, "creds")),
                            List.of(new hudson.plugins.git.BranchSpec("*/master")),
                            null,
                            null,
                            List.of()),
                    "Jenkinsfile"));
            assertEquals(e.getValue(), io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job) != null, e.getKey());
        }
        // a subclass of the YAML Pipeline-from-SCM definition checks out its SCM too: checked
        job.setDefinition(new EditedYaml(
                "p.yaml",
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig("http://127.0.0.1:9/app.git", null, null, "c")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                false));
        assertTrue(io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job) != null);
        // a variable supplying the whole URL, without a credentials ID: it may hold a password, refused as well
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig("${REMOTE}", null, null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertTrue(io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job) != null);
        // a password after a variable scheme, without a credentials ID: refused as well
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "${S}://u:p@git.example.com/app.git", null, null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertTrue(io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job) != null);
        // an anonymous plain-HTTP remote whose path holds "name:tag@": no password sent, allowed
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "http://git.example/team/build:release@v2.git", null, null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        org.junit.jupiter.api.Assertions.assertFalse(io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job) != null);
        // an https:// remote whose credentials go to submodules too: their URLs cannot be checked, refused
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "https://git.example.com/app.git", null, null, "c")),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of(new hudson.plugins.git.extensions.impl.SubmoduleOption(
                                false, false, false, null, null, true))),
                "Jenkinsfile"));
        String why = io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job);
        assertTrue(why != null && why.contains("submodules"), why);
        // a password in a plain-HTTP URL, without a credentials ID: refused as well
        job.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(
                                "http://u:p@127.0.0.1:9/app.git", null, null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("*/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        assertTrue(io.jenkins.plugins.rjd.plan.Applier.unsafeCheckout(job) != null);
    }

    /** An operator's own definition built on the YAML Pipeline-from-SCM one. */
    public static class EditedYaml extends io.jenkins.plugins.pipeline.PipelineAsYamlScmFlowDefinition {
        public EditedYaml(String path, hudson.scm.SCM scm, boolean lightweight) {
            super(path, scm, lightweight);
        }
    }

    /** An operator's own definition built on Pipeline-from-SCM. */
    public static class EditedDefinition extends org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition {
        public EditedDefinition(hudson.scm.SCM scm, String scriptPath) {
            super(scm, scriptPath);
        }
    }

    /** A build the queue refuses is reported, not shown as queued. */
    @Test
    void refusedBuildIsReported() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> {});
        scan();
        Veto.on = true;
        try {
            assertEquals(409, post("postSync?item=f/p"));
            assertEquals(
                    PostSyncState.Status.REFUSED, job("f/p").getProperty(ManagedJobProperty.class).postSync.status);
        } finally {
            Veto.on = false;
        }
    }

    @TestExtension("refusedBuildIsReported")
    public static class Veto extends Queue.QueueDecisionHandler {
        static volatile boolean on;

        @Override
        public boolean shouldSchedule(Queue.Task p, List<Action> actions) {
            return !on;
        }
    }

    /** A submodule is another repository: discovery walks past it instead of failing the rule. */
    @Test
    void submodulesDoNotFailDiscovery(@org.junit.jupiter.api.io.TempDir java.nio.file.Path other) throws Exception {
        git(other, "init", "-q", "-b", "master");
        java.nio.file.Files.writeString(other.resolve("Jenkinsfile"), "echo 'other'");
        git(other, "add", "-A");
        git(other, "commit", "-q", "-m", "x");
        repo.git("-c", "protocol.file.allow=always", "submodule", "add", other.toString(), "vendor/lib");
        commit(Map.of(
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: f\n    discovery:\n"
                        + "      - {pattern: '**/Jenkinsfile', nameStrategy: parentDirectory}\n",
                "app/Jenkinsfile",
                "echo 'x'"));
        source(s -> {});
        ScanRecord r = scan();
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        assertNotNull(job("f/app"));
        assertNull(job("f/lib"), "nothing is read inside the submodule");
    }
}
