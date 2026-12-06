# OktaTester

Standalone Java 8 command-line project for exercising the Okta User and Group APIs with the same authentication modes as the Okta ICF connector.

## Build

From this directory, build the standalone runnable JAR with Maven:

```powershell
mvn -DskipTests package
```

This creates `target/okta-tester-1.0.0.jar` with Jackson included.

## Configure built-in OAuth

Copy `config.example.properties` to `config.properties`, then set the Okta org URL, API Services client ID, registered JWK key ID, PKCS12 path, and key alias. Set the keystore password in the named environment variable instead of putting it in the properties file:

```powershell
$env:OKTA_KEYSTORE_PASSWORD = '...'
```

The scopes default to the connector's user and group scopes. The API Services app also needs an admin role with access to the users and Okta groups being managed.

## Commands

```powershell
java -jar target/okta-tester-1.0.0.jar --config config.properties get-user --user 00u123
java -jar target/okta-tester-1.0.0.jar --config config.properties create-user --login test.user@example.com --first-name Test --last-name User --email test.user@example.com
java -jar target/okta-tester-1.0.0.jar --config config.properties create-group --name "Engineering" --description "Engineering team"
java -jar target/okta-tester-1.0.0.jar --config config.properties add-group --user 00u123 --group 00g123
java -jar target/okta-tester-1.0.0.jar --config config.properties remove-group --user 00u123 --group 00g123
java -jar target/okta-tester-1.0.0.jar --config config.properties delete-user --user 00u123
```

`create-user` creates a staged account (`activate=false`). `create-group` creates an Okta group with a required name and optional description; it does not modify any user's membership. The membership commands take immutable Okta IDs. `delete-user` calls Okta's permanent delete endpoint; the user must already have `DEPROVISIONED` status. Permanent deletion cannot be undone. [Okta Groups API](https://developer.okta.com/docs/api/openapi/okta-management/management/tag/group) · [Okta Delete User API](https://developer.okta.com/docs/api/openapi/okta-management/management/tag/user).

## Custom authentication

Set `authenticationType=custom`, set `customAuthClassName`, and provide the provider and dependencies in `customAuthClasspath` (use the platform path separator). Provider arguments use `customAuth.param.<name>=<value>`. Put secret values in a JSON object stored in an environment variable named by `customAuthSecretsEnv`. The provider is called through the same `getAuthHeaders(Map)` contract and receives `orgUrl`, `authenticationServerUrl`, `aud`, `scope`, and optional client ID fields, plus configured parameters and secrets.
