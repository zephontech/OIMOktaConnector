package org.identityconnectors.okta;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.URI;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.common.exceptions.ConnectorIOException;

final class CustomAuthentication {
    private static final JsonFactory SECRET_JSON = JsonFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();
    private static final String LEGACY_SPI = "org.identityconnectors.restcommon.auth.spi.AuthenticationPlugin";
    private final OktaAuthenticationProvider provider;
    private final Map<String, Object> parameters = new LinkedHashMap<>();
    private final GuardedString secrets;

    CustomAuthentication(OktaConfiguration configuration, URI origin, URI tokenEndpoint) {
        loadParameters(configuration, origin, tokenEndpoint);
        secrets = configuration.getCustomAuthSecrets();
        if (secrets != null) {
            // Validate confidential configuration before constructing the provider.
            secrets.access(value -> addSecrets(new HashMap<>(), value));
        }
        provider = loadProvider(configuration.getCustomAuthClassName().trim());
    }

    Map<?, ?> authorization() {
        Map<String, Object> callParameters = new LinkedHashMap<>(parameters);
        try {
            if (secrets != null) {
                secrets.access(value -> addSecrets(callParameters, value));
            }
            return provider.getAuthHeaders(callParameters);
        } catch (RuntimeException | LinkageError e) {
            // Provider exceptions can include credentials or token responses.
            throw new ConnectorIOException("The configured Okta authentication provider failed.");
        } finally {
            callParameters.clear();
        }
    }

    private static OktaAuthenticationProvider loadProvider(String name) {
        ClassLoader loader = OktaConnector.class.getClassLoader();
        try {
            Class<?> type = Class.forName(name, false, loader);
            if (OktaAuthenticationProvider.class.isAssignableFrom(type)) {
                return OktaAuthenticationProvider.class.cast(type.getConstructor().newInstance());
            }
            Class<?> legacyType = Class.forName(LEGACY_SPI, false, loader);
            if (legacyType.isAssignableFrom(type)) {
                Method getAuthHeaders = legacyType.getMethod("getAuthHeaders", Map.class);
                Object delegate = type.getConstructor().newInstance();
                return params -> invokeLegacy(getAuthHeaders, delegate, params);
            }
        } catch (ReflectiveOperationException | LinkageError | SecurityException e) {
            throw new ConfigurationException("Could not load the configured Okta authentication class. "
                    + "Check its public no-argument constructor and the JARs in the bundle's lib directory.");
        }
        throw new ConfigurationException("The configured class must implement OktaAuthenticationProvider "
                + "or Oracle Generic REST AuthenticationPlugin.");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> invokeLegacy(Method method, Object delegate, Map<String, Object> parameters) {
        try {
            return (Map<String, String>) method.invoke(delegate, parameters);
        } catch (ReflectiveOperationException e) {
            throw new ConnectorIOException("The configured legacy Okta authentication provider failed.");
        }
    }

    private void loadParameters(OktaConfiguration configuration, URI origin, URI tokenEndpoint) {
        parameters.put("orgUrl", origin.toString());
        parameters.put("authenticationServerUrl", tokenEndpoint.toString());
        parameters.put("aud", tokenEndpoint.toString());
        parameters.put("scope", configuration.getScopes());
        if (configuration.getClientId() != null && !configuration.getClientId().trim().isEmpty()) {
            parameters.put("clientId", configuration.getClientId());
            parameters.put("iss", configuration.getClientId());
            parameters.put("sub", configuration.getClientId());
        }
        String[] entries = configuration.getCustomAuthConfigParams();
        if (entries == null) {
            return;
        }
        Map<String, Object> supplied = new LinkedHashMap<>();
        for (String entry : entries) {
            if (entry == null || entry.trim().isEmpty()) {
                continue;
            }
            int equals = entry.indexOf('=');
            if (equals <= 0 || entry.substring(0, equals).trim().isEmpty()) {
                throw new ConfigurationException("Each customAuthConfigParams entry must be a name=value pair.");
            }
            String name = entry.substring(0, equals).trim();
            if (supplied.putIfAbsent(name, entry.substring(equals + 1)) != null) {
                throw new ConfigurationException("customAuthConfigParams contains a duplicate parameter.");
            }
        }
        parameters.putAll(supplied);
    }

    private static void addSecrets(Map<String, Object> target, char[] value) {
        int first = 0;
        while (first < value.length && Character.isWhitespace(value[first])) {
            first++;
        }
        if (first == value.length) {
            return;
        }
        try (JsonParser parser = SECRET_JSON.createParser(value)) {
            JsonNode object = OktaClient.JSON.readTree(parser);
            if (object != null && object.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> fields = object.properties().iterator();
                while (fields.hasNext()) {
                    Map.Entry<String, JsonNode> field = fields.next();
                    if (field.getKey().trim().isEmpty() || !field.getValue().isTextual()) {
                        throw invalidSecrets();
                    }
                    target.put(field.getKey(), field.getValue().textValue());
                }
                return;
            }
        } catch (IOException e) {
            throw invalidSecrets();
        }
        throw invalidSecrets();
    }

    private static ConfigurationException invalidSecrets() {
        return new ConfigurationException("customAuthSecrets must be a JSON object with unique names and string values.");
    }
}
