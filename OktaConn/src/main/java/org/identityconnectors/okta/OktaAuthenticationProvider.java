package org.identityconnectors.okta;

import java.util.Map;

/** Authentication extension loaded from a trusted JAR in the ICF bundle's lib directory. */
public interface OktaAuthenticationProvider {
    /**
     * Returns an Authorization header and, optionally, accessTokenValidity in seconds.
     * The connector supplies the organization URL, token endpoint, and configured provider parameters.
     */
    Map<String, String> getAuthHeaders(Map<String, Object> parameters);
}
