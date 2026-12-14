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
import io.jenkins.plugins.rjd.config.RepositorySelection;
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
        assertEquals(4, RepositoryJobDiscoveryConfiguration.get().getMaxConcurrentPostSyncBuilds(), "as code");
        String before = export();
        assertTrue(before.contains("maxConcurrentPostSyncBuilds: 4"), before);
        long generation = RepositoryJobDiscoveryConfiguration.get().getGeneration();
        j.configRoundtrip();
        assertEquals(before, export());
        load();
        assertEquals(
                generation,
                RepositoryJobDiscoveryConfiguration.get().getGeneration(),
                "neither a form save nor a reload as code is a change: running scans go on");
        assertEquals(4, RepositoryJobDiscoveryConfiguration.get().getMaxConcurrentPostSyncBuilds(), "kept by the form");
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
                        "gerrit", "https://gerrit.example.com", "ssh://git@mirror.example.com/${repository}", "")
                .stream()
                .anyMatch(o -> o.value.equals("mirror-key")));
        assertTrue(
                d.doFillCheckoutCredentialsIdItems("gerrit", "https://gerrit.example.com", "", "").stream()
                        .noneMatch(o -> o.value.equals("mirror-key")),
                "not offered for the discovery host");
        // a token restricted to the API host lists, but manifests are read from github.com: refused up front
        var api = new com.cloudbees.plugins.credentials.domains.Domain(
                "api",
                null,
                List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification("api.github.com", null)));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        api,
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "api-only",
                                        null,
                                        "x",
                                        "token"))));
        try (var ignored = hudson.security.ACL.as2(hudson.security.ACL.SYSTEM2)) {
            // a blank URL is GitHub.com's API: its credentials are offered
            assertTrue(
                    d.doFillCredentialsIdItems("github", "", null).stream().anyMatch(o -> o.value.equals("api-only")));
        }
        String problem = DiscoverySource.checkDiscoveryCredentials("github", "api-only", null);
        assertTrue(problem != null && problem.contains("not available for https://github.com"), problem);
        // the scan refuses it too, for a source configured as code
        DiscoverySource gh = new DiscoverySource("gh", "github");
        gh.setOrganization("acme");
        gh.setCredentialsId("api-only");
        List<String> invalid =
                io.jenkins.plugins.rjd.scm.ProviderAdapter.forType("github").validate(gh);
        assertTrue(
                invalid.stream().anyMatch(e -> e.contains("not available for https://github.com")), invalid.toString());
        // a domain limited to the API and one owner's clones (GitHub Enterprise): the Git host's root is not required
        var scoped = new com.cloudbees.plugins.credentials.domains.Domain(
                "scoped",
                null,
                List.of(
                        new com.cloudbees.plugins.credentials.domains.HostnameSpecification("ghe.example.com", null),
                        new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                "/api/v3,/acme/**", null, false)));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        scoped,
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "acme-only",
                                        null,
                                        "x",
                                        "token"))));
        org.junit.jupiter.api.Assertions.assertNull(
                DiscoverySource.checkDiscoveryCredentials("github", "acme-only", "https://ghe.example.com/api/v3"));
        // with a checkout template, each repository has its own path: the placeholder's is never required
        assertTrue(d
                .doFillCheckoutCredentialsIdItems(
                        "github", "https://ghe.example.com/api/v3", "https://ghe.example.com/${repository}.git", "")
                .stream()
                .anyMatch(o -> o.value.equals("acme-only")));
        // offered for checkout too: only the Git host is known, not each repository's path
        assertTrue(d.doFillCheckoutCredentialsIdItems("github", "https://ghe.example.com/api/v3", "", "").stream()
                .anyMatch(o -> o.value.equals("acme-only")));
        // the same ID as an SSH key on the Git host: the manifest read over HTTPS could not use it
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        new com.cloudbees.plugins.credentials.domains.Domain(
                                "api-two",
                                null,
                                List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification(
                                        "api.github.com", null))),
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "two",
                                        null,
                                        "x",
                                        "token"))));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .put(
                        new com.cloudbees.plugins.credentials.domains.Domain(
                                "git-two",
                                null,
                                List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification(
                                        "github.com", null))),
                        new java.util.ArrayList<>(
                                List.of(new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey(
                                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                        "two",
                                        "git",
                                        new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey
                                                .DirectEntryPrivateKeySource("key"),
                                        null,
                                        null))));
        problem = DiscoverySource.checkDiscoveryCredentials("github", "two", null);
        assertTrue(problem != null && problem.contains("where manifests are read over HTTPS"), problem);
        // the same ID as an SSH key for another owner's paths, listed first, and a token for acme's: Git picks the
        // token
        // for acme's repositories, so the host as a whole is no reason to refuse
        java.util.Map<
                        com.cloudbees.plugins.credentials.domains.Domain,
                        List<com.cloudbees.plugins.credentials.Credentials>>
                domains = new java.util.LinkedHashMap<>();
        domains.put(
                new com.cloudbees.plugins.credentials.domains.Domain(
                        "other-ssh",
                        null,
                        List.of(
                                new com.cloudbees.plugins.credentials.domains.HostnameSpecification("github.com", null),
                                new com.cloudbees.plugins.credentials.domains.PathSpecification(
                                        "/other/*", null, false))),
                new java.util.ArrayList<>(
                        List.of(new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey(
                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                "three",
                                "git",
                                new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey
                                        .DirectEntryPrivateKeySource("key"),
                                null,
                                null))));
        domains.put(
                new com.cloudbees.plugins.credentials.domains.Domain(
                        "acme-token",
                        null,
                        List.of(new com.cloudbees.plugins.credentials.domains.HostnameSpecification(
                                "github.com,api.github.com", null))),
                new java.util.ArrayList<>(
                        List.of(new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "three", null, "x", "t"))));
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getDomainCredentialsMap()
                .putAll(domains);
        problem = DiscoverySource.checkDiscoveryCredentials("github", "three", null);
        assertTrue(problem == null, problem);
        // a token pasted into the URL is never echoed by the check
        problem = DiscoverySource.checkDiscoveryCredentials("github", "api-only", "https://x:s3cr3t@ghe.example.com");
        assertTrue(problem != null && problem.contains("embeds credentials") && !problem.contains("s3cr3t"), problem);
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
        assertTrue(d.doFillCheckoutCredentialsIdItems(null, "", "", "missing-id").stream()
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
        assertTrue(d.doFillCheckoutCredentialsIdItems(null, "", "", "").stream()
                .anyMatch(o -> o.value.equals("gerrit-ssh")));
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
    void providerAvailabilityIsHiddenWithoutSystemRead(JenkinsRule j) {
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        j.jenkins.setAuthorizationStrategy(new org.jvnet.hudson.test.MockAuthorizationStrategy()
                .grant(jenkins.model.Jenkins.READ)
                .everywhere()
                .to("reader")
                .grant(jenkins.model.Jenkins.READ, jenkins.model.Jenkins.SYSTEM_READ)
                .everywhere()
                .to("system-reader"));
        // a system reader sees the providers, but credentials stay reserved for administrators
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(
                hudson.model.User.getOrCreateByIdOrFullName("system-reader").impersonate2())) {
            assertTrue(d.doFillTypeItems().size() > 1);
            assertEquals(hudson.util.FormValidation.Kind.WARNING, d.doCheckType("no-such-provider").kind);
            assertEquals(
                    List.of("current"),
                    d.doFillCredentialsIdItems("bitbucket", "", "current").stream()
                            .map(o -> o.value)
                            .toList());
        }
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(
                hudson.model.User.getOrCreateByIdOrFullName("reader").impersonate2())) {
            assertTrue(d.doFillTypeItems().isEmpty());
            assertEquals(
                    List.of("current"),
                    d.doFillCredentialsIdItems("bitbucket", "", "current").stream()
                            .map(o -> o.value)
                            .toList());
            assertEquals(hudson.util.FormValidation.Kind.OK, d.doCheckType("no-such-provider").kind);
        }
        assertEquals(hudson.util.FormValidation.Kind.WARNING, d.doCheckType("no-such-provider").kind);
    }

    @Test
    void formEndpointsRejectGet(JenkinsRule j) throws Exception {
        JenkinsRule.WebClient wc = j.createWebClient();
        wc.getOptions().setThrowExceptionOnFailingStatusCode(false);
        for (String endpoint : List.of(
                "fillTypeItems",
                "fillCredentialsIdItems",
                "fillCheckoutCredentialsIdItems",
                "checkCredentialsId",
                "checkType")) {
            java.net.URL url = new java.net.URL(
                    j.getURL(), "descriptorByName/" + DiscoverySource.class.getName() + "/" + endpoint);
            // @POST answers 404 to other verbs; the POST proves the 404 is not a misspelt endpoint
            assertEquals(404, wc.getPage(url).getWebResponse().getStatusCode(), endpoint);
            assertEquals(
                    200,
                    wc.getPage(wc.addCrumb(new org.htmlunit.WebRequest(url, org.htmlunit.HttpMethod.POST)))
                            .getWebResponse()
                            .getStatusCode(),
                    endpoint);
        }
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
        // a suffix exactly for the providers whose plugin is missing here
        assertEquals(
                io.jenkins.plugins.rjd.scm.ProviderRegistry.availability("gitlab") == null
                        ? "GitLab"
                        : "GitLab (plugin not installed)",
                labels.get(6));
    }

    /** An exact name under another owner is refused when saved, and the previous configuration stays. */
    @Test
    void outOfScopeNamesAreRefusedWhenSaved(JenkinsRule j) throws Exception {
        DiscoverySource gh = new DiscoverySource("gh", "github");
        gh.setOrganization("acme");
        gh.setConfigBranch("main");
        gh.setRepositories(new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/build"), List.of()));
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(gh));
        DiscoverySource edited = new DiscoverySource("gh", "github");
        edited.setOrganization("acme");
        edited.setConfigBranch("main");
        edited.setRepositories(
                new RepositorySelection(SelectionMode.EXPLICIT, List.of("acme/build", "other/tools"), List.of()));
        IllegalArgumentException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> RepositoryJobDiscoveryConfiguration.get().setSources(List.of(edited)));
        assertTrue(e.getMessage().contains("'other/tools' is not under the source's owner or group"), e.getMessage());
        assertEquals(
                List.of("acme/build"),
                RepositoryJobDiscoveryConfiguration.get()
                        .getSource("gh")
                        .getRepositories()
                        .getIncludes());
    }

    /** A provider extension built on generic Git reads its remotes as declared, with an SSH key too. */
    @org.jvnet.hudson.test.TestExtension("gitExtensionsKeepSshKeys")
    public static class SshGit extends io.jenkins.plugins.rjd.scm.GitProviderAdapter {
        @Override
        public String type() {
            return "ssh-git";
        }
    }

    /** A provider extension of its own, discovering over ssh:// with a key. */
    @org.jvnet.hudson.test.TestExtension("gitExtensionsKeepSshKeys")
    public static class SshDirect extends io.jenkins.plugins.rjd.scm.ProviderAdapter {
        @Override
        public String type() {
            return "ssh-direct";
        }

        @Override
        public java.util.Set<io.jenkins.plugins.rjd.scm.ProviderAdapter.Capability> capabilities() {
            return java.util.Set.of();
        }

        @Override
        public io.jenkins.plugins.rjd.scm.Enumeration enumerate(
                DiscoverySource source,
                io.jenkins.plugins.rjd.config.RepositoryMatcher matcher,
                hudson.model.TaskListener listener) {
            return new io.jenkins.plugins.rjd.scm.Enumeration(java.util.Map.of(), true, List.of());
        }

        @Override
        public String checkoutRemote(DiscoverySource source, String repository, jenkins.scm.api.SCMSource scmSource) {
            return null;
        }
    }

    @Test
    void gitExtensionsKeepSshKeys(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey(
                        com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                        "ssh",
                        "git",
                        new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey
                                .DirectEntryPrivateKeySource("key"),
                        null,
                        null));
        org.junit.jupiter.api.Assertions.assertNull(DiscoverySource.checkDiscoveryCredentials("ssh-git", "ssh", null));
        // a provider of its own over ssh://: neither its key nor its URL is refused
        org.junit.jupiter.api.Assertions.assertNull(
                DiscoverySource.checkDiscoveryCredentials("ssh-direct", "ssh", "ssh://git.example.com"));
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        try (var ignored = hudson.security.ACL.as2(hudson.security.ACL.SYSTEM2)) {
            assertTrue(
                    d.doFillCredentialsIdItems("ssh-git", null, null).stream().anyMatch(o -> o.value.equals("ssh")));
        }
    }

    /** An SSH key is never offered nor accepted for hosted discovery: it serves checkout only. */
    @Test
    void hostedDiscoveryOffersOnlyTokens(JenkinsRule j) throws Exception {
        com.cloudbees.plugins.credentials.SystemCredentialsProvider.getInstance()
                .getCredentials()
                .addAll(List.of(
                        new com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl(
                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL, "token", null, "u", "p"),
                        new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey(
                                com.cloudbees.plugins.credentials.CredentialsScope.GLOBAL,
                                "ssh",
                                "git",
                                new com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey
                                        .DirectEntryPrivateKeySource("key"),
                                null,
                                null)));
        DiscoverySource.DescriptorImpl d = j.jenkins.getDescriptorByType(DiscoverySource.DescriptorImpl.class);
        try (var ignored = hudson.security.ACL.as2(hudson.security.ACL.SYSTEM2)) {
            List<String> github = d.doFillCredentialsIdItems("github", "https://api.github.com", null).stream()
                    .map(o -> o.value)
                    .toList();
            assertTrue(github.contains("token") && !github.contains("ssh"), github.toString());
            List<String> git = d.doFillCredentialsIdItems("git", null, null).stream()
                    .map(o -> o.value)
                    .toList();
            assertTrue(git.contains("ssh"), git.toString());
        }
        assertTrue(DiscoverySource.checkDiscoveryCredentials("gitea", "ssh", "https://gitea.example.com")
                .contains("discovery cannot use"));
        org.junit.jupiter.api.Assertions.assertNull(
                DiscoverySource.checkDiscoveryCredentials("gitea", "token", "https://gitea.example.com"));
        // deleted since it was selected: reported on the field, as the scan would
        assertTrue(DiscoverySource.checkDiscoveryCredentials("gitea", "gone", "https://gitea.example.com")
                .contains("not found"));
    }

    @Test
    void previewMessagesAreCapped() {
        List<String> errors = java.util.stream.IntStream.rangeClosed(1, 21)
                .mapToObj(i -> "e" + i)
                .toList();
        String shown = io.jenkins.plugins.rjd.ui.DiscoveryManagementLink.capped(errors);
        assertTrue(shown.endsWith("e20; and 1 more"), shown);
    }

    /** Provider filters set by JCasC survive saving the System page. */
    @Test
    void providerFiltersSurviveAFormSave(JenkinsRule j) throws Exception {
        DiscoverySource gh = new DiscoverySource("gh", "github");
        gh.setOrganization("acme");
        gh.setConfigBranch("main");
        RepositorySelection sel = new RepositorySelection(SelectionMode.ALL, List.of(), List.of());
        sel.setIncludeArchived(false);
        sel.setIncludeForks(false);
        gh.setRepositories(sel);
        RepositoryJobDiscoveryConfiguration.get().setSources(List.of(gh));
        HtmlForm form = j.createWebClient().goTo("configure").getFormByName("config");
        assertEquals(
                "Exclude",
                form.getSelectByName("includeArchived")
                        .getSelectedOptions()
                        .get(0)
                        .getText());
        j.submit(form);
        RepositorySelection saved =
                RepositoryJobDiscoveryConfiguration.get().getSource("gh").getRepositories();
        assertEquals(Boolean.FALSE, saved.getIncludeArchived());
        assertEquals(Boolean.FALSE, saved.getIncludeForks());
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
