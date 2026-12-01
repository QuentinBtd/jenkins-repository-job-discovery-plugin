package io.jenkins.plugins.rjd.config;

/** Lifecycle of a managed job that is no longer declared. */
public enum OrphanedJobAction {
    KEEP,
    DISABLE,
    DELETE
}
