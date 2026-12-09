package tech.zephon.oim.okta.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.http.NameValuePair;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.entity.ContentType;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.message.BasicNameValuePair;
import org.apache.http.util.EntityUtils;

/** OAuth client-credentials authentication matching the Okta ICF connector. */
public final class OktaOAuthAuthentication {

    private static final String ASSERTION_TYPE =
            "urn:ietf:params:oauth:client-assertion-type:jwt-bearer";
    private static final String DEFAULT_SCOPES =
            "okta.users.read okta.users.manage okta.groups.read okta.groups.manage";
    private static final ObjectMapper JSON = new ObjectMapper();

    public Map<String, String> getAuthHeaders(Map<String, Object> authParams) {
        char[] password = secret(authParams.get("keyStorePassword"));
        try {
            if (password.length == 0) {
                throw new IllegalArgumentException("keyStorePassword is required.");
            }
            String orgUrl = required(authParams, "orgUrl");
            String clientId = required(authParams, "clientId");
            String keyId = required(authParams, "keyId");
            String keyStorePath = required(authParams, "keyStorePath");
            String keyAlias = required(authParams, "keyAlias");
            URI org = validateOrgUrl(orgUrl);
            URI tokenEndpoint = org.resolve("/oauth2/v1/token");
            String scopes = value(authParams.get("scopes"));
            if (scopes.isEmpty()) {
                scopes = DEFAULT_SCOPES;
            }

            String assertion = createAssertion(clientId, keyId, tokenEndpoint,
                    keyStorePath, keyAlias, password);
            List<NameValuePair> form = new ArrayList<>();
            form.add(new BasicNameValuePair("grant_type", "client_credentials"));
            form.add(new BasicNameValuePair("scope", scopes.trim()));
            form.add(new BasicNameValuePair("client_assertion_type", ASSERTION_TYPE));
            form.add(new BasicNameValuePair("client_assertion", assertion));

            HttpPost request = new HttpPost(tokenEndpoint);
            request.setHeader("Accept", ContentType.APPLICATION_JSON.getMimeType());
            request.setEntity(new UrlEncodedFormEntity(form, StandardCharsets.UTF_8));
            try (CloseableHttpClient client = HttpClients.createSystem();
                    CloseableHttpResponse response = client.execute(request)) {
                String body = response.getEntity() == null ? ""
                        : EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                int status = response.getStatusLine().getStatusCode();
                if (status < 200 || status >= 300) {
                    throw new IllegalStateException("Okta OAuth token request failed with HTTP " + status + ".");
                }
                JsonNode result = JSON.readTree(body);
                JsonNode token = result.path("access_token");
                JsonNode expiresIn = result.path("expires_in");
                if (!token.isTextual() || token.textValue().isEmpty()
                        || !expiresIn.isIntegralNumber() || expiresIn.intValue() <= 0) {
                    throw new IllegalStateException("Okta returned an incomplete OAuth token response.");
                }
                Map<String, String> headers = new HashMap<>();
                headers.put("Authorization", "Bearer " + token.textValue());
                headers.put("accessTokenValidity", String.valueOf(expiresIn.intValue()));
                return headers;
            }
        } catch (Exception e) {
            if (e instanceof IllegalStateException) {
                throw (IllegalStateException) e;
            }
            throw new IllegalStateException("Could not obtain an Okta OAuth access token.", e);
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
    }

    private static String createAssertion(String clientId, String keyId, URI audience,
            String keyStorePath, String keyAlias, char[] password) {
        long now = System.currentTimeMillis() / 1000L;
        try {
            com.fasterxml.jackson.databind.node.ObjectNode header = JSON.createObjectNode()
                    .put("alg", "RS256").put("kid", keyId).put("typ", "JWT");
            com.fasterxml.jackson.databind.node.ObjectNode claims = JSON.createObjectNode()
                    .put("iss", clientId).put("sub", clientId).put("aud", audience.toString())
                    .put("iat", now).put("exp", now + 120)
                    .put("jti", UUID.randomUUID().toString());
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            String input = encoder.encodeToString(JSON.writeValueAsBytes(header)) + "."
                    + encoder.encodeToString(JSON.writeValueAsBytes(claims));

            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream inputStream = Files.newInputStream(Paths.get(keyStorePath))) {
                keyStore.load(inputStream, password);
            }
            Key key = keyStore.getKey(keyAlias, password);
            if (!(key instanceof PrivateKey)) {
                throw new IllegalArgumentException("keyAlias does not identify a private key.");
            }
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign((PrivateKey) key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + encoder.encodeToString(signature.sign());
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the Okta OAuth client assertion.", e);
        }
    }

    private static URI validateOrgUrl(String value) {
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("orgUrl must be an HTTPS origin.");
        }
        return uri;
    }

    private static String required(Map<String, Object> params, String name) {
        String value = value(params.get(name));
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " is required.");
        }
        return value;
    }

    private static String value(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static char[] secret(Object value) {
        if (value instanceof char[]) {
            return ((char[]) value).clone();
        }
        if (value instanceof String) {
            return ((String) value).toCharArray();
        }
        if (value instanceof org.identityconnectors.common.security.GuardedString) {
            final char[][] result = new char[1][];
            ((org.identityconnectors.common.security.GuardedString) value).access(chars -> result[0] = chars.clone());
            return result[0] == null ? new char[0] : result[0];
        }
        return new char[0];
    }
}
