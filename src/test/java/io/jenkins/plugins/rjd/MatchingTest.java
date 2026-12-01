package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.config.RepositoryMatcher;
import io.jenkins.plugins.rjd.config.RepositorySelection;
import io.jenkins.plugins.rjd.config.SelectionMode;
import io.jenkins.plugins.rjd.util.AntGlob;
import io.jenkins.plugins.rjd.util.Paths;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MatchingTest {
    private static RepositoryMatcher m(SelectionMode mode, List<String> inc, List<String> exc) {
        return RepositoryMatcher.of(new RepositorySelection(mode, inc, exc), true);
    }

    /** Traversal is pruned on names, not only on depth. */
    @Test
    void antGlobCanContain() {
        AntGlob g = AntGlob.compile("pipelines/service-*/Jenkinsfile", true);
        assertTrue(g.canContain("pipelines"));
        assertTrue(g.canContain("pipelines/service-api"));
        assertFalse(g.canContain("pipelines/docs"));
        assertFalse(g.canContain("pipelines/service-api/Jenkinsfile"));
        AntGlob deep = AntGlob.compile(".jenkins/**/pipeline.Jenkinsfile", true);
        assertTrue(deep.canContain(".jenkins/a/b"));
        assertFalse(deep.canContain("src"));
    }

    @Test
    void antGlobSemantics() {
        AntGlob g = AntGlob.compile("team-run/**", true);
        assertTrue(g.matches("team-run/a"));
        assertTrue(g.matches("team-run/a/b/c"));
        assertTrue(g.matches("team-run"));
        assertFalse(g.matches("team-runner/a"));
        AntGlob star = AntGlob.compile("jenkins-*", true);
        assertTrue(star.matches("jenkins-core"));
        assertFalse(star.matches("jenkins-x/y"), "* stays within one segment");
        AntGlob q = AntGlob.compile("a?c", true);
        assertTrue(q.matches("abc"));
        assertFalse(q.matches("a/c"));
        AntGlob mid = AntGlob.compile("**/archive/**", true);
        assertTrue(mid.matches("archive"));
        assertTrue(mid.matches("x/archive/y"));
        assertTrue(mid.matches("g/sub/archive/p"));
        assertFalse(mid.matches("g/archived/p"));
        AntGlob p = AntGlob.compile(".jenkins/pipelines/**/pipeline.Jenkinsfile", true);
        assertTrue(p.matches(".jenkins/pipelines/renovate/pipeline.Jenkinsfile"));
        assertTrue(p.matches(".jenkins/pipelines/pipeline.Jenkinsfile"));
        assertEquals(".jenkins/pipelines", p.literalPrefixDirectory());
        assertThrows(IllegalArgumentException.class, () -> AntGlob.compile("a**b", true));
        assertThrows(IllegalArgumentException.class, () -> AntGlob.compile("/abs", true));
        assertFalse(AntGlob.compile("Foo/*", true).matches("foo/x"));
        assertTrue(AntGlob.compile("Foo/*", false).matches("foo/x"));
        assertTrue(AntGlob.compile("*a?c*", true).matches("xxabcabc"));
        assertFalse(AntGlob.compile("*a?c*", true).matches("xxabd"));
        assertTrue(AntGlob.compile("İ*", false).matches("ı-app"), "Unicode case folding, as the old regex did");
        // repeated "**" collapse, so "release/**/**" behaves like "release/**" (which always matched "release")
        assertTrue(AntGlob.compile("release/**/**", true).matches("release"));
        assertFalse(AntGlob.compile("release/**/**", true).matches("releases/x"));
        // "*" and trailing "**" agree on line separators inside a name (the old regex did not)
        String lineSeparator = "release/a" + (char) 0x2028 + "b";
        assertTrue(AntGlob.compile("release/*", true).matches(lineSeparator));
        assertTrue(AntGlob.compile("release/**", true).matches(lineSeparator));
    }

    /** Repository-written patterns once compiled to a backtracking regex: these took minutes per path. */
    @Test
    void antGlobStaysPolynomialOnHostilePatterns() {
        String deep = String.join("/", java.util.Collections.nCopies(32, "a".repeat(15)));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
            assertFalse(AntGlob.compile("*a*a*a*a*a*a*a*a*b", true).matches("a".repeat(250)));
            AntGlob g = AntGlob.compile("**/*a*a*a/**/*a*a*a/**/*a*a*a/**/*a*a*a/**/b", true);
            assertFalse(g.matches(deep));
            assertTrue(g.canContain(deep));
        });
    }

    @Test
    void allModeWithAntExclusions() {
        RepositoryMatcher r = m(SelectionMode.ALL, List.of(), List.of("td-archive-*", "**/archive/**"));
        assertTrue(r.matches("group/subgroup/project"));
        assertFalse(r.matches("td-archive-old"));
        assertFalse(r.matches("group/archive/x"));
        assertNull(r.targets());
        assertThrows(IllegalArgumentException.class, () -> m(SelectionMode.ALL, List.of("x"), List.of()));
    }

    @Test
    void explicitMode() {
        RepositoryMatcher r = m(SelectionMode.EXPLICIT, List.of("project-a", "group/project-b"), List.of("project-a"));
        assertFalse(r.matches("project-a"), "exclusions win");
        assertTrue(r.matches("group/project-b"));
        assertTrue(r.matches("/group/project-b/"), "normalized");
        assertFalse(r.matches("group/project-bb"));
        assertEquals(Set.of("project-a", "group/project-b"), r.targets());
        assertThrows(IllegalArgumentException.class, () -> m(SelectionMode.EXPLICIT, List.of(), List.of()));
        assertThrows(IllegalArgumentException.class, () -> m(SelectionMode.EXPLICIT, List.of("a*"), List.of()));
    }

    /** Slashes on the configuration side never change selection. */
    @Test
    void explicitEntriesAreNormalizedLikeNames() {
        RepositoryMatcher r = m(SelectionMode.EXPLICIT, List.of("team/app/", "/team/b"), List.of("team/b/"));
        assertTrue(r.matches("team/app"));
        assertFalse(r.matches("team/b"), "exclusion with a trailing slash still excludes");
        assertEquals(Set.of("team/app", "team/b"), r.targets());
        assertThrows(IllegalArgumentException.class, () -> m(SelectionMode.EXPLICIT, List.of("/"), List.of()));
    }

    @Test
    void antMode() {
        RepositoryMatcher r = m(SelectionMode.ANT, List.of("jenkins-*", "team-run/**"), List.of("team-run/secret/**"));
        assertTrue(r.matches("jenkins-tools"));
        assertTrue(r.matches("team-run/a/b"));
        assertFalse(r.matches("team-run/secret/x"));
        assertFalse(r.matches("other/jenkins-tools"));
    }

    @Test
    void regexModeIsWholeIdentifier() {
        RepositoryMatcher r = m(SelectionMode.REGEX, List.of("infra/.*"), List.of(".*-sandbox"));
        assertTrue(r.matches("infra/net/dns"));
        assertFalse(r.matches("infra/net-sandbox"));
        assertFalse(r.matches("xinfra/net"), "whole-identifier matching");
        assertThrows(IllegalArgumentException.class, () -> m(SelectionMode.REGEX, List.of("("), List.of()));
        RepositoryMatcher ci = RepositoryMatcher.of(
                new RepositorySelection(SelectionMode.REGEX, List.of("Infra/.*"), List.of()), false);
        assertTrue(ci.matches("INFRA/X"));
        assertEquals("infra/x", ci.normalize("INFRA/X"));
    }

    @Test
    void repoPathsAndItemNames() {
        assertNull(Paths.checkRepoPath(".jenkins/config.yaml"));
        for (String bad : List.of("../x", "/etc/passwd", "a//b", "a/./b", "a\\b", "C:/x", "", "a/\u0000")) {
            assertTrue(Paths.checkRepoPath(bad) != null, bad);
        }
        assertNull(Paths.checkItemPath("team_run/jenkins"));
        assertTrue(Paths.checkItemPath("team run") != null);
        assertTrue(Paths.checkItemPath("a/../b") != null);
        assertTrue(Paths.checkItemName("..") != null);
        // Jenkins.checkGoodName refuses a trailing dot: caught at validation, not at every apply
        assertTrue(Paths.checkItemName("build.") != null);
        assertTrue(Paths.checkItemPath("a./b") != null);
        assertNull(Paths.checkItemName("v1.2"));
        // a total bound, not only per segment: every parent of a folder path is kept as its own string
        String deep = String.join("/", java.util.Collections.nCopies(256, "a"));
        assertNull(Paths.checkItemPath(deep.substring(0, Paths.MAX_PATH - 1)));
        assertTrue(Paths.checkItemPath(deep + "/b").contains("longer than"));
    }
}
