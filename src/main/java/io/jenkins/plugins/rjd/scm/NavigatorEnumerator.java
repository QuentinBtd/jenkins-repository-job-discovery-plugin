package io.jenkins.plugins.rjd.scm;

import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import jenkins.scm.api.SCMNavigator;
import jenkins.scm.api.SCMSource;
import jenkins.scm.api.SCMSourceObserver;
import jenkins.scm.api.SCMSourceOwner;

/**
 * Generic enumeration through {@link SCMNavigator#visitSources(SCMSourceObserver)}. The navigator owns paging
 * and rate limiting; {@link SCMSourceObserver#getIncludes()} advertises exact targets to navigators that honour
 * it. Any exception makes the result incomplete, so absence is never inferred from a partial listing.
 */
public final class NavigatorEnumerator {
    private NavigatorEnumerator() {}

    public static Enumeration enumerate(SCMNavigator navigator, RepositoryMatcher matcher, TaskListener listener)
            throws InterruptedException {
        Map<String, SCMSource> found = new TreeMap<>();
        List<String> errors = new ArrayList<>();
        SCMSourceObserver observer = new SCMSourceObserver() {
            // no owner item: navigators resolve credentials in the global (system) context
            @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
                    value = "NP_NONNULL_RETURN_VIOLATION",
                    justification = "see comment")
            @Override
            public SCMSourceOwner getContext() {
                return null;
            }

            @Override
            public TaskListener getListener() {
                return listener;
            }

            @Override
            public Set<String> getIncludes() {
                return matcher.targets();
            }

            @Override
            public ProjectObserver observe(String projectName) {
                String id = matcher.normalize(projectName);
                return new ProjectObserver() {
                    private SCMSource first;

                    @Override
                    public void addSource(SCMSource source) {
                        if (first == null) {
                            first = source;
                        }
                    }

                    @Override
                    public void addAttribute(String key, Object value) {}

                    @Override
                    public void complete() {
                        if (first != null && matcher.matches(id)) {
                            found.put(id, first);
                        }
                    }
                };
            }

            @Override
            public void addAttribute(String key, Object value) {}
        };
        boolean complete = true;
        try {
            navigator.visitSources(observer);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            complete = false;
            errors.add("enumeration incomplete: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null
                            ? ""
                            : ": " + io.jenkins.plugins.rjd.scan.ScanService.redact(e.getMessage())));
        }
        return new Enumeration(found, complete, errors);
    }
}
