# Okta Users ICF connector

This standalone Java 8 connector lets Oracle Identity Governance (OIG) provision and reconcile Okta user accounts. It uses the Okta Users and User Lifecycle APIs with an OAuth service app.

## Build and verify

This is a standard Maven project. From this directory, run:

```powershell
mvn clean package
```

The Oracle ICF `connector-framework` and `connector-framework-internal` version `1.5.0` artifacts are expected in the local Maven repository. The framework dependency uses `provided` scope because OIG supplies it at runtime; the internal framework artifact is used only for tests. If these artifacts are missing in another environment, install them from the matching OIG distribution with Maven's `install:install-file` goal.

The build produces:

| Artifact | Contents |
| --- | --- |
| `target/org.identityconnectors.okta-1.3.0.jar` | ICF bundle with its JSON dependencies |
| `target/OktaUsers-1.3.0.zip` | OIG application onboarding package with the ICF bundle, connector descriptor, and Target template |

Maven writes build output to the conventional `target/` directory. The connector and onboarding package still need validation on the target OIG release and Okta tenant.

### Deploy a rebuild to an existing application

Keep the ICF bundle version at `1.3.0` for routine rebuilds. The bundle manifest, connector installer descriptor, and Target application template all pin that version. A version change requires updating those references together with the OIG application configuration.

For a code-only update, replace the deployed `org.identityconnectors.okta-1.3.0.jar` using the existing ICF deployment method. For an external Java Connector Server, stop the server, replace the bundle in its bundles directory, and start it again. For an OIG-hosted bundle, replace the existing `ICFBundle` entry through the OIG JAR deployment process for your release. Run **Test Connection** on the existing application and verify the changed behavior with a targeted reconciliation or provisioning test. Use the onboarding ZIP when creating an application from the template.

## Built-in Okta OAuth

Set `authenticationType` to `okta_oauth` or use its default. Create an Okta **API Services** app. Register the public RSA key as a JWK with a stable `kid`, grant `okta.users.read`, `okta.users.manage`, `okta.groups.read`, and `okta.groups.manage`, and assign an admin role scoped to the users the connector should manage. Store the corresponding private key in a PKCS12 keystore readable by the OIG or Java Connector Server process. [Okta service-app OAuth setup](https://developer.okta.com/docs/guides/implement-oauth-for-okta-serviceapp/main/)

| ICF property | Value |
| --- | --- |
| `orgUrl` | HTTPS origin of the Okta organization, such as `https://example.okta.com` |
| `clientId`, `keyId` | Okta API Services client ID and registered public JWK `kid` |
| `keyStorePath`, `keyAlias` | Absolute path on the connector host and the RSA private-key alias |
| `keyStorePassword` | Confidential `GuardedString` for the keystore and key entry |
| `scopes` | Defaults to `okta.users.read okta.users.manage okta.groups.read okta.groups.manage` for account and group provisioning |
| `pageSize`, `timeoutMillis` | Defaults to `100` and `30000` |
| `activateOnCreate` | Defaults to `true`. Set `false` to leave new accounts staged; `__ENABLE__` at create time can override per account |
| `sendActivationEmail` | Defaults to `true` for explicit activation. Use `false` only if the tenant can complete enrollment without the activation email. The connector does not return activation links |

## Non-email usernames and shared email addresses

The organization uses a unique login for each identity, even when multiple identities share the same email address. In Okta, `profile.login` is the username and must be unique; `profile.email` is a separate contact address and does not need to be unique. Okta also assigns each account its own immutable `id`. [Okta data model](https://developer.okta.com/docs/concepts/okta-data-model/) · [Okta Users API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/user)

For this connector, map the OIG **User Login** identity attribute to the account form's **Okta Login** (`__NAME__`), which the connector sends as `profile.login`. Map the OIG **Email** attribute to **Email** (`email`), which is sent as `profile.email`. The connector returns Okta's generated `id` as `__UID__`; do not use email as the account key. The provisioning Groovy transformation follows these mappings and preserves the email even when it is shared.

Okta's default username format restriction requires email format. To allow a non-email login such as `1A2A`, open **Directory → Profile Editor**, select **Okta → Okta User (default) → Profile**, and click the information icon for **Username**. Under **Format restrictions**, choose **None** or **Custom character restriction**, define the allowed characters, then save the attribute. The sandbox currently uses **None**. This removes the email-format check, but usernames must still be non-empty and unique. For production, prefer a custom restriction that allows only the organization's login characters. This is a user-profile format setting; it is separate from self-service registration and sign-in policies. [Okta username format restrictions](https://help.okta.com/en-us/Content/topics/users-groups-profiles/usgp-create-character-restriction.htm)

For OIM's out-of-the-box Okta connector, when Okta retains its default email-format username requirement, map the connector's **Login** source to the OIM `USR Email` attribute. After changing Okta's username format restriction to allow non-email values, **Login** can map to the OIM source attribute that represents the organization's chosen unique login (for example, `USR Login`). Keep the **Email** mapping pointed at the user's contact email; it can be shared when the Okta username policy permits it.

Okta self-service registration enforces uniqueness for primary email addresses. If identities with shared email are created through OIG provisioning, use that flow and avoid a registration policy that requires each primary email to be unique. [Okta self-service registration](https://help.okta.com/en-us/Content/Topics/users-groups-profiles/usgp-self-service-registration.htm)

## Optional custom authentication

In OIG, set `authenticationType` to `custom` in **Basic Configuration** and enter the fully qualified Java class name in **Advanced Settings → customAuthClassName**. Enter non-secret `name=value` entries in `customAuthConfigParams`. Enter confidential parameters as a JSON object of string values in the encrypted `customAuthSecrets` field in Basic Configuration. The built-in signing key settings apply to `okta_oauth`. Custom mode still requires `orgUrl`.

A custom class must have a public no-argument constructor and implement `org.identityconnectors.okta.OktaAuthenticationProvider` or Oracle Generic REST's `AuthenticationPlugin`. The provider receives `orgUrl`, `authenticationServerUrl`, `aud`, `scope`, and the configured parameters. If `clientId` is set, it also receives `clientId`, `iss`, and `sub`. Explicit parameters override the defaults. The provider returns `Authorization` and optionally `accessTokenValidity` in seconds. With no validity, the connector asks the provider for each request.

For custom authentication deployments, include the provider and its runtime dependencies in the connector bundle's `lib/` directory and use a bundle manifest name of `org.identityconnectors.okta.customauth`. The optional legacy `OAuthAmpsJWT` provider can log confidential values at diagnostic levels. A local test confirmed that detailed tracing printed a synthetic keystore password and bearer token. Disable that tracing on the connector host before using real credentials. Prefer built-in OAuth for new deployments.

## Register a nonproduction OIG Target application

1. Extract the ZIP and copy the extracted package directory into `OIM_HOME/server/ConnectorDefaultDirectory`. In Identity Self Service, open **Manage → Applications → Create → Target**, choose **Connector Package**, and select **Okta Users ICF** for the standard package or **Okta Users ICF Custom Auth** for the optional package. Alternatively, use a configured Java Connector Server with the same bundle.
2. Enter the connection settings and run **Test Connection**. Confirm the resolved bundle name is `org.identityconnectors.okta` or `org.identityconnectors.okta.customauth`, the version is `1.3.0`, and the class is `org.identityconnectors.okta.OktaConnector`.
3. Review form mappings and identity correlation before publishing. The template uses Okta `id` as the account key (`__UID__`) and maps `profile.login` to `__NAME__`. The initial owner correlation compares Okta login to OIG User Login. Adjust that rule if your directory uses a different identifier.
4. Run the Target User Reconciliation job manually before scheduling it. Set a small page size for the first test and confirm that records on subsequent pages, including a deprovisioned account if available, arrive under the right OIG identities. Then create a staged test user, activate it, rename its login, and confirm that reconciliation preserves its account link. [Oracle Application Onboarding](https://docs.oracle.com/en/middleware/idm/identity-governance/14.1.2/omusg/managing-application-onboarding.html)

The target template includes an OIG Groovy provisioning transformation. On account creation, it fills blank Okta Login, First Name, Last Name, Email, Department, and Title fields from the beneficiary's OIG identity; values entered on the provisioning form are preserved. The standalone script is packaged at `scripts/OktaUsers-provisioning.groovy`. This transformation runs before connector provisioning; it does not create classic Design Console prepopulate adapters or populate the visible request form.

If your OIG release requires classic ICF deployment, upload the JAR as an ICF bundle and use the template as a reference for the IT resource, provisioning mappings, and full Search reconciliation job. [Oracle custom connector integration](https://docs.oracle.com/en/middleware/idm/identity-governance/14.1.2/omdev/developing-identity-connectors-using-java.html)

## Add a custom profile field

1. In the Okta Admin Console, go to **Directory → Profile Editor**. Select **Okta** in the profile filters, then click **Profile** for **Okta User (default)** (or **User (default)** if that is the available label).
2. Click **Add Attribute**. Choose a data type (use **string** for connector custom profile fields), enter a display name and a variable name, and optionally add a description, length limits, allowed values, a default, or a required/unique restriction. Save the attribute. The variable name is the profile API property used by the connector. [Okta custom user attributes](https://help.okta.com/oie/en-us/content/Topics/users-groups-profiles/usgp-add-custom-user-attributes.htm)
3. Open a test user's profile and set a value for the new field. For the sandbox test, the variable name is `rabbitCompany`; user `1A2A3A4B` has `rabbitCompany` set to `1A2A3A4B`, confirmed with the tester's `get-user` command.
4. In the OIG Target application under **Advanced Settings**, add the exact Okta variable name as an entry in `customProfileAttributes` (for example, `rabbitCompany`). The connector advertises configured fields in its schema and reads and writes them inside the Okta `profile` object. Add fields through configuration after deploying this release.
5. In the OIG account schema, add a String attribute for this target field. Map it to the intended OIG identity attribute if provisioning should populate it. Enable **Provision Field**, **Recon Field**, or both according to the test. Run the **Form Upgrade Job** before updating existing accounts if you added a provisionable field to an existing application. [Oracle Application Onboarding](https://docs.oracle.com/en/middleware/idm/identity-governance/14.1.2/omusg/managing-application-onboarding.html)

### OIM process-form update steps

For the OIM process form and provisioning Groovy script, use this sequence when adding the corresponding custom attribute:

1. Add the attribute to the process form schema.
2. Set the required options on the schema attribute (for example, whether it is required and provisionable).
3. Add the attribute mapping to the provisioning Groovy script.
4. Apply the changes.
5. Update the process-form version for every process record so it matches the version in the SDK table.
6. Restart OIM; this is recommended.

### OIM sandbox and request-form rollout

After the restart, publish the updated custom attribute through a sandbox and verify both provisioning and reconciliation:

1. In Sysadmin, create a sandbox.
2. Create a new request form for the Okta application. Confirm that the new custom attributes appear on the form.
3. Apply the request-form changes.
4. Publish the sandbox.
5. Open the Okta application instance.
6. Change its form name to the newly created request form.
7. Apply the application-instance changes.
8. Submit and test a provisioning request for the custom attribute.
9. Run reconciliation and confirm that the attribute is returned to OIM.

Configure any production-specific value transformations in OIG. For an optional profile field, an update leaves omitted fields alone and sends JSON `null` when the attribute is explicitly cleared. The list is for optional string attributes. Duplicate names and names that collide with the connector schema are rejected.

## Account behavior

- Create expects `__NAME__`, `firstName`, `lastName`, and `email`. New accounts are staged by default. The connector uses the tenant's standard user profile and enrollment policies.
- Profile updates send only the supplied fields, and an empty optional attribute sends JSON `null` to clear that field. UID lookups use Okta's direct-ID endpoint. The connector reads the supported profile fields, raw Okta status, and `lastUpdated`.
- Disable suspends an active account. Enable unsuspends a suspended account or starts activation for a staged account. Activation may finish asynchronously or require user action. Other state transitions, including reactivating deprovisioned users, require an explicit lifecycle design. Keep lifecycle tasks separate from profile tasks if you need to recover them independently.
- Full reconciliation follows the Users API's next-page links and uses a filter that includes deprovisioned accounts. The template includes a full user reconciliation job and a group entitlement lookup job. The `Groups` child form stores immutable Okta group IDs; provisioning adds and removes memberships to match the submitted selection. The OAuth service app needs `okta.groups.read` and `okta.groups.manage` in addition to the user scopes. Passwords, permanent deletion, delete reconciliation, and incremental synchronization are outside this release. [Okta Users API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/user) · [Okta Groups API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/group) · [Okta User Lifecycle API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/userlifecycle)

### Reconciliation scale and group memberships

The standard full user reconciliation pages through `/api/v1/users`, then calls `/api/v1/users/{id}/groups` for each account to populate its `groups` attribute. Those membership requests are sequential and paginated. At 100,000 users, this is roughly 100,000 additional API requests on top of the user-list requests, so a weekly full reconciliation can take a long time or encounter rate limits. The connector's retry for HTTP 429 is limited; this path is better suited to small or UID-targeted reconciliations than a large full population.

For a large weekly full reconciliation, use a custom scheduled task that first retrieves all managed group memberships with the paginated Groups API and stages `(user ID, group ID)` pairs in a run-specific temporary table. It can then enumerate users and join their group IDs from the staged data without making one membership REST call per user. The custom task must perform or feed the account reconciliation itself: launching the standard Target User Reconciliation after preloading the table still invokes the per-user `/users/{id}/groups` calls. Complete and validate the membership load before reconciling users, deduplicate each user/group pair, and include users with no group memberships. Keep the group lookup reconciliation so OIG also has the group IDs and names. [Okta Groups API](https://developer.okta.com/docs/api/openapi/okta-management/management/tag/group)

The connector translates `__UID__` equality to a direct user lookup, `__NAME__` equality to `profile.login eq "..."`, and `lastUpdated` greater-than filters (or the `updatedAfter` `OperationOption`) to `lastUpdated gt "..."`. When `OperationOptions` omits `groups` from `ATTRS_TO_GET` (as `OktaCustomRecon` and `OktaGroupChangeRecon` do), the connector skips per-user `/api/v1/users/{id}/groups` calls. It also implements `UpdateAttributeValuesOp` so child-form group additions and removals execute as single `PUT`/`DELETE` calls without read-modify-write races.

