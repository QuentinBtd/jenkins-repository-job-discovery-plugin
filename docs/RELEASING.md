# Releasing

Versioning follows Jenkins CD with a manually controlled prefix, like Gerrit Trigger:

- `pom.xml`: `<version>${revision}.${changelist}</version>`, `revision=1`, `changelist=999999-SNAPSHOT`.
- `.mvn/extensions.xml`: `git-changelist-maven-extension`; `.mvn/maven.config`: `-Dchangelist.format=%d.v%s`.
- Local builds: `1.999999-SNAPSHOT`. Release builds (`-Dset.changelist`): `1.<commit depth>.v<sha>`, e.g.
  `1.123.vabcdef456789`.

The prefix (`revision`), the repository YAML schema `version: 1` and the roadmap milestone `v1` are independent.
Bump `revision` only for incompatible changes, set `hpi.compatibleSinceVersion` accordingly and flag it in the
release notes. Before changing the prefix or publishing the first official artifact, check ordering with
`mvn -Dset.changelist help:evaluate -Dexpression=project.version -q -DforceStdout` on a full clone.

## Publishing a release

Until the plugin is hosted by Jenkins, releases are GitHub releases with the HPI attached:

1. Merge to `main` and wait for CI to pass.
2. Actions > **Release** > Run workflow (on `main`; other branches are skipped).
3. The workflow builds `main` with `-Dset.changelist`, runs the full verify, then creates the release and its tag
   `1.<depth>.v<sha>` with generated notes and `repository-job-discovery.hpi`.

Install it with Manage Jenkins > Plugins > Advanced settings > Deploy plugin, or from the release URL with the
plugin installation manager.

To release by hand instead, from a clean full clone of `main`:

```bash
mvn -B -ntp -Dset.changelist clean verify
VERSION=$(mvn -B -ntp -q -Dset.changelist help:evaluate -Dexpression=project.version -DforceStdout)
gh release create "$VERSION" target/repository-job-discovery.hpi --target main --title "$VERSION" --generate-notes
```

## Jenkins hosting

Once the repository is hosted in `jenkinsci`, the **Release** workflow above is skipped there and the official
`cd.yaml` workflow is the only publisher: it releases to the Jenkins update center after a successful ci.jenkins.io
build (`buildPlugin()` Jenkinsfile). `cd.yaml` is skipped outside `jenkinsci`, so one commit never gets two releases.

Hosted CD needs the [Jenkins CD setup](https://www.jenkins.io/doc/developer/publishing/releasing-cd/) (the transfer
alone grants no upload credentials). Automatic releases need a merged pull request with a release-triggering label
such as `bug` or `enhancement`; a manual run on a passing `main` publishes without one, so tick `validate_only` to
preview. The transfer keeps the pre-hosting tags: make the first hosted release from a new
commit on `main`, never from a commit the **Release** workflow already tagged.
