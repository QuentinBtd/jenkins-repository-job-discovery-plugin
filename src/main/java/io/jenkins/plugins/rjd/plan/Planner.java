package io.jenkins.plugins.rjd.plan;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import hudson.model.Item;
import hudson.model.Queue;
import io.jenkins.plugins.rjd.config.AdoptionPolicy;
import io.jenkins.plugins.rjd.config.DriftPolicy;
import io.jenkins.plugins.rjd.config.EffectiveSource;
import io.jenkins.plugins.rjd.config.ExplicitAdoption;
import io.jenkins.plugins.rjd.config.PostSyncEvent;
import io.jenkins.plugins.rjd.ownership.ManagedFolderProperty;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import io.jenkins.plugins.rjd.plan.PlanAction.Type;
import io.jenkins.plugins.rjd.resolve.DesiredFolder;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import io.jenkins.plugins.rjd.resolve.RepositoryResult;
import io.jenkins.plugins.rjd.util.AntGlob;
import io.jenkins.plugins.rjd.util.Hashing;
import io.jenkins.plugins.rjd.util.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;

/**
 * Computes a plan from resolved repositories and the current Jenkins items. Pure with respect to Jenkins state:
 * it only reads, so dry runs use the very same code path as real scans.
 */
public final class Planner {
    private final EffectiveSource source;
    private final List<RepositoryResult> results;
    /** Repositories enumerated in this scan, or null if enumeration was incomplete. */
    private final Set<String> enumerated;
    /** Repositories this scan is about; null = the whole source. */
    private final Set<String> scope;

    private final List<AntGlob> destinations = new ArrayList<>();
    private final List<AntGlob> trustedBranches = new ArrayList<>();
    private final Plan plan;
    /** Folders this plan creates (not merely wants), for the parent lookup of new jobs. */
    private final Set<String> plannedFolders = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
    /** Every folder any repository of this scan wants, so a job cannot be planned at the same path. */
    private final Set<String> desiredFolderPaths = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);

    private final long now = System.currentTimeMillis();

    /** Repository -> the remote discovery read it from (null when unknown), indexed once per plan. */
    private final Map<String, String> discoveryRemotes = new java.util.HashMap<>();

    /**
     * Whether a repository missing from a complete listing is really gone (deleted or excluded). Some
     * providers list only what the account may see, so an unlisted repository may just be unreadable.
     */
    private final java.util.function.Predicate<String> absenceIsAuthoritative;

    /** Dry run: plan from each job's recovered state, computed on a copy as a real scan would have saved it. */
    private boolean simulateRecovery;

    /** Repositories the provider confirmed are filtered out (e.g. archived): see Enumeration#confirmedExclusions. */
    private Set<String> excluded = Set.of();

    public Planner excluding(Set<String> excluded) {
        this.excluded = excluded;
        return this;
    }

    /** Missing from a complete listing, or a confirmed exclusion whatever happened to the other repositories. */
    private boolean unlisted(String repo) {
        return (enumerated != null && !enumerated.contains(repo)) || excluded.contains(repo);
    }

    public Planner simulatingRecovery(boolean simulate) {
        this.simulateRecovery = simulate;
        return this;
    }

    public Planner(
            EffectiveSource source,
            List<RepositoryResult> results,
            Set<String> enumerated,
            Set<String> scope,
            java.util.function.Predicate<String> absenceIsAuthoritative) {
        this.absenceIsAuthoritative = absenceIsAuthoritative;
        this.source = source;
        this.results = results;
        results.forEach(r -> discoveryRemotes.put(r.repository, r.discoveryRemote));
        this.enumerated = enumerated;
        this.scope = scope;
        this.plan = new Plan();
        this.plan.reconciliation = source.reconciliation();
        this.plan.caseSensitive = io.jenkins.plugins.rjd.scm.ProviderRegistry.caseSensitive(
                source.source().getType());
        this.plan.destinations = List.copyOf(source.trust().getDestinations());
        source.trust().getDestinations().forEach(d -> destinations.add(AntGlob.compile(d, true)));
        source.trust().getTrustedBranches().forEach(b -> trustedBranches.add(AntGlob.compile(b, true)));
    }

    public Plan plan() {
        Map<String, RepositoryResult> byRepo = new TreeMap<>();
        results.forEach(r -> byRepo.put(r.repository, r));
        for (RepositoryResult r : byRepo.values()) {
            if (!r.authoritative()) {
                plan.actions.add(PlanAction.of(
                        Type.ERROR, "(repository)", r.repository, r.status + ": " + String.join("; ", r.errors)));
            }
        }
        planFolders(byRepo);
        planOrphans(byRepo, planJobs(byRepo));
        plan.sort();
        return plan;
    }

    // ---------------------------------------------------------------- folders

    private void planFolders(Map<String, RepositoryResult> byRepo) {
        // Jenkins item names are case-insensitive, so every path keyed map is too
        Map<String, List<String>> declarers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        // each repository's own folder declaration, so the recorded owner's can be applied
        Map<String, Map<String, DesiredFolder>> declarations = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, DesiredFolder> declared = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> conflictingPaths = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, Set<String>> contributors = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, Set<String>> emptyDeclarers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> jobPaths = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        byRepo.values().forEach(r -> r.jobs.forEach(j -> jobPaths.add(j.fullName())));
        // owner key -> result, for repositories whose declarations this scan read authoritatively: a folder
        // metadata owner among them that no longer declares the folder releases it
        Map<String, RepositoryResult> readOwners = new java.util.HashMap<>();
        byRepo.values().stream()
                .filter(RepositoryResult::authoritative)
                .forEach(r -> readOwners.put(ManagedJobProperty.key(source.name(), r.repository), r));
        // a job that failed to resolve is still declared: another repository's folder may not take its path
        byRepo.values().forEach(r -> r.failedItems().forEach(e -> jobPaths.add(e.getKey())));
        for (RepositoryResult r : byRepo.values()) {
            if (r.status != RepositoryResult.Status.OK) {
                continue;
            }
            for (DesiredFolder f : r.folders) {
                contributors.computeIfAbsent(f.path(), k -> new HashSet<>()).add(r.repository);
                if (f.declared() && f.displayName() == null && f.description() == null) {
                    // an explicit declaration without metadata: lets the metadata owner clear what it set
                    emptyDeclarers
                            .computeIfAbsent(f.path(), k -> new HashSet<>())
                            .add(r.repository);
                }
                // every explicit declaration competes, one without metadata too: who owns a shared folder must not
                // depend on which repository a scan reads first
                if (f.declared()) {
                    declarers.computeIfAbsent(f.path(), k -> new ArrayList<>()).add(r.repository);
                    declarations
                            .computeIfAbsent(f.path(), k -> new java.util.HashMap<>())
                            .put(r.repository, f);
                    DesiredFolder prev = declared.get(f.path());
                    if (prev == null) {
                        declared.put(f.path(), f);
                    } else if (!(Objects.equals(prev.displayName(), f.displayName())
                            && Objects.equals(prev.description(), f.description()))) {
                        conflictingPaths.add(f.path()); // once conflicting, stays conflicting
                    }
                }
            }
        }
        desiredFolderPaths.addAll(contributors.keySet());
        for (Map.Entry<String, Set<String>> e : contributors.entrySet()) {
            String path = e.getKey();
            String repo = new java.util.TreeSet<>(e.getValue()).first();
            Item item = Jenkins.get().getItemByFullName(path);
            if (jobPaths.contains(path)) {
                // another repository wants a job here: create neither, so fixing a manifest is enough to recover
                plan.actions.add(
                        PlanAction.of(Type.CONFLICT, path, repo, "path is also declared as a job in this scan"));
                continue;
            }
            boolean conflicting = conflictingPaths.contains(path);
            DesiredFolder meta = conflicting ? null : declared.get(path);
            if (item == null) {
                if (!allowed(path)) {
                    plan.actions.add(PlanAction.of(
                            Type.ERROR, path, repo, "missing parent folder outside allowed destinations"));
                    continue;
                }
                if (conflicting) {
                    plan.actions.add(PlanAction.of(
                            Type.CONFLICT, path, repo, "conflicting folder metadata from " + declarers.get(path)));
                    meta = null;
                }
                if (!parentAvailable(Paths.parent(path))) {
                    // e.g. the parent is a job: neither this folder nor anything under it can be created
                    plan.actions.add(
                            PlanAction.of(Type.ERROR, path, repo, "parent " + Paths.parent(path) + " is not a folder"));
                    continue;
                }
                DesiredFolder f = meta != null ? meta : new DesiredFolder(path, null, null, false);
                plannedFolders.add(path);
                plan.actions.add(new PlanAction(
                        Type.CREATE_FOLDER,
                        path,
                        meta != null ? declarers.get(path).get(0) : repo,
                        detail(f),
                        null,
                        f,
                        List.of(),
                        null));
                continue;
            }
            if (!(item instanceof AbstractFolder<?> folder)) {
                plan.actions.add(PlanAction.of(
                        Type.CONFLICT,
                        path,
                        repo,
                        "existing item is a " + item.getClass().getSimpleName() + ", not a folder"));
                continue;
            }
            ManagedFolderProperty fp = folder.getProperties().get(ManagedFolderProperty.class);
            // the recorded owner declared it without metadata: it clears what it set, whatever others declare
            // (a full scan and a scan of the owner alone then agree)
            String emptyOwner = fp == null || fp.metadataOwner == null
                    ? null
                    : emptyDeclarers.getOrDefault(path, Set.of()).stream()
                            .filter(r -> fp.metadataOwner.equals(ManagedJobProperty.key(source.name(), r)))
                            .findFirst()
                            .orElse(null);
            if (emptyOwner != null) {
                // also records a path it was moved to and is declared at now (a release checks that path)
                if (fp.displayName != null || fp.description != null || !path.equalsIgnoreCase(fp.managedPath)) {
                    folderUpdate(path, emptyOwner, "clear metadata", new DesiredFolder(path, null, null, true));
                }
                List<String> others = declarers.getOrDefault(path, List.of()).stream()
                        .filter(r -> !r.equals(emptyOwner))
                        .filter(r -> declarations.get(path).get(r).displayName() != null
                                || declarations.get(path).get(r).description() != null)
                        .toList();
                if (!others.isEmpty()) {
                    plan.actions.add(PlanAction.of(
                            Type.CONFLICT,
                            path,
                            others.get(0),
                            "folder metadata owned by " + fp.metadataOwner + ", which declares none; also declared by "
                                    + others));
                }
                continue;
            }
            // the recorded owner's own declaration wins over others' (reported apart): a full scan and a scan of
            // the owner alone then agree
            Map.Entry<String, DesiredFolder> owned = fp == null || fp.metadataOwner == null
                    ? null
                    : declarations.getOrDefault(path, Map.of()).entrySet().stream()
                            .filter(d -> fp.metadataOwner.equals(ManagedJobProperty.key(source.name(), d.getKey())))
                            .findFirst()
                            .orElse(null);
            if (owned != null) {
                DesiredFolder om = owned.getValue();
                if (conflicting) {
                    plan.actions.add(PlanAction.of(
                            Type.CONFLICT,
                            path,
                            repo,
                            "other folder metadata declared by " + declarers.get(path) + "; the owner's applies"));
                }
                List<String> drift = folderDrift(folder, fp);
                DriftPolicy policy = source.reconciliation().getDriftPolicy();
                if (!Objects.equals(fp.displayName, om.displayName())
                        || !Objects.equals(fp.description, om.description())
                        || !path.equalsIgnoreCase(fp.managedPath)) { // moved, and declared at its new path
                    folderUpdate(path, owned.getKey(), detail(om), om);
                } else if (!drift.isEmpty() && policy == DriftPolicy.RECONCILE) {
                    folderUpdate(path, owned.getKey(), "reconcile drift " + drift, om);
                } else if (!drift.isEmpty() && policy == DriftPolicy.REPORT) {
                    plan.actions.add(PlanAction.of(Type.DRIFT_REPORTED, path, owned.getKey(), "drift " + drift));
                }
                continue;
            }
            // the recorded owner declares nothing for this folder any more (entry, manifest or repository removed):
            // its claim ends, or the metadata would stay and block others forever. Outside the allowed destinations
            // (e.g. now only an implicit parent) the source has no authority: left as it is
            // recorded at this path only: metadata of a folder moved here is not this path's to release
            boolean released = fp != null
                    && path.equalsIgnoreCase(fp.managedPath)
                    && allowed(path)
                    && withdrawn(fp.metadataOwner, path, readOwners);
            if (released) {
                plan.releasedFolderOwners.put(path, fp.metadataOwner);
            }
            if (conflicting) {
                plan.actions.add(PlanAction.of(
                        Type.CONFLICT, path, repo, "conflicting folder metadata from " + declarers.get(path)));
                if (released) {
                    releaseFolder(path, repo, fp.metadataOwner); // neither declarer takes it, the old owner leaves
                }
                continue;
            }
            if (meta == null) {
                if (released) {
                    releaseFolder(path, repo, fp.metadataOwner);
                }
                continue; // existing folder, nothing to declare (an owner's empty declaration is handled above)
            }
            // the recorded owner was handled above: here the first declarer takes the folder
            String declaringRepo = declarers.get(path).get(0);
            String declarer = ManagedJobProperty.key(source.name(), declaringRepo);
            if (fp == null) {
                plan.actions.add(
                        PlanAction.of(Type.NOOP, path, repo, "existing unmanaged folder: manual settings preserved"));
            } else if (fp.metadataOwner != null && !released && !fp.metadataOwner.equals(declarer)) {
                if (meta.displayName() != null || meta.description() != null) { // declaring none competes for nothing
                    plan.actions.add(
                            PlanAction.of(Type.CONFLICT, path, repo, "folder metadata owned by " + fp.metadataOwner));
                }
            } else if (!Objects.equals(fp.displayName, meta.displayName())
                    || !Objects.equals(fp.description, meta.description())
                    || fp.metadataOwner == null
                    || released) {
                folderUpdate(path, declaringRepo, detail(meta), meta);
            }
        }
        // folders no scanned repository contributes any more (e.g. the owner's manifest was removed); outside the
        // allowed destinations the source no longer has authority, so the folder is left as it is (as orphan jobs)
        for (AbstractFolder<?> folder : Jenkins.get().allItems(AbstractFolder.class)) {
            ManagedFolderProperty fp = folder.getProperties().get(ManagedFolderProperty.class);
            String path = folder.getFullName();
            if (fp != null
                    // recorded at this path only: a copy or a moved folder is not released here
                    && path.equalsIgnoreCase(fp.managedPath)
                    && !contributors.containsKey(path)
                    && allowed(path)
                    && withdrawn(fp.metadataOwner, path, readOwners)) {
                plan.releasedFolderOwners.put(path, fp.metadataOwner);
                releaseFolder(path, repositoryOf(fp.metadataOwner), fp.metadataOwner);
            }
        }
    }

    /**
     * The owner was read in this scan and reported no error for this folder (a declaration it rejected, e.g. the
     * path is also one of its jobs, or could not complete is not a withdrawal), or its repository is gone.
     */
    private boolean withdrawn(String owner, String path, Map<String, RepositoryResult> readOwners) {
        if (owner == null) {
            return false;
        }
        RepositoryResult r = readOwners.get(owner);
        if (r != null) {
            return !r.itemErrors.containsKey(path) && !r.itemErrors.containsKey(RepositoryResult.ruleKey(path));
        }
        // as for orphan jobs: a repository gone from a complete, authoritative listing of this source (on a
        // targeted scan, only the targeted repository)
        String repo = repositoryOf(owner);
        return repo != null
                && (scope == null || scope.contains(repo))
                && unlisted(repo)
                && absenceIsAuthoritative.test(repo);
    }

    /** The repository of an owner key of this source, or null for another source's key. */
    private String repositoryOf(String owner) {
        String prefix = ManagedJobProperty.key(source.name(), "");
        return owner.startsWith(prefix) ? owner.substring(prefix.length()) : null;
    }

    /** Recorded folder metadata that differs live; a field the plugin never set is the operator's, not drift. */
    static List<String> folderDrift(AbstractFolder<?> folder, ManagedFolderProperty fp) {
        List<String> d = new ArrayList<>();
        if (fp.displayName != null && !fp.displayName.equals(folder.getDisplayNameOrNull())) {
            d.add("displayName");
        }
        if (fp.description != null
                && !Objects.equals(emptyToNull(fp.description), emptyToNull(folder.getDescription()))) {
            d.add("description");
        }
        return d;
    }

    /** Clears what a released owner set and leaves the folder unowned (the Applier keeps unrecorded fields). */
    private void releaseFolder(String path, String repo, String owner) {
        folderUpdate(
                path,
                repo,
                "release metadata of " + owner + ", which no longer declares it",
                new DesiredFolder(path, null, null, false)); // not a declaration: nobody takes the folder
    }

    /** A folder metadata update, only inside the allowed destinations as Jenkins names the folder. */
    private void folderUpdate(String path, String repo, String detail, DesiredFolder f) {
        if (!allowed(path)) {
            plan.actions.add(PlanAction.of(
                    Type.ERROR,
                    path,
                    repo,
                    "outside the allowed destinations as Jenkins names it: " + actualPath(path)));
            return;
        }
        plan.actions.add(new PlanAction(Type.UPDATE_FOLDER, path, repo, detail, null, f, List.of(), null));
    }

    private static String detail(DesiredFolder f) {
        return f.displayName() == null ? "" : "displayName=" + f.displayName();
    }

    // ---------------------------------------------------------------- jobs

    /** @return by job path, the repositories that declare it (resolved or not) */
    private Map<String, Set<String>> planJobs(Map<String, RepositoryResult> byRepo) {
        Map<String, List<DesiredJob>> byPath = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        // identity: two repositories (e.g. aliases of one remote) can resolve equal declarations
        Map<DesiredJob, String> repoOf = new java.util.IdentityHashMap<>();
        for (RepositoryResult r : byRepo.values()) {
            for (DesiredJob j : r.jobs) {
                byPath.computeIfAbsent(j.fullName(), k -> new ArrayList<>()).add(j);
                repoOf.put(j, r.repository);
            }
        }
        // declarations that failed to resolve still claim their path: a read error must not hand it to another repo
        Map<String, Set<String>> failedBy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (RepositoryResult r : byRepo.values()) {
            r.failedItems()
                    .forEach(e -> failedBy.computeIfAbsent(e.getKey(), x -> new java.util.TreeSet<>())
                            .add(r.repository));
        }
        Map<String, Set<String>> declaredBy = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        byPath.forEach((path, jobs) -> jobs.forEach(
                j -> declaredBy.computeIfAbsent(path, k -> new HashSet<>()).add(repoOf.get(j))));
        // the queue by job, once: a dry run recovers every job from it
        var queued = simulateRecovery ? io.jenkins.plugins.rjd.postsync.PostSyncService.queueByTask() : null;
        for (Map.Entry<String, List<DesiredJob>> e : byPath.entrySet()) {
            String path = e.getKey();
            Item item = Jenkins.get().getItemByFullName(path);
            ManagedJobProperty live = item instanceof WorkflowJob w ? ManagedJobProperty.owned(w) : null;
            ManagedJobProperty view = simulateRecovery && live != null
                    ? io.jenkins.plugins.rjd.postsync.PostSyncService.recovered((WorkflowJob) item, live, queued)
                    : null;
            ManagedJobProperty prop = view != null ? view : live;
            Set<String> claimants = new java.util.TreeSet<>(failedBy.getOrDefault(path, Set.of()));
            e.getValue().forEach(j -> claimants.add(repoOf.get(j)));
            if (claimants.size() > 1) {
                List<String> repos = List.copyOf(claimants);
                // the existing owner keeps the item; nobody else may take it over
                DesiredJob owner = prop == null
                        ? null
                        : e.getValue().stream()
                                .filter(j ->
                                        prop.ownerKey().equals(ManagedJobProperty.key(source.name(), repoOf.get(j))))
                                .findFirst()
                                .orElse(null);
                plan.actions.add(PlanAction.of(Type.CONFLICT, path, null, "declared by several repositories " + repos));
                if (owner == null) {
                    continue;
                }
                e.setValue(List.of(owner));
            }
            DesiredJob j = e.getValue().get(0);
            if (desiredFolderPaths.contains(path)) {
                plan.actions.add(PlanAction.of(
                        Type.CONFLICT, path, repoOf.get(j), "path is also declared as a folder in this scan"));
                continue;
            }
            planJob(j, repoOf.get(j), item, prop);
        }
        // existing owned items whose definition has an error are left untouched
        for (RepositoryResult r : byRepo.values()) {
            r.failedItems().forEach(e -> {
                declaredBy.computeIfAbsent(e.getKey(), k -> new HashSet<>()).add(r.repository);
                plan.actions.add(PlanAction.of(Type.ERROR, e.getKey(), r.repository, e.getValue()));
            });
        }
        return declaredBy;
    }

    private void planJob(DesiredJob j, String repo, Item item, ManagedJobProperty prop) {
        String path = j.fullName();
        String myKey = ManagedJobProperty.key(source.name(), repo);
        if (!allowed(path)) {
            plan.actions.add(PlanAction.of(
                    Type.ERROR,
                    path,
                    repo,
                    "outside the allowed destinations as Jenkins names it: " + actualPath(path)));
            return;
        }
        if (item == null) {
            if (!parentAvailable(Paths.parent(path))) {
                plan.actions.add(PlanAction.of(Type.ERROR, path, repo, "parent is not a folder that can hold jobs"));
                return;
            }
            postSync(Type.CREATE_JOB, j, repo, null, "create");
            return;
        }
        if (!(item instanceof WorkflowJob job)) {
            plan.actions.add(PlanAction.of(
                    Type.CONFLICT,
                    path,
                    repo,
                    "existing " + item.getClass().getSimpleName() + " is not a Pipeline job"));
            return;
        }
        if (prop == null) {
            String why = adoptable(job, j, repo, source.reconciliation(), plan.caseSensitive);
            if (why != null) {
                plan.actions.add(PlanAction.of(Type.CONFLICT, path, repo, why));
            } else {
                postSync(
                        Type.ADOPT_JOB,
                        j,
                        repo,
                        null,
                        "adopt existing job (" + source.reconciliation().getAdoptionPolicy() + ")");
            }
            return;
        }
        if (!prop.ownerKey().equals(myKey)) {
            plan.actions.add(PlanAction.of(Type.CONFLICT, path, repo, "owned by " + prop.ownerKey()));
            return;
        }
        List<String> drift = drift(job, prop);
        boolean intended = !Objects.equals(j.configHash(), prop.lastAppliedHash);
        boolean reactivate = prop.orphaned;
        // moved in Jenkins and declared at its new path: record that path (write() does it, otherwise SYNC_STATE),
        // or a later removal from the manifest would see "copied or moved" and retain the job, ignoring the policy
        boolean moved = !prop.managedPath.equalsIgnoreCase(job.getFullName());
        boolean observedChanged = !Objects.equals(j.executionRevision(), prop.executionRevision)
                || !Objects.equals(j.jenkinsfileHash(), prop.jenkinsfileHash)
                || !Objects.equals(j.watchedFilesHash(), prop.watchedFilesHash);
        Type t;
        String detail;
        if (intended || reactivate) {
            t = Type.UPDATE_JOB;
            detail = reactivate ? "returning orphan" : "desired configuration changed";
        } else if (!drift.isEmpty() && source.reconciliation().getDriftPolicy() == DriftPolicy.RECONCILE) {
            t = Type.UPDATE_JOB;
            detail = "reconcile drift " + drift;
        } else {
            // REPORT/IGNORE leave manual edits alone, but the source fingerprints are still recorded,
            // otherwise a later revert (A -> B -> A) would compare A with A and be missed
            if (!drift.isEmpty() && source.reconciliation().getDriftPolicy() == DriftPolicy.REPORT) {
                plan.actions.add(PlanAction.of(Type.DRIFT_REPORTED, j.fullName(), repo, "drift " + drift));
            }
            t = observedChanged || moved ? Type.SYNC_STATE : Type.NOOP;
            detail = observedChanged
                    ? "observed " + shortRev(j.executionRevision())
                    : moved ? "record new path (was " + prop.managedPath + ")" : "";
        }
        postSync(t, j, repo, prop, detail);
    }

    private static String shortRev(String r) {
        return r == null ? "" : r.length() > 12 ? r.substring(0, 12) : r;
    }

    /** Plugin-owned fields that differ from what the plugin last applied. Manual disable is not drift. */
    static List<String> drift(WorkflowJob job, ManagedJobProperty p) {
        List<String> d = new ArrayList<>();
        ScmFields actual = ScmFields.read(job);
        if (actual == null) {
            d.add("definition");
        } else {
            if (!ScmFields.sameRemote(actual.remote(), p.remote)) {
                d.add("remote");
            }
            if (!Objects.equals(actual.credentialsId(), p.credentialsId)) {
                d.add("credentialsId");
            }
            if (!Objects.equals(actual.branch(), p.branch)) {
                d.add("branch");
            }
            if (!Objects.equals(actual.scriptPath(), p.scriptPath)) {
                d.add("scriptPath");
            }
            if (actual.lightweight() != p.lightweight) {
                d.add("lightweight");
            }
            if (actual.yaml() != p.yaml) {
                d.add("definition type");
            }
            if (actual.checkoutOptions() != null) {
                d.add("checkout options");
            }
        }
        if (!Objects.equals(job.getDisplayNameOrNull(), p.displayName)) {
            d.add("displayName");
        }
        if (!Objects.equals(emptyToNull(job.getDescription()), emptyToNull(p.description))) {
            d.add("description");
        }
        // the manifest's disable counts even when an operator's earlier disable was kept instead of claimed
        if ((p.disabledByPlugin || p.managedDisabled) && !job.isDisabled()) {
            d.add("disabled");
        }
        return d;
    }

    static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    /** Also used by the Applier against the live job right before adopting it. */
    /** @param caseSensitive the source provider's rule for repository identifiers ("Acme/Tools" is GitHub's tools) */
    static String adoptable(
            WorkflowJob job,
            DesiredJob j,
            String repo,
            io.jenkins.plugins.rjd.config.ReconciliationSettings rs,
            boolean caseSensitive) {
        AdoptionPolicy policy = rs.getAdoptionPolicy();
        switch (policy) {
            case MATCH_SCM -> {
                ScmFields f = ScmFields.read(job);
                if (f != null
                        && ScmFields.sameRemote(f.remote(), j.remote())
                        && f.branch().equals(j.branch())
                        && Objects.equals(f.scriptPath(), j.scriptPath()) // a YAML definition may have none
                        && f.yaml() == j.yaml()
                        // a pre-build merge or similar option builds another revision: only EXPLICIT replaces it
                        && f.checkoutOptions() == null) {
                    return null;
                }
                return "existing unowned job does not match repository, branch, script path and definition type, or"
                        + " has checkout options (MATCH_SCM)";
            }
            case EXPLICIT -> {
                List<ExplicitAdoption> list = rs.getAdoptions();
                if (list != null
                        && list.stream()
                                .anyMatch(a -> j.fullName().equalsIgnoreCase(a.getItem()) // Jenkins' own item-name rule
                                        && (caseSensitive
                                                ? repo.equals(a.getRepository())
                                                : repo.equalsIgnoreCase(a.getRepository())))) {
                    return null;
                }
                return "existing unowned job; no explicit adoption mapping for this repository";
            }
            default -> {
                return "existing unowned job; adoptionPolicy is NEVER";
            }
        }
    }

    private boolean parentAvailable(String parent) {
        if (parent.isEmpty()) {
            return true;
        }
        Item p = Jenkins.get().getItemByFullName(parent);
        if (p == null) {
            return plannedFolders.contains(parent);
        }
        return p instanceof com.cloudbees.hudson.plugins.folder.Folder;
    }

    /** Destinations are matched on the name Jenkins actually uses (see {@link #actualPath}). */
    private boolean allowed(String path) {
        String actual = plannedPath(path);
        return destinations.stream().anyMatch(g -> g.matches(actual));
    }

    /** Whether {@code path}, under its actual Jenkins spelling, matches one of {@code globs}. */
    public static boolean allowedIn(List<String> globs, String path) {
        String actual = actualPath(path);
        return globs.stream().anyMatch(g -> AntGlob.compile(g, true).matches(actual));
    }

    /**
     * The full name Jenkins uses for {@code path}: lookups ignore case, so an existing ancestor (e.g. "Team")
     * keeps its own spelling and only the parts still to be created use the manifest's.
     */
    static String actualPath(String path) {
        for (String prefix = path; !prefix.isEmpty(); prefix = Paths.parent(prefix)) {
            Item existing = Jenkins.get().getItemByFullName(prefix);
            if (existing != null) {
                return existing.getFullName() + path.substring(prefix.length());
            }
        }
        return path;
    }

    /**
     * {@link #actualPath}, also through folders this plan creates: a later "team/build" lands under the planned
     * "Team", as the apply will name it.
     */
    private String plannedPath(String path) {
        for (String prefix = path; !prefix.isEmpty(); prefix = Paths.parent(prefix)) {
            if (Jenkins.get().getItemByFullName(prefix) != null) {
                return actualPath(path);
            }
            if (plannedFolders.contains(prefix)) {
                String planned = ((java.util.TreeSet<String>) plannedFolders).ceiling(prefix);
                String parent = Paths.parent(planned);
                return (parent.isEmpty() ? "" : plannedPath(parent) + "/")
                        + Paths.leaf(planned)
                        + path.substring(prefix.length());
            }
        }
        return path;
    }

    private boolean trusted(String branch) {
        return trustedBranches.stream().anyMatch(g -> g.matches(branch));
    }

    // ---------------------------------------------------------------- post-sync

    /** Adds the job action and, if warranted, a post-sync action for the same item. */
    private void postSync(Type t, DesiredJob j, String repo, ManagedJobProperty prop, String detail) {
        plan.actions.add(new PlanAction(t, j.fullName(), repo, detail, j, null, List.of(), null));
        List<String> reasons = new ArrayList<>();
        if (t == Type.CREATE_JOB) {
            reasons.add(PostSyncEvent.CREATED.id());
        } else if (prop != null || t == Type.ADOPT_JOB) {
            String jf = prop == null ? null : prop.jenkinsfileHash;
            if (jf != null && !jf.equals(j.jenkinsfileHash())) {
                reasons.add(PostSyncEvent.JENKINSFILE_CHANGED.id());
            }
            if (prop != null && prop.lastAppliedHash != null && !prop.lastAppliedHash.equals(j.configHash())) {
                reasons.add(PostSyncEvent.CONFIGURATION_CHANGED.id());
            }
            if (prop != null
                    && !Objects.equals(prop.watchedFilesHash, j.watchedFilesHash())
                    && j.watchedFilesHash() != null) {
                reasons.add(PostSyncEvent.WATCHED_FILES_CHANGED.id());
            }
            if (prop != null
                    && prop.executionRevision != null
                    && !prop.executionRevision.equals(j.executionRevision())) {
                reasons.add(PostSyncEvent.REPOSITORY_CHANGED.id());
            }
        }
        reasons.retainAll(j.postSyncEvents());
        if (!j.postSyncEnabled()) {
            return;
        }
        PostSyncState st = prop == null ? null : prop.postSync;
        // this update re-enables a job the plugin disabled (e.g. a returning orphan) before the build is scheduled
        boolean reenabling = t == Type.UPDATE_JOB && prop != null && prop.disabledByPlugin;
        if (reasons.isEmpty()) {
            // a retry replays the failed request; once the parameters changed it would be a different build
            if (st != null && st.retryable() && intent(j).equals(st.intentId)) {
                retry(t, j, repo, prop, st);
            } else if (st != null
                    && st.status == PostSyncState.Status.SUPPRESSED
                    && suppression(j, reenabling) == null
                    && intent(j).equals(st.intentId)
                    && liveApproved(j)) {
                // policy now allows a change that was held back earlier, and nothing changed since
                List<String> held = st.automaticReasons();
                plan.actions.add(new PlanAction(
                        Type.POST_SYNC, j.fullName(), repo, "previously suppressed", j, null, held, st.intentId));
            } else if (st != null
                    && st.status == PostSyncState.Status.BIND_ERROR
                    && intent(j).equals(st.intentId)) {
                // the job's parameters may have been fixed in Jenkins since: checked again against them now
                String bindError = bindError(j);
                if (bindError == null && suppression(j, reenabling) == null && liveApproved(j)) {
                    List<String> held = st.automaticReasons();
                    plan.actions.add(new PlanAction(
                            Type.POST_SYNC, j.fullName(), repo, "parameters now bind", j, null, held, st.intentId));
                } else {
                    // still not runnable: the source stays unhealthy until the parameters are fixed
                    plan.actions.add(PlanAction.of(
                            Type.ERROR,
                            j.fullName(),
                            repo,
                            "post-sync BIND_ERROR: " + (bindError != null ? bindError : st.message)));
                }
            }
            return;
        }
        String suppressed = suppression(j, reenabling);
        String intent = intent(j);
        // a plan that leaves the live definition in place (drift reported or ignored) would build that definition:
        // the apply-time check suppresses it, so the plan, and a dry run, already say so
        boolean rewritten = t == Type.CREATE_JOB
                || t == Type.ADOPT_JOB
                || t == Type.UPDATE_JOB && updateLeavesDesiredCheckout(j, prop);
        if (suppressed == null
                && !rewritten
                && Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob live) {
            String m = Applier.liveMismatch(live, j);
            suppressed = m == null ? null : "live " + m + " differs from the approved definition";
        }
        if (suppressed != null) {
            plan.actions.add(new PlanAction(
                    Type.POST_SYNC_SUPPRESSED, j.fullName(), repo, suppressed, j, null, reasons, intent));
            return;
        }
        // Duplicates are judged against the current (latest) request, not the last success: after A succeeded and
        // B was attempted, going back to A is a real change (a rollback) and must build again.
        boolean sameAsCurrent = st != null
                ? intent.equals(st.intentId)
                : prop != null && intent.equals(prop.lastSuccessfulPostSyncHash);
        boolean heldBackNowAllowed = st != null
                && intent.equals(st.intentId)
                && st.status == PostSyncState.Status.SUPPRESSED
                && liveApproved(j);
        if (prop != null && !heldBackNowAllowed && sameAsCurrent) {
            if (st != null && intent.equals(st.intentId) && st.retryable()) {
                retry(t, j, repo, prop, st);
            }
            return; // same synchronization intent already handled
        }
        plan.actions.add(new PlanAction(Type.POST_SYNC, j.fullName(), repo, "", j, null, reasons, intent));
    }

    @SuppressWarnings("unchecked")
    /** @param t this job's own action in the plan: an update runs before the retry */
    private void retry(Type t, DesiredJob j, String repo, ManagedJobProperty prop, PostSyncState st) {
        Map<String, Object> retry = (Map<String, Object>) j.postSync().getOrDefault("retry", Map.of());
        int max = ((Number) retry.getOrDefault("maxAttempts", 1)).intValue();
        int delay = ((Number) retry.getOrDefault("delay", 60)).intValue();
        // as for a new request: this update undoing the plugin's own disable (a returning orphan) does not hold it back
        boolean reenabling = t == Type.UPDATE_JOB && prop != null && prop.disabledByPlugin;
        if (st.attempts >= max || suppression(j, reenabling) != null) {
            return;
        }
        if (now - st.lastAttemptMillis < delay * 1000L) {
            return;
        }
        plan.retryOf.put(j.fullName(), st.requestId);
        // the scheduler refuses a retry whose job changed since the attempt: say so already in the plan
        String refusal = Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob live
                ? io.jenkins.plugins.rjd.postsync.PostSyncService.retryRefusal(live, prop, j.postSyncParameters())
                : null;
        // a plan note only, from the head discovery read (no remote call while planning); the apply decides against
        // the head of the job's checkout remote. A job checking out from elsewhere (a mirror) may be at another commit
        boolean sameRemote = Objects.equals(discoveryRemotes.get(repo), j.remote());
        // as the apply decides: a request lost before its first submission ran nothing, so has no commit to match
        boolean neverRan = st.attempts == 0 && st.requestId == null;
        if (refusal == null
                && sameRemote
                && !neverRan
                && io.jenkins.plugins.rjd.postsync.PostSyncService.branchMoved(st, j.executionRevision())) {
            refusal = io.jenkins.plugins.rjd.postsync.PostSyncService.BRANCH_MOVED;
        }
        // this plan rewrites the job first (e.g. repairs a manual edit): the live check is then only provisional
        boolean updatedFirst = t == Type.UPDATE_JOB || t == Type.ADOPT_JOB;
        // a drifted checkout only skips the retry (the failed attempt is kept): restoring it is enough
        String drift = !updatedFirst && Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob w
                ? Applier.liveMismatch(w, j)
                : null;
        String note = drift != null
                ? "; skipped until the approved checkout is restored (live " + drift + " differs)"
                : refusal == null
                        ? sameRemote ? "" : "; runs only if the checkout remote is still at the failed build's commit"
                        : updatedFirst
                                ? "; runs only if the job matches the failed attempt once updated (now: " + refusal
                                        + ")"
                                : "; will be refused: " + refusal + " (start a new post-sync build)";
        plan.actions.add(new PlanAction(
                Type.POST_SYNC_RETRY,
                j.fullName(),
                repo,
                "attempt " + (st.attempts + 1) + "/" + max + note,
                j,
                null,
                st.automaticReasons(),
                st.intentId));
    }

    /** The update leaves exactly the declared checkout live (as the apply merges it): its build is approved. */
    private boolean updateLeavesDesiredCheckout(DesiredJob j, ManagedJobProperty prop) {
        ScmFields live =
                Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob w ? ScmFields.read(w) : null;
        ScmFields next = Applier.checkoutAfter(j, prop, live, Applier.keepsEdits(source.reconciliation()));
        ScmFields want = Applier.desired(j);
        return want.equals(next != null ? next : live);
    }

    /** Why the post-sync parameters do not bind to the live job's definitions, or null when they do. */
    private static String bindError(DesiredJob j) {
        if (!(Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob live)) {
            return "job not found";
        }
        try {
            io.jenkins.plugins.rjd.postsync.ParameterBinder.bind(live, j.postSyncParameters());
            return null;
        } catch (io.jenkins.plugins.rjd.postsync.ParameterBinder.BindException e) {
            return e.getMessage();
        }
    }

    /** The live job still has the checkout the trust check approves (needed before replaying a held-back build). */
    private static boolean liveApproved(DesiredJob j) {
        return Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob live
                && Applier.liveMismatch(live, j) == null;
    }

    /** Administrator trust is enforced after all layers merged; repository content cannot override it. */
    /** @param reenabling the plan's update undoes the plugin's own disable before the build is scheduled */
    private String suppression(DesiredJob j, boolean reenabling) {
        if (!j.postSyncEnabled()) {
            return "post-sync disabled";
        }
        if (j.disabled()) {
            return "job disabled";
        }
        // disabled by an operator in Jenkins: held back (and replayed once re-enabled), never left pending
        if (!reenabling
                && Jenkins.get().getItemByFullName(j.fullName()) instanceof WorkflowJob live
                && live.isDisabled()) {
            return "job disabled in Jenkins";
        }
        if (!source.trust().getAllowAutomaticBuilds()) {
            return "automatic builds not allowed for source " + source.name();
        }
        for (String b : j.settingsBranches()) {
            if (!trusted(b)) {
                return "branch not trusted: settings come from " + b;
            }
        }
        if (!trusted(j.branch())) {
            return "branch not trusted: execution branch " + j.branch();
        }
        return null;
    }

    /** Stable identity of what a build would synchronize; repository revision only counts if opted in. */
    static String intent(DesiredJob j) {
        boolean byRevision = j.postSyncEvents().contains(PostSyncEvent.REPOSITORY_CHANGED.id());
        return intent(
                j.fullName(),
                j.configHash(),
                j.jenkinsfileHash(),
                j.watchedFilesHash(),
                byRevision ? j.executionRevision() : "");
    }

    /** Build identity from its inputs; {@code revision} is "" unless repository changes trigger builds. */
    public static String intent(
            String fullName, String configHash, String jenkinsfileHash, String watchedFilesHash, String revision) {
        // Jenkins names are case-insensitive: renaming "Deploy" to "deploy" is the same job and the same request
        String name = fullName == null ? null : fullName.toLowerCase(java.util.Locale.ROOT);
        return Hashing.sha256(Hashing.canonical(
                java.util.stream.Stream.of(name, configHash, jenkinsfileHash, watchedFilesHash, revision)
                        .map(String::valueOf)
                        .toList()));
    }

    // ---------------------------------------------------------------- orphans

    private final Set<String> unverified = new java.util.TreeSet<>();

    /**
     * @param declaredBy by job path, the repositories declaring it: only the owner's own declaration keeps its job;
     *     another repository's (a conflict) does not, or a full scan and a scan of the owner alone would disagree
     */
    private void planOrphans(Map<String, RepositoryResult> byRepo, Map<String, Set<String>> declaredBy) {
        for (WorkflowJob job : Jenkins.get().allItems(WorkflowJob.class)) {
            ManagedJobProperty p = ManagedJobProperty.owned(job);
            if (p == null
                    || !source.name().equals(p.source)
                    || declaredBy.getOrDefault(job.getFullName(), Set.of()).contains(p.repository)) {
                continue;
            }
            if (scope != null && !scope.contains(p.repository)) {
                continue;
            }
            if (!p.managedPath.equalsIgnoreCase(job.getFullName())) {
                // a copy whose ownership cleanup did not persist, or a moved job: not this plugin's to remove
                plan.actions.add(PlanAction.of(
                        Type.RETAIN_ORPHAN, job.getFullName(), p.repository, "copied or moved from " + p.managedPath));
                continue;
            }
            if (!allowed(job.getFullName())) {
                // the source may no longer manage this path: lifecycle actions would exceed its authority
                plan.actions.add(PlanAction.of(
                        Type.RETAIN_ORPHAN,
                        job.getFullName(),
                        p.repository,
                        "outside the source's allowed destinations"));
                continue;
            }
            RepositoryResult r = byRepo.get(p.repository);
            String why;
            if (r != null) {
                if (!r.authoritative()) {
                    continue; // protected: invalid manifest or read failure
                }
                if (protectedByRule(r, job.getFullName())) {
                    plan.actions.add(
                            PlanAction.of(Type.RETAIN_ORPHAN, job.getFullName(), p.repository, "discovery incomplete"));
                    continue;
                }
                why = r.status == RepositoryResult.Status.ABSENT ? "manifest removed" : "no longer declared";
            } else if (unlisted(p.repository)) {
                if (!absenceIsAuthoritative.test(p.repository)) {
                    // still selected but not listed: lost read access is not a deletion, but it is not healthy
                    // either; one error per repository makes the scan partial
                    plan.actions.add(PlanAction.of(
                            Type.RETAIN_ORPHAN,
                            job.getFullName(),
                            p.repository,
                            "repository not listed although still selected (access lost?)"));
                    if (unverified.add(p.repository)) {
                        plan.actions.add(PlanAction.of(
                                Type.ERROR,
                                job.getFullName(),
                                p.repository,
                                "repository " + p.repository + " is still selected but no longer listed; its jobs"
                                        + " are kept unverified (has the discovery account lost access?)"));
                    }
                    continue;
                }
                why = "repository no longer selected or deleted";
            } else {
                continue; // incomplete enumeration: never infer absence
            }
            orphan(job, p, why);
        }
    }

    /**
     * Running or queued, including an older build still in progress after a newer one finished
     * ({@code Job.isBuilding()} only looks at the newest build).
     */
    static boolean busy(WorkflowJob job) {
        return busy(job, null);
    }

    /** @param queued the queue by job, taken once for a whole plan, or null to look it up (one queue walk) */
    static boolean busy(WorkflowJob job, Map<Queue.Task, List<Queue.Item>> queued) {
        WorkflowRun last = job.getLastBuild();
        return last != null && (last.isBuilding() || last.getPreviousBuildInProgress() != null)
                || !(queued == null ? Queue.getInstance().getItems(job) : queued.getOrDefault(job, List.of()))
                        .isEmpty();
    }

    /** The queue by job for this plan's orphan checks, taken on first use; the Applier checks live again. */
    private Map<Queue.Task, List<Queue.Item>> orphanQueue;

    /** A failed discovery rule of an enclosing folder (key {@code folder/*}): one lookup per ancestor. */
    static boolean protectedByRule(RepositoryResult r, String path) {
        for (String parent = Paths.parent(path); !parent.isEmpty(); parent = Paths.parent(parent)) {
            if (r.itemErrors.containsKey(
                    RepositoryResult.ruleKey(parent))) { // case-insensitive map, as Jenkins names are
                return true;
            }
        }
        return false;
    }

    private void orphan(WorkflowJob job, ManagedJobProperty p, String why) {
        switch (source.reconciliation().getOrphanedJobAction()) {
            case KEEP -> keepOrphan(job, p, why);
            case DISABLE -> {
                if (markedOrphan(p) && job.isDisabled()) {
                    plan.actions.add(
                            PlanAction.of(Type.NOOP, job.getFullName(), p.repository, "orphan already disabled"));
                } else {
                    plan.actions.add(PlanAction.of(Type.DISABLE_ORPHAN, job.getFullName(), p.repository, why));
                }
            }
            case DELETE -> {
                if (orphanQueue == null) {
                    orphanQueue = io.jenkins.plugins.rjd.postsync.PostSyncService.queueByTask();
                }
                if (busy(job, orphanQueue)) {
                    keepOrphan(job, p, why + "; running or queued");
                } else {
                    plan.actions.add(PlanAction.of(Type.DELETE_ORPHAN, job.getFullName(), p.repository, why));
                }
            }
            default -> throw new IllegalStateException();
        }
    }

    /** Kept, but marked orphaned, so that its pending automatic build is withdrawn. */
    private void keepOrphan(WorkflowJob job, ManagedJobProperty p, String why) {
        plan.actions.add(PlanAction.of(
                markedOrphan(p) ? Type.RETAIN_ORPHAN : Type.MARK_ORPHAN, job.getFullName(), p.repository, why));
    }

    /**
     * Marked, with nothing left to withdraw: the mark is not sealed, so a restored config.xml can carry it next to
     * a queued automatic attempt.
     */
    static boolean markedOrphan(ManagedJobProperty p) {
        return p.orphaned && (p.postSync == null || !p.postSync.pendingAutomatic());
    }
}
