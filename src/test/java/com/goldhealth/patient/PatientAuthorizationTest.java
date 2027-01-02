package com.goldhealth.patient;

import com.goldhealth.security.MembershipDirectory;
import com.goldhealth.security.TenantAccess;
import java.time.Instant;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import static com.goldhealth.patient.PatientAuthorization.Action.*;
import static org.junit.jupiter.api.Assertions.*;

class PatientAuthorizationTest {
    private final PatientAuthorization policy = new PatientAuthorization();

    static void bind(String... grants) {
        var token = Jwt.withTokenValue("synthetic").header("alg", "RS256").subject("editor")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(300)).build();
        var auth = new JwtAuthenticationToken(token, Set.of());
        auth.setDetails(new TenantAccess(new MembershipDirectory.Actor("https://keycloak.test/realms/goldhealth",
                "editor", "gh-app"), "ALPHA", 101, Set.of(grants)));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void searchAndHistoryRequireBothGrants() {
        for (String grant : Set.of("patient:read", "patient:search", "patient:read-history")) {
            bind(grant);
            assertThrows(AccessDeniedException.class, () -> policy.authorize(SEARCH));
            assertThrows(AccessDeniedException.class, () -> policy.authorize(HISTORY));
        }
        bind("patient:read", "patient:search", "patient:read-history");
        assertEquals(101, policy.authorize(SEARCH).partition());
        assertEquals("ALPHA", policy.authorize(HISTORY).tenant());
    }

    @Test
    void editorCannotChangeActiveOrSensitiveFieldsWithoutAdditionalGrants() {
        bind("patient:update", "patient:read-sensitive");
        policy.authorize(UPDATE);
        assertThrows(AccessDeniedException.class, () -> policy.authorize(CHANGE_ACTIVE));
        assertThrows(AccessDeniedException.class, () -> policy.requireSensitiveWrite(UPDATE));
        bind("patient:update-sensitive", "patient:deactivate");
        assertThrows(AccessDeniedException.class, () -> policy.requireSensitiveWrite(UPDATE));
        assertThrows(AccessDeniedException.class, () -> policy.authorize(CHANGE_ACTIVE));
        bind("patient:update", "patient:update-sensitive", "patient:deactivate");
        policy.requireSensitiveWrite(CHANGE_ACTIVE);
    }

    @Test
    void validationUsesTheActualWriteGrant() {
        bind("patient:read", "patient:create");
        policy.authorizeValidation(CREATE);
        assertThrows(AccessDeniedException.class, () -> policy.authorizeValidation(READ));
        assertThrows(AccessDeniedException.class, () -> policy.authorizeValidation(UPDATE));
        assertThrows(AccessDeniedException.class, () -> policy.authorizeValidation(DELETE));
        assertThrows(AccessDeniedException.class, () -> policy.requireSensitiveWrite(CREATE));
    }

    @Test
    void auditAndClinicalAccessAreIndependent() {
        assertThrows(AccessDeniedException.class, () -> policy.authorize(READ));
        bind("patient:read-audit");
        policy.authorize(AUDIT);
        assertThrows(AccessDeniedException.class, () -> policy.authorize(READ));
        bind("patient:read");
        assertThrows(AccessDeniedException.class, () -> policy.authorize(AUDIT));
    }
}
