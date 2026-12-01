package io.jenkins.plugins.rjd.manifest;

import java.io.StringReader;
import java.util.List;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.MarkedYAMLException;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.events.AliasEvent;
import org.yaml.snakeyaml.events.Event;

/** Safe YAML loading: plain data types only, duplicate keys rejected, size/alias/depth bounded. */
public final class YamlLoader {
    public static final int MAX_BYTES = 256 * 1024;
    static final int MAX_ALIASES = 20;

    private YamlLoader() {}

    public static Object load(String text, String file) throws ManifestException {
        if (text.length() > MAX_BYTES) {
            throw new ManifestException(List.of(file + ": larger than " + MAX_BYTES + " bytes"));
        }
        LoaderOptions opts = new LoaderOptions();
        opts.setAllowDuplicateKeys(false);
        opts.setMaxAliasesForCollections(MAX_ALIASES);
        opts.setNestingDepthLimit(32);
        opts.setCodePointLimit(MAX_BYTES);
        opts.setAllowRecursiveKeys(false);
        try {
            Yaml yaml = new Yaml(new SafeConstructor(opts));
            // SnakeYAML only counts aliases of collections: aliases of one long scalar would multiply it unbounded
            int aliases = 0;
            for (Event ev : yaml.parse(new StringReader(text))) {
                if (ev instanceof AliasEvent && ++aliases > MAX_ALIASES) {
                    throw new ManifestException(List.of(file + ": more than " + MAX_ALIASES + " aliases"));
                }
            }
            return yaml.load(text);
        } catch (MarkedYAMLException e) {
            String where =
                    e.getProblemMark() == null ? "" : ":" + (e.getProblemMark().getLine() + 1);
            throw new ManifestException(List.of(file + where + ": " + e.getProblem()));
        } catch (YAMLException e) {
            throw new ManifestException(List.of(file + ": " + e.getMessage()));
        }
    }
}
