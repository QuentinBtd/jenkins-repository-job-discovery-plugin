package io.jenkins.plugins.rjd.resolve;

import java.util.List;
import java.util.Map;

/** Fully resolved desired state of one Pipeline job. */
public record DesiredJob(
        String fullName,
        String pipelineId,
        String origin,
        String remote,
        String credentialsId,
        String scriptPath,
        String branch,
        String configBranch,
        boolean lightweight,
        boolean yaml,
        String displayName,
        String description,
        boolean disabled,
        Map<String, Object> postSync,
        String executionRevision,
        String jenkinsfileHash,
        String watchedFilesHash,
        String configHash,
        List<String> settingsBranches) {

    /**
     * {@code yaml}: "Pipeline as YAML from SCM" (manifest {@code definition: yaml}) instead of a Groovy Jenkinsfile.
     *
     * <p>{@code settingsBranches}: every branch whose content shaped this job's settings (the manifest branch and,
     * for discovered jobs, the discovery branch holding the adjacent config). Automatic builds require all of
     * them, and the execution branch, to be trusted.
     */
    public String folder() {
        return io.jenkins.plugins.rjd.util.Paths.parent(fullName);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> postSyncParameters() {
        return (Map<String, Object>) postSync.getOrDefault("parameters", Map.of());
    }

    @SuppressWarnings("unchecked")
    public List<String> postSyncEvents() {
        return (List<String>) postSync.getOrDefault("events", List.of());
    }

    public int postSyncQuietPeriod() {
        return ((Number) postSync.getOrDefault("quietPeriod", 0)).intValue();
    }

    public boolean postSyncEnabled() {
        return Boolean.TRUE.equals(postSync.get("enabled"));
    }
}
