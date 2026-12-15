# Okta full reconciliation job

The Okta scheduler plugin supports full account reconciliation and a separate
job for users whose group memberships changed:

1. `InsertOktaGroups` reads Okta groups and their user memberships into an OIG
   database snapshot and queues affected users.
2. `OktaCustomRecon` runs the Okta account search, creates OIG reconciliation
   events, and adds each user's staged groups to the configured child form in
   the event.
3. `OktaGroupChangeRecon` consumes the pending users and submits a recon event
   with the current group list for each affected account.

Run the loader before the selected recon job. The full account search reads the
published membership snapshot once for its application.

## Why group memberships are staged in the database

The full account recon can process 100,000 or more Okta users. Looking up each
user's groups while processing that user would add a remote Groups API request
to the account search for every user. That creates a large number of serial
network calls, adds Okta API traffic and rate-limit exposure, and can turn a
full run into a very long job.

Instead, `InsertOktaGroups` makes a separate paged pass through Okta's groups
and group-member endpoints and writes the memberships to a draft snapshot in
JDBC batches. `OktaCustomRecon` reads the published table once and uses an in-memory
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
ID, keystore path, alias, and password. The task loads the application's IT
resource through the same server-side OIG configuration service used by the
connector framework.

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
filter. Each OIG `ReconEvent` uses the application's account field map and
adds staged group memberships to the reconciled entitlement lookup field on
the application's child form. The production Generic REST application maps
`Groups` → `Group Name`. The lab Okta ICF application maps `Groups` → `Group`.
Both receive the prefixed `GROUP_GUID` used by the OIG entitlement lookup.
An empty child list lets OIG remove stale memberships when a user has none.

The account reconciliation jobs resolve the child form and field from the OIG
application schema and reconciliation map before submitting events. If more
than one entitlement lookup qualifies, set `Group Child Form` and/or `Group
Recon Field` to the applicable logical names. Custom account fields follow the
reconciliation map, including the configured source attribute's spelling.

## Database requirements

`OKTA_USER_GROUPS` contains the current published memberships. On a fresh
installation, create it in the schema used by `jdbc/ApplicationDBDS`. In this
lab, that schema is `DEV_OIM`:

```sql
CREATE TABLE DEV_OIM.OKTA_USER_GROUPS (
    USER_GUID  VARCHAR2(255 CHAR) NOT NULL,
    GROUP_GUID VARCHAR2(255 CHAR) NOT NULL,
    CONSTRAINT PK_OKTA_USER_GROUPS PRIMARY KEY (USER_GUID, GROUP_GUID)
);
```

Run [`group-membership-recon.sql`](group-membership-recon.sql) once in the same
schema. It creates `OKTA_GROUP_SNAPSHOT` for the current snapshot ID per IT
resource, `OKTA_GROUP_SNAPSHOT_ROW` for draft rows, and
`OKTA_GROUP_RECON_PENDING` for pending user IDs. Existing published rows are
preserved and used as the baseline for the first comparison. A fresh install
with an empty baseline queues all users present in the first snapshot.

The primary key prevents duplicate memberships and provides an index beginning
with `USER_GUID`, which supports the per-user lookup method. The full custom
reconciliation reads the table in one sequential query, so it does not issue a
database query per Okta user.

After a group load, a DBA can check the staged row and key counts with:

```sql
SELECT COUNT(*) AS MEMBERSHIP_ROWS,
       COUNT(DISTINCT USER_GUID) AS USERS,
       COUNT(DISTINCT GROUP_GUID) AS GROUPS
FROM DEV_OIM.OKTA_USER_GROUPS;
```

The tasks obtain a connection from the OIG JNDI datasource
`jdbc/ApplicationDBDS`. The tables and sequence must be accessible in that
connection's current schema. In the lab the datasource connects as `DEV_OIM`.

No custom DDL is required for OIG's `USR`, `OIU`, `ORC`, `OST`, `SCH`, or `OSI`
tables. Those belong to the OIG installation. The separately packaged
deprovisioning utility resolves the active account form and its `__UID__`
column from the selected OIG application and verifies they are accessible
before processing deprovisioned users. OIG creates and maintains those forms.

## Deployment and configuration

1. Apply the database schema changes above. Build the Java 8 plugin ZIP as described in the project README and register
   `target/DLAOktaScheduledTasks.zip` in OIG.
2. Import/register the `MasterJobScheduledTask`, `InsertOktaGroups`,
   `OktaCustomRecon`, and `OktaGroupChangeRecon` task definitions from
   `src/main/resources/scheduler-tasks/` using the OIG-supported task
   definition import process.
3. Confirm the plugin and task definitions refer to the current
   `tech.zephon.oim.okta.tasks` classes.
4. Confirm `jdbc/ApplicationDBDS` is available from the OIG managed servers and
   can access the database objects above.
5. Confirm the Okta application instance has the OAuth client settings and a
   readable PKCS12 keystore at the configured path on every managed server
   that may execute the task.
6. Confirm the OIG account schema includes a reconciled group entitlement
   lookup on its child form and that the reconciliation map includes the field.

`InsertOktaGroups` requires the task parameter `Application Name`, which must
exactly match the OIG application instance name. Its optional `Allow Empty
Groups` parameter defaults to `false`; set it to `true` only when replacing the
staging table with an intentionally empty group set is expected.
`Okta Group Change Recon` requires the same `Application Name` and account
`Object Type` as full recon, for example `OktaUsers` and `User` in the lab.
The job creates account reconciliation events with a group child list, so use
the account object's reconciliation map. If OIG reports `lookupName` is blank,
check the job's `Object Type` against the working account job. A failure during
mapping leaves the queued users available for a rerun of `Okta Group Change Recon`.

`InsertOktaGroups` reads every group's current membership and compares the new
snapshot with the published rows. `Okta Group Change Recon` uses the pending
queue as its input. The group workflow has no `lastMembershipUpdated` cutoff;
`PUBLISHED_AT` records when the snapshot was published.
`OktaCustomRecon` uses the
standard recon parameters: `Application Name`, `Object Type`, `Scheduled Task Name`,
optional `Filter`, optional `Incremental Recon Attribute`, and `Latest Token`.
For a full run, configure the Okta account object and run without a restrictive
filter. A filter or incremental condition makes the run partial and is not a
replacement for the scheduled full reconciliation.

For an incremental account run, set `Incremental Recon Attribute` to
`lastUpdated` and leave `Latest Token` empty for the first run. When paired with
`OktaConnector`, the task pushes `lastUpdated gt "..."` down to Okta via the
`updatedAfter` `OperationOption` and also compares timestamps in the handler for
exact watermark fidelity (and Generic REST compatibility). Use the full run to
reconcile group membership changes across all accounts.

## Run order and scheduling

Create two OIG jobs using the `MasterJobScheduler` scheduled task, implemented
by `MasterJobScheduledTask`. Give each master a separate lookup. The numeric
lookup codes set the order, and each Decode is the exact OIG child job name.
These example master job and lookup names use the existing lab child jobs.

| Master job | Lookup Definition Name | Code 10 | Code 20 |
| --- | --- | --- | --- |
| `Okta Full Account Master` | `Lookup.Okta.Schedule.FullAccount` | `InsertOktaGroups` | `Okta Custom Search Recon Task` |
| `Okta Group Change Master` | `Lookup.Okta.Schedule.GroupChange` | `InsertOktaGroups` | `Okta Group Change Recon` |

Set recurring schedules on the two masters and leave the child jobs available
for on-demand triggers. Both masters can reuse the same `InsertOktaGroups`
job for `OktaUsers`. The full account job runs for the whole account
population with **Filter**, **Incremental Recon Attribute**, and **Latest
Token** blank. The group change job processes the pending users after the
refresh and reconciles their current group memberships. An unchanged refresh
adds zero users to the pending queue. Entries already pending remain eligible
for processing.

The master task requires `Lookup Definition Name`, `Schedule Job Name`, and
`Sleep Time`; `Last Failed Job Name` is used to resume after a recorded
failure. Set `Schedule Job Name` to the master job's own OIG scheduled job
name, set `Sleep Time` to a positive polling interval in seconds, and leave
`Last Failed Job Name` blank when creating each job. The master stops on a
reported child failure and saves its name for the next run. It clears the
parameter after all children succeed. Before triggering each child, the
implementation records its latest history ID and waits for a newer history
record. In this implementation, history status codes
`1` and `5` are treated as running, `2` as successful, and other statuses as
failures. Verify that mapping against the OIG version in use.

The master provides scheduler-level sequencing and failure handling, but it
does not validate the contents of `OKTA_USER_GROUPS`. The group loader now
fails by default if Okta returns no groups, so the master should stop at that
task. When an empty group set is intentional, set `Allow Empty Groups` to
`true`; the master will then continue with an empty snapshot. Review the loader
result and logs and confirm the inserted membership count is plausible for the
environment.

Stagger the two master schedules for the same IT resource so their child jobs
do not overlap. The loader, full account task, and group change task share a
database lock for that resource. Allow time for OIG to apply submitted recon
events after scheduler completion. Verify the final account and group rows
before using them as the baseline for another test.

`ReconSingleUser` uses the same account and group mappings and retrieves the
selected user's current memberships directly from Okta. Set `Application Name`
and `DLA UserId`. On an account schema containing `userId`, this input selects
the Okta `profile.userId`; on other schemas it selects the Okta login. `Object
Type` defaults to `User`. Import the updated `DLAOktaReconSingleUser.xml` task
definition to expose the optional object type and group mapping parameters.

## Transaction behavior and recovery

The loader writes draft rows in JDBC batches of 5,000 and commits every 50,000.
After the entire load succeeds, one transaction queues distinct users on either
side of the membership difference, updates the published rows, and records the
new snapshot ID. A failed or stopped load leaves the previous snapshot and
pending work intact. The next load discards the abandoned draft for that IT
resource. An empty group response fails by default. With `Allow Empty Groups`
enabled, publishing an empty snapshot queues users who lost all memberships.

Repeated changes to a pending user are coalesced. The group change job reads
that user's complete list from the current published snapshot, including an
empty list when appropriate, and acknowledges the user after OIG submits the
event or reports that the account and child data already match. A submitted
event can still be awaiting OIG processing. API or submission errors leave that
user pending. A failure between submission and acknowledgement can replay an
event on retry. If the connector
confirms the account is absent, the job removes its pending group work and
leaves account removal to the deprovisioned-account workflow.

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

