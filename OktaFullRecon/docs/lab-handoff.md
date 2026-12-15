# Okta connector lab handoff

Saved December 11, 2026. The workspace is `E:\Okta`. The local `master` branch is at commit `03c3c4b` with uncommitted scheduler changes. The December 11 Java 8 build is [DLAOktaScheduledTasks.zip](../target/DLAOktaScheduledTasks.zip).

## Lab configuration

- OIM application `OktaUsers`, object type `User`, IT resource key `101`, and database schema `DEV_OIM` through `jdbc/ApplicationDBDS`.
- The lab uses the `Groups` child form and `Group` recon field. OIM stores memberships in `UD_GROUPS.UD_GROUPS_GROUP`. The production export uses `Groups` and `Group Name`, with physical field `UD_GROUPS6.UD_GROUPS6_GROUP_NAME`. The scheduler resolves these names from the application schema and Oracle's recon mapping.
- The scheduler reads its OAuth settings from Oracle's server-side IT resource configuration service. The working lab TLS setup trusts DigiCert Global Root G2 in the truststore explicitly selected by `oim_server1`, `/home/oracle/Oracle/Middleware/Oracle_Home/wlserver/server/lib/DemoTrust.jks`.

## Verified OIM results

| Run | Result |
| --- | --- |
| `5631` | `InsertOktaGroups` staged 488 memberships across 100 users and 11 groups. |
| `5633` | Full recon submitted 100 account events. OIM created 90 accounts, updated 7, and found no match for 3. The job then failed while saving the incremental token. The 97 matched accounts had 485 membership rows in `UD_GROUPS`. |
| `5637` and `5640` | Both runs succeeded after the `lastUpdated` timestamp fix. The first submitted 3 account events. The second reused the saved token and submitted zero. |
| `5641` and `5642` | The loader refreshed staging to 478 memberships after the test role removals. The account job completed with zero recon events during its run. The role removals still need an end-to-end verification through the new group change job. |

## State at the handoff

- Okta has 100 users. Of the 229 rows in [okta-recon-users.csv](../../okta-recon-users.csv), 97 match existing users. The lab org's user limit blocked creating the other 132.
- Two lab roles were removed from each of `1A`, `1A2A`, `1A2A3A`, `1A2A3A4A`, and `1A2A3A4B`. Okta confirmed all ten removals. After that test, `A` was appended to the first name of each of the 100 users and all updates were verified. The [original-name record](../../OktaTester/target/okta-first-name-update-20261211-093325.json) is in the ignored local build directory.
- The lab was reset at the user's direction. The last database check found **0 `UD_GROUPS` rows, 0 `OKTA_USER_GROUPS` rows, and 97 `UD_OKTAUSER` account rows**. The new snapshot and pending-queue tables were absent at that check.

## Pick up here

1. Apply the [snapshot migration](group-membership-recon.sql) in `DEV_OIM`, register the rebuilt scheduler ZIP, and import the [Okta Group Change Recon task definition](../src/main/resources/scheduler-tasks/OktaGroupChangeRecon.xml). The Java 8 build and local database checks passed. The new snapshot workflow is pending its first live OIM run.
2. Establish a baseline with `InsertOktaGroups` and full account recon. Leave **Filter**, **Incremental Recon Attribute**, and **Latest Token** blank on the full job. An empty staging baseline queues all users with memberships on the first snapshot load. Run `Okta Group Change Recon` to drain that initial queue before testing a new role change.
3. Make a fresh set of membership changes in Okta. Run `InsertOktaGroups`, then `Okta Group Change Recon`. Check the queued user count, the resulting OIM events, and the `UD_GROUPS` rows. Ten removals across five users should queue five users and submit five events with complete current membership lists.

Use two master schedules for IT resource `101`. The full account master runs `InsertOktaGroups` followed by `Okta Custom Search Recon Task`. The group change master runs `InsertOktaGroups` followed by `Okta Group Change Recon`. Stagger the two masters. See the [runbook](full-reconciliation.md#run-order-and-scheduling) for the lookup entries and master parameters.
