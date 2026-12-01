package io.jenkins.plugins.rjd.config;

import java.util.Map;

/** A source with global defaults and plugin defaults applied. Immutable snapshot used by one scan. */
public record EffectiveSource(
        DiscoverySource source,
        String configPath,
        String configBranch,
        boolean lightweight,
        ScanSettings scan,
        ReconciliationSettings reconciliation,
        TrustSettings trust,
        Map<String, Object> globalPostSync,
        Map<String, Object> sourcePostSync) {

    public String name() {
        return source.getName();
    }

    public String checkoutCredentialsId() {
        return source.getCheckoutCredentialsId() != null
                ? source.getCheckoutCredentialsId()
                : source.getCredentialsId();
    }

    public static EffectiveSource of(DiscoveryDefaults d, DiscoverySource s) {
        DiscoveryDefaults defaults = d == null ? new DiscoveryDefaults() : d;
        String configPath = s.getConfigPath() != null
                ? s.getConfigPath()
                : defaults.getConfigPath() != null ? defaults.getConfigPath() : DiscoveryDefaults.DEFAULT_CONFIG_PATH;
        String configBranch = s.getConfigBranch() != null ? s.getConfigBranch() : defaults.getConfigBranch();
        boolean lightweight = s.getLightweight() != null
                ? s.getLightweight()
                : defaults.getLightweight() == null || defaults.getLightweight();
        return new EffectiveSource(
                s,
                configPath,
                configBranch,
                lightweight,
                ScanSettings.merge(s.getScan(), ScanSettings.merge(defaults.getScan(), ScanSettings.PLUGIN_DEFAULTS)),
                ReconciliationSettings.merge(
                        s.getReconciliation(),
                        ReconciliationSettings.merge(
                                defaults.getReconciliation(), ReconciliationSettings.PLUGIN_DEFAULTS)),
                TrustSettings.merge(
                        s.getTrust(), TrustSettings.merge(defaults.getTrust(), TrustSettings.PLUGIN_DEFAULTS)),
                defaults.getPostSync() == null
                        ? Map.of()
                        : defaults.getPostSync().toLayer(),
                s.getPostSync() == null ? Map.of() : s.getPostSync().toLayer());
    }
}
