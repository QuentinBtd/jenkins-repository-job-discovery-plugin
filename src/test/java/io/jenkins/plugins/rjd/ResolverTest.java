package io.jenkins.plugins.rjd;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.jenkins.plugins.rjd.config.DiscoveryDefaults;
import io.jenkins.plugins.rjd.config.DiscoverySource;
import io.jenkins.plugins.rjd.config.EffectiveSource;
import io.jenkins.plugins.rjd.config.PostSyncParameter;
import io.jenkins.plugins.rjd.config.PostSyncSettings;
import io.jenkins.plugins.rjd.config.TrustSettings;
import io.jenkins.plugins.rjd.resolve.DesiredJob;
import io.jenkins.plugins.rjd.resolve.RepositoryResult;
import io.jenkins.plugins.rjd.resolve.Resolver;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ResolverTest {
    static final String EX = "examples/repository/";

    static String ex(String p) throws IOException {
        return Files.readString(Path.of(EX + p));
    }

    static FakeRepo example() throws IOException {
        FakeRepo r = new FakeRepo();
        for (String b : List.of("master", "develop")) {
            r.file(b, ".jenkins/config.yaml", ex(".jenkins/config.yaml"));
            for (String n : List.of("renovate", "backup", "legacy")) {
                r.file(
                        b,
                        ".jenkins/pipelines/" + n + "/pipeline.Jenkinsfile",
                        ex(".jenkins/pipelines/" + n + "/pipeline.Jenkinsfile"));
            }
            r.file(b, ".jenkins/pipelines/renovate/config.yaml", ex(".jenkins/pipelines/renovate/config.yaml"));
        }
        // the explicit Jenkinsfile exists solely on develop
        r.file("develop", ".jenkins/pipelines/deploy/Jenkinsfile", ex(".jenkins/pipelines/deploy/Jenkinsfile"));
        r.rev("develop", "d1");
        return r;
    }

    static EffectiveSource source(java.util.function.Consumer<DiscoverySource> c) {
        DiscoverySource s = new DiscoverySource("src", "git");
        s.setConfigBranch("master");
        s.setCredentialsId("http");
        s.setCheckoutCredentialsId("ssh");
        c.accept(s);
        return EffectiveSource.of(new DiscoveryDefaults(), s);
    }

    static RepositoryResult resolve(EffectiveSource es, FakeRepo repo) throws InterruptedException {
        return new Resolver(es, "team/app", "ssh://git/team/app", repo).resolve();
    }

    static Map<String, DesiredJob> jobs(RepositoryResult r) {
        return r.jobs.stream().collect(Collectors.toMap(DesiredJob::fullName, Function.identity()));
    }

    @Test
    void exampleResolvesWithBranchSeparationAndPrecedence() throws Exception {
        RepositoryResult r = resolve(source(s -> {}), example());
        assertEquals(RepositoryResult.Status.OK, r.status, r.errors.toString());
        assertTrue(r.errors.isEmpty(), r.errors.toString());
        Map<String, DesiredJob> j = jobs(r);
        assertEquals(
                List.of(
                        "example/deploy",
                        "team_run/jenkins/backup",
                        "team_run/jenkins/legacy",
                        "team_run/jenkins/renovate"),
                j.keySet().stream().sorted().toList());

        DesiredJob deploy = j.get("example/deploy");
        assertEquals("develop", deploy.branch());
        assertEquals("d1", deploy.executionRevision());
        assertEquals("🚀 Deploy", deploy.displayName());
        assertEquals("ssh", deploy.credentialsId(), "checkout credentials are bound, not discovery credentials");

        DesiredJob renovate = j.get("team_run/jenkins/renovate");
        assertEquals("🤖 Renovate", renovate.displayName(), "override beats sidecar");
        assertEquals("Automated dependency updates", renovate.description(), "sidecar beats rule");
        assertEquals("master", renovate.branch(), "falls back to discoveryBranch");
        assertEquals(Map.of("updatePipelineOnly", true), renovate.postSyncParameters());
        assertTrue(renovate.watchedFilesHash() != null);
        assertTrue(renovate.lightweight());

        assertEquals("develop", j.get("team_run/jenkins/backup").branch());
        assertTrue(j.get("team_run/jenkins/legacy").disabled());
        assertEquals("🔧 legacy", j.get("team_run/jenkins/legacy").displayName(), "template from rule");

        List<String> folders = r.folders.stream().map(f -> f.path()).toList();
        assertEquals(List.of("example", "team_run", "team_run/jenkins"), folders);
    }

    /** Checkout credentials are never bound to a plain-HTTP remote, loopback included. */
    @Test
    void checkoutCredentialsNeverGoOverPlainHttp() throws Exception {
        EffectiveSource es = source(s -> {});
        RepositoryResult r = new Resolver(es, "team/app", "http://git.internal/team/app.git", example()).resolve();
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("plain http://")), r.errors.toString());
        assertTrue(r.jobs.isEmpty());
        // loopback too: an agent's Git may go through a proxy of its own
        r = new Resolver(es, "team/app", "http://127.0.0.1:8080/team/app.git", example()).resolve();
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("plain http://")), r.errors.toString());
        r = new Resolver(es, "team/app", "https://git.internal/team/app.git", example()).resolve();
        assertTrue(r.errors.isEmpty(), r.errors.toString());
    }

    @Test
    void missingJenkinsfileOnExecutionBranchIsAnItemError() throws Exception {
        FakeRepo repo = example();
        repo.branches.get("develop").remove(".jenkins/pipelines/deploy/Jenkinsfile");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertEquals(RepositoryResult.Status.OK, r.status);
        assertTrue(r.itemErrors.get("example/deploy").contains("not found on branch develop"));
        assertFalse(jobs(r).containsKey("example/deploy"));
    }

    @Test
    void missingBranchAndAbsentManifest() throws Exception {
        FakeRepo repo = example();
        repo.branches.remove("develop");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertTrue(r.itemErrors.get("example/deploy").contains("branch 'develop' not found"));
        assertTrue(r.itemErrors.containsKey("team_run/jenkins/backup"));

        assertEquals(
                RepositoryResult.Status.ABSENT,
                resolve(source(s -> {}), new FakeRepo().file("master", "README", "x")).status);
        assertEquals(
                RepositoryResult.Status.ERROR,
                resolve(source(s -> {}), new FakeRepo().file("main", "README", "x")).status);
        assertEquals(
                RepositoryResult.Status.INVALID,
                resolve(source(s -> {}), new FakeRepo().file("master", ".jenkins/config.yaml", "version: 1\nnope: 1\n"))
                        .status);
    }

    @Test
    void collisionsAreReportedBeforeMutation() throws Exception {
        String yaml = "version: 1\nfolders:\n  - path: a\n    pipelines:\n      - {name: x, scriptPath: Jenkinsfile}\n"
                + "      - {name: x, scriptPath: other/Jenkinsfile}\n      - {name: y, scriptPath: Jenkinsfile}\n";
        FakeRepo repo = new FakeRepo()
                .file("master", ".jenkins/config.yaml", yaml)
                .file("master", "Jenkinsfile", "")
                .file("master", "other/Jenkinsfile", "");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertEquals(List.of("a/y"), r.jobs.stream().map(DesiredJob::fullName).toList());
        assertTrue(r.itemErrors.get("a/x").startsWith("collision"));
    }

    /** A job path over the total limit is an error on that job; its folder, within the limit, is still valid. */
    @Test
    void jobPathLengthIsBounded() throws Exception {
        String folder = String.join("/", java.util.Collections.nCopies(250, "a")); // 499 characters
        String yaml = "version: 1\nfolders:\n  - path: " + folder + "\n    pipelines:\n"
                + "      - {name: abcdefghijklmnop, scriptPath: Jenkinsfile}\n      - {name: ok, scriptPath: Jenkinsfile}\n";
        FakeRepo repo =
                new FakeRepo().file("master", ".jenkins/config.yaml", yaml).file("master", "Jenkinsfile", "");
        RepositoryResult r = resolve(source(s -> s.setTrust(new TrustSettings(null, null, List.of("**")))), repo);
        assertEquals(
                List.of(folder + "/ok"),
                r.jobs.stream().map(DesiredJob::fullName).toList(),
                r.errors.toString());
        assertTrue(r.itemErrors.get(folder + "/abcdefghijklmnop").contains("longer than"), r.itemErrors.toString());
    }

    /** A discovered directory whose name is now refused still claims its path, so an existing job is kept. */
    @Test
    void refusedDiscoveredNameStillClaimsItsPath() throws Exception {
        String yaml = "version: 1\nfolders:\n  - path: team\n    discovery:\n"
                + "      - {pattern: 'p/*/Jenkinsfile', nameStrategy: parentDirectory}\n";
        FakeRepo repo = new FakeRepo()
                .file("master", ".jenkins/config.yaml", yaml)
                .file("master", "p/build./Jenkinsfile", "")
                .file("master", "p/ok/Jenkinsfile", "")
                .file("master", "p/*/Jenkinsfile", "")
                .file("master", "p/\u017fervice/Jenkinsfile", "") // long s: equals "service" ignoring case
                .file("master", "p/service/Jenkinsfile", "")
                .file("master", "p/" + "a".repeat(127) + "./Jenkinsfile", "")
                .file("master", "p/" + "b".repeat(128) + "./Jenkinsfile", "");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertEquals(
                List.of("team/ok", "team/service"),
                r.jobs.stream().map(DesiredJob::fullName).sorted().toList());
        assertTrue(r.itemErrors.containsKey("team/build."), r.itemErrors.toString());
        // exactly what the older rule accepted (128 characters at most) claims its path
        assertTrue(r.itemErrors.containsKey("team/" + "a".repeat(127) + "."), r.itemErrors.toString());
        assertFalse(r.itemErrors.containsKey("team/" + "b".repeat(128) + "."), r.itemErrors.toString());
        // a directory literally named "*" must not claim the whole folder ("team/*" means discovery failed)
        assertFalse(r.itemErrors.containsKey("team/*"), r.itemErrors.toString());
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("p/*/Jenkinsfile")), r.errors.toString());
    }

    /** When a job path is an ancestor of another, both are protected errors. */
    @Test
    void ancestorCollisionProtectsBothJobs() throws Exception {
        String yaml = "version: 1\nfolders:\n  - path: team/release\n    pipelines:\n"
                + "      - {name: deploy, scriptPath: Jenkinsfile}\n"
                + "  - path: team\n    pipelines:\n      - {name: Release, scriptPath: Jenkinsfile}\n";
        FakeRepo repo =
                new FakeRepo().file("master", ".jenkins/config.yaml", yaml).file("master", "Jenkinsfile", "");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertTrue(r.jobs.isEmpty(), r.jobs.toString());
        assertTrue(r.itemErrors.containsKey("team/release/deploy"), r.itemErrors.toString());
        assertTrue(r.itemErrors.containsKey("team/Release"), "case-insensitive match " + r.itemErrors);
    }

    /** Jobs sharing watch paths on one revision read the watched files once. */
    @Test
    void sharedWatchPathsAreReadOnce() throws Exception {
        String yaml = "version: 1\ndefaults:\n  watchPaths: ['shared/**']\nfolders:\n  - path: f\n    pipelines:\n"
                + "      - {name: a, scriptPath: Jenkinsfile}\n      - {name: b, scriptPath: Jenkinsfile}\n";
        FakeRepo repo = new FakeRepo()
                .file("master", ".jenkins/config.yaml", yaml)
                .file("master", "Jenkinsfile", "")
                .file("master", "shared/lib.groovy", "x");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertEquals(2, r.jobs.size(), r.errors.toString());
        assertEquals(1, repo.reads.get("shared/lib.groovy"));
        assertEquals(r.jobs.get(0).watchedFilesHash(), r.jobs.get(1).watchedFilesHash());
    }

    @Test
    void destinationsAreEnforced() throws Exception {
        EffectiveSource es = source(s -> s.setTrust(new TrustSettings(null, null, List.of("team_run/**"))));
        RepositoryResult r = resolve(es, example());
        assertFalse(jobs(r).containsKey("example/deploy"));
        assertTrue(r.itemErrors.get("example/deploy").contains("not allowed"));
        assertTrue(jobs(r).containsKey("team_run/jenkins/renovate"));
    }

    @Test
    void layeredPostSyncAndConfigHash() throws Exception {
        PostSyncSettings ps = new PostSyncSettings();
        ps.setEnabled(true);
        ps.setParameters(List.of(new PostSyncParameter("fromJcasc", "1")));
        RepositoryResult r = resolve(source(s -> s.setPostSync(ps)), example());
        DesiredJob renovate = jobs(r).get("team_run/jenkins/renovate");
        assertTrue(renovate.postSyncEnabled());
        assertEquals(Map.of("fromJcasc", "1", "updatePipelineOnly", true), renovate.postSyncParameters());
        DesiredJob deploy = jobs(r).get("example/deploy");
        assertEquals(Map.of("fromJcasc", "1"), deploy.postSyncParameters());
        // hash is stable across runs and sensitive to managed values only
        assertEquals(
                renovate.configHash(),
                jobs(resolve(source(s -> s.setPostSync(ps)), example()))
                        .get("team_run/jenkins/renovate")
                        .configHash());
        assertNotEquals(
                renovate.configHash(),
                jobs(resolve(source(s -> {}), example()))
                        .get("team_run/jenkins/renovate")
                        .configHash());
    }

    /** Groovy jobs, implicit or explicit, keep the configuration hash applied before YAML support. */
    @Test
    void groovyKeepsThePreYamlConfigHash() throws Exception {
        String pinned = "20fbf5e529bd9ab345d59c004f1cf468fe1466859d39e7260d7159b60a86bb31";
        for (String definition : List.of("", "        definition: groovy\n")) {
            FakeRepo repo = new FakeRepo()
                    .file(
                            "master",
                            ".jenkins/config.yaml",
                            "version: 1\nfolders:\n  - path: f\n    pipelines:\n      - name: p\n"
                                    + "        scriptPath: Jenkinsfile\n" + definition)
                    .file("master", "Jenkinsfile", "echo 'x'");
            assertEquals(pinned, jobs(resolve(source(s -> {}), repo)).get("f/p").configHash(), definition);
        }
    }

    @Test
    void unusedOverrideWarnsAndYamlFormattingDoesNotChangeHash() throws Exception {
        FakeRepo repo = example();
        RepositoryResult before = resolve(source(s -> {}), repo);
        repo.file(
                "master",
                ".jenkins/config.yaml",
                "\n\n# comment\n" + ex(".jenkins/config.yaml").replace("    discovery:", "    discovery:   "));
        RepositoryResult after = resolve(source(s -> {}), repo);
        assertEquals(
                jobs(before).get("team_run/jenkins/renovate").configHash(),
                jobs(after).get("team_run/jenkins/renovate").configHash());
        repo.branches.get("master").remove(".jenkins/pipelines/legacy/pipeline.Jenkinsfile");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertTrue(r.warnings.stream().anyMatch(w -> w.contains("overrides.legacy")), r.warnings.toString());
        assertNull(jobs(r).get("team_run/jenkins/legacy"));
    }

    /** A per-job read failure never keeps URL credentials in its error or plan action. */
    @Test
    void readFailureDropsUrlCredentials() throws Exception {
        FakeRepo repo = new FakeRepo() {
            @Override
            public io.jenkins.plugins.rjd.scm.Snapshot branch(String name)
                    throws io.jenkins.plugins.rjd.scm.ScmReadException {
                if (name.equals("develop")) {
                    throw new io.jenkins.plugins.rjd.scm.ScmReadException(
                            io.jenkins.plugins.rjd.scm.ScmReadException.Kind.IO,
                            "could not read https://bot:t0ken@gerrit.example.com/a/team/app");
                }
                return super.branch(name);
            }
        };
        FakeRepo ex = example();
        repo.branches.putAll(ex.branches);
        repo.revisions.putAll(ex.revisions);
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertFalse(r.itemErrors.isEmpty(), r.errors.toString());
        assertTrue(r.itemErrors.values().stream().allMatch(m -> !m.contains("t0ken")), r.itemErrors.toString());
        assertTrue(r.errors.stream().noneMatch(m -> m.contains("t0ken")), r.errors.toString());
    }

    /** A token in the checkout URL is never written into jobs; SSH usernames are fine. */
    @Test
    void checkoutUrlWithCredentialsCreatesNoJob() throws Exception {
        RepositoryResult r = new Resolver(
                        source(s -> {}), "team/app", "https://bot:t0ken@gerrit.example.com/a/team/app", example())
                .resolve();
        assertTrue(r.jobs.isEmpty(), r.jobs.toString());
        assertTrue(r.errors.stream().anyMatch(e -> e.contains("embeds credentials")), r.errors.toString());
        assertTrue(r.errors.stream().noneMatch(e -> e.contains("t0ken")), r.errors.toString());
        // As Jenkins stores it (trimmed), and an explicit SSH password
        for (String url : List.of(
                " https://bot:t0ken@gerrit.example.com/a/team/app", "ssh://bot:t0ken@gerrit.example.com/team/app")) {
            RepositoryResult bad = new Resolver(source(s -> {}), "team/app", url, example()).resolve();
            assertTrue(bad.jobs.isEmpty(), url);
        }
        RepositoryResult ssh = new Resolver(
                        source(s -> {}), "team/app", "ssh://jenkins@gerrit.example.com:29418/team/app", example())
                .resolve();
        assertEquals(RepositoryResult.Status.OK, ssh.status, ssh.errors.toString());
    }

    /** A folder's displayName is rendered; job-only variables are refused for folders. */
    @Test
    void folderDisplayNameIsRendered() throws Exception {
        FakeRepo repo = new FakeRepo();
        repo.file(
                "master",
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: team/tools\n    displayName: '${name} of ${repository}'\n");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertEquals(
                "tools of team/app",
                r.folders.stream()
                        .filter(f -> f.path().equals("team/tools"))
                        .findFirst()
                        .orElseThrow()
                        .displayName(),
                r.folders + " " + r.errors);
        String bad = ManifestTest.errors("version: 1\nfolders:\n  - path: f\n    displayName: '${branch}'\n");
        assertTrue(bad.contains("unknown template variable ${branch}"), bad);
    }

    /** Labels are stored as Jenkins keeps them (trimmed), so they never look edited. */
    @Test
    void displayNamesAreTrimmedLikeJenkins() throws Exception {
        FakeRepo repo = new FakeRepo();
        repo.file(
                "master",
                ".jenkins/config.yaml",
                "version: 1\nfolders:\n  - path: f\n    displayName: ' Team '\n"
                        + "    pipelines:\n      - {name: p, scriptPath: Jenkinsfile, displayName: ' Deploy '}\n");
        repo.file("master", "Jenkinsfile", "echo 'x'");
        RepositoryResult r = resolve(source(s -> {}), repo);
        assertEquals("Deploy", jobs(r).get("f/p").displayName(), r.errors.toString());
        assertEquals("Team", r.folders.get(0).displayName());
    }

    /** A checkout URL the Git plugin would still expand is refused; ${repository} alone is fine. */
    @Test
    void checkoutUrlWithAVariableIsRefused() throws Exception {
        RepositoryResult bad =
                new Resolver(source(s -> {}), "team/app", "ssh://git@host/$TEAM/team/app", example()).resolve();
        assertTrue(bad.jobs.isEmpty());
        assertTrue(bad.errors.stream().anyMatch(e -> e.contains("still contains a variable")), bad.errors.toString());
        DiscoverySource t = new DiscoverySource("t", "git");
        t.setRemotes(List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://git.example.com/app")));
        t.setCheckoutUrlTemplate("ssh://git@host/$TEAM/${repository}");
        assertTrue(
                io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.validateSources(List.of(t)).stream()
                        .anyMatch(e -> e.contains("only ${repository} may be substituted")));
        // Without a template the remote is the checkout URL, checked when saved
        DiscoverySource plain = new DiscoverySource("plain", "git");
        plain.setRemotes(
                List.of(new io.jenkins.plugins.rjd.config.GitRemote("app", "https://git.example/$TEAM/app.git")));
        assertTrue(
                io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.validateSources(List.of(plain))
                        .stream()
                        .anyMatch(e -> e.contains("remotes[app]: a '$' in the URL")));
        for (String ok : List.of("ssh://git@host/${repository}", "ssh://git@host/^${repository}")) {
            t.setCheckoutUrlTemplate(ok);
            assertTrue(
                    io.jenkins.plugins.rjd.config.RepositoryJobDiscoveryConfiguration.validateSources(List.of(t))
                            .stream()
                            .noneMatch(e -> e.contains("checkoutUrlTemplate")),
                    ok);
        }
    }
}
