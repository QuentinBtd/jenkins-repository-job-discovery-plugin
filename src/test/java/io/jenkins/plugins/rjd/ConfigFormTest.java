package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.casc.ConfigurationAsCode;
import io.jenkins.plugins.rjd.config.DiscoveryDefaults;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.ExplicitAdoption;
import io.jenkins.plugins.rjd.config.ReconciliationSettings;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.config.SelectionMode;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlTextArea;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** The Manage Jenkins form edits the same model as JCasC, without changing anything on a plain save. */
@WithJenkins
class ConfigFormTest {
    static String export() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ConfigurationAsCode.get().export(out);
        String all = out.toString(StandardCharsets.UTF_8);
        return all.substring(all.indexOf("repositoryJobDiscovery:"));
    }

    static void load() throws Exception {
        ConfigurationAsCode.get()
                .configure(
                        Path.of("examples/jcasc/jenkins.yaml").toAbsolutePath().toString());
    }

    @Test
    void saveWithoutChangesKeepsConfiguration(JenkinsRule j) throws Exception {
        load();
        String before = export();
        j.configRoundtrip();
        assertEquals(before, export());
        DiscoverySource legacy = RepositoryJobDiscoveryConfiguration.get().getSource("legacy-gerrit");
        assertNull(legacy.getScan().getParallelism(), "blank stays inherited");
        assertNull(legacy.getLightweight());
    }

    /** A source's "adopt nothing" survives a form save while defaults approve a job. */
    @Test
    void emptyAdoptionOverrideSurvivesAFormSave(JenkinsRule j) throws Exception {
        load();
        var cfg = RepositoryJobDiscoveryConfiguration.get();
        ReconciliationSettings approve = new ReconciliationSettings();
        approve.setAdoptions(List.of(new ExplicitAdoption("team/release", "app")));
        DiscoveryDefaults d = cfg.getDefaults();
        d.setReconciliation(approve);
        cfg.setDefaults(d);
        DiscoverySource s = cfg.getSources().get(0);
        ReconciliationSettings none = new ReconciliationSettings();
        none.setAdoptions(List.of());
        s.setReconciliation(none);
        cfg.setSources(cfg.getSources());
        j.configRoundtrip();
        cfg = RepositoryJobDiscoveryConfiguration.get();
        assertEquals(List.of(), cfg.getSource(s.getName()).getReconciliation().getAdoptions(), "still none");
        assertEquals(1, cfg.getDefaults().getReconciliation().getAdoptions().size(), "defaults kept");
        assertTrue(cfg.effective(cfg.getSource(s.getName()))
                .reconciliation()
                .getAdoptions()
                .isEmpty());
    }

    /** Checkout credentials are offered for the checkout host, not the discovery one. */
    @Test
    void checkoutCredentialsFollowTheCheckoutHost(JenkinsRule j) throws Exception {
        var mirror = new com.cloudbees.plugins.credentials.domains.Domain(
                "mirror",
                null,
                List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification(
                        "mirror.example.com", null)));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        mirror,
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "mirror-key",
                                        null,
                                        "git",
                                        "x"))));
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        assertTrue(d
                .doFillCheckoutCredentialsIdItems(
                        "https://gerrit.example.com", "ssh://git@mirror.example.com/${repository}", "")
                .stream()
                .anyMatch(o -> o.value.equals("mirror-key")));
        assertTrue(
                d.doFillCheckoutCredentialsIdItems("https://gerrit.example.com", "", "").stream()
                        .noneMatch(o -> o.value.equals("mirror-key")),
                "not offered for the discovery host");
    }

    @Test
    void credentialsAreOfferedInDropdowns(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                        "gerrit-http",
                        "Gerrit HTTP",
                        "jenkins",
                        "secret"));
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        List<String> ids = d.doFillCredentialsIdItems("gerrit", "https://gerrit.example.com", "").stream()
                .map(o -> o.value)
                .toList();
        assertTrue(ids.contains("gerrit-http"), ids.toString());
        // an ID that does not exist (yet) is kept so a save does not drop it
        assertTrue(d.doFillCheckoutCredentialsIdItems("", "", "missing-id").stream()
                .anyMatch(o -> o.value.equals("missing-id")));
    }

    @Test
    void sshKeyIsRejectedForGerritDiscovery(JenkinsRule j) throws Exception {
        var store = com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials();
        store.add(new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey(
                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                "gerrit-ssh",
                "jenkins",
                new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey
                        .DirectEntryPrivateKeySource("key"),
                null,
                "Gerrit SSH"));
        store.add(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "gerrit-http", null, "jenkins", "pw"));
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        List<String> forGerrit = d.doFillCredentialsIdItems("gerrit", "", "").stream()
                .map(o -> o.value)
                .toList();
        assertTrue(forGerrit.contains("gerrit-http") && !forGerrit.contains("gerrit-ssh"), forGerrit.toString());
        assertTrue(d.doFillCheckoutCredentialsIdItems("", "", "").stream().anyMatch(o -> o.value.equals("gerrit-ssh")));
        assertEquals(
                hudson.util.FormValidation.Kind.ERROR,
                d.doCheckCredentialsId("gerrit", "https://gerrit.example.com", "gerrit-ssh").kind);
        assertEquals(
                hudson.util.FormValidation.Kind.OK,
                d.doCheckCredentialsId("gerrit", "https://gerrit.example.com", "gerrit-http").kind);

        DiscoverySource s = new DiscoverySource("g", "gerrit");
        s.setUrl("https://gerrit.example.com");
        s.setCredentialsId("gerrit-ssh");
        s.setConfigBranch("master");
        s.setRepositories(new io.jenkins.plugins.rjd.config.RepositorySelection(
                SelectionMode.EXPLICIT, List.of("run-tools"), List.of()));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(s));
        var r = io.jenkins.plugins.rjd.scan.ScanService.scan("g", null, false, "test");
        assertEquals("FAILURE", r.outcome);
        assertTrue(r.errors.get(0).contains("Gerrit HTTP password"), r.errors.toString());
    }

    @Test
    void providersAreListedByNameAlphabetically(JenkinsRule j) {
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        List<String> labels = d.doFillTypeItems().stream().map(o -> o.name).toList();
        assertEquals("(choose a provider)", labels.get(0));
        assertEquals(
                List.of("Bitbucket", "Gerrit", "Git", "Gitea", "GitHub", "GitLab"),
                labels.subList(1, labels.size()).stream()
                        .map(l -> l.replaceAll(" \\(.*\\)$", ""))
                        .toList());
        assertEquals("Gerrit", labels.get(2), "available providers have no suffix");
        assertEquals("GitHub (plugin not installed)", labels.get(5));
    }

    @Test
    void sourcesCanBeEditedInTheForm(JenkinsRule j) throws Exception {
        load();
        HtmlPage page = j.createWebClient().goTo("configure");
        HtmlForm form = page.getFormByName("config");
        HtmlTextArea excludes = form.getTextAreasByName("excludes").stream()
                .filter(t -> t.getText().contains("td-archive-*"))
                .findFirst()
                .orElseThrow();
        excludes.setText("td-archive-*\n**/archive/**\nsandbox/**\n");
        j.submit(form);
        DiscoverySource g = RepositoryJobDiscoveryConfiguration.get().getSource("internal-gerrit");
        assertEquals(
                List.of("td-archive-*", "**/archive/**", "sandbox/**"),
                g.getRepositories().getExcludes());
        assertEquals(SelectionMode.ALL, g.getRepositories().getMode());
        assertTrue(export().contains("sandbox/**"));
    }
}
