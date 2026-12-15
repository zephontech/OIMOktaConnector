package org.identityconnectors.okta.test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.security.Signature;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.api.APIConfiguration;
import org.identityconnectors.framework.api.ConfigurationProperties;
import org.identityconnectors.framework.api.ConnectorFacade;
import org.identityconnectors.framework.api.ConnectorFacadeFactory;
import org.identityconnectors.framework.api.ConnectorInfo;
import org.identityconnectors.framework.api.ConnectorInfoManagerFactory;
import org.identityconnectors.framework.api.ConnectorKey;
import org.identityconnectors.framework.api.operations.DeleteApiOp;
import org.identityconnectors.framework.api.operations.UpdateApiOp;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorIOException;
import org.identityconnectors.framework.common.objects.Attribute;
import org.identityconnectors.framework.common.objects.AttributeBuilder;
import org.identityconnectors.framework.common.objects.ConnectorObject;
import org.identityconnectors.framework.common.objects.Name;
import org.identityconnectors.framework.common.objects.ObjectClass;
import org.identityconnectors.framework.common.objects.OperationOptions;
import org.identityconnectors.framework.common.objects.OperationOptionsBuilder;
import org.identityconnectors.framework.common.objects.OperationalAttributes;
import org.identityconnectors.framework.common.objects.Uid;
import org.identityconnectors.framework.common.objects.filter.FilterBuilder;

public final class OktaConnectorSmokeTest {
    private static final ObjectClass ACCOUNT = ObjectClass.ACCOUNT;
    private static final String ENABLE = OperationalAttributes.ENABLE_NAME;
    private static final char[] PASSWORD = "test-only".toCharArray();
    private final AtomicReference<Throwable> serverError = new AtomicReference<>();
    private HttpsServer server;
    private String origin;
    private KeyStore store;
    private volatile String login = "user@example.com";
    private volatile String status = "STAGED";
    private volatile String company = "RECON-EXISTING";
    private volatile boolean rejectNextToken;
    private volatile boolean throttleNextList;
    private volatile boolean unsafeNextLink;
    private volatile boolean repeatNextLink;
    private volatile int listCalls;
    private volatile int userGroupsCalls;
    private volatile int groupMutationCalls;
    private volatile String lastUsersQuery;
    private final Set<String> testUserGroups = new HashSet<>();
    private volatile int tokenCalls;
    private volatile int lifecycleCalls;
    private volatile boolean activationPending;
    private volatile String previousAssertion;
    private boolean expectFixtureRefresh;
    private String bundleName;
    private String mode;

    public static void main(String[] args) throws Exception {
        OktaConnectorSmokeTest test = new OktaConnectorSmokeTest();
        test.bundleName = args[2];
        test.mode = args.length > 3 ? args[3] : "built-in";
        test.run(args[0], args[1], args.length > 4 ? args[4] : null);
        System.out.println("Okta connector " + test.mode + " smoke test passed through the Oracle ICF facade.");
    }

    private void run(String jarPath, String keyStorePath, String legacyKeyStore) throws Exception {
        System.setProperty("javax.net.ssl.trustStore", keyStorePath);
        System.setProperty("javax.net.ssl.trustStoreType", "PKCS12");
        System.setProperty("javax.net.ssl.trustStorePassword", new String(PASSWORD));
        startServer(keyStorePath);
        try {
            if (!"built-in".equals(mode)) {
                testCustomAuthentication(jarPath, legacyKeyStore);
                return;
            }
            ConnectorFacade facade = facade(jarPath, keyStorePath);
            check(facade.schema().findObjectClassInfo(ACCOUNT.getObjectClassValue()) != null, "account schema");
            check(facade.schema().findObjectClassInfo(ACCOUNT.getObjectClassValue()).getAttributeInfo().stream()
                    .anyMatch(field -> "rabbitcompany".equals(field.getName()) && String.class.equals(field.getType())
                            && !field.isRequired()), "configured attribute appears in the ICF schema as optional");
            check(!facade.getSupportedOperations().contains(DeleteApiOp.class), "delete is disabled");
            check(facade.getSupportedOperations().contains(UpdateApiOp.class),
                    "incremental group updates are supported");
            facade.test();
            throttleNextList = true;
            List<ConnectorObject> users = search(facade);
            check(users.size() == 2, "two pages reconcile after HTTP 429");
            check(userGroupsCalls == 2, "default search fetches groups per account");

            int groupsBeforeAccountOnly = userGroupsCalls;
            OperationOptions accountOnly = new OperationOptionsBuilder()
                    .setAttributesToGet(Name.NAME, "email", "status", "lastUpdated")
                    .build();
            List<ConnectorObject> withoutGroups = new ArrayList<>();
            facade.search(ACCOUNT, null, withoutGroups::add, accountOnly);
            check(withoutGroups.size() == 2 && userGroupsCalls == groupsBeforeAccountOnly,
                    "omitting groups from ATTRS_TO_GET skips per-user /groups HTTP calls");
            check("RECON-EXISTING".equals(companyValue(users.get(0))), "reconciliation reads the configured attribute");
            check(users.get(1).getAttributeByName("rabbitcompany") == null, "older account can omit a custom field");
            check("DEPROVISIONED".equals(users.get(1).getAttributeByName("status").getValue().get(0)),
                    "deprovisioned user is reconciled");
            int callsBeforeStop = listCalls;
            facade.search(ACCOUNT, null, user -> false, null);
            check(listCalls == callsBeforeStop + 1, "early stop prevents fetching the second page");

            List<ConnectorObject> selected = new ArrayList<>();
            facade.search(ACCOUNT, FilterBuilder.equalTo(AttributeBuilder.build("email", "old@example.com")),
                    selected::add, null);
            check(selected.size() == 1 && "00uOld".equals(selected.get(0).getUid().getUidValue()), "account filter");

            List<ConnectorObject> byLogin = new ArrayList<>();
            facade.search(ACCOUNT, FilterBuilder.equalTo(new Name("old@example.com")), byLogin::add, accountOnly);
            check(byLogin.size() == 1 && "00uOld".equals(byLogin.get(0).getUid().getUidValue())
                    && lastUsersQuery != null && lastUsersQuery.contains("profile.login eq \"old@example.com\""),
                    "Name equality filter pushes profile.login eq query to Okta");

            List<ConnectorObject> incremental = new ArrayList<>();
            facade.search(ACCOUNT,
                    FilterBuilder.greaterThan(AttributeBuilder.build("lastUpdated", "2025-12-31T00:00:00.000Z")),
                    incremental::add, accountOnly);
            check(incremental.size() == 1 && lastUsersQuery != null
                    && lastUsersQuery.contains("lastUpdated gt \"2025-12-31T00:00:00.000Z\""),
                    "lastUpdated GreaterThanFilter pushes server-side filter to Okta");

            OperationOptions withUpdatedAfter = new OperationOptionsBuilder()
                    .setAttributesToGet(Name.NAME, "email", "status", "lastUpdated")
                    .setOption("updatedAfter", 1767139200000L) // 2025-12-31T00:00:00.000Z
                    .build();
            List<ConnectorObject> incrementalByOption = new ArrayList<>();
            facade.search(ACCOUNT, null, incrementalByOption::add, withUpdatedAfter);
            check(incrementalByOption.size() == 1 && lastUsersQuery != null
                    && lastUsersQuery.contains("lastUpdated gt \"2025-12-31T00:00:00.000Z\""),
                    "updatedAfter OperationOption pushes server-side filter to Okta");

            Uid uid = facade.create(ACCOUNT, attributes(new Name(login), AttributeBuilder.build("firstName", "Test"),
                    AttributeBuilder.build("lastName", "Account"), AttributeBuilder.build("email", login),
                    AttributeBuilder.build(ENABLE, false),
                    AttributeBuilder.build("rabbitcompany", "CREATED")), null);
            check("00uTest".equals(uid.getUidValue()), "create returns immutable UID");
            check("CREATED".equals(companyValue(facade.getObject(ACCOUNT, uid, null))), "created custom value is readable");
            check(facade.getObject(ACCOUNT, new Uid("missing"), null) == null, "missing account lookup");

            rejectNextToken = true;
            facade.update(ACCOUNT, uid, attributes(new Name("renamed@example.com"),
                    AttributeBuilder.build("department"), AttributeBuilder.build("rabbitcompany", "UPDATED")), null);
            int listCallsBeforeGet = listCalls;
            ConnectorObject renamed = facade.getObject(ACCOUNT, uid, null);
            check("renamed@example.com".equals(renamed.getName().getNameValue()), "renamed account retains its UID");
            check(listCalls == listCallsBeforeGet, "UID lookup skipped the list endpoint");
            check("UPDATED".equals(companyValue(renamed)), "partial update writes the configured profile attribute");
            facade.update(ACCOUNT, uid, attributes(AttributeBuilder.build("rabbitcompany")), null);
            check(facade.getObject(ACCOUNT, uid, null).getAttributeByName("rabbitcompany") == null,
                    "explicit null clears the configured optional profile field");
            check(tokenCalls == 2, "token is cached and refreshed after HTTP 401");

            facade.update(ACCOUNT, uid, attributes(AttributeBuilder.build(ENABLE, true)), null);
            facade.update(ACCOUNT, uid, attributes(AttributeBuilder.build(ENABLE, false)), null);
            facade.update(ACCOUNT, uid, attributes(AttributeBuilder.build(ENABLE, false)), null);
            facade.update(ACCOUNT, uid, attributes(AttributeBuilder.build(ENABLE, true)), null);
            check("ACTIVE".equals(status) && lifecycleCalls == 3, "staged activation and reversible suspend/unsuspend");
            activationPending = true;
            facade.update(ACCOUNT, uid, attributes(AttributeBuilder.build(ENABLE, true)), null);
            check(lifecycleCalls == 3, "an activation already in progress is not repeated");
            activationPending = false;

            int groupsBeforeDelta = userGroupsCalls;
            facade.addAttributeValues(ACCOUNT, uid, attributes(AttributeBuilder.build("groups", "00gAlpha")), null);
            check(testUserGroups.contains("00gAlpha") && groupMutationCalls == 1 && userGroupsCalls == groupsBeforeDelta,
                    "addAttributeValues calls PUT directly without reading current groups");
            facade.removeAttributeValues(ACCOUNT, uid, attributes(AttributeBuilder.build("groups", "00gAlpha")), null);
            check(!testUserGroups.contains("00gAlpha") && groupMutationCalls == 2 && userGroupsCalls == groupsBeforeDelta,
                    "removeAttributeValues calls DELETE directly without reading current groups");

            unsafeNextLink = true;
            expectPagingFailure(facade, "outside the current API endpoint");
            unsafeNextLink = false;
            repeatNextLink = true;
            expectPagingFailure(facade, "repeated Users API pagination link");
            check(serverError.get() == null, "mock server checked every request");
        } catch (RuntimeException | AssertionError failure) {
            if (serverError.get() != null) {
                failure.addSuppressed(serverError.get());
            }
            throw failure;
        } finally {
            server.stop(0);
            ConnectorFacadeFactory.getInstance().dispose();
        }
    }

    private void testCustomAuthentication(String jarPath, String legacyKeyStore) throws IOException {
        APIConfiguration config = configuration(jarPath);
        ConfigurationProperties properties = config.getConfigurationProperties();
        properties.setPropertyValue("authenticationType", "custom");
        if ("fixture".equals(mode)) {
            expectBadConfiguration(config, "customAuthClassName");
            properties.setPropertyValue("customAuthClassName", "org.identityconnectors.okta.fixture.DoesNotExist");
            expectBadConfiguration(config, "Could not load");
            properties.setPropertyValue("customAuthClassName", "org.identityconnectors.okta.fixture.OktaAuthFixture");
            properties.setPropertyValue("customAuthSecrets", new GuardedString("{\"testSecret\":\"test-value\"}".toCharArray()));
            properties.setPropertyValue("customAuthConfigParams", new String[]{"testSetting=key=value"});
        } else {
            properties.setPropertyValue("customAuthClassName", "org.identityconnectors.restcommon.auth.impl.OAuthAmpsJWT");
            properties.setPropertyValue("clientId", "test-client");
            properties.setPropertyValue("customAuthConfigParams", new String[]{
                "privateKeyLocation=" + legacyKeyStore, "privateKeyFormat=PKCS12", "signatureAlgorithm=RS256",
                "tokenLifespan=2"
            });
            properties.setPropertyValue("customAuthSecrets", new GuardedString("{\"privateKeySecret\":\"test-only\"}".toCharArray()));
        }
        ConnectorFacade facade = ConnectorFacadeFactory.getInstance().newInstance(config);
        facade.test();
        check(search(facade).size() == 2, "custom provider works through multiple pages");
        rejectNextToken = true;
        facade.test();
        if ("fixture".equals(mode)) {
            check(tokenCalls == 0, "custom authentication bypasses the built-in token exchange");
        } else {
            check(tokenCalls == 2, "legacy provider obtains and refreshes its token");
        }
        check(serverError.get() == null, "mock server checked every custom request");
    }

    private static void expectBadConfiguration(APIConfiguration config, String message) {
        try {
            ConnectorFacadeFactory.getInstance().newInstance(config).test();
            throw new AssertionError("custom authentication should reject invalid configuration");
        } catch (ConfigurationException expected) {
            check(expected.getMessage().contains(message), "incorrect authentication configuration error");
        }
    }

    private ConnectorFacade facade(String jarPath, String keyStorePath) throws IOException {
        APIConfiguration config = configuration(jarPath);
        ConfigurationProperties properties = config.getConfigurationProperties();
        properties.setPropertyValue("customProfileAttributes", new String[]{"rabbitcompany"});
        properties.setPropertyValue("clientId", "test-client");
        properties.setPropertyValue("keyId", "test-kid");
        properties.setPropertyValue("keyStorePath", keyStorePath);
        properties.setPropertyValue("keyAlias", "test");
        properties.setPropertyValue("keyStorePassword", new GuardedString(PASSWORD));
        return ConnectorFacadeFactory.getInstance().newInstance(config);
    }

    private APIConfiguration configuration(String jarPath) throws IOException {
        ConnectorInfo info = ConnectorInfoManagerFactory.getInstance().getLocalManager(Paths.get(jarPath).toUri().toURL())
                .findConnectorInfo(new ConnectorKey(bundleName, "1.3.0",
                        "org.identityconnectors.okta.OktaConnector"));
        check(info != null, "bundled connector can be discovered");
        APIConfiguration config = info.createDefaultAPIConfiguration();
        config.setProducerBufferSize(0);
        ConfigurationProperties properties = config.getConfigurationProperties();
        properties.setPropertyValue("orgUrl", origin);
        properties.setPropertyValue("pageSize", 1);
        return config;
    }

    private static List<ConnectorObject> search(ConnectorFacade facade) {
        List<ConnectorObject> users = new ArrayList<>();
        facade.search(ACCOUNT, null, users::add, null);
        return users;
    }

    private static void expectPagingFailure(ConnectorFacade facade, String message) {
        try {
            search(facade);
            throw new AssertionError("search must fail for an invalid next-page link");
        } catch (ConnectorIOException expected) {
            check(expected.getMessage().contains(message), "incorrect paging error: " + expected.getMessage());
        }
    }

    private void startServer(String keyStorePath) throws Exception {
        store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(Paths.get(keyStorePath))) {
            store.load(input, PASSWORD);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASSWORD);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        origin = "https://localhost:" + server.getAddress().getPort();
        server.createContext("/", this::route);
        server.start();
    }

    private void route(HttpExchange request) throws IOException {
        try {
            String path = request.getRequestURI().getPath();
            if ("/oauth2/v1/token".equals(path)) {
                token(request);
            } else {
                String authorization = request.getRequestHeaders().getFirst("Authorization");
                if ("fixture".equals(mode)) {
                    check((expectFixtureRefresh ? "Bearer fixture-2" : "Bearer fixture-1").equals(authorization),
                            "custom authorization was cached and refreshed");
                } else {
                    check(("Bearer test-token-" + tokenCalls).equals(authorization), "bearer token");
                }
                if (rejectNextToken) {
                    rejectNextToken = false;
                    expectFixtureRefresh = true;
                    reply(request, 401, "{\"errorCode\":\"E0000011\"}");
                } else if ("/api/v1/users".equals(path)) {
                    users(request);
                } else if ("/api/v1/users/00uTest".equals(path)) {
                    user(request);
                } else if ("/api/v1/users/missing".equals(path)) {
                    reply(request, 404, "{}");
                } else if (path.startsWith("/api/v1/users/") && path.endsWith("/groups")) {
                    userGroupsCalls++;
                    reply(request, 200, "[]");
                } else if (path.startsWith("/api/v1/groups/") && path.contains("/users/")) {
                    groupMembership(request, path);
                } else if (path.startsWith("/api/v1/users/00uTest/lifecycle/")) {
                    lifecycle(request, path.substring(path.lastIndexOf('/') + 1));
                } else {
                    throw new AssertionError("Unexpected path " + path);
                }
            }
        } catch (Exception | AssertionError failure) {
            serverError.compareAndSet(null, failure);
            reply(request, 500, "{}");
        } finally {
            request.close();
        }
    }

    private void token(HttpExchange request) throws Exception {
        check("POST".equals(request.getRequestMethod()), "token method");
        String body = URLDecoder.decode(read(request.getRequestBody()), "UTF-8");
        check(body.contains("grant_type=client_credentials&"), "client credentials grant");
        check(body.contains("scope=okta.users.read okta.users.manage okta.groups.read okta.groups.manage"), "requested scopes");
        check(body.contains("client_assertion_type=urn:ietf:params:oauth:client-assertion-type:jwt-bearer"), "assertion type");
        String assertion = body.substring(body.indexOf("&client_assertion=") + "&client_assertion=".length());
        if (!"legacy".equals(mode)) {
            check(!assertion.equals(previousAssertion), "fresh assertion on each token exchange");
        }
        previousAssertion = assertion;
        String[] parts = assertion.split("\\.");
        check(parts.length == 3, "signed JWT");
        Base64.Decoder base64 = Base64.getUrlDecoder();
        String header = new String(base64.decode(parts[0]), StandardCharsets.UTF_8).replaceAll("\\s+", "");
        String claims = new String(base64.decode(parts[1]), StandardCharsets.UTF_8).replaceAll("\\s+", "");
        check(header.contains("\"alg\":\"RS256\"")
                && ("legacy".equals(mode) || header.contains("\"kid\":\"test-kid\"")), "JWT headers");
        check(claims.contains("\"aud\":\"" + origin + "/oauth2/v1/token\"")
                && claims.contains("\"iss\":\"test-client\"") && claims.contains("\"sub\":\"test-client\""), "JWT claims");
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(store.getCertificate("test"));
        signature.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        check(signature.verify(base64.decode(parts[2])), "JWT signature");
        tokenCalls++;
        reply(request, 200, "{\"access_token\":\"test-token-" + tokenCalls + "\",\"expires_in\":3600}");
    }

    private void users(HttpExchange request) throws IOException {
        if ("POST".equals(request.getRequestMethod())) {
            String body = read(request.getRequestBody());
            check("activate=false".equals(request.getRequestURI().getQuery()), "new users are staged");
            check(body.contains("\"profile\":{") && body.contains("\"login\":\"" + login + "\"")
                    && body.contains("\"firstName\":\"Test\"")
                    && body.contains("\"rabbitcompany\":\"CREATED\""), "nested create payload");
            company = "CREATED";
            reply(request, 200, userJson("00uTest", login, status));
            return;
        }
        check("GET".equals(request.getRequestMethod()), "list method");
        listCalls++;
        if (throttleNextList) {
            throttleNextList = false;
            request.getResponseHeaders().add("X-Rate-Limit-Reset", Long.toString(Instant.now().getEpochSecond()));
            reply(request, 429, "{}");
            return;
        }
        String query = URLDecoder.decode(request.getRequestURI().getRawQuery(), "UTF-8");
        lastUsersQuery = query;
        if (query.contains("profile.login eq \"old@example.com\"")) {
            reply(request, 200, "[" + userJson("00uOld", "old@example.com", "DEPROVISIONED") + "]");
            return;
        }
        if (query.contains("lastUpdated gt \"2025-12-31T00:00:00.000Z\"")) {
            reply(request, 200, "[" + userJson("00uTest", login, status) + "]");
            return;
        }
        if (query.contains("after=page2")) {
            reply(request, 200, "[" + userJson("00uOld", "old@example.com", "DEPROVISIONED") + "]");
            return;
        }
        check(query.contains("limit=1") && query.contains("filter=lastUpdated gt"), "full reconciliation query");
        String self = origin + request.getRequestURI().toASCIIString();
        String next = unsafeNextLink ? "https://elsewhere.invalid/api/v1/users?after=page2"
                : repeatNextLink ? self : "?limit=1&after=page2";
        request.getResponseHeaders().add("Link", "<" + self + ">; rel=\"self\", <" + next + ">; rel=\"next\"");
        reply(request, 200, "[" + userJson("00uTest", login, status) + "]");
    }

    private void user(HttpExchange request) throws IOException {
        if ("POST".equals(request.getRequestMethod())) {
            String body = read(request.getRequestBody());
            if ("{\"profile\":{\"rabbitcompany\":null}}".equals(body)) {
                company = null;
            } else {
                check(body.contains("\"profile\":{") && body.contains("\"login\":\"renamed@example.com\"")
                        && body.contains("\"department\":null") && body.contains("\"rabbitcompany\":\"UPDATED\"")
                        && !body.contains("\"email\""), "partial update payload");
                login = "renamed@example.com";
                company = "UPDATED";
            }
        }
        String user = userJson("00uTest", login, activationPending ? "STAGED" : status);
        if (activationPending) {
            user = "{\"transitioningToStatus\":\"ACTIVE\"," + user.substring(1);
        }
        reply(request, 200, user);
    }

    private void lifecycle(HttpExchange request, String action) throws IOException {
        check("POST".equals(request.getRequestMethod()), "lifecycle method");
        lifecycleCalls++;
        if ("activate".equals(action) && "STAGED".equals(status)) {
            check("sendEmail=true".equals(request.getRequestURI().getQuery()), "activation emails");
            status = "ACTIVE";
        } else if ("suspend".equals(action) && "ACTIVE".equals(status)) {
            status = "SUSPENDED";
        } else if ("unsuspend".equals(action) && "SUSPENDED".equals(status)) {
            status = "ACTIVE";
        } else {
            throw new AssertionError("Invalid lifecycle transition");
        }
        reply(request, 200, "{}");
    }

    private void groupMembership(HttpExchange request, String path) throws IOException {
        String[] segments = path.split("/");
        String groupId = segments[4];
        String userId = segments[6];
        check("00uTest".equals(userId), "group membership user ID");
        groupMutationCalls++;
        if ("PUT".equals(request.getRequestMethod())) {
            testUserGroups.add(groupId);
            reply(request, 204, "");
        } else if ("DELETE".equals(request.getRequestMethod())) {
            testUserGroups.remove(groupId);
            reply(request, 204, "");
        } else {
            throw new AssertionError("Invalid group membership method " + request.getRequestMethod());
        }
    }

    private static Object companyValue(ConnectorObject user) {
        Attribute attribute = user.getAttributeByName("rabbitcompany");
        return attribute == null ? null : attribute.getValue().get(0);
    }

    private String userJson(String id, String login, String status) {
        String customProfile = "00uTest".equals(id)
                ? ",\"rabbitcompany\":" + (company == null ? "null" : "\"" + company + "\"") : "";
        return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"lastUpdated\":\"2026-01-01T00:00:00.000Z\","
                + "\"profile\":{\"login\":\"" + login + "\",\"email\":\"" + login + "\"" + customProfile + "}}";
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            output.write(buffer, 0, count);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void reply(HttpExchange request, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (status == 204) {
            request.sendResponseHeaders(status, -1);
            return;
        }
        request.getResponseHeaders().add("Content-Type", "application/json");
        request.sendResponseHeaders(status, bytes.length);
        try (OutputStream stream = request.getResponseBody()) {
            stream.write(bytes);
        }
    }

    private static Set<Attribute> attributes(Attribute... values) {
        return new HashSet<>(Arrays.asList(values));
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }
}
