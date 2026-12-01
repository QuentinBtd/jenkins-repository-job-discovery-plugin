package io.jenkins.plugins.rjd.scm;

import java.io.IOException;

/** A classified SCM failure. Only {@link Kind#NOT_FOUND} of a file at a resolved revision is authoritative. */
public class ScmReadException extends IOException {
    public enum Kind {
        BRANCH_NOT_FOUND,
        UNSAFE_PATH,
        LIMIT,
        UNSUPPORTED,
        IO
    }

    private final Kind kind;

    public ScmReadException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public ScmReadException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
