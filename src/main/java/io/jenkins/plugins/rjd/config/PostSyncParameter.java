package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;

/**
 * A post-sync build parameter in JCasC. JCasC cannot bind free-form maps, so the v1 contract's
 * {@code parameters: {k: v}} is expressed as a list of {@code {name, value}}; the value is a string converted
 * to the installed parameter definition's type.
 */
public class PostSyncParameter extends AbstractDescribableImpl<PostSyncParameter> {
    private final String name;
    private final String value;

    @DataBoundConstructor
    public PostSyncParameter(String name, String value) {
        this.name = name;
        this.value = value;
    }

    public String getName() {
        return name;
    }

    public String getValue() {
        return value;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<PostSyncParameter> {}
}
