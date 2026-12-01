package io.jenkins.plugins.rjd.config;

import hudson.Extension;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import java.util.List;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** Ownership, drift and lifecycle policy. Null fields inherit. */
public class ReconciliationSettings extends AbstractDescribableImpl<ReconciliationSettings> {
    public static final ReconciliationSettings PLUGIN_DEFAULTS = new ReconciliationSettings(
            AdoptionPolicy.NEVER,
            DriftPolicy.RECONCILE,
            OrphanedJobAction.DISABLE,
            OrphanedFolderAction.KEEP,
            List.of());

    private AdoptionPolicy adoptionPolicy;
    private DriftPolicy driftPolicy;
    private OrphanedJobAction orphanedJobAction;
    private OrphanedFolderAction orphanedFolderAction;
    private List<ExplicitAdoption> adoptions;

    @DataBoundConstructor
    public ReconciliationSettings() {}

    public ReconciliationSettings(
            AdoptionPolicy a,
            DriftPolicy d,
            OrphanedJobAction j,
            OrphanedFolderAction f,
            List<ExplicitAdoption> adoptions) {
        this.adoptionPolicy = a;
        this.driftPolicy = d;
        this.orphanedJobAction = j;
        this.orphanedFolderAction = f;
        this.adoptions = adoptions;
    }

    public AdoptionPolicy getAdoptionPolicy() {
        return adoptionPolicy;
    }

    @DataBoundSetter
    public void setAdoptionPolicy(AdoptionPolicy adoptionPolicy) {
        this.adoptionPolicy = adoptionPolicy;
    }

    public DriftPolicy getDriftPolicy() {
        return driftPolicy;
    }

    @DataBoundSetter
    public void setDriftPolicy(DriftPolicy driftPolicy) {
        this.driftPolicy = driftPolicy;
    }

    public OrphanedJobAction getOrphanedJobAction() {
        return orphanedJobAction;
    }

    @DataBoundSetter
    public void setOrphanedJobAction(OrphanedJobAction orphanedJobAction) {
        this.orphanedJobAction = orphanedJobAction;
    }

    public OrphanedFolderAction getOrphanedFolderAction() {
        return orphanedFolderAction;
    }

    @DataBoundSetter
    public void setOrphanedFolderAction(OrphanedFolderAction a) {
        this.orphanedFolderAction = a;
    }

    /** Administrator-approved item mappings for {@link AdoptionPolicy#EXPLICIT}. */
    public List<ExplicitAdoption> getAdoptions() {
        return adoptions;
    }

    @DataBoundSetter
    public void setAdoptions(List<ExplicitAdoption> adoptions) {
        // [] is "no approved adoptions here", null is "inherit": an empty override must not inherit defaults
        this.adoptions = adoptions == null ? null : List.copyOf(adoptions);
    }

    public static ReconciliationSettings merge(ReconciliationSettings override, ReconciliationSettings base) {
        return new ReconciliationSettings(
                Settings.pick(override, base, ReconciliationSettings::getAdoptionPolicy),
                Settings.pick(override, base, ReconciliationSettings::getDriftPolicy),
                Settings.pick(override, base, ReconciliationSettings::getOrphanedJobAction),
                Settings.pick(override, base, ReconciliationSettings::getOrphanedFolderAction),
                Settings.pick(override, base, ReconciliationSettings::getAdoptions));
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<ReconciliationSettings> {}
}
