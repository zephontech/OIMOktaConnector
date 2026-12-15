# OIM Tester

Standalone Java 8 client for checking the OIM lab connections and triggering OIM scheduler jobs. It runs from a workstation with the Oracle client libraries.

## Build

Use the Java 8 versions of `oim12c:oimclient:12c` and `oim12c:xlScheduler:12c` from the local Maven repository, the same compile-time artifacts used by [OktaFullRecon](../OktaFullRecon/docs/build-libraries.md). From this directory, run `mvn package`. If the local Maven test plug-in is unavailable offline, run `mvn -o compile jar:jar`.

## Configure and run

Copy `config.example.properties` to `config.properties` and fill in `oim.user`. The example points to the lab OIM server and `DEV_OIM` database. Check that the OIM client home and `authwl.conf` paths match your workstation. Set `OIM_API_PASSWORD` and `OIM_DB_PASSWORD` in the process environment for the corresponding commands. The local config file is ignored by Git.

In PowerShell, use the matching OIM client's `lib` and `ext` directories and a Java 8 compatible Oracle JDBC driver. Adjust the driver path if your local Maven repository is elsewhere.

```powershell
$clientHome = 'D:/javalibs/OIM12CDLA'
$jdbcJar = Join-Path $env:USERPROFILE '.m2/repository/com/oracle/database/jdbc/ojdbc8/21.9.0.0/ojdbc8-21.9.0.0.jar'
$classpath = "target/oim-tester-1.0.0.jar;$clientHome/lib/*;$clientHome/ext/*;$jdbcJar"
$env:APPSERVER_TYPE = 'wls'

java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties oim-check
java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties db-check
java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties job-status "Exact OIM job name"
java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties run-job "Exact OIM job name"
java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties recon-status
java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties run-full-recon
java -cp $classpath tech.zephon.oim.tester.OimTester --config config.properties run-group-recon
```

- `oim-check` logs in and calls the scheduler service. `db-check` queries Oracle for the current schema.
- `job-status` reads the latest scheduler history. `run-job` triggers one existing job and waits for a new history entry. Use the exact scheduled job name shown in OIM. Run against a lab job without a competing schedule or manual trigger so the new history entry can be attributed to this run.
- The scheduler status mapping matches the lab master task. Codes `1` and `5` are active and `2` is successful. A failed run or timeout exits nonzero. Tune `scheduler.pollSeconds` and `scheduler.timeoutSeconds` in the configuration.
- A successful scheduler run confirms that the job completed. Verification that OIM applied the expected account and group changes requires separate reconciliation assertions for the chosen jobs.

## Lab reconciliation workflows

The example config uses IT resource `101` and the following existing OIM jobs.

| Command | OIM job sequence |
| --- | --- |
| `run-full-recon` | `InsertOktaGroups`, then `Okta Custom Search Recon Task` |
| `run-group-recon` | `InsertOktaGroups`, then `Okta Group Change Recon` |

Copy the `recon.*` settings into an existing local config. Both commands use the OIM API to run the jobs and JDBC to verify that the loader published a new snapshot. The group workflow also checks that its pending queue is empty when the group job finishes. Both require the [snapshot migration](../OktaFullRecon/docs/group-membership-recon.sql). Configure the full account job with its filter and incremental parameters blank before running the full workflow. See the [deployment runbook](../OktaFullRecon/docs/full-reconciliation.md).

Use `recon-status` to read the current snapshot ID and pending user count through JDBC without triggering jobs.
