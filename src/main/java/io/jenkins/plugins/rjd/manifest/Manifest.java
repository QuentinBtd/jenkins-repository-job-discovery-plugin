package io.jenkins.plugins.rjd.manifest;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** A validated repository manifest ({@code version: 1}). Property maps are normalized and immutable in practice. */
public record Manifest(Map<String, Object> defaults, List<Folder> folders) {

    public record Folder(
            String path,
            String displayName,
            String description,
            List<Map<String, Object>> pipelines,
            List<Map<String, Object>> rules,
            int index) {}

    @SuppressWarnings("unchecked")
    public static Manifest parse(String text, String file) throws ManifestException {
        Object raw = YamlLoader.load(text, file);
        List<String> errors = new ArrayList<>();
        Map<String, Object> m = Schema.checkObject(Schema.MANIFEST, raw, "", errors);
        if (!errors.isEmpty()) {
            throw new ManifestException(
                    errors.stream().map(e -> file + ": " + e).toList());
        }
        List<Folder> folders = new ArrayList<>();
        List<Object> fs = (List<Object>) m.getOrDefault("folders", List.of());
        // A duplicate folder entry makes the job list ambiguous: reject the whole manifest so nothing is
        // treated as removed. Jenkins item names are case-insensitive.
        Map<String, Integer> seen = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < fs.size(); i++) {
            String path = (String) ((Map<String, Object>) fs.get(i)).get("path");
            Integer first = seen.putIfAbsent(path, i);
            if (first != null) {
                errors.add(file + ": folders[" + i + "].path: folder '" + path + "' is already declared at folders["
                        + first + "]; merge the entries");
            }
        }
        if (!errors.isEmpty()) {
            throw new ManifestException(errors);
        }
        for (int i = 0; i < fs.size(); i++) {
            Map<String, Object> f = (Map<String, Object>) fs.get(i);
            folders.add(new Folder(
                    (String) f.get("path"),
                    (String) f.get("displayName"),
                    (String) f.get("description"),
                    (List<Map<String, Object>>) f.getOrDefault("pipelines", List.of()),
                    (List<Map<String, Object>>) f.getOrDefault("discovery", List.of()),
                    i));
        }
        return new Manifest((Map<String, Object>) m.getOrDefault("defaults", Map.of()), folders);
    }

    /** Adjacent local configuration next to a discovered Jenkinsfile. */
    public static Map<String, Object> parseLocal(String text, String file) throws ManifestException {
        Object raw = YamlLoader.load(text, file);
        if (raw == null) {
            return Map.of();
        }
        List<String> errors = new ArrayList<>();
        Map<String, Object> m = Schema.checkObject(Schema.LOCAL, raw, "", errors);
        if (!errors.isEmpty()) {
            throw new ManifestException(
                    errors.stream().map(e -> file + ": " + e).toList());
        }
        return m;
    }
}
