package tech.zephon.oim.okta.utils;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.InputStream;
import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.Key;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.net.ssl.SSLException;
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
                throw new IllegalStateException("The OIM IT resource is missing keyStorePassword.");
            }
            if (isMasked(password)) {
                throw new IllegalStateException("OIM returned a masked keyStorePassword for the selected IT resource.");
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
                JsonNode result;
                try {
                    result = JSON.readTree(body);
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException("Okta returned an invalid OAuth token response.");
                }
                if (result == null || !result.isObject()) {
                    throw new IllegalStateException("Okta returned an invalid OAuth token response.");
                }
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
            } catch (SSLException e) {
                throw new IllegalStateException("TLS failed while requesting an Okta OAuth token from " + org.getHost() + ".", e);
            } catch (UnknownHostException e) {
                throw new IllegalStateException("DNS lookup failed while requesting an Okta OAuth token from " + org.getHost() + ".", e);
            } catch (IOException e) {
                throw new IllegalStateException("I/O error while requesting an Okta OAuth token from " + org.getHost()
                        + " (" + e.getClass().getSimpleName() + ").", e);
            }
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

            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(loadSigningKey(keyStorePath, keyAlias, password));
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + encoder.encodeToString(signature.sign());
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the Okta OAuth client assertion.", e);
        }
    }

    private static PrivateKey loadSigningKey(String keyStorePath, String keyAlias, char[] password) throws Exception {
        Path path = Paths.get(keyStorePath);
        if (!path.isAbsolute()) {
            throw new IllegalStateException("keyStorePath must be absolute on the OIM managed server.");
        }
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        try (InputStream inputStream = Files.newInputStream(path)) {
            try {
                keyStore.load(inputStream, password);
            } catch (IOException e) {
                throw new IllegalStateException("Could not load the Okta PKCS12 keystore. Check its password and format.", e);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read the configured Okta keystore on the OIM managed server: " + path, e);
        }
        Key key;
        try {
            key = keyStore.getKey(keyAlias, password);
        } catch (UnrecoverableKeyException e) {
            throw new IllegalStateException("Could not unlock the Okta signing key with the configured keystore password.", e);
        }
        if (!(key instanceof PrivateKey) || !"RSA".equalsIgnoreCase(key.getAlgorithm())) {
            throw new IllegalStateException("The configured keyAlias must identify an RSA private key in the Okta keystore.");
        }
        return (PrivateKey) key;
    }

    private static boolean isMasked(char[] password) {
        for (char value : password) {
            if (value != '*' && value != '\u2022') {
                return false;
            }
        }
        return true;
    }

    private static URI validateOrgUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("orgUrl must be a valid HTTPS origin.");
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalStateException("orgUrl must be a valid HTTPS origin.");
        }
        return uri;
    }

    private static String required(Map<String, Object> params, String name) {
        String value = value(params.get(name));
        if (value.isEmpty()) {
            throw new IllegalStateException("The OIM IT resource is missing " + name + ".");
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
