package io.jenkins.plugins.rjd.config;

/** Reasons that can trigger a post-sync build. YAML/JCasC spelling is {@link #id()}. */
public enum PostSyncEvent {
    CREATED("created"),
    JENKINSFILE_CHANGED("jenkinsfileChanged"),
    CONFIGURATION_CHANGED("configurationChanged"),
    WATCHED_FILES_CHANGED("watchedFilesChanged"),
    REPOSITORY_CHANGED("repositoryChanged"),
    MANUAL("manual");

    private final String id;

    PostSyncEvent(String id) {
        this.id = id;
    }

    public String id() {
        return id;
    }

    public static PostSyncEvent fromId(String id) {
        for (PostSyncEvent e : values()) {
            // exactly the two spellings the schemas list
            if (e.id.equals(id) || e.name().equals(id)) {
                return e;
            }
        }
        throw new IllegalArgumentException("unknown post-sync event '" + id + "'");
    }
}
