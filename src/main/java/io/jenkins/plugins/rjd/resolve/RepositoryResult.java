package io.jenkins.plugins.rjd.resolve;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Outcome of reading one repository. Lifecycle (disable/delete) is only allowed for an authoritative result:
 * {@link Status#OK} or {@link Status#ABSENT}. Everything else protects existing items.
 */
public final class RepositoryResult {
    public enum Status {
        /** Manifest valid; desired state complete apart from per-definition errors. */
        OK,
        /** Config branch resolved and the manifest file is authoritatively absent. */
        ABSENT,
        /** Manifest present but invalid. */
        INVALID,
        /** Read/auth/timeout/unsupported failure. */
        ERROR
    }

    public final String source;
    public final String repository;
    public Status status = Status.ERROR;
    public final List<DesiredFolder> folders = new ArrayList<>();
    public final List<DesiredJob> jobs = new ArrayList<>();
    /** Per-item errors keyed by full item path: existing items with errors are left untouched. */
    public final Map<String, String> itemErrors = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    public final List<String> errors = new ArrayList<>();

    /** The remote discovery read its revisions from, when known: a job checking out elsewhere may be at another. */
    public String discoveryRemote;

    public final List<String> warnings = new ArrayList<>();

    public RepositoryResult(String source, String repository) {
        this.source = source;
        this.repository = repository;
    }

    /** {@link #itemErrors} key of a discovery rule that failed in {@code folder}: whatever it would find is unknown. */
    public static String ruleKey(String folder) {
        return folder + "/*";
    }

    /** {@link #itemErrors} entries that name one item, not a failed discovery rule. */
    public java.util.stream.Stream<Map.Entry<String, String>> failedItems() {
        return itemErrors.entrySet().stream().filter(e -> !e.getKey().endsWith("/*"));
    }

    public boolean authoritative() {
        return status == Status.OK || status == Status.ABSENT;
    }
}
