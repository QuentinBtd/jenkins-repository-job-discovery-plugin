package io.jenkins.plugins.rjd.plan;

import io.jenkins.plugins.rjd.resolve.DesiredFolder;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import java.util.List;

/** One planned change. {@code job}/{@code folder} hold the desired state when relevant. */
public record PlanAction(
        Type type,
        String item,
        String repository,
        String detail,
        DesiredJob job,
        DesiredFolder folder,
        List<String> postSyncReasons,
        String intentId) {

    public enum Type {
        CREATE_FOLDER,
        UPDATE_FOLDER,
        CREATE_JOB,
        ADOPT_JOB,
        UPDATE_JOB,
        /** Only ownership fingerprints change (e.g. new revision); no item configuration change. */
        SYNC_STATE,
        NOOP,
        DRIFT_REPORTED,
        DISABLE_ORPHAN,
        DELETE_ORPHAN,
        RETAIN_ORPHAN,
        /** An orphan kept by policy (KEEP, or DELETE while busy) is marked: its pending automatic build is refused. */
        MARK_ORPHAN,
        CONFLICT,
        ERROR,
        POST_SYNC,
        POST_SYNC_RETRY,
        POST_SYNC_SUPPRESSED
    }

    static PlanAction of(Type t, String item, String repo, String detail) {
        return new PlanAction(t, item, repo, detail, null, null, List.of(), null);
    }

    public boolean mutates() {
        return switch (type) {
            // POST_SYNC_SUPPRESSED is recorded by its job's own update action (a request is only planned with one)
            case NOOP, DRIFT_REPORTED, RETAIN_ORPHAN, CONFLICT, ERROR, POST_SYNC_SUPPRESSED -> false;
            default -> true;
        };
    }

    @Override
    public String toString() {
        return type + " " + item + (repository == null ? "" : " [" + repository + "]")
                + (detail == null || detail.isEmpty() ? "" : ": " + detail)
                + (postSyncReasons.isEmpty() ? "" : " reasons=" + postSyncReasons);
    }
}
