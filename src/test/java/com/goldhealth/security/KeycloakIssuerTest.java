package com.goldhealth.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class KeycloakIssuerTest {
    public static final String ISSUER = "https://keycloak.test/realms/goldhealth";
    private static KeyPair keys;
    private static NimbusJwtDecoder decoder;

    @BeforeAll
    static void configureFixture() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
        decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) keys.getPublic()).build();
        decoder.setJwtValidator(KeycloakTokens.validator(ISSUER, java.util.Set.of()));
    }

    public static JWTClaimsSet.Builder claims() {
        var now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(ISSUER).subject("synthetic-user")
                .audience("gh-fhir-core").claim("azp", "gh-app").claim("typ", "Bearer")
                .claim("tenant_id", "ALPHA").issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)));
    }

    private static String sign(JWTClaimsSet.Builder claims, KeyPair signer) throws Exception {
        var token = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims.build());
        token.sign(new RSASSASigner(signer.getPrivate()));
        return token.serialize();
    }

    public static String signed(JWTClaimsSet.Builder claims) throws Exception {
        return sign(claims, keys);
    }

    public static NimbusJwtDecoder fixtureDecoder() throws Exception {
        configureFixture();
        decoder.setJwtValidator(KeycloakTokens.validator(ISSUER, java.util.Set.of("reader-service")));
        return decoder;
    }

    @Test
    void acceptsOneTenantPerSignedToken() throws Exception {
        for (String tenant : List.of("ALPHA", "BETA")) {
            var jwt = decoder.decode(sign(claims().claim("tenant_id", tenant), keys));
            assertEquals(tenant, jwt.getClaimAsString("tenant_id"));
        }
    }

    @Test
    void rejectsWrongIssuerOrSigningKey() throws Exception {
        reject(claims().issuer(ISSUER + "/other"));
        var foreign = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        var token = sign(claims(), foreign);
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }

    @Test
    void rejectsWrongAudienceClientPurposeOrExpiredToken() throws Exception {
        reject(claims().audience("gh-app"));
        reject(claims().claim("azp", "other-client"));
        reject(claims().claim("azp", null));
        reject(claims().subject(" "));
        reject(claims().expirationTime(Date.from(Instant.now().plusSeconds(600))));
        reject(claims().claim("typ", "ID"));
        var old = Instant.now().minusSeconds(420);
        reject(claims().issueTime(Date.from(old)).expirationTime(Date.from(old.plusSeconds(300))));
        reject(claims().expirationTime(null));
        reject(claims().notBeforeTime(Date.from(Instant.now().plusSeconds(120))));
    }

    @Test
    void rejectsAmbiguousTenant() throws Exception {
        reject(claims().claim("tenant_id", List.of("ALPHA", "BETA")));
        reject(claims().claim("tenant_id", " "));
        reject(claims().claim("tenant_id", null));
    }

    private void reject(JWTClaimsSet.Builder claims) throws Exception {
        var token = sign(claims, keys);
        assertThrows(JwtException.class, () -> decoder.decode(token));
    }
}
