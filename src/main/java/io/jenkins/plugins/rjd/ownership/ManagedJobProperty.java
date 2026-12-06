package io.jenkins.plugins.rjd.ownership;

import hudson.Extension;
import hudson.model.Job;
import hudson.model.JobProperty;
import hudson.model.JobPropertyDescriptor;
import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * Ownership and sync state of a managed Pipeline job, stored in the job's own {@code config.xml}.
 * Survives job configuration saves ({@link #reconfigure}) and the Pipeline {@code properties} step, which only
 * removes properties it previously set. Fields are plain values for version-tolerant XStream persistence; new
 * fields must tolerate being null when older data is loaded.
 */
@edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
        value = {"PA_PUBLIC_PRIMITIVE_ATTRIBUTE", "URF_UNREAD_PUBLIC_OR_PROTECTED_FIELD"},
        justification = "XStream-persisted data holder")
public class ManagedJobProperty extends JobProperty<WorkflowJob> {
    public static final int FORMAT = 1;

    public int format = FORMAT;
    public String source;
    public String repository;
    public String pipelineId;
    public String origin;
    /**
     * Full name the plugin provisioned or adopted this job at. A job carrying the property under another name
     * is a copy (whose cleanup failed) or was moved: never treated as an orphan.
     */
    public String managedPath;

    // last applied plugin-owned fields
    public String remote;
    public String credentialsId;
    public String branch;
    public String configBranch;
    public String scriptPath;
    public boolean lightweight;
    /** "Pipeline as YAML from SCM" instead of a Groovy Jenkinsfile; false for jobs saved before YAML support. */
    public boolean yaml;

    public String displayName;
    public String description;
    public boolean managedDisabled;

    // fingerprints
    public String executionRevision;
    public String jenkinsfileHash;
    public String watchedFilesHash;
    public String lastAppliedHash;
    public long lastAppliedMillis;
    public String lastSuccessfulPostSyncHash;

    /** True when the plugin (manifest {@code disabled} or orphan policy) disabled the job; manual disables are kept. */
    public boolean disabledByPlugin;

    public String disabledReason;
    public boolean orphaned;
    public String adoptedFrom;

    /** Effective post-sync parameters/quiet period last applied, used for manual and retried builds. */
    public java.util.Map<String, Object> postSyncParameters;

    public int postSyncQuietPeriod;

    /** postSync.events includes repositoryChanged: the commit is part of what a build runs, also for retries. */
    public boolean postSyncByRevision;

    public List<String> bootstrappedParameters = new ArrayList<>();
    public PostSyncState postSync;

    /**
     * HMAC over the fields that give authority (owner, managed path, checkout remote, credentials, branch), set only
     * by the plugin. config.xml can be posted by anyone with Configure: without a valid seal the property is not
     * ownership, so it can neither get a job deleted or adopted, nor point a SYSTEM fetch at other credentials.
     */
    public String seal;

    private static final jenkins.security.HMACConfidentialKey SEAL_KEY =
            new jenkins.security.HMACConfidentialKey(ManagedJobProperty.class, "seal");

    public ManagedJobProperty() {}

    private String sealed() {
        // typed and quoted: an absent value and the text "null" differ, and no field can run into the next
        return SEAL_KEY.mac(io.jenkins.plugins.rjd.util.Hashing.canonical(
                java.util.Arrays.asList(source, repository, managedPath, remote, credentialsId, branch)));
    }

    /** Called by the plugin after it set the fields the seal covers. */
    public void seal() {
        seal = sealed();
    }

    public boolean isSealed() {
        return managedPath != null
                && seal != null
                && java.security.MessageDigest.isEqual(
                        seal.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                        sealed().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /**
     * {@link #owned}, and only at the path it was sealed for: a job moved since (not yet re-recorded by a scan)
     * must not use its recorded remote with the credentials of the folder it now sits in.
     */
    public static ManagedJobProperty ownedAt(WorkflowJob job) {
        ManagedJobProperty p = owned(job);
        return p != null && p.managedPath.equalsIgnoreCase(job.getFullName()) ? p : null;
    }

    /** The job's ownership, or null when it has none the plugin wrote (absent, or forged/edited by hand). */
    public static ManagedJobProperty owned(WorkflowJob job) {
        ManagedJobProperty p = job.getProperty(ManagedJobProperty.class);
        return p != null && p.isSealed() ? p : null;
    }

    /** Shallow copy of the persisted fields, to roll back an update whose save failed. */
    public ManagedJobProperty copy() {
        ManagedJobProperty c = new ManagedJobProperty();
        c.restoreFrom(this);
        return c;
    }

    public void restoreFrom(ManagedJobProperty other) {
        for (java.lang.reflect.Field f : ManagedJobProperty.class.getFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            try {
                f.set(this, f.get(other));
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    public String ownerKey() {
        return key(source, repository);
    }

    public static String key(String source, String repository) {
        return source + "::" + repository;
    }

    protected Object readResolve() {
        if (bootstrappedParameters == null) {
            bootstrappedParameters = new ArrayList<>();
        }
        return this;
    }

    /** Keep ownership when the job is configured through the UI; it is not form-editable. */
    @Override
    public JobProperty<?> reconfigure(StaplerRequest2 req, JSONObject form) {
        return this;
    }

    @Extension
    public static class DescriptorImpl extends JobPropertyDescriptor {
        @Override
        public boolean isApplicable(Class<? extends Job> jobType) {
            return WorkflowJob.class.isAssignableFrom(jobType);
        }

        @Override
        public String getDisplayName() {
            return "Managed by Repository Job Discovery";
        }
    }
}
