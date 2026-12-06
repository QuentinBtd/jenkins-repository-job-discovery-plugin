package io.jenkins.plugins.rjd.plan;

import hudson.plugins.git.BranchSpec;
import hudson.plugins.git.GitSCM;
import hudson.plugins.git.UserRemoteConfig;
import hudson.plugins.git.extensions.GitSCMExtension;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Reads and builds the plugin-owned "Pipeline script from SCM" definition, or its YAML counterpart
 * ("Pipeline as YAML from SCM", optional pipeline-as-yaml plugin) when {@code yaml} is true.
 *
 * @param checkoutOptions null when the checkout can only select the configured branch head; otherwise a
 *     description of the extensions or refspec that may change which revision (and so which Jenkinsfile) runs.
 */
record ScmFields(
        String remote,
        String credentialsId,
        String branch,
        String scriptPath,
        boolean lightweight,
        boolean yaml,
        String checkoutOptions) {

    /** Extensions that do not change the checked-out revision. Anything else (pre-build merge, build chooser, ...) does. */
    private static final Set<String> SAFE_EXTENSIONS = Set.of(
            "AuthorInChangelog",
            "CheckoutOption",
            "CleanBeforeCheckout",
            "CleanCheckout",
            "CloneOption",
            "GitLFSPull",
            "LocalBranch",
            "PruneStaleBranch",
            "PruneStaleTag",
            "ScmName",
            "UserIdentity",
            "WipeWorkspace");

    ScmFields(
            String remote, String credentialsId, String branch, String scriptPath, boolean lightweight, boolean yaml) {
        this(remote, credentialsId, branch, scriptPath, lightweight, yaml, null);
    }

    /** The SCM, script path and checkout mode of a supported definition. */
    record Source(hudson.scm.SCM scm, String scriptPath, boolean lightweight, boolean yaml) {}

    /** @return null for any other definition (inline script, other plugins) */
    private static Source source(FlowDefinition definition) {
        // exact classes: a subclass may interpret the file otherwise (pipeline-as-yaml's own one parses YAML)
        if (definition != null && definition.getClass() == CpsScmFlowDefinition.class) {
            CpsScmFlowDefinition def = (CpsScmFlowDefinition) definition;
            return new Source(def.getScm(), def.getScriptPath(), def.isLightweight(), false);
        }
        // by name: the class only exists with the optional plugin, which must not be loaded without it
        if (definition != null && definition.getClass().getName().equals(YamlDefinition.CLASS)) {
            return YamlDefinition.source(definition);
        }
        return null;
    }

    /** @return the checkout mode of a supported definition, or null for any other */
    static Boolean lightweight(FlowDefinition definition) {
        Source s = source(definition);
        return s == null ? null : s.lightweight();
    }

    /**
     * Also the live definition's fingerprint, saved with post-sync attempts: a Groovy checkout keeps the text of the
     * record before YAML support, so attempts saved by older versions can still be retried.
     */
    @Override
    public String toString() {
        if (yaml) { // typed: a missing path differs from a file named "null"
            return "ScmFields:yaml:"
                    + io.jenkins.plugins.rjd.util.Hashing.canonical(java.util.Arrays.asList(
                            remote, credentialsId, branch, scriptPath, lightweight, checkoutOptions));
        }
        return "ScmFields[remote=" + remote + ", credentialsId=" + credentialsId + ", branch=" + branch
                + ", scriptPath=" + scriptPath + ", lightweight=" + lightweight + ", checkoutOptions="
                + checkoutOptions + "]";
    }

    /** Branch spec as stored in the job: explicit ref, so names with slashes are unambiguous. */
    static String ref(String branch) {
        return "refs/heads/" + branch;
    }

    static String refspec(String branch) {
        return "+" + ref(branch) + ":refs/remotes/origin/" + branch;
    }

    static ScmFields read(WorkflowJob job) {
        Source def = source(job.getDefinition());
        if (def != null
                && def.scm() instanceof GitSCM git
                && git.getUserRemoteConfigs().size() == 1
                && git.getBranches().size() == 1) {
            UserRemoteConfig urc = git.getUserRemoteConfigs().get(0);
            String spec = git.getBranches().get(0).getName();
            String branch = spec.startsWith("refs/heads/")
                    ? spec.substring(11)
                    : spec.startsWith("*/") ? spec.substring(2) : spec.startsWith("origin/") ? spec.substring(7) : spec;
            List<String> options = new ArrayList<>();
            if (!spec.startsWith("refs/heads/") && !spec.startsWith("*/")) {
                // Git resolves a bare or origin/ spec like rev-parse: a tag or commit of that name may win
                options.add("ambiguous branch spec " + spec);
            }
            for (GitSCMExtension e : git.getExtensions()) {
                if (!SAFE_EXTENSIONS.contains(e.getClass().getSimpleName())) {
                    options.add(e.getClass().getSimpleName());
                }
            }
            String rs = urc.getRefspec();
            if (rs != null && !rs.isBlank() && !rs.trim().equals(refspec(branch))) {
                options.add("refspec " + rs.trim());
            }
            String name = urc.getName();
            if (name != null && !name.isBlank() && !name.equals("origin")) {
                options.add("remote name " + name);
            }
            return new ScmFields(
                    urc.getUrl(),
                    urc.getCredentialsId(),
                    branch,
                    def.scriptPath(),
                    def.lightweight(),
                    def.yaml(),
                    options.isEmpty() ? null : String.join(", ", options));
        }
        return null;
    }

    /**
     * @param keep the live job, whose extensions that cannot change the checked-out revision (clean, LFS, ...)
     *     are carried over: only plugin-owned fields are rewritten, never an operator's workspace settings
     */
    FlowDefinition toDefinition(WorkflowJob keep) {
        List<GitSCMExtension> extensions = new ArrayList<>();
        FlowDefinition old = keep == null ? null : keep.getDefinition();
        // any CpsScmFlowDefinition subclass too: its workspace settings (LFS, clean, ...) are kept, not trusted
        Source def = source(old);
        hudson.scm.SCM oldScm = old instanceof CpsScmFlowDefinition c ? c.getScm() : def == null ? null : def.scm();
        if (oldScm instanceof GitSCM git) {
            for (GitSCMExtension e : git.getExtensions()) {
                if (SAFE_EXTENSIONS.contains(e.getClass().getSimpleName())) {
                    extensions.add(e);
                }
            }
        }
        UserRemoteConfig urc = new UserRemoteConfig(remote, "origin", refspec(branch), credentialsId);
        GitSCM scm = new GitSCM(List.of(urc), List.of(new BranchSpec(ref(branch))), null, null, extensions);
        if (yaml) {
            return YamlDefinition.create(scm, scriptPath, lightweight);
        }
        CpsScmFlowDefinition cps = new CpsScmFlowDefinition(scm, scriptPath);
        cps.setLightweight(lightweight);
        return cps;
    }

    /**
     * Remote identity is the exact configured URL (trimmed). Spellings such as a trailing {@code .git} can name a
     * different repository on a generic Git server, so they are never treated as aliases.
     */
    static boolean sameRemote(String a, String b) {
        return a != null && b != null && a.trim().equals(b.trim());
    }
}
