# Repository Job Discovery

Jenkins plugin that scans SCM scopes for repositories opting in through a versioned YAML file (normally
`.jenkins/config.yaml`) and reconciles native CloudBees **Folders** and independent **Pipeline** jobs
(`WorkflowJob` + *Pipeline script from SCM*) anywhere inside administrator-authorized destinations.

- No Job DSL, seed jobs, Kubernetes or external database. No repository Groovy is executed during scanning.
- Jobs follow their **execution branch**; the Jenkinsfile is fetched from SCM at run time (lightweight checkout optional).
- Pipelines are Groovy Jenkinsfiles by default, or YAML with `definition: yaml` (needs the optional pipeline-as-yaml plugin).
- Ownership and sync state live in each job's own `config.xml` (`ManagedJobProperty`); history is never lost.
- Deterministic **discovery → validation → plan → apply → post-sync**, with a zero-mutation **dry run**.

| Document | Content |
| --- | --- |
| [docs/configuration.md](docs/configuration.md) | JCasC reference (`unclassified.repositoryJobDiscovery`), trust, defaults, contract changes |
| [docs/repository-config.md](docs/repository-config.md) | Repository YAML v1, precedence, branches, templates, post-sync |
| [docs/providers.md](docs/providers.md) | Supported-provider matrix and capabilities |
| [docs/operations.md](docs/operations.md) | Rollout by dry run and adoption, Job DSL migration, failure recovery, status page |
| [docs/development.md](docs/development.md) | Local build, tests, tooling, CI |
| [docs/RELEASING.md](docs/RELEASING.md) | Versioning (`${revision}.${changelist}`) and publishing |
| [schemas/](schemas/) | JSON Schemas for the manifest and adjacent pipeline files (IDE / pre-commit) |
| [examples/](examples/) | Executable JCasC and repository examples (covered by tests) |

## Quick start

```bash
mise install
mvn -B -ntp clean verify   # produces target/repository-job-discovery.hpi
mvn hpi:run                # local Jenkins on http://localhost:8080/jenkins
```

Configure a source with JCasC (see [examples/jcasc/jenkins.yaml](examples/jcasc/jenkins.yaml)), open
**Manage Jenkins → Repository Job Discovery**, use **Preview filter** and **Dry run**, then **Scan**.

## Status

v1 milestone: Gerrit and generic Git providers, all four selection modes, YAML v1 + schemas, native provisioning,
branch separation, post-sync with watch paths and first-build parameter bootstrap, ownership/adoption, drift and
orphan handling, periodic/manual scans, dry run and the Manage Jenkins page. GitHub, GitLab, Bitbucket and Gitea
adapters are designed (same adapter interface) but not implemented yet; see [docs/providers.md](docs/providers.md).
