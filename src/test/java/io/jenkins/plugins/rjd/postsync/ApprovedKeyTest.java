package io.jenkins.plugins.rjd.postsync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Groovy approvals keep the queue key persisted before YAML support; the definition type separates requests. */
class ApprovedKeyTest {
    @Test
    void groovyKeepsThePreYamlKeyAndYamlDiffers() {
        PostSyncService.Approved groovy =
                new PostSyncService.Approved("https://h/app", "c", "main", "Jenkinsfile", false, List.of("main"), "p");
        PostSyncService.Approved yaml =
                new PostSyncService.Approved("https://h/app", "c", "main", "Jenkinsfile", true, List.of("main"), "p");
        // the key computed before YAML support
        assertEquals("105a7559d1386e6fc5886b6cee8abd8294972656daa9a2202cad9a9a597b6b9b", groovy.key());
        assertNotEquals(groovy.key(), yaml.key());
    }
}
