# OIG Okta Full Recon Scheduled Tasks

This Java 8 Maven project builds the OIG scheduler plugin used by the Okta
reconciliation pipeline. `InsertOktaGroups` stages group membership data.
`OktaCustomRecon` reconciles the full account population, and
`OktaGroupChangeRecon` reconciles group memberships for queued users. Use one
`MasterJobScheduler` job per workflow to refresh the groups before reconciling.

## Build

Use the Java 8 setup script and Maven. The build needs the matching OIG
API/ICF artifacts in the local Maven repository. See
[`docs/build-libraries.md`](docs/build-libraries.md) for their coordinates.
Oracle libraries are not checked into this repository.

From this directory:

```powershell
. "$HOME\setjava8.ps1"
$repo = Join-Path $HOME '.m2\repository'
mvn "-Dmaven.repo.local=$repo" package
```

The build produces:

- `target/DLAOktaScheduledTasks.jar` - scheduled-task classes and resources
- `target/DLAOktaScheduledTasks.zip` - OIG plugin descriptor, task JAR, and runtime libraries

The bundled Jackson versions match the Okta ICF connector. Apache HttpClient
remains because the scheduled-task API helpers use it.

The tasks use the connector's OAuth settings: `orgUrl`, `clientId`, `keyId`,
`keyStorePath`, `keyAlias`, `keyStorePassword`, and `scopes`. They sign an
RS256 client assertion with the configured `kid` and request an Okta bearer
token.

Scheduled-task definition XML files are in `src/main/resources/scheduler-tasks`
and packaged inside the task JAR under `scheduler-tasks/`. Import those task
definitions into OIG separately from registering the scheduler plugin ZIP.

See [`docs/full-reconciliation.md`](docs/full-reconciliation.md) for the
end-to-end job flow, database DDL, OIG configuration, run order, and recovery
guidance.
