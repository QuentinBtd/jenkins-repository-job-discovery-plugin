package io.jenkins.plugins.rjd.scm;

import java.util.List;
import java.util.Map;
import java.util.Set;
import jenkins.scm.api.SCMSource;

/**
 * Selected repositories of one source. {@code complete} is true only when the provider confirmed the full
 * selection (all pages, no permission/timeout failures). Absence is only authoritative when complete.
 * {@code excluded} holds repositories the provider listed but a metadata filter (archived, fork) left out: they
 * are known to exist, so their jobs follow the orphan policy even when the listing is not authoritative.
 */
public record Enumeration(
        Map<String, SCMSource> repositories,
        boolean complete,
        List<String> errors,
        Set<String> excluded,
        boolean exclusionsFinal) {
    public Enumeration(Map<String, SCMSource> repositories, boolean complete, List<String> errors) {
        this(repositories, complete, errors, Set.of(), false);
    }

    /** Exclusions from a listing: only confirmed once complete (a later page could replace an earlier answer). */
    public Enumeration(
            Map<String, SCMSource> repositories, boolean complete, List<String> errors, Set<String> excluded) {
        this(repositories, complete, errors, excluded, false);
    }

    /**
     * Exclusions that stand even when the enumeration is incomplete: each answered by the provider for that
     * repository alone (a direct lookup), which nothing later replaces.
     */
    public Set<String> confirmedExclusions() {
        return complete || exclusionsFinal ? excluded : Set.of();
    }
}
