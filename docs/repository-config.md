# Repository configuration (version 1)

Schema: [schemas/repository-config-v1.schema.json](../schemas/repository-config-v1.schema.json) and
[schemas/local-config-v1.schema.json](../schemas/local-config-v1.schema.json). Add
`# yaml-language-server: $schema=<url>` for IDE completion, or validate in pre-commit with `check-jsonschema`
(see `.pre-commit-config.yaml`). The runtime validator and the schemas are kept aligned by `SchemaAlignmentTest`.

Example: [examples/repository](../examples/repository).

## Validation

Strict, with path-specific errors (e.g. `folders[2].discovery[0].overrides.backup.branch: ...`):
unknown fields, unsupported `version`, duplicate YAML keys, wrong types, unsafe paths, invalid item names and
unknown template variables are errors. YAML is loaded with a safe constructor (plain data only), with limits on
size (256 KiB), aliases and nesting. Timestamps must be quoted.

An invalid manifest changes nothing in Jenkins: existing jobs of the repository are kept as they are.

## Structure

- `folders[].path`: item path (`[A-Za-z0-9][A-Za-z0-9._-]*` per segment, not ending with `.`); `displayName` (Unicode/emoji ok),
  `description`. Missing parents are created as plain managed folders.
- `folders[].pipelines[]`: explicit jobs: `name` (technical item name), `scriptPath`, optional stable `id`.
- `folders[].discovery[]`: glob rules: `pattern` (Ant, repository-relative), `discoveryBranch`,
  `nameStrategy: parentDirectory` (job name = directory containing the matched file), `configFile` (adjacent
  file, relative to the matched file's directory; missing is fine), `overrides.<name>`.
- Job properties allowed in `defaults`, pipelines, rules, adjacent files and overrides: `displayName`,
  `description` (neither in `defaults`), `branch`, `lightweight`, `definition`, `disabled`, `watchPaths`, `postSync`.

## Pipeline definition

`definition` selects how Jenkins reads the file at `scriptPath`:

- `groovy` (default): "Pipeline script from SCM", a Groovy Jenkinsfile.
- `yaml`: "Pipeline as YAML from SCM", provided by the optional
  [pipeline-as-yaml](https://plugins.jenkins.io/pipeline-as-yaml/) plugin. Without that plugin, a job asking
  for `yaml` is an error for that job only (nothing is deleted). If pipeline-as-yaml is installed, it must be
  version 319.v1feb_fc679410 or later: update it before upgrading this plugin, or Jenkins will not load this plugin.
  Uninstalling it while YAML jobs exist keeps those jobs and their history, but Jenkins can no longer read their
  definition, and any save of such a job (an edit, a build request, a post-sync attempt) drops it from disk.
  Reinstall it before touching them; a `RECONCILE` scan then rewrites the declared definition.

It follows the normal precedence, so a repository can switch every job with `defaults.definition: yaml` and keep
one on Groovy with `definition: groovy`:

```yaml
version: 1
defaults:
  definition: yaml
folders:
  - path: team
    pipelines:
      - name: build
        scriptPath: pipeline.yaml
      - name: legacy
        scriptPath: Jenkinsfile
        definition: groovy
```

Changing it rewrites the job's definition on the next scan; the definition type is checked like the script path
before an automatic post-sync build.

Jenkins provides `scm` only to Groovy definitions: `checkout scm` fails in a YAML job ("only available when using
Multibranch Pipeline or Pipeline script from SCM"). A YAML stage that needs the repository's files checks it out
explicitly:

```yaml
pipeline:
  agent:
    any:
  stages:
    - stage: "Build"
      steps:
        - "git url: 'https://git.example.com/team/app.git', branch: 'main', credentialsId: 'git-creds'"
        - "sh 'make'"
```

This checkout uses its own URL, credentials and branch: it does not inherit the job's checkout, nor pin the commit
that supplied the YAML file.

The Git plugin's `notifyCommit` finds a job by the repositories its last successful build (or last completed one, if none
succeeded) checked out, and a YAML
definition names none itself. A YAML job relying on it needs every build to check the repository out
(`lightweight: false`, or an unconditional `git` step), its first build started another way (discovery's
post-sync builds, for example), and the **Poll SCM** trigger with *Ignore post-commit hooks* off (an empty
schedule is enough), as any job notified by the Git plugin.

Replay offers the Groovy that pipeline-as-yaml generated from the YAML file, which the YAML definition cannot run
again: use **Build Now** or **Post-sync build** to rerun a YAML job from the repository.

## Precedence

Low to high: plugin defaults → JCasC `defaults` → source → repository `defaults` → (explicit pipeline) or
(discovery rule → adjacent config file → named override).

- Fields apply individually; an explicit `false` is kept.
- Nested maps (`postSync`, `postSync.parameters`, `postSync.retry`) merge by key; lists (`events`, `watchPaths`)
  replace.
- `null` (or `~`) means "not set here, inherit". An empty list replaces with empty. An empty `displayName` means
  "use the technical name".
- Removing an override restores the next inherited value on the next scan.
- An override matching no discovered job is reported as a warning.

## Branches

- `configBranch` (JCasC): branch containing the manifest.
- `discoveryBranch` (rule): branch used for glob traversal and adjacent files; defaults to `configBranch`.
- `branch` (execution): explicit value via normal precedence (including `defaults.branch`); otherwise
  `discoveryBranch` for discovered jobs, `configBranch` for explicit pipelines.

Branch names are short names (slashes allowed) and are used as explicit refs (`refs/heads/<branch>`) in the
generated Git SCM. The Jenkinsfile is validated and hashed **on the execution branch**; e.g. an explicit
Jenkinsfile may exist only on `develop` while the manifest is on `master`. A missing file or branch is an error
for that definition only and never causes deletion. Each branch is resolved once per scan and all reads use
that revision.

## Templates

A job's `displayName` may use `${name}`, `${repository}`, `${parentDirectory}`, `${fileName}`, `${branch}`;
a folder's may use `${name}` (its last path segment) and `${repository}`. Literal substitution only; any other
`${...}` is a validation error.

## Collisions

Detected before any mutation: duplicate job paths (explicit/rules overlap), duplicate stable IDs, a job path also
used as a folder, folder declared twice. All contenders become errors. Across repositories, an existing owner
keeps its item and the others get `CONFLICT`; nobody takes over or alternates.

## Post-sync

```yaml
postSync:
  enabled: true
  events: [created, jenkinsfileChanged, configurationChanged, watchedFilesChanged]   # default list
  parameters: {updatePipelineOnly: true}
  quietPeriod: 0
  retry: {maxAttempts: 1, delay: 60}
```

| Event | Fires when |
| --- | --- |
| `created` | a new job was provisioned |
| `jenkinsfileChanged` | the execution-branch Jenkinsfile content hash changed |
| `configurationChanged` | the effective managed configuration hash changed (formatting-insensitive) |
| `watchedFilesChanged` | content fingerprint over files matching `watchPaths` (execution branch) changed |
| `repositoryChanged` | execution-branch revision changed (explicit opt-in, broad) |
| `manual` | an operator pressed *Post-sync build* |

One apply produces at most one build per synchronization intent (fingerprint of path, configuration, Jenkinsfile,
watched files and — only with `repositoryChanged` — revision). Repeated scans and restarts do not duplicate.
Disabled jobs, failed applies and untrusted branches never trigger automatic builds.

Parameter conversion (to the job's installed definitions): booleans to boolean parameters (`"true"`/`"false"`
strings accepted); strings/text/choice via the definition's own conversion; numbers as plain decimal strings
(Jenkins has no universal numeric parameter); Hidden Parameter (`WHideParameterDefinition`, Pipeline symbol
`hidden`) receives a string value. Unsupported types, rejected choices and job parameters without defaults fail
the post-sync with a visible error (`BIND_ERROR`); no ordinary build is queued.

First build: Pipeline learns its parameters only by running. If a definition is missing, the plugin adds the
minimum definition (boolean default `false`, or string default empty) without touching existing ones, schedules
the build with the value (`params.updatePipelineOnly == true` on the first run), and after the run removes its
bootstrap definitions once the Jenkinsfile's `properties([parameters(...)])` installed its own. Only before the
job's first build: on a job that has run, a parameter its Jenkinsfile does not define is a `BIND_ERROR`.
Do not put secrets in repository YAML; values are never shown in causes, plans or the status page.
