package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;

/** Administrator-approved mapping: existing Jenkins item {@code item} may be adopted by {@code repository}. */
public class ExplicitAdoption extends AbstractDescribableImpl<ExplicitAdoption> {
    private final String item;
    private final String repository;

    @DataBoundConstructor
    public ExplicitAdoption(String item, String repository) {
        this.item = item;
        this.repository = repository;
    }

    public String getItem() {
        return item;
    }

    public String getRepository() {
        return repository;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<ExplicitAdoption> {}
}
