package io.jenkins.plugins.rjd.scm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration;
import io.jenkins.plugins.rjd.scan.ScanRecord;
import io.jenkins.plugins.rjd.scan.ScanService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.RealJenkinsExtension;

/** A controller without the optional hosted-provider plugins starts, and names the plugin a source needs. */
class MinimalInstallTest {
    @RegisterExtension
    private final RealJenkinsExtension rr = new RealJenkinsExtension()
            .omitPlugins("github-branch-source", "gitlab-branch-source", "cloudbees-bitbucket-branch-source", "gitea");

    @Test
    void missingProviderPluginsAreReported() throws Throwable {
        rr.then(r -> {
            assertNotNull(ProviderAdapter.forType("git"));
            assertNotNull(ProviderAdapter.forType("gerrit"));
            for (String type : List.of("github", "gitlab", "bitbucket", "gitea")) {
                assertNull(ProviderAdapter.forType(type), type);
                assertTrue(ProviderRegistry.availability(type).contains("plugin, which is not installed"), type);
            }
            RepositoryJobDiscoveryConfiguration.get().setSources(List.of(new DiscoverySource("gt", "gitea")));
            ScanRecord rec = ScanService.scan("gt", null, false, "test");
            assertEquals("FAILURE", rec.outcome);
            assertTrue(rec.errors.get(0).contains("requires the 'gitea' plugin"), rec.errors.toString());
        });
    }
}
