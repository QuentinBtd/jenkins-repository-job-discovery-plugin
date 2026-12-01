package io.jenkins.plugins.rjd.manifest;

import java.util.List;

/** One or more path-specific validation errors. */
public class ManifestException extends Exception {
    private final List<String> errors;

    public ManifestException(List<String> errors) {
        super(String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    public List<String> errors() {
        return errors;
    }
}
