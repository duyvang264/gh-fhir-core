package com.goldhealth.spike;

import ca.uhn.fhir.interceptor.model.RequestPartitionId;
import ca.uhn.fhir.jpa.api.dao.DaoRegistry;
import ca.uhn.fhir.jpa.searchparam.SearchParameterMap;
import ca.uhn.fhir.rest.server.exceptions.ForbiddenOperationException;
import com.goldhealth.fhir.GoldHealthFhirCoreApplication;
import com.goldhealth.platform.db.DatabaseMigration;
import com.goldhealth.security.KeycloakIssuerTest;
import com.goldhealth.security.MembershipDirectory;
import com.goldhealth.security.TenantAccess;
import jakarta.servlet.Filter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.hl7.fhir.r4.model.Patient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import static com.goldhealth.security.KeycloakIssuerTest.*;
import static org.junit.jupiter.api.Assertions.*;

class TenantSecurityIT extends SecurityRequests {

    static class Directory implements MembershipDirectory {
        boolean revoked;
        boolean unavailable;
        boolean mismatch;

        @Override
        public Optional<Membership> lookup(Actor actor, String tenant) {
            if (unavailable) throw new DataAccessResourceFailureException("Unavailable");
            if (revoked || !ISSUER.equals(actor.issuer())) return Optional.empty();
            if (actor.client().equals("reader-service")) {
                if (!actor.subject().equals("service-subject") || !tenant.equals("ALPHA")) return Optional.empty();
                return Optional.of(new Membership(101, Set.of(READ)));
            }
            if (!actor.subject().equals("synthetic-user")) return Optional.empty();
            return switch (tenant) {
                case "ALPHA" -> Optional.of(new Membership(mismatch ? 102 : 101, Set.of(READ, SEARCH, "patient:create")));
                case "BETA" -> Optional.of(new Membership(102, Set.of(READ, SEARCH, "patient:create")));
                default -> Optional.empty();
            };
        }
    }

    @TestConfiguration
    static class Fixture {
        @Bean @Primary Directory directory() { return new Directory(); }
        @Bean @Primary JwtDecoder testDecoder() throws Exception { return KeycloakIssuerTest.fixtureDecoder(); }
    }

    private String token(String tenant) throws Exception {
        return signed(claims().claim("tenant_id", tenant).claim("resource_access",
                Map.of("gh-fhir-core", Map.of("roles", List.of(READ, SEARCH, "patient:create", "patient:delete", "patient:restore")))));
    }

    @Test
    void authenticateAndBindBeforeDao() throws Exception {
        var db = new SchemaOwnersIT().bootstrap();
        DatabaseMigration.migrate(db.hapi(), db.platform(), db.provisioner(), Map.of("ALPHA", 101, "BETA", 102));
        var login = db.runtime();
        try (var app = new SpringApplicationBuilder(GoldHealthFhirCoreApplication.class, Fixture.class)
                .profiles("storage").web(WebApplicationType.SERVLET)
                .initializers(context -> context.getEnvironment().getPropertySources().addFirst(
                        new MapPropertySource("disposable", Map.of(
                                "server.port", 0,
                                "spring.datasource.url", login.getUrl(), "spring.datasource.username", login.getUsername(),
                                "spring.datasource.password", login.getPassword(), "goldhealth.keycloak.issuer", ISSUER,
                                "goldhealth.keycloak.service-clients", "reader-service")))).run("--spring.main.web-application-type=servlet")) {
            security = app.getBean("springSecurityFilterChain", Filter.class);
            var directory = app.getBean(Directory.class);
            var dao = app.getBean(DaoRegistry.class).getResourceDao(Patient.class);
            var alpha = token("ALPHA");
            var beta = token("BETA");
            var id = new java.util.concurrent.atomic.AtomicReference<org.hl7.fhir.r4.model.IdType>();
            request(REST, alpha, 200, () -> {
                TenantAccess.current().require("patient:create");
                var patient = new Patient();
                patient.addName().setFamily("Synthetic");
                var created = dao.create(patient, TenantAccess.current().request());
                id.set(new org.hl7.fhir.r4.model.IdType("Patient", created.getId().getIdPart()));
            });
            for (String path : List.of(REST, FHIR)) {
                denied(path, null, 401);
                denied(path, signed(claims().issuer(ISSUER + "/wrong")), 401);
                denied(path, token("UNKNOWN"), 403);
                denied(path, signed(claims().claim("scope", READ)), 403);
                request(path, alpha, 200, () -> {
                    var access = TenantAccess.current();
                    access.require(READ, SEARCH);
                    assertEquals("ALPHA", access.tenant());
                    assertEquals(Set.of(READ, SEARCH, "patient:create"), access.grants());
                    assertEquals(101, access.partition());
                    assertEquals("Synthetic", dao.read(id.get(), access.request()).getNameFirstRep().getFamily());
                    for (var scope : List.of(RequestPartitionId.allPartitions(), RequestPartitionId.defaultPartition(),
                            RequestPartitionId.fromPartitionIdAndName(102, "BETA"))) {
                        assertThrows(ForbiddenOperationException.class, () -> dao.search(SearchParameterMap.newSynchronous(),
                                access.request().setRequestPartitionId(scope)).size());
                    }
                });
                request(path, beta, 200, () -> {
                    var access = TenantAccess.current();
                    assertEquals(102, access.partition());
                    assertThrows(ca.uhn.fhir.rest.server.exceptions.ResourceNotFoundException.class,
                            () -> dao.read(id.get(), access.request()));
                });
                directory.revoked = true;
                denied(path, alpha, 403);
                directory.revoked = false;
                directory.mismatch = true;
                denied(path, alpha, 403);
                directory.mismatch = false;
                directory.unavailable = true;
                denied(path, alpha, 403);
                directory.unavailable = false;
                var service = claims().claim("azp", "reader-service").claim("sub", "service-subject")
                        .claim("resource_access", Map.of("gh-fhir-core", Map.of("roles", List.of(READ, SEARCH))));
                request(path, signed(service), 200, () -> {
                    var access = TenantAccess.current();
                    assertEquals(Set.of(READ), access.grants());
                    access.require(READ);
                    assertThrows(AccessDeniedException.class, () -> access.require(READ, SEARCH));
                    assertThrows(AccessDeniedException.class, () -> access.require("patient:update"));
                });
                denied(path, signed(service.claim("tenant_id", "BETA")), 403);
                denied(path, signed(service.subject("unknown")), 403);
            }
            assertThrows(ForbiddenOperationException.class, () -> dao.search(SearchParameterMap.newSynchronous(),
                    SpikeTenant.ALPHA.request()).size());
        }
    }
}
