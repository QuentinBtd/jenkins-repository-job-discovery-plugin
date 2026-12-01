package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Global (JCasC) defaults, overridden field by field by each source. */
public class DiscoveryDefaults extends AbstractDescribableImpl<DiscoveryDefaults> {
    public static final String DEFAULT_CONFIG_PATH = ".jenkins/config.yaml";

    private String configPath;
    private String configBranch;
    private Boolean lightweight;
    private ScanSettings scan;
    private ReconciliationSettings reconciliation;
    private PostSyncSettings postSync;
    private TrustSettings trust;

    @DataBoundConstructor
    public DiscoveryDefaults() {}

    public String getConfigPath() {
        return configPath;
    }

    @DataBoundSetter
    public void setConfigPath(String configPath) {
        this.configPath = hudson.Util.fixEmptyAndTrim(configPath);
    }

    public String getConfigBranch() {
        return configBranch;
    }

    @DataBoundSetter
    public void setConfigBranch(String configBranch) {
        this.configBranch = hudson.Util.fixEmptyAndTrim(configBranch);
    }

    public Boolean getLightweight() {
        return lightweight;
    }

    @DataBoundSetter
    public void setLightweight(Boolean lightweight) {
        this.lightweight = lightweight;
    }

    public ScanSettings getScan() {
        return scan;
    }

    @DataBoundSetter
    public void setScan(ScanSettings scan) {
        this.scan = scan;
    }

    public ReconciliationSettings getReconciliation() {
        return reconciliation;
    }

    @DataBoundSetter
    public void setReconciliation(ReconciliationSettings reconciliation) {
        this.reconciliation = reconciliation;
    }

    public PostSyncSettings getPostSync() {
        return postSync;
    }

    @DataBoundSetter
    public void setPostSync(PostSyncSettings postSync) {
        this.postSync = postSync;
    }

    public TrustSettings getTrust() {
        return trust;
    }

    @DataBoundSetter
    public void setTrust(TrustSettings trust) {
        this.trust = trust;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<DiscoveryDefaults> {}
}
