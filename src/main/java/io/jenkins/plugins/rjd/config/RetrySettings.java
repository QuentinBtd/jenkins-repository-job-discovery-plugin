package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Bounded post-sync retry. {@code delay} is in seconds. */
public class RetrySettings extends AbstractDescribableImpl<RetrySettings> {
    private Integer maxAttempts;
    private Integer delay;

    @DataBoundConstructor
    public RetrySettings() {}

    public Integer getMaxAttempts() {
        return maxAttempts;
    }

    @DataBoundSetter
    public void setMaxAttempts(Integer maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public Integer getDelay() {
        return delay;
    }

    @DataBoundSetter
    public void setDelay(Integer delay) {
        this.delay = delay;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<RetrySettings> {}
}
