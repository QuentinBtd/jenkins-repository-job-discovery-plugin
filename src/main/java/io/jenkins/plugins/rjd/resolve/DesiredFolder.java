package io.jenkins.plugins.rjd.resolve;

/** A folder a repository needs. {@code declared} folders carry metadata; implicit parents do not. */
public record DesiredFolder(String path, String displayName, String description, boolean declared) {}
