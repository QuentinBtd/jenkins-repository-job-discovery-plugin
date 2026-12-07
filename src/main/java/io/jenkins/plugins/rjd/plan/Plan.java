package io.jenkins.plugins.rjd.plan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Deterministically ordered plan for one source. */
public final class Plan {
    public final List<PlanAction> actions = new ArrayList<>();
    /** Policy the plan was computed with; the Applier rechecks adoption against it. Null: no adoption. */
    public io.jenkins.plugins.rjd.config.ReconciliationSettings reconciliation;
    /** For each planned retry: the failed attempt ID it was decided for. */
    public final java.util.Map<String, String> retryOf = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    /** Folder path to its metadata owner that no longer declares it: the Applier lets another take over or clear. */
    public final java.util.Map<String, String> releasedFolderOwners =
            new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
    /** Whether the source's repository identifiers are case-sensitive (generic Git) or not (e.g. GitHub). */
    public boolean caseSensitive = true;
    /** Allowed destination globs the plan was computed with; rechecked on actual item names when applying. */
    public List<String> destinations;

    void sort() {
        actions.sort(Comparator.comparing((PlanAction a) -> a.type().ordinal() >= PlanAction.Type.POST_SYNC.ordinal())
                // case-insensitive like Jenkins item names, so a parent always sorts before its children
                .thenComparing(PlanAction::item, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(a -> a.type().ordinal()));
    }

    public boolean hasChanges() {
        return actions.stream().anyMatch(PlanAction::mutates);
    }
}
