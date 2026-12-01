package io.jenkins.plugins.rjd.config;

import io.jenkins.plugins.rjd.util.AntGlob;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Final, local repository filter. Applied to every candidate even when a provider pre-filtered, so provider
 * optimizations can never change the selection. Exclusions always win.
 */
public final class RepositoryMatcher {
    private final boolean caseSensitive;
    private final Set<String> explicitIncludes;
    private final Predicate<String> include;
    private final Predicate<String> exclude;

    private RepositoryMatcher(
            boolean caseSensitive, Set<String> explicitIncludes, Predicate<String> include, Predicate<String> exclude) {
        this.caseSensitive = caseSensitive;
        this.explicitIncludes = explicitIncludes;
        this.include = include;
        this.exclude = exclude;
    }

    /** @throws IllegalArgumentException with a field-specific message on invalid configuration. */
    public static RepositoryMatcher of(RepositorySelection sel, boolean caseSensitive) {
        SelectionMode mode = sel.getMode();
        List<String> inc = sel.getIncludes();
        List<String> exc = sel.getExcludes();
        if (mode == SelectionMode.ALL && !inc.isEmpty()) {
            throw new IllegalArgumentException(
                    "repositories.includes is not used in mode ALL; use excludes or another mode");
        }
        if (mode != SelectionMode.ALL && inc.isEmpty()) {
            throw new IllegalArgumentException("repositories.includes is required in mode " + mode);
        }
        Set<String> explicit = null;
        Predicate<String> include;
        Predicate<String> exclude;
        switch (mode) {
            case ALL -> {
                include = r -> true;
                exclude = any(globs(exc, "excludes", caseSensitive));
            }
            case EXPLICIT -> {
                explicit = exact(inc, "includes", caseSensitive);
                Set<String> ex = exact(exc, "excludes", caseSensitive);
                Set<String> in = explicit;
                include = r -> in.contains(r);
                exclude = r -> ex.contains(r);
            }
            case ANT -> {
                include = any(globs(inc, "includes", caseSensitive));
                exclude = any(globs(exc, "excludes", caseSensitive));
            }
            case REGEX -> {
                include = any(regexes(inc, "includes", caseSensitive));
                exclude = any(regexes(exc, "excludes", caseSensitive));
            }
            default -> throw new IllegalArgumentException("unknown mode " + mode);
        }
        return new RepositoryMatcher(caseSensitive, explicit, include, exclude);
    }

    /** Provider-normalized identifier: no leading/trailing '/', lower-cased for case-insensitive providers. */
    public String normalize(String repository) {
        return normalizeId(repository, caseSensitive);
    }

    /** One normalization for configured exact entries and incoming names, so a stray '/' never changes a match. */
    public static String normalizeId(String repository, boolean caseSensitive) {
        String r = repository == null ? "" : repository.trim();
        while (r.startsWith("/")) {
            r = r.substring(1);
        }
        while (r.endsWith("/")) {
            r = r.substring(0, r.length() - 1);
        }
        return caseSensitive ? r : r.toLowerCase(Locale.ROOT);
    }

    public boolean matches(String repository) {
        String r = normalize(repository);
        return !exclude.test(r) && include.test(r);
    }

    /** Exact targets for providers that support individual lookups, or null when enumeration is needed. */
    public Set<String> targets() {
        return explicitIncludes;
    }

    private static Predicate<String> any(List<Predicate<String>> ps) {
        return r -> ps.stream().anyMatch(p -> p.test(r));
    }

    private static List<Predicate<String>> globs(List<String> patterns, String field, boolean cs) {
        List<Predicate<String>> out = new ArrayList<>();
        for (int i = 0; i < patterns.size(); i++) {
            try {
                AntGlob g = AntGlob.compile(patterns.get(i), cs);
                out.add(g::matches);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("repositories." + field + "[" + i + "]: " + e.getMessage());
            }
        }
        return out;
    }

    private static List<Predicate<String>> regexes(List<String> patterns, String field, boolean cs) {
        List<Predicate<String>> out = new ArrayList<>();
        for (int i = 0; i < patterns.size(); i++) {
            try {
                Pattern p = Pattern.compile(patterns.get(i), cs ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
                out.add(r -> p.matcher(r).matches());
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException(
                        "repositories." + field + "[" + i + "]: invalid regex: " + e.getDescription());
            }
        }
        return out;
    }

    private static Set<String> exact(List<String> ids, String field, boolean cs) {
        Set<String> out = new TreeSet<>();
        for (int i = 0; i < ids.size(); i++) {
            String id = normalizeId(ids.get(i), cs);
            if (id.isEmpty() || id.contains("*") || id.contains("?")) {
                throw new IllegalArgumentException(
                        "repositories." + field + "[" + i + "]: expected an exact repository identifier");
            }
            out.add(id);
        }
        return out;
    }
}
