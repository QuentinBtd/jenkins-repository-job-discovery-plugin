package io.jenkins.plugins.rjd.config;

/** Handling of manual changes to plugin-owned fields. */
public enum DriftPolicy {
    IGNORE,
    REPORT,
    RECONCILE
}
