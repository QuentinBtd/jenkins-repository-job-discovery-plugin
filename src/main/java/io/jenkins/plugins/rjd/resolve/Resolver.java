package io.jenkins.plugins.rjd.resolve;

import io.jenkins.plugins.rjd.config.EffectiveSource;
import io.jenkins.plugins.rjd.manifest.Layers;
import io.jenkins.plugins.rjd.manifest.Manifest;
import io.jenkins.plugins.rjd.manifest.ManifestException;
import io.jenkins.plugins.rjd.manifest.YamlLoader;
import io.jenkins.plugins.rjd.scm.BranchReader;
import io.jenkins.plugins.rjd.scm.ScmReadException;
import io.jenkins.plugins.rjd.scm.Snapshot;
import io.jenkins.plugins.rjd.util.AntGlob;
import io.jenkins.plugins.rjd.util.Hashing;
import io.jenkins.plugins.rjd.util.Paths;
import io.jenkins.plugins.rjd.util.Template;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Turns one repository's manifest into desired folders and jobs.
 *
 * <p>Property precedence (low to high): plugin defaults, JCasC global defaults, source defaults, repository
 * {@code defaults}, then either the explicit pipeline declaration, or discovery rule, adjacent config file and
 * named rule override. Branches: {@code configBranch} holds the manifest; {@code discoveryBranch} (default
 * configBranch) is used for glob traversal and adjacent files; {@code branch} is the execution branch and falls
 * back to discoveryBranch (discovered) or configBranch (explicit).
 */
public final class Resolver {
    public static final int MAX_JENKINSFILE_BYTES = 1024 * 1024;
    static final Map<String, Object> PLUGIN_POST_SYNC = Map.of(
            "enabled", false,
            "events", List.of("created", "jenkinsfileChanged", "configurationChanged", "watchedFilesChanged"),
            "parameters", Map.of(),
            "quietPeriod", 0,
            "retry", Map.of("maxAttempts", 1, "delay", 60));

    private final EffectiveSource source;
    private final String repository;
    private final String remote;
    private final BranchReader reader;
    private final RepositoryResult result;
    private final List<AntGlob> destinations = new ArrayList<>();
    /** Per branch revision: each watch pattern is listed once, each file read once, whatever the jobs' lists. */
    private final Map<String, List<String>> listedCache = new HashMap<>();

    /** Paths kept in {@link #listedCache}: bounded, or many overlapping patterns would each keep the same files. */
    private int listedRetained;

    private final Map<String, byte[]> digestCache = new HashMap<>();
    /** Whether pipeline-as-yaml is installed, looked up on the first YAML job only. */
    private Boolean yamlPlugin;
    /** stable id -> every job path declaring it, recorded before any read can fail */
    private final Map<String, List<String>> declaredIds = new TreeMap<>();

    /** Paths declared both as a job and as a folder: neither may be created, not even as an implicit parent. */
    private final Set<String> rejectedFolders = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    public Resolver(EffectiveSource source, String repository, String remote, BranchReader reader) {
        this.source = source;
        this.repository = repository;
        this.remote = remote == null ? null : remote.trim(); // the value Jenkins' Git plugin stores
        this.reader = reader;
        this.result = new RepositoryResult(source.name(), repository);
        for (String d : source.trust().getDestinations()) {
            destinations.add(AntGlob.compile(d, true));
        }
    }

    /**
     * Strict UTF-8: a damaged byte must be a read error, never a replacement character that silently changes a
     * pattern (and so makes existing jobs look undeclared).
     */
    static String utf8(byte[] bytes, String path) throws IOException {
        try {
            return StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new IOException(path + " is not valid UTF-8", e);
        }
    }

    /** HTTP(S) user info, or an explicit password in any URL; a plain SSH user ({@code ssh://git@host}) is fine. */
    public static boolean embedsCredentials(String url) {
        if (url == null) {
            return false;
        }
        String u = url.trim();
        // a query string on an HTTP(S) Git URL is how tokens are passed (?access_token=...): Git needs none
        return u.matches("(?i)https?://[^/@]+@.*")
                || u.matches("(?i)[a-z][a-z0-9+.-]*://[^/@:]*:[^/@]*@.*")
                || u.matches("(?i)https?://[^?#]*\\?.*");
    }

    public RepositoryResult resolve() throws InterruptedException {
        // the checkout URL is written into every job's config.xml: a token in it would reach anyone reading jobs
        if (remote != null && remote.contains("$")) {
            // the Git plugin expands variables in the URL at checkout: the approved text would not be what runs
            result.errors.add("the checkout URL of " + repository + " still contains a variable ('$') after"
                    + " ${repository} substitution; jobs left untouched");
            return result;
        }
        if (embedsCredentials(remote)) {
            result.errors.add("the checkout URL of " + repository + " embeds credentials: remove them from the URL"
                    + " and select checkout credentials (checkoutCredentialsId) instead; jobs left untouched");
            return result;
        }
        if (source.checkoutCredentialsId() != null
                && remote != null
                && !io.jenkins.plugins.rjd.config.DiscoverySource.secureForGitPasswords(remote)) {
            // jobs would send the checkout password (or the inherited discovery token) in clear
            result.errors.add("the checkout URL of " + repository + " is plain http:// while checkout credentials"
                    + " are set: use https:// or SSH; jobs left untouched");
            return result;
        }
        String configBranch = source.configBranch();
        if (configBranch == null) {
            result.errors.add("configBranch is not set for source " + source.name() + " or in defaults");
            return result;
        }
        Manifest manifest;
        try {
            Snapshot config = reader.branch(configBranch);
            byte[] bytes = config.read(source.configPath(), YamlLoader.MAX_BYTES);
            if (bytes == null) {
                result.status = RepositoryResult.Status.ABSENT;
                return result;
            }
            manifest = Manifest.parse(utf8(bytes, source.configPath()), source.configPath());
        } catch (ManifestException e) {
            result.status = RepositoryResult.Status.INVALID;
            result.errors.addAll(e.errors());
            return result;
        } catch (IOException e) {
            result.errors.add(describe(e, configBranch));
            return result;
        }
        result.status = RepositoryResult.Status.OK;

        Map<String, Object> base = new LinkedHashMap<>();
        base.put("lightweight", source.lightweight());
        Map<String, Object> ps = Layers.merge(PLUGIN_POST_SYNC, source.globalPostSync());
        ps = Layers.merge(ps, source.sourcePostSync());
        base.put("postSync", ps);
        Map<String, Object> repoBase = Layers.merge(base, manifest.defaults());

        // duplicate folder paths are rejected by Manifest.parse, so each folder is declared once here
        for (Manifest.Folder f : manifest.folders()) {
            String where = "folders[" + f.index() + "]";
            if (checkDestination(f.path(), where)) {
                String label = f.displayName() == null
                        ? null
                        : Template.render(
                                f.displayName(), Map.of("name", Paths.leaf(f.path()), "repository", repository));
                result.folders.add(
                        new DesiredFolder(f.path(), hudson.Util.fixEmptyAndTrim(label), f.description(), true));
            }
            for (int i = 0; i < f.pipelines().size(); i++) {
                explicit(f, f.pipelines().get(i), where + ".pipelines[" + i + "]", repoBase, configBranch);
            }
            for (int i = 0; i < f.rules().size(); i++) {
                discover(f, f.rules().get(i), where + ".discovery[" + i + "]", repoBase, configBranch);
            }
        }
        detectCollisions();
        addImplicitParents();
        return result;
    }

    private void explicit(
            Manifest.Folder f,
            Map<String, Object> decl,
            String where,
            Map<String, Object> repoBase,
            String configBranch)
            throws InterruptedException {
        Map<String, Object> props = Layers.merge(repoBase, decl);
        String name = (String) decl.get("name");
        String branch = props.containsKey("branch") ? (String) props.get("branch") : configBranch;
        Map<String, String> vars = Map.of(
                "name",
                name,
                "repository",
                repository,
                "parentDirectory",
                Paths.parent((String) decl.get("scriptPath")),
                "fileName",
                Paths.leaf((String) decl.get("scriptPath")),
                "branch",
                branch);
        build(
                Paths.join(f.path(), name),
                (String) decl.get("id"),
                where,
                (String) decl.get("scriptPath"),
                branch,
                configBranch,
                List.of(configBranch),
                props,
                vars);
    }

    @SuppressWarnings("unchecked")
    private void discover(
            Manifest.Folder f,
            Map<String, Object> rule,
            String where,
            Map<String, Object> repoBase,
            String configBranch)
            throws InterruptedException {
        String discoveryBranch = (String) rule.getOrDefault("discoveryBranch", configBranch);
        AntGlob glob = AntGlob.compile((String) rule.get("pattern"), true);
        Map<String, Object> overrides = (Map<String, Object>) rule.getOrDefault("overrides", Map.of());
        Set<String> usedOverrides = new HashSet<>();
        Map<String, Object> ruleProps = new LinkedHashMap<>(rule);
        for (String k : List.of("pattern", "discoveryBranch", "nameStrategy", "configFile", "overrides")) {
            ruleProps.remove(k);
        }
        Snapshot snap;
        List<String> matches;
        try {
            snap = reader.branch(discoveryBranch);
            matches = snap.list(glob, source.scan().getMaxFiles());
        } catch (IOException e) {
            // Unknown set of jobs for this rule: protect everything previously provisioned in this folder.
            result.errors.add(where + ": " + describe(e, discoveryBranch));
            result.itemErrors.put(RepositoryResult.ruleKey(f.path()), where + ": discovery incomplete");
            return;
        }
        for (String match : matches) {
            checkInterrupted();
            String parentDir = Paths.parent(match);
            String name = Paths.leaf(parentDir);
            String fullName = Paths.join(f.path(), name.isEmpty() ? "?" : name);
            if (parentDir.isEmpty()) {
                result.errors.add(where + ": cannot derive a valid job name from '" + match + "'");
                continue;
            }
            if (Paths.checkItemName(name) != null) {
                String why = where + ": cannot derive a valid job name from '" + match + "'";
                if (Paths.acceptedByOlderRule(name)) {
                    // valid but for trailing dots, which an older rule accepted (and a controller may allow): it
                    // still claims its path, so a job created there before is protected, never an orphan
                    fail(fullName, why);
                } else {
                    // any other refused name never named a job, and must claim no path (not "<folder>/*", nor
                    // a sibling it equals ignoring case)
                    result.errors.add(why);
                }
                continue;
            }
            Map<String, Object> props = Layers.merge(repoBase, ruleProps);
            String configFile = (String) rule.get("configFile");
            if (configFile != null) {
                String local = Paths.join(parentDir, configFile);
                try {
                    byte[] bytes = snap.read(local, YamlLoader.MAX_BYTES);
                    if (bytes != null) {
                        props = Layers.merge(props, Manifest.parseLocal(utf8(bytes, local), local));
                    }
                } catch (ManifestException e) {
                    fail(fullName, String.join("; ", e.errors()));
                    continue;
                } catch (IOException e) {
                    fail(fullName, local + ": " + describe(e, discoveryBranch));
                    continue;
                }
            }
            if (overrides.containsKey(name)) {
                usedOverrides.add(name);
                props = Layers.merge(props, (Map<String, Object>) overrides.get(name));
            }
            String branch = props.containsKey("branch") ? (String) props.get("branch") : discoveryBranch;
            Map<String, String> vars = Map.of(
                    "name",
                    name,
                    "repository",
                    repository,
                    "parentDirectory",
                    parentDir,
                    "fileName",
                    Paths.leaf(match),
                    "branch",
                    branch);
            // the adjacent config file was read from the discovery branch: it shaped the job's settings too
            List<String> settingsBranches = discoveryBranch.equals(configBranch)
                    ? List.of(configBranch)
                    : List.of(configBranch, discoveryBranch);
            build(
                    fullName,
                    null,
                    where + " (" + match + ")",
                    match,
                    branch,
                    configBranch,
                    settingsBranches,
                    props,
                    vars);
        }
        for (String k : overrides.keySet()) {
            if (!usedOverrides.contains(k)) {
                result.warnings.add(where + ".overrides." + k + ": matches no discovered pipeline");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void build(
            String fullName,
            String id,
            String origin,
            String scriptPath,
            String branch,
            String configBranch,
            List<String> settingsBranches,
            Map<String, Object> props,
            Map<String, String> vars)
            throws InterruptedException {
        if (id != null) {
            declaredIds.computeIfAbsent(id, k -> new ArrayList<>()).add(fullName);
        }
        if (fullName.length() > Paths.MAX_PATH) {
            fail(fullName, origin + ": job path longer than " + Paths.MAX_PATH + " characters");
            return;
        }
        if (!checkDestination(fullName, origin)) {
            return;
        }
        // Jenkins trims the script path and expands $VARS in it and in the branch: what it loads would not be what
        // was read and hashed here
        for (String v : List.of(scriptPath, branch)) {
            if (v.contains("$") || !v.equals(v.strip())) {
                fail(fullName, origin + ": '" + v + "' would be rewritten by Jenkins (no '$', no surrounding spaces)");
                return;
            }
        }
        // before any repository read: a job Jenkins cannot create must not use up the scan's read time
        boolean yaml = "yaml".equals(props.get("definition"));
        if (yaml && yamlPlugin == null) {
            yamlPlugin = jenkins.model.Jenkins.get().getPlugin("pipeline-as-yaml") != null;
        }
        if (yaml && !yamlPlugin) {
            fail(fullName, origin + ": definition 'yaml' needs the pipeline-as-yaml plugin, which is not installed");
            return;
        }
        // as Jenkins stores it (trimmed, blank = none): otherwise every scan sees a difference it cannot remove
        String displayName = props.containsKey("displayName")
                ? hudson.Util.fixEmptyAndTrim(Template.render((String) props.get("displayName"), vars))
                : null;
        List<String> watch = (List<String>) props.getOrDefault("watchPaths", List.of());
        String jenkinsfileHash;
        String watchedHash = null;
        String revision;
        try {
            Snapshot exec = reader.branch(branch);
            revision = exec.revision();
            // jobs sharing a Jenkinsfile at one revision read and hash it once (its own size limit, its own key)
            String scriptKey = "script\n" + exec.branch() + "\n" + revision + "\n" + scriptPath;
            byte[] digest = digestCache.get(scriptKey);
            if (digest == null) {
                byte[] script = exec.read(scriptPath, MAX_JENKINSFILE_BYTES);
                if (script == null) {
                    fail(fullName, origin + ": " + scriptPath + " not found on branch " + branch);
                    return;
                }
                digest = Hashing.sha256().digest(script);
                digestCache.put(scriptKey, digest);
            }
            jenkinsfileHash = Hashing.hex(digest);
            if (!watch.isEmpty()) {
                watchedHash = watchedHash(exec, watch);
            }
        } catch (IOException e) {
            fail(fullName, origin + ": " + describe(e, branch));
            return;
        }
        Map<String, Object> postSync = (Map<String, Object>) props.get("postSync");
        boolean lightweight = Boolean.TRUE.equals(props.get("lightweight"));
        boolean disabled = Boolean.TRUE.equals(props.get("disabled"));
        String description = (String) props.get("description");
        Map<String, Object> managed = new TreeMap<>();
        managed.put("remote", remote);
        managed.put("credentialsId", source.checkoutCredentialsId());
        managed.put("branch", branch);
        managed.put("scriptPath", scriptPath);
        managed.put("lightweight", lightweight);
        if (yaml) {
            managed.put("definition", "yaml"); // only then: Groovy jobs keep the hash applied before YAML support
        }
        managed.put("displayName", displayName);
        managed.put("description", description);
        managed.put("disabled", disabled);
        managed.put("watchPaths", watch);
        managed.put("postSync", postSync);
        managed.put("id", id);
        result.jobs.add(new DesiredJob(
                fullName,
                id,
                origin,
                remote,
                source.checkoutCredentialsId(),
                scriptPath,
                branch,
                configBranch,
                lightweight,
                yaml,
                displayName,
                description,
                disabled,
                postSync,
                revision,
                jenkinsfileHash,
                watchedHash,
                Hashing.sha256(Hashing.canonical(managed)),
                settingsBranches));
    }

    /** Content fingerprint over sorted paths; additions, changes and removals all change it. */
    private String watchedHash(Snapshot exec, List<String> patterns) throws IOException, InterruptedException {
        String at = exec.branch() + "\n" + exec.revision() + "\n";
        Set<String> files = new java.util.TreeSet<>();
        for (String p : patterns) {
            checkInterrupted();
            List<String> listed = listedCache.get(at + p);
            if (listed == null) {
                listed = exec.list(AntGlob.compile(p, true), source.scan().getMaxFiles());
                // past the bound a listing is used once and not kept (listed again by the next job that needs it)
                if (listedRetained + listed.size() <= 4L * source.scan().getMaxFiles()) {
                    listedCache.put(at + p, listed);
                    listedRetained += listed.size();
                }
            }
            files.addAll(listed);
            if (files.size() > source.scan().getMaxFiles()) {
                throw new ScmReadException(
                        ScmReadException.Kind.LIMIT,
                        "watchPaths match more than " + source.scan().getMaxFiles() + " files");
            }
        }
        MessageDigest all = Hashing.sha256();
        for (String f : files) {
            checkInterrupted();
            byte[] digest = digestCache.get(at + f);
            if (digest == null) {
                byte[] content = exec.read(f, MAX_JENKINSFILE_BYTES * 4);
                digest = content == null ? new byte[0] : Hashing.sha256().digest(content);
                digestCache.put(at + f, digest);
            }
            all.update(f.getBytes(StandardCharsets.UTF_8));
            all.update((byte) 0);
            all.update(digest);
            all.update((byte) '\n');
        }
        return Hashing.hex(all.digest());
    }

    /** A read past its deadline is cancelled by interruption: stop between files, not only inside a blocking call. */
    private static void checkInterrupted() throws InterruptedException {
        if (Thread.interrupted()) {
            throw new InterruptedException("repository read cancelled");
        }
    }

    private boolean checkDestination(String path, String origin) {
        if (destinations.stream().noneMatch(g -> g.matches(path))) {
            fail(path, origin + ": destination '" + path + "' is not allowed for source " + source.name());
            return false;
        }
        return true;
    }

    private void fail(String fullName, String raw) {
        String message = io.jenkins.plugins.rjd.scan.ScanService.redact(raw); // also becomes a saved plan action
        result.itemErrors.put(fullName, message);
        result.errors.add(message);
    }

    /** Duplicate job paths, stable IDs, or a job path equal to a folder path: all contenders become errors. */
    private void detectCollisions() {
        // Jenkins item names are case-insensitive: "a/Deploy" and "a/deploy" are the same item
        Map<String, List<DesiredJob>> byPath = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (DesiredJob j : result.jobs) {
            byPath.computeIfAbsent(j.fullName(), k -> new ArrayList<>()).add(j);
        }
        Set<String> folderPaths = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        result.folders.forEach(f -> folderPaths.add(f.path()));
        // a job that failed to resolve is still declared: its path cannot become a folder either
        result.itemErrors.keySet().stream().filter(folderPaths::contains).forEach(rejectedFolders::add);
        Set<DesiredJob> bad = new HashSet<>();
        byPath.forEach((p, l) -> {
            if (folderPaths.contains(p)) {
                rejectedFolders.add(p); // neither the job nor the folder: creating one would block the other
            }
            if (l.size() > 1 || folderPaths.contains(p) || result.itemErrors.containsKey(p)) {
                bad.addAll(l);
                // a few origins name the problem; thousands of matches would only grow the message
                List<String> origins =
                        l.stream().map(DesiredJob::origin).limit(10).toList();
                String more = l.size() > 10 ? " and " + (l.size() - 10) + " more" : "";
                result.itemErrors.merge(p, "collision: " + origins + more, (a, b) -> a + "; " + b);
            }
        });
        // declarations whose Jenkinsfile could not be read count too: a read error must not pick the winner
        declaredIds.forEach((id, paths) -> {
            if (paths.size() > 1) {
                paths.forEach(p -> {
                    result.itemErrors.put(p, "duplicate stable id '" + id + "'");
                    bad.addAll(byPath.getOrDefault(p, List.of()));
                });
            }
        });
        // a job path may not be an ancestor of another job: both become errors, so both stay protected
        for (DesiredJob k : result.jobs) {
            for (String a = Paths.parent(k.fullName()); !a.isEmpty(); a = Paths.parent(a)) {
                List<DesiredJob> ancestors = byPath.get(a);
                if (ancestors != null) {
                    bad.add(k);
                    bad.addAll(ancestors);
                    result.itemErrors.put(k.fullName(), "an ancestor path '" + a + "' is also declared as a job");
                    for (DesiredJob j : ancestors) {
                        result.itemErrors.put(j.fullName(), "job path is also used as a folder by " + k.origin());
                    }
                }
            }
        }
        if (!bad.isEmpty()) {
            // one line per path (as Jenkins compares names), formatted once, however many jobs collide there
            Set<String> paths = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            bad.forEach(j -> paths.add(j.fullName()));
            paths.forEach(p -> result.errors.add(p + ": " + result.itemErrors.get(p)));
            result.jobs.removeAll(bad);
        }
        result.folders.removeIf(f -> rejectedFolders.contains(f.path()));
        // anything that needs a rejected folder as parent is an error too, never a reason to recreate it
        result.folders.removeIf(f -> requiresRejected(f.path()));
        result.jobs.removeIf(j -> requiresRejected(j.fullName()));
    }

    private boolean requiresRejected(String path) {
        for (String a = Paths.parent(path); !a.isEmpty(); a = Paths.parent(a)) {
            if (rejectedFolders.contains(a)) {
                String msg = "requires folder '" + a + "', rejected because it is also declared as a job";
                result.itemErrors.put(path, msg);
                result.errors.add(path + ": " + msg);
                return true;
            }
        }
        return false;
    }

    private void addImplicitParents() {
        Set<String> have = new HashSet<>();
        result.folders.forEach(f -> have.add(f.path()));
        List<String> needed = new ArrayList<>();
        result.jobs.forEach(j -> needed.add(j.folder()));
        result.folders.forEach(f -> needed.add(Paths.parent(f.path())));
        for (String p : needed) {
            // implicit parents carry no metadata; the planner only creates them inside allowed destinations
            while (!p.isEmpty() && !rejectedFolders.contains(p) && have.add(p)) {
                result.folders.add(new DesiredFolder(p, null, null, false));
                p = Paths.parent(p);
            }
        }
        result.folders.sort(java.util.Comparator.comparing(DesiredFolder::path));
    }

    static String describe(IOException e, String branch) {
        if (e instanceof ScmReadException s) {
            return switch (s.kind()) {
                case BRANCH_NOT_FOUND -> "branch '" + branch + "' not found";
                default -> s.getMessage();
            };
        }
        // the same wording as a read that throws out of the resolver: an auth failure says so, the same way
        return "branch '" + branch + "': " + io.jenkins.plugins.rjd.scan.ScanService.explain(e);
    }
}
