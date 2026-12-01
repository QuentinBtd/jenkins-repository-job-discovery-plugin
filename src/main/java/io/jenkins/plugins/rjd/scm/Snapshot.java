package io.jenkins.plugins.rjd.scm;

import io.jenkins.plugins.rjd.util.AntGlob;
import java.io.IOException;
import java.util.List;

/** Read-only view of one branch at one resolved revision. All reads within a scan use the same revision. */
public interface Snapshot {
    String branch();

    String revision();

    /** @return file content, or null when the path does not exist at this revision (authoritative absence). */
    byte[] read(String path, int maxBytes) throws IOException, InterruptedException;

    /** Regular files under {@code glob}'s literal prefix matching {@code glob}, sorted; symlinks skipped. */
    List<String> list(AntGlob glob, int maxFiles) throws IOException, InterruptedException;
}
