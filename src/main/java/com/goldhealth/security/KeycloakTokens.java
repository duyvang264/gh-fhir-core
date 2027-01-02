package com.goldhealth.security;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;

public final class KeycloakTokens {
    private KeycloakTokens() {}

    public static OAuth2TokenValidator<Jwt> validator(String issuer, Set<String> serviceClients) {
        return new DelegatingOAuth2TokenValidator<>(
                JwtValidators.createDefaultWithIssuer(issuer),
                new JwtClaimValidator<List<String>>("aud", aud -> aud != null && aud.contains("gh-fhir-core")),
                new JwtClaimValidator<>("typ", "Bearer"::equals),
                new JwtClaimValidator<>("azp", client -> client instanceof String id && ("gh-app".equals(id) || serviceClients.contains(id))),
                new JwtClaimValidator<>("sub", KeycloakTokens::canonical),
                new JwtClaimValidator<>("tenant_id", KeycloakTokens::canonical),
                jwt -> {
                    var issued = jwt.getIssuedAt();
                    var expires = jwt.getExpiresAt();
                    if (issued != null && expires != null && expires.isAfter(issued)
                            && !issued.isAfter(java.time.Instant.now().plusSeconds(60))
                            && Duration.between(issued, expires).compareTo(Duration.ofMinutes(5)) <= 0) {
                        return OAuth2TokenValidatorResult.success();
                    }
                    return OAuth2TokenValidatorResult.failure(
                            new OAuth2Error("invalid_token"));
                });
    }

    private static boolean canonical(Object value) {
        return value instanceof String text && !text.isBlank() && text.equals(text.strip());
    }
}
