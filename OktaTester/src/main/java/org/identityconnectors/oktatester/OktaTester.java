package org.identityconnectors.oktatester;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.security.Key;
import java.security.KeyStore;
import java.security.Signature;
import java.security.interfaces.RSAPrivateKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/** Small command-line client for exercising the Okta connector's user and group APIs. */
public final class OktaTester {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEFAULT_SCOPES = "okta.users.read okta.users.manage okta.groups.read okta.groups.manage";

    private final Properties config;
    private final URI org;
    private final Auth auth;
    private final int timeout;

    private OktaTester(Properties config) throws Exception {
        this.config = config;
        org = URI.create(required("orgUrl"));
        if (!"https".equalsIgnoreCase(org.getScheme()) || org.getHost() == null || org.getRawUserInfo() != null
                || org.getRawQuery() != null || org.getRawFragment() != null
                || !(org.getRawPath().isEmpty() || "/".equals(org.getRawPath()))) {
            throw new IllegalArgumentException("orgUrl must be an HTTPS origin, for example https://example.okta.com");
        }
        timeout = Integer.parseInt(config.getProperty("timeoutMillis", "30000"));
        if (timeout < 1) throw new IllegalArgumentException("timeoutMillis must be positive");
        String type = config.getProperty("authenticationType", "okta_oauth").trim();
        if ("okta_oauth".equals(type)) auth = new OAuthAuth();
        else if ("custom".equals(type)) auth = new CustomAuth();
        else throw new IllegalArgumentException("authenticationType must be okta_oauth or custom");
    }

    public static void main(String[] args) {
        try {
            if (args.length < 2 || !"--config".equals(args[0])) {
                usage();
                System.exit(2);
            }
            Properties properties = new Properties();
            try (InputStream input = new FileInputStream(args[1])) { properties.load(input); }
            OktaTester tester = new OktaTester(properties);
            tester.run(parse(args, 2));
        } catch (Exception e) {
            System.err.println("Error: " + safeMessage(e));
            System.exit(1);
        }
    }

    private void run(Map<String, String> options) throws Exception {
        String command = options.remove("_command");
        String allowed;
        switch (command) {
            case "get-user": case "delete-user": case "list-user-groups": allowed = "user"; break;
            case "list-users": allowed = ""; break;
            case "create-user": allowed = "login first-name last-name email"; break;
            case "create-group": allowed = "name description"; break;
            case "add-group": case "remove-group": allowed = "user group"; break;
            default: usage(); throw new IllegalArgumentException("Unknown command: " + command);
        }
        for (String key : options.keySet()) {
            if (!java.util.Arrays.asList(allowed.split(" ")).contains(key)) {
                throw new IllegalArgumentException("Unknown option for " + command + ": --" + key);
            }
        }
        switch (command) {
            case "list-users":
                print(listUsers());
                break;
            case "list-user-groups":
                print(listUserGroups(requiredOption(options, "user")));
                break;
            case "get-user":
                print(request("GET", "/api/v1/users/" + segment(requiredOption(options, "user")), null));
                break;
            case "create-user":
                ObjectNode profile = JSON.createObjectNode()
                        .put("login", requiredOption(options, "login"))
                        .put("firstName", requiredOption(options, "first-name"))
                        .put("lastName", requiredOption(options, "last-name"))
                        .put("email", requiredOption(options, "email"));
                ObjectNode body = JSON.createObjectNode().set("profile", profile);
                print(request("POST", "/api/v1/users?activate=false", body));
                break;
            case "create-group":
                ObjectNode groupProfile = JSON.createObjectNode().put("name", requiredOption(options, "name"));
                String description = options.remove("description");
                if (description != null && !description.trim().isEmpty()) {
                    groupProfile.put("description", description);
                }
                ObjectNode groupBody = JSON.createObjectNode().set("profile", groupProfile);
                print(request("POST", "/api/v1/groups", groupBody));
                break;
            case "add-group":
                request("PUT", "/api/v1/groups/" + segment(requiredOption(options, "group"))
                        + "/users/" + segment(requiredOption(options, "user")), null);
                System.out.println("Group membership added.");
                break;
            case "remove-group":
                request("DELETE", "/api/v1/groups/" + segment(requiredOption(options, "group"))
                        + "/users/" + segment(requiredOption(options, "user")), null);
                System.out.println("Group membership removed.");
                break;
            case "delete-user":
                request("DELETE", "/api/v1/users/" + segment(requiredOption(options, "user")), null);
                System.out.println("User permanently deleted.");
                break;
        }
    }

    private ArrayNode listUsers() throws Exception {
        ArrayNode users = JSON.createArrayNode();
        URI next = org.resolve("/api/v1/users?limit=200");
        while (next != null) {
            JsonNode page = requestPage(next);
            if (!page.isArray()) throw new IOException("Okta users response was not an array");
            users.addAll((ArrayNode) page);
            next = nextLink(page);
        }
        return users;
    }

    private ArrayNode listUserGroups(String user) throws Exception {
        ArrayNode groups = JSON.createArrayNode();
        URI next = org.resolve("/api/v1/users/" + segment(user) + "/groups?limit=200");
        while (next != null) {
            JsonNode page = requestPage(next);
            if (!page.isArray()) throw new IOException("Okta user groups response was not an array");
            groups.addAll((ArrayNode) page);
            next = nextLink(page);
        }
        return groups;
    }

    private URI nextLink(JsonNode ignored) throws Exception {
        // Pagination links come from the response header; saved by requestPage for this page.
        String link = lastNextLink;
        return link == null ? null : URI.create(link);
    }

    private String lastNextLink;

    private JsonNode requestPage(URI endpoint) throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = (HttpURLConnection) endpoint.toURL().openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(timeout);
                connection.setReadTimeout(timeout);
                connection.setRequestMethod("GET");
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Authorization", auth.authorization());
                int status = connection.getResponseCode();
                if (status == 401 && attempt == 0) {
                    auth.invalidate();
                    continue;
                }
                byte[] response = readAll(status >= 400 ? connection.getErrorStream() : connection.getInputStream());
                if (status < 200 || status >= 300) {
                    throw new IOException("GET " + endpoint.getPath() + " returned HTTP " + status
                            + (response.length == 0 ? "" : ": " + new String(response, StandardCharsets.UTF_8)));
                }
                lastNextLink = null;
                String links = connection.getHeaderField("Link");
                if (links != null) {
                    for (String item : links.split(",(?=\\s*<)")) {
                        if (item.matches(".*;\\s*rel=\"next\".*")) {
                            int start = item.indexOf('<') + 1;
                            int end = item.indexOf('>', start);
                            if (start > 0 && end > start) lastNextLink = item.substring(start, end);
                        }
                    }
                }
                return response.length == 0 ? JSON.createArrayNode() : JSON.readTree(response);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Okta rejected the refreshed authorization token");
    }

    private JsonNode request(String method, String path, JsonNode body) throws Exception {
        URI endpoint = org.resolve(path);
        byte[] requestBody = body == null ? null : JSON.writeValueAsBytes(body);
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = (HttpURLConnection) endpoint.toURL().openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setConnectTimeout(timeout);
                connection.setReadTimeout(timeout);
                connection.setRequestMethod(method);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Authorization", auth.authorization());
                if (requestBody != null) {
                    connection.setRequestProperty("Content-Type", "application/json");
                    connection.setDoOutput(true);
                    connection.setFixedLengthStreamingMode(requestBody.length);
                    try (OutputStream output = connection.getOutputStream()) { output.write(requestBody); }
                }
                int status = connection.getResponseCode();
                if (status == 401 && attempt == 0) {
                    auth.invalidate();
                    continue;
                }
                InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                byte[] response = readAll(stream);
                if (status < 200 || status >= 300) {
                    String detail = new String(response, StandardCharsets.UTF_8);
                    throw new IOException(method + " " + path + " returned HTTP " + status
                            + (detail.isEmpty() ? "" : ": " + detail));
                }
                if (response.length == 0) return JSON.createObjectNode();
                return JSON.readTree(response);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException("Okta rejected the refreshed authorization token");
    }

    private String required(String name) {
        String value = config.getProperty(name);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("Missing config property: " + name);
        return value.trim();
    }

    private String env(String propertyName) {
        String variable = required(propertyName);
        String value = System.getenv(variable);
        if (value == null || value.isEmpty()) throw new IllegalArgumentException("Environment variable is not set: " + variable);
        return value;
    }

    private static byte[] readAll(InputStream stream) throws IOException {
        if (stream == null) return new byte[0];
        try (InputStream input = stream; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (output.size() + count > 10 * 1024 * 1024) throw new IOException("Okta response exceeds 10 MiB");
                output.write(buffer, 0, count);
            }
            return output.toByteArray();
        }
    }

    private static String segment(String value) throws Exception {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
    }

    private static void print(JsonNode value) throws IOException {
        System.out.println(JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value));
    }

    private static String requiredOption(Map<String, String> options, String name) {
        String value = options.remove(name);
        if (value == null || value.trim().isEmpty()) throw new IllegalArgumentException("Missing --" + name);
        return value;
    }

    private static Map<String, String> parse(String[] args, int start) {
        Map<String, String> options = new LinkedHashMap<>();
        if (start >= args.length) throw new IllegalArgumentException("Missing command");
        options.put("_command", args[start++]);
        while (start < args.length) {
            String key = args[start++];
            if (!key.startsWith("--") || start >= args.length) throw new IllegalArgumentException("Expected --option value");
            if (options.put(key.substring(2), args[start++]) != null) throw new IllegalArgumentException("Duplicate option " + key);
        }
        return options;
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        return message == null ? e.getClass().getSimpleName() : message.replaceAll("(?i)(access_token|client_secret|password)=[^&\\s]+", "$1=[redacted]");
    }

    private static void usage() {
        System.out.println("Usage: java -jar okta-tester.jar --config config.properties <command> [options]");
        System.out.println("  get-user --user <id-or-login>");
        System.out.println("  list-users");
        System.out.println("  list-user-groups --user <id-or-login>");
        System.out.println("  create-user --login <login> --first-name <name> --last-name <name> --email <email>");
        System.out.println("  create-group --name <name> [--description <description>]");
        System.out.println("  add-group --user <id> --group <group-id>");
        System.out.println("  remove-group --user <id> --group <group-id>");
        System.out.println("  delete-user --user <id>  (permanent; Okta requires DEPROVISIONED status)");
    }

    private interface Auth {
        String authorization() throws Exception;
        void invalidate();
    }

    private final class OAuthAuth implements Auth {
        private String token;
        private long refreshAt;

        @Override public synchronized String authorization() throws Exception {
            long now = Instant.now().getEpochSecond();
            if (token != null && now < refreshAt) return "Bearer " + token;
            String clientId = required("clientId");
            String tokenEndpoint = org.resolve("/oauth2/v1/token").toString();
            String assertion = assertion(clientId, required("keyId"), tokenEndpoint, now);
            String form = "grant_type=client_credentials&scope=" + form(required("scopes"))
                    + "&client_assertion_type=" + form("urn:ietf:params:oauth:client-assertion-type:jwt-bearer")
                    + "&client_assertion=" + form(assertion);
            HttpURLConnection connection = (HttpURLConnection) URI.create(tokenEndpoint).toURL().openConnection();
            try {
                connection.setConnectTimeout(timeout);
                connection.setReadTimeout(timeout);
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
                connection.setDoOutput(true);
                byte[] bytes = form.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream output = connection.getOutputStream()) { output.write(bytes); }
                int status = connection.getResponseCode();
                byte[] response = readAll(status >= 400 ? connection.getErrorStream() : connection.getInputStream());
                if (status < 200 || status >= 300) throw new IOException("OAuth token request returned HTTP " + status);
                JsonNode result = JSON.readTree(response);
                token = result.path("access_token").asText(null);
                long expires = result.path("expires_in").asLong(0);
                if (token == null || token.isEmpty() || expires <= 0) throw new IOException("Incomplete OAuth token response");
                refreshAt = now + expires - Math.min(30, expires / 2);
                return "Bearer " + token;
            } finally { connection.disconnect(); }
        }

        @Override public synchronized void invalidate() { token = null; refreshAt = 0; }

        private String assertion(String clientId, String keyId, String audience, long now) throws Exception {
            String configuredPassword = config.getProperty("keyStorePassword");
            byte[] password = (configuredPassword != null
                    ? configuredPassword : env("keyStorePasswordEnv")).getBytes(StandardCharsets.UTF_8);
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (InputStream input = new FileInputStream(required("keyStorePath"))) {
                store.load(input, new String(password, StandardCharsets.UTF_8).toCharArray());
            }
            Key key = store.getKey(required("keyAlias"), new String(password, StandardCharsets.UTF_8).toCharArray());
            if (!(key instanceof RSAPrivateKey)) throw new IllegalArgumentException("keyAlias must identify an RSA private key");
            ObjectNode header = JSON.createObjectNode().put("alg", "RS256").put("kid", keyId).put("typ", "JWT");
            ObjectNode claims = JSON.createObjectNode().put("iss", clientId).put("sub", clientId).put("aud", audience)
                    .put("iat", now).put("exp", now + 120).put("jti", UUID.randomUUID().toString());
            Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
            String input = encoder.encodeToString(JSON.writeValueAsBytes(header)) + "."
                    + encoder.encodeToString(JSON.writeValueAsBytes(claims));
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign((RSAPrivateKey) key);
            signature.update(input.getBytes(StandardCharsets.US_ASCII));
            return input + "." + encoder.encodeToString(signature.sign());
        }
    }

    private final class CustomAuth implements Auth {
        private final Object provider;
        private final Method getHeaders;
        private final Map<String, Object> parameters = new LinkedHashMap<>();
        private final String secretsEnv;
        private String authorization;
        private long refreshAt;

        CustomAuth() throws Exception {
            String className = required("customAuthClassName");
            List<URL> urls = new ArrayList<>();
            String classpath = config.getProperty("customAuthClasspath", "");
            for (String item : classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator))) {
                if (!item.trim().isEmpty()) urls.add(Paths.get(item.trim()).toUri().toURL());
            }
            URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), getClass().getClassLoader());
            Class<?> type = Class.forName(className, true, loader);
            provider = type.getConstructor().newInstance();
            getHeaders = type.getMethod("getAuthHeaders", Map.class);
            URI endpoint = org.resolve("/oauth2/v1/token");
            parameters.put("orgUrl", org.toString());
            parameters.put("authenticationServerUrl", endpoint.toString());
            parameters.put("aud", endpoint.toString());
            parameters.put("scope", config.getProperty("scopes", DEFAULT_SCOPES));
            String clientId = config.getProperty("clientId");
            if (clientId != null && !clientId.trim().isEmpty()) {
                parameters.put("clientId", clientId.trim());
                parameters.put("iss", clientId.trim());
                parameters.put("sub", clientId.trim());
            }
            String prefix = "customAuth.param.";
            for (String name : config.stringPropertyNames()) {
                if (name.startsWith(prefix)) parameters.put(name.substring(prefix.length()), config.getProperty(name));
            }
            secretsEnv = config.getProperty("customAuthSecretsEnv");
        }

        @Override public synchronized String authorization() throws Exception {
            long now = Instant.now().getEpochSecond();
            if (authorization != null && now < refreshAt) return authorization;
            Map<String, Object> call = new LinkedHashMap<>(parameters);
            if (secretsEnv != null && !secretsEnv.trim().isEmpty()) {
                JsonNode secrets = JSON.readTree(env("customAuthSecretsEnv"));
                if (secrets == null || !secrets.isObject()) throw new IllegalArgumentException("custom auth secret environment value must be a JSON object");
                secrets.fields().forEachRemaining(entry -> {
                    if (!entry.getValue().isTextual()) throw new IllegalArgumentException("custom auth secrets must be strings");
                    call.put(entry.getKey(), entry.getValue().textValue());
                });
            }
            try {
                Object headers = getHeaders.invoke(provider, call);
                if (!(headers instanceof Map)) throw new IllegalArgumentException("custom auth provider returned no header map");
                Object validity = null;
                String value = null;
                for (Map.Entry<?, ?> header : ((Map<?, ?>) headers).entrySet()) {
                    if (header.getKey() instanceof String && "Authorization".equalsIgnoreCase((String) header.getKey())) {
                        value = String.valueOf(header.getValue());
                    }
                    if ("accessTokenValidity".equals(header.getKey())) validity = header.getValue();
                }
                if (value == null || !value.matches("[A-Za-z][A-Za-z0-9_-]* [!-~]+(?: [!-~]+)*")) {
                    throw new IllegalArgumentException("custom auth provider returned an invalid Authorization header");
                }
                long lifetime = validity == null ? 0 : Long.parseLong(String.valueOf(validity));
                authorization = value;
                refreshAt = now + Math.max(0, lifetime - Math.min(30, lifetime / 2));
                return authorization;
            } finally { call.clear(); }
        }

        @Override public synchronized void invalidate() { authorization = null; refreshAt = 0; }
    }

    private static String form(String value) throws Exception { return URLEncoder.encode(value, "UTF-8"); }
}
