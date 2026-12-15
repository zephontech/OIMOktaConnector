package org.identityconnectors.okta;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorException;
import org.identityconnectors.framework.common.exceptions.ConnectorIOException;
import org.identityconnectors.framework.common.exceptions.InvalidCredentialException;
import org.identityconnectors.framework.common.exceptions.PermissionDeniedException;
import org.identityconnectors.framework.common.exceptions.UnknownUidException;

final class OktaClient {
    static final String USERS = "/api/v1/users";
    static final String GROUPS = "/api/v1/groups";
    static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    private static final Pattern LINK = Pattern.compile("(?:^|,)\\s*<([^>]+)>\\s*([^<]*?)(?=,\\s*<|$)");
    private static final Pattern REL = Pattern.compile("(?i)(?:^|;)\\s*rel\\s*=\\s*(?:\"([^\"]+)\"|([^;,\\s]+))");
    private static final Pattern SAFE_ERROR_VALUE = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024;

    private final OktaConfiguration configuration;
    private final URI org;
    private final URI tokenEndpoint;
    private final RSAPrivateKey signingKey;
    private final CustomAuthentication customAuthentication;
    private Token token;

    OktaClient(OktaConfiguration configuration) {
        this.configuration = configuration;
        org = URI.create(configuration.getOrgUrl());
        tokenEndpoint = org.resolve("/oauth2/v1/token");
        if (OktaConfiguration.CUSTOM.equals(configuration.getAuthenticationType())) {
            customAuthentication = new CustomAuthentication(configuration, org, tokenEndpoint);
            signingKey = null;
        } else {
            customAuthentication = null;
            signingKey = loadSigningKey(configuration);
        }
    }

    private static RSAPrivateKey loadSigningKey(OktaConfiguration configuration) {
        RSAPrivateKey[] loaded = new RSAPrivateKey[1];
        configuration.getKeyStorePassword().access(password -> {
            try (InputStream input = Files.newInputStream(Paths.get(configuration.getKeyStorePath()))) {
                KeyStore store = KeyStore.getInstance("PKCS12");
                store.load(input, password);
                Key key = store.getKey(configuration.getKeyAlias(), password);
                if (!(key instanceof RSAPrivateKey) || ((RSAPrivateKey) key).getModulus().bitLength() < 2048) {
                    throw new ConfigurationException("keyAlias must reference an RSA private key of at least 2048 bits.");
                }
                loaded[0] = (RSAPrivateKey) key;
            } catch (IOException | GeneralSecurityException e) {
                throw new ConfigurationException("Could not read the configured PKCS12 keystore and key alias.");
            }
        });
        return loaded[0];
    }

    URI usersPage(int size) {
        // A Users API filter includes DEPROVISIONED records. Every Okta user has a lastUpdated timestamp.
        return usersFilteredPage(size, "lastUpdated gt \"1970-01-01T00:00:00.000Z\"");
    }

    URI usersFilteredPage(int size, String filterExpression) {
        return org.resolve(USERS + "?limit=" + size + "&filter=" + encode(filterExpression));
    }

    static String quoteFilterString(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid Okta filter value.", e);
        }
    }

    URI groupsPage(int size) {
        return org.resolve(GROUPS + "?limit=" + size);
    }

    URI userGroupsPage(String uid, int size) {
        return org.resolve(USERS + "/" + safeId(uid) + "/groups?limit=" + size);
    }

    URI nextPage(URI current, Response response) {
        for (String header : response.headers("Link")) {
            Matcher links = LINK.matcher(header);
            while (links.find()) {
                Matcher relation = REL.matcher(links.group(2));
                if (relation.find()) {
                    String value = relation.group(1) == null ? relation.group(2) : relation.group(1);
                    for (String name : value.split("\\s+")) {
                        if ("next".equalsIgnoreCase(name)) {
                            return validateNext(current, links.group(1), current.getRawPath());
                        }
                    }
                }
            }
        }
        return null;
    }

    private URI validateNext(URI current, String link, String allowedPath) {
        try {
            URI next = current.resolve(link.startsWith("?") ? current.getRawPath() + link : link);
            if (!"https".equalsIgnoreCase(next.getScheme()) || !org.getHost().equalsIgnoreCase(next.getHost())
                    || httpsPort(next) != httpsPort(org) || next.getRawUserInfo() != null
                    || next.getRawFragment() != null || !allowedPath.equals(next.getRawPath())) {
                throw new IllegalArgumentException();
            }
            return next;
        } catch (IllegalArgumentException e) {
            throw new ConnectorIOException("Okta returned a next-page URL outside the current API endpoint.");
        }
    }

    JsonNode findUser(String uid) {
        Response response = call("GET", userUrl(uid), null);
        return response.status == 404 ? null : json(requireSuccess(response, "retrieve user"));
    }

    JsonNode createUser(ObjectNode profile, boolean activate) {
        ObjectNode payload = JSON.createObjectNode().set("profile", profile);
        return json(requireSuccess(call("POST", org.resolve(USERS + "?activate=" + activate), payload), "create user"));
    }

    void updateUser(String uid, ObjectNode profile) {
        ObjectNode payload = JSON.createObjectNode().set("profile", profile);
        requireUserSuccess(call("POST", userUrl(uid), payload), "update user");
    }

    void lifecycle(String uid, String action) {
        String path = userUrl(uid).getRawPath() + "/lifecycle/" + action;
        if ("activate".equals(action)) {
            path += "?sendEmail=" + configuration.getSendActivationEmail();
        }
        requireUserSuccess(call("POST", org.resolve(path), null), action + " user");
    }

    Response listGroups(URI page) {
        return requireSuccess(call("GET", page, null), "list groups");
    }

    JsonNode userGroups(String uid) {
        URI page = userGroupsPage(uid, configuration.getPageSize());
        Set<URI> visited = new java.util.HashSet<>();
        ArrayNode groups = JSON.createArrayNode();
        while (page != null) {
            if (!visited.add(page)) {
                throw new ConnectorIOException("Okta returned a repeated user groups pagination link.");
            }
            Response response = requireSuccess(call("GET", page, null), "list user groups");
            JsonNode current = json(response);
            if (!current.isArray()) {
                throw new ConnectorIOException("Okta returned an unexpected user groups response.");
            }
            groups.addAll((ArrayNode) current);
            page = nextPage(page, response);
        }
        return groups;
    }

    JsonNode findGroup(String groupId) {
        Response response = call("GET", org.resolve(GROUPS + "/" + safeId(groupId)), null);
        return response.status == 404 ? null : json(requireSuccess(response, "retrieve group"));
    }

    void addUserToGroup(String groupId, String uid) {
        requireUserSuccess(call("PUT", org.resolve(GROUPS + "/" + safeId(groupId) + "/users/" + safeId(uid)), null),
                "add user to group");
    }

    void removeUserFromGroup(String groupId, String uid) {
        requireUserSuccess(call("DELETE", org.resolve(GROUPS + "/" + safeId(groupId) + "/users/" + safeId(uid)), null),
                "remove user from group");
    }

    Response list(URI page) {
        return requireSuccess(call("GET", page, null), "list users");
    }

    private URI userUrl(String uid) {
        return org.resolve(USERS + "/" + safeId(uid));
    }

    private static String safeId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("The identifier must be an immutable Okta ID.");
        }
        return id;
    }

    private Response call(String method, URI uri, ObjectNode payload) {
        byte[] requestBody = payload == null ? null : jsonBytes(payload);
        Token current = accessToken();
        Response response = send(method, uri, "application/json", requestBody, current.authorization);
        if (response.status == 401) {
            invalidate(current);
            current = accessToken();
            response = send(method, uri, "application/json", requestBody, current.authorization);
        }
        if ("GET".equals(method)) {
            for (int retry = 0; retry < 2 && response.status == 429; retry++) {
                if (!waitForRateLimit(response, retry)) {
                    break;
                }
                current = accessToken();
                response = send(method, uri, "application/json", null, current.authorization);
            }
        }
        return response;
    }

    private synchronized Token accessToken() {
        long now = Instant.now().getEpochSecond();
        if (token != null && now < token.refreshAt) {
            return token;
        }
        if (customAuthentication != null) {
            token = customToken(now, customAuthentication.authorization());
            return token;
        }
        String form = "grant_type=client_credentials&scope=" + encode(configuration.getScopes().trim())
                + "&client_assertion_type=" + encode(ASSERTION_TYPE)
                + "&client_assertion=" + encode(assertion(now));
        Response response = send("POST", tokenEndpoint, "application/x-www-form-urlencoded",
                form.getBytes(StandardCharsets.UTF_8), null);
        JsonNode result = json(requireSuccess(response, "obtain OAuth token"));
        JsonNode value = result.path("access_token");
        JsonNode expiresIn = result.path("expires_in");
        if (!value.isTextual() || value.textValue().isEmpty() || !expiresIn.isIntegralNumber()
                || !expiresIn.canConvertToInt() || expiresIn.intValue() <= 0) {
            throw new ConnectorIOException("Okta returned an incomplete OAuth token response.");
        }
        int lifetime = expiresIn.intValue();
        token = new Token("Bearer " + value.textValue(), refreshAt(now, lifetime));
        return token;
    }

    private static Token customToken(long now, Map<?, ?> headers) {
        String authorization = null;
        long lifetime = 0;
        if (headers != null) {
            for (Map.Entry<?, ?> entry : headers.entrySet()) {
                if (entry.getKey() instanceof String && "Authorization".equalsIgnoreCase((String) entry.getKey())) {
                    if (authorization != null || !(entry.getValue() instanceof String)) {
                        throw new InvalidCredentialException("The custom provider returned an invalid Authorization header.");
                    }
                    authorization = (String) entry.getValue();
                }
            }
            Object validity = headers.get("accessTokenValidity");
            if (validity instanceof String || validity instanceof Number) {
                try {
                    lifetime = Math.max(0, Long.parseLong(validity.toString()));
                } catch (NumberFormatException e) {
                    throw new InvalidCredentialException("The custom provider returned an invalid accessTokenValidity.");
                }
                if (lifetime > Integer.MAX_VALUE) {
                    throw new InvalidCredentialException("The custom provider returned an invalid accessTokenValidity.");
                }
            } else if (validity != null) {
                throw new InvalidCredentialException("The custom provider returned an invalid accessTokenValidity.");
            }
        }
        if (authorization == null || !authorization.matches("[A-Za-z][A-Za-z0-9_-]* [!-~]+(?: [!-~]+)*")) {
            throw new InvalidCredentialException("The custom provider must return a valid Authorization header.");
        }
        return new Token(authorization, refreshAt(now, lifetime));
    }

    private static long refreshAt(long now, long lifetime) {
        return now + lifetime - Math.min(30, lifetime / 2);
    }

    private synchronized void invalidate(Token rejected) {
        if (token == rejected) {
            token = null;
        }
    }

    private String assertion(long now) {
        ObjectNode header = JSON.createObjectNode().put("alg", "RS256").put("kid", configuration.getKeyId()).put("typ", "JWT");
        ObjectNode claims = JSON.createObjectNode().put("iss", configuration.getClientId())
                .put("sub", configuration.getClientId()).put("aud", tokenEndpoint.toString())
                .put("iat", now).put("exp", now + 120).put("jti", UUID.randomUUID().toString());
        String input = BASE64.encodeToString(jsonBytes(header)) + "." + BASE64.encodeToString(jsonBytes(claims));
        try {
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(signingKey);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + BASE64.encodeToString(signature.sign());
        } catch (GeneralSecurityException e) {
            throw new ConfigurationException("Could not sign an Okta OAuth client assertion.", e);
        }
    }

    private Response send(String method, URI uri, String contentType, byte[] body, String authorization) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) uri.toURL().openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(configuration.getTimeoutMillis());
            connection.setReadTimeout(configuration.getTimeoutMillis());
            connection.setRequestMethod(method);
            connection.setRequestProperty("Accept", "application/json");
            if (authorization != null) {
                connection.setRequestProperty("Authorization", authorization);
            }
            if ("POST".equals(method) || "PUT".equals(method)) {
                byte[] bytes = body == null ? new byte[0] : body;
                connection.setRequestProperty("Content-Type", contentType);
                connection.setDoOutput(true);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) {
                    output.write(bytes);
                }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            return new Response(status, connection.getHeaderFields(), readBody(stream));
        } catch (IOException e) {
            throw new ConnectorIOException("HTTPS communication with Okta failed during " + method + ".", e);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static byte[] readBody(InputStream stream) throws IOException {
        if (stream == null) {
            return new byte[0];
        }
        try (InputStream input = stream; ByteArrayOutputStream body = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (body.size() + count > MAX_RESPONSE_BYTES) {
                    throw new IOException("Okta response exceeds 10 MiB.");
                }
                body.write(buffer, 0, count);
            }
            return body.toByteArray();
        }
    }

    private static boolean waitForRateLimit(Response response, int retry) {
        long delay = retry + 1;
        String reset = response.firstHeader("X-Rate-Limit-Reset");
        if (reset != null) {
            try {
                long resetAt = Long.parseLong(reset);
                long now = Instant.now().getEpochSecond();
                if (resetAt > now + 29) {
                    return false;
                }
                delay = Math.max(delay, resetAt <= now ? 1 : resetAt - now + 1);
            } catch (NumberFormatException ignored) {
                // A missing or malformed reset header falls back to a short delay.
            }
        }
        try {
            Thread.sleep(delay * 1000);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectorIOException("Interrupted while waiting for the Okta rate limit to reset.", e);
        }
    }

    private static void requireUserSuccess(Response response, String action) {
        if (response.status == 404) {
            throw new UnknownUidException(errorMessage(response, action));
        }
        requireSuccess(response, action);
    }

    private static Response requireSuccess(Response response, String action) {
        if (response.status >= 200 && response.status < 300) {
            return response;
        }
        String message = errorMessage(response, action);
        if (response.status == 401) {
            throw new InvalidCredentialException(message);
        }
        if (response.status == 403) {
            throw new PermissionDeniedException(message);
        }
        if (response.status == 429 || response.status >= 500) {
            throw new ConnectorIOException(message);
        }
        throw new ConnectorException(message);
    }

    private static String errorMessage(Response response, String action) {
        StringBuilder message = new StringBuilder("Okta could not ").append(action).append(" (HTTP ").append(response.status);
        try {
            JsonNode error = JSON.readTree(response.body);
            if (error != null) {
                String code = error.path("errorCode").asText(error.path("error").asText(""));
                if (SAFE_ERROR_VALUE.matcher(code).matches()) {
                    message.append(", ").append(code);
                }
                appendErrorDetail(message, "detail", error.path("errorSummary"));
                JsonNode causes = error.path("errorCauses");
                if (causes.isArray()) {
                    for (JsonNode cause : causes) {
                        appendErrorDetail(message, "cause", cause.path("errorSummary"));
                    }
                }
            }
        } catch (IOException ignored) {
            // Error bodies may be empty or non-JSON.
        }
        String requestId = response.firstHeader("X-Okta-Request-Id");
        if (requestId != null && SAFE_ERROR_VALUE.matcher(requestId).matches()) {
            message.append(", request ").append(requestId);
        }
        return message.append(").").toString();
    }

    private static void appendErrorDetail(StringBuilder message, String label, JsonNode value) {
        if (!value.isTextual()) {
            return;
        }
        String detail = value.textValue();
        if (detail == null || detail.trim().isEmpty()) {
            return;
        }
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < detail.length() && safe.length() < 512; i++) {
            char character = detail.charAt(i);
            safe.append(Character.isISOControl(character) ? ' ' : character);
        }
        message.append(", ").append(label).append(": ").append(safe.toString().trim());
    }

    static JsonNode json(Response response) {
        try {
            JsonNode node = JSON.readTree(response.body);
            if (node != null && !node.isMissingNode() && !node.isNull()) {
                return node;
            }
        } catch (IOException ignored) {
            // Parser exceptions may contain response content.
        }
        throw new ConnectorIOException("Okta returned an invalid or empty JSON response.");
    }

    private static byte[] jsonBytes(JsonNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (JsonProcessingException e) {
            throw new ConnectorException("Could not serialize an Okta request.");
        }
    }

    private static int httpsPort(URI uri) {
        return uri.getPort() == -1 ? 443 : uri.getPort();
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static final class Token {
        private final String authorization;
        private final long refreshAt;

        private Token(String authorization, long refreshAt) {
            this.authorization = authorization;
            this.refreshAt = refreshAt;
        }
    }

    static final class Response {
        private final int status;
        private final Map<String, List<String>> headers;
        private final byte[] body;

        private Response(int status, Map<String, List<String>> headers, byte[] body) {
            this.status = status;
            this.headers = headers;
            this.body = body;
        }

        private List<String> headers(String name) {
            for (Map.Entry<String, List<String>> header : headers.entrySet()) {
                if (name.equalsIgnoreCase(header.getKey())) {
                    List<String> values = new ArrayList<>(header.getValue());
                    Collections.reverse(values);
                    return values;
                }
            }
            return Collections.emptyList();
        }

        private String firstHeader(String name) {
            List<String> values = headers(name);
            return values.isEmpty() ? null : values.get(0);
        }
    }
}
