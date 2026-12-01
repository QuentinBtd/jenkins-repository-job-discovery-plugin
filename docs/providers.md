# Providers

| Type | Plugin (optional) | Status | Enumeration | Targeted (`EXPLICIT`) | Lightweight reads | Archived / fork / hidden filters |
| --- | --- | --- | --- | --- | --- | --- |
| `gerrit` | `gerrit-code-review` | **Supported** (first end-to-end provider) | `GerritSCMNavigator`, paginated REST | sources built per project, no listing | git plugin `SCMFileSystem` (controller-side cache fetch) | not exposed → reported unsupported |
| `git` | `git` (required) | **Supported** | administrator-declared `remotes` (authoritative) | yes | git plugin `SCMFileSystem` | n/a |
| `github` | `github-branch-source` | Planned | `GitHubSCMNavigator` via the same adapter | navigator includes | yes | archived/fork |
| `gitlab` | `gitlab-branch-source` | Planned | `GitLabSCMNavigator` | navigator includes | yes | archived/fork |
| `bitbucket` | `cloudbees-bitbucket-branch-source` | Planned | `BitbucketSCMNavigator` | navigator includes | yes | fork |
| `gitea` | `gitea` | Planned | `GiteaSCMNavigator` | navigator includes | yes | archived/fork |

A source with a planned or missing provider is reported on the status page and in the log at configuration time
("requires the X plugin" / "not supported in this release"); it never breaks JCasC loading.

## Adapter contract

`ProviderAdapter` (extension point; optional-plugin adapters use `@Extension(optional = true)`):

- `enumerate(source, matcher, listener)` → selected `SCMSource`s plus `complete`. Generic navigator providers use
  `NavigatorEnumerator` (`SCMNavigator.visitSources` + `SCMSourceObserver`, advertising exact targets through
  `getIncludes()`). Upstream pagination and rate limiting are reused. Any exception makes the result incomplete:
  absence is then never inferred.
- `head(branch)` → `SCMHead` for `SCMSource.fetch(head)` (explicit `refs/heads/` semantics).
- `checkoutRemote(...)` → administrator-bound checkout URL.
- `validate(source)` → configuration-time capability errors.

Reads use `SCMFileSystem.of(source, head, revision)`. There is **no checkout fallback** in v1: a provider without
lightweight file system support yields an explicit `UNSUPPORTED` error for the repository (items protected).

Generated jobs always use a Git SCM (`GitSCM`, one remote, `refs/heads/<branch>`) built from the
administrator-bound checkout remote and `checkoutCredentialsId`. `SCMSource.build()` is not used for jobs because
it would bind discovery credentials (e.g. Gerrit HTTP vs SSH checkout).

## Gerrit notes (verified against gerrit-code-review 0.7.0)

- Navigator constructor `GerritSCMNavigator(serverUrl, insecureHttps, credentialsId, traits)`; it pages through
  projects and does **not** honour `SCMSourceObserver.getIncludes()`, hence the direct per-project sources for
  `EXPLICIT`.
- `url` is the Gerrit web base URL, e.g. `https://gerrit.example.com` (a trailing `/a/` is accepted and ignored).
- With discovery credentials, `url` must be `https://` (literal loopback addresses such as `127.0.0.1` or `[::1]` excepted): the password is never
  sent in clear. The credential must also be usable for that host (its credentials domain), otherwise the scan
  fails before listing anything instead of silently listing only anonymous projects.
- Discovery credentials must be **Username with password** holding the Gerrit **HTTP password**
  (Gerrit: *Settings → HTTP Credentials*), in the global scope. SSH keys are rejected for discovery; use them as
  checkout credentials with `checkoutUrlTemplate: ssh://user@host:29418/^${repository}`.
- Gerrit only authenticates Git over HTTP under `/a/`. The plugin therefore reads manifests from
  `<url>/a/<project>` (and `<url>/<project>` without credentials). The upstream navigator builds anonymous
  URLs, so its sources are rebuilt this way.
- A 404 for a targeted project is indistinguishable from missing permission: reported as an error, never as
  deletion.

## Real provider smoke tests

Regular CI is network-free (local Git fixtures). Before a release, run a manual smoke test against a real Gerrit:
configure the `internal-gerrit` example with real credential IDs, **Preview filter**, **Dry run**, then scan a
single repository and check the generated job's first build.
