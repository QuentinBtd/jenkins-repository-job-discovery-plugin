package io.jenkins.plugins.rjd.util;

import java.util.BitSet;

/**
 * Ant-style path glob: {@code *} and {@code ?} stay within one segment, {@code **} spans segments.
 * Matched segment by segment over the set of reachable pattern positions, never by a backtracking regex: the
 * pattern and the paths come from repositories, so matching must stay polynomial whatever they contain.
 */
public final class AntGlob {
    public static final int MAX_LENGTH = 512;
    private static final int MAX_DOUBLE_STARS = 8;

    private final String glob;
    private final String[] segments;
    /** Code points of each segment, compared against every path segment of a scan. */
    private final int[][] codes;

    private final boolean caseSensitive;

    private AntGlob(String glob, String[] segments, boolean caseSensitive) {
        this.glob = glob;
        this.segments = segments;
        this.codes = java.util.Arrays.stream(segments)
                .map(s -> s.codePoints().toArray())
                .toArray(int[][]::new);
        this.caseSensitive = caseSensitive;
    }

    public static AntGlob compile(String glob, boolean caseSensitive) {
        if (glob == null || glob.isEmpty()) {
            throw new IllegalArgumentException("empty pattern");
        }
        if (glob.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("pattern longer than " + MAX_LENGTH + " characters");
        }
        if (glob.indexOf('\\') >= 0 || glob.startsWith("/")) {
            throw new IllegalArgumentException("pattern must be a relative path using '/' separators: " + glob);
        }
        String g = glob.endsWith("/") ? glob + "**" : glob;
        String[] segments = g.split("/", -1);
        int doubleStars = 0;
        for (String s : segments) {
            if (s.equals("**")) {
                if (++doubleStars > MAX_DOUBLE_STARS) {
                    throw new IllegalArgumentException("too many '**' segments: " + glob);
                }
            } else if (s.contains("**")) {
                throw new IllegalArgumentException("'**' must be a whole path segment: " + glob);
            }
        }
        return new AntGlob(glob, segments, caseSensitive);
    }

    public boolean matches(String path) {
        return walk(path).get(segments.length);
    }

    /** Whether some path below directory {@code dir} could still match (decided on the name, not the depth). */
    public boolean canContain(String dir) {
        BitSet reached = walk(dir);
        // a pattern position before the end is still open: one more segment can continue the match
        int next = reached.nextSetBit(0);
        return next >= 0 && next < segments.length;
    }

    /** Pattern positions reachable after consuming every segment of {@code path}: O(segments x path). */
    private BitSet walk(String path) {
        BitSet states = closure(bit(0));
        for (String part : path.split("/", -1)) {
            int[] name = part.codePoints().toArray();
            BitSet next = new BitSet();
            for (int i = states.nextSetBit(0); i >= 0 && i < segments.length; i = states.nextSetBit(i + 1)) {
                if (segments[i].equals("**")) {
                    next.set(i); // "**" consumes this segment and may consume more
                } else if (segmentMatches(codes[i], name)) {
                    next.set(i + 1);
                }
            }
            states = closure(next);
            if (states.isEmpty()) {
                break;
            }
        }
        return states;
    }

    /** Adds the positions after each reachable "**", which may also match no segment at all. */
    private BitSet closure(BitSet states) {
        for (int i = states.nextSetBit(0); i >= 0 && i < segments.length; i = states.nextSetBit(i + 1)) {
            if (segments[i].equals("**")) {
                states.set(i + 1);
            }
        }
        return states;
    }

    private static BitSet bit(int i) {
        BitSet b = new BitSet();
        b.set(i);
        return b;
    }

    /** {@code *} and {@code ?} within one segment; greedy with one backtrack point, so O(pattern x name). */
    private boolean segmentMatches(int[] p, int[] n) {
        int pi = 0, ni = 0, star = -1, mark = 0;
        while (ni < n.length) {
            if (pi < p.length && (p[pi] == '?' || p[pi] != '*' && same(p[pi], n[ni]))) {
                pi++;
                ni++;
            } else if (pi < p.length && p[pi] == '*') {
                star = pi++;
                mark = ni;
            } else if (star >= 0) {
                pi = star + 1;
                ni = ++mark;
            } else {
                return false;
            }
        }
        while (pi < p.length && p[pi] == '*') {
            pi++;
        }
        return pi == p.length;
    }

    private boolean same(int a, int b) {
        return a == b
                // as Pattern.CASE_INSENSITIVE | UNICODE_CASE does: also folds pairs such as İ and ı
                || !caseSensitive && fold(a) == fold(b);
    }

    private static int fold(int c) {
        return Character.toLowerCase(Character.toUpperCase(c));
    }

    /** No wildcard at all: names exactly one path. */
    public boolean isLiteral() {
        return glob.indexOf('*') < 0 && glob.indexOf('?') < 0;
    }

    /**
     * Directory levels below {@link #literalPrefixDirectory()} that can contain a match, or -1 when unbounded
     * ({@code **}). E.g. {@code *.xml}: 0, {@code a/*}{@code /b.xml}: 1.
     */
    public int levelsBelowPrefix() {
        if (glob.contains("**") || glob.endsWith("/")) {
            return -1;
        }
        String prefix = literalPrefixDirectory();
        int prefixSegments = prefix.isEmpty() ? 0 : prefix.split("/").length;
        return glob.split("/").length - prefixSegments - 1;
    }

    /** Longest leading run of literal segments, used to bound traversal (e.g. ".jenkins/pipelines"). */
    public String literalPrefixDirectory() {
        String[] segments = glob.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            String s = segments[i];
            if (s.contains("*") || s.contains("?")) {
                break;
            }
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(s);
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return glob;
    }
}
