package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Scan schedule and limits. Null fields inherit. */
public class ScanSettings extends AbstractDescribableImpl<ScanSettings> {
    public static final ScanSettings PLUGIN_DEFAULTS = new ScanSettings("H/15 * * * *", 5, 60, 2000);

    private String cron;
    private Integer parallelism;
    private Integer timeoutSeconds;
    private Integer maxFiles;

    @DataBoundConstructor
    public ScanSettings() {}

    public ScanSettings(String cron, Integer parallelism, Integer timeoutSeconds, Integer maxFiles) {
        this.cron = cron;
        this.parallelism = parallelism;
        this.timeoutSeconds = timeoutSeconds;
        this.maxFiles = maxFiles;
    }

    public String getCron() {
        return cron;
    }

    @DataBoundSetter
    public void setCron(String cron) {
        this.cron = hudson.Util.fixEmptyAndTrim(cron);
    }

    public Integer getParallelism() {
        return parallelism;
    }

    @DataBoundSetter
    public void setParallelism(Integer parallelism) {
        this.parallelism = parallelism;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    @DataBoundSetter
    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    /** Upper bound on files visited per glob traversal. */
    public Integer getMaxFiles() {
        return maxFiles;
    }

    @DataBoundSetter
    public void setMaxFiles(Integer maxFiles) {
        this.maxFiles = maxFiles;
    }

    public static ScanSettings merge(ScanSettings override, ScanSettings base) {
        return new ScanSettings(
                Settings.pick(override, base, ScanSettings::getCron),
                Settings.pick(override, base, ScanSettings::getParallelism),
                Settings.pick(override, base, ScanSettings::getTimeoutSeconds),
                Settings.pick(override, base, ScanSettings::getMaxFiles));
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<ScanSettings> {}
}
