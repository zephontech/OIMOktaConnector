# Okta full reconciliation job

This guide describes the two scheduled tasks that make up the Okta full user
reconciliation with group membership enrichment:

1. `InsertOktaGroups` reads Okta groups and their user memberships into an OIG
   database staging table.
2. `OktaCustomRecon` runs the Okta account search, creates OIG reconciliation
   events, and adds each user's staged groups to the `Groups` child table in
   the event.

Run the tasks in that order. The staging table is a snapshot used by the next
task; the user search does not call the Groups API for every account.

## Why group memberships are staged in the database

The full account recon can process 100,000 or more Okta users. Looking up each
user's groups while processing that user would add a remote Groups API request
to the account search for every user. That creates a large number of serial
network calls, adds Okta API traffic and rate-limit exposure, and can turn a
full run into a very long job.

Instead, `InsertOktaGroups` makes a separate paged pass through Okta's groups
and group-member endpoints and writes the memberships to the staging table in
JDBC batches. `OktaCustomRecon` then reads the table once and uses an in-memory
user-to-groups map while the connector streams the user search. Group
enrichment becomes local lookups during recon rather than a REST call per
account. This approach still makes API calls to enumerate groups and their
members, but their count follows the group and pagination workload instead of
the total user count.

## Data flow

`InsertOktaGroups` reads the Application Name task parameter and looks up the
matching OIG application instance. It reads the application's OAuth settings,
signs a client assertion with the configured PKCS12 private key, and obtains an
Okta API token. The API scopes must allow reading users and groups. The
configured application must also have the correct Okta org URL, client ID, key
ID, keystore path, alias, and password.

The task pages through `/api/v1/groups`, then pages through the users in each
group. It inserts one row for each membership:

| Column | Value |
| --- | --- |
| `USER_GUID` | The raw Okta user ID returned by the Groups API. This matches the user UID from the account connector search. |
| `GROUP_GUID` | The OIG IT Resource key, a tilde, and the raw Okta group ID, for example `127~00g...`. |

The IT Resource key prefix is intentional: OIG stores group entitlement values
in this form. The job obtains the key from the named application instance; it
does not accept it as a separate task parameter.

`OktaCustomRecon` loads the staging rows once into a map keyed by `USER_GUID`,
then searches the configured Okta object using the connector's object class and
filter. For each result, it creates an OIG `ReconEvent` and adds a `Groups`
multi-valued child table. Each child row has the target attribute `Group Name`,
whose value is the prefixed `GROUP_GUID`. It adds an empty `Groups` list when a
user has no staged memberships, allowing OIG to remove stale child rows.

The application's OIG schema therefore needs a child table named `Groups`
with a child attribute named `Group Name` whose value/mapping accepts the
prefixed group identifier. These names are case-sensitive in the task code.
The group entitlement lookup/recon must use the same prefixed identifier.

## Database requirements

The only custom table used by this two-task pipeline is
`OIM_OIM.OKTA_USER_GROUPS`. Create it once in the `OIM_OIM` schema (or adjust
the qualified table name in `OIMSql.java` if your installation uses a
different owner):

```sql
CREATE TABLE OIM_OIM.OKTA_USER_GROUPS (
    USER_GUID  VARCHAR2(255 CHAR) NOT NULL,
    GROUP_GUID VARCHAR2(255 CHAR) NOT NULL,
    CONSTRAINT PK_OKTA_USER_GROUPS PRIMARY KEY (USER_GUID, GROUP_GUID)
);
```

The primary key prevents duplicate memberships and provides an index beginning
with `USER_GUID`, which supports the per-user lookup method. The full custom
reconciliation reads the table in one sequential query, so it does not issue a
database query per Okta user.

After a group load, a DBA can check the staged row and key counts with:

```sql
SELECT COUNT(*) AS MEMBERSHIP_ROWS,
       COUNT(DISTINCT USER_GUID) AS USERS,
       COUNT(DISTINCT GROUP_GUID) AS GROUPS
FROM OIM_OIM.OKTA_USER_GROUPS;
```

The tasks obtain a connection from the OIG JNDI datasource
`jdbc/ApplicationDBDS`. The table owner and datasource account must be
configured so this connection can select, insert, and truncate this table. If
the datasource connects as `OIM_OIM`, the owner has these rights. If it
connects as another schema, grant `SELECT` and `INSERT` on the table to that
schema. Oracle does not provide an ordinary table-level `TRUNCATE` grant: the
current group loader must run as the table owner or have a suitable system
privilege. Avoid granting broad privileges such as `DROP ANY TABLE` solely for
this task; alternatively, change the implementation to use an approved delete
or stored procedure strategy.

No custom DDL is required for OIG's `USR`, `OIU`, `ORC`, `OST`, `SCH`, or `OSI`
tables. Those belong to the OIG installation. The separately packaged
deprovisioning utility also queries the generated `UD_OKTA` process form table;
that table and its columns are created and maintained by OIG from the Okta
application form. Do not create or alter OIG repository tables manually for
this full-reconciliation pipeline.

## Deployment and configuration

1. Build the Java 8 plugin ZIP as described in the project README and register
   `target/DLAOktaScheduledTasks.zip` in OIG.
2. Import/register the `MasterJobScheduledTask`, `InsertOktaGroups`, and
   `OktaCustomRecon` task definitions from
   `src/main/resources/scheduler-tasks/` using the OIG-supported task
   definition import process.
3. Confirm the plugin and task definitions refer to the current
   `tech.zephon.oim.okta.tasks` classes.
4. Confirm `jdbc/ApplicationDBDS` is available from the OIG managed servers and
   can access `OIM_OIM.OKTA_USER_GROUPS`.
5. Confirm the Okta application instance has the OAuth client settings and a
   readable PKCS12 keystore at the configured path on every managed server
   that may execute the task.
6. Confirm the OIG application schema includes the `Groups` child table and
   the `Group Name` child attribute, and that the Okta account object has the
   group entitlement mapping needed for reconciliation.

`InsertOktaGroups` requires the task parameter `Application Name`, which must
exactly match the OIG application instance name. Its optional `Allow Empty
Groups` parameter defaults to `false`; set it to `true` only when replacing the
staging table with an intentionally empty group set is expected.
`OktaCustomRecon` uses the
standard recon parameters: `Application Name`, `Object Type`, `Scheduled Task Name`,
optional `Filter`, optional `Incremental Recon Attribute`, and `Latest Token`.
For a full run, configure the Okta account object and run without a restrictive
filter. A filter or incremental condition makes the run partial and is not a
replacement for the scheduled full reconciliation.

## Run order and scheduling

The plugin includes `MasterJobScheduledTask` (`MasterJobScheduler`) to run the
pipeline in order. Its lookup definition uses numeric lookup codes as sequence
numbers and each Decode value as the exact OIG scheduled job name to trigger.
For example, use code `10` for the scheduled `InsertOktaGroups` job and code
`20` for the scheduled `OktaCustomRecon` job. The master triggers each job in
that order, waits for its scheduler history, stops the chain on a reported
failure, and records the failed job name so a subsequent master run can resume
from that job. After all child jobs succeed, it clears `Last Failed Job Name`.

1. `InsertOktaGroups` replaces the group-membership snapshot.
2. `OktaCustomRecon` runs for the Okta account object with the full population
   in scope.

The master task requires `Lookup Definition Name`, `Schedule Job Name`, and
`Sleep Time`; `Last Failed Job Name` is used to resume after a recorded
failure. Set `Schedule Job Name` to the master job's own OIG scheduled job
name, and set `Sleep Time` to a positive polling interval in seconds. Before
triggering each child, the implementation records its latest history ID and
waits for a newer history record. In this implementation, history status codes
`1` and `5` are treated as running, `2` as successful, and other statuses as
failures. Verify that mapping against the OIG version in use.

The master provides scheduler-level sequencing and failure handling, but it
does not validate the contents of `OKTA_USER_GROUPS`. The group loader now
fails by default if Okta returns no groups, so the master should stop at that
task. When an empty group set is intentional, set `Allow Empty Groups` to
`true`; the master will then continue with an empty snapshot. Review the loader
result and logs and confirm the inserted membership count is plausible for the
environment.

Do not overlap two group-loader runs. Schedule the complete workflow at least
weekly for full coverage. Filtered or incremental account recon can run
separately for operational use, but it does not refresh all memberships or
guarantee a full account sweep.

## Transaction behavior and recovery

The group loader first retrieves and validates the complete Okta groups list,
then truncates `OKTA_USER_GROUPS` and reads each group's members. Oracle
`TRUNCATE` commits independently. The job inserts JDBC batches of 5,000 rows
and commits every 50,000 rows. Consequently, a member API, database, or server
failure after the truncate can leave the table empty or partially populated;
the insert batches already committed are not rolled back as one unit. The
loader now throws on API/status/response parsing errors and on a stop request,
so the master can stop the chain and resume from the failed loader. Rerunning
the loader starts by replacing the partial snapshot.

If the loader reports a scheduler failure, the master chain should stop before
`OktaCustomRecon`; investigate the loader failure and rerun the workflow from
the recorded failed job. With the default `Allow Empty Groups=false`, an empty
groups response fails before the truncate, preserving the previous snapshot.
If an empty set is intentionally allowed, the loader truncates the table and
returns successfully; the following recon submits empty Groups child lists for
every account and can remove group rows in OIG.

`OktaCustomRecon` now propagates datasource initialization, staging preload,
search, and per-event processing errors instead of logging and returning as if
successful. The master can therefore stop and record the failed recon task.

The loader logs group progress every 50 groups and reports the inserted
membership count and elapsed time at completion. The reconciliation task logs
the number of preloaded users and progress every 5,000 account results. Check
the managed-server logs as well as the scheduler task status when reviewing a
run.

The membership map is held in heap for the duration of `OktaCustomRecon`.
Large environments should size the managed-server heap for the complete
membership set and monitor memory during initial/full runs. The OIG batch
reconciliation service processes events concurrently; by default this task
uses a pool of 4 core and 8 maximum worker threads with a queue size of 100
when OIG has no usable multi-threaded recon pool configured. Okta's search
itself streams through the connector facade.

## Other task definitions in this project

`ReconSingleUser`, `DeleteSingleUser`, and `RemoveDeprovisionedAccounts` are
separate utility tasks; they are not part of the ordered full-reconciliation
workflow.

