package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.manifest.Layers;
import io.jenkins.plugins.rjd.manifest.Manifest;
import io.jenkins.plugins.rjd.manifest.ManifestException;
import io.jenkins.plugins.rjd.util.Hashing;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ManifestTest {
    static String errors(String yaml) {
        ManifestException e = assertThrows(ManifestException.class, () -> Manifest.parse(yaml, "config.yaml"));
        return String.join("\n", e.errors());
    }

    @Test
    void examplesAreValid() throws Exception {
        Manifest m =
                Manifest.parse(Files.readString(Path.of("examples/repository/.jenkins/config.yaml")), "config.yaml");
        assertEquals(3, m.folders().size());
        assertEquals("📁 Example", m.folders().get(0).displayName());
        Map<String, Object> local = Manifest.parseLocal(
                Files.readString(Path.of("examples/repository/.jenkins/pipelines/renovate/config.yaml")),
                "config.yaml");
        assertEquals("Renovate", local.get("displayName"));
    }

    @Test
    void strictValidationWithPaths() {
        assertTrue(errors("version: 2\n").contains("version: unsupported version 2"));
        assertTrue(errors("folders: []\n").contains("version: required"));
        assertTrue(errors("version: 1\nfoo: 1\n").contains("foo: unknown field"));
        assertTrue(errors("version: 1\nversion: 1\n").contains("duplicate key"));
        String e = errors(
                "version: 1\nfolders:\n  - path: a\n    pipelines:\n      - name: x\n        scriptPath: ../evil\n        lightweight: yes please\n");
        assertTrue(e.contains("folders[0].pipelines[0].scriptPath: must be normalized"), e);
        assertTrue(e.contains("folders[0].pipelines[0].lightweight: expected boolean"), e);
        assertTrue(errors("version: 1\ndefaults:\n  definition: xml\n")
                .contains("defaults.definition: expected one of [groovy, yaml]"));
        assertTrue(errors("version: 1\nfolders:\n  - path: 'a b'\n").contains("folders[0].path"));
        assertTrue(errors("version: 1\nfolders:\n  - path: a\n    displayName: '${secret}'\n")
                .contains("unknown template variable"));
        assertTrue(errors(
                        "version: 1\nfolders:\n  - path: a\n    discovery:\n      - pattern: '**'\n        nameStrategy: magic\n")
                .contains("nameStrategy: expected one of"));
        assertTrue(errors("version: 1\ndefaults:\n  branch: refs/heads/x\n").contains("defaults.branch"));
        assertTrue(errors("version: 1\ndefaults:\n  postSync:\n    events: [nope]\n")
                .contains("unknown post-sync event"));
        // Non-finite numbers are rejected up front, before any job changes
        assertTrue(errors("version: 1\ndefaults:\n  postSync:\n    parameters:\n      x: .inf\n")
                .contains("defaults.postSync.parameters.x: expected a finite number"));
        assertTrue(errors("version: 1\ndefaults:\n  postSync:\n    parameters:\n      x: [1]\n")
                .contains("expected boolean, string or number"));
    }

    @Test
    void unsafeYamlIsRejected() {
        assertTrue(errors(
                        "!!javax.script.ScriptEngineManager [!!java.net.URLClassLoader [[!!java.net.URL [\"http://x\"]]]]\n")
                .contains("config.yaml"));
        StringBuilder bomb = new StringBuilder("version: 1\na: &a [x,x,x,x,x,x,x,x,x]\n");
        for (int i = 0; i < 30; i++) {
            bomb.append("b").append(i).append(": &b").append(i).append(" [*a,*a,*a,*a,*a,*a,*a,*a,*a]\n");
        }
        assertThrows(ManifestException.class, () -> Manifest.parse(bomb.toString(), "config.yaml"));
    }

    /** Aliases of one long scalar are counted too, and repository text echoed in errors is cut short. */
    @Test
    void scalarAliasesAndEchoedValuesAreBounded() {
        String big = "x".repeat(100_000);
        String aliases = "version: 1\ns: &s \"" + big + "\"\nfolders: [" + "*s,".repeat(21) + "*s]\n";
        assertTrue(errors(aliases).contains("more than 20 aliases"));
        String e = errors("version: \"" + big + "\"\n");
        assertTrue(e.length() < 300, "echoed value is truncated: " + e.length());
        assertTrue(e.contains("version: unsupported version xxx"), e);
    }

    @Test
    void nullMeansInheritAndListsReplace() throws Exception {
        Manifest m = Manifest.parse("version: 1\ndefaults:\n  branch: ~\n  watchPaths: []\n", "c");
        assertEquals(Map.of("watchPaths", List.of()), m.defaults());
        Map<String, Object> merged = Layers.merge(
                Map.of(
                        "lightweight",
                        true,
                        "watchPaths",
                        List.of("a/**"),
                        "postSync",
                        Map.of("enabled", true, "parameters", Map.of("a", 1, "b", 2))),
                Map.of(
                        "lightweight",
                        false,
                        "watchPaths",
                        List.of(),
                        "postSync",
                        Map.of("parameters", Map.of("b", 3))));
        assertEquals(false, merged.get("lightweight"), "explicit false kept");
        assertEquals(List.of(), merged.get("watchPaths"), "lists replace");
        assertEquals(
                Map.of("enabled", true, "parameters", Map.of("a", 1, "b", 3)),
                merged.get("postSync"),
                "maps merge by key");
    }

    @Test
    void hashingIsCanonical() {
        assertEquals(
                Hashing.canonical(Map.of("b", 1, "a", List.of(true, "x"))),
                Hashing.canonical(new java.util.LinkedHashMap<>(Map.of("a", List.of(true, "x"), "b", 1))));
        assertTrue(
                !Hashing.canonical(Map.of("a", 1)).equals(Hashing.canonical(Map.of("a", "1"))),
                "types are significant");
    }

    /** 123 and '123' would name one job twice; only quoted (string) keys are accepted. */
    @Test
    void overrideKeysMustBeStrings() throws Exception {
        String head = "version: 1\nfolders:\n  - path: f\n    discovery:\n"
                + "      - pattern: 'pipelines/*/Jenkinsfile'\n        overrides:\n";
        String mixed = errors(head + "          123: {disabled: true}\n          '123': {disabled: false}\n");
        assertTrue(mixed.contains("override keys must be strings"), mixed);
        Manifest.parse(head + "          '123': {disabled: true}\n", "config.yaml");
    }
}
