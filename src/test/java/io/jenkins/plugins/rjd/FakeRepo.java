package io.jenkins.plugins.rjd;

import io.jenkins.plugins.rjd.scm.BranchReader;
import io.jenkins.plugins.rjd.scm.ScmReadException;
import io.jenkins.plugins.rjd.scm.Snapshot;
import io.jenkins.plugins.rjd.util.AntGlob;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** In-memory repository: branch -> path -> content. */
public class FakeRepo implements BranchReader {
    final Map<String, Map<String, String>> branches = new HashMap<>();
    final Map<String, String> revisions = new HashMap<>();
    /** path -> number of reads, to check that work is not repeated. */
    final Map<String, Integer> reads = new HashMap<>();

    public FakeRepo file(String branch, String path, String content) {
        branches.computeIfAbsent(branch, b -> new TreeMap<>()).put(path, content);
        revisions.merge(branch, "r1", (a, b) -> a);
        return this;
    }

    public FakeRepo rev(String branch, String rev) {
        revisions.put(branch, rev);
        return this;
    }

    @Override
    public Snapshot branch(String name) throws ScmReadException {
        Map<String, String> files = branches.get(name);
        if (files == null) {
            throw new ScmReadException(ScmReadException.Kind.BRANCH_NOT_FOUND, "branch '" + name + "' not found");
        }
        return new Snapshot() {
            @Override
            public String branch() {
                return name;
            }

            @Override
            public String revision() {
                return revisions.get(name);
            }

            @Override
            public byte[] read(String path, int maxBytes) {
                reads.merge(path, 1, Integer::sum);
                String c = files.get(path);
                return c == null ? null : c.getBytes(StandardCharsets.UTF_8);
            }

            @Override
            public List<String> list(AntGlob glob, int maxFiles) {
                return files.keySet().stream().filter(glob::matches).sorted().toList();
            }
        };
    }
}
