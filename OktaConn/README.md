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

Okta's default username format restriction requires email format. To provision identifiers such as `1A2A`, open **Directory → Profile Editor → Okta User (default) → Username → Format restrictions** and select **None** or a custom character restriction. The sandbox currently uses **None**. Usernames must still be non-empty and unique. For production, prefer a custom restriction that allows only the organization's login characters. [Okta username format restrictions](https://help.okta.com/en-us/Content/topics/users-groups-profiles/usgp-create-character-restriction.htm)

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

1. Confirm that the optional String field already exists on the relevant Okta user profile type. Use the API name exactly as defined in Okta, such as `rabbitcompany`. [Okta custom user attributes](https://help.okta.com/en-us/Content/topics/users-groups-profiles/usgp-add-custom-user-attributes.htm)
2. In the OIG Target application under **Advanced Settings**, add that API name as an entry in `customProfileAttributes`. The connector advertises configured fields in its schema and reads and writes them inside the Okta `profile` object. Add fields through configuration after deploying this release.
3. In the OIG account schema, add a String attribute with the same target name. For Rabbit Company, use the display name and identity attribute `RABBITCompany` if you want provisioning from that OIG identity field. Enable **Provision Field**, **Recon Field**, or both based on your mapping. Run the **Form Upgrade Job** before updating existing accounts if you added a provisionable field to an existing application. [Oracle Application Onboarding](https://docs.oracle.com/en/middleware/idm/identity-governance/14.1.2/omusg/managing-application-onboarding.html)

Configure any production-specific value transformations in OIG. For an optional profile field, an update leaves omitted fields alone and sends JSON `null` when the attribute is explicitly cleared. The list is for optional string attributes. Duplicate names and names that collide with the connector schema are rejected.

## Account behavior

- Create expects `__NAME__`, `firstName`, `lastName`, and `email`. New accounts are staged by default. The connector uses the tenant's standard user profile and enrollment policies.
- Profile updates send only the supplied fields, and an empty optional attribute sends JSON `null` to clear that field. UID lookups use Okta's direct-ID endpoint. The connector reads the supported profile fields, raw Okta status, and `lastUpdated`.
- Disable suspends an active account. Enable unsuspends a suspended account or starts activation for a staged account. Activation may finish asynchronously or require user action. Other state transitions, including reactivating deprovisioned users, require an explicit lifecycle design. Keep lifecycle tasks separate from profile tasks if you need to recover them independently.
- Full reconciliation follows the Users API's next-page links and uses a filter that includes deprovisioned accounts. The template includes a full user reconciliation job and a group entitlement lookup job. The `Groups` child form stores immutable Okta group IDs; provisioning adds and removes memberships to match the submitted selection. The OAuth service app needs `okta.groups.read` and `okta.groups.manage` in addition to the user scopes. Passwords, permanent deletion, delete reconciliation, and incremental synchronization are outside this release. [Okta Users API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/user) · [Okta Groups API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/group) · [Okta User Lifecycle API](https://developer.okta.com/docs/api/openapi/okta-management/management/tags/userlifecycle)

