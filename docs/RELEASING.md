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

Publishing is separate from CI. If onboarded to Jenkins-hosted CD, use the official `cd.yaml` workflow and
ci.jenkins.io (`buildPlugin()` Jenkinsfile) instead of the local `Jenkinsfile`.
