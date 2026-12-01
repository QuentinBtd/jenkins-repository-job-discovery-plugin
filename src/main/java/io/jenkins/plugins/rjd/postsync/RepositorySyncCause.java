package io.jenkins.plugins.rjd.postsync;

import hudson.model.Cause;
import java.util.List;
import java.util.Objects;

/**
 * Cause of a post-sync build. Carries identity for deduplication and, for automatic requests, the checkout that
 * was approved; never parameter values.
 */
public class RepositorySyncCause extends Cause {
    private final String source;
    private final String repository;
    private final String branch;
    private final String revision;
    private final List<String> reasons;
    private final String intentId;
    /** One per scheduling attempt; null in causes created before attempts were tracked. */
    private final String requestId;
    /** Approved checkout for automatic requests; null for operator-requested builds. */
    private final PostSyncService.Approved approved;
    /** For a retry, the inputs of the attempt it replays, re-checked at dispatch; null otherwise. */
    private final String retryInputs;

    public RepositorySyncCause(
            String source,
            String repository,
            String branch,
            String revision,
            List<String> reasons,
            String intentId,
            String requestId,
            PostSyncService.Approved approved,
            String retryInputs) {
        this.source = source;
        this.repository = repository;
        this.branch = branch;
        this.revision = revision;
        this.reasons = List.copyOf(reasons);
        this.intentId = intentId;
        this.requestId = requestId;
        this.approved = approved;
        this.retryInputs = retryInputs;
    }

    public String getSource() {
        return source;
    }

    public String getRepository() {
        return repository;
    }

    public String getBranch() {
        return branch;
    }

    public String getRevision() {
        return revision;
    }

    public List<String> getReasons() {
        return reasons;
    }

    public String getIntentId() {
        return intentId;
    }

    public String getRequestId() {
        return requestId;
    }

    public boolean isRetry() {
        return retryInputs != null;
    }

    public String getRetryInputs() {
        return retryInputs;
    }

    public PostSyncService.Approved getApproved() {
        return approved;
    }

    @Override
    public String getShortDescription() {
        return "Repository Job Discovery sync of " + repository + " (" + source + ") on "
                + (branch == null ? "an edited checkout" : branch) + ": " + String.join(", ", reasons);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof RepositorySyncCause c
                && c.intentId.equals(intentId)
                && Objects.equals(c.requestId, requestId);
    }

    @Override
    public int hashCode() {
        return Objects.hash(intentId, requestId);
    }
}
