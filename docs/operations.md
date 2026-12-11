# Operations

## Status page

**Manage Jenkins → Repository Job Discovery** (Administer): source health, provider availability, last/last
successful/next scan, action counts, plan lines, errors and warnings, filter preview, all managed jobs with
branch, observed revision, lifecycle state and post-sync state. Actions (POST + CSRF crumb): scan all, dry run,
scan or dry-run one source, scan one repository, preview filter, post-sync build and retry (Build permission on the
job). Operator actions, configuration changes, adoption, creation, disable/delete and build scheduling are logged
to the `io.jenkins.plugins.rjd.audit` logger. No-op scans log nothing.

Scan history: last 100 scans in `JENKINS_HOME/repository-job-discovery/history.xml`. The inventory itself is
rebuilt from items (`ManagedJobProperty`, `ManagedFolderProperty`) on every scan; nothing else is needed.

A job's ownership is sealed with a controller secret (HMAC over its owner, managed path, checkout remote,
credentials and branch). A `ManagedJobProperty` added or edited by hand in `config.xml` (possible with Job/Configure)
is not ownership: such a job is never adopted, disabled or deleted on that basis, nor used for a post-sync fetch; it
is treated as unmanaged (adoption policy applies). Restoring a job's `config.xml` onto another controller has the same
effect, since the secret differs.

## Rollout

1. Install, configure one source with a narrow selection (`EXPLICIT`) and restrictive `trust.destinations`.
2. **Preview filter**, then **Dry run**: the plan shows `CREATE_*`, `ADOPT_JOB`, `CONFLICT`, `POST_SYNC*`, and
   nothing is changed (no items, queue items or sync state).
3. Scan. Widen the selection progressively. Enable `trust.allowAutomaticBuilds` last.

### Upgrading to YAML support

Only the exact "Pipeline script from SCM" and "Pipeline as YAML from SCM" definitions are recognized: a managed job
whose definition a plugin replaced with a subclass of "Pipeline script from SCM" now counts as drift, and
`RECONCILE` rewrites it on the next scan. If pipeline-as-yaml is installed, update it to 319.v1feb_fc679410 or
later first, or this plugin does not load. On controllers with such jobs:

1. Start Jenkins with `-Dio.jenkins.plugins.rjd.scan.ScanScheduler.disabled=true` (no scheduled scans).
2. Upgrade, then **Dry run** each source and declare `definition: yaml` for the jobs that read YAML.
3. Remove the property and restart.

## Migrating from Job DSL seed jobs

1. Disable the seed job (or remove these jobs from its scripts) so it stops managing them; set its
   *removed job action* to *Ignore* so it does not delete them.
2. Write the repository manifests so that path, branch and script path match the existing jobs; an existing
   "Pipeline as YAML from SCM" job needs `definition: yaml`.
3. Set `adoptionPolicy: MATCH_SCM` (same canonical remote, branch, script path and definition type, and no checkout option such as
   a pre-build merge; the branch spec must be `refs/heads/<branch>` or `*/<branch>`, since Git may resolve a bare
   `main` or `origin/main` to a tag or commit of that name) or `EXPLICIT` with `reconciliation.adoptions: [{item: path/to/job, repository: group/project}]`.
4. Dry run: expect `ADOPT_JOB`, not `CONFLICT`. Scan. Jobs are adopted in place: URL, build numbers, history and
   artifacts are kept; the plugin then owns SCM definition, display name, description and its own disables.
5. Set `adoptionPolicy` back to `NEVER`.

Without a stable ID or an explicit migration, two different item paths are never treated as the same pipeline
(moves and renames are future work).

## Lifecycle and fail-safety

| Situation | Effect |
| --- | --- |
| Pipeline removed from a valid manifest | orphan action (`DISABLE` by default; history kept) |
| Manifest file deleted (config branch readable) | all jobs of the repository orphaned |
| Repository no longer selected (removed from a `git` source's remotes, or excluded by the selection) | orphan action |
| `git` source: repository missing from its remotes list (the list is authoritative) | orphan action |
| Gerrit: a still-selected repository missing from a complete listing | kept, scan `PARTIAL`: the listing only shows what the discovery account can read, so this may be an access change. Check access, or remove it from the selection to apply the orphan action |
| Invalid YAML, auth failure, timeout, incomplete pagination, branch read error, unsupported reads | nothing changes for that repository |
| Discovery rule traversal fails | jobs in that folder protected |
| Source removed from configuration | its jobs are left untouched (ownership still names the source) |
| Orphan returns | re-enabled if the plugin disabled it |
| `DELETE` and job running/queued | retained until idle |
| Manually disabled job | never re-enabled by the plugin |
| Job outside the source's current `trust.destinations` | retained: no disable or delete there |
| Case-only rename in the manifest (`Deploy` → `deploy`) | same item (Jenkins names are case-insensitive): updated, not orphaned |
| Discovery traversal too deep or too large | error; jobs of that rule are protected |
| Live job definition drifted to another remote, branch, credentials or script path, or uses checkout options that can change the revision (pre-build merge, build chooser, custom refspec) | automatic post-sync builds suppressed until the drift is resolved |
| Same folder path declared twice in a manifest (any case) | manifest rejected; nothing changes for that repository |
| Two `git` remotes with the same repository identifier | configuration error; the source is not applied |
| Configuration changed or source disabled while a scan runs (saving it unchanged does not count) | that scan applies nothing further |
| Saving a job fails | its fingerprints and disabled flag are rolled back and its build skipped; the next scan retries |
| Job or folder copied with "Copy from" | the copy starts unmanaged (ownership cleared, children included) |
| Job definition, owner, destination or source trust (any branch the approval relied on) changed while an automatic build waits in the queue | the build is cancelled at dispatch and recorded as `SUPPRESSED`; it is replayed once the policy allows it again |
| The same, for a queued **retry** of a failed build | cancelled and recorded as `INPUTS_CHANGED`: never replayed. Review the job's current inputs and use **Post-sync build** if it should still run |
| A retry whose live checkout drifted from the approved one (e.g. a script path edited under `REPORT`) | skipped; the failed attempt is kept, and restoring the checkout lets the next scan retry it. A dry run says "skipped until the approved checkout is restored" |
| A retry whose configuration, files or build parameters (job defaults included) differ from the failed attempt | refused (`INPUTS_CHANGED`); a dry run already says "will be refused" |
| A retry once the branch moved past the failed attempt's commit (Jenkins loads the branch as it is when the build starts, and a lightweight checkout cannot be pinned) | refused: by the scan, and by **Retry**, which reads the branch head (a **Post-sync build** records the head it read, so its own retry is checked against the commit it ran). Use **Post-sync build** to run the current code. A commit landing while the retry waits in the queue is not detected |
| A job carrying ownership under another name than it was provisioned at (failed copy cleanup, moved job) | never an orphan; retained |
| A managed job moved in Jenkins and declared at its new path | its new path is recorded; once dropped from the manifest, the orphan policy applies |
| Scan of a single repository the source does not contain | failure "repository … was not found" (or "listing was incomplete") |
| `DELETE` while any build of the job is still running (also an older one after a newer finished) or queued | retained until idle |
| A repository removes a folder's display name or description but keeps declaring the folder | the metadata it set is cleared |
| The folder metadata owner no longer declares the folder (entry or manifest removed, read in the same scan), or its repository is gone from a complete, authoritative listing (not on a targeted scan) | ownership is released: another repository's metadata applies, otherwise what the owner set is cleared and the folder is left unowned. Only inside the source's allowed destinations: outside them, owner and metadata stay as they are |
| A newer post-sync request replaces one still waiting in the queue | the waiting build is cancelled, unless Jenkins merged another request into it |
| Two repositories want the same path, one as a job and one as a folder | conflict; neither is created |
| Job redefined between planning and applying an adoption | not adopted; `MATCH_SCM` is rechecked on the live job |
| Remote spelled differently (`…/app` vs `…/app.git`) | treated as a different repository for adoption and automatic builds |

Folders are kept (`KEEP`) and a folder with foreign items is never deleted. Folder metadata belongs to its recorded
owner (initially the first declaring repository): the owner's declaration applies, including clearing it, and other
repositories' differing metadata is reported as a conflict. Others contribute jobs only.

## Concurrency and recovery

- One scan per source at a time (manual and scheduled share the guard); a single cron evaluator re-reads the
  configuration every minute, so reloads cannot create duplicate schedules.
- The system property `-Dio.jenkins.plugins.rjd.scan.ScanScheduler.disabled=true` stops scheduled scans on a
  controller (emergency stop; the test suite uses it); manual scans and dry runs still work.
- All mutations are serialized and every action rechecks its precondition (ownership, existence) before applying.
- A failed apply does not advance `lastAppliedHash`; the next scan retries it.
- Post-sync intents are persisted before enqueueing. After a restart or an interruption between enqueue and
  saving the queue ID, the next scan finds the matching queue item or build by intent ID, otherwise marks it
  `LOST` and retries per `retry` policy. Cancelled, refused and failed builds stay visible and are retried without
  reapplying unchanged job configuration.
- Known limit: an automatic build's definition is checked while it waits in the queue. Jenkins reads the job's
  definition again when the run starts, so a reconfiguration in the few milliseconds between that check and the
  start runs the new definition. Doing this needs Configure on the job; restrict it on jobs that build automatically.

## Drift

Plugin-owned fields: SCM remote, credentials, branch, script path, lightweight flag, definition type (Groovy or YAML), display name, description
and plugin-made disables; for folders, the display name and description their metadata owner declared. `IGNORE`
leaves manual edits, `REPORT` shows `DRIFT_REPORTED`, `RECONCILE` rewrites the
owned fields only. Parameters, triggers, build discarders and other properties are never touched (apart from the
temporary bootstrap before a job's first build).

Under `IGNORE` and `REPORT`, a field the manifest did not change keeps its manual edit. Some fields go in pairs:
remote with credentials, and script path with definition type. A manual edit of either half is kept until the
manifest changes one of them; then both come from the manifest. This holds for plain Git checkouts: one with options
that may pick another revision (a pre-build merge, a custom refspec, ...) or not readable field by field is replaced
as a whole when the manifest changes any checkout field.
