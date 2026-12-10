# Global configuration (JCasC)

Everything lives under `unclassified.repositoryJobDiscovery`, and can be edited either as code or in
**Manage Jenkins → System → Repository Job Discovery**. Both bind the same model: in the form a blank field
or "(inherit)" means "not set here", and list fields take one value per line. Inheritable lists (`events`,
`trustedBranches`, `destinations`) have an **Override** checkbox: unchecked inherits, checked with no lines
means "none" (deny all). Saving the form unchanged keeps the JCasC export identical (`ConfigFormTest`), and a
rejected submission leaves the running and saved configuration untouched. Full example:
[examples/jcasc/jenkins.yaml](../examples/jcasc/jenkins.yaml) (applied and round-tripped by `OperationsTest`).

Only credential **IDs** are stored or exported. Secrets are resolved by the Credentials plugin when used.

## Layout

```yaml
unclassified:
  repositoryJobDiscovery:
    enabled: true
    maxConcurrentPostSyncBuilds: 10 # post-sync builds running at once, all jobs; others wait in the queue (≥1).
                                    # A request merged with another trigger (a build step...) is not held.
                                    # Nor are operator requests (retries apart) queued before upgrading.
    defaults: { ...layer... }       # global defaults
    sources:
      - name: internal-gerrit       # unique, stable: [A-Za-z0-9._-]{1,64}; part of job ownership identity
        type: gerrit                # gerrit | git | github | gitlab | bitbucket | gitea
        enabled: true
        url: https://gerrit.example.com
        organization: ...           # provider scope (GitHub, Gitea, Bitbucket)
        group: ...                  # provider scope (GitLab): the group's full path
        credentialsId: gerrit-http  # discovery: API listing and lightweight reads
        checkoutCredentialsId: gerrit-ssh   # bound into generated jobs (defaults to credentialsId)
        checkoutUrlTemplate: "ssh://jenkins@gerrit.example.com:29418/^${repository}"
        remotes: [{repository: tools/ci, remote: https://git.example.com/tools/ci.git}]   # type git only
        repositories: { mode, includes, excludes, includeArchived, includeForks, includeHidden }
        ...layer...                 # any default below may be overridden per source
```

A *layer* (in `defaults` or a source) contains, all optional, overridden field by field:

| Field | Default | Meaning |
| --- | --- | --- |
| `configPath` | `.jenkins/config.yaml` | Manifest path in the repository |
| `configBranch` | *(required somewhere)* | Branch holding the manifest. If neither the source nor `defaults` sets it, every repository of the source reports an error; there is no implicit default-branch guess in v1. |
| `lightweight` | `true` | Lightweight checkout preference of generated jobs (lowest layer; repositories may override) |
| `scan.cron` | `H/15 * * * *` | Jenkins cron, hashed by source name |
| `scan.parallelism` | `5` | Repositories read concurrently (1–64) |
| `scan.timeoutSeconds` | `60` | Per-repository read timeout; a timeout protects that repository's items |
| `scan.maxFiles` | `2000` | Bound on entries visited by a glob traversal |
| `reconciliation.adoptionPolicy` | `NEVER` | `NEVER`, `MATCH_SCM`, `EXPLICIT` (+ `reconciliation.adoptions: [{item, repository}]`) |
| `reconciliation.driftPolicy` | `RECONCILE` | `IGNORE`, `REPORT`, `RECONCILE` for plugin-owned fields |
| `reconciliation.orphanedJobAction` | `DISABLE` | `KEEP`, `DISABLE`, `DELETE` |
| `reconciliation.orphanedFolderAction` | `KEEP` | Only `KEEP` in v1 |
| `postSync.*` | disabled | `enabled`, `events`, `parameters`, `quietPeriod`, `retry.{maxAttempts,delay}` |
| `trust.allowAutomaticBuilds` | `false` | Post-sync builds may be scheduled at all |
| `trust.trustedBranches` | `[]` | Ant globs; config **and** execution branch must match for automatic builds |
| `trust.destinations` | `["**"]` | Ant globs over full item paths the source may create/manage. Restrict this in production. |

## Repository selection

Identifiers are provider-qualified, normalized paths such as `group/subgroup/project` (no leading/trailing `/`).
Gerrit, Git and GitLab are case-sensitive; GitHub, Gitea and Bitbucket are case-insensitive. **Exclusions always win.**

| Mode | `includes` | `excludes` |
| --- | --- | --- |
| `ALL` | must be empty | Ant globs |
| `EXPLICIT` | exact identifiers (required); targeted lookups, no listing of the whole scope (except GitLab without a token and with `includeArchived: false`, see [providers](providers.md#gitlab-notes-verified-against-gitlab-branch-source-750v73c84b_04428f)); a name not found is reported | exact identifiers |
| `ANT` | Ant globs (required): `*`/`?` within a segment, `**` across segments | Ant globs |
| `REGEX` | Java regexes (required), whole-identifier match | Java regexes |

Malformed patterns, missing `includes`, duplicate source names and bad cron are rejected when the configuration is
applied (JCasC fails loudly). Provider filters such as `includeArchived` are reported as unsupported for providers
that do not expose the information. A final local filter is always applied after any provider-side filtering.
**Preview filter** on the status page shows the current selection.

## Trust model

Repository content can request things (post-sync, branches, destinations) but never grant them:

- Destinations: every folder and job path must match `trust.destinations`; otherwise that definition is an error.
- Credentials and remotes: only the source's `credentialsId`, `checkoutCredentialsId` and `checkoutUrlTemplate`
  / provider remote are ever used. A manifest cannot name credentials or remotes.
- Automatic builds: require `trust.allowAutomaticBuilds: true` **and** every branch that shaped the job (the
  configuration branch, the discovery branch holding adjacent config files, and the execution branch) matching
  `trust.trustedBranches`, after all layers are merged. Otherwise the plan shows `POST_SYNC_SUPPRESSED`. The
  same checks, plus the job's destination and live checkout, are repeated when a queued build is dispatched.
- Adoption and deletion are administrator policy only (`adoptionPolicy`, `orphanedJobAction: DELETE`).
- Gerrit: only branch heads are read; unmerged patch sets are never discovered or executed.
- Pipeline script security, credential scoping and normal authorization stay in force for the generated jobs.

## Differences from the proposed v1 contract

| Contract | Implemented | Reason |
| --- | --- | --- |
| `postSync.parameters: {k: v}` in JCasC | list of `{name, value}`; value is a string converted to the job's parameter type | JCasC cannot bind free-form maps. Repository YAML keeps the map form. |
| `${repository}` in JCasC strings | prefer `^${repository}` in JCasC files; plain `${repository}` in the form | JCasC interpolates `${...}` itself (an unknown variable is left as is, with a warning). The plugin treats `^${repository}` and `${repository}` the same, so either works everywhere. |
| `type` + flat provider fields | as proposed (flat `type` string, not a polymorphic describable) | keeps optional providers from changing the JCasC schema; unknown or missing providers become a status error instead of a JCasC failure |
| `trust` block | new | explicit administrator trust decisions (allowAutomaticBuilds, trustedBranches, destinations) |
| `checkoutUrlTemplate`, `remotes`, `scan.maxFiles` | new | separate checkout remote (e.g. Gerrit SSH), generic Git declarations, traversal bound |
