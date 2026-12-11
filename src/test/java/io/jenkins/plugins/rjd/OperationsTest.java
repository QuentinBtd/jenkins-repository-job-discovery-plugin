package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.wangyin.parameter.WHideParameterDefinition;
import hudson.model.BooleanParameterValue;
import hudson.model.ChoiceParameterDefinition;
import hudson.model.Item;
import hudson.model.ParameterValue;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import hudson.plugins.git.GitSCM;
import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.PostSyncSettings;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.RepositorySelection;
import io.jenkins.plugins.rjd.config.RetrySettings;
import io.jenkins.plugins.rjd.config.SelectionMode;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.postsync.ParameterBinder;
import io.jenkins.plugins.rjd.postsync.RepositorySyncCause;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import io.jenkins.plugins.rjd.scm.ProviderRegistry;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import jenkins.plugins.git.GitSampleRepoRule;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class OperationsTest {
    JenkinsRule j;
    GitSampleRepoRule repo;

    @BeforeEach
    void setUp(JenkinsRule j, GitSampleRepoRule repo) throws Exception {
        this.j = j;
        this.repo = repo;
        GitSCM.ALLOW_LOCAL_CHECKOUT = true;
        repo.init();
        repo.git("checkout", "-B", "master");
    }

    void manifest(String yaml, Map<String, String> files) throws Exception {
        repo.write(".jenkins/config.yaml", yaml);
        for (Map.Entry<String, String> f : files.entrySet()) {
            repo.write(f.getKey(), f.getValue());
        }
        repo.git("add", ".");
        repo.git("commit", "--message=update");
    }

    DiscoverySource source(PostSyncSettings ps) {
        DiscoverySource s = new DiscoverySource("local", "git");
        s.setConfigBranch("master");
        s.setRemotes(List.of(new GitRemote("app", repo.toString())));
        s.setTrust(new TrustSettings(true, List.of("**"), List.of("**")));
        s.setPostSync(ps);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        return s;
    }

    static final String ONE_JOB =
            "version: 1\nfolders:\n  - path: f\n    pipelines:\n      - name: p\n        scriptPath: Jenkinsfile\n";

    @Test
    void jcascRoundTripAndValidation() throws Exception {
        ConfigurationAsCode.get()
                .configure(
                        Path.of("examples/jcasc/jenkins.yaml").toAbsolutePath().toString());
        RepositoryJobDiscoveryConfiguration cfg = RepositoryJobDiscoveryConfiguration.get();
        assertEquals(3, cfg.getSources().size());
        DiscoverySource g = cfg.getSource("internal-gerrit");
        assertEquals(SelectionMode.ALL, g.getRepositories().getMode());
        assertEquals("ssh://jenkins@gerrit.example.com:29418/${repository}", g.getCheckoutUrlTemplate());
        assertEquals("true", g.getPostSync().getParameters().get(0).getValue());
        assertEquals(
                "H * * * *",
                cfg.effective(cfg.getSource("legacy-gerrit")).scan().getCron());
        assertEquals(60, cfg.effective(cfg.getSource("legacy-gerrit")).scan().getTimeoutSeconds(), "inherited default");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String exported = out.toString(StandardCharsets.UTF_8);
        assertTrue(exported.contains("repositoryJobDiscovery"), exported);
        assertTrue(exported.contains("gerrit-ssh-jenkins"));
        // re-applying the export is stable
        Path tmp = java.nio.file.Files.createTempFile("casc", ".yaml");
        java.nio.file.Files.writeString(tmp, exported);
        ConfigurationAsCode.get().configure(tmp.toString());
        assertEquals(3, RepositoryJobDiscoveryConfiguration.get().getSources().size());

        // invalid configuration is rejected up front with a field-specific error
        DiscoverySource bad = new DiscoverySource("bad", "git");
        bad.setRepositories(new RepositorySelection(SelectionMode.REGEX, List.of("("), List.of()));
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setSources(List.of(bad)));
        assertTrue(e.getMessage().contains("repositories.includes[0]: invalid regex"), e.getMessage());
        assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get()
                        .setSources(List.of(new DiscoverySource("dup", "git"), new DiscoverySource("dup", "git"))));
        // a filter the provider cannot apply is refused when saved, as every scan would refuse the source
        List<String> before = RepositoryJobDiscoveryConfiguration.get().getSources().stream()
                .map(DiscoverySource::getName)
                .toList();
        DiscoverySource forks = new DiscoverySource("forks", "git");
        forks.getRepositories().setIncludeForks(true);
        e = assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setSources(List.of(forks)));
        assertTrue(e.getMessage().contains("includeForks is not supported"), e.getMessage());
        assertEquals(
                before,
                RepositoryJobDiscoveryConfiguration.get().getSources().stream()
                        .map(DiscoverySource::getName)
                        .toList());
    }

    @Test
    void absentOptionalProviderIsReported() throws Exception {
        assertNull(ProviderRegistry.availability("gerrit"));
        assertNull(ProviderRegistry.availability("bitbucket"));
        assertTrue(ProviderRegistry.availability("svn").contains("unknown provider type"));
        // every optional provider plugin is a test dependency: simulate one whose adapter did not load
        hudson.ExtensionList.lookup(io.jenkins.plugins.rjd.scm.ProviderAdapter.class)
                .remove(io.jenkins.plugins.rjd.scm.ProviderAdapter.forType("gitea"));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(new DiscoverySource("gt", "gitea")));
        ScanRecord r = ScanService.scan("gt", null, false, "test");
        assertEquals("FAILURE", r.outcome);
        // installed but not loaded: the log has the cause, the plugin installer does not
        assertTrue(r.errors.get(0).contains("adapter did not load"), r.errors.toString());
    }

    @Test
    void disabledPluginDoesNothing() throws Exception {
        manifest(ONE_JOB, Map.of("Jenkinsfile", "echo 'x'"));
        source(null);
        RepositoryJobDiscoveryConfiguration.get().setEnabled(false);
        assertEquals("DISABLED", ScanService.scan("local", null, false, "test").outcome);
        assertNull(j.jenkins.getItem("f"));
    }

    @Test
    void symlinksAndTraversalAreRejected() throws Exception {
        manifest(ONE_JOB.replace("Jenkinsfile", "link/Jenkinsfile"), Map.of("real/Jenkinsfile", "echo 'x'"));
        java.nio.file.Files.createSymbolicLink(repo.getRoot().toPath().resolve("link"), Path.of("real"));
        repo.git("add", ".");
        repo.git("commit", "--message=link");
        source(null);
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("symbolic links are not followed")), r.errors.toString());
        assertNull(j.jenkins.getItemByFullName("f/p"));
    }

    @Test
    void managementPageRequiresAdminPostAndCrumb() throws Exception {
        manifest(ONE_JOB, Map.of("Jenkinsfile", "echo 'x'"));
        source(null);
        ScanService.scan("local", null, false, "test");
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(jenkins.model.Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(jenkins.model.Jenkins.READ, Item.READ)
                .everywhere()
                .to("reader"));

        JenkinsRule.WebClient admin = j.createWebClient().login("admin");
        String page =
                admin.goTo("manage/repository-job-discovery/").getWebResponse().getContentAsString();
        assertTrue(page.contains("f/p"));

        JenkinsRule.WebClient reader = j.createWebClient().login("reader");
        reader.setThrowExceptionOnFailingStatusCode(false);
        assertEquals(
                403,
                reader.goTo("manage/repository-job-discovery/").getWebResponse().getStatusCode());
        assertEquals(
                403,
                reader.getPage(post("manage/repository-job-discovery/scan"))
                        .getWebResponse()
                        .getStatusCode());
        assertEquals(
                403,
                reader.getPage(post("manage/repository-job-discovery/postSync?item=f/p"))
                        .getWebResponse()
                        .getStatusCode());

        admin.setThrowExceptionOnFailingStatusCode(false);
        assertEquals(
                405,
                admin.goTo("manage/repository-job-discovery/scan")
                        .getWebResponse()
                        .getStatusCode(),
                "GET refused");
        // a POST without a crumb is rejected by Jenkins' CSRF protection
        assertEquals(
                403,
                admin.getPage(post("manage/repository-job-discovery/scan"))
                        .getWebResponse()
                        .getStatusCode());
        assertEquals(
                200,
                admin.getPage(admin.addCrumb(post("manage/repository-job-discovery/scan?dryRun=true")))
                        .getWebResponse()
                        .getStatusCode());
    }

    WebRequest post(String path) throws Exception {
        return new WebRequest(new java.net.URL(j.getURL(), path), HttpMethod.POST);
    }

    /** Releasing the bootstrap keeps an adopted job's own parameters next to the Jenkinsfile's. */
    @Test
    void bootstrapReleaseKeepsTheOperatorsParameters() throws Exception {
        manifest(
                ONE_JOB,
                Map.of(
                        "Jenkinsfile",
                        "properties([parameters([booleanParam(name: 'updatePipelineOnly', defaultValue: false,"
                                + " description: 'from Jenkinsfile')])])\n"
                                + "echo \"updatePipelineOnly=${params.updatePipelineOnly}\""));
        com.cloudbees.hudson.plugins.folder.Folder f =
                j.jenkins.createProject(com.cloudbees.hudson.plugins.folder.Folder.class, "f");
        WorkflowJob p = f.createProject(WorkflowJob.class, "p");
        p.setDefinition(new org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition(
                new hudson.plugins.git.GitSCM(
                        List.of(new hudson.plugins.git.UserRemoteConfig(repo.toString(), "origin", null, null)),
                        List.of(new hudson.plugins.git.BranchSpec("refs/heads/master")),
                        null,
                        null,
                        List.of()),
                "Jenkinsfile"));
        p.addProperty(new ParametersDefinitionProperty(new hudson.model.StringParameterDefinition("REGION", "eu")));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setParameters(List.of(new io.jenkins.plugins.rjd.config.PostSyncParameter("updatePipelineOnly", "true")));
        DiscoverySource s = source(ps);
        io.jenkins.plugins.rjd.config.ReconciliationSettings rs =
                new io.jenkins.plugins.rjd.config.ReconciliationSettings();
        rs.setAdoptionPolicy(io.jenkins.plugins.rjd.config.AdoptionPolicy.MATCH_SCM);
        s.setReconciliation(rs);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        ScanService.scan("local", null, false, "test");
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertTrue(prop != null, "adopted");
        io.jenkins.plugins.rjd.postsync.PostSyncService.schedule(
                p,
                prop,
                new io.jenkins.plugins.rjd.postsync.PostSyncService.Request(
                        "local",
                        "app",
                        "master",
                        prop.executionRevision,
                        List.of("manual"),
                        "first",
                        Map.of("updatePipelineOnly", true),
                        0,
                        null,
                        false,
                        null));
        j.waitUntilNoActivity();
        j.assertLogContains("updatePipelineOnly=true", p.getBuildByNumber(1));
        List<ParametersDefinitionProperty> pdps = p.getAllProperties().stream()
                .filter(x -> x instanceof ParametersDefinitionProperty)
                .map(x -> (ParametersDefinitionProperty) x)
                .toList();
        assertEquals(1, pdps.size(), pdps.toString());
        assertEquals(
                "from Jenkinsfile",
                pdps.get(0).getParameterDefinition("updatePipelineOnly").getDescription());
        assertTrue(pdps.get(0).getParameterDefinition("REGION") != null, "the operator's parameter is kept");
        assertTrue(prop.bootstrappedParameters.isEmpty());
    }

    @Test
    void scriptedPropertiesStepTakesOverBootstrap() throws Exception {
        manifest(
                ONE_JOB,
                Map.of(
                        "Jenkinsfile",
                        "properties([parameters([booleanParam(name: 'updatePipelineOnly', defaultValue: false,"
                                + " description: 'from Jenkinsfile')])])\n"
                                + "echo \"updatePipelineOnly=${params.updatePipelineOnly}\""));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setParameters(List.of(new io.jenkins.plugins.rjd.config.PostSyncParameter("updatePipelineOnly", "true")));
        source(ps);
        ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        j.assertLogContains("updatePipelineOnly=true", p.getBuildByNumber(1));
        List<ParametersDefinitionProperty> pdps = p.getAllProperties().stream()
                .filter(x -> x instanceof ParametersDefinitionProperty)
                .map(x -> (ParametersDefinitionProperty) x)
                .toList();
        assertEquals(1, pdps.size());
        assertEquals(
                "from Jenkinsfile",
                pdps.get(0).getParameterDefinition("updatePipelineOnly").getDescription());
        assertTrue(
                p.getProperty(ManagedJobProperty.class).bootstrappedParameters.isEmpty());
    }

    @Test
    void failedPostSyncRetriesWithoutReapplying() throws Exception {
        manifest(ONE_JOB, Map.of("Jenkinsfile", "error 'boom'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        RetrySettings retry = new RetrySettings();
        retry.setMaxAttempts(2);
        retry.setDelay(0);
        ps.setRetry(retry);
        source(ps);
        ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.FAILURE, prop.postSync.status);
        String applied = prop.lastAppliedHash;
        long saved = prop.lastAppliedMillis;

        ScanRecord r = ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        assertEquals(1L, r.counts.get("POST_SYNC_RETRY"));
        assertNull(r.counts.get("UPDATE_JOB"));
        assertEquals(saved, prop.lastAppliedMillis, "job configuration not reapplied");
        assertEquals(applied, prop.lastAppliedHash);
        assertEquals(2, p.getLastBuild().getNumber());
        assertEquals(
                p.getBuildByNumber(1).getCause(RepositorySyncCause.class).getIntentId(),
                p.getBuildByNumber(2).getCause(RepositorySyncCause.class).getIntentId());

        ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        assertEquals(2, p.getLastBuild().getNumber(), "bounded by maxAttempts");
    }

    @Test
    void recoversIntentAfterInterruptionBetweenEnqueueAndSave() throws Exception {
        manifest(ONE_JOB, Map.of("Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setQuietPeriod(3600); // stays queued
        source(ps);
        ScanService.scan("local", null, false, "test");
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        ManagedJobProperty prop = p.getProperty(ManagedJobProperty.class);
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status);
        // simulate a controller stop right after enqueue, before the queue id was saved
        prop.postSync.status = PostSyncState.Status.SCHEDULING;
        prop.postSync.queueId = -1;
        p.save();
        ScanRecord r = ScanService.scan("local", null, false, "test");
        assertNull(r.counts.get("POST_SYNC"), r.actions.toString());
        assertEquals(PostSyncState.Status.QUEUED, prop.postSync.status);
        assertEquals(1, j.jenkins.getQueue().getItems(p).size(), "no duplicate");
        j.jenkins.getQueue().cancel(p);
        // recorded off the queue lock, shortly after the cancellation
        for (int i = 0; i < 100 && prop.postSync.status != PostSyncState.Status.CANCELLED; i++) {
            Thread.sleep(50);
        }
        assertEquals(PostSyncState.Status.CANCELLED, prop.postSync.status);
    }

    @Test
    void overlappingScansAreSerialized() throws Exception {
        manifest(ONE_JOB, Map.of("Jenkinsfile", "echo 'x'"));
        source(null);
        List<CompletableFuture<ScanRecord>> fs = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) {
            fs.add(CompletableFuture.supplyAsync(() -> {
                try {
                    return ScanService.scan("local", null, false, "test");
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        long created = fs.stream()
                .map(CompletableFuture::join)
                .filter(r -> r != null && r.counts.containsKey("CREATE_JOB"))
                .count();
        assertTrue(created <= 1);
        ScanService.scan("local", null, false, "test");
        assertEquals(
                1,
                j.jenkins
                        .getItemByFullName("f", com.cloudbees.hudson.plugins.folder.Folder.class)
                        .getItems()
                        .size());
    }

    @Test
    void parameterConversion() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "params");
        job.addProperty(new ParametersDefinitionProperty(
                new StringParameterDefinition("s", "d"),
                new ChoiceParameterDefinition("c", new String[] {"a", "b"}, null),
                new WHideParameterDefinition("updatePipelineOnly", "false", null)));
        List<ParameterValue> v = ParameterBinder.bind(job, Map.of("s", 1.50, "c", "b", "updatePipelineOnly", true));
        assertEquals(new StringParameterValue("s", "1.5"), v.get(0));
        assertEquals("b", v.get(1).getValue());
        assertTrue(v.get(2) instanceof StringParameterValue, "hidden parameter bound as string value");
        assertEquals("true", v.get(2).getValue());
        assertThrows(ParameterBinder.BindException.class, () -> ParameterBinder.bind(job, Map.of("c", "z")));
        assertThrows(ParameterBinder.BindException.class, () -> ParameterBinder.bind(job, Map.of("undefined", true)));

        WorkflowJob b = j.createProject(WorkflowJob.class, "bool");
        assertEquals(
                List.of("updatePipelineOnly"), ParameterBinder.bootstrap(b, Map.of("updatePipelineOnly", true), null));
        assertEquals(
                new BooleanParameterValue("updatePipelineOnly", true),
                ParameterBinder.bind(b, Map.of("updatePipelineOnly", "true")).get(0));
        assertThrows(
                ParameterBinder.BindException.class, () -> ParameterBinder.bind(b, Map.of("updatePipelineOnly", 1)));
        assertTrue(
                ParameterBinder.bootstrap(b, Map.of("updatePipelineOnly", true), null)
                        .isEmpty(),
                "no clobbering");
    }

    @Test
    void hiddenParameterMigrationWorksInPipelineSyntax() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class, "legacy");
        job.setDefinition(new CpsFlowDefinition(
                "properties([parameters([hidden(name: 'updatePipelineOnly', defaultValue: 'false')])])\n"
                        + "echo \"updatePipelineOnly=${params.updatePipelineOnly}\"",
                true));
        j.buildAndAssertSuccess(job);
        assertNotNull(job.getProperty(ParametersDefinitionProperty.class).getParameterDefinition("updatePipelineOnly"));
        List<ParameterValue> v = ParameterBinder.bind(job, Map.of("updatePipelineOnly", true));
        WorkflowRun r = j.assertBuildStatusSuccess(job.scheduleBuild2(0, new hudson.model.ParametersAction(v)));
        j.assertLogContains("updatePipelineOnly=true", r);
        assertFalse(
                r.getAction(hudson.model.ParametersAction.class).getParameters().isEmpty());
    }

    @Test
    void secretsAreNotExposed() throws Exception {
        manifest(ONE_JOB, Map.of("Jenkinsfile", "echo 'x'"));
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setParameters(List.of(new io.jenkins.plugins.rjd.config.PostSyncParameter("token", "s3cr3t-value")));
        source(ps);
        ScanRecord r = ScanService.scan("local", null, false, "test");
        j.waitUntilNoActivity();
        WorkflowJob p = j.jenkins.getItemByFullName("f/p", WorkflowJob.class);
        String desc = p.getBuildByNumber(1).getCause(RepositorySyncCause.class).getShortDescription();
        assertFalse(desc.contains("s3cr3t"));
        assertFalse(String.join("\n", r.actions).contains("s3cr3t"));
        String page = j.createWebClient()
                .goTo("manage/repository-job-discovery/")
                .getWebResponse()
                .getContentAsString();
        assertFalse(page.contains("s3cr3t"));
    }

    /** The managed jobs table is filtered by name: the way to a job beyond the rows one page shows. */
    @Test
    void managedJobsAreFilteredByName() throws Exception {
        manifest(
                ONE_JOB + "  - path: a/f\n    pipelines:\n      - name: p\n        scriptPath: Jenkinsfile\n",
                Map.of("Jenkinsfile", "echo 'x'"));
        source(null);
        ScanService.scan("local", null, false, "test");
        var web = j.createWebClient();
        String both = web.goTo("manage/repository-job-discovery/?q=F/P").asNormalizedText();
        assertTrue(both.contains("a/f/p"), both);
        // the job named exactly so comes first, before the names that only contain it
        assertTrue(both.indexOf("f/p") < both.indexOf("a/f/p"), both);
        String none = web.goTo("manage/repository-job-discovery/?q=other").asNormalizedText();
        assertFalse(none.contains("f/p"), none);
        assertTrue(none.contains("No managed job matches this filter."), none);
    }
}
