package io.jenkins.plugins.rjd.config;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ExtensionList;
import hudson.scheduler.CronTabList;
import hudson.scheduler.Hash;
import io.jenkins.plugins.rjd.scm.ProviderRegistry;
import io.jenkins.plugins.rjd.util.AntGlob;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import jenkins.model.GlobalConfiguration;
import jenkins.model.GlobalConfigurationCategory;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.StaplerRequest2;

/** Global configuration, exposed in Manage Jenkins and to JCasC as {@code unclassified.repositoryJobDiscovery}. */
@Extension
@Symbol("repositoryJobDiscovery")
public class RepositoryJobDiscoveryConfiguration extends GlobalConfiguration {
    private static final Logger LOGGER = Logger.getLogger(RepositoryJobDiscoveryConfiguration.class.getName());
    static final Logger AUDIT = Logger.getLogger("io.jenkins.plugins.rjd.audit");

    private boolean enabled = true;
    /** Post-sync builds running at once, across all jobs; volatile: read by the queue without the save lock. */
    private volatile int maxConcurrentPostSyncBuilds = DEFAULT_MAX_CONCURRENT_POST_SYNC_BUILDS;

    public static final int DEFAULT_MAX_CONCURRENT_POST_SYNC_BUILDS = 10;
    private DiscoveryDefaults defaults;
    private List<DiscoverySource> sources = List.of();

    /**
     * Changes on every configuration save that changes something; in-flight scans stop applying when it moved.
     * Static and only increasing: a reloaded (new) configuration instance never reuses a number that caches
     * already saw.
     */
    private static final java.util.concurrent.atomic.AtomicLong GENERATION =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Held while a scan checks that its configuration is current and applies one action, and while a change is
     * published: a saved change either stops the action, or waits for that one action to end (never for a whole
     * plan) and stops the next. Fair, so a waiting save goes before the scan's next action.
     */
    public static final java.util.concurrent.locks.ReentrantLock MUTATIONS =
            new java.util.concurrent.locks.ReentrantLock(true);

    private void publish(Runnable change) {
        MUTATIONS.lock();
        try {
            change.run();
            save();
        } finally {
            MUTATIONS.unlock();
        }
    }

    public RepositoryJobDiscoveryConfiguration() {
        GENERATION.incrementAndGet();
        load();
        saved = getConfigFile().getXStream().toXML(this); // the first save after a restart may be unchanged too
    }

    public long getGeneration() {
        return GENERATION.get();
    }

    /** What the last save wrote: saving it again (an unrelated "Save" of the system page, a JCasC reload) is no change. */
    private transient String saved;

    @Override
    public synchronized void save() {
        String xml = getConfigFile().getXStream().toXML(this);
        if (!xml.equals(saved)) {
            GENERATION.incrementAndGet();
        }
        saved = xml;
        super.save();
    }

    public static RepositoryJobDiscoveryConfiguration get() {
        return ExtensionList.lookupSingleton(RepositoryJobDiscoveryConfiguration.class);
    }

    public boolean isEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(boolean enabled) {
        publish(() -> this.enabled = enabled);
    }

    public int getMaxConcurrentPostSyncBuilds() {
        return maxConcurrentPostSyncBuilds;
    }

    @DataBoundSetter
    public void setMaxConcurrentPostSyncBuilds(int max) {
        checkMaxConcurrent(max);
        publish(() -> this.maxConcurrentPostSyncBuilds = max);
    }

    private static void checkMaxConcurrent(int max) {
        if (max < 1) {
            throw new IllegalArgumentException("maxConcurrentPostSyncBuilds: must be at least 1");
        }
    }

    public DiscoveryDefaults getDefaults() {
        return defaults;
    }

    @DataBoundSetter
    public void setDefaults(DiscoveryDefaults defaults) {
        validateDefaults(defaults);
        publish(() -> this.defaults = defaults);
    }

    @NonNull
    public List<DiscoverySource> getSources() {
        return sources;
    }

    /** @throws IllegalArgumentException on structural errors, so JCasC and the form fail loudly. */
    @DataBoundSetter
    public void setSources(List<DiscoverySource> sources) {
        List<DiscoverySource> list = sources == null ? List.of() : List.copyOf(sources);
        List<String> errors = validateSources(list);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Invalid repositoryJobDiscovery sources: " + String.join("; ", errors));
        }
        publish(() -> this.sources = list);
        for (DiscoverySource s : list) {
            String problem = ProviderRegistry.availability(s.getType());
            if (problem != null) {
                LOGGER.log(Level.WARNING, "Source {0}: {1}", new Object[] {s.getName(), problem});
            }
        }
    }

    public DiscoverySource getSource(String name) {
        return sources.stream()
                .filter(s -> s.getName().equals(name))
                .findFirst()
                .orElse(null);
    }

    public EffectiveSource effective(DiscoverySource s) {
        return EffectiveSource.of(defaults, s);
    }

    @Override
    public boolean configure(StaplerRequest2 req, JSONObject json) throws FormException {
        JSONObject form = (JSONObject) normalize(json);
        boolean newEnabled = form.optBoolean("enabled", true);
        Object max = form.opt("maxConcurrentPostSyncBuilds");
        int newMax;
        try { // strict: "1.9" or "abc" must not save another limit than the one typed
            newMax = max == null
                    ? DEFAULT_MAX_CONCURRENT_POST_SYNC_BUILDS
                    : Integer.parseInt(max.toString().trim());
            checkMaxConcurrent(newMax);
        } catch (IllegalArgumentException e) { // NumberFormatException included
            throw new FormException(
                    "maxConcurrentPostSyncBuilds: must be a whole number of at least 1", "maxConcurrentPostSyncBuilds");
        }
        DiscoveryDefaults newDefaults;
        List<DiscoverySource> newSources;
        // bind and validate a complete new configuration first; the live one is only replaced if it is valid
        try {
            Object d = form.opt("defaults");
            newDefaults = d instanceof JSONObject dj && !dj.isNullObject() && !dj.isEmpty()
                    ? req.bindJSON(DiscoveryDefaults.class, dj)
                    : null;
            Object s = form.opt("sources");
            newSources = s == null || s instanceof JSONObject so && so.isNullObject()
                    ? List.of()
                    : List.copyOf(req.bindJSONToList(DiscoverySource.class, s));
            validateDefaults(newDefaults);
            List<String> errors = validateSources(newSources);
            if (!errors.isEmpty()) {
                throw new IllegalArgumentException(String.join("; ", errors));
            }
        } catch (IllegalArgumentException e) {
            throw new FormException(e.getMessage(), "sources");
        }
        publish(() -> {
            this.enabled = newEnabled;
            this.maxConcurrentPostSyncBuilds = newMax;
            this.defaults = newDefaults;
            this.sources = newSources;
        });
        AUDIT.info(() -> "configuration updated by "
                + jenkins.model.Jenkins.getAuthentication2().getName());
        return true;
    }

    /** Form fields edited as one value per line. */
    private static final Set<String> LIST_FIELDS =
            Set.of("includes", "excludes", "events", "trustedBranches", "destinations");

    /** Suffix of the checkbox that says a nullable list is set here (possibly empty) rather than inherited. */
    static final String OVERRIDE = "_override";

    /**
     * Form conventions: a blank field means "inherit" (left unset), and multi-line text areas are lists,
     * so the form binds to exactly the same objects as JCasC. Nullable lists carry an override checkbox:
     * unchecked = inherit, checked = exactly these values, where an empty list means "none".
     */
    static Object normalize(Object value) {
        if (value instanceof JSONObject o) {
            JSONObject out = new JSONObject();
            for (Object k : o.keySet()) {
                String key = (String) k;
                Object v = o.get(key);
                if (key.endsWith(OVERRIDE)) {
                    continue;
                }
                if (v instanceof String str && LIST_FIELDS.contains(key)) {
                    net.sf.json.JSONArray a = new net.sf.json.JSONArray();
                    str.lines().map(String::trim).filter(x -> !x.isEmpty()).forEach(a::add);
                    boolean explicit = o.containsKey(key + OVERRIDE);
                    if (explicit
                            ? o.optBoolean(key + OVERRIDE)
                            : !a.isEmpty() || key.equals("includes") || key.equals("excludes")) {
                        out.put(key, a);
                    }
                } else if (!(v instanceof String str && str.isBlank()) || key.equals("value")) {
                    // a parameter's value is the one field where empty means "" rather than "inherit"
                    out.put(key, normalize(v));
                }
            }
            // a repeatable with no rows sends nothing: its override checkbox says "none" rather than "inherit"
            for (Object k : o.keySet()) {
                String key = (String) k;
                String field = key.endsWith(OVERRIDE) ? key.substring(0, key.length() - OVERRIDE.length()) : null;
                if (field != null && !LIST_FIELDS.contains(field) && o.optBoolean(key) && !out.containsKey(field)) {
                    out.put(field, new net.sf.json.JSONArray());
                }
            }
            return out;
        }
        if (value instanceof net.sf.json.JSONArray a) {
            net.sf.json.JSONArray out = new net.sf.json.JSONArray();
            a.forEach(x -> out.add(normalize(x)));
            return out;
        }
        return value;
    }

    @NonNull
    @Override
    public GlobalConfigurationCategory getCategory() {
        return GlobalConfigurationCategory.get(GlobalConfigurationCategory.Unclassified.class);
    }

    // XStream hook
    protected Object readResolve() {
        if (sources == null) {
            sources = List.of();
        }
        return this;
    }

    private static void validateDefaults(DiscoveryDefaults d) {
        if (d == null) {
            return;
        }
        List<String> errors = new ArrayList<>();
        validateCommon("defaults", d.getConfigPath(), d.getConfigBranch(), d.getScan(), d.getTrust(), errors);
        validatePostSync("defaults", d.getPostSync(), errors);
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", errors));
        }
    }

    /** Structural validation shared by UI, JCasC and tests. Provider availability is reported separately. */
    public static List<String> validateSources(List<DiscoverySource> list) {
        List<String> errors = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < list.size(); i++) {
            DiscoverySource s = list.get(i);
            String where = "sources[" + i + "]";
            if (s.getName() == null || !s.getName().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
                errors.add(where + ".name: required, [A-Za-z0-9._-], max 64 characters");
                continue;
            }
            where = "sources[" + s.getName() + "]";
            if (!names.add(s.getName())) {
                errors.add(where + ": duplicate source name");
            }
            if (s.getType() == null) {
                errors.add(where + ".type: required");
            }
            try {
                RepositoryMatcher.of(s.getRepositories(), ProviderRegistry.caseSensitive(s.getType()));
            } catch (IllegalArgumentException e) {
                errors.add(where + "." + e.getMessage());
            }
            io.jenkins.plugins.rjd.scm.ProviderAdapter adapter =
                    s.getType() == null ? null : io.jenkins.plugins.rjd.scm.ProviderAdapter.forType(s.getType());
            if (adapter != null) {
                for (String e : adapter.configErrors(s)) {
                    errors.add(where + "." + e);
                }
            }
            validateCommon(where, s.getConfigPath(), s.getConfigBranch(), s.getScan(), s.getTrust(), errors);
            validatePostSync(where, s.getPostSync(), errors);
            // before any save path: a token in these URLs would land in the global configuration and its backups
            String hint = ": the URL embeds credentials; remove them and select credentials instead";
            if (io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(s.getUrl())) {
                errors.add(where + ".url" + hint);
            }
            if (s.getCheckoutUrlTemplate() == null) {
                // without a template the declared remote is the checkout URL: the same check applies to it
                for (GitRemote r : s.getRemotes()) {
                    if (r.getRemote() != null && r.getRemote().contains("$")) {
                        errors.add(where + ".remotes[" + r.getRepository() + "]: a '$' in the URL would be expanded by"
                                + " the Git plugin at checkout");
                    }
                }
            } else if (io.jenkins.plugins.rjd.scm.ProviderAdapter.expand(s.getCheckoutUrlTemplate(), "repository")
                    .contains("$")) {
                errors.add(where + ".checkoutUrlTemplate: only ${repository} may be substituted; any other '$'"
                        + " would be expanded by the Git plugin at checkout");
            }
            if (io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(s.getCheckoutUrlTemplate())) {
                errors.add(where + ".checkoutUrlTemplate" + hint);
            }
            Set<String> remoteIds = new HashSet<>();
            boolean caseSensitive = ProviderRegistry.caseSensitive(s.getType());
            for (GitRemote r : s.getRemotes()) {
                if (r.getRepository() == null) {
                    errors.add(where + ".remotes: every remote needs a repository"); // the URL is not echoed
                    continue;
                }
                // "app" and "/app/" are one repository: refused here, not only when the source is scanned
                if (!remoteIds.add(RepositoryMatcher.normalizeId(r.getRepository(), caseSensitive))) {
                    errors.add(where + ".remotes: repository '" + r.getRepository() + "' is declared more than once");
                }
                if (hudson.Util.fixEmptyAndTrim(r.getRemote()) == null) {
                    errors.add(where + ".remotes[" + r.getRepository() + "]: a remote URL is required");
                }
                if (RepositoryMatcher.normalizeId(r.getRepository(), true).isEmpty()) {
                    // "/" names nothing: its listing would be complete and empty, so its jobs would look orphaned
                    errors.add(where + ".remotes: repository '" + r.getRepository() + "' is empty once normalized");
                }
                if (io.jenkins.plugins.rjd.resolve.Resolver.embedsCredentials(r.getRemote())) {
                    errors.add(where + ".remotes[" + r.getRepository() + "]" + hint);
                }
            }
        }
        return errors;
    }

    /** Same rules as a repository's postSync: valid names, a value for each, bounded retry and quiet period. */
    private static void validatePostSync(String where, PostSyncSettings ps, List<String> errors) {
        if (ps == null) {
            return;
        }
        if (ps.getParameters() != null) {
            Set<String> seen = new HashSet<>();
            for (PostSyncParameter p : ps.getParameters()) {
                if (p.getName() == null || !p.getName().matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}")) {
                    errors.add(where + ".postSync.parameters: invalid name '" + p.getName() + "'");
                } else if (p.getValue() == null) {
                    errors.add(where + ".postSync.parameters." + p.getName() + ": a value is required");
                } else if (!seen.add(p.getName())) {
                    errors.add(where + ".postSync.parameters." + p.getName() + ": duplicate name");
                }
            }
        }
        List<String> layer = new ArrayList<>();
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<>(ps.toLayer());
        m.remove("parameters"); // checked above: admin values are strings, possibly empty
        io.jenkins.plugins.rjd.manifest.Schema.checkPostSync(m, where + ".postSync", layer);
        errors.addAll(layer);
    }

    private static void validateCommon(
            String where,
            String configPath,
            String configBranch,
            ScanSettings scan,
            TrustSettings trust,
            List<String> errors) {
        // the same rules on every layer: an invalid inherited default would make manifests look absent
        if (configPath != null && io.jenkins.plugins.rjd.util.Paths.checkRepoPath(configPath) != null) {
            errors.add(where + ".configPath: " + io.jenkins.plugins.rjd.util.Paths.checkRepoPath(configPath));
        }
        if (configBranch != null && io.jenkins.plugins.rjd.manifest.Schema.checkBranch(configBranch) != null) {
            errors.add(where + ".configBranch: " + io.jenkins.plugins.rjd.manifest.Schema.checkBranch(configBranch));
        }
        if (scan != null) {
            if (scan.getCron() != null) {
                try {
                    CronTabList.create(scan.getCron(), Hash.from("validate"));
                } catch (Exception e) {
                    errors.add(where + ".scan.cron: " + e.getMessage());
                }
            }
            if (scan.getParallelism() != null && (scan.getParallelism() < 1 || scan.getParallelism() > 64)) {
                errors.add(where + ".scan.parallelism: must be between 1 and 64");
            }
            if (scan.getTimeoutSeconds() != null && (scan.getTimeoutSeconds() < 1 || scan.getTimeoutSeconds() > 3600)) {
                errors.add(where + ".scan.timeoutSeconds: must be between 1 and 3600");
            }
            if (scan.getMaxFiles() != null && scan.getMaxFiles() < 1) {
                errors.add(where + ".scan.maxFiles: must be at least 1");
            }
        }
        if (trust != null) {
            for (List<String> l : java.util.Arrays.asList(trust.getTrustedBranches(), trust.getDestinations())) {
                if (l != null) {
                    for (String p : l) {
                        try {
                            AntGlob.compile(p, true);
                        } catch (IllegalArgumentException e) {
                            errors.add(where + ".trust: " + e.getMessage());
                        }
                    }
                }
            }
        }
    }
}
