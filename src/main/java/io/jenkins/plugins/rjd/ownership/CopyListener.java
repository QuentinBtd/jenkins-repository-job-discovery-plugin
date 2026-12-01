package io.jenkins.plugins.rjd.ownership;

import com.cloudbees.hudson.plugins.folder.AbstractFolder;
import hudson.Extension;
import hudson.model.Item;
import hudson.model.listeners.ItemListener;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * "Copy from" duplicates config.xml, including this plugin's ownership. A copy is not declared by any
 * manifest, so keeping the marker would make the next scan treat it as an orphan (and delete it under
 * {@code DELETE}). Copies therefore start unmanaged, including the children of a copied folder.
 */
@Extension
public class CopyListener extends ItemListener {
    private static final Logger LOGGER = Logger.getLogger(CopyListener.class.getName());

    @Override
    public void onCopied(Item src, Item item) {
        release(item);
        if (item instanceof AbstractFolder<?> folder) {
            for (Item child : folder.getAllItems()) {
                release(child); // one failure must not stop the others
            }
        }
    }

    /** Failures are logged; such a copy stays protected anyway, because its recorded managed path differs. */
    private static void release(Item item) {
        try {
            releaseOrThrow(item);
        } catch (IOException | RuntimeException e) {
            LOGGER.log(Level.WARNING, "could not clear discovery ownership on the copy " + item.getFullName(), e);
        }
    }

    private static void releaseOrThrow(Item item) throws IOException {
        if (item instanceof WorkflowJob job && job.getProperty(ManagedJobProperty.class) != null) {
            job.removeProperty(ManagedJobProperty.class);
        } else if (item instanceof AbstractFolder<?> f && f.getProperties().get(ManagedFolderProperty.class) != null) {
            f.getProperties().remove(ManagedFolderProperty.class);
            f.save();
        }
    }
}
