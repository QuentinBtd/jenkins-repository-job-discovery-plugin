package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.domains.HostnameSpecification;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import hudson.util.FormValidation;
import io.jenkins.plugins.rjd.config.DiscoveryDefaults;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.GitRemote;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.RepositorySelection;
import io.jenkins.plugins.rjd.config.SelectionMode;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import io.jenkins.plugins.rjd.ui.DiscoveryManagementLink;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import jenkins.plugins.git.junit.jupiter.GitSampleRepoExtension;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** Source and defaults configuration: what is refused, and when. */
@WithJenkins
@ExtendWith(GitSampleRepoExtension.class)
class ConfigurationValidationTest extends LocalSourceTestBase {
    /** Two remotes with the same normalized identifier are rejected, never one picked silently. */
    @Test
    void duplicateGitRemotesAreRejected() throws Exception {
        commit(Map.of(".jenkins/config.yaml", job("f", "p"), "Jenkinsfile", "echo 'x'"));
        source(s -> s.setReconciliation(deleteOrphans()));
        scan();
        // Refused when saved, so the working configuration stays active
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> source(s -> {
                    s.setReconciliation(deleteOrphans());
                    s.setRemotes(List.of(
                            new GitRemote("app", repo.toString()),
                            new GitRemote("/app/", "https://elsewhere.invalid/x")));
                }));
        assertTrue(e.getMessage().contains("declared more than once"), e.getMessage());
        ScanRecord r = scan();
        assertNotNull(job("f/p"));
        assertEquals("SUCCESS", r.outcome, r.errors.toString());
    }

    /** A Gerrit credential unusable for the host, or a plain-HTTP URL, fails before enumeration. */
    @Test
    void gerritCredentialsAreCheckedForTheHostAndHttps() throws Exception {
        SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        new Domain("other", null, List.of(new HostnameSpecification("other.example.com", null))),
                        new ArrayList<>(List.of(new UsernamePasswordCredentialsImpl(
                                CredentialsScope.GLOBAL, "scoped", null, "jenkins", "pw"))));
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "http", null, "jenkins", "pw"));
        for (String[] c : new String[][] {
            {"https://gerrit.example.com", "scoped", "not available for"},
            {"http://gerrit.example.com", "http", "https://"}
        }) {
            DiscoverySource s = new DiscoverySource("g", "gerrit");
            s.setUrl(c[0]);
            s.setCredentialsId(c[1]);
            s.setConfigBranch("master");
            s.setRepositories(new RepositorySelection(SelectionMode.ALL, List.of(), List.of()));
            if (c[0].startsWith("http:")) {
                // refused when saved, as every scan would refuse it
                IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                        IllegalArgumentException.class,
                        () -> RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s)));
                assertTrue(e.getMessage().contains(c[2]), e.getMessage());
                continue;
            }
            RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
            ScanRecord r = ScanService.scan("g", null, false, "test");
            assertEquals("FAILURE", r.outcome, c[0]);
            assertEquals(0, r.repositories, "nothing enumerated");
            assertTrue(r.errors.get(0).contains(c[2]), r.errors.toString());
        }
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        FormValidation clear = d.doTestConnection("gerrit", "http://gerrit.example.com", "http");
        assertEquals(FormValidation.Kind.ERROR, clear.kind);
        assertTrue(clear.getMessage().contains("https://"), clear.getMessage());
    }

    /** An invalid default manifest path is rejected and the previous configuration survives. */
    @Test
    void invalidDefaultConfigPathIsRejected() {
        DiscoveryDefaults good = new DiscoveryDefaults();
        good.setConfigPath(".jenkins/config.yaml");
        RepositoryJobDiscoveryConfiguration.get().setDefaults(good);
        DiscoveryDefaults bad = new DiscoveryDefaults();
        bad.setConfigPath(".jenkins\\config.yaml");
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setDefaults(bad));
        assertTrue(e.getMessage().contains("defaults.configPath"), e.getMessage());
        assertEquals(
                ".jenkins/config.yaml",
                RepositoryJobDiscoveryConfiguration.get().getDefaults().getConfigPath());
    }

    /** Admin postSync layers follow the repository contract's bounds and values. */
    @Test
    void adminPostSyncLayersAreValidated() {
        io.jenkins.plugins.rjd.config.RetrySettings many = new io.jenkins.plugins.rjd.config.RetrySettings();
        many.setMaxAttempts(1000);
        io.jenkins.plugins.rjd.config.PostSyncSettings ps = new io.jenkins.plugins.rjd.config.PostSyncSettings();
        ps.setRetry(many);
        DiscoveryDefaults d = new DiscoveryDefaults();
        d.setPostSync(ps);
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setDefaults(d));
        assertTrue(e.getMessage().contains("defaults.postSync.retry.maxAttempts"), e.getMessage());

        io.jenkins.plugins.rjd.config.PostSyncSettings blank = new io.jenkins.plugins.rjd.config.PostSyncSettings();
        blank.setParameters(List.of(new io.jenkins.plugins.rjd.config.PostSyncParameter("DEPLOY", null)));
        blank.setQuietPeriod(-1);
        DiscoverySource s = new DiscoverySource("s", "git");
        s.setPostSync(blank);
        List<String> errors = RepositoryJobDiscoveryConfiguration.validateSources(List.of(s));
        assertTrue(
                errors.stream().anyMatch(x -> x.contains("postSync.parameters.DEPLOY: a value is required")),
                errors.toString());
        assertTrue(errors.stream().anyMatch(x -> x.contains("postSync.quietPeriod")), errors.toString());
    }

    /** A remote without a repository is refused when saved, not only when scanned. */
    @Test
    void remoteWithoutRepositoryIsRefusedWhenSaved() {
        DiscoverySource s = new DiscoverySource("team", "git");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote(null, "https://git.example.com/app")));
        assertTrue(RepositoryJobDiscoveryConfiguration.validateSources(List.of(s)).stream()
                .anyMatch(e -> e.contains("every remote needs a repository")));
    }

    /** A blank remote URL is refused, naming the repository, at save and at scan time. */
    @Test
    void blankRemoteIsRefused() {
        DiscoverySource s = new DiscoverySource("team", "git");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "  ")));
        assertTrue(RepositoryJobDiscoveryConfiguration.validateSources(List.of(s)).stream()
                .anyMatch(e -> e.contains("remotes[app]: a remote URL is required")));
        assertTrue(new io.jenkins.plugins.rjd.scm.GitProviderAdapter()
                .validate(s).stream().anyMatch(e -> e.contains("remote are required (repository 'app')")));
    }

    /** A reloaded configuration never reuses a version number caches already saw. */
    @Test
    void reloadedConfigurationHasANewerVersion() {
        long before = RepositoryJobDiscoveryConfiguration.get().getGeneration();
        long reloaded = new RepositoryJobDiscoveryConfiguration().getGeneration();
        assertTrue(reloaded > before, before + " -> " + reloaded);
    }

    /** A repository name of "/" names nothing; a missing provider is a field error. */
    @Test
    void emptyRepositoryNameAndMissingProviderAreFieldErrors() {
        DiscoverySource s = new DiscoverySource("team", "git");
        s.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("/", "https://git.example.com/app")));
        List<String> errors = RepositoryJobDiscoveryConfiguration.validateSources(List.of(s));
        assertTrue(errors.stream().anyMatch(e -> e.contains("is empty once normalized")), errors.toString());
        assertTrue(
                new io.jenkins.plugins.rjd.scm.GitProviderAdapter()
                        .validate(s).stream().anyMatch(e -> e.contains("is empty once normalized")),
                "refused at scan time too, for a source saved before");
        DiscoverySource none = new DiscoverySource("team", null);
        List<String> missing = RepositoryJobDiscoveryConfiguration.validateSources(List.of(none));
        assertTrue(missing.contains("sources[team].type: required"), missing.toString());
    }

    /** A file limit below 1 is refused when saved, in defaults and in sources; 1 is fine. */
    @Test
    void maxFilesBelowOneIsRefused() {
        io.jenkins.plugins.rjd.config.ScanSettings bad = new io.jenkins.plugins.rjd.config.ScanSettings();
        bad.setMaxFiles(-1);
        DiscoveryDefaults d = new DiscoveryDefaults();
        d.setScan(bad);
        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setDefaults(d));
        assertTrue(e.getMessage().contains("defaults.scan.maxFiles"), e.getMessage());
        DiscoverySource s = new DiscoverySource("s", "git");
        s.setScan(bad);
        assertTrue(RepositoryJobDiscoveryConfiguration.validateSources(List.of(s)).stream()
                .anyMatch(x -> x.contains("scan.maxFiles")));
        io.jenkins.plugins.rjd.config.ScanSettings one = new io.jenkins.plugins.rjd.config.ScanSettings();
        one.setMaxFiles(1);
        s.setScan(one);
        assertTrue(RepositoryJobDiscoveryConfiguration.validateSources(List.of(s)).stream()
                .noneMatch(x -> x.contains("maxFiles")));
    }

    /** A URL with a token is refused before it is saved, without echoing the token. */
    @Test
    void credentialsInSourceUrlsAreRefusedBeforeSaving() {
        DiscoverySource s = new DiscoverySource("s", "git");
        s.setRemotes(
                List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://bot:t0ken@git.example.com/app")));
        s.setCheckoutUrlTemplate("https://bot:t0ken@git.example.com/${repository}");
        List<String> errors = RepositoryJobDiscoveryConfiguration.validateSources(List.of(s));
        assertTrue(
                errors.stream().anyMatch(e -> e.contains("remotes[app]: the URL embeds credentials")),
                errors.toString());
        assertTrue(errors.stream().anyMatch(e -> e.contains("checkoutUrlTemplate")), errors.toString());
        assertTrue(errors.stream().noneMatch(e -> e.contains("t0ken")), errors.toString());
        assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s)));
        assertTrue(RepositoryJobDiscoveryConfiguration.get().getSources().stream()
                .noneMatch(x -> x.getName().equals("s")));
    }

    /** Preview of a credentialed plain-HTTP Gerrit source refuses before any network access. */
    @Test
    void previewEnforcesGerritTransport() throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "http", null, "jenkins", "pw"));
        // credentials deleted since the source was saved: the preview reports the problem, never a listing
        DiscoverySource s = new DiscoverySource("g", "gerrit");
        s.setUrl("https://gerrit.invalid");
        s.setCredentialsId("deleted");
        s.setConfigBranch("master");
        s.setRepositories(new RepositorySelection(SelectionMode.ALL, List.of(), List.of()));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        DiscoveryManagementLink link =
                j.jenkins.getExtensionList(hudson.model.ManagementLink.class).get(DiscoveryManagementLink.class);
        link.doPreview("g");
        List<String> lines = link.previewRecord("g").lines();
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("(invalid)") && lines.get(0).contains("not found"), lines.toString());
        assertEquals(0, link.previewRecord("g").repositories(), "the diagnostic is not a repository");
        // A filter the provider does not support is refused when saved, as every scan would refuse the source
        DiscoverySource g = new DiscoverySource("gitpv", "git");
        g.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://git.example.com/app")));
        RepositorySelection sel = new RepositorySelection(SelectionMode.ALL, List.of(), List.of());
        sel.setIncludeForks(false);
        g.setRepositories(sel);
        IllegalArgumentException refused = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s, g)));
        assertTrue(refused.getMessage().contains("includeForks"), refused.getMessage());
        link.doPreview("g");
        // A large selection keeps its full count but only so many names for the page
        DiscoverySource big = new DiscoverySource("big", "git");
        List<io.jenkins.plugins.rjd.config.GitRemote> remotes = new java.util.ArrayList<>();
        for (int i = 0; i < DiscoveryManagementLink.PREVIEW_NAMES + 1; i++) {
            remotes.add(new io.jenkins.plugins.rjd.config.GitRemote("r" + i, "https://git.example.com/r" + i));
        }
        big.setRemotes(remotes);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s, big));
        link.doPreview("big");
        assertEquals(
                DiscoveryManagementLink.PREVIEW_NAMES + 1,
                link.previewRecord("big").repositories());
        assertEquals(
                DiscoveryManagementLink.PREVIEW_NAMES,
                link.previewRecord("big").lines().size());
        link.doPreview("g");
        // The page renders count and lines from one preview record
        String page =
                j.createWebClient().goTo("manage/repository-job-discovery/").asNormalizedText();
        assertTrue(page.contains("Selected repositories (0)") && page.contains("(invalid)"), page);
        // Once the selection is edited, the old preview is no longer shown as current
        s.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("team/new"), List.of()));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        assertNull(link.previewRecord("g"), "stale preview hidden");
    }

    /** Saving the form keeps an explicit empty list (deny all) instead of inheriting a permissive default. */
    @Test
    void formKeepsExplicitEmptyLists() throws Exception {
        DiscoveryDefaults d = new DiscoveryDefaults();
        d.setTrust(new TrustSettings(true, List.of("**"), List.of("**")));
        RepositoryJobDiscoveryConfiguration.get().setDefaults(d);
        source(s -> s.setTrust(new TrustSettings(null, List.of(), List.of())));
        j.configRoundtrip();
        DiscoverySource s = RepositoryJobDiscoveryConfiguration.get().getSource("local");
        assertEquals(List.of(), s.getTrust().getDestinations());
        assertEquals(List.of(), s.getTrust().getTrustedBranches());
        assertNull(s.getTrust().getAllowAutomaticBuilds(), "still inherited");
        assertEquals(
                List.of("**"),
                RepositoryJobDiscoveryConfiguration.get()
                        .getDefaults()
                        .getTrust()
                        .getDestinations());
    }

    /** A rejected form submission leaves the running and saved configuration untouched. */
    @Test
    void rejectedFormKeepsConfiguration() throws Exception {
        source(s -> {});
        DiscoverySource second = new DiscoverySource("other", "git");
        second.setRemotes(List.of(new GitRemote("x", repo.toString())));
        RepositoryJobDiscoveryConfiguration.get()
                .setSources(List.of(RepositoryJobDiscoveryConfiguration.get().getSource("local"), second));
        String saved = savedConfig();
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        HtmlPage page = wc.goTo("configure");
        HtmlForm form = page.getFormByName("config");
        List<HtmlInput> names = form.getInputsByValue("other");
        names.get(0).setValue("local"); // duplicate name
        HtmlPage result = j.submit(form);
        assertTrue(result.getWebResponse().getStatusCode() >= 400, "rejected");
        assertEquals(
                List.of("local", "other"),
                RepositoryJobDiscoveryConfiguration.get().getSources().stream()
                        .map(DiscoverySource::getName)
                        .toList());
        assertEquals(saved, savedConfig());
    }
}
