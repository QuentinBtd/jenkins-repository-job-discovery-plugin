package io.jenkins.plugins.rjd.config;

import java.util.function.Function;

final class Settings {
    private Settings() {}

    /** Field-wise overlay: the override's non-null value wins. */
    static <T, V> V pick(T override, T base, Function<T, V> getter) {
        V v = override == null ? null : getter.apply(override);
        return v != null ? v : base == null ? null : getter.apply(base);
    }
}
