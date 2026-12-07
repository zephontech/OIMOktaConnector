package org.identityconnectors.okta;

import java.net.URI;
import java.nio.file.Paths;
import org.identityconnectors.common.security.GuardedString;
import org.identityconnectors.framework.common.exceptions.ConfigurationException;
import org.identityconnectors.framework.spi.AbstractConfiguration;
import org.identityconnectors.framework.spi.ConfigurationProperty;

public final class OktaConfiguration extends AbstractConfiguration {
    static final String OKTA_OAUTH = "okta_oauth";
    static final String CUSTOM = "custom";

    private String orgUrl;
    private String authenticationType = OKTA_OAUTH;
    private String customAuthClassName;
    private String[] customAuthConfigParams;
    private GuardedString customAuthSecrets;
    private String[] customProfileAttributes;
    private String clientId;
    private String keyId;
    private String keyStorePath;
    private String keyAlias;
    private GuardedString keyStorePassword;
    private String scopes = "okta.users.read okta.users.manage okta.groups.read okta.groups.manage";
    private int pageSize = 100;
    private int timeoutMillis = 30000;
    private boolean activateOnCreate = true;
    private boolean sendActivationEmail = true;

    @Override
    public void validate() {
        try {
            URI uri = URI.create(required(orgUrl, "orgUrl"));
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException("orgUrl must be an HTTPS origin, such as https://example.okta.com.");
        }
        switch (authenticationType) {
            case OKTA_OAUTH:
                validateOAuth();
                break;
            case CUSTOM:
                required(customAuthClassName, "customAuthClassName");
                break;
            default:
                throw new ConfigurationException("authenticationType must be okta_oauth or custom.");
        }
        OktaConnector.profileAttributes(customProfileAttributes);
        if (pageSize < 1 || pageSize > 200 || timeoutMillis < 1) {
            throw new ConfigurationException("pageSize must be 1 through 200 and timeoutMillis must be positive.");
        }
    }

    private void validateOAuth() {
        required(clientId, "clientId");
        required(keyId, "keyId");
        required(keyAlias, "keyAlias");
        required(scopes, "scopes");
        try {
            if (!Paths.get(required(keyStorePath, "keyStorePath")).isAbsolute()) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw new ConfigurationException("keyStorePath must be an absolute path on the connector host.");
        }
        if (keyStorePassword == null) {
            throw new ConfigurationException("keyStorePassword is required.");
        }
    }

    private static String required(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new ConfigurationException(name + " is required.");
        }
        return value;
    }

    @ConfigurationProperty(order = 1, required = true, displayMessageKey = "orgUrl.display", helpMessageKey = "orgUrl.help")
    public String getOrgUrl() { return orgUrl; }
    public void setOrgUrl(String value) { orgUrl = value; }

    @ConfigurationProperty(order = 2, displayMessageKey = "authenticationType.display", helpMessageKey = "authenticationType.help")
    public String getAuthenticationType() { return authenticationType; }
    public void setAuthenticationType(String value) {
        authenticationType = value == null || value.trim().isEmpty() ? OKTA_OAUTH : value.trim();
    }

    @ConfigurationProperty(order = 3, displayMessageKey = "clientId.display", helpMessageKey = "clientId.help")
    public String getClientId() { return clientId; }
    public void setClientId(String value) { clientId = value; }

    @ConfigurationProperty(order = 4, displayMessageKey = "keyId.display", helpMessageKey = "keyId.help")
    public String getKeyId() { return keyId; }
    public void setKeyId(String value) { keyId = value; }

    @ConfigurationProperty(order = 5, displayMessageKey = "keyStorePath.display", helpMessageKey = "keyStorePath.help")
    public String getKeyStorePath() { return keyStorePath; }
    public void setKeyStorePath(String value) { keyStorePath = value; }

    @ConfigurationProperty(order = 6, displayMessageKey = "keyAlias.display", helpMessageKey = "keyAlias.help")
    public String getKeyAlias() { return keyAlias; }
    public void setKeyAlias(String value) { keyAlias = value; }

    @ConfigurationProperty(order = 7, confidential = true,
            displayMessageKey = "keyStorePassword.display", helpMessageKey = "keyStorePassword.help")
    public GuardedString getKeyStorePassword() { return keyStorePassword; }
    public void setKeyStorePassword(GuardedString value) { keyStorePassword = value; }

    @ConfigurationProperty(order = 8, displayMessageKey = "scopes.display", helpMessageKey = "scopes.help")
    public String getScopes() { return scopes; }
    public void setScopes(String value) { scopes = value; }

    @ConfigurationProperty(order = 9, displayMessageKey = "pageSize.display", helpMessageKey = "pageSize.help")
    public int getPageSize() { return pageSize; }
    public void setPageSize(int value) { pageSize = value; }

    @ConfigurationProperty(order = 10, displayMessageKey = "timeoutMillis.display", helpMessageKey = "timeoutMillis.help")
    public int getTimeoutMillis() { return timeoutMillis; }
    public void setTimeoutMillis(int value) { timeoutMillis = value; }

    @ConfigurationProperty(order = 11, displayMessageKey = "activateOnCreate.display", helpMessageKey = "activateOnCreate.help")
    public boolean getActivateOnCreate() { return activateOnCreate; }
    public void setActivateOnCreate(boolean value) { activateOnCreate = value; }

    @ConfigurationProperty(order = 12, displayMessageKey = "sendActivationEmail.display", helpMessageKey = "sendActivationEmail.help")
    public boolean getSendActivationEmail() { return sendActivationEmail; }
    public void setSendActivationEmail(boolean value) { sendActivationEmail = value; }

    @ConfigurationProperty(order = 13, displayMessageKey = "customAuthClassName.display", helpMessageKey = "customAuthClassName.help")
    public String getCustomAuthClassName() { return customAuthClassName; }
    public void setCustomAuthClassName(String value) { customAuthClassName = value; }

    @ConfigurationProperty(order = 14, displayMessageKey = "customAuthConfigParams.display", helpMessageKey = "customAuthConfigParams.help")
    public String[] getCustomAuthConfigParams() {
        return customAuthConfigParams == null ? null : customAuthConfigParams.clone();
    }
    public void setCustomAuthConfigParams(String[] value) {
        customAuthConfigParams = value == null ? null : value.clone();
    }

    @ConfigurationProperty(order = 15, confidential = true,
            displayMessageKey = "customAuthSecrets.display", helpMessageKey = "customAuthSecrets.help")
    public GuardedString getCustomAuthSecrets() { return customAuthSecrets; }
    public void setCustomAuthSecrets(GuardedString value) { customAuthSecrets = value; }

    @ConfigurationProperty(order = 16,
            displayMessageKey = "customProfileAttributes.display", helpMessageKey = "customProfileAttributes.help")
    public String[] getCustomProfileAttributes() {
        return customProfileAttributes == null ? null : customProfileAttributes.clone();
    }
    public void setCustomProfileAttributes(String[] value) {
        customProfileAttributes = value == null ? null : value.clone();
    }
}
