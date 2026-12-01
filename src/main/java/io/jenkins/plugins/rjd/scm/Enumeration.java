package io.jenkins.plugins.rjd.scm;

import java.util.List;
import java.util.Map;
import jenkins.scm.api.SCMSource;

/**
 * Selected repositories of one source. {@code complete} is true only when the provider confirmed the full
 * selection (all pages, no permission/timeout failures). Absence is only authoritative when complete.
 */
public record Enumeration(Map<String, SCMSource> repositories, boolean complete, List<String> errors) {}
