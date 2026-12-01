package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;

/** Explicit repository declaration for the generic {@code git} provider, which has no listing protocol. */
public class GitRemote extends AbstractDescribableImpl<GitRemote> {
    private final String repository;
    private final String remote;

    @DataBoundConstructor
    public GitRemote(String repository, String remote) {
        this.repository = repository;
        this.remote = remote;
    }

    public String getRepository() {
        return repository;
    }

    public String getRemote() {
        return remote;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<GitRemote> {}
}
