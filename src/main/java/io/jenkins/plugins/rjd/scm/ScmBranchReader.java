package io.jenkins.plugins.rjd.scm;

import hudson.model.TaskListener;
import io.jenkins.plugins.rjd.util.AntGlob;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jenkins.scm.api.SCMFile;
import jenkins.scm.api.SCMFileSystem;
import jenkins.scm.api.SCMHead;
import jenkins.scm.api.SCMRevision;
import jenkins.scm.api.SCMSource;

/**
 * {@link BranchReader} over {@link SCMSource#fetch(SCMHead, TaskListener)} and
 * {@link SCMFileSystem#of(SCMSource, SCMHead, SCMRevision)}. Each branch is resolved once per scan and all
 * reads use that revision. There is no checkout fallback: providers without lightweight file system support
 * fail with an explicit UNSUPPORTED error.
 */
public final class ScmBranchReader implements BranchReader, Closeable {
    private static final int MAX_DEPTH = 32;

    private final SCMSource source;
    private final ProviderAdapter adapter;
    private final TaskListener listener;
    private final Map<String, Object> cache = new HashMap<>();
    private final List<SCMFileSystem> open = new ArrayList<>();

    public ScmBranchReader(SCMSource source, ProviderAdapter adapter, TaskListener listener) {
        this.source = source;
        this.adapter = adapter;
        this.listener = listener;
    }

    @Override
    public synchronized Snapshot branch(String name) throws IOException, InterruptedException {
        Object cached = cache.get(name);
        if (cached instanceof Snapshot s) {
            return s;
        }
        if (cached instanceof IOException e) {
            throw e;
        }
        try {
            Snapshot s = open(name);
            cache.put(name, s);
            return s;
        } catch (IOException e) {
            cache.put(name, e);
            throw e;
        }
    }

    private Snapshot open(String branch) throws IOException, InterruptedException {
        SCMHead head = adapter.head(branch);
        SCMRevision rev = source.fetch(head, listener);
        if (rev == null) {
            throw new ScmReadException(ScmReadException.Kind.BRANCH_NOT_FOUND, "branch '" + branch + "' not found");
        }
        SCMFileSystem fs = SCMFileSystem.of(source, head, rev);
        if (fs == null) {
            throw new ScmReadException(
                    ScmReadException.Kind.UNSUPPORTED,
                    "provider '" + adapter.type()
                            + "' does not support lightweight file access; no checkout fallback in v1");
        }
        open.add(fs);
        // a file system that follows the branch could read a newer commit than the one recorded
        if (!rev.equals(fs.getRevision())) {
            throw new ScmReadException(
                    ScmReadException.Kind.UNSUPPORTED,
                    "provider '" + adapter.type() + "' did not open branch '" + branch + "' at revision " + rev);
        }
        return new FsSnapshot(branch, rev, fs);
    }

    @Override
    public synchronized void close() {
        for (SCMFileSystem fs : open) {
            try {
                fs.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
        open.clear();
    }

    static final class FsSnapshot implements Snapshot {
        private final String branch;
        private final SCMRevision revision;
        private final SCMFileSystem fs;

        FsSnapshot(String branch, SCMRevision revision, SCMFileSystem fs) {
            this.branch = branch;
            this.revision = revision;
            this.fs = fs;
        }

        @Override
        public String branch() {
            return branch;
        }

        @Override
        public String revision() {
            return revision.toString();
        }

        /** Walks segment by segment so that symlinked directories are rejected, not followed. */
        private SCMFile resolve(String path, boolean wantFile) throws IOException, InterruptedException {
            SCMFile f = fs.getRoot();
            String[] segments = path.split("/");
            for (int i = 0; i < segments.length; i++) {
                f = f.child(segments[i]);
                SCMFile.Type t = f.getType();
                boolean last = i == segments.length - 1;
                // OTHER is a submodule (gitlink): its content is another repository's, never part of this one
                if (t == SCMFile.Type.NONEXISTENT || t == SCMFile.Type.OTHER) {
                    return null;
                }
                if (t == SCMFile.Type.LINK) {
                    throw new ScmReadException(
                            ScmReadException.Kind.UNSAFE_PATH, path + ": symbolic links are not followed");
                }
                if (!last && t != SCMFile.Type.DIRECTORY) {
                    return null;
                }
                if (last && wantFile && t != SCMFile.Type.REGULAR_FILE) {
                    throw new ScmReadException(ScmReadException.Kind.UNSAFE_PATH, path + ": not a regular file");
                }
                if (last && !wantFile && t != SCMFile.Type.DIRECTORY) {
                    return null;
                }
            }
            return f;
        }

        @Override
        public byte[] read(String path, int maxBytes) throws IOException, InterruptedException {
            SCMFile f = resolve(path, true);
            if (f == null) {
                return null;
            }
            try (InputStream in = f.content()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() + n > maxBytes) {
                        throw new ScmReadException(
                                ScmReadException.Kind.LIMIT, path + ": larger than " + maxBytes + " bytes");
                    }
                    out.write(buf, 0, n);
                }
                return out.toByteArray();
            }
        }

        @Override
        public List<String> list(AntGlob glob, int maxFiles) throws IOException, InterruptedException {
            if (glob.isLiteral()) {
                // an exact path is looked up directly, whatever the size of the rest of the repository
                String path = glob.toString();
                String parent = io.jenkins.plugins.rjd.util.Paths.parent(path);
                SCMFile dir = parent.isEmpty() ? fs.getRoot() : resolve(parent, false);
                if (dir == null) {
                    return List.of();
                }
                SCMFile.Type t =
                        dir.child(io.jenkins.plugins.rjd.util.Paths.leaf(path)).getType();
                if (t == SCMFile.Type.LINK) {
                    throw new ScmReadException(
                            ScmReadException.Kind.UNSAFE_PATH, path + ": symbolic links are not followed");
                }
                return t == SCMFile.Type.REGULAR_FILE ? List.of(path) : List.of();
            }
            // non-recursive patterns only need the directory levels they can match
            int levels = glob.levelsBelowPrefix();
            String prefix = glob.literalPrefixDirectory();
            SCMFile start = prefix.isEmpty() ? fs.getRoot() : resolve(prefix, false);
            List<String> out = new ArrayList<>();
            if (start == null) {
                return out;
            }
            record Entry(SCMFile file, String path, int depth) {}
            Deque<Entry> queue = new ArrayDeque<>();
            queue.add(new Entry(start, prefix, 0));
            int visited = 0;
            while (!queue.isEmpty()) {
                Entry e = queue.poll();
                // shortcut: children() lists a whole directory before maxFiles applies. JGit loads the whole tree
                // object anyway, so a bounded TreeWalk would save only a constant factor; switch to one through
                // GitSCMFileSystem if very large flat directories become a problem
                for (SCMFile c : e.file().children()) {
                    if (++visited > maxFiles) {
                        throw new ScmReadException(
                                ScmReadException.Kind.LIMIT,
                                "traversal for '" + glob + "' exceeded " + maxFiles + " entries");
                    }
                    String p = e.path().isEmpty() ? c.getName() : e.path() + "/" + c.getName();
                    SCMFile.Type t = c.getType();
                    if (t == SCMFile.Type.OTHER) {
                        continue; // a submodule: nothing of this repository is below it
                    }
                    boolean traversed = (levels < 0 || e.depth() < levels) && glob.canContain(p);
                    if (traversed && t == SCMFile.Type.LINK) {
                        // a directory here would be walked: a link here may hide matches, never read as absence
                        throw new ScmReadException(
                                ScmReadException.Kind.UNSAFE_PATH, p + ": symbolic links are not followed");
                    }
                    if (t == SCMFile.Type.DIRECTORY) {
                        if (!traversed) {
                            continue; // nothing below can match: too deep, or a name the pattern excludes
                        }
                        if (e.depth() >= MAX_DEPTH) {
                            // a skipped directory makes the result partial: never report it as absence
                            throw new ScmReadException(
                                    ScmReadException.Kind.LIMIT,
                                    "traversal for '" + glob + "' exceeded " + MAX_DEPTH + " directory levels at " + p);
                        }
                        queue.add(new Entry(c, p, e.depth() + 1));
                    } else if (glob.matches(p)) {
                        if (t != SCMFile.Type.REGULAR_FILE) {
                            // same as an exact path: skipping it silently would read as "removed"
                            throw new ScmReadException(
                                    ScmReadException.Kind.UNSAFE_PATH, p + ": symbolic links are not followed");
                        }
                        out.add(p);
                    }
                }
            }
            out.sort(null);
            return out;
        }
    }
}
