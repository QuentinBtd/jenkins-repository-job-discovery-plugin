package io.jenkins.plugins.rjd.ownership;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import com.cloudbees.hudson.plugins.folder.AbstractFolderProperty;
import com.cloudbees.hudson.plugins.folder.AbstractFolderPropertyDescriptor;
import hudson.Extension;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.StaplerRequest2;

/**
 * Folder metadata owner. Several repositories may put jobs in one folder; only the {@code metadataOwner} (first
 * declaring owner) may set its display name and description.
 */
public class ManagedFolderProperty extends AbstractFolderProperty<AbstractFolder<?>> {
    public String metadataOwner;
    public String displayName;
    public String description;

    /**
     * Full name the plugin recorded this metadata at. A folder carrying the property under another name is a copy
     * (whose cleanup failed) or was moved: its metadata is never released there.
     */
    public String managedPath;

    public ManagedFolderProperty() {}

    @Override
    public AbstractFolderProperty<?> reconfigure(StaplerRequest2 req, JSONObject form) {
        return this;
    }

    @Extension
    public static class DescriptorImpl extends AbstractFolderPropertyDescriptor {
        @Override
        public String getDisplayName() {
            return "Managed by Repository Job Discovery";
        }
    }
}
