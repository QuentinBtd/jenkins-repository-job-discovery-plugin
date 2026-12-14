package io.jenkins.plugins.rjd.postsync;

import hudson.model.Action;
import hudson.model.InvisibleAction;
import hudson.model.Queue;
import java.util.List;

/**
 * Keeps automatic requests with different approved checkouts in separate queue items. Jenkins otherwise merges
 * requests with the same job and parameters, and a stale approval rejected at dispatch would cancel the newer,
 * valid one sharing its item.
 */
public final class ApprovalAction extends InvisibleAction implements Queue.QueueAction {
    // not a credential: an identifier that tells queue items apart (see PostSyncService)
    @SuppressWarnings("lgtm[jenkins/plaintext-storage]")
    private final String key;

    public ApprovalAction(String key) {
        this.key = key;
    }

    @Override
    public boolean shouldSchedule(List<Action> actions) {
        return actions.stream().noneMatch(a -> a instanceof ApprovalAction o && o.key.equals(key));
    }
}
