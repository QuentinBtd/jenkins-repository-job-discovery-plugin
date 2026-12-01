package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Which repositories of a source are considered. Archived/fork/hidden filters are honoured only where the
 * provider exposes that information; otherwise configuration validation reports them as unsupported.
 */
public class RepositorySelection extends AbstractDescribableImpl<RepositorySelection> {
    private SelectionMode mode = SelectionMode.ALL;
    private List<String> includes = List.of();
    private List<String> excludes = List.of();
    private Boolean includeArchived;
    private Boolean includeForks;
    private Boolean includeHidden;

    @DataBoundConstructor
    public RepositorySelection() {}

    public RepositorySelection(SelectionMode mode, List<String> includes, List<String> excludes) {
        this.mode = mode;
        this.includes = List.copyOf(includes);
        this.excludes = List.copyOf(excludes);
    }

    public SelectionMode getMode() {
        return mode;
    }

    @DataBoundSetter
    public void setMode(SelectionMode mode) {
        this.mode = mode == null ? SelectionMode.ALL : mode;
    }

    public List<String> getIncludes() {
        return includes;
    }

    @DataBoundSetter
    public void setIncludes(List<String> includes) {
        this.includes = includes == null ? List.of() : List.copyOf(includes);
    }

    public List<String> getExcludes() {
        return excludes;
    }

    @DataBoundSetter
    public void setExcludes(List<String> excludes) {
        this.excludes = excludes == null ? List.of() : List.copyOf(excludes);
    }

    public Boolean getIncludeArchived() {
        return includeArchived;
    }

    @DataBoundSetter
    public void setIncludeArchived(Boolean includeArchived) {
        this.includeArchived = includeArchived;
    }

    public Boolean getIncludeForks() {
        return includeForks;
    }

    @DataBoundSetter
    public void setIncludeForks(Boolean includeForks) {
        this.includeForks = includeForks;
    }

    public Boolean getIncludeHidden() {
        return includeHidden;
    }

    @DataBoundSetter
    public void setIncludeHidden(Boolean includeHidden) {
        this.includeHidden = includeHidden;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<RepositorySelection> {}
}
