package org.identityconnectors.okta.fixture;

import java.util.HashMap;
import java.util.Map;
import org.identityconnectors.okta.OktaAuthenticationProvider;

public final class OktaAuthFixture implements OktaAuthenticationProvider {
    private int attempts;

    @Override
    public Map<String, String> getAuthHeaders(Map<String, Object> parameters) {
        if (!"key=value".equals(parameters.get("testSetting"))
                || !"test-value".equals(parameters.get("testSecret"))
                || !parameters.get("authenticationServerUrl").toString().endsWith("/oauth2/v1/token")) {
            throw new IllegalArgumentException("Provider parameters were not forwarded.");
        }
        Map<String, String> result = new HashMap<>();
        result.put("authorization", "Bearer fixture-" + ++attempts);
        result.put("accessTokenValidity", "3600");
        return result;
    }
}
