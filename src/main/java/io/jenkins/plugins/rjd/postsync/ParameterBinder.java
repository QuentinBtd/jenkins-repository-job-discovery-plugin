package io.jenkins.plugins.rjd.postsync;

import hudson.model.BooleanParameterDefinition;
import hudson.model.BooleanParameterValue;
import hudson.model.ParameterDefinition;
import hudson.model.ParameterValue;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.SimpleParameterDefinition;
import hudson.model.StringParameterDefinition;
import hudson.model.StringParameterValue;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Converts YAML/JCasC post-sync values to the job's installed parameter definitions.
 *
 * <ul>
 *   <li>Boolean definition: YAML boolean, or exactly {@code "true"}/{@code "false"}.</li>
 *   <li>{@link SimpleParameterDefinition} (string, text, choice, ...): {@code createValue(String)}; booleans
 *       become {@code true}/{@code false}, numbers their plain decimal form (Jenkins has no universal numeric
 *       parameter type).</li>
 *   <li>Other definitions whose default is a {@link StringParameterValue} (e.g. Hidden Parameter's
 *       {@code WHideParameterDefinition}): a {@link StringParameterValue} with the same conversion.</li>
 *   <li>Anything else fails closed. So does a job parameter without a default value.</li>
 * </ul>
 *
 * Missing definitions are bootstrapped before the first build, because Jenkins drops undefined parameters and
 * Pipeline only learns its definitions while running. Existing definitions are never replaced; the Jenkinsfile's
 * own {@code properties([parameters(...)])} takes over afterwards.
 */
public final class ParameterBinder {
    static final String BOOTSTRAP_DESCRIPTION = "Bootstrapped by Repository Job Discovery for post-sync builds; "
            + "the Jenkinsfile's parameter definitions take over after its first run.";

    private ParameterBinder() {}

    public static class BindException extends Exception {
        public BindException(String message) {
            super(message);
        }
    }

    /** Definitions that must be added before scheduling. */
    private static List<String> missing(WorkflowJob job, Map<String, Object> values) {
        ParametersDefinitionProperty pdp = job.getProperty(ParametersDefinitionProperty.class);
        List<String> out = new ArrayList<>();
        for (String name : values.keySet()) {
            if (pdp == null || pdp.getParameterDefinition(name) == null) {
                out.add(name);
            }
        }
        return out;
    }

    /**
     * Adds missing definitions without touching existing ones.
     *
     * @param prop when not null, the names added join its {@code bootstrappedParameters} (earlier ones kept) in the
     *     same save as the definitions: a stop in between never leaves a temporary parameter untracked
     */
    public static List<String> bootstrap(
            WorkflowJob job, Map<String, Object> values, io.jenkins.plugins.rjd.ownership.ManagedJobProperty prop)
            throws IOException {
        List<String> missing = missing(job, values);
        if (missing.isEmpty()) {
            return missing;
        }
        ParametersDefinitionProperty pdp = job.getProperty(ParametersDefinitionProperty.class);
        List<ParameterDefinition> defs = new ArrayList<>(pdp == null ? List.of() : pdp.getParameterDefinitions());
        for (String name : missing) {
            Object v = values.get(name);
            ParameterDefinition d;
            if (v instanceof Boolean) {
                BooleanParameterDefinition b = new BooleanParameterDefinition(name);
                b.setDefaultValue(false);
                b.setDescription(BOOTSTRAP_DESCRIPTION);
                d = b;
            } else {
                StringParameterDefinition s = new StringParameterDefinition(name, "");
                s.setDescription(BOOTSTRAP_DESCRIPTION);
                d = s;
            }
            defs.add(d);
        }
        // one persisted change: a stop between "remove" and "add" must never leave the job without its parameters
        ParametersDefinitionProperty replacement = new ParametersDefinitionProperty(defs);
        List<String> tracked = prop == null ? null : prop.bootstrappedParameters;
        try (hudson.BulkChange bc = new hudson.BulkChange(job)) {
            if (pdp != null) {
                job.removeProperty(pdp);
            }
            job.addProperty(replacement);
            if (prop != null) {
                List<String> names = new ArrayList<>(tracked);
                missing.stream().filter(n -> !names.contains(n)).forEach(names::add);
                prop.bootstrappedParameters = names;
            }
            bc.commit();
        } catch (IOException | RuntimeException e) {
            if (prop != null) {
                prop.bootstrappedParameters = tracked;
            }
            try (hudson.BulkChange undo = new hudson.BulkChange(job)) { // in memory only: never committed
                job.removeProperty(replacement);
                if (pdp != null) {
                    job.addProperty(pdp);
                }
            }
            throw e;
        }
        return missing;
    }

    /** Full parameter list: job defaults overlaid with converted post-sync values. */
    public static List<ParameterValue> bind(WorkflowJob job, Map<String, Object> values) throws BindException {
        ParametersDefinitionProperty pdp = job.getProperty(ParametersDefinitionProperty.class);
        if (pdp == null) {
            if (!values.isEmpty()) {
                throw new BindException("job has no parameter definitions for " + values.keySet());
            }
            return List.of();
        }
        for (String name : values.keySet()) {
            if (pdp.getParameterDefinition(name) == null) {
                throw new BindException("parameter '" + name + "' is not defined by the job");
            }
        }
        List<ParameterValue> out = new ArrayList<>();
        for (ParameterDefinition d : pdp.getParameterDefinitions()) {
            if (values.containsKey(d.getName())) {
                out.add(convert(d, values.get(d.getName())));
            } else {
                ParameterValue dv = d.getDefaultParameterValue();
                if (dv == null) {
                    throw new BindException("parameter '" + d.getName() + "' has no default value; "
                            + "add it to postSync.parameters or give it a default");
                }
                out.add(dv);
            }
        }
        return out;
    }

    static ParameterValue convert(ParameterDefinition d, Object v) throws BindException {
        String name = d.getName();
        if (v == null) {
            throw new BindException("parameter '" + name + "' has no value in postSync.parameters");
        }
        if (d instanceof BooleanParameterDefinition) {
            if (v instanceof Boolean b) {
                return new BooleanParameterValue(name, b);
            }
            if ("true".equals(v) || "false".equals(v)) {
                return new BooleanParameterValue(name, Boolean.parseBoolean((String) v));
            }
            throw new BindException("parameter '" + name + "' is boolean; value of type "
                    + v.getClass().getSimpleName() + " cannot be bound");
        }
        String s = asString(v);
        if (d instanceof SimpleParameterDefinition simple) {
            try {
                return simple.createValue(s);
            } catch (RuntimeException e) {
                // the definition's message may echo the value (which may be a secret): never copy it
                throw new BindException(
                        "parameter '" + name + "' (" + d.getClass().getSimpleName() + ") rejected the supplied value");
            }
        }
        if (d.getDefaultParameterValue() instanceof StringParameterValue) {
            return new StringParameterValue(name, s);
        }
        throw new BindException(
                "parameter '" + name + "' has unsupported type " + d.getClass().getName());
    }

    static String asString(Object v) {
        if (v instanceof Double || v instanceof Float) {
            return BigDecimal.valueOf(((Number) v).doubleValue())
                    .stripTrailingZeros()
                    .toPlainString();
        }
        return String.valueOf(v);
    }
}
