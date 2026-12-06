# Providers

| Type | Plugin (optional) | Status | Enumeration | Targeted (`EXPLICIT`) | Lightweight reads | Archived / fork / hidden filters |
| --- | --- | --- | --- | --- | --- | --- |
| `gerrit` | `gerrit-code-review` | **Supported** (first end-to-end provider) | `GerritSCMNavigator`, paginated REST | sources built per project, no listing | git plugin `SCMFileSystem` (controller-side cache fetch) | not exposed → reported unsupported |
| `git` | `git` (required) | **Supported** | administrator-declared `remotes` (authoritative) | yes | git plugin `SCMFileSystem` | n/a |
| `github` | `github-branch-source` | **Supported** | REST API over `organization` (org or user) | one lookup per target | git plugin `SCMFileSystem` over the clone URL | `includeArchived`, `includeForks` |
| `gitlab` | `gitlab-branch-source` | **Supported** | REST API over `group` and its subgroups | one lookup per target (anonymous with `includeArchived: false`: the group listing) | git plugin `SCMFileSystem` over the clone URL | `includeArchived` |
| `bitbucket` | `cloudbees-bitbucket-branch-source` | **Supported** (Data Center; Cloud: public repositories only) | REST API over `organization` | one lookup per target (Cloud, several targets: one request per 50, by slug) | git plugin `SCMFileSystem` over the clone URL | not exposed → reported unsupported |
| `gitea` | `gitea` | **Supported** | REST API over `organization`, on `url` only | one lookup per target | git plugin `SCMFileSystem` over the clone URL | `includeArchived`, `includeForks` |

A source whose provider plugin is missing is reported on the status page and in the log at configuration time
("requires the X plugin"); it never breaks JCasC loading.

`EXPLICIT` names must be under the source's owner or group (others are refused at configuration time). An
`EXPLICIT` name that a complete listing did not return (missing, or unreadable with the discovery credentials)
is reported by the preview and the scan, without changing how the other repositories are handled. Identifiers of
hosted providers start with the source's owner or group: once that changes, the previous one's jobs follow
`orphanedJobAction` and its approved automatic builds are refused.

## Adapter contract

`ProviderAdapter` (extension point; optional-plugin adapters use `@Extension(optional = true)`):

- `enumerate(source, matcher, listener)` → selected `SCMSource`s plus `complete`. Gerrit uses
  `NavigatorEnumerator` (`SCMNavigator.visitSources` + `SCMSourceObserver`, advertising exact targets through
  `getIncludes()`); hosted providers call their REST API directly (their plugins' navigators need an owner item). Any exception makes the result incomplete:
  absence is then never inferred.
- `head(branch)` → `SCMHead` for `SCMSource.fetch(head)` (explicit `refs/heads/` semantics).
- `checkoutRemote(...)` → administrator-bound checkout URL.
- `validate(source)` → configuration-time capability errors.

Reads use `SCMFileSystem.of(source, head, revision)`. Hosted providers (GitHub, GitLab, Bitbucket, Gitea) only
use their API to list repositories (through a small REST client that only calls the
configured server, never follows redirects or next-page URLs, and bounds each response in time and size; it uses
Jenkins' proxy and no-proxy hosts, but not proxy credentials); manifests are read with the git plugin over the clone URL and the discovery
credentials, because their file systems can mistake a failed request for a missing file, follow symbolic links or
read the branch instead of the resolved commit. Their navigators are not used either: they need an owner item. There is **no checkout fallback** in v1: a provider without
lightweight file system support yields an explicit `UNSUPPORTED` error for the repository (items protected).

Generated jobs always use a Git SCM (`GitSCM`, one remote, `refs/heads/<branch>`) built from the
administrator-bound checkout remote and `checkoutCredentialsId`. `SCMSource.build()` is not used for jobs because
it would bind discovery credentials (e.g. Gerrit HTTP vs SSH checkout).

## Gerrit notes (verified against gerrit-code-review 0.7.0)

- Navigator constructor `GerritSCMNavigator(serverUrl, insecureHttps, credentialsId, traits)`; it pages through
  projects and does **not** honour `SCMSourceObserver.getIncludes()`, hence the direct per-project sources for
  `EXPLICIT`.
- `url` is the Gerrit web base URL, e.g. `https://gerrit.example.com` (a trailing `/a/` is accepted and ignored).
- With discovery credentials, `url` must be `https://`: manifests are read with Git at that URL, and Git never
  sends a password over plain HTTP (Test connection alone accepts a literal loopback address such as `127.0.0.1`). The credential must also be usable for that host (its credentials domain), otherwise the scan
  fails before listing anything instead of silently listing only anonymous projects.
- Discovery credentials must be **Username with password** holding the Gerrit **HTTP password**
  (Gerrit: *Settings → HTTP Credentials*), in the global scope. SSH keys are rejected for discovery; use them as
  checkout credentials with `checkoutUrlTemplate: ssh://user@host:29418/^${repository}`.
- Gerrit only authenticates Git over HTTP under `/a/`. The plugin therefore reads manifests from
  `<url>/a/<project>` (and `<url>/<project>` without credentials). The upstream navigator builds anonymous
  URLs, so its sources are rebuilt this way.
- A 404 for a targeted project is indistinguishable from missing permission: reported as an error, never as
  deletion.

## GitHub notes (verified against github-branch-source 1988.v87ea_66346560)

- `organization` (an organization or a user) is required; repository identifiers are `organization/name`,
  case-insensitive.
- `url` is the **API** URL: empty for github.com, `https://ghe.example.com/api/v3` for GitHub Enterprise.
- Discovery credentials: **Username with password** holding a personal access token, or a GitHub App credential
  whose repository access strategy specifies the owner (`organization`): manifest reads look it up again by ID,
  without the organization to infer it from. Reads clone over HTTPS with the same credentials.
- `EXPLICIT` looks each name up directly; a repository transferred to another owner is no longer part of the
  source.
- Known limitation: the REST calls never follow redirects, but Git reads and checkouts are the git plugin's, which
  follows GitHub's redirect from a transferred repository's old URL. A rescan does not stop existing jobs: the
  transferred name is reported as not returned (a lost access looks the same), and its jobs are kept. When a
  repository leaves the organization, disable its jobs, then exclude its old identifier so that the next scan
  applies `orphanedJobAction`.
- `organization` may be a user: a token lists that user's own private repositories only when it belongs to that
  user; for another user, their public repositories and those shared with the token's user are listed. An App
  lists the repositories of its installation.
- `includeArchived: false` / `includeForks: false` exclude archived / forked repositories (default: included).
  Their existing jobs then follow `orphanedJobAction`: the repository is known to exist, so this is not a lost
  access.
- Default checkout remote: `https://<host>/<organization>/<name>.git`; use `checkoutUrlTemplate`
  (e.g. `git@github.com:${repository}.git`) for SSH.
- The listing only shows what the discovery account can read, so a repository missing from it is never treated
  as deleted.
- Credentials must reach an `https://` API URL (a literal loopback address is accepted for API calls only:
  manifest reads with credentials always need `https://`, Git honoring proxies of its own).

## GitLab notes (verified against gitlab-branch-source 750.v73c84b_04428f)

- The server must be configured in the GitLab plugin (*Manage Jenkins → System → GitLab*); the source's `url`
  selects it by server URL (empty: `https://gitlab.com`).
- `group` is required; its subgroups are included, and `EXPLICIT` looks each project up directly, except
  anonymously with `includeArchived: false`: GitLab's anonymous project details omit the archived flag, so the
  whole group is listed instead (set a discovery token for direct lookups). Repository
  identifiers are full project paths (`group/subgroup/project`), case-sensitive.
- Manifests are read from GitLab's own HTTP clone URL (`http_url_to_repo`), which honors a custom clone root
  such as `/git/`, but only on the configured server; when it differs from `<url>/<project>.git`, set
  `checkoutUrlTemplate` so that jobs check out from it too.
- Projects are listed through the GitLab REST API (`/api/v4`) on `url` only, never following a redirect (the
  token header would follow it to another host); each response is bounded in time, body included, and capped at
  8 MiB. Git reads and checkouts are the git plugin's: after a group or project rename, GitLab redirects the old
  Git remotes, and existing jobs keep fetching from the new path (a failed listing of the old group keeps them).
  Disable the affected jobs before a namespace move, and check the source and checkout URLs before enabling them
  again.
- `group` is the group's **full path** (e.g. `acme/platform`), not its ID (refused); it is the only scope: projects merely
  shared with the group are left out.
- Discovery credentials: a **GitLab Personal Access Token** or **GitLab Group Access Token** credential
  (`read_api`, `read_repository`) from the global store, used for the listing and, over HTTPS, for manifest reads; it must reach an `https://` URL (a literal
  loopback address is accepted for API calls only). The GitLab server's own credentials are never used: without `credentialsId` the source is
  anonymous, and generated jobs get `checkoutCredentialsId` (or `credentialsId`) as for any provider.
- `includeArchived: false` excludes archived projects (default: included); their existing jobs then follow
  `orphanedJobAction`. Forks cannot be filtered.
- A repository outside the current `group` is no longer declared: pending automatic builds from a previous group
  are refused.
- Default checkout remote: `<url>/<repository>.git`; use `checkoutUrlTemplate` for SSH.

## Bitbucket notes (verified against cloudbees-bitbucket-branch-source 937.3.11)

- `organization` is the Cloud **workspace** or the Data Center **project key**; repository identifiers are
  `organization/slug`, case-insensitive. An unknown or unreadable project fails the listing, and a repository
  moved to another owner is no longer part of the source. Data Center leaves archived repositories out, in
  listings and lookups alike.
- `url` selects an endpoint configured in the Bitbucket plugin (*Manage Jenkins → System → Bitbucket Endpoints*);
  empty means Bitbucket Cloud, which is configured by default.
- Discovery credentials (Data Center): **Username with password** holding an HTTP access token or password; reads
  clone over HTTPS with them, so other credential kinds are refused. They are sent with Basic authentication:
  use the account's username with its password or a personal access token. Project and repository tokens work
  only on releases that accept them over Basic authentication (username `x-token-auth`); where they are
  Bearer-only, use a personal token. Data Center 8.0 or later is required: discovery needs the repositories'
  `archived` field.
- **Bitbucket Cloud private workspaces are not supported in this release**: Cloud app passwords are retired, and
  Cloud user API tokens (email login) are refused because Git expects another login name for them, which the
  reads cannot use yet. Public Cloud repositories are discovered anonymously: a Cloud source with discovery
  credentials is refused before they are looked up. Data Center is supported.
- Default checkout remote: `https://bitbucket.org/<workspace>/<slug>.git` (Cloud) or
  `<url>/scm/<project>/<slug>.git` (Data Center); use `checkoutUrlTemplate` for SSH.
- Credentials must reach an `https://` URL (a literal loopback address is accepted for the REST listing only);
  manifests are read with Git over the default checkout remote, with the same credentials, which always needs
  `https://`.

## Gitea notes (verified against gitea 286.v0740a_413c1eb_)

- `url` (required) must be a server configured in the Gitea plugin (*Manage Jenkins → System → Gitea Servers*).
- `organization` (an organization or a user) is required; repository identifiers are `organization/name`,
  case-insensitive. `EXPLICIT` looks each repository up directly.
- Discovery credentials: **Username with password** (password or access token); empty lists anonymously. A
  login the server rejects fails the listing, never falls back to an anonymous one. For an account with two-factor
  authentication, put a personal access token in the password field: no one-time code is sent.
- Repositories are listed through the Gitea REST API (`/api/v1/orgs|users/<organization>/repos`) on `url` only:
  pages are numbered locally while the server announces a next one (an empty page may precede more), because the
  plugin's client follows the server's next-page links, with the credentials, to any host. Redirects are never
  followed; each response is bounded in time, body included, and capped at 8 MiB. Git reads and checkouts are the
  git plugin's, which follows Gitea's redirect from a transferred repository's old URL: a rescan does not stop
  existing jobs (the old name is reported as not returned, and its jobs are kept). When a repository leaves the
  organization, disable its jobs, then exclude its old identifier so that the next scan applies
  `orphanedJobAction`.
- Manifests are read with the git plugin over `<url>/<organization>/<repository>.git` with the same credentials;
  with discovery credentials, that needs `https://` (a literal loopback address is accepted for the REST listing
  only).
- Token scopes: `read:repository`, plus `read:user` to list a user's repositories (`read:organization` for an
  organization's); a token without `read:user` can still look up `EXPLICIT` names.
- If the server requires sign-in to explore (Gitea 1.24 checks its sign-in settings on user routes), listing a
  user's repositories, public ones included, answers HTTP 401: set discovery credentials for a personal account, or
  select its public repositories with `EXPLICIT`. A server that allows anonymous browsing lists them without.
- `includeArchived: false` / `includeForks: false` exclude archived / forked repositories (default: included);
  their existing jobs then follow `orphanedJobAction`.

## Real provider smoke tests

Regular CI is network-free (local Git fixtures). Before a release, run a manual smoke test against a real Gerrit:
configure the `internal-gerrit` example with real credential IDs, **Preview filter**, **Dry run**, then scan a
single repository and check the generated job's first build.
