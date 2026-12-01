package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Administrator post-sync layer (JCasC defaults or source). Null fields inherit. */
public class PostSyncSettings extends AbstractDescribableImpl<PostSyncSettings> {
    private Boolean enabled;
    private List<String> events;
    private List<PostSyncParameter> parameters;
    private Integer quietPeriod;
    private RetrySettings retry;

    @DataBoundConstructor
    public PostSyncSettings() {}

    public Boolean getEnabled() {
        return enabled;
    }

    @DataBoundSetter
    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getEvents() {
        return events;
    }

    @DataBoundSetter
    public void setEvents(List<String> events) {
        // canonical spelling: the planner compares event names exactly
        this.events = events == null
                ? null
                : events.stream().map(x -> PostSyncEvent.fromId(x).id()).toList();
    }

    public List<PostSyncParameter> getParameters() {
        return parameters;
    }

    @DataBoundSetter
    public void setParameters(List<PostSyncParameter> parameters) {
        this.parameters = parameters == null || parameters.isEmpty() ? null : List.copyOf(parameters);
    }

    public Integer getQuietPeriod() {
        return quietPeriod;
    }

    @DataBoundSetter
    public void setQuietPeriod(Integer quietPeriod) {
        this.quietPeriod = quietPeriod;
    }

    public RetrySettings getRetry() {
        return retry;
    }

    @DataBoundSetter
    public void setRetry(RetrySettings retry) {
        this.retry = retry;
    }

    /** This layer as a repository-YAML-shaped map so all layers merge with the same rules. */
    public Map<String, Object> toLayer() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (enabled != null) {
            m.put("enabled", enabled);
        }
        if (events != null) {
            m.put("events", List.copyOf(events));
        }
        if (parameters != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            parameters.forEach(x -> p.put(x.getName(), x.getValue()));
            m.put("parameters", p);
        }
        if (quietPeriod != null) {
            m.put("quietPeriod", quietPeriod);
        }
        if (retry != null) {
            Map<String, Object> r = new LinkedHashMap<>();
            if (retry.getMaxAttempts() != null) {
                r.put("maxAttempts", retry.getMaxAttempts());
            }
            if (retry.getDelay() != null) {
                r.put("delay", retry.getDelay());
            }
            m.put("retry", r);
        }
        return m;
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<PostSyncSettings> {}
}
