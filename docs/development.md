# Development

Toolchain via [mise](https://mise.jdx.dev): Java 25 (Temurin), Maven 3.9, prek. `mise install`.

```bash
mvn -B -ntp clean verify     # compile, spotless/spotbugs, tests, target/repository-job-discovery.hpi
mvn hpi:run                  # local Jenkins
prek install && prek run --all-files   # fast checks: YAML/JSON, schemas on examples, workflows, spotless
```

The same `mvn -B -ntp clean verify` runs in GitHub Actions (`.github/workflows/ci.yml`); the repository-root
`Jenkinsfile` calls `buildPlugin()` for ci.jenkins.io (Linux, JDK 25 and 21). Version calculation does not depend on CI variables; fetch full
history for release-style versions.

Baselines: Jenkins `2.555.3` (`jenkins.baseline=2.555`, BOM `bom-2.555.x`), plugin parent `6.2250.*`, Java 21.
Optional provider plugins are `<optional>true</optional>` dependencies and are present in tests.

Tests (JUnit 5, Jenkins Test Harness, local Git fixtures, no network):

| Class | Covers |
| --- | --- |
| `MatchingTest` | Ant globs, all selection modes, exclusion precedence, normalization, path/name validation |
| `ManifestTest` | strict YAML, duplicates, unsafe YAML, null/merge semantics, canonical hashing, examples |
| `ResolverTest` | precedence, branch fallback, execution-branch-only Jenkinsfile, sidecars, templates, collisions, destinations |
| `SchemaAlignmentTest` | JSON Schemas ↔ runtime validator |
| `DiscoveryIntegrationTest` | dry run, native folders/jobs, lightweight runs, Unicode names, post-sync bootstrap and takeover, events, orphans, fail-safe, adoption, drift, conflicts |
| `OperationsTest` | JCasC round-trip, absent providers, disabled plugin, symlinks, permissions/POST/CSRF, retries, interruption recovery, overlapping scans, parameter conversion, Hidden Parameter migration, secret redaction |

Renovate (`.renovaterc.jsonc`) updates Maven, GitHub Actions, mise and pre-commit hooks; the Jenkins baseline/BOM line
is bumped deliberately. It runs every Monday from `.github/workflows/renovate.yml` and needs a `RENOVATE_TOKEN` repository
secret: a fine-grained token for this repository with read/write on Commit statuses, Contents, Issues, Pull
requests and Workflows, and read on Dependabot alerts (plus the organization's Members when an organization owns it).
