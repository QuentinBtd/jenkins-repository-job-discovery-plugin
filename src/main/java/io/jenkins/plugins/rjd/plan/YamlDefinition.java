package io.jenkins.plugins.rjd.plan;

import hudson.scm.SCM;
import io.jenkins.plugins.pipeline.PipelineAsYamlScmFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowDefinition;

/**
 * The only class touching the optional pipeline-as-yaml plugin: loaded only when a definition of that plugin
 * exists or a manifest asks for one (which the resolver refuses without the plugin).
 */
final class YamlDefinition {
    static final String CLASS = "io.jenkins.plugins.pipeline.PipelineAsYamlScmFlowDefinition";

    private YamlDefinition() {}

    static ScmFields.Source source(FlowDefinition definition) {
        PipelineAsYamlScmFlowDefinition d = (PipelineAsYamlScmFlowDefinition) definition;
        return new ScmFields.Source(d.getYamlJenkinsFileScm(), d.getYamlJenkinsFilePath(), d.isLightweight(), true);
    }

    static FlowDefinition create(SCM scm, String path, boolean lightweight) {
        return new PipelineAsYamlScmFlowDefinition(path, scm, lightweight);
    }
}
