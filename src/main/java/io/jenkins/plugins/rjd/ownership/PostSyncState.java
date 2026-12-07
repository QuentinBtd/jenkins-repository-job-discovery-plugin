package io.jenkins.plugins.rjd.ownership;

import java.util.List;

/** Durable state of the latest post-sync intent for a job. Persisted inside {@link ManagedJobProperty}. */
public class PostSyncState implements Cloneable {
    public enum Status {
        SCHEDULING,
        QUEUED,
        RUNNING,
        SUCCESS,
        FAILURE,
        CANCELLED,
        REFUSED,
        LOST,
        BIND_ERROR,
        SUPPRESSED,
        /** A retry was refused: what it would run differs from the failed attempt. Needs an explicit new build. */
        INPUTS_CHANGED
    }

    public String intentId;
    /** Hash of the job's inputs when the attempt was scheduled (unlike intentId, also set for manual builds). */
    public String inputs;
    /** Keyed hash of the parameter values the attempt was bound with (job defaults included); null if never bound. */
    public String parameters;

    public List<String> reasons;
    public Status status;
    public long queueId = -1;
    public int buildNumber = -1;
    public int attempts;
    public long lastAttemptMillis;
    public String revision;
    public String message;
    /** ID of the current scheduling attempt (also on its cause); null while only pending. */
    public String requestId;

    /** Shallow copy: every field is immutable or replaced, never mutated in place. */
    public PostSyncState copy() {
        try {
            return (PostSyncState) super.clone();
        } catch (CloneNotSupportedException e) {
            throw new AssertionError(e);
        }
    }

    /**
     * These reasons for an automatic request replaying this attempt: an operator's earlier attempt does not make it
     * an operator's build, which post-sync turned off or an orphan would otherwise leave queued.
     */
    public List<String> automaticReasons() {
        return reasons == null
                ? List.of()
                : reasons.stream()
                        .filter(r -> !io.jenkins.plugins.rjd.config.PostSyncEvent.MANUAL
                                .id()
                                .equals(r))
                        .toList();
    }

    /** An automatic attempt that has not started; an operator's build is never one. */
    public boolean pendingAutomatic() {
        return (status == Status.SCHEDULING || status == Status.QUEUED)
                && (reasons == null || !reasons.contains(io.jenkins.plugins.rjd.config.PostSyncEvent.MANUAL.id()));
    }

    public boolean inFlight() {
        return status == Status.SCHEDULING || status == Status.QUEUED || status == Status.RUNNING;
    }

    public boolean retryable() {
        return status == Status.FAILURE
                || status == Status.CANCELLED
                || status == Status.REFUSED
                || status == Status.LOST;
    }

    @Override
    public String toString() {
        return status
                + (buildNumber > 0 ? " #" + buildNumber : "")
                + (reasons == null ? "" : " " + reasons)
                + (attempts > 1 ? " attempt " + attempts : "")
                + (message == null ? "" : ": " + message);
    }
}
