package io.jenkins.plugins.rjd.config;

/** Whether an existing unowned job may be taken under management. */
public enum AdoptionPolicy {
    NEVER,
    MATCH_SCM,
    EXPLICIT
}
