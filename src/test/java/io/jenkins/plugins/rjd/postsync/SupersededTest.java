package io.jenkins.plugins.rjd.postsync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import hudson.model.Cause;
import io.jenkins.plugins.rjd.ownership.ManagedJobProperty;
import io.jenkins.plugins.rjd.ownership.PostSyncState;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Which queued post-sync items nothing wants any more. */
class SupersededTest {
    /** A retired attempt (post-sync turned off) whose queued item survived a controller stop is not run. */
    @Test
    void retiredAttemptStillQueuedIsSuperseded() {
        ManagedJobProperty p = new ManagedJobProperty();
        p.postSync = new PostSyncState();
        p.postSync.intentId = "i";
        p.postSync.requestId = "a";
        List<Cause> causes = List.of(
                new RepositorySyncCause("local", "app", "master", "r", List.of("created"), "i", "a", null, null));
        p.postSync.status = PostSyncState.Status.QUEUED;
        assertFalse(ApprovedDefinitionDispatcher.superseded(p, causes), "the current attempt runs");
        p.postSync.status = PostSyncState.Status.CANCELLED;
        assertTrue(ApprovedDefinitionDispatcher.superseded(p, causes), "a retired one does not");
        p.postSync.status = PostSyncState.Status.INPUTS_CHANGED;
        assertTrue(ApprovedDefinitionDispatcher.superseded(p, causes), "nor a refused retry left queued by a stop");
    }
}
