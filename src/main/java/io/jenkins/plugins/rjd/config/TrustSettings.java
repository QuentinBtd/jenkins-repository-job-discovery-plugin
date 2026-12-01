package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Administrator trust decisions. Repository content can never widen these.
 * <ul>
 *   <li>{@code allowAutomaticBuilds}: post-sync builds may be scheduled at all (default false).</li>
 *   <li>{@code trustedBranches}: Ant globs; both the configuration and execution branch must match for automation.</li>
 *   <li>{@code destinations}: Ant globs over full Jenkins item paths a source may create or manage.</li>
 * </ul>
 */
public class TrustSettings extends AbstractDescribableImpl<TrustSettings> {
    public static final TrustSettings PLUGIN_DEFAULTS = new TrustSettings(false, List.of(), List.of("**"));

    private Boolean allowAutomaticBuilds;
    private List<String> trustedBranches;
    private List<String> destinations;

    @DataBoundConstructor
    public TrustSettings() {}

    public TrustSettings(Boolean allow, List<String> branches, List<String> destinations) {
        this.allowAutomaticBuilds = allow;
        this.trustedBranches = branches;
        this.destinations = destinations;
    }

    public Boolean getAllowAutomaticBuilds() {
        return allowAutomaticBuilds;
    }

    @DataBoundSetter
    public void setAllowAutomaticBuilds(Boolean allowAutomaticBuilds) {
        this.allowAutomaticBuilds = allowAutomaticBuilds;
    }

    public List<String> getTrustedBranches() {
        return trustedBranches;
    }

    @DataBoundSetter
    public void setTrustedBranches(List<String> trustedBranches) {
        this.trustedBranches = trustedBranches == null ? null : List.copyOf(trustedBranches);
    }

    public List<String> getDestinations() {
        return destinations;
    }

    @DataBoundSetter
    public void setDestinations(List<String> destinations) {
        this.destinations = destinations == null ? null : List.copyOf(destinations);
    }

    public static TrustSettings merge(TrustSettings override, TrustSettings base) {
        return new TrustSettings(
                Settings.pick(override, base, TrustSettings::getAllowAutomaticBuilds),
                Settings.pick(override, base, TrustSettings::getTrustedBranches),
                Settings.pick(override, base, TrustSettings::getDestinations));
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<TrustSettings> {}
}
