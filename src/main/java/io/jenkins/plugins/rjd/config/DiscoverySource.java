package io.jenkins.plugins.rjd.config;

import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardUsernameCredentials;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import com.cloudbees.plugins.credentials.domains.URIRequirementBuilder;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.util.FormValidation;
import hudson.util.ListBoxModel;
import io.jenkins.plugins.rjd.scm.ProviderRegistry;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;

/**
 * One independently scanned SCM scope. {@code type} selects a provider adapter; provider-specific scope fields
 * ({@code organization}, {@code group}, {@code remotes}) are ignored by providers that do not use them.
 * Only credential IDs are stored; secrets are resolved by the credentials plugin at use time.
 */
public class DiscoverySource extends AbstractDescribableImpl<DiscoverySource> {
    private final String name;
    private final String type;
    private boolean enabled = true;
    private String url;
    private String organization;
    private String group;
    private String credentialsId;
    private String checkoutCredentialsId;
    private String checkoutUrlTemplate;
    private String configBranch;
    private String configPath;
    private Boolean lightweight;
    private RepositorySelection repositories = new RepositorySelection();
    private List<GitRemote> remotes = List.of();
    private ScanSettings scan;
    private ReconciliationSettings reconciliation;
    private PostSyncSettings postSync;
    private TrustSettings trust;

    @DataBoundConstructor
    public DiscoverySource(String name, String type) {
        this.name = Util.fixEmptyAndTrim(name);
        this.type = Util.fixEmptyAndTrim(type);
    }

    public String getName() {
        return name;
    }

    public String getType() {
        return type;
    }

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getUrl() {
        return url;
    }

    @DataBoundSetter
    public void setUrl(String url) {
        this.url = hudson.Util.fixEmptyAndTrim(url);
    }

    public String getOrganization() {
        return organization;
    }

    @DataBoundSetter
    public void setOrganization(String organization) {
        this.organization = hudson.Util.fixEmptyAndTrim(organization);
    }

    public String getGroup() {
        return group;
    }

    @DataBoundSetter
    public void setGroup(String group) {
        this.group = hudson.Util.fixEmptyAndTrim(group);
    }

    /** Credentials used for discovery (API listing and lightweight reads). */
    public String getCredentialsId() {
        return credentialsId;
    }

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = hudson.Util.fixEmptyAndTrim(credentialsId);
    }

    /** Credentials bound into generated jobs' SCM; defaults to {@link #getCredentialsId()}. */
    public String getCheckoutCredentialsId() {
        return checkoutCredentialsId;
    }

    @DataBoundSetter
    public void setCheckoutCredentialsId(String id) {
        this.checkoutCredentialsId = hudson.Util.fixEmptyAndTrim(id);
    }

    /** Optional checkout remote, e.g. {@code ssh://jenkins@gerrit:29418/${repository}}; defaults to the discovery remote. */
    public String getCheckoutUrlTemplate() {
        return checkoutUrlTemplate;
    }

    @DataBoundSetter
    public void setCheckoutUrlTemplate(String t) {
        this.checkoutUrlTemplate = hudson.Util.fixEmptyAndTrim(t);
    }

    public String getConfigBranch() {
        return configBranch;
    }

    @DataBoundSetter
    public void setConfigBranch(String configBranch) {
        this.configBranch = hudson.Util.fixEmptyAndTrim(configBranch);
    }

    public String getConfigPath() {
        return configPath;
    }

    @DataBoundSetter
    public void setConfigPath(String configPath) {
        this.configPath = hudson.Util.fixEmptyAndTrim(configPath);
    }

    public Boolean getLightweight() {
        return lightweight;
    }

    @DataBoundSetter
    public void setLightweight(Boolean lightweight) {
        this.lightweight = lightweight;
    }

    @NonNull
    public RepositorySelection getRepositories() {
        return repositories;
    }

    @DataBoundSetter
    public void setRepositories(RepositorySelection repositories) {
        this.repositories = repositories == null ? new RepositorySelection() : repositories;
    }

    public List<GitRemote> getRemotes() {
        return remotes;
    }

    @DataBoundSetter
    public void setRemotes(List<GitRemote> remotes) {
        this.remotes = remotes == null ? List.of() : List.copyOf(remotes);
    }

    /** An index together with the remote list it was built from. */
    private record RemoteIndex(List<GitRemote> of, java.util.Map<String, GitRemote> byId) {}

    /** Lookup index of {@link #remotes}; used only while it indexes the current list (identity). */
    private transient volatile RemoteIndex remoteIndex;

    /**
     * Remotes by normalized repository ID; a null value means declared more than once (ambiguous). Built once per
     * remote list: dispatch-time checks run under the Jenkins queue lock. A lookup racing a replacement can
     * store an index of the old list, but it is never used for the new one.
     */
    public java.util.Map<String, GitRemote> remotesById(boolean caseSensitive) {
        List<GitRemote> current = remotes;
        RemoteIndex index = remoteIndex;
        if (index == null || index.of() != current) {
            java.util.Map<String, GitRemote> byId = new java.util.HashMap<>();
            for (GitRemote r : current) {
                if (r.getRepository() != null) {
                    String id = RepositoryMatcher.normalizeId(r.getRepository(), caseSensitive);
                    byId.put(id, byId.containsKey(id) ? null : r);
                }
            }
            index = new RemoteIndex(current, java.util.Collections.unmodifiableMap(byId));
            remoteIndex = index;
        }
        return index.byId();
    }

    public ScanSettings getScan() {
        return scan;
    }

    @DataBoundSetter
    public void setScan(ScanSettings scan) {
        this.scan = scan;
    }

    public ReconciliationSettings getReconciliation() {
        return reconciliation;
    }

    @DataBoundSetter
    public void setReconciliation(ReconciliationSettings reconciliation) {
        this.reconciliation = reconciliation;
    }

    public PostSyncSettings getPostSync() {
        return postSync;
    }

    @DataBoundSetter
    public void setPostSync(PostSyncSettings postSync) {
        this.postSync = postSync;
    }

    public TrustSettings getTrust() {
        return trust;
    }

    @DataBoundSetter
    public void setTrust(TrustSettings trust) {
        this.trust = trust;
    }

    protected Object readResolve() {
        if (repositories == null) {
            repositories = new RepositorySelection();
        }
        if (remotes == null) {
            remotes = List.of();
        }
        return this;
    }

    /**
     * Gerrit discovery needs a username + Gerrit HTTP password; an SSH key (as often used for Gerrit Trigger's
     * event stream) is sent over HTTPS without a usable password and Gerrit answers "Unauthorized".
     * @return an actionable problem, or null
     */
    public static String checkDiscoveryCredentials(String type, String credentialsId, String url) {
        // first, and without the URL: no form message may echo a token typed into it
        if (io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(url)) {
            return "the server URL embeds credentials: remove them and select credentials instead";
        }
        if (Util.fixEmptyAndTrim(credentialsId) == null) {
            return null;
        }
        io.jenkins.plugins.rjd.scm.ProviderAdapter provider =
                type == null ? null : io.jenkins.plugins.rjd.scm.ProviderAdapter.forType(type);
        String refused = provider == null ? null : provider.refusesCredentials(Util.fixEmptyAndTrim(url));
        if (refused != null) {
            return refused; // before any lookup
        }
        if (!"gerrit".equals(type)) {
            return "git".equals(type) || type == null
                    ? null
                    : checkHostedDiscoveryCredentials(type, credentialsId, url);
        }
        String base = Util.fixEmptyAndTrim(url) == null ? null : io.jenkins.plugins.rjd.util.Paths.gerritBase(url);
        if (base != null && !secureForPasswords(base)) {
            return "Gerrit discovery credentials need an https:// server URL: the password would be sent in clear to "
                    + base;
        }
        StandardUsernameCredentials c = CredentialsMatchers.firstOrNull(
                com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                        StandardUsernameCredentials.class,
                        jenkins.model.Jenkins.get(),
                        hudson.security.ACL.SYSTEM2,
                        List.of()),
                CredentialsMatchers.withId(credentialsId));
        if (c == null) {
            return "credentials '" + credentialsId + "' not found in the global credentials store";
        }
        if (!(c instanceof StandardUsernamePasswordCredentials)) {
            return "credentials '" + credentialsId + "' are a "
                    + c.getDescriptor().getDisplayName()
                    + "; Gerrit discovery uses HTTPS and needs \"Username with password\" holding the Gerrit HTTP password"
                    + " (Gerrit: Settings > HTTP Credentials). Use the SSH key as checkout credentials instead.";
        }
        // same host filtering as the dropdown and the Gerrit plugin: otherwise discovery silently goes anonymous
        if (base != null
                && CredentialsMatchers.firstOrNull(
                                com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                                        StandardUsernamePasswordCredentials.class,
                                        jenkins.model.Jenkins.get(),
                                        hudson.security.ACL.SYSTEM2,
                                        URIRequirementBuilder.fromUri(base).build()),
                                CredentialsMatchers.withId(credentialsId))
                        == null) {
            return "credentials '" + credentialsId + "' are not available for " + base
                    + " (their credentials domain excludes this host)";
        }
        return null;
    }

    static final int MAX_ANSWER_BYTES = 64 * 1024;

    /** Whole "Test connection" exchange, body included; shortened by tests. */
    static java.time.Duration answerDeadline = java.time.Duration.ofSeconds(15);

    /** A Gerrit REST answer without its {@code )]}'} anti-XSSI prefix. */
    private static String gerritJson(String body) {
        String json = body == null ? "" : body.trim();
        return json.startsWith(")]}'") ? json.substring(4).trim() : json;
    }

    /** Gerrit answers its version as a JSON string behind the {@code )]}'} prefix, e.g. {@code "3.9.1"}. */
    static boolean isGerritVersion(String body) {
        return gerritJson(body).matches("\"[0-9][^\"]{0,63}\"");
    }

    /** Gerrit's AccountInfo (after its {@code )]}'} prefix) with a positive {@code _account_id}, or null. */
    static net.sf.json.JSONObject gerritAccount(String body) {
        String json = gerritJson(body);
        try {
            net.sf.json.JSONObject o = net.sf.json.JSONObject.fromObject(json);
            Object id = o.opt("_account_id");
            return id instanceof Number n && n.longValue() > 0 ? o : null;
        } catch (net.sf.json.JSONException e) {
            return null;
        }
    }

    /** A hosted provider lists and reads over HTTPS: an SSH key the form offered would fail every scan. */
    private static String checkHostedDiscoveryCredentials(String type, String credentialsId, String url) {
        io.jenkins.plugins.rjd.scm.ProviderAdapter adapter = io.jenkins.plugins.rjd.scm.ProviderAdapter.forType(type);
        // looked up where it is used, as the scan does, and of a kind the provider accepts in the lookup itself: the
        // same ID may be another kind in another domain (e.g. an SSH key for other paths of the same host)
        List<com.cloudbees.plugins.credentials.domains.DomainRequirement> where =
                adapter == null ? List.of() : usedAt(adapter, Util.fixEmptyAndTrim(url));
        com.cloudbees.plugins.credentials.CredentialsMatcher usable = adapter == null
                ? CredentialsMatchers.instanceOf(StandardUsernamePasswordCredentials.class)
                : adapter.discoveryCredentials();
        // (a lookup keeps one credential per ID: usernames with password first, so another kind of the same ID
        // listed first cannot hide one)
        StandardUsernameCredentials c = CredentialsMatchers.firstOrNull(
                com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                        StandardUsernamePasswordCredentials.class,
                        jenkins.model.Jenkins.get(),
                        hudson.security.ACL.SYSTEM2,
                        where),
                CredentialsMatchers.allOf(CredentialsMatchers.withId(credentialsId), usable));
        if (c == null) {
            c = CredentialsMatchers.firstOrNull(
                    com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                            StandardUsernameCredentials.class,
                            jenkins.model.Jenkins.get(),
                            hudson.security.ACL.SYSTEM2,
                            where),
                    CredentialsMatchers.allOf(CredentialsMatchers.withId(credentialsId), usable));
        }
        if (c == null && !available(credentialsId, List.of())) {
            // deleted since it was selected: the scan would refuse it before listing anything
            return "credentials '" + credentialsId + "' not found in the global credentials store";
        }
        StandardUsernameCredentials other = c != null
                ? null
                : CredentialsMatchers.firstOrNull(
                        com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                                StandardUsernameCredentials.class,
                                jenkins.model.Jenkins.get(),
                                hudson.security.ACL.SYSTEM2,
                                where),
                        CredentialsMatchers.withId(credentialsId));
        // only another kind there: refused; none there at all is reported by the host checks below
        if (other != null) {
            return "credentials '" + credentialsId + "' are a "
                    + other.getDescriptor().getDisplayName()
                    + ", which " + ProviderRegistry.displayName(type) + " discovery cannot use (see"
                    + " docs/providers.md; an SSH key can be the checkout credentials)";
        }
        if (adapter == null) {
            return null;
        }
        // listed through the API, manifests read over Git: the API URL as it is, and the Git host (each clone URL's
        // path is the Git plugin's to check, e.g. a domain limited to one owner's repositories)
        String u = Util.fixEmptyAndTrim(url);
        String api = adapter.apiUrl(u);
        // c was looked up there already (usedAt: the API URL when there is one)
        if (api != null && c == null) {
            return "credentials '" + credentialsId + "' are not available for " + api
                    + " (their credentials domain excludes it)";
        }
        String git = adapter.defaultCheckoutBase(u);
        if (git == null) {
            return null;
        }
        // any usable credential of that ID on the host: a domain may limit each one to some paths (e.g. an SSH key for
        // another owner's repositories), so which one a clone URL gets is the scan's to check, never the host's
        // (usernames with password first: a lookup keeps one credential per ID)
        List<com.cloudbees.plugins.credentials.domains.DomainRequirement> host =
                URIRequirementBuilder.fromUri(git).withoutPath().build();
        StandardUsernameCredentials read = CredentialsMatchers.firstOrNull(
                com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                        StandardUsernamePasswordCredentials.class,
                        jenkins.model.Jenkins.get(),
                        hudson.security.ACL.SYSTEM2,
                        host),
                CredentialsMatchers.allOf(CredentialsMatchers.withId(credentialsId), usable));
        if (read == null) {
            read = CredentialsMatchers.firstOrNull(
                    com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                            StandardUsernameCredentials.class,
                            jenkins.model.Jenkins.get(),
                            hudson.security.ACL.SYSTEM2,
                            host),
                    CredentialsMatchers.withId(credentialsId));
        }
        if (read == null) {
            return "credentials '" + credentialsId + "' are not available for " + git
                    + ", where manifests are read with Git (their credentials domain excludes this host)";
        }
        // (without a single API URL, e.g. Bitbucket, credentials differ by path: each repository's own clone URL
        // is checked by the scan, never the host as a whole)
        if (api != null && !usable.matches(read)) {
            return "credentials '" + credentialsId + "' are a "
                    + read.getDescriptor().getDisplayName() + " at "
                    + git + ", where manifests are read over HTTPS: " + ProviderRegistry.displayName(type)
                    + " discovery cannot use it there";
        }
        return null;
    }

    /** Where a provider's discovery credentials are used: its API URL, else its Git host. */
    private static List<com.cloudbees.plugins.credentials.domains.DomainRequirement> usedAt(
            io.jenkins.plugins.rjd.scm.ProviderAdapter adapter, String url) {
        String api = adapter.apiUrl(url);
        if (api != null) {
            return URIRequirementBuilder.fromUri(api).build();
        }
        String git = adapter.defaultCheckoutBase(url);
        return git == null
                ? List.of()
                : URIRequirementBuilder.fromUri(git).withoutPath().build();
    }

    private static boolean available(
            String credentialsId, List<com.cloudbees.plugins.credentials.domains.DomainRequirement> requirements) {
        return CredentialsMatchers.firstOrNull(
                        com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                                StandardUsernameCredentials.class,
                                jenkins.model.Jenkins.get(),
                                hudson.security.ACL.SYSTEM2,
                                requirements),
                        CredentialsMatchers.withId(credentialsId))
                != null;
    }

    /** HTTPS, or a loopback address where nothing leaves the machine. */
    public static boolean secureForPasswords(String url) {
        try {
            java.net.URI u = java.net.URI.create(url);
            if ("https".equalsIgnoreCase(u.getScheme())) {
                return true;
            }
            return literalLoopback(u.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * For a password Git sends: anything but plain {@code http://}, loopback included. Git also honors proxies of
     * its own (its configuration, the environment of the controller or agent), so a loopback URL may still leave the
     * machine; only the REST client, which sets its own proxy selector, keeps the loopback exception.
     */
    public static boolean secureForGitPasswords(String url) {
        return url != null && !url.trim().regionMatches(true, 0, "http://", 0, 7);
    }

    /**
     * A literal loopback address. Host names are not accepted: one is checked and then resolved again by the
     * client, possibly to another address; literals are parsed without any lookup.
     */
    public static boolean literalLoopback(String host) {
        try {
            return host != null
                    && (host.startsWith("[") || host.matches("\\d{1,3}(\\.\\d{1,3}){3}"))
                    && java.net.InetAddress.getByName(host).isLoopbackAddress();
        } catch (java.net.UnknownHostException e) {
            return false;
        }
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<DiscoverySource> {
        @org.kohsuke.stapler.verb.POST
        public ListBoxModel doFillTypeItems() {
            ListBoxModel m = new ListBoxModel();
            // which provider plugins are installed is system configuration
            if (!jenkins.model.Jenkins.get().hasPermission(jenkins.model.Jenkins.SYSTEM_READ)) {
                return m;
            }
            m.add("(choose a provider)", "");
            for (String type : ProviderRegistry.knownTypes()) {
                String problem = ProviderRegistry.availability(type);
                String suffix = problem == null
                        ? ""
                        : problem.contains("requires") ? " (plugin not installed)" : " (adapter not loaded)";
                m.add(ProviderRegistry.displayName(type) + suffix, type);
            }
            return m;
        }

        /** Gerrit discovery goes through HTTP (REST API and Git over HTTPS): only username + password fits. */
        @org.kohsuke.stapler.verb.POST
        public ListBoxModel doFillCredentialsIdItems(
                @QueryParameter String type, @QueryParameter String url, @QueryParameter String credentialsId) {
            // before any adapter lookup: the answer must not depend on which provider plugins are installed
            if (!jenkins.model.Jenkins.get().hasPermission(jenkins.model.Jenkins.ADMINISTER)) {
                return new StandardListBoxModel().includeCurrentValue(credentialsId);
            }
            // hosted providers and Gerrit read over HTTPS with a token or password: SSH keys are for checkout only
            io.jenkins.plugins.rjd.scm.ProviderAdapter adapter =
                    type == null ? null : io.jenkins.plugins.rjd.scm.ProviderAdapter.forType(type);
            if (adapter != null && adapter.refusesCredentials(Util.fixEmptyAndTrim(url)) != null) {
                // e.g. Bitbucket Cloud: only anonymous discovery can work, so no credential is offered
                return new StandardListBoxModel().includeEmptyValue().includeCurrentValue(credentialsId);
            }
            // filtered where the credentials are used: the API URL, else the Git host (e.g. Bitbucket, whose
            // credentials are only checked per request path)
            return credentials(
                    StandardUsernameCredentials.class,
                    adapter == null
                            ? URIRequirementBuilder.fromUri(Util.fixEmptyAndTrim(url))
                                    .build()
                            : usedAt(adapter, Util.fixEmptyAndTrim(url)),
                    credentialsId,
                    adapter == null ? CredentialsMatchers.always() : adapter.discoveryCredentials());
        }

        /** Filtered by the host jobs check out from: the checkout template's when set, else the discovery URL. */
        @org.kohsuke.stapler.verb.POST
        public ListBoxModel doFillCheckoutCredentialsIdItems(
                @QueryParameter String type,
                @QueryParameter String url,
                @QueryParameter String checkoutUrlTemplate,
                @QueryParameter String checkoutCredentialsId) {
            String template = Util.fixEmptyAndTrim(checkoutUrlTemplate);
            io.jenkins.plugins.rjd.scm.ProviderAdapter adapter =
                    type == null ? null : io.jenkins.plugins.rjd.scm.ProviderAdapter.forType(type);
            if (template != null && !template.contains("${repository}")) {
                return credentials(StandardUsernameCredentials.class, template, checkoutCredentialsId);
            }
            if (template != null) {
                // each repository has its own path: filtered on the host only, never on a placeholder's path
                return credentials(
                        StandardUsernameCredentials.class,
                        hostOnly(io.jenkins.plugins.rjd.scm.ProviderAdapter.expand(template, "repository")),
                        checkoutCredentialsId,
                        CredentialsMatchers.always());
            }
            // only the checkout host is known (each repository's path is not): never filtered on an empty path
            String base = adapter == null ? url : adapter.defaultCheckoutBase(Util.fixEmptyAndTrim(url));
            return credentials(
                    StandardUsernameCredentials.class,
                    hostOnly(base),
                    checkoutCredentialsId,
                    CredentialsMatchers.always());
        }

        @org.kohsuke.stapler.verb.POST
        public FormValidation doCheckCredentialsId(
                @QueryParameter String type, @QueryParameter String url, @QueryParameter String value) {
            if (!jenkins.model.Jenkins.get().hasPermission(jenkins.model.Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            String problem = checkDiscoveryCredentials(type, value, url);
            return problem == null ? FormValidation.ok() : FormValidation.error(problem);
        }

        /** Global credentials usable by Git; only listed to administrators. */
        private static ListBoxModel credentials(
                Class<? extends StandardUsernameCredentials> kind, String url, String current) {
            return credentials(
                    kind,
                    URIRequirementBuilder.fromUri(Util.fixEmptyAndTrim(url)).build(),
                    current,
                    CredentialsMatchers.always());
        }

        /** Scheme, host and port of {@code url}, without its path. */
        private static List<com.cloudbees.plugins.credentials.domains.DomainRequirement> hostOnly(String url) {
            return URIRequirementBuilder.fromUri(Util.fixEmptyAndTrim(url))
                    .withoutPath()
                    .build();
        }

        private static ListBoxModel credentials(
                Class<? extends StandardUsernameCredentials> kind,
                List<com.cloudbees.plugins.credentials.domains.DomainRequirement> requirements,
                String current,
                com.cloudbees.plugins.credentials.CredentialsMatcher matcher) {
            if (!jenkins.model.Jenkins.get().hasPermission(jenkins.model.Jenkins.ADMINISTER)) {
                return new StandardListBoxModel().includeCurrentValue(current);
            }
            return new StandardListBoxModel()
                    .includeEmptyValue()
                    .includeMatchingAs(
                            hudson.security.ACL.SYSTEM2, jenkins.model.Jenkins.get(), kind, requirements, matcher)
                    .includeCurrentValue(current);
        }

        @org.kohsuke.stapler.verb.POST
        public FormValidation doCheckType(@QueryParameter String value) {
            // which provider plugins are installed is system configuration
            if (!jenkins.model.Jenkins.get().hasPermission(jenkins.model.Jenkins.SYSTEM_READ)) {
                return FormValidation.ok();
            }
            if (Util.fixEmptyAndTrim(value) == null) {
                return FormValidation.ok();
            }
            String problem = ProviderRegistry.availability(value);
            return problem == null ? FormValidation.ok() : FormValidation.warning(problem);
        }

        /**
         * Checks the discovery credentials against Gerrit's REST API ({@code GET /a/accounts/self}), the same
         * HTTP authentication Git over HTTPS uses under {@code /a/}.
         */
        @org.kohsuke.stapler.verb.POST
        public FormValidation doTestConnection(
                @QueryParameter String type, @QueryParameter String url, @QueryParameter String credentialsId) {
            jenkins.model.Jenkins.get().checkPermission(jenkins.model.Jenkins.ADMINISTER);
            if (!"gerrit".equals(type)) {
                return FormValidation.warning("The connection test is available for Gerrit sources. For git remotes,"
                        + " use Preview filter and Dry run on the Repository Job Discovery page.");
            }
            if (Util.fixEmptyAndTrim(url) == null) {
                return FormValidation.error("Server URL is required");
            }
            String problem = checkDiscoveryCredentials(type, credentialsId, url);
            if (problem != null) {
                return FormValidation.error(problem);
            }
            String base = io.jenkins.plugins.rjd.util.Paths.gerritBase(url);
            // same domain filtering as the dropdown: never send a password to a host its domain excludes
            StandardUsernamePasswordCredentials c = Util.fixEmptyAndTrim(credentialsId) == null
                    ? null
                    : CredentialsMatchers.firstOrNull(
                            com.cloudbees.plugins.credentials.CredentialsProvider.lookupCredentialsInItemGroup(
                                    StandardUsernamePasswordCredentials.class,
                                    jenkins.model.Jenkins.get(),
                                    hudson.security.ACL.SYSTEM2,
                                    URIRequirementBuilder.fromUri(base).build()),
                            CredentialsMatchers.withId(credentialsId));
            java.net.URI uri;
            try {
                uri = java.net.URI.create(base + (c == null ? "/config/server/version" : "/a/accounts/self"));
            } catch (IllegalArgumentException e) {
                return FormValidation.error("Invalid server URL: " + e.getMessage());
            }
            if (uri.getHost() == null
                    || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
                return FormValidation.error("Invalid server URL: expected https://host/ (or http://)");
            }
            // a username marked secret is never echoed back
            String user = c == null || c.isUsernameSecret() ? null : c.getUsername();
            java.net.http.HttpRequest.Builder req = hudson.ProxyConfiguration.newHttpRequestBuilder(uri)
                    .timeout(answerDeadline)
                    .GET();
            if (c != null) {
                String token = c.getUsername() + ":" + c.getPassword().getPlainText();
                req.header(
                        "Authorization",
                        "Basic "
                                + java.util.Base64.getEncoder()
                                        .encodeToString(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            }
            int code;
            String body = null;
            // the request timeout ends with the headers: this deadline also covers a body a stalled proxy never ends
            // the plain-HTTP exception is for a literal loopback address only: never routed through a proxy
            try (java.net.http.HttpClient client = literalLoopback(uri.getHost())
                    ? java.net.http.HttpClient.newBuilder()
                            .proxy(java.net.http.HttpClient.Builder.NO_PROXY)
                            .build()
                    : hudson.ProxyConfiguration.newHttpClient()) {
                java.util.concurrent.atomic.AtomicBoolean expired = new java.util.concurrent.atomic.AtomicBoolean();
                var deadline = java.util.concurrent.CompletableFuture.runAsync(
                        () -> {
                            expired.set(true); // before the shutdown wakes the reader
                            client.shutdownNow();
                        },
                        java.util.concurrent.CompletableFuture.delayedExecutor(
                                answerDeadline.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS));
                try {
                    java.net.http.HttpResponse<java.io.InputStream> res;
                    try {
                        res = client.send(req.build(), java.net.http.HttpResponse.BodyHandlers.ofInputStream());
                    } catch (java.io.IOException e) {
                        String why = expired.get()
                                ? "no answer within " + answerDeadline.toSeconds() + " seconds"
                                : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                        return FormValidation.error("Cannot reach " + base + ": " + why);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return FormValidation.error("Interrupted");
                    }
                    code = res.statusCode();
                    // only a short version string or account record is expected: a 200 body is read up to a cap,
                    // and the body of any other answer is not read at all
                    try (java.io.InputStream in = res.body()) {
                        if (code == 200) {
                            byte[] bytes = in.readNBytes(MAX_ANSWER_BYTES + 1);
                            if (bytes.length > MAX_ANSWER_BYTES) {
                                return FormValidation.error("The answer from " + base + " is too large to be Gerrit's"
                                        + " (more than " + MAX_ANSWER_BYTES + " bytes): check the server URL");
                            }
                            body = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                        }
                    } catch (java.io.IOException e) {
                        String why = expired.get()
                                ? "not complete within " + answerDeadline.toSeconds() + " seconds"
                                : e.getMessage();
                        return FormValidation.error("Cannot read the answer from " + base + ": " + why);
                    }
                } finally {
                    deadline.cancel(false);
                }
            }
            if (code == 200) {
                if (c == null) {
                    // only Gerrit's version string proves it is Gerrit; a proxy's sign-in page also answers 200
                    if (!isGerritVersion(body)) {
                        return FormValidation.error("The answer from " + base + "/config/server/version is not"
                                + " Gerrit's (a sign-in page from a proxy?): check the server URL");
                    }
                    return FormValidation.warning(
                            "Reached Gerrit at " + base + " anonymously: no discovery credentials are selected");
                }
                // only Gerrit's AccountInfo proves authentication; a proxy's sign-in page can also answer 200
                net.sf.json.JSONObject account = gerritAccount(body);
                if (account == null) {
                    return FormValidation.error("The answer from " + base + "/a/accounts/self is not a Gerrit account"
                            + " (a sign-in page from a proxy?): Gerrit did not authenticate these credentials");
                }
                return FormValidation.ok("Authenticated to Gerrit"
                        + (user == null ? "" : " as " + account.optString("username", user)) + " (account "
                        + account.getLong("_account_id") + ")");
            }
            if ((code == 401 || code == 403) && c == null) {
                return FormValidation.error(
                        "Anonymous access denied by " + base + " (HTTP " + code + "): select discovery credentials");
            }
            if (code == 401 || code == 403) {
                return FormValidation.error("Gerrit rejected the credentials"
                        + (user == null ? "" : " of user '" + user + "'") + " (HTTP "
                        + code + "): the password must be that user's Gerrit HTTP password"
                        + " (Gerrit: Settings > HTTP Credentials)");
            }
            if (code == 404) {
                return FormValidation.error("No Gerrit REST API at " + base + " (HTTP 404): check the server URL");
            }
            return FormValidation.error("Unexpected answer from " + base + ": HTTP " + code);
        }
    }
}
